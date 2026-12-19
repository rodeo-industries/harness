;; Server process lifecycle management: standalone / --owner-eof server runner
;; (parent stdin-pipe lifetime + JSON stdout handshake + graceful drain) and
;; :spawn-ephemeral! helper for spawning a child --owner-eof server.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.fs :as fs])
(import '[java.io BufferedReader File InputStreamReader]
        '[java.net URI]
        '[java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers]
        '[java.nio.charset StandardCharsets]
        '[java.time Duration Instant]
        '[java.util.concurrent CountDownLatch TimeUnit])

(def ^:private lookup (cordis/current-lookup))
(def ^:private plugin-file *file*)
(def ^:private host-config (cordis/current-host-config))
(def ^:private probe-client-res (cordis/current-resource :llm.server-owner/probe-client))

(defn- read-json [s] ((lookup :json/read) s))
(defn- write-json [v] ((lookup :json/write) v))
(defn- optional-entrypoint [ctx k] ((lookup :llm/optional-entrypoint) ctx k))

(defn- canonical-path ^String [p]
  (.getCanonicalPath (io/file p)))

(defn- resolve-effective-workspace [context workspace-root env]
  (some-> (or (not-empty (some-> workspace-root str str/trim))
              (not-empty (some-> (get env "CORDIS_WORKSPACE") str str/trim))
              (not-empty (some-> (:workspace/root context) str str/trim))
              (not-empty (some-> (:workspace/root host-config) str str/trim))
              (not-empty (some-> (System/getenv "CORDIS_WORKSPACE") str str/trim)))
          canonical-path))

(defn- probe-health
  ([url] (probe-health url 1500))
  ([url timeout-ms]
   (try
     ((:with-resource probe-client-res)
      (fn [^HttpClient client]
        (let [req (-> (HttpRequest/newBuilder (URI/create (str (str/replace url #"/+$" "") "/v1/health")))
                      (.timeout (Duration/ofMillis (long timeout-ms)))
                      (.GET)
                      (.build))
              resp (.send client req (HttpResponse$BodyHandlers/ofString))]
          (when (= 200 (.statusCode resp))
            (let [body (read-json (.body resp))]
              (when (:ok body) body))))))
     (catch Exception _ nil))))

(defn- plugin-dir ^File []
  (if-let [d (:llm/plugin-dir host-config)]
    (.getCanonicalFile (io/file d))
    (.getParentFile (.getCanonicalFile (io/file plugin-file)))))

(defn- default-server-command []
  (or (when-let [bin (not-empty (System/getenv "CORDIS_SERVER_BIN"))] [bin])
      (some (fn [name]
              (let [bin (.getCanonicalFile (io/file (plugin-dir) "../../../../bin" name))]
                (when (and (.isFile bin) (.canExecute bin)) [(str bin)])))
            (if (fs/windows-os?) ["cordis-server.exe" "cordis-server.cmd" "cordis-server.bat"] ["cordis-server"]))
      ;; A packaged JVM or Windows checkout can start a child without a shell launcher.
      (let [java (io/file (System/getProperty "java.home") "bin" (if (fs/windows-os?) "java.exe" "java"))
            sqlite-dir (System/getProperty "org.sqlite.lib.path")]
        (into (cond-> [(str java) "--enable-native-access=ALL-UNNAMED"]
                sqlite-dir (conj (str "-Dorg.sqlite.lib.path=" sqlite-dir)))
              ["-cp" (System/getProperty "java.class.path") "clojure.main" "-m" "cordis.main" "cordis/plugins/llm/server-bootstrap"]))))

(defn- default-startup-timeout-ms []
  (if (fs/windows-os?) 90000 20000))

(defn- read-handshake-line [^Process proc timeout-ms]
  (let [reader (BufferedReader. (InputStreamReader. (.getInputStream proc) StandardCharsets/UTF_8))
        result (promise)
        _ (doto (Thread. ^Runnable
                  (fn []
                    (try
                      (loop []
                        (if-let [line (.readLine reader)]
                          (let [trimmed (str/trim line)]
                            (if (str/starts-with? trimmed "{")
                              (do (deliver result (read-json trimmed))
                                  (.transferTo reader (java.io.Writer/nullWriter)))
                              (recur)))
                          (deliver result {:error "Server exited before handshake"})))
                      (catch Exception e
                        (deliver result {:error (or (.getMessage e) "Handshake failed")}))
                      (finally (.close reader))))
                  "Cordis server handshake")
            (.setDaemon true)
            (.start))
        data (deref result timeout-ms {:error "Timed out waiting for server handshake"})]
    (when (:error data)
      (throw (ex-info (:error data)
                      {:reason (or (some-> (:reason data) keyword) :unavailable)})))
    data))

(defn- spawn-server-process! [cmd extra-args {:keys [env inherit-err? timeout-ms]}]
  (let [timeout-ms (or timeout-ms (default-startup-timeout-ms))
        full-cmd (into (vec cmd) extra-args)
        pb (ProcessBuilder. ^java.util.List full-cmd)]
    (.redirectError pb (if inherit-err? java.lang.ProcessBuilder$Redirect/INHERIT
                           java.lang.ProcessBuilder$Redirect/DISCARD))
    (.putIfAbsent (.environment pb) "CORDIS_PLUGIN_PATH" (str (.getParentFile (plugin-dir))))
    (when (seq env)
      (let [e (.environment pb)]
        (doseq [[k v] env]
          (if (some? v) (.put e (str k) (str v)) (.remove e (str k))))))
    (let [proc (.start pb)]
      (try
        (let [info (read-handshake-line proc timeout-ms)]
          (assoc info :process proc))
        (catch Throwable e
          (try (.destroyForcibly proc) (catch Exception _))
          (throw e))))))

(defn- spawn-ephemeral!
  "Spawn a per-client child server tied to parent lifetime via --owner-eof stdin pipe."
  [context {:keys [store-path workspace-root spawn-cmd extra-args env timeout-ms]}]
  (let [timeout-ms (or timeout-ms (default-startup-timeout-ms))
        ws (resolve-effective-workspace context workspace-root env)
        cmd (or spawn-cmd (default-server-command))
        canon-store (when store-path (canonical-path store-path))
        args (into (cond-> ["--owner-eof"]
                     canon-store (into ["--store-path" canon-store])
                     ws (into ["--workspace" ws]))
                   extra-args)
        spawn-env (cond-> (or env {})
                    canon-store (assoc "CORDIS_SERVER_STORE_PATH" canon-store)
                    ws (assoc "CORDIS_WORKSPACE" ws))
        {:keys [url token pid owner-id process]}
        (spawn-server-process! cmd args {:env spawn-env :timeout-ms timeout-ms})]
    {:url url
     :token token
     :pid pid
     :owner-id owner-id
     :process process
     :mode :ephemeral
     :spawned? true
     :stop! (fn []
              (try (.close (.getOutputStream ^Process process)) (catch Exception _))
              (when-not (.waitFor ^Process process 3 TimeUnit/SECONDS)
                (.destroyForcibly ^Process process))
              true)}))

;; ---- Standalone server CLI runner (:app/run for bin/cordis-server & --owner-eof) ----

(defn- require-non-blank-arg [v msg]
  (if (or (nil? v) (str/blank? (str v)))
    (throw (ex-info msg {:reason :bad-request}))
    v))

(defn- parse-cli-args [args]
  (loop [xs (seq args)
         opts {:host "127.0.0.1"
               :port 0
               :allow-non-local? false
               :allowed-hosts []
               :workspace-root nil
               :owner-eof? false
               :print-browser-url? false}]
    (if-not xs
      opts
      (let [[flag & more] xs]
        (cond
          (= flag "--store-path")
          (recur (next more) (assoc opts :store-path (require-non-blank-arg (first more) "Missing SQLite store path")))

          (and (string? flag) (str/starts-with? flag "--store-path="))
          (recur more (assoc opts :store-path (require-non-blank-arg (subs flag 13) "Missing SQLite store path")))

          (= flag "--workspace")
          (recur (next more) (assoc opts :workspace-root (require-non-blank-arg (first more) "Missing workspace path")))

          (and (string? flag) (str/starts-with? flag "--workspace="))
          (recur more (assoc opts :workspace-root (require-non-blank-arg (subs flag 12) "Missing workspace path")))

          (= flag "--host")
          (recur (next more) (assoc opts :host (str/trim (str (require-non-blank-arg (first more) "Missing host after --host")))))

          (= flag "--port")
          (let [raw (first more)
                parsed (when (and (string? raw) (not (str/blank? raw)))
                         (parse-long (str/trim raw)))]
            (when-not (and parsed (<= 0 parsed 65535))
              (throw (ex-info (str "Invalid port after --port: " (pr-str raw)) {:reason :bad-request})))
            (recur (next more) (assoc opts :port (long parsed))))

          (= flag "--allow-non-local") (recur more (assoc opts :allow-non-local? true))

          (= flag "--allowed-host")
          (recur (next more) (update opts :allowed-hosts conj (str/trim (str (require-non-blank-arg (first more) "Missing host after --allowed-host")))))

          (= flag "--owner-eof") (recur more (assoc opts :owner-eof? true))
          (= flag "--print-browser-url") (recur more (assoc opts :print-browser-url? true))
          :else (throw (ex-info (str "Unknown server argument: " flag) {:reason :bad-request})))))))

(defn- resolve-serve-workspace [context workspace-root]
  (or (some-> (not-empty (some-> workspace-root str str/trim)) canonical-path)
      (:workspace/root context)
      (:workspace/root host-config)
      (when-let [ev (:entrypoint-value context)]
        (try (ev :workspace/root) (catch Exception _ nil)))))

(defn- wait-for-boot-sentinel! []
  (when-let [sentinel-path (not-empty (some-> (System/getenv "CORDIS_WAIT_FOR_FILE") str/trim))]
    (let [f (io/file sentinel-path)
          deadline (+ (System/currentTimeMillis) 30000)]
      (while (and (not (.exists f)) (< (System/currentTimeMillis) deadline))
        (Thread/sleep 15))
      (when-not (.exists f)
        (throw (ex-info (str "Timed out waiting for boot sentinel: " sentinel-path)
                        {:reason :timeout :path sentinel-path}))))))

(def ^:private ^"[Ljava.nio.file.CopyOption;" atomic-move-opts
  (into-array java.nio.file.CopyOption
              [java.nio.file.StandardCopyOption/REPLACE_EXISTING
               java.nio.file.StandardCopyOption/ATOMIC_MOVE]))

(def ^:private ^"[Ljava.nio.file.OpenOption;" write-trunc-opts
  (into-array java.nio.file.OpenOption
              [java.nio.file.StandardOpenOption/WRITE
               java.nio.file.StandardOpenOption/TRUNCATE_EXISTING]))

(defn- atomic-move-replace! [^java.nio.file.Path tmp ^java.nio.file.Path target]
  (loop [attempt 0]
    (let [outcome (try
                    (java.nio.file.Files/move tmp target atomic-move-opts)
                    ::ok
                    (catch java.nio.file.FileSystemException e
                      (if (and (not (instance? java.nio.file.AtomicMoveNotSupportedException e))
                               (< attempt 6)
                               (fs/transient-windows-move-error? e))
                        ::retry
                        (throw e))))]
      (when (= ::retry outcome)
        (Thread/sleep (long (min 320 (* 10 (bit-shift-left 1 attempt)))))
        (recur (inc attempt))))))

(defn- write-client-token-file!
  ([token]
   (when-let [tok-path (not-empty (some-> (System/getenv "CORDIS_CLIENT_TOKEN_FILE") str/trim))]
     (write-client-token-file! token tok-path)))
  ([token tok-path]
   (when (and (string? token) (not (str/blank? token)) (string? tok-path) (not (str/blank? tok-path)))
     (let [^java.nio.file.Path target (.toAbsolutePath (.toPath (io/file tok-path)))
           ^java.nio.file.Path parent (or (.getParent target) (.toAbsolutePath (.toPath (io/file "."))))
           ^java.nio.file.Path tmp (java.nio.file.Files/createTempFile
                                     parent
                                     (str "." (.getFileName target) ".tmp-")
                                     ".tok"
                                     (fs/private-file-mode parent "rw-------"))
           ^bytes bs (.getBytes (str token "\n") StandardCharsets/UTF_8)]
       (try
         (when-not (fs/private-access? tmp)
           (fs/apply-private-acl! tmp "rw-------"))
         (when-not (fs/private-access? tmp)
           (throw (ex-info "Refusing to write bearer token without verified owner-only permissions"
                           {:reason :forbidden :path (str tmp)})))
         (java.nio.file.Files/write tmp bs write-trunc-opts)
         (atomic-move-replace! tmp target)
         (catch Throwable t
           (try (java.nio.file.Files/deleteIfExists tmp) (catch Exception _))
           (throw t)))))))

(defn- serve! [context {:keys [host port allow-non-local? allowed-hosts owner-eof?
                               store-path workspace-root print-browser-url?]}]
  (wait-for-boot-sentinel!)
  (let [ws (resolve-serve-workspace context workspace-root)
        context (cond-> context
                  store-path (assoc :threads/path store-path)
                  ws (assoc :workspace/root ws))
        store-fn (optional-entrypoint context :threads/store)
        store (when store-fn (store-fn context))
        runs (lookup :harness/runs)
        start! (lookup :http-server/start!)
        ;; Reconcile any unfinished runs left behind by crashed previous server owners.
        _ (when store ((:reconcile! runs) context store))
        explicit-token (not-empty (System/getenv "CORDIS_SERVER_TOKEN"))
        owner-id ((:owner-id runs))
        pid (.pid (java.lang.ProcessHandle/current))
        shutdown-latch (CountDownLatch. 1)
        cleanup-done (CountDownLatch. 1)
        hook-registered? (atom false)
        unreg-stop! (atom nil)
        server (start! context {:host host
                                :port port
                                :allow-non-local? allow-non-local?
                                :allowed-hosts allowed-hosts
                                :token explicit-token
                                :store store})
        stop-callback (fn []
                        (when-let [mark-draining! (:mark-draining! server)]
                          (try (mark-draining!) (catch Exception _)))
                        (.countDown shutdown-latch)
                        (try
                          (.await cleanup-done 5 TimeUnit/SECONDS)
                          (catch InterruptedException _)))
        shutdown-hook (Thread. ^Runnable stop-callback "Cordis server shutdown")]
    (try
      (let [desktop-session (when-let [issue-desktop! (:issue-desktop-session! server)]
                              (issue-desktop!))
            handshake (cond-> {:url (:url server)
                               :token (:token server)
                               :owner-id owner-id
                               :pid pid
                               :started-at (str (Instant/now))}
                        ws (assoc :workspace-root ws)
                        (:token desktop-session) (assoc :desktop-token (:token desktop-session)))]
        (write-client-token-file! (or (:token desktop-session) (:token server)))
        ;; Emit single JSON handshake line on stdout (never expose token in argv!).
        (println (write-json handshake))
        (flush)
        (when print-browser-url?
          (binding [*out* *err*]
            (println "Browser URL:" ((:browser-url! server)))))
        (if-let [register-stop! (:shutdown/register-stop! context)]
          (let [unreg (register-stop! stop-callback)]
            (when (ifn? unreg) (reset! unreg-stop! unreg)))
          (do
            (.addShutdownHook (Runtime/getRuntime) shutdown-hook)
            (reset! hook-registered? true)))
        (when owner-eof?
          (doto (Thread. ^Runnable
                  (fn []
                    (try
                      (let [buf (byte-array 256)]
                        (while (not (neg? (.read System/in buf)))))
                      (catch Exception _)
                      (finally (.countDown shutdown-latch))))
                  "Cordis server owner-eof")
            (.setDaemon true)
            (.start)))
        (.await shutdown-latch))
      (finally
        (try
          (when-let [unreg @unreg-stop!]
            (try (unreg) (catch Exception _)))
          (when @hook-registered?
            (try (.removeShutdownHook (Runtime/getRuntime) shutdown-hook)
                 (catch IllegalStateException _)))
          ;; Mark draining BEFORE cancelling runs and draining HTTP so clients
          ;; see 503 on /v1/health and never admit work onto a dying server.
          (when-let [mark-draining! (:mark-draining! server)]
            (try (mark-draining!) (catch Exception _)))
          (doseq [{:keys [run-id]} ((:list-active runs))]
            (try ((:cancel! runs) context store run-id) (catch Exception _)))
          (when-let [stop! (:stop! server)]
            (try (stop! 1) (catch Exception _)))
          (finally
            (.countDown cleanup-done)))))
    0))

(defn- serve-main! [context]
  (let [opts (parse-cli-args (:args context))]
    (try
      (serve! context opts)
      (catch clojure.lang.ExceptionInfo e
        (when (= :workspace-mismatch (:reason (ex-data e)))
          (println (write-json {:error (ex-message e) :reason "workspace-mismatch"}))
          (flush))
        (throw e)))))

{:requires #{:json/read :json/write :llm/optional-entrypoint :harness/runs :http-server/start!}
 :resources {:llm.server-owner/probe-client {:adapter :http-client
                                             :config {:connect-timeout-ms 1500
                                                      :follow-redirects :never}}}
 :provides {:server/ownership {:spawn-ephemeral! spawn-ephemeral!
                               :probe-health probe-health
                               :serve-main! serve-main!}}
 :options {:server/ownership {:accepts? map?}}
 :children [{:requires #{:app/run}
             :extends {:app/run {:transform (constantly serve-main!)}}}]}
