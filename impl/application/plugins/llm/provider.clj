(require '[clojure.string :as str])
(import '[java.io BufferedInputStream ByteArrayOutputStream IOException InputStream]
        '[java.net ConnectException URI]
        '[java.net.http HttpClient HttpHeaders HttpRequest HttpRequest$BodyPublishers HttpRequest$Builder
          HttpResponse HttpResponse$BodyHandlers HttpTimeoutException]
        '[java.nio.charset StandardCharsets]
        '[java.time Duration Instant ZonedDateTime]
        '[java.time.format DateTimeFormatter DateTimeParseException]
        '[java.util.concurrent CancellationException CompletableFuture ExecutionException TimeUnit TimeoutException]
        '[java.util.concurrent.atomic AtomicLong]
        '[java.util.function Consumer])

(def ^:private max-response-bytes (* 32 1024 1024))
(def ^:private max-sse-line-bytes (* 2 1024 1024))
(def ^:private default-request-timeout-ms 300000)
(def ^:private default-idle-timeout-ms 120000)
(def ^:private default-read-timeout-ms 900000)
(def ^:private default-models-timeout-ms 30000)

(defn- provider? [adapter]
  (or (nil? adapter)
      (and (map? adapter)
           (every? #(fn? (get adapter %)) [:models :model :set-model! :complete!])
           (every? #(or (nil? (get adapter %)) (fn? (get adapter %))) [:prepare-turn :image-input? :request-size]))))

(defn- origin-of [url]
  (try
    (let [^URI uri (URI/create (if (string? url) ^String url ""))
          scheme (some-> (.getScheme uri) str/lower-case)
          host (.getHost uri)
          port (.getPort uri)]
      (if (and scheme host)
        (str scheme "://" host (when (pos? port) (str ":" port)))
        "the configured endpoint"))
    (catch IllegalArgumentException _
      "the configured endpoint")))

(defn- parse-base-url [base-url]
  (let [^URI uri (try
                   (URI/create (if (string? base-url) ^String base-url ""))
                   (catch IllegalArgumentException e
                     (throw (ex-info "Expected an HTTP(S) API base URL with a host and path" {} e))))
        scheme (some-> (.getScheme uri) str/lower-case)]
    (when-not (and (#{"http" "https"} scheme) (.getHost uri)
                   (nil? (.getUserInfo uri)) (nil? (.getFragment uri)))
      (throw (ex-info "Expected an HTTP(S) API base URL with a host and path" {})))
    (let [root (str scheme "://" (.getRawAuthority uri) (str/replace (or (.getRawPath uri) "") #"/+$" ""))
          query (when-some [q (.getRawQuery uri)] (str "?" q))]
      {:base (str root query) :root root :query query})))

(defn- turn-endpoint [endpoint-fn context]
  (if-some [selected (:llm/turn-endpoint context)]
    @selected
    (endpoint-fn context)))

(defn- set-model! [endpoint-fn {:keys [entrypoint-value] :as context} model]
  (when (str/blank? model) (throw (ex-info "Enter a model ID" {})))
  ((entrypoint-value :settings/set!) [:llm/endpoints (:base (endpoint-fn context)) :model] model))

(defn- close-stream-async! [close-exec-res ^String fallback-name ^InputStream body]
  (let [close! (fn [] (try (.close body) (catch Exception _)))]
    (try
      ((:submit-leased! close-exec-res) close!)
      (catch Throwable _
        ;; Never block the calling scheduler synchronously if close-executor is closed/rejecting.
        (doto (Thread. ^Runnable close! fallback-name)
          (.setDaemon true)
          (.start))))))

(defn- resolve-timeout-ms ^long [value ^long default-ms]
  (cond
    (and (instance? Duration value) (pos? (.toMillis ^Duration value)))
    (.toMillis ^Duration value)

    (and (integer? value) (pos? (long value)))
    (long value)

    :else default-ms))

(defn- response-too-large-error [^long limit]
  (ex-info (str "The endpoint response exceeded the " (quot limit (* 1024 1024)) " MiB size limit")
           {:reason :response-too-large :limit limit}))

(defn- timeout-error
  ([kind] (timeout-error kind nil))
  ([kind cause]
   (ex-info (case kind
              :idle-timeout "The endpoint timed out while waiting for response data"
              :read-timeout "The endpoint exceeded the response read deadline"
              "The endpoint timed out before responding")
            {:reason :timeout :timeout-kind kind}
            cause)))

(defn- http-timeout-cause? [^Throwable e]
  (loop [^Throwable t e]
    (cond
      (nil? t) false
      (instance? HttpTimeoutException t) true
      :else (recur (.getCause t)))))

(defn- media-type ^String [^HttpResponse response]
  (let [^HttpHeaders hdrs (.headers response)
        ^String ct (.orElse (.firstValue hdrs "Content-Type") "")]
    (-> ct (str/split #";" 2) first str/trim str/lower-case)))

(defn- http-error [read-json ^HttpResponse response ^InputStream body key-env]
  (let [status (.statusCode response)
        text (String. (.readNBytes body 16384) StandardCharsets/UTF_8)
        parsed (try (read-json text) (catch Exception _ nil))
        error (or (:error parsed) (:detail parsed) (:message parsed)
                  (when (= "text/plain" (media-type response)) (str/trim text)))
        code (when (map? error) (:code error))
        err-type (when (map? error) (:type error))
        err-param (when (map? error) (:param error))
        retryable (when (and (map? error) (boolean? (:retryable error))) (:retryable error))
        message (if (string? error) error (:message error))
        hdrs (.headers response)
        request-id (.orElse (.firstValue hdrs "x-request-id") nil)]
    (ex-info (str "HTTP " status (when (string? message) (str ". " message))
                  (when (and (= 401 status) key-env) (str " (API key variable " key-env ")")))
             (cond-> {:status status :error error :http-rejection? true
                      :retry-after (.orElse (.firstValue hdrs "Retry-After") nil)}
               code (assoc :code code)
               err-type (assoc :error-type err-type)
               err-param (assoc :param err-param)
               request-id (assoc :request-id request-id)
               (some? retryable) (assoc :retryable retryable)))))

(defn- response-timeouts [ep ^long started-ns]
  (let [explicit-timeout? (some? (:timeout ep))
        req-ms (resolve-timeout-ms (:timeout ep) default-request-timeout-ms)
        elapsed-ms (quot (max 0 (- (System/nanoTime) started-ns)) 1000000)
        total-ms (if (some? (:read-timeout ep))
                   (resolve-timeout-ms (:read-timeout ep) default-read-timeout-ms)
                   (if explicit-timeout?
                     (max 1 (- req-ms elapsed-ms))
                     default-read-timeout-ms))
        idle-ms (min total-ms
                     (if (some? (:idle-timeout ep))
                       (resolve-timeout-ms (:idle-timeout ep) default-idle-timeout-ms)
                       (if explicit-timeout?
                         total-ms
                         default-idle-timeout-ms)))]
    {:idle-ms idle-ms :total-ms total-ms}))

(defn- start-deadline-watchdog! [timeout-sched-res close-body! ^InputStream body idle-ms total-ms timed-out closed?]
  (let [idle-ns (.toNanos TimeUnit/MILLISECONDS (long idle-ms))
        now (System/nanoTime)
        total-deadline-ns (+ now (.toNanos TimeUnit/MILLISECONDS (long total-ms)))
        last-activity (AtomicLong. now)
        current-task (atom nil)
        trigger! (fn [reason]
                   (when (and (not @closed?) (compare-and-set! timed-out nil reason))
                     (close-body! body)))
        schedule-next!
        (fn schedule-next! []
          (when-not @closed?
            (let [t (System/nanoTime)
                  rem-total (- total-deadline-ns t)
                  rem-idle (- (+ (.get last-activity) idle-ns) t)]
              (cond
                (<= rem-total 0) (trigger! :read-timeout)
                (<= rem-idle 0) (trigger! :idle-timeout)
                :else
                (let [delay-ns (min rem-total rem-idle)
                      delay-ms (max 1 (quot (+ delay-ns 999999) 1000000))
                      task (try
                             ((:schedule-once-leased! timeout-sched-res)
                              delay-ms
                              (fn []
                                (try
                                  (schedule-next!)
                                  (catch Throwable err
                                    (when (instance? VirtualMachineError err) (throw err))
                                    (trigger! :read-timeout)))))
                             (catch Throwable err
                               (when (instance? VirtualMachineError err) (throw err))
                               (trigger! :read-timeout)
                               nil))]
                  (reset! current-task task)
                  (when (and task @closed?) ((:cancel! task) false)))))))]
    (schedule-next!)
    {:touch! (fn [] (.set last-activity (System/nanoTime)))
     :cancel! (fn []
                (reset! closed? true)
                (when-let [f @current-task]
                  ((:cancel! f) false)))}))

(defn- rethrow-stream-io! [timed-out ^IOException e]
  (cond
    @timed-out (throw (timeout-error @timed-out e))
    (http-timeout-cause? e) (throw (timeout-error :read-timeout e))
    :else (throw e)))

(defn- wrap-response-stream ^InputStream [close-body! ^InputStream body max-bytes touch! timed-out]
  (let [max-bytes (long max-bytes)
        total (volatile! 0)
        check-timeout! (fn []
                         (when-let [kind @timed-out]
                           (throw (timeout-error kind))))
        account! (fn [^long n]
                   (when (pos? n)
                     (touch!)
                     (let [^long next-total (vswap! total + n)]
                       (when (> next-total max-bytes)
                         (close-body! body)
                         (throw (response-too-large-error max-bytes))))))
        read-slice! (fn [^bytes buf ^long off ^long len]
                      (check-timeout!)
                      (cond
                        (or (neg? off) (neg? len) (> len (- (alength buf) off)))
                        (throw (IndexOutOfBoundsException.))
                        (zero? len) 0
                        :else
                        (let [remaining (- max-bytes ^long @total)
                              to-read (int (min len (inc (max 0 remaining))))]
                          (try
                            (let [n (.read body buf (int off) to-read)]
                              (check-timeout!)
                              (when (pos? n) (account! n))
                              n)
                            (catch IOException e
                              (rethrow-stream-io! timed-out e))))))]
    (proxy [InputStream] []
      (read
        ([]
         (check-timeout!)
         (try
           (let [b (.read body)]
             (check-timeout!)
             (when-not (neg? b) (account! 1))
             b)
           (catch IOException e
             (rethrow-stream-io! timed-out e))))
        ([^bytes buf]
         (read-slice! buf 0 (alength buf)))
        ([^bytes buf off len]
         (read-slice! buf off len)))
      (available [] (.available body))
      (close [] (.close body)))))

(defn- read-body-string ^String [^InputStream body]
  (let [buf (byte-array 8192)
        out (ByteArrayOutputStream.)]
    (loop []
      (let [n (.read body buf)]
        (if (neg? n)
          (.toString out StandardCharsets/UTF_8)
          (do
            (.write out buf 0 n)
            (recur)))))))

(defn- send-request ^HttpResponse
  [{:keys [write-json resolve-auth]} close-body! ^HttpClient client
   {:keys [root query with-cancel timeout headers request-body reserve-inference!] :as ep}
   ^String path payload]
  (let [req-ms (resolve-timeout-ms timeout default-request-timeout-ms)
        ^URI uri (try
                   (URI/create (str root "/" path query))
                   (catch IllegalArgumentException e
                     (throw (ex-info "Expected an HTTP(S) API base URL with a host and path" {} e))))
        ^HttpRequest$Builder builder (HttpRequest/newBuilder uri)]
    ;; Do not set HttpRequest.Builder.timeout here: in JDK HttpClient with
    ;; BodyHandlers/ofInputStream it spans the entire body stream, which would
    ;; abort active streams at req-ms instead of read-timeout/idle-timeout.
    (.header builder "Accept" (if (:stream payload) "text/event-stream, application/json" "application/json"))
    (when-let [^String key (if resolve-auth
                             (resolve-auth ep)
                             (when-let [k (:key-env ep)] (not-empty (System/getenv ^String k))))]
      (.header builder "Authorization" (str "Bearer " key)))
    (doseq [[k v] headers
            :when (and (string? k) (string? v) (not (str/blank? v)))]
      (.header builder ^String k ^String v))
    (when payload
      (.header builder "Content-Type" "application/json")
      (.POST builder (HttpRequest$BodyPublishers/ofString ^String (or request-body (write-json payload))
                                                          StandardCharsets/UTF_8)))
    (try
      (let [^HttpRequest req (.build builder)
            _ (when (and payload reserve-inference!) (reserve-inference!))
            ^CompletableFuture response (.sendAsync client req (HttpResponse$BodyHandlers/ofInputStream))
            cancel (fn []
                     ;; Headers may have arrived just before timeout or Stop. The caller
                     ;; still owns the body when cancellation loses that race.
                     (when-not (.cancel response true)
                       (.thenAccept response
                                    (reify Consumer
                                      (accept [_ r]
                                        (try (close-body! ^InputStream (.body ^HttpResponse r))
                                             (catch Throwable _)))))))
            await-headers! (fn []
                             (try
                               (.get response req-ms TimeUnit/MILLISECONDS)
                               (catch TimeoutException e
                                 (cancel)
                                 (throw (timeout-error :request-timeout e)))
                               (catch InterruptedException e
                                 (cancel)
                                 (.interrupt (Thread/currentThread))
                                 (throw e))
                               (catch CancellationException e
                                 (cancel)
                                 (throw e))
                               (catch ExecutionException e
                                 (throw (or (.getCause e) e)))))]
        (if with-cancel
          (with-cancel cancel await-headers!)
          (await-headers!)))
      (catch ConnectException e
        (throw (ex-info (str "Could not connect to " (origin-of root)) {} e)))
      (catch HttpTimeoutException e
        (throw (timeout-error :request-timeout e))))))

(defn- with-response
  [{:keys [http-client timeout-scheduler close-executor close-fallback-name read-json] :as transport}
   {:keys [with-cancel key-env] :as ep} ^String path payload on-success on-rejection]
  (let [close-body! (partial close-stream-async! close-executor (or close-fallback-name "Cordis HTTP close fallback"))]
    ((:with-resource http-client)
     (fn [^HttpClient client]
       (let [started-ns (System/nanoTime)
             ^HttpResponse response (send-request transport close-body! client ep path payload)]
         (with-open [^InputStream raw-body (.body response)]
           (let [{:keys [idle-ms total-ms]} (response-timeouts ep started-ns)
                 timed-out (atom nil)
                 closed? (atom false)
                 {:keys [touch! cancel!]} (start-deadline-watchdog! timeout-scheduler close-body! raw-body idle-ms total-ms timed-out closed?)
                 ^InputStream body (wrap-response-stream close-body! raw-body max-response-bytes touch! timed-out)
                 stop! (fn []
                         (cancel!)
                         (close-body! raw-body))
                 read! (fn []
                         (try
                           (let [res (if (= 200 (.statusCode response))
                                       (on-success response body)
                                       (on-rejection (http-error read-json response body key-env)))]
                             (when-let [kind @timed-out]
                               (throw (timeout-error kind)))
                             res)
                           (catch Exception e
                             (cond
                               (= :timeout (:reason (ex-data e))) (throw e)
                               @timed-out (throw (timeout-error @timed-out e))
                               (http-timeout-cause? e) (throw (timeout-error :read-timeout e))
                               :else (throw e)))))]
             (try
               (if with-cancel (with-cancel stop! read!) (read!))
               (finally (cancel!))))))))))

(defn- read-sse-line [^BufferedInputStream in ^ByteArrayOutputStream buf skip-lf? ^long max-line-bytes]
  (.reset buf)
  (loop [cnt 0
         skip? skip-lf?]
    (let [b (.read in)]
      (cond
        (neg? b)
        [(when (pos? cnt) (.toString buf StandardCharsets/UTF_8)) false]

        (and skip? (== b 10))
        (recur cnt false)

        (== b 10)
        [(.toString buf StandardCharsets/UTF_8) false]

        (== b 13)
        [(.toString buf StandardCharsets/UTF_8) true]

        :else
        (let [next-cnt (inc cnt)]
          (when (> next-cnt max-line-bytes)
            (throw (ex-info (str "The SSE response line exceeded the " (quot max-line-bytes (* 1024 1024)) " MiB size limit")
                            {:reason :sse-line-too-large :limit max-line-bytes})))
          (.write buf b)
          (recur next-cnt false))))))

(defn- reduce-sse-events
  "SSE dispatches on a blank line. Several data fields form one payload.
  By default follows WHATWG EventSource semantics (unterminated frames at EOF
  are discarded as premature EOF); pass `{:flush-eof? true}` to dispatch any
  buffered data at EOF."
  ([body f initial] (reduce-sse-events body f initial nil))
  ([^InputStream body f initial {:keys [flush-eof?]}]
   (with-open [in (BufferedInputStream. body 8192)]
     (let [buf (ByteArrayOutputStream. 1024)
           [first-line skip-lf?] (read-sse-line in buf false max-sse-line-bytes)]
       (loop [line (some-> ^String first-line (str/replace-first #"^\uFEFF" ""))
              skip-lf? skip-lf?
              event nil
              data []
              state initial]
         (cond
           (nil? line)
           (if (and flush-eof? (seq data))
             (let [res (f state event (str/join "\n" data))]
               (if (reduced? res) @res res))
             state)

           (empty? line)
           (let [res (if (seq data) (f state event (str/join "\n" data)) state)]
             (if (reduced? res)
               @res
               (let [[next-line next-skip?] (read-sse-line in buf skip-lf? max-sse-line-bytes)]
                 (recur next-line next-skip? nil [] res))))

           (.startsWith ^String line ":")
           (let [[next-line next-skip?] (read-sse-line in buf skip-lf? max-sse-line-bytes)]
             (recur next-line next-skip? event data state))

           :else
           (let [[field value] (str/split ^String line #":" 2)
                 value (str/replace-first (or value "") #"^ " "")
                 [next-line next-skip?] (read-sse-line in buf skip-lf? max-sse-line-bytes)]
             (recur next-line next-skip?
                    (if (= field "event") value event)
                    (if (= field "data") (conj data value) data)
                    state))))))))

(defn- non-blank-audio? [audio]
  (and (map? audio)
       (or (and (string? (:transcript audio)) (not (str/blank? (:transcript audio))))
           (and (string? (:data audio)) (not (str/blank? (:data audio))))
           (and (string? (:id audio)) (not (str/blank? (:id audio)))))))

(defn- validate-completion!
  [{:keys [message model finish-reason tools? usage response-metadata check-tool-calls! allow-blank-finish-reasons]}]
  (let [tool-calls (:tool_calls message)]
    (when (or (seq tool-calls) (= "tool_calls" finish-reason))
      (when-not (and tools? (= "tool_calls" finish-reason))
        (throw (ex-info "Received an unsolicited or unfinished tool call" {})))
      (check-tool-calls! tool-calls))
    (when (and (not (contains? allow-blank-finish-reasons finish-reason))
               (str/blank? (:content message))
               (str/blank? (:refusal message))
               (not (non-blank-audio? (:audio message)))
               (empty? tool-calls))
      (throw (ex-info (str "The endpoint returned no assistant text, refusal, or tool calls"
                           (when finish-reason (str " (finish reason " finish-reason ")")))
                      {:finish-reason finish-reason})))
    (cond-> {:message message :model model :finish-reason finish-reason}
      (map? usage) (assoc :usage usage)
      (seq response-metadata) (assoc :response-metadata response-metadata))))

(defn- measure-request [context ep payload encoded hard-limits]
  ;; Count the wire format after role projection, tool definitions, cache
  ;; hints and image expansion. A local setting may tighten a transport cap.
  (let [limit-keys [:messages :tools :body-bytes :image-bytes :context-window]
        limits (reduce (fn [caps more]
                         (reduce-kv (fn [acc k v]
                                      (when-not (nat-int? v)
                                        (throw (ex-info "Expected a nonnegative request limit." {:limit k})))
                                      (update acc k #(if % (min % v) v)))
                                    caps (select-keys more limit-keys)))
                       hard-limits
                       [(:request-limits ep) (:llm/request-limits context)
                        (when-some [n (:context-window ep)] {:context-window n})
                        (when-some [n (:llm/context-window context)] {:context-window n})])
        messages (:messages payload)
        body (alength (.getBytes ^String encoded StandardCharsets/UTF_8))
        images (for [m messages, part (or (:parts m) (when (vector? (:content m)) (:content m)))
                     :let [s (or (:data_base64 part) (get-in part [:image_url :url]))]
                     :when (string? s)] s)
        image-bytes (reduce + 0 (map count images))
        ;; Approximate tokens only when the configured route has a window.
        ;; Base64 isn't tokenized as prose. Exact byte limits are independent.
        reserve (or (:max_completion_tokens payload) (:max_output_tokens payload) (:max_tokens payload)
                    (:output-reserve ep) (min 4096 (quot (or (:context-window limits) 0) 8)))
        sizes {:messages (count messages) :tools (count (:tools payload))
               :body-bytes body :image-bytes image-bytes
               :context-window (+ reserve (quot (+ 2 (- body image-bytes)) 3) (* 1536 (count images)))}]
    {:limits limits :sizes sizes
     :exceeded (into #{} (keep (fn [[k cap]] (when (> (sizes k) cap) k))) limits)}))

(defn- check-running! [context]
  (when-let [stopped? (:chat/stopped? context)]
    (when (stopped?)
      (throw (ex-info "Turn stopped" {:reason :stopped})))))

(defn- parse-retry-after-ms [retry-after]
  (when (string? retry-after)
    (let [s (str/trim retry-after)]
      (when (seq s)
        (or (when-let [secs (parse-long s)]
              (when (<= 0 secs 30) (* 1000 secs)))
            (when (re-matches #"\d+(?:\.\d+)?" s)
              (let [d (Double/parseDouble s)]
                (when (and (not (Double/isNaN d)) (<= 0.0 d 30.0))
                  (long (Math/ceil (* 1000.0 d))))))
            (try
              (let [target (.toInstant (ZonedDateTime/parse s DateTimeFormatter/RFC_1123_DATE_TIME))
                    delta-ms (- (.toEpochMilli target) (.toEpochMilli (Instant/now)))]
                (cond
                  (<= delta-ms 0) 0
                  (<= delta-ms 30000) delta-ms
                  :else nil))
              (catch DateTimeParseException _ nil)))))))

(defn- retry-delay [failure attempt]
  ;; Rejections are tagged only by the non-200 HTTP handler. A disconnect,
  ;; timeout or error event after a 200 could already have produced output.
  (let [{:keys [http-rejection? status retryable retry-after error]} (ex-data failure)
        retry-ms (parse-retry-after-ms retry-after)]
    (when (and (< attempt 2) http-rejection? (#{429 503 529} status)
               (not (false? retryable))
               (not-any? #{"insufficient_quota" "billing_hard_limit_reached" "quota_exceeded"}
                         [(:code error) (:type error)]))
      (cond
        (some? retry-after) retry-ms
        (true? retryable) (+ (* 500 (inc attempt)) (rand-int 200))))))

(defn- nat-counter [& values]
  (long (or (some #(when (nat-int? %) %) values) 0)))

(defn- log-usage! [context model usage]
  (when (and (map? usage) (= "1" (System/getenv "CORDIS_LOG_USAGE")))
    (let [prompt (nat-counter (:prompt_tokens usage) (:input_tokens usage))
          cached (nat-counter (:cached_tokens usage)
                              (get-in usage [:prompt_tokens_details :cached_tokens])
                              (:cache_read_input_tokens usage))
          comp (nat-counter (:completion_tokens usage) (:output_tokens usage))
          pct (if (pos? prompt) (format "%.1f" (* 100.0 (/ (double cached) (double prompt)))) "0.0")]
      (binding [*out* *err*]
        (println (str "[llm.usage] thread=" (or (:chat/thread-id context) "-")
                      " model=" model
                      " prompt=" prompt
                      " cached=" cached " (" pct "%)"
                      " completion=" comp))))))

(defn- dispatch! [context ep payload encoded hard-limits send!]
  (let [{:keys [exceeded] :as measure} (measure-request context ep payload encoded hard-limits)]
    (when (seq exceeded)
      (throw (ex-info (str "Provider request exceeds " (name (first (sort exceeded))) " limit.")
                      (assoc measure :reason :context-budget-exceeded)))))
  ;; Compatibility fallbacks for one completion share its retry allowance.
  (let [retries (or (:llm/transient-retries context) (volatile! 0))]
    (loop []
      (check-running! context)
      (let [result (try
                     {:reply (send! (assoc ep :request-body encoded
                                              :reserve-inference! (:chat/reserve-inference! context)))}
                     (catch clojure.lang.ExceptionInfo e
                       (if-let [delay (retry-delay e @retries)]
                         {:delay delay :status (:status (ex-data e))}
                         (throw e))))]
        (if-let [ms (:delay result)]
          (do
            (vswap! retries inc)
            (when-let [notify! (:chat/notify! context)]
              (notify! {:type :provider-retrying :attempt (inc @retries) :delay-ms ms :status (:status result)}))
            (loop [left ms]
              (when (pos? left)
                (check-running! context)
                (Thread/sleep (long (min 50 left)))
                (recur (- left 50))))
            (recur))
          (let [reply (:reply result)]
            (when (and (map? reply) (map? (:usage reply)))
              (log-usage! context (or (:model reply) (:model payload)) (:usage reply)))
            reply))))))

(defn- provider-operation [operation]
  (fn [{:keys [entrypoint-value] :as context} & args]
    (let [provider (entrypoint-value :llm/provider)]
      (if-let [handler (get provider operation)]
        (apply handler context args)
        (case operation
          :prepare-turn context
          :image-input? false
          (throw (ex-info "Provider does not implement operation" {:operation operation})))))))

(def ^:private http-helpers
  {:default-models-timeout-ms default-models-timeout-ms
   :parse-base-url parse-base-url
   :media-type media-type
   :read-body-string read-body-string
   :with-response with-response
   :reduce-sse-events reduce-sse-events
   :turn-endpoint turn-endpoint
   :set-model! set-model!})

{:provides (into {:llm/provider nil
                  :llm/http http-helpers
                  :llm/validate-completion! validate-completion!
                  :llm/measure-request measure-request
                  :llm/dispatch! dispatch!}
                 (map (fn [operation]
                        [(keyword "llm" (name operation)) (provider-operation operation)]))
                 [:models :model :set-model! :complete! :prepare-turn :image-input?])
 :options (into {:llm/provider {:accepts? provider?}
                 :llm/http {:accepts? map?}
                 :llm/validate-completion! {:accepts? fn?}
                 :llm/measure-request {:accepts? fn?}
                 :llm/dispatch! {:accepts? fn?}}
                (map (fn [operation]
                       [(keyword "llm" (name operation)) {:accepts? ifn?}]))
                [:models :model :set-model! :complete! :prepare-turn :image-input?])}
