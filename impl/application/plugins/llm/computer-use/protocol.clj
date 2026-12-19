;; NDJSON-RPC 2.0 client over stdio for the Cordis computer-use native helper process.
;; Evaluated in a fresh anonymous namespace (no ns declaration); returns a module map.
(require '[clojure.string :as str])
(import '[java.io BufferedWriter ByteArrayOutputStream IOException
                  InputStream OutputStream OutputStreamWriter]
        '[java.nio.charset StandardCharsets]
        '[java.util Timer TimerTask]
        '[java.util.concurrent ConcurrentHashMap TimeUnit]
        '[java.util.concurrent.atomic AtomicBoolean AtomicLong AtomicReference])

(def ^:private max-line-bytes (* 8 1024 1024))
(def ^:private default-call-timeout-ms 15000)

(def ^:private error-code-map
  {-32001 "PERMISSION_DENIED"
   -32002 "STALE_REF"
   -32003 "WINDOW_UNAVAILABLE"
   -32004 "UIPI_BLOCKED"
   -32005 "CAPTURE_TIMEOUT"
   -32006 "POLICY_DENIED"
   -32007 "KILLED"
   -32600 "INVALID_REQUEST"
   -32601 "METHOD_NOT_FOUND"
   -32602 "INVALID_PARAMS"
   -32603 "INTERNAL_ERROR"})

(defn- decode-line-utf8 [^ByteArrayOutputStream out]
  (let [s (.toString out StandardCharsets/UTF_8)]
    (if (str/ends-with? s "\r") (subs s 0 (dec (.length s))) s)))

(defn- make-bounded-line-reader
  "Return a 0-arg fn reading UTF-8 lines from `in` in 16 KiB chunks up to `max-bytes`.
  Returns nil on EOF.
  `:on-oversize` controls behavior when a line exceeds `max-bytes`:
    - `:throw` (default): throw ex-info {:reason :frame-too-large :limit max-bytes}
    - `:truncate`: keep up to `max-bytes` prefix, discard remaining bytes through '\\n',
      and return the prefix with a \" [truncated]\" marker without killing the reader."
  ([^InputStream in ^long max-bytes]
   (make-bounded-line-reader in max-bytes {:on-oversize :throw}))
  ([^InputStream in ^long max-bytes {:keys [on-oversize] :or {on-oversize :throw}}]
   (let [chunk (byte-array 16384)
         ^ints state (int-array 2) ; [0]=pos, [1]=len (mutated only on reader thread)
         truncate? (= on-oversize :truncate)
         handle-oversize! (fn [^ByteArrayOutputStream out ^long pos]
                            (if truncate?
                              (let [room (max 0 (- max-bytes (.size out)))]
                                (when (pos? room) (.write out chunk (int pos) (int room)))
                                true)
                              (throw (ex-info (str "Computer-use helper frame exceeded " max-bytes " bytes")
                                              {:reason :frame-too-large :limit max-bytes}))))]
     (aset state 0 (int 0))
     (aset state 1 (int 0))
     (fn read-line []
       (let [out (ByteArrayOutputStream. 4096)
             append-seg! (fn [oversized? ^long pos ^long seg]
                           (cond
                             oversized? true
                             (> (+ (.size out) seg) max-bytes) (handle-oversize! out pos)
                             :else (do (when (pos? seg) (.write out chunk (int pos) (int seg))) false)))]
         (loop [oversized? false]
           (let [pos (aget state 0)
                 len (aget state 1)]
             (if (< pos len)
               (let [nl (loop [i pos]
                          (cond
                            (>= i len) -1
                            (== (aget chunk i) (byte 10)) i
                            :else (recur (inc i))))]
                 (if (>= nl 0)
                   (let [over? (append-seg! oversized? pos (- nl pos))]
                     (aset state 0 (int (inc nl)))
                     (if over?
                       (str (decode-line-utf8 out) " [truncated]")
                       (decode-line-utf8 out)))
                   (let [over? (append-seg! oversized? pos (- len pos))]
                     (aset state 0 (int 0))
                     (aset state 1 (int 0))
                     (recur over?))))
               (let [n (.read in chunk)]
                 (if (neg? n)
                   (cond
                     oversized? (str (decode-line-utf8 out) " [truncated]")
                     (pos? (.size out)) (decode-line-utf8 out)
                     :else nil)
                   (do
                     (aset state 0 (int 0))
                     (aset state 1 (int n))
                     (recur oversized?))))))))))))

(defn- normalize-rpc-error [err]
  (let [code (:code err)
        sym (or (get-in err [:data :error_code])
                (get error-code-map code)
                "DRIVER_ERROR")
        msg (or (:message err) (str "Computer-use helper error (" sym ")"))]
    {:ok? false
     :error_code sym
     :code code
     :message msg
     :data (:data err)}))

(defn- start-stdio-client
  "Wrap an already-started Process (or map of {:stdin :stdout :stderr :alive? :destroy! :pid})
  in a thread-safe NDJSON-RPC 2.0 client.
  `opts` keys:
    :read-json, :write-json (required)
    :on-notification (fn [method params])
    :on-close        (fn [reason])
    :on-stderr       (fn [line])"
  [transport {:keys [read-json write-json on-notification on-close on-stderr]}]
  (let [in ^InputStream (:stdout transport)
        ^OutputStream raw-out (:stdin transport)
        out (BufferedWriter. (OutputStreamWriter. raw-out StandardCharsets/UTF_8))
        ^InputStream err-stream (:stderr transport)
        read-line (make-bounded-line-reader in max-line-bytes)
        pending (ConcurrentHashMap.)
        next-id (AtomicLong. 0)
        closed? (AtomicBoolean. false)
        write-lock (Object.)
        watchdog-ref (AtomicReference. nil)
        ensure-watchdog! (fn ^Timer []
                           (or ^Timer (.get watchdog-ref)
                               (let [t (Timer. "Cordis computer-use write-watchdog" true)]
                                 (if (.compareAndSet watchdog-ref nil t)
                                   (do
                                     (when (.get closed?)
                                       (try (.cancel t) (catch Throwable _)))
                                     t)
                                   (do
                                     (try (.cancel t) (catch Throwable _))
                                     ^Timer (.get watchdog-ref))))))
        terminate! (fn terminate!
                     ([reason] (terminate! reason false))
                     ([reason force?]
                      (when (.compareAndSet closed? false true)
                        (when-let [^Timer t (.getAndSet watchdog-ref nil)]
                          (try (.cancel t) (catch Throwable _)))
                        (doseq [[_ p] (seq pending)]
                          (deliver p {:ok? false :error_code "DRIVER_CLOSED" :message reason}))
                        (.clear pending)
                        ;; Destroy child directly (without acquiring write-lock or closing streams first)
                        ;; so any blocked write/read unblocks via OS pipe close before stream cleanup.
                        (let [destroy-fn (or (when force? (:destroy-forcibly! transport))
                                             (:destroy! transport)
                                             (:destroy-forcibly! transport))]
                          (when destroy-fn
                            (try (destroy-fn) (catch Throwable _))))
                        (try (.close raw-out) (catch Throwable _))
                        (try (.close in) (catch Throwable _))
                        (when err-stream
                          (try (.close err-stream) (catch Throwable _)))
                        (when on-close
                          (try (on-close reason) (catch Throwable _))))))
        close! (fn
                 ([] (terminate! "Computer-use helper process closed." false))
                 ([reason] (terminate! (or reason "Computer-use helper process closed.") false))
                 ([reason force?] (terminate! (or reason "Computer-use helper process closed.") (boolean force?))))
        _ (doto (Thread.
                  ^Runnable
                  (fn []
                    (try
                      (loop []
                        (when-not (.get closed?)
                          (let [line (read-line)]
                            (if (nil? line)
                              (terminate! "Computer-use helper exited unexpectedly (EOF).")
                              (do
                                (when-not (str/blank? line)
                                  (let [msg (try (read-json line)
                                                 (catch Exception e
                                                   {:parse-error (ex-message e)}))]
                                    (cond
                                      (:parse-error msg)
                                      (when on-stderr
                                        (try (on-stderr (str "Invalid JSON from helper: " (:parse-error msg)))
                                             (catch Throwable _)))

                                      (some? (:id msg))
                                      (when-let [p (.remove pending (:id msg))]
                                        (if-let [err (:error msg)]
                                          (deliver p (normalize-rpc-error err))
                                          (deliver p {:ok? true :result (:result msg)})))

                                      (string? (:method msg))
                                      (when on-notification
                                        (try (on-notification (:method msg) (:params msg))
                                             (catch Throwable _)))

                                      (:error msg)
                                      (when on-stderr
                                        (try (on-stderr (str "JSON-RPC error without id from helper: "
                                                             (or (get-in msg [:error :message])
                                                                 (pr-str (:error msg)))))
                                             (catch Throwable _))))))
                                (recur))))))
                      (catch Throwable t
                        (terminate! (str "Computer-use helper reader failed: " (or (ex-message t) (.getSimpleName (class t))))))))
                  "Cordis computer-use RPC reader")
            (.setDaemon true)
            (.start))
        _ (when err-stream
            (let [read-err (make-bounded-line-reader err-stream 65536 {:on-oversize :truncate})]
              (doto (Thread.
                      ^Runnable
                      (fn []
                        (try
                          (loop []
                            (when-let [line (read-err)]
                              (when on-stderr
                                (try (on-stderr line) (catch Throwable _)))
                              (recur)))
                          (catch Throwable _)))
                      "Cordis computer-use stderr")
                (.setDaemon true)
                (.start))))]
    {:pid (:pid transport)
     :alive? (fn [] (and (not (.get closed?)) (boolean ((:alive? transport)))))
     :call!
     (fn call!
       ([method params] (call! method params {}))
       ([method params {:keys [timeout-ms stopped?] :or {timeout-ms default-call-timeout-ms}}]
        (cond
          (.get closed?)
          (throw (ex-info "Computer-use helper is closed" {:error_code "DRIVER_CLOSED"}))

          (and stopped? (stopped?))
          {:ok? false :error_code "CANCELLED" :message "The turn was stopped."}

          :else
          (let [id (.incrementAndGet next-id)
                p (promise)
                payload (write-json {:jsonrpc "2.0" :id id :method method :params (or params {})})
                timeout-ms (max 1 (long timeout-ms))
                deadline (+ (System/nanoTime) (.toNanos TimeUnit/MILLISECONDS timeout-ms))
                write-done? (AtomicBoolean. false)
                write-abort (AtomicReference. nil)
                abort-write! (fn [code msg]
                               (when (.compareAndSet write-done? false true)
                                 (.set write-abort {:ok? false :error_code code :message msg})
                                 (terminate! msg true)))
                ^TimerTask wd-task (proxy [TimerTask] []
                                     (run []
                                       (cond
                                         (.get write-done?) (.cancel ^TimerTask this)
                                         (and stopped? (stopped?))
                                         (do (.cancel ^TimerTask this)
                                             (abort-write! "CANCELLED" "The turn was stopped."))
                                         (>= (System/nanoTime) deadline)
                                         (do (.cancel ^TimerTask this)
                                             (abort-write! "TIMEOUT"
                                                           (str "Computer-use helper timed out writing " method " after " timeout-ms "ms."))))))]
            (.put pending id p)
            (when-not (.get closed?)
              (try
                (let [^Timer wd (ensure-watchdog!)]
                  (if stopped?
                    (.schedule wd wd-task (long (min 20 timeout-ms)) (long 20))
                    (.schedule wd wd-task (long timeout-ms))))
                (catch IllegalStateException _ nil)))
            (let [write-outcome
                  (try
                    (locking write-lock
                      (cond
                        (.get write-abort) (.get write-abort)

                        (.get closed?)
                        (do (.remove pending id)
                            (throw (ex-info "Computer-use helper is closed" {:error_code "DRIVER_CLOSED"})))

                        (and stopped? (stopped?))
                        (do (.remove pending id)
                            {:ok? false :error_code "CANCELLED" :message "The turn was stopped."})

                        :else
                        (do (.write out ^String payload)
                            (.write out "\n")
                            (.flush out)
                            (or (.get write-abort) :written))))
                    (catch IOException e
                      (.remove pending id)
                      (if-let [aborted (.get write-abort)]
                        aborted
                        (do
                          (close! (str "Failed writing to computer-use helper: " (ex-message e)) true)
                          (throw (ex-info (str "Computer-use helper write failed: " (ex-message e))
                                          {:error_code "DRIVER_CLOSED"} e)))))
                    (finally
                      (.set write-done? true)
                      (.cancel wd-task)))]
              (if (not= :written write-outcome)
                (do (.remove pending id)
                    write-outcome)
                (try
                  (loop []
                    (let [rem-ms (max 1 (.toMillis TimeUnit/NANOSECONDS (- deadline (System/nanoTime))))
                          wait-ms (if stopped? (min 20 rem-ms) rem-ms)
                          res (deref p wait-ms ::waiting)]
                      (cond
                        (not= res ::waiting) res
                        (and stopped? (stopped?))
                        {:ok? false :error_code "CANCELLED" :message "The turn was stopped."}
                        (>= (System/nanoTime) deadline)
                        {:ok? false :error_code "TIMEOUT"
                         :message (str "Computer-use helper timed out on " method " after " timeout-ms "ms.")}
                        (.get closed?)
                        {:ok? false :error_code "DRIVER_CLOSED" :message "Computer-use helper closed during call."}
                        :else (recur))))
                  (finally
                    (.remove pending id)))))))))
     :close! close!}))

{:error-code-map     error-code-map
 :normalize-rpc-error normalize-rpc-error
 :start-stdio-client start-stdio-client}
