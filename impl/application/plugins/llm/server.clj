;; Ring-shaped abstract harness server.
;; Pure request -> response handler over Cordis capabilities with declarative
;; :server/routes vector (collision & reserved-prefix validated via :accepts?),
;; streaming EventStreamBody, scope enforcement, and uniform domain error mapping.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.fs :as fs]
         '[cordis.workspace :as workspace])
(import '[java.io ByteArrayInputStream ByteArrayOutputStream InputStream]
        '[java.net URLDecoder URLEncoder]
        '[java.nio.charset StandardCharsets]
        '[java.security SecureRandom]
        '[java.time Duration Instant]
        '[java.util Base64]
        '[java.util.zip GZIPOutputStream])

(def ^:private lookup (cordis/current-lookup))
(def ^:private ^SecureRandom media-token-rng (SecureRandom.))
(def ^:private state-res (cordis/current-resource :llm.server/state))
(def ^:private title-exec-res (cordis/current-resource :llm.server/title-executor))
(def ^:private media-token-ttl-ms (* 15 60 1000))

(defn- with-server-state [f]
  ((:with-resource state-res) f))
(defn- read-json [s] ((lookup :json/read) s))
(defn- check-json-depth! [s] ((lookup :json/check-depth!) s))
(defn- write-json [v] ((lookup :json/write) v))
(defn- optional-entrypoint [ctx k] ((lookup :llm/optional-entrypoint) ctx k))
(defn- settings-for [ctx] ((lookup :llm/settings) ctx))
(defn- error-message [e] ((lookup :llm/error-message) e))
(defn- missing-optional-table-error? [e table-name] ((lookup :llm/missing-optional-table-error?) e table-name))

(def ^:private valid-methods #{:get :post :put :patch :delete :head})
(def ^:private valid-scopes #{:public :client :admin})
(def ^:private reserved-prefix-segments
  [["auth"]
   ["v1" "plugins"]])
(def ^:private max-json-body-bytes (* 10 1024 1024))

;; ---- Path parsing, RFC 3986 percent-decoding & route validation ----

(defn- split-path [path]
  (when (and (string? path)
             (str/starts-with? path "/")
             (not (str/includes? path "?"))
             (not (str/includes? path "#")))
    (if (= "/" path)
      []
      (let [parts (str/split (subs path 1) #"/" -1)]
        (when-not (some str/blank? parts)
          parts)))))

(defn- percent-decode-path
  "RFC 3986 percent-decoding for URI path segments: decodes %XX UTF-8 bytes
  while preserving literal '+' characters, and throws 400 :bad-request on malformed %XX."
  [^String s]
  (let [len (.length s)]
    (if (= -1 (.indexOf s (int \%)))
      s
      (let [out (ByteArrayOutputStream. len)]
        (loop [i (int 0) start (int 0)]
          (if (< i len)
            (if (= \% (.charAt s i))
              (do
                (when (< start i)
                  (let [bs (.getBytes (subs s start i) StandardCharsets/UTF_8)]
                    (.write out bs 0 (alength bs))))
                (when (> (+ i 3) len)
                  (throw (ex-info "Malformed percent-encoding in URI path" {:reason :bad-request})))
                (let [hi (Character/digit (.charAt s (inc i)) 16)
                      lo (Character/digit (.charAt s (+ i 2)) 16)]
                  (when (or (neg? hi) (neg? lo))
                    (throw (ex-info "Malformed percent-encoding in URI path" {:reason :bad-request})))
                  (.write out (bit-or (bit-shift-left hi 4) lo)))
                (let [nxt (+ i 3)]
                  (recur nxt nxt)))
              (recur (inc i) start))
            (do
              (when (< start len)
                (let [bs (.getBytes (subs s start len) StandardCharsets/UTF_8)]
                  (.write out bs 0 (alength bs))))
              (String. (.toByteArray out) StandardCharsets/UTF_8))))))))

(defn- validate-path-encoding! [^String path]
  (when (and (string? path) (not= -1 (.indexOf path (int \%))))
    (percent-decode-path path)))

(defn- param-segment? [seg]
  (and (string? seg) (str/starts-with? seg ":")))

(defn- valid-segment? [seg]
  (if (param-segment? seg)
    (boolean (re-matches #"^:[a-zA-Z][a-zA-Z0-9_-]*$" seg))
    (boolean (re-matches #"^[a-zA-Z0-9._~:@!$&'()*+,;=-]+$" seg))))

(defn- canonical-pattern [segments]
  (mapv #(if (param-segment? %) :* %) segments))

(defn- matches-reserved-prefix?
  "Returns true if route segment pattern `segs` matches any reserved prefix
  (/auth/*, /v1/plugins/*), including via parameterized wildcards."
  [segs]
  (boolean
    (some (fn [prefix]
            (and (>= (count segs) (count prefix))
                 (every? true?
                         (map (fn [seg p] (or (param-segment? seg) (= (str/lower-case seg) p)))
                              segs prefix))))
          reserved-prefix-segments)))

(defn- flatten-routes [routes]
  (when (vector? routes)
    (reduce (fn [acc item]
              (cond
                (map? item) (conj acc item)
                (vector? item) (into acc item)
                :else (reduced ::invalid)))
            [] routes)))

(defn- valid-route? [{:keys [method path scope handler] :as route}]
  (and (map? route)
       (contains? valid-methods method)
       (contains? valid-scopes scope)
       (ifn? handler)
       (let [segs (split-path path)]
         (and (some? segs)
              (every? valid-segment? segs)
              (not (matches-reserved-prefix? segs))
              (let [params (filter param-segment? segs)]
                (= (count params) (count (distinct params))))))))

(defn- valid-routes?
  "Cordis :accepts? predicate for :server/routes. Rejects malformed entries,
  duplicate (method, canonical-path) collisions, and any route (literal or wildcard)
  that can match reserved paths (/auth/*, /v1/plugins/*)."
  [routes]
  (let [flat (flatten-routes routes)]
    (and (vector? flat)
         (every? valid-route? flat)
         (let [keys (map (fn [{:keys [method path]}]
                           [method (canonical-pattern (split-path path))])
                         flat)]
           (= (count keys) (count (distinct keys)))))))

(defn- route-specificity [pat-segs]
  [(count (remove param-segment? pat-segs))
   (mapv #(if (param-segment? %) 0 1) pat-segs)])

(defn- compile-route [route]
  (let [pat-segs (split-path (:path route))
        compiled-segs (mapv (fn [seg]
                              (if (param-segment? seg)
                                [:param (keyword (subs seg 1))]
                                [:lit seg]))
                            pat-segs)]
    (assoc route :pat-segs pat-segs :compiled-segs compiled-segs :spec (route-specificity pat-segs))))

(defn- index-routes [routes]
  (->> routes
       (group-by (fn [r] [(:method r) (count (:pat-segs r))]))
       (reduce-kv (fn [m k rs]
                    (assoc m k (vec (sort-by :spec #(compare %2 %1) rs))))
                  {})))

(defn- route-cache-entry [raw]
  (with-server-state
    (fn [cell]
      (let [{:keys [raw-routes] :as cached} (:routes-cache @cell)]
        (if (identical? raw raw-routes)
          cached
          (let [flat (flatten-routes raw)
                idx (index-routes (mapv compile-route flat))
                cu? (boolean (some #(and (= :get (:method %))
                                         (= "/v1/computer-use/status" (:path %)))
                                   flat))
                entry {:raw-routes raw :indexed idx :computer-use-available? cu?}]
            (swap! cell assoc :routes-cache entry)
            entry))))))

(defn- compiled-routes [raw]
  (:indexed (route-cache-entry raw)))

(defn- match-route
  "Match `method` and already-split `req-segs` (or URI string) against an indexed
  route table `{[method seg-count] [routes-sorted-by-descending-specificity]}`."
  [route-index method path-or-segs]
  (let [req-segs (if (vector? path-or-segs)
                   path-or-segs
                   (let [path (first (str/split (or path-or-segs "/") #"\?" 2))]
                     (or (split-path path) ::invalid)))]
    (when-not (= ::invalid req-segs)
      (when-let [candidates (get route-index [method (count req-segs)])]
        (some (fn [{:keys [compiled-segs] :as route}]
                (let [n (count compiled-segs)]
                  (loop [i (int 0) params (transient {})]
                    (if (== i n)
                      [route (persistent! params)]
                      (let [[kind expected] (nth compiled-segs i)
                            rs (nth req-segs i)]
                        (cond
                          (= :param kind)
                          (recur (unchecked-inc-int i) (assoc! params expected (percent-decode-path rs)))
                          (= expected rs)
                          (recur (unchecked-inc-int i) params)
                          :else nil))))))
              candidates)))))

;; ---- Request / Response helpers ----

(defn- normalize-headers [headers]
  (into {} (map (fn [[k v]] [(str/lower-case (name k)) v])) headers))

(defn- decode-query-component [^String s]
  (try
    (URLDecoder/decode s "UTF-8")
    (catch IllegalArgumentException e
      (throw (ex-info "Malformed percent-encoding in query string" {:reason :bad-request} e)))))

(defn- parse-query-string [qs]
  (if (or (nil? qs) (str/blank? qs))
    {}
    (reduce (fn [acc pair]
              (let [[k v] (str/split pair #"=" 2)
                    dk (decode-query-component k)
                    dv (if v (decode-query-component v) "")]
                (assoc acc dk dv)))
            {}
            (remove str/blank? (str/split qs #"&")))))

(defn- read-bounded-bytes [^InputStream in ^long limit]
  (let [out (ByteArrayOutputStream.)
        buf (byte-array 16384)]
    (loop [total 0]
      (let [n (.read in buf)]
        (if (neg? n)
          (.toByteArray out)
          (let [next-total (+ total n)]
            (when (> next-total limit)
              (throw (ex-info (str "Request body exceeds " limit " bytes")
                              {:reason :payload-too-large :max-bytes limit})))
            (.write out buf 0 n)
            (recur next-total)))))))

(defn- parse-json-object-str
  ([^String s] (parse-json-object-str s true))
  ([^String s allow-blank?]
   (if (str/blank? s)
     (if allow-blank?
       {}
       (throw (ex-info "Expected a JSON object" {:reason :bad-request})))
     (let [parsed (try (check-json-depth! s)
                       (read-json s)
                       (catch clojure.lang.ExceptionInfo e
                         (if (= :bad-request (:reason (ex-data e)))
                           (throw e)
                           (throw (ex-info "Malformed JSON request body" {:reason :bad-request} e))))
                       (catch Exception e
                         (throw (ex-info "Malformed JSON request body" {:reason :bad-request} e)))
                       (catch StackOverflowError e
                         (throw (ex-info "JSON nesting depth exceeded" {:reason :bad-request} e))))]
       (when-not (map? parsed)
         (throw (ex-info "Expected a JSON object request body" {:reason :bad-request})))
       parsed))))

(defn- parse-json-body
  ([req] (parse-json-body req max-json-body-bytes true))
  ([{:keys [body headers]} limit allow-blank?]
   (let [cl (some-> (get headers "content-length") parse-long)]
     (when (and cl (> cl limit))
       (throw (ex-info (str "Request body exceeds " limit " bytes")
                       {:reason :payload-too-large :max-bytes limit}))))
   (cond
     (nil? body) (if allow-blank? {} (throw (ex-info "Expected a JSON object" {:reason :bad-request})))
     (map? body) body
     (string? body) (parse-json-object-str body allow-blank?)
     (bytes? body) (do
                     (when (> (alength ^bytes body) limit)
                       (throw (ex-info (str "Request body exceeds " limit " bytes")
                                       {:reason :payload-too-large :max-bytes limit})))
                     (parse-json-object-str (String. ^bytes body StandardCharsets/UTF_8) allow-blank?))
     (instance? InputStream body)
     (let [bs (read-bounded-bytes body limit)]
       (parse-json-object-str (String. ^bytes bs StandardCharsets/UTF_8) allow-blank?))
     :else (throw (ex-info "Expected a JSON object request body" {:reason :bad-request})))))

(defn- json-response
  ([status data] (json-response status {} data))
  ([status headers data]
   {:status status
    :headers (merge {"content-type" "application/json; charset=utf-8"
                     "cache-control" "no-store"}
                    headers)
    :body (write-json data)}))

(defn- parse-int-param [raw min-val label err-prefix]
  (let [n (cond
            (integer? raw) (when (<= Long/MIN_VALUE raw Long/MAX_VALUE) (long raw))
            (string? raw) (parse-long raw)
            :else nil)]
    (when-not (and n (>= n (long min-val)))
      (throw (ex-info (str err-prefix " " label) {:reason :bad-request})))
    n))

(defn- parse-pos-int [raw label]
  (parse-int-param raw 1 label "Expected a positive integer"))

(defn- parse-non-neg-int [raw label]
  (parse-int-param raw 0 label "Expected a non-negative integer"))

(defn- reason->status [reason]
  (case reason
    :not-found 404
    (:thread-advanced :thread-busy :idempotency-conflict :conflict :revision-conflict :stopped :workspace-mismatch) 409
    (:no-prompt :invalid-arguments :model-required :bad-request) 400
    :payload-too-large 413
    :unauthorized 401
    (:forbidden :policy-disabled) 403
    (:budget-exceeded :rate-limited) 429
    (:unavailable :service-unavailable :busy :reparse-check-unavailable) 503
    nil))

(defn- exception->response [^Throwable e]
  (if (instance? clojure.lang.ExceptionInfo e)
    (let [data (ex-data e)
          reason (:reason data)]
      (if (= :quarantined reason)
        (json-response 403 {:error "quarantined"
                            :message (or (ex-message e)
                                         "This file is quarantined and cannot be viewed or streamed.")})
        (let [status (or (reason->status reason)
                         (when (and (integer? (:status data)) (<= 400 (:status data) 599)) (:status data))
                         400)
              msg (error-message e)
              payload (cond-> {:message msg}
                        reason (assoc :reason (name reason))
                        (contains? data :pending) (assoc :pending (:pending data))
                        (contains? data :id) (assoc :id (:id data))
                        (contains? data :run-id) (assoc :run-id (:run-id data))
                        (contains? data :revision) (assoc :revision (:revision data)))]
          (when (>= status 500)
            (binding [*out* *err*]
              (println "Server" status "error:" msg)))
          (json-response status {:error payload}))))
    (let [msg (error-message e)]
      (binding [*out* *err*]
        (println "Server 500 internal error:" msg))
      (json-response 500 {:error {:message msg
                                  :reason "internal-error"}}))))

(def ^:private scope-rank {:public 0 :client 1 :admin 2})

(defn- authorized? [required-scope auth]
  (let [actual (or (:scope auth) :public)]
    (>= (get scope-rank actual 0) (get scope-rank required-scope 0))))

(defn- header-filename [filename]
  (let [^String fname (str (or filename "download"))
        clean (str/replace fname #"[^ -~]|[\"\\]" "_")]
    (str "attachment; filename=\"" clean "\"; filename*=UTF-8''"
         (str/replace (URLEncoder/encode fname StandardCharsets/UTF_8) "+" "%20"))))

;; ---- Domain helpers ----

(defn- resolve-store [{:keys [context store]}]
  (or store
      (when-let [store-fn (optional-entrypoint context :threads/store)]
        (store-fn context))))

(defn- current-presentation [context]
  ((lookup :llm/public-presentation) context))

(defn- presentation-css-hash [css]
  (let [s (or css "")]
    (if (empty? s)
      "0"
      (subs (fs/sha256-hex s) 0 16))))

(defn- sanitize-presentation [pres]
  (let [h (presentation-css-hash (:css pres))]
    (-> pres
        (dissoc :css :asset-root :assets)
        (assoc :css_url (str "/v1/presentation.css?v=" h)))))

(defn- http-presentation [context]
  (sanitize-presentation (current-presentation context)))

(defn- accepts-gzip? [headers]
  (when-let [ae (get headers "accept-encoding")]
    (boolean
      (some (fn [part]
              (let [[enc & params] (map str/trim (str/split (str/lower-case part) #";"))]
                (when (= "gzip" enc)
                  (let [q-param (some #(when (str/starts-with? % "q=") (str/trim (subs % 2))) params)
                        q (if q-param
                            (try (Double/parseDouble q-param) (catch Exception _ 0.0))
                            1.0)]
                    (pos? q)))))
            (str/split ae #",")))))

(defn- etag-matches? [header-val rep-etag]
  (when (and (string? header-val) (not (str/blank? header-val)) rep-etag)
    (let [trimmed (str/trim header-val)]
      (or (= "*" trimmed)
          (some (fn [part]
                  (= rep-etag (-> (str/trim part) (str/replace #"^W/" ""))))
                (str/split trimmed #","))))))

(defn- loaded-plugins [{:keys [list-plugins]}]
  (if list-plugins
    (mapv #(update % :phases (fn [ps] (mapv name ps))) (list-plugins))
    []))

(defn- collect-scopes [context store thread]
  (let [extensions (or (optional-entrypoint context :chat/extensions) {})
        session-info {:context context :store store :thread thread}]
    (into {}
          (keep (fn [[id {:keys [scope]}]]
                  (when scope
                    (when-let [data (scope session-info)]
                      [id data]))))
          (sort-by key extensions))))

(defn- make-event-stream [context store after-seq filters]
  (let [events (lookup :harness/events)
        auth-principal (:auth-principal filters)
        auth-scope (:auth-scope filters)
        sub-filters (dissoc filters :auth-principal :auth-scope)
        allowed-event? (fn [ev]
                         (if (and (= "search" (:scope ev))
                                  (not= :admin auth-scope))
                           (let [ev-principal (get-in ev [:payload :principal])]
                             (and (some? ev-principal) (= auth-principal ev-principal)))
                           true))
        query-filters (cond-> sub-filters
                        (some? auth-principal) (assoc :auth-principal auth-principal)
                        (some? auth-scope) (assoc :auth-scope auth-scope))
        subscribe! (fn [f] ((:subscribe events) (assoc query-filters :store store :on-event f)))
        reader (fn [emit!]
                 (let [safe-emit! (fn [ev]
                                    (when (allowed-event? ev)
                                      (emit! ev)))
                       cursor (volatile! after-seq)
                       evicted? (volatile! false)
                       replay! (fn [through]
                                 (loop []
                                   (when (and (not @evicted?) (< @cursor through))
                                     (let [res (if-let [events-after (:events-after events)]
                                                 (events-after context store @cursor (assoc query-filters :through through))
                                                 ((:since events) context store @cursor (assoc query-filters :through through)))]
                                       (if (and (map? res) (:evicted? res))
                                         (let [target-cursor (long (or (:latest-seq res) through))]
                                           (vreset! evicted? true)
                                           (vreset! cursor target-cursor)
                                           (emit! {:seq nil
                                                   :scope "stream"
                                                   :type "stream.evicted"
                                                   :payload {:reason "cursor-pruned"
                                                             :cursor target-cursor}}))
                                         (let [page (if (map? res) (:events res) res)]
                                           (doseq [event page]
                                             (safe-emit! event)
                                             (vreset! cursor (:seq event)))
                                           (if (seq page) (recur) (vreset! cursor through))))))))]
                   {:replay! #(replay! ((:latest-cursor events) context store))
                    :dispatch! (fn [{s :seq :as ev}]
                                 (when-not @evicted?
                                   (cond
                                     (nil? s) (safe-emit! ev)
                                     (= s (inc @cursor)) (do (safe-emit! ev) (vreset! cursor s))
                                     (> s @cursor) (replay! s))))}))]
    {:cordis.server/event-stream true :after after-seq :filters sub-filters
     :subscribe! subscribe! :reader reader
     :open! (fn [emit!]
              (let [gate (Object.)
                    {:keys [dispatch! replay!]} (reader emit!)
                    close! (subscribe! #(locking gate (dispatch! %)))]
                (try
                  (locking gate (replay!))
                  close!
                  (catch Throwable e (close!) (throw e)))))}))

;; ---- Core route handlers ----

(defn- handle-health [{:keys [context] :as req}]
  (let [store (resolve-store req)
        runs (lookup :harness/runs)
        events (lookup :harness/events)]
    (json-response 200 {:ok true
                        :owner-id ((:owner-id runs))
                        :cursor (if store ((:latest-cursor events) context store) 0)})))

(defn- computer-use-available? []
  (try
    (boolean (:computer-use-available? (route-cache-entry (lookup :server/routes))))
    (catch Exception _ false)))

(defn- handle-state [{:keys [context] :as req}]
  (let [store (resolve-store req)
        threads (lookup :harness/threads)
        model-fn (optional-entrypoint context :llm/model)
        view ((:view threads) context store nil {:include-meta? true})]
    (json-response 200 (assoc view
                              :model (when model-fn (model-fn context))
                              :presentation (http-presentation context)
                              :computer_use_available (computer-use-available?)))))

(defn- handle-list-threads [{:keys [context query-params] :as req}]
  (let [store (resolve-store req)
        threads (lookup :harness/threads)
        events (lookup :harness/events)
        include-children? (= "true" (get query-params "include_children"))
        include-archived? (contains? #{"1" "true"} (get query-params "include_archived"))
        sql (when store (optional-entrypoint context :threads/sql))
        read-snap (fn []
                    {:cursor ((:latest-cursor events) context store)
                     :rows ((:list threads) context store {:include-children? include-children?
                                                           :include-archived? include-archived?})})
        {:keys [cursor rows]} (if sql (sql store false (fn [_] (read-snap))) (read-snap))]
    (json-response 200 {:threads (mapv (:thread-info threads) rows)
                        :cursor cursor})))

(defn- check-opt! [m k pred expected-desc]
  (let [v (get m k)]
    (when (and (some? v) (not (pred v)))
      (throw (ex-info (str "Expected " (name k) " to be " expected-desc) {:reason :bad-request})))
    v))

(defn- check-opt-string! [m k] (check-opt! m k string? "a string"))
(defn- check-opt-map! [m k] (check-opt! m k map? "a JSON object"))
(defn- check-opt-int! [m k]
  (when-some [v (check-opt! m k #(and (integer? %) (<= Long/MIN_VALUE % Long/MAX_VALUE)) "an integer")]
    (long v)))

(defn- publish-in-tx! [context store events event-fn]
  (let [sql (when store (optional-entrypoint context :threads/sql))
        rec-pub! (:record-and-publish-in-tx! events)]
    (if (and sql rec-pub!)
      (sql store true
           (fn [tx]
             (let [[result ev] (event-fn)]
               (rec-pub! context tx ev)
               result)))
      (let [[result ev] (event-fn)]
        ((:publish! events) context store ev)
        result))))

(defn- handle-create-thread [{:keys [context] :as req}]
  (let [store (resolve-store req)
        body (parse-json-body req)
        threads (lookup :harness/threads)
        events (lookup :harness/events)
        title (or (check-opt-string! body :title) "New conversation")
        thread (publish-in-tx! context store events
                               (fn []
                                 (let [t ((:create! threads) context store title)]
                                   [t {:scope "thread"
                                       :thread-id (:id t)
                                       :type "thread.created"
                                       :payload {:thread ((:thread-info threads) t)}}])))]
    (json-response 201 ((:view threads) context store (:id thread) {:include-meta? true}))))

(defn- handle-get-thread [{:keys [context path-params] :as req}]
  (let [store (resolve-store req)
        id (parse-pos-int (:id path-params) "thread id")
        threads (lookup :harness/threads)
        anchor (when (= :post (:request-method req))
                 (check-opt-map! (parse-json-body req) :search-anchor))]
    (json-response 200 ((:view threads) context store id {:include-meta? true :search-anchor anchor}))))

(defn- handle-update-thread [{:keys [context path-params] :as req}]
  (let [store (resolve-store req)
        id (parse-pos-int (:id path-params) "thread id")
        body (parse-json-body req max-json-body-bytes false)
        threads (lookup :harness/threads)
        events (lookup :harness/events)
        info (publish-in-tx! context store events
                             (fn []
                               (let [updated ((:update! threads) context store id body)
                                     i ((:thread-info threads) updated)]
                                 [i {:scope "thread"
                                     :thread-id id
                                     :type "thread.updated"
                                     :payload {:thread i}}])))]
    (json-response 200 {:thread info})))

(defn- handle-delete-thread [{:keys [context path-params] :as req}]
  (let [store (resolve-store req)
        id (parse-pos-int (:id path-params) "thread id")
        threads (lookup :harness/threads)
        events (lookup :harness/events)
        deleted-tids (or (when-let [sql (optional-entrypoint context :threads/sql)]
                           (try
                             (sql store false
                                  (fn [{:keys [query]}]
                                    (mapv :tid
                                          (query "WITH RECURSIVE tree(tid) AS (
                                                    VALUES (?)
                                                    UNION
                                                    SELECT si.child_thread_id
                                                      FROM subagent_invocations si
                                                      JOIN tree ON si.origin_thread_id = tree.tid
                                                  ) SELECT tid FROM tree"
                                                 id))))
                             (catch Exception e
                               (if (missing-optional-table-error? e "subagent_invocations")
                                 nil
                                 (throw e)))))
                         [id])]
    (publish-in-tx! context store events
                    (fn []
                      ((:delete! threads) context store id)
                      [nil {:scope "thread"
                            :thread-id id
                            :type "thread.deleted"
                            :payload {:id id}}]))
    (when-let [tool-outputs (optional-entrypoint context :harness/tool-outputs)]
      (when-let [cleanup! (:cleanup-threads! tool-outputs)]
        (try (cleanup! context deleted-tids) (catch Exception _ nil))))
    (json-response 200 {:deleted true :id id})))

(defn- handle-fork-thread [{:keys [context path-params] :as req}]
  (let [store (resolve-store req)
        id (parse-pos-int (:id path-params) "thread id")
        body (parse-json-body req)
        turn (parse-non-neg-int (:turn body) "turn")
        title (check-opt-string! body :title)
        threads (lookup :harness/threads)
        events (lookup :harness/events)
        forked (publish-in-tx! context store events
                               (fn []
                                 (let [f ((:fork! threads) context store id turn title)]
                                   [f {:scope "thread"
                                       :thread-id (:id f)
                                       :type "thread.created"
                                       :payload {:thread ((:thread-info threads) f)
                                                 :forked-from id
                                                 :turn turn}}])))]
    (json-response 201 ((:view threads) context store (:id forked) {:include-meta? true}))))

(defn- check-not-quarantined! [context store file-or-uuid]
  ((lookup :llm/check-not-quarantined!) context store file-or-uuid))

(defn- resolve-run-attachments [context store refs]
  (when (seq refs)
    (let [attachments-api (lookup :harness/attachments)
          resolve-fn (:resolve-file attachments-api)]
      (loop [[ref & more] refs
             seen #{}
             out []]
        (if-not ref
          out
          (do
            (check-not-quarantined! context store ref)
            (let [doc (or (resolve-fn context store ref)
                          (throw (ex-info (str "Unknown workspace file: " ref)
                                          {:reason :not-found :attachment ref})))]
              (check-not-quarantined! context store doc)
              (if (contains? seen (:uuid doc))
                (recur more seen out)
                (recur more
                       (conj seen (:uuid doc))
                       (conj out (cond-> (select-keys doc [:uuid :name :path :content-type :byte-size :sha256 :original-path])
                                   (nil? (:original-path doc)) (assoc :original-path (:path doc)))))))))))))

(defn- budget-configured? [context]
  (let [settings (settings-for context)]
    (boolean (some pos-int?
                   [(or (:llm/max-request-budget context) (:llm/max-request-budget settings))
                    (or (:llm/max-active-ms context) (:llm/max-active-ms settings))]))))

(def ^:private max-title-prompt-chars 2000)
(def ^:private max-title-chars 80)

(defn- trim-to-nil [s]
  (when (string? s)
    (let [t (str/trim s)]
      (when (seq t) t))))

(defn- default-thread-title? [title]
  (let [t (some-> title str/trim)]
    (or (nil? t)
        (empty? t)
        (= "new conversation" (str/lower-case t)))))

(defn- clip-codepoints [^String s ^long max-cps]
  (if (<= (.codePointCount s 0 (.length s)) max-cps)
    s
    (subs s 0 (.offsetByCodePoints s 0 max-cps))))

(defn- resolve-title-model [context]
  (or (trim-to-nil (:llm/title-model context))
      (trim-to-nil (:llm/title-model (settings-for context)))
      (trim-to-nil (System/getenv "CORDIS_TITLE_MODEL"))
      (when-let [resolver (optional-entrypoint context :llm/title-model-resolver)]
        (try (trim-to-nil (resolver context)) (catch Exception _ nil)))
      (when-let [model-fn (optional-entrypoint context :llm/model)]
        (try (trim-to-nil (model-fn context)) (catch Exception _ nil)))))

(defn- build-title-messages [^String prompt]
  (let [clipped (clip-codepoints (str/trim prompt) max-title-prompt-chars)]
    [{:role "user"
      :content (str "Write a concise, 3-6 word title for a chat that starts with the following user prompt. "
                    "Output ONLY the title text — no quotes, no markdown, no punctuation at the end, no explanation.\n\n"
                    "User prompt:\n"
                    clipped)}]))

(defn- sanitize-generated-title [raw]
  (when (string? raw)
    (let [first-line (some (fn [line]
                             (let [t (str/trim line)]
                               (when (seq t) t)))
                           (str/split raw #"\R"))
          base (some-> first-line
                       (str/replace #"[\u0000-\u001F\u007F]" " ")
                       (str/replace #"^(?:#+\s*|[-*•]\s*)" "")
                       (str/replace #"(?i)^title\s*:\s*" "")
                       (str/replace #"\s+" " ")
                       str/trim)
          cleaned (when (seq base)
                    (loop [s base, n 0]
                      (let [next-s (-> s
                                       (str/replace #"^[\"'“”‘’*_`]+|[\"'“”‘’*_`]+$" "")
                                       str/trim
                                       (str/replace #"[.:;]+$" "")
                                       str/trim)]
                        (if (or (= next-s s) (>= n 4))
                          next-s
                          (recur next-s (inc n))))))]
      (when (and (seq cleaned)
                 (not (default-thread-title? cleaned)))
        (clip-codepoints cleaned max-title-chars)))))

(defn- prepare-title-context [context title-model]
  (let [base-ctx (-> context
                     (assoc :llm/model-override title-model
                            :llm/stream? false
                            :llm/temperature 0.2
                            :llm/reasoning "minimal"
                            :llm/include-thought-summaries? false
                            ;; Thinking models that floor thinking_level at "low" count internal
                            ;; reasoning tokens against max_output_tokens. 16384 gives ample headroom
                            ;; for thinking + a 3-6 word title without starving visible output.
                            :llm/max-output-tokens 16384
                            :llm/timeout (Duration/ofSeconds 15)
                            :llm/read-timeout (Duration/ofSeconds 20)
                            :llm/idle-timeout (Duration/ofSeconds 15))
                     (dissoc :chat/tools
                             :chat/with-cancel
                             :chat/stopped?
                             :chat/notify!
                             :chat/reserve-inference!
                             :chat/reasoning-delta!
                             :chat/tool-preparing!
                             :chat/image-input?
                             :llm/server-tools
                             :llm/turn-endpoint
                             :llm/turn-request-options
                             :llm/prepared-request-cache
                             :llm/response-format
                             :llm/transient-retries))
        prepared (if-let [prep (optional-entrypoint context :llm/prepare-turn)]
                   (try (prep base-ctx) (catch Exception _ base-ctx))
                   base-ctx)]
    (if-some [ep-ref (:llm/turn-endpoint prepared)]
      (assoc prepared
             :llm/turn-endpoint
             (delay
               (let [ep (if (instance? clojure.lang.IDeref ep-ref) @ep-ref ep-ref)]
                 (if (map? ep)
                   (assoc ep :tools? false :stream? false)
                   ep))))
      prepared)))

(defn- persist-generated-title! [context store thread-id title]
  (let [threads (lookup :harness/threads)
        events (lookup :harness/events)
        sql (when store (optional-entrypoint context :threads/sql))
        rec-pub! (:record-and-publish-in-tx! events)
        apply-update!
        (fn []
          (let [current (try ((:open threads) context store thread-id)
                             (catch clojure.lang.ExceptionInfo e
                               (if (= :not-found (:reason (ex-data e))) nil (throw e))))]
            (when (and current (default-thread-title? (:title current)))
              (let [updated ((:update! threads) context store thread-id {:title title})
                    info ((:thread-info threads) updated)]
                [info {:scope "thread"
                       :thread-id thread-id
                       :type "thread.updated"
                       :payload {:thread info}}]))))]
    (if (and sql rec-pub!)
      (sql store true
           (fn [tx]
             (when-let [[info ev] (apply-update!)]
               (rec-pub! context tx ev)
               info)))
      (when-let [[info ev] (apply-update!)]
        ((:publish! events) context store ev)
        info))))

(defn- generate-and-persist-title! [context store thread-id prompt]
  (try
    (when-let [complete! (optional-entrypoint context :llm/complete!)]
      (let [title-model (resolve-title-model context)
            title-ctx (prepare-title-context context title-model)
            res (complete! title-ctx (build-title-messages prompt) (constantly nil))
            title (sanitize-generated-title (get-in res [:message :content]))]
        (when title
          (persist-generated-title! context store thread-id title))))
    (catch Throwable t
      (when (instance? VirtualMachineError t) (throw t))
      (binding [*out* *err*]
        (println (str "[llm.title-gen] thread=" thread-id " failed: " (error-message t))))
      nil)))

(defn- schedule-title-generation! [context store origin prompt]
  (let [settings (settings-for context)]
    (when (and origin
               (not (str/blank? prompt))
               (default-thread-title? (:title origin))
               (not= "subagent" (:kind origin))
               (= "normal" (or (:visibility origin) "normal"))
               (not (budget-configured? context))
               (not (false? (:llm/auto-title? context)))
               (not (false? (:llm/auto-title? settings)))
               (some? (optional-entrypoint context :llm/complete!)))
      (try
        ((:submit-leased! title-exec-res)
         #(generate-and-persist-title! context store (:id origin) prompt))
        (catch Throwable t
          (when (instance? VirtualMachineError t) (throw t))
          nil)))))

(defn- run-first-turn-hooks!
  "Invoke opt-in `:on-first-turn!` hooks registered on `:chat/extensions` when a
  brand-new thread starts its opening root run. Never dispatches synthetic LLM
  calls by default, never runs on duplicate replays or when a run budget is
  configured, and isolates hook errors so run admission never fails."
  [context store thread-id prompt run]
  (when (and (not (str/blank? prompt))
             (not (budget-configured? context)))
    (when-let [extensions (optional-entrypoint context :chat/extensions)]
      (when (map? extensions)
        (doseq [[_ ext] (sort-by key extensions)
                :let [hook (:on-first-turn! ext)]
                :when (ifn? hook)]
          (try
            (hook {:context context :store store :thread-id thread-id :prompt prompt :run run})
            (catch Exception _ nil)))))))

(defn- admit-and-start! [context store thread-id {:keys [prompt retry? expected-head has-expected-head?
                                                         idempotency-key attachments auth sync?]}]
  (when-let [draining? (:server/draining? context)]
    (when (draining?)
      (throw (ex-info "Server is shutting down" {:reason :service-unavailable :draining true}))))
  (let [threads (lookup :harness/threads)
        runs (lookup :harness/runs)
        events (lookup :harness/events)
        run-auth (when auth {:scope (:scope auth) :principal (:principal auth)})
        run-ctx (cond-> context run-auth (assoc :auth run-auth))
        run-opts (cond-> {} run-auth (assoc :auth run-auth))
        origin ((:open threads) context store thread-id)
        scope (when-not retry? (collect-scopes context store origin))
        att-refs (when (and (not retry?) (seq attachments))
                   (vec attachments))
        resolved-atts (volatile! nil)
        {:keys [run thread duplicate?]}
        ((:admit! runs) run-ctx store
         (cond-> {:thread-id thread-id :prompt prompt :scope scope :expected-head expected-head
                  :has-expected-head? has-expected-head? :idempotency-key idempotency-key :retry? retry?}
           att-refs (assoc :attachment-refs att-refs
                           :resolve-attachments! (fn []
                                                   (let [docs (resolve-run-attachments context store att-refs)]
                                                     (vreset! resolved-atts docs)
                                                     docs)))
           run-auth (assoc :auth run-auth)))]
    (if duplicate?
      (json-response 202 {:run run :duplicate true :cursor ((:latest-cursor events) context store)})
      (let [resp (if sync?
                   (let [{final-run :run final-thread :thread} ((:execute-run! runs) run-ctx store run thread run-opts)
                         view ((:view threads) context store final-thread {:include-meta? true})]
                     (json-response 200 {:run final-run :duplicate false :view view :cursor (:cursor view)}))
                   (do
                     ((:start-async! runs) run-ctx store run thread run-opts)
                     (json-response 202 {:run run :duplicate false :head (:head thread)
                                         :cursor ((:latest-cursor events) context store)})))
            title-seed (cond
                         (not (str/blank? prompt)) prompt
                         (seq @resolved-atts)
                         (let [names (vec (keep (fn [doc]
                                                  (trim-to-nil (:name doc)))
                                                @resolved-atts))]
                           (when (seq names)
                             (str "Attached files: " (str/join ", " names)))))]
        (when (and (not retry?) (nil? (:head origin)))
          (when (not (str/blank? title-seed))
            (schedule-title-generation! run-ctx store origin title-seed))
          (when (not (str/blank? prompt))
            (run-first-turn-hooks! run-ctx store thread-id prompt run)))
        resp))))

(defn- handle-create-run [{:keys [context path-params headers] :as req}]
  (let [store (resolve-store req)
        id (parse-pos-int (:id path-params) "thread id")
        body (parse-json-body req)
        raw-prompt (check-opt-string! body :prompt)
        raw-text (check-opt-string! body :text)
        prompt (or raw-prompt raw-text "")
        attachments (:attachments body)
        _ (when (and (some? attachments)
                     (not (and (sequential? attachments)
                               (every? #(and (string? %) (not (str/blank? %))) attachments))))
            (throw (ex-info "Expected attachments to be an array of workspace file UUIDs or paths"
                            {:reason :bad-request})))
        _ (when (and (str/blank? prompt) (empty? attachments))
            (throw (ex-info "Enter a message or attach a file" {:reason :bad-request})))
        has-head? (contains? body :expected-head)
        expected-head (check-opt-int! body :expected-head)
        idem (or (get headers "idempotency-key") (check-opt-string! body :idempotency-key))]
    (admit-and-start! context store id
                      {:prompt prompt
                       :retry? false
                       :expected-head expected-head
                       :has-expected-head? has-head?
                       :idempotency-key idem
                       :attachments attachments
                       :auth (:auth req)
                       :sync? (boolean (:sync body))})))

(defn- handle-retry-run [{:keys [context path-params headers] :as req}]
  (let [store (resolve-store req)
        id (parse-pos-int (:id path-params) "thread id")
        body (parse-json-body req)
        has-head? (contains? body :expected-head)
        expected-head (check-opt-int! body :expected-head)
        idem (or (get headers "idempotency-key") (check-opt-string! body :idempotency-key))]
    (admit-and-start! context store id
                      {:retry? true
                       :expected-head expected-head
                       :has-expected-head? has-head?
                       :idempotency-key idem
                       :auth (:auth req)
                       :sync? (boolean (:sync body))})))

(defn- handle-list-runs [{:keys [context query-params] :as req}]
  (let [store (resolve-store req)
        runs (lookup :harness/runs)
        thread-id (when-let [t (get query-params "thread_id")] (parse-pos-int t "thread_id"))
        status (get query-params "status")
        limit (if-let [l (get query-params "limit")] (parse-pos-int l "limit") 100)]
    (json-response 200 {:runs ((:list runs) context store {:thread-id thread-id :status status :limit limit})})))

(defn- handle-get-run [{:keys [context path-params] :as req}]
  (let [store (resolve-store req)
        runs (lookup :harness/runs)
        run-id (:id path-params)
        run (or ((:get runs) context store run-id)
                (throw (ex-info (str "Unknown run " run-id) {:reason :not-found})))]
    (json-response 200 {:run run})))

(defn- handle-cancel-run [{:keys [context path-params] :as req}]
  (let [store (resolve-store req)
        runs (lookup :harness/runs)
        run-id (:id path-params)
        _ (or ((:get runs) context store run-id)
              (throw (ex-info (str "Unknown run " run-id) {:reason :not-found})))
        cancelled? ((:cancel! runs) context store run-id)
        updated ((:get runs) context store run-id)]
    (json-response 200 {:cancelled cancelled? :run updated})))

(defn- handle-list-workspace-files [{:keys [context query-params] :as req}]
  (let [store (resolve-store req)
        attachments (lookup :harness/attachments)
        prefix (not-empty (get query-params "prefix"))
        offset (when-let [o (not-empty (get query-params "offset"))] (parse-non-neg-int o "offset"))
        limit (when-let [l (not-empty (get query-params "limit"))] (parse-pos-int l "limit"))]
    (json-response 200 ((:list-files attachments) context store
                        (cond-> {}
                          prefix (assoc :prefix prefix)
                          (some? offset) (assoc :offset offset)
                          (some? limit) (assoc :limit limit))))))

(defn- handle-upload-workspace-file [{:keys [context headers query-params body] :as req}]
  (let [store (resolve-store req)
        attachments (lookup :harness/attachments)
        ctype (get headers "content-type" "")
        rel-path (or (not-empty (get headers "x-workspace-path"))
                     (not-empty (get query-params "path")))
        header-filename (not-empty (get headers "x-filename"))
        query-filename (not-empty (get query-params "filename"))
        filename (when (nil? rel-path)
                   (cond
                     (some? header-filename) header-filename
                     (some? query-filename) (if (workspace/valid-rel-path? query-filename)
                                              query-filename
                                              (workspace/sanitize-upload-filename query-filename))))
        raw-ov (or (not-empty (get query-params "overwrite"))
                   (not-empty (get headers "x-overwrite")))
        overwrite? (case raw-ov
                     nil false
                     "true" true
                     "false" false
                     (throw (ex-info "Expected overwrite to be true or false" {:reason :bad-request})))
        stream (cond
                 (instance? InputStream body) body
                 (bytes? body) (ByteArrayInputStream. ^bytes body)
                 (string? body) (ByteArrayInputStream. (.getBytes ^String body StandardCharsets/UTF_8))
                 :else (throw (ex-info "Expected binary body for workspace file upload"
                                       {:reason :bad-request})))
        uploaded ((:upload! attachments) context store
                  {:name filename
                   :path rel-path
                   :content-type (when-not (str/blank? ctype) ctype)
                   :overwrite? overwrite?
                   :input-stream stream})]
    (json-response 201 uploaded)))

(defn- range-number [digits]
  ;; Numbers beyond Long/MAX_VALUE are larger than every representable file.
  (or (parse-long (str/replace digits #"^0+(?=\d)" "")) Long/MAX_VALUE))

(defn- parse-byte-range [value total]
  ;; We serve single byte ranges. Other units and multipart requests can use
  ;; the complete representation without a multipart encoder.
  (when (and (string? value) (re-find #"(?i)^\s*bytes\s*=" value) (not (str/includes? value ",")))
    (if-let [[_ left right] (re-matches #"(?i)\s*bytes\s*=\s*([0-9]*)-([0-9]*)\s*" value)]
      (let [start (when (seq left) (range-number left))
            end (when (seq right) (range-number right))]
        (cond
          (zero? total) :unsatisfiable
          (nil? start) (if (pos? (or end 0)) {:start (max 0 (- total end)) :end (dec total)} :unsatisfiable)
          (or (>= start total) (and end (< end start))) :unsatisfiable
          :else {:start start :end (min (or end Long/MAX_VALUE) (dec total))}))
      :unsatisfiable)))

(defn- range-file-response
  "Build a 200 or 206 Partial Content response for a local File, honoring HTTP Range headers."
  [{:keys [headers request-method]} {:keys [name content-type byte-size file stream-root stream-current?]}]
  (let [total (long byte-size)
        base-headers {"content-type" content-type
                      "accept-ranges" "bytes"
                      "content-disposition" (header-filename name)
                      "x-content-type-options" "nosniff"
                      "cache-control" "private, no-store"}
        parsed (when-not (or (= :head request-method) (get headers "if-range"))
                 (parse-byte-range (get headers "range") total))]
    (cond
      (= :unsatisfiable parsed)
      {:status 416
       :headers (assoc base-headers
                       "content-range" (str "bytes */" total)
                       "content-length" "0")
       :body nil}

      (map? parsed)
      (let [{:keys [start end]} parsed
            len (inc (- (long end) (long start)))]
        {:status 206
         :headers (assoc base-headers
                         "content-range" (str "bytes " start "-" end "/" total)
                         "content-length" (str len))
         :stream-root stream-root
         :stream-current? stream-current?
         :body {:cordis.server/file-range {:file file :start start :end end :size total}}})

      :else
      {:status 200
       :headers (assoc base-headers "content-length" (str total))
       :stream-root stream-root
       :stream-current? stream-current?
       :body (when-not (= :head request-method) file)})))

(defn- mint-media-token! [req entry ttl]
  (let [bs (byte-array 32)
        _ (.nextBytes media-token-rng bs)
        tok (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs)
        now (System/currentTimeMillis)
        exp (+ now ttl)
        entry (assoc entry :store (resolve-store req) :expires-at-ms exp)
        update-tokens (fn [tokens]
                        (let [live (into {} (filter #(> (:expires-at-ms (val %)) now)) tokens)]
                          (when (>= (count live) 4096)
                            (throw (ex-info "Too many active media grants" {:reason :budget-exceeded})))
                          (assoc live tok entry)))]
    (if-let [grants (:media-grants req)]
      (swap! grants update-tokens)
      (with-server-state (fn [cell] (swap! cell update :media-grants update-tokens))))
    {:token tok :expires-at (str (Instant/ofEpochMilli exp))}))

(defn- resolve-media-token [req tok uuid kind]
  (when (and (string? tok) (= 43 (count tok)))
    (let [entry (if-let [grants (:media-grants req)]
                  (get @grants tok)
                  (with-server-state (fn [cell] (get-in @cell [:media-grants tok]))))]
      (when (and (= kind (:kind entry)) (= uuid (:uuid entry))
                 (> (:expires-at-ms entry) (System/currentTimeMillis))
                 (= (:store entry) (resolve-store req)))
        entry))))

(defn- attachment-scope [{:keys [viewer-grant query-params]} body]
  (or (:scope viewer-grant)
      (let [thread (or (:thread-id body) (get query-params "thread_id"))
            c (or (:case-id body) (get query-params "case_id"))]
        (when (and (some? thread) (some? c))
          (throw (ex-info "Specify at most one of thread_id or case_id" {:reason :bad-request})))
        (cond
          (some? thread) {:thread-id (parse-pos-int thread "thread_id")}
          (some? c) {:case-id (parse-pos-int c "case_id")}
          :else {}))))

(defn- authorized-video [req uuid _scope]
  (let [context (:context req)
        store (resolve-store req)
        _ (check-not-quarantined! context store uuid)
        attachments (lookup :harness/attachments)
        info ((:open-content attachments) context store {:uuid uuid})]
    (check-not-quarantined! context store info)
    (when-not ((:video-attachment? attachments) (:name info) nil)
      (throw (ex-info "Expected a video attachment" {:reason :bad-request})))
    info))

(defn- viewer-path [req preview scope]
  (let [uuid (:uuid preview)
        _ (authorized-video req uuid scope)
        grant (mint-media-token! req {:uuid uuid :scope (or scope {}) :kind :viewer} (* 12 60 60 1000))]
    (str "/video-viewer.html?uuid=" uuid "&t=" (or (:timestamp-ms preview) 0) "#viewer=" (:token grant))))

(defn- http-preview
  ([req preview] (http-preview req preview {}))
  ([req preview scope]
   (let [uuid (:uuid preview)]
     (cond-> (dissoc preview :path :original-path)
       uuid (assoc :content-url (str "/v1/workspace/files/" uuid "/content"))
       (and uuid (= :video (:kind preview))) (assoc :video-viewer-url (viewer-path req preview (or scope {})))))))

(defn- handle-get-workspace-file-content-by-uuid [{:keys [context path-params] :as req}]
  (let [store (resolve-store req)
        attachments (lookup :harness/attachments)
        uuid (:uuid path-params)
        _ (check-not-quarantined! context store uuid)
        info ((:open-content attachments) context store {:uuid uuid})]
    (check-not-quarantined! context store info)
    (range-file-response req info)))

(defn- playback-proxy [{:keys [context] :as req} original]
  (when-let [proxy (optional-entrypoint context :media/proxy-file)]
    (let [info (proxy (assoc context :media/source-path (or (:abs-path original) (:path original)))
                      (resolve-store req) (:uuid original))]
      (when-let [file (:file info)]
        (when-let [snapshot ((:stream-file-info (lookup :harness/attachments)) (.toPath ^java.io.File file))]
          (assoc (merge info snapshot)
                 :proxy-version [file (:stream-version snapshot)]
                 :stream-current? #(and ((:stream-current? original)) ((:stream-current? snapshot)))))))))

(defn- handle-create-media-token [{:keys [path-params] :as req}]
  (let [uuid (:uuid path-params)
        body (parse-json-body req)
        scope (attachment-scope req body)
        original (authorized-video req uuid scope)
        proxy? (true? (:proxy body))
        {:keys [token expires-at]} (mint-media-token! req {:uuid uuid :scope scope :kind :stream
                                                           :stream-version (:stream-version original)
                                                           :proxy? proxy?
                                                           :proxy-version (when proxy? (:proxy-version (playback-proxy req original)))}
                                                    media-token-ttl-ms)]
    (json-response 201 {:token token :url (str "/v1/attachments/" uuid "/stream?mt=" token) :expires-at expires-at})))

(defn- handle-stream-attachment [{:keys [path-params query-params] :as req}]
  (let [uuid (:uuid path-params)]
    (if-let [grant (resolve-media-token req (get query-params "mt") uuid :stream)]
      (let [original (authorized-video req uuid (:scope grant))
            _ (when-not (= (:stream-version grant) (:stream-version original))
                (throw (ex-info "The video was replaced" {:reason :not-found})))
            info (if (:proxy? grant)
                   (let [proxy (playback-proxy req original)]
                     (when-not (and proxy (= (:proxy-version grant) (:proxy-version proxy)))
                       (throw (ex-info "Video proxy unavailable" {:reason :not-found})))
                     proxy)
                   original)]
        (-> (range-file-response req info)
            (assoc-in [:headers "content-disposition"] "inline")))
      (json-response 401 {:error {:message "Invalid or expired media stream token" :reason "unauthorized"}}))))

(defn- handle-get-workspace-file-content-by-path [{:keys [context query-params] :as req}]
  (let [store (resolve-store req)
        attachments (lookup :harness/attachments)
        rel-path (not-empty (get query-params "path"))]
    (when-not rel-path
      (throw (ex-info "Expected a workspace-relative path query parameter" {:reason :bad-request})))
    (check-not-quarantined! context store {:path rel-path})
    (let [info ((:open-content attachments) context store {:path rel-path})]
      (check-not-quarantined! context store info)
      (range-file-response req info))))

(defn- handle-delete-workspace-file [{:keys [context path-params] :as req}]
  (let [store (resolve-store req)
        attachments (lookup :harness/attachments)
        uuid (:uuid path-params)]
    (json-response 200 ((:delete-file! attachments) context store {:uuid uuid}))))

(defn- open-source-response [req context store history body scope]
  (let [anchor (check-opt-map! body :search-anchor)
        text (check-opt-string! body :text)
        raw-op (:op body)
        _ (when (and (some? raw-op) (not (or (string? raw-op) (keyword? raw-op))))
            (throw (ex-info "Expected op to be a string" {:reason :bad-request})))
        _ (when-let [u (or (:uuid body) (:file-uuid body) (:file_uuid body))]
            (check-not-quarantined! context store u))
        _ (when-let [p (:path body)]
            (check-not-quarantined! context store {:path p}))
        open-src (or (optional-entrypoint context :documents/open-source)
                     (throw (ex-info "Source previews are unavailable" {:reason :unavailable})))
        search-source (when anchor
                        (optional-entrypoint context :threads/search-source))
        request (cond-> (dissoc body :search-anchor :search-match)
                  (string? raw-op) (update :op keyword)
                  search-source (assoc :search-match
                                       (search-source context store anchor text)))
        preview (open-src (assoc context :chat/store store) history request)]
    (check-not-quarantined! context store preview)
    (json-response 200 (http-preview req preview scope))))

(defn- handle-open-source [{:keys [context path-params] :as req}]
  (let [store (resolve-store req)
        id (parse-pos-int (:id path-params) "thread id")
        body (parse-json-body req)
        threads (lookup :harness/threads)
        thread ((:open threads) context store id)
        history (((:entrypoint-value context) :threads/history) store thread)]
    (open-source-response req context store history body {:thread-id id})))

(defn- handle-open-workspace-source [{:keys [context] :as req}]
  (let [store (resolve-store req)
        body (parse-json-body req)]
    (open-source-response req context store [] body {})))

(defn- handle-events [{:keys [context headers query-params] :as req}]
  (let [store (resolve-store req)
        raw-after (or (get query-params "after") (get headers "last-event-id"))
        after-seq (if (and raw-after (not (str/blank? raw-after)))
                    (parse-non-neg-int raw-after "after")
                    0)
        scope (not-empty (get query-params "scope"))
        thread-id (when-let [t (not-empty (get query-params "thread_id"))] (parse-pos-int t "thread_id"))
        run-id (not-empty (get query-params "run_id"))]
    {:status 200
     :headers {"content-type" "text/event-stream; charset=utf-8"
               "cache-control" "no-cache, no-store, no-transform"
               "x-accel-buffering" "no"}
     :body (make-event-stream context store after-seq
                              (cond-> {}
                                scope (assoc :scope scope)
                                thread-id (assoc :thread-id thread-id)
                                run-id (assoc :run-id run-id)
                                (get-in req [:auth :principal]) (assoc :auth-principal (get-in req [:auth :principal]))
                                (get-in req [:auth :scope]) (assoc :auth-scope (get-in req [:auth :scope]))
                                (= "true" (get query-params "local_ui"))
                                (assoc :ui-owner ((:owner-id (lookup :harness/runs))))))}))

(def ^:private model-catalog-ttl-ms (* 5 60 1000))

(defn- normalize-provider-url [u]
  (when (string? u)
    (let [trimmed (str/trim u)]
      (when-not (str/blank? trimmed)
        (try
          (let [^java.net.URI uri (java.net.URI/create trimmed)
                scheme (some-> (.getScheme uri) str/lower-case)]
            (if (and (#{"http" "https"} scheme) (.getHost uri))
              (let [root (str scheme "://" (.getRawAuthority uri)
                              (str/replace (or (.getRawPath uri) "") #"/+$" ""))
                    q (when-some [rq (.getRawQuery uri)] (str "?" rq))]
                (str root q))
              (str/replace trimmed #"/+$" "")))
          (catch IllegalArgumentException _
            (str/replace trimmed #"/+$" "")))))))

(defn- model-cache-key [context models-fn]
  (let [provider (optional-entrypoint context :llm/provider)
        settings (settings-for context)
        raw-base-url (or (:llm/base-url settings) "https://openrouter.ai/api/v1")
        norm-base-url (normalize-provider-url raw-base-url)
        endpoints (:llm/endpoints settings)
        ;; Match provider/openai.clj exact lookup on normalized canonical base URL,
        ;; preserving distinction between omitted :key-env (provider default) vs explicit nil.
        ep-cfg (get endpoints (or norm-base-url raw-base-url))
        key-env (if (and (map? ep-cfg) (contains? ep-cfg :key-env))
                  (:key-env ep-cfg)
                  ::default-key-env)
        headers (:headers ep-cfg)]
    [models-fn provider norm-base-url key-env headers]))

(defn- fetch-models-cached [context models-fn force-refresh?]
  (let [cache-key (model-cache-key context models-fn)
        now (System/currentTimeMillis)
        {:keys [entry fresh? leader? waiter]}
        (with-server-state
          (fn [cell]
            (let [cur @cell
                  entry (get-in cur [:model-cache cache-key])
                  fresh? (and entry
                              (not force-refresh?)
                              (< (- now (:fetched-at-ms entry)) model-catalog-ttl-ms))]
              (if fresh?
                {:entry entry :fresh? true}
                (let [p (promise)
                      [prev _] (swap-vals! cell
                                           (fn [st]
                                             (if (contains? (:model-inflight st) cache-key)
                                               st
                                               (assoc-in st [:model-inflight cache-key] p))))
                      leader? (not (contains? (:model-inflight prev) cache-key))]
                  {:entry entry
                   :fresh? false
                   :leader? leader?
                   :waiter (if leader? p (get-in prev [:model-inflight cache-key]))})))))]
    (cond
      fresh?
      (:models entry)

      (not leader?)
      (let [res @waiter]
        (if (contains? res :error)
          (if entry (:models entry) (throw (:error res)))
          (:models res)))

      :else
      (try
        (let [models (models-fn context)
              ts (System/currentTimeMillis)]
          (try
            (with-server-state
              (fn [cell]
                (swap! cell
                       (fn [st]
                         ;; Only populate cache if this exact in-flight promise still owns the slot
                         ;; (prevents writing into a replacement state cell across plugin reload).
                         (if (identical? waiter (get-in st [:model-inflight cache-key]))
                           (update st :model-cache
                                   (fn [m]
                                     (let [m (if (and (>= (count m) 16) (not (contains? m cache-key)))
                                               (let [oldest-k (key (apply min-key #(long (or (:fetched-at-ms (val %)) 0)) m))]
                                                 (dissoc m oldest-k))
                                               m)]
                                       (assoc m cache-key {:models models :fetched-at-ms ts}))))
                           st)))))
            (catch clojure.lang.ExceptionInfo _ nil))
          (deliver waiter {:models models})
          models)
        (catch Throwable t
          (deliver waiter {:error t})
          (if entry
            (:models entry)
            (throw t)))
        (finally
          (try
            (with-server-state
              (fn [cell]
                (swap! cell
                       (fn [st]
                         (if (identical? waiter (get-in st [:model-inflight cache-key]))
                           (update st :model-inflight dissoc cache-key)
                           st)))))
            (catch clojure.lang.ExceptionInfo _ nil)))))))

(defn- handle-list-models [{:keys [context query-params]}]
  (let [models-fn (optional-entrypoint context :llm/models)
        model-fn (optional-entrypoint context :llm/model)
        catalog? (not= "false" (get query-params "catalog"))
        force-refresh? (= "true" (get query-params "refresh"))
        models (cond
                 (not models-fn) []
                 catalog? (fetch-models-cached context models-fn force-refresh?)
                 :else (or (with-server-state
                             (fn [cell] (get-in @cell [:model-cache (model-cache-key context models-fn) :models])))
                           []))]
    (json-response 200 {:models models
                        :model (when model-fn (model-fn context))})))

(defn- handle-set-model [{:keys [context] :as req}]
  (let [body (parse-json-body req)
        model (:model body)
        set-model! (or (optional-entrypoint context :llm/set-model!)
                       (throw (ex-info "Model selection is unavailable" {:reason :unavailable})))]
    (when-not (and (string? model) (not (str/blank? model)))
      (throw (ex-info "Expected a non-blank model id" {:reason :bad-request})))
    (json-response 200 {:model (set-model! context model)})))

(defn- parse-pref-enum [allowed label v]
  (when-not (and (string? v) (contains? allowed v))
    (throw (ex-info (str "Invalid " label "; expected one of " (str/join ", " (sort allowed)))
                    {:reason :bad-request})))
  v)

(defn- parse-pref-hex-color [label v]
  (when-not (string? v)
    (throw (ex-info (str "Expected " label " to be a string") {:reason :bad-request})))
  (let [trimmed (str/trim v)]
    (cond
      (empty? trimmed) ""
      (re-matches #"^#[0-9a-fA-F]{6}$" trimmed) (str/lower-case trimmed)
      :else (throw (ex-info (str "Expected " label " to be empty or #rrggbb") {:reason :bad-request})))))

(defn- parse-pref-text [max-len label v]
  (when-not (string? v)
    (throw (ex-info (str "Expected " label " to be a string") {:reason :bad-request})))
  (let [trimmed (str/trim v)]
    (when (> (.codePointCount trimmed 0 (.length trimmed)) max-len)
      (throw (ex-info (str "Expected " label " to be at most " max-len " characters") {:reason :bad-request})))
    trimmed))

(defn- parse-pref-email [v]
  (let [trimmed (parse-pref-text 160 "officer-email" v)]
    (when (and (seq trimmed) (not (re-matches #"^[^\s@]+@[^\s@]+\.[^\s@]+$" trimmed)))
      (throw (ex-info "Expected officer-email to be empty or a valid email address" {:reason :bad-request})))
    trimmed))

(defn- parse-pref-opt-pos-int [label v]
  (cond
    (nil? v) nil
    (pos-int? v) (long v)
    :else (throw (ex-info (str "Expected " label " to be null or a positive integer") {:reason :bad-request}))))

(defn- parse-pref-bool [label v]
  (when-not (boolean? v)
    (throw (ex-info (str "Expected " label " to be a boolean") {:reason :bad-request})))
  v)

(def ^:private preference-specs
  [[:theme             :ui/theme             #(parse-pref-enum #{"system" "light" "dark"} "theme" %) "light"]
   [:sidebar-art       :ui/sidebar-art       #(parse-pref-enum #{"bronc" "roundup" "justice" "black" "scribe" "willow" "pearl"} "sidebar-art" %) "bronc"]
   [:sidebar-collapsed :ui/sidebar-collapsed #(parse-pref-bool "sidebar-collapsed" %) false]
   [:bg-light          :ui/bg-light          #(parse-pref-hex-color "bg-light" %) ""]
   [:bg-dark         :ui/bg-dark      #(parse-pref-hex-color "bg-dark" %) ""]
   [:density         :ui/density      #(parse-pref-enum #{"comfortable" "compact"} "density" %) "comfortable"]
   [:agent-name      :agent/name      #(parse-pref-text 40 "agent-name" %) "Cordis"]])

(defn- effective-preference-specs [context]
  (let [extra (or (optional-entrypoint context :server/preference-specs) {})]
    (reduce (fn [acc [json-k {:keys [setting-key parse default]}]]
              (let [idx (first (keep-indexed (fn [i [k]] (when (= k json-k) i)) acc))
                    entry [json-k setting-key parse default]]
                (if idx (assoc acc idx entry) (conj acc entry))))
            preference-specs
            (sort-by key extra))))

(defn- read-preferences [context]
  (let [settings (settings-for context)
        specs (effective-preference-specs context)]
    (reduce (fn [acc [json-k setting-k validator default-val]]
              (let [raw (get settings setting-k)
                    clean (if (some? raw)
                            (try (validator raw) (catch clojure.lang.ExceptionInfo _ default-val))
                            default-val)]
                (assoc acc json-k clean)))
            {}
            specs)))

(defn- handle-get-preferences [{:keys [context]}]
  (json-response 200 {:preferences (read-preferences context)}))

(defn- handle-put-preferences [{:keys [context] :as req}]
  (let [set-setting! (or (optional-entrypoint context :settings/set!)
                         (throw (ex-info "Preferences persistence is unavailable" {:reason :unavailable})))
        specs (effective-preference-specs context)
        allowed-keys (set (map first specs))
        body (parse-json-body req max-json-body-bytes false)
        _ (when-let [unknown (seq (remove allowed-keys (keys body)))]
            (throw (ex-info (str "Unknown preference key(s): " (str/join ", " (sort (map name unknown))))
                            {:reason :bad-request})))
        validated (reduce (fn [acc [json-k setting-k validator _]]
                            (if (contains? body json-k)
                              (conj acc [json-k setting-k (validator (get body json-k))])
                              acc))
                          []
                          specs)]
    (doseq [[_ setting-k v] validated]
      (set-setting! [setting-k] v))
    (let [saved (merge (read-preferences context)
                       (into {} (map (fn [[json-k _ v]] [json-k v])) validated))
          events (lookup :harness/events)]
      (when-let [store (resolve-store req)]
        ((:publish! events) context store {:scope "gui"
                                           :durable? false
                                           :type "preferences.updated"
                                           :payload {:preferences saved}}))
      (json-response 200 {:preferences saved}))))

(defn- handle-presentation [{:keys [context]}]
  (json-response 200 (http-presentation context)))

(defn- gzip-bytes ^bytes [^bytes bs]
  (let [out (ByteArrayOutputStream.)]
    (with-open [gz (GZIPOutputStream. out)]
      (.write gz bs))
    (.toByteArray out)))

(defn- handle-presentation-css [{:keys [context headers request-method]}]
  (let [css (or (:css (current-presentation context)) "")
        ^bytes bs (.getBytes ^String css StandardCharsets/UTF_8)
        h (presentation-css-hash css)
        compressible? (>= (alength bs) 1024)
        use-gz? (and compressible? (accepts-gzip? headers))
        raw-etag (str "\"" h "\"")
        rep-etag (if use-gz? (str "\"" h "-gz\"") raw-etag)]
    (if (etag-matches? (get headers "if-none-match") rep-etag)
      {:status 304
       :headers (cond-> {"cache-control" "no-cache"
                         "etag" rep-etag}
                  compressible? (assoc "vary" "Accept-Encoding"))
       :body nil}
      (let [^bytes payload (if use-gz? (gzip-bytes bs) bs)]
        {:status 200
         :headers (cond-> {"content-type" "text/css; charset=utf-8"
                           "cache-control" "no-cache"
                           "etag" rep-etag
                           "x-content-type-options" "nosniff"}
                    compressible? (assoc "vary" "Accept-Encoding")
                    use-gz? (assoc "content-encoding" "gzip")
                    (= :head request-method) (assoc "content-length" (str (alength payload))))
         :body (when-not (= :head request-method) payload)}))))

(defn- handle-list-plugins [{:keys [context]}]
  (json-response 200 {:plugins (loaded-plugins context)}))

(defn- handle-reload-plugins [{:keys [context] :as req}]
  (let [store (resolve-store req)
        body (parse-json-body req)
        events (lookup :harness/events)
        reload! (lookup :llm/reload-plugins!)
        opts (cond-> {:on-reloaded (fn [id]
                                     (when store
                                       ((:publish! events) context store
                                        {:durable? false :scope "plugin" :type "plugin.reloaded"
                                         :payload {:id id}})))
                      :on-error (fn [id e]
                                  (when store
                                    ((:publish! events) context store
                                     {:durable? false :scope "plugin" :type "plugin.reload-failed"
                                      :payload {:id id :message (error-message e)}})))}
               (contains? body :id) (assoc :id (:id body)))
        res (do (with-server-state (fn [cell] (swap! cell assoc :model-cache {})))
                (reload! context opts))
        res (if (map? (:presentation res))
              (update res :presentation sanitize-presentation)
              res)]
    (json-response 200 res)))

(def ^:private max-auth-body-bytes 16384)

(defn- handle-auth-pair [{:keys [server/auth-ops] :as req}]
  (when-not auth-ops
    (throw (ex-info "Pairing endpoint is unavailable in this host" {:reason :unavailable})))
  (let [{:keys [pair-rate-limited record-pair-failure! redeem-ticket! touch-activity!]} auth-ops]
    (if-let [retry-after (pair-rate-limited)]
      (json-response 429 {"retry-after" (str retry-after)}
                     {:error {:message "Too many failed pairing attempts; try again later"
                              :reason "rate-limited"}})
      (let [parsed (try
                     {:ok (parse-json-body req max-auth-body-bytes false)}
                     (catch clojure.lang.ExceptionInfo e
                       (if (= :payload-too-large (:reason (ex-data e)))
                         (throw e)
                         {:error (ex-message e)})))]
        (if-let [err (:error parsed)]
          (do
            (record-pair-failure!)
            (json-response 400 {:error {:message err :reason "bad-request"}}))
          (if-let [session (redeem-ticket! (:ticket (:ok parsed)))]
            (do
              (when touch-activity! (touch-activity!))
              (json-response 200 session))
            (do
              (record-pair-failure!)
              (json-response 401 {:error {:message "Invalid or expired pairing ticket"
                                          :reason "unauthorized"}}))))))))

(defn- handle-auth-tickets [{:keys [server/auth-ops]}]
  (when-not auth-ops
    (throw (ex-info "Ticket endpoint is unavailable in this host" {:reason :unavailable})))
  (let [{:keys [issue-ticket! url touch-activity!]} auth-ops
        ticket-info (issue-ticket! {:scope :client :ttl-seconds 60})
        ticket-url (str url "/#ticket=" (:ticket ticket-info))]
    (when touch-activity! (touch-activity!))
    (json-response 201 (assoc ticket-info :url ticket-url))))

(defn- handle-auth-desktop-session [{:keys [server/auth-ops]}]
  (when-not auth-ops
    (throw (ex-info "Desktop session endpoint is unavailable in this host" {:reason :unavailable})))
  (let [{:keys [issue-desktop-session! touch-activity!]} auth-ops
        session-info (issue-desktop-session!)]
    (when touch-activity! (touch-activity!))
    (json-response 201 session-info)))

;; ---- Core & Reserved route tables ----

(def ^:private core-routes
  [{:method :get :path "/v1/health" :scope :public :handler handle-health}
   {:method :get :path "/v1/state" :scope :client :handler handle-state}
   {:method :get :path "/v1/threads" :scope :client :handler handle-list-threads}
   {:method :post :path "/v1/threads" :scope :client :handler handle-create-thread}
   {:method :get :path "/v1/threads/:id" :scope :client :handler handle-get-thread}
   {:method :patch :path "/v1/threads/:id" :scope :client :handler handle-update-thread}
   {:method :delete :path "/v1/threads/:id" :scope :client :handler handle-delete-thread}
   {:method :post :path "/v1/threads/:id/open" :scope :client :handler handle-get-thread}
   {:method :post :path "/v1/threads/:id/fork" :scope :client :handler handle-fork-thread}
   {:method :post :path "/v1/threads/:id/runs" :scope :client :handler handle-create-run}
   {:method :post :path "/v1/threads/:id/retry" :scope :client :handler handle-retry-run}
   {:method :post :path "/v1/threads/:id/sources/open" :scope :client :handler handle-open-source}
   {:method :get :path "/v1/runs" :scope :client :handler handle-list-runs}
   {:method :get :path "/v1/runs/:id" :scope :client :handler handle-get-run}
   {:method :post :path "/v1/runs/:id/cancel" :scope :client :allow-while-draining? true :handler handle-cancel-run}
   {:method :get :path "/v1/workspace/files" :scope :client :handler handle-list-workspace-files}
   {:method :post :path "/v1/workspace/files" :scope :client :handler handle-upload-workspace-file}
   {:method :get :path "/v1/workspace/files/content" :scope :client :handler handle-get-workspace-file-content-by-path}
   {:method :head :path "/v1/workspace/files/content" :scope :client :handler handle-get-workspace-file-content-by-path}
   {:method :get :path "/v1/workspace/files/:uuid/content" :scope :client :handler handle-get-workspace-file-content-by-uuid}
   {:method :head :path "/v1/workspace/files/:uuid/content" :scope :client :handler handle-get-workspace-file-content-by-uuid}
   {:method :delete :path "/v1/workspace/files/:uuid" :scope :client :handler handle-delete-workspace-file}
   {:method :post :path "/v1/workspace/sources/open" :scope :client :handler handle-open-workspace-source}
   {:method :post :path "/v1/attachments/:uuid/media-token" :media-viewer? true :scope :client :handler handle-create-media-token}
   {:method :get :path "/v1/attachments/:uuid/stream" :scope :public :handler handle-stream-attachment}
   {:method :head :path "/v1/attachments/:uuid/stream" :scope :public :handler handle-stream-attachment}
   {:method :get :path "/v1/events" :scope :client :handler handle-events}
   {:method :get :path "/v1/models" :scope :client :handler handle-list-models}
   {:method :put :path "/v1/model" :scope :client :handler handle-set-model}
   {:method :get :path "/v1/preferences" :scope :client :handler handle-get-preferences}
   {:method :put :path "/v1/preferences" :scope :client :handler handle-put-preferences}
   {:method :get :path "/v1/presentation" :scope :client :handler handle-presentation}
   {:method :get :path "/v1/presentation.css" :scope :public :handler handle-presentation-css}
   {:method :head :path "/v1/presentation.css" :scope :public :handler handle-presentation-css}])

(def ^:private reserved-core-routes
  (index-routes
    (mapv compile-route
          [{:method :post :path "/auth/pair" :scope :public :handler handle-auth-pair}
           {:method :post :path "/auth/tickets" :scope :admin :handler handle-auth-tickets}
           {:method :post :path "/auth/desktop-session" :scope :admin :handler handle-auth-desktop-session}
           {:method :get :path "/v1/plugins" :scope :client :handler handle-list-plugins}
           {:method :post :path "/v1/plugins/reload" :scope :admin :handler handle-reload-plugins}])))

(defn- allow-while-draining? [route method path]
  (or (:allow-while-draining? route)
      (and (= :delete method) (boolean (re-matches #"^/v1/media/voice/sessions/[^/]+$" path)))
      (and (= :post method) (boolean (re-matches #"^/v1/media/voice/sessions/[^/]+/finalize$" path)))))

;; ---- Root Ring-shaped dispatcher ----

(defn- base-handler [{:keys [request-method uri query-string headers auth context] :as raw-req}]
  (try
    (let [method (if (keyword? request-method)
                   request-method
                   (keyword (str/lower-case (name request-method))))
          [path inline-qs] (str/split (or uri "/") #"\?" 2)
          _ (validate-path-encoding! path)
          qs (or query-string inline-qs)
          req (assoc raw-req
                     :request-method method
                     :uri path
                     :query-string qs
                     :query-params (merge (parse-query-string qs) (:query-params raw-req))
                     :headers (normalize-headers headers))
          routes (compiled-routes (lookup :server/routes))
          path-segs (or (split-path path) ::invalid)
          [route path-params] (when-not (= ::invalid path-segs)
                                (or (match-route reserved-core-routes method path-segs)
                                    (match-route routes method path-segs)))
          draining? (when-let [d (:server/draining? context)] (d))]
      (cond
        (and draining? (= :get method) (= "/v1/health" path))
        (json-response 503 {:ok false
                            :draining true
                            :error {:message "Server is shutting down"
                                    :reason "service-unavailable"}})

        (and draining?
             (#{:post :put :patch :delete} method)
             (not (allow-while-draining? route method path)))
        (json-response 503 {:draining true
                            :error {:message "Server is shutting down"
                                    :reason "service-unavailable"}})

        (not route)
        (json-response 404 {:error {:message (str "Not found: " (str/upper-case (name method)) " " path)
                                    :reason "not-found"}})

        :else
        (let [grant (when (:media-viewer? route)
                      (resolve-media-token req (get-in req [:headers "x-cordis-viewer"]) (:uuid path-params) :viewer))]
          (if-not (or grant (authorized? (:scope route) auth))
            (if (or (nil? auth) (= :public (:scope auth)))
              (json-response 401 {:error {:message "Authentication required" :reason "unauthorized"}})
              (json-response 403 {:error {:message "Insufficient scope for this endpoint" :reason "forbidden"}}))
            ((:handler route) (assoc req :path-params path-params :viewer-grant grant))))))
    (catch Throwable e
      (if (instance? Error e)
        (throw e)
        (exception->response e)))))

(defn- in-process-request
  "Convenience helper for tests and embedded callers: calls :server/handler directly
  without sockets and decodes JSON response bodies into :json."
  [context {:keys [method uri body headers auth store query-params] :or {auth {:scope :admin}}}]
  (let [handler (lookup :server/handler)
        resp (handler {:request-method (or method :get)
                       :uri uri
                       :body body
                       :headers (or headers {})
                       :query-params query-params
                       :auth auth
                       :context context
                       :store store})
        ctype (get-in resp [:headers "content-type"] "")]
    (cond-> resp
      (and (string? (:body resp)) (str/includes? ctype "application/json"))
      (assoc :json (read-json (:body resp))))))

{:requires #{:json/read :json/write :json/check-depth! :llm/optional-entrypoint :llm/settings :llm/error-message
             :llm/missing-optional-table-error?
             :llm/check-not-quarantined! :llm/public-presentation :llm/reload-plugins!
             :harness/events :harness/threads :harness/runs :harness/attachments}
 :resources {:llm.server/state {:adapter :state-cell
                                :overlap :overlap-allowed
                                :config {:init {:media-grants {}
                                                :model-cache {}
                                                :model-inflight {}
                                                :routes-cache nil}}}
             :llm.server/title-executor {:adapter :executor
                                         :config {:cached? true
                                                  :name-prefix "Cordis title gen"
                                                  :stop-timeout-ms 500}}}
 :provides {:server/routes core-routes
            :server/handler base-handler
            :server/request in-process-request
            :server/preference-specs {}
            :server/helpers {:json-response json-response
                             :parse-json-body parse-json-body
                             :parse-pos-int parse-pos-int
                             :parse-non-neg-int parse-non-neg-int
                             :parse-pref-text parse-pref-text
                             :parse-pref-enum parse-pref-enum
                             :parse-pref-email parse-pref-email
                             :parse-pref-opt-pos-int parse-pref-opt-pos-int
                             :percent-decode-path percent-decode-path
                             :resolve-store resolve-store
                             :viewer-path viewer-path
                             :http-preview http-preview
                             :authorize-video (fn [req]
                                                (let [info (authorized-video req (get-in req [:path-params :uuid]) (attachment-scope req {}))]
                                                  (assoc info :path (or (:abs-path info) (:path info)))))
                             :parse-query-string parse-query-string
                             :accepts-gzip? accepts-gzip?
                             :etag-matches? etag-matches?
                             :presentation-css-hash presentation-css-hash}}
 :options {:server/routes {:accepts? valid-routes?}
           :server/handler {:accepts? ifn?}
           :server/request {:accepts? ifn?}
           :server/preference-specs {:ownership :disjoint
                                     :entry-accepts? (fn [k v] (and (keyword? k) (map? v)))
                                     :accepts? map?}
           :server/helpers {:accepts? map?}}}
