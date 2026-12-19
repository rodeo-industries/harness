(require '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.fs :as fs]
         '[cordis.workspace :as workspace])
(import '[java.io ByteArrayOutputStream File IOException InputStream PushbackReader]
        '[java.nio.charset StandardCharsets]
        '[java.nio.file Files]
        '[java.util Base64 Locale]
        '[java.util.concurrent TimeUnit])

(def ^:private lookup (cordis/current-lookup))
(def ^:private host-config (cordis/current-host-config))
(defn- optional-entrypoint [ctx name] ((lookup :llm/optional-entrypoint) ctx name))
(defn- check-argument-specs! [specs] ((lookup :llm/check-argument-specs!) specs))

(def ^:private output-limit (* 32 1024))
(def ^:private image-limit (* 4 1024 1024))
(def ^:private default-timeout-ms 30000)
(def ^:private max-timeout-ms 600000)
(def ^:private active-procs-res (cordis/current-resource :llm.tools/active-procs))

(defn- cleanup-proc! [proc]
  (try (when-let [d (:destroy! proc)] (d)) (catch Exception _))
  (try (when-let [w (:wait-for proc)] (w 1000)) (catch Exception _))
  (try (when-let [c (:close! proc)] (c)) (catch Exception _)))

(defn- register-active-proc! [proc]
  (let [cell (try
               ((:with-resource active-procs-res)
                (fn [st]
                  (swap! st assoc-in [:procs proc] (fn [_] (cleanup-proc! proc)))
                  st))
               (catch Throwable _ nil))]
    [proc cell]))

(defn- unregister-active-proc! [[proc cell]]
  (when cell
    (try (swap! cell (fn [m] (when (map? m) (update m :procs dissoc proc))))
         (catch Throwable _ nil)))
  nil)

(defn- validate-timeout-ms! [timeout-ms label]
  (when-not (and (integer? timeout-ms)
                 (not (instance? clojure.lang.BigInt timeout-ms))
                 (pos? timeout-ms)
                 (<= timeout-ms max-timeout-ms))
    (throw (ex-info (str "Expected a positive integer <= " max-timeout-ms " for :timeout-ms in " label)
                    {:timeout-ms timeout-ms :max-timeout-ms max-timeout-ms})))
  (long timeout-ms))

(def ^:private windows-base-env
  #{"PATH" "HOME" "TMPDIR" "TMP" "TEMP" "LANG" "LANGUAGE"
    "SYSTEMROOT" "WINDIR" "COMSPEC" "PATHEXT" "USERPROFILE"
    "APPDATA" "LOCALAPPDATA" "HOMEDRIVE" "HOMEPATH"
    "PROGRAMFILES" "PROGRAMFILES(X86)" "PROGRAMDATA"
    "OS" "NUMBER_OF_PROCESSORS" "PROCESSOR_ARCHITECTURE"})

(def ^:private forbidden-env-names
  #{"BASH_ENV" "ENV" "SHELLOPTS" "BASHOPTS" "PS4"
    "CDPATH" "GLOBIGNORE" "CORDIS_SANDBOX_POLICY" "CORDIS_SECRETS_KEY"})

(defn- forbidden-env-var? [k]
  (let [up (.toUpperCase (str k) Locale/ROOT)]
    (or (contains? forbidden-env-names up)
        (str/starts-with? up "BASH_FUNC_")
        (str/starts-with? up "DYLD_")
        (str/starts-with? up "LD_"))))

(defn- sanitize-env [env-map]
  (into {} (remove (fn [[k _]] (forbidden-env-var? k))) (or env-map {})))

(defn- tool-env
  ([] (tool-env (System/getenv) (fs/windows-os?)))
  ([env-map win?]
   (sanitize-env
     (if win?
       (into {} (filter (fn [[k _]]
                          (let [up (.toUpperCase (str k) Locale/ROOT)]
                            (or (windows-base-env up) (str/starts-with? up "LC_")))))
             env-map)
       (let [allowed #{"PATH" "HOME" "TMPDIR" "TMP" "TEMP" "LANG" "LANGUAGE"}]
         (into {} (filter (fn [[k _]] (or (allowed k) (str/starts-with? k "LC_")))) env-map))))))

(defn- system-dir? [^File dir]
  (when dir
    (let [helpers (try (lookup :sandbox/helpers) (catch Exception _ nil))
          core-fn (when (map? helpers) (:system-dir? helpers))]
      (if (ifn? core-fn)
        (boolean (core-fn dir))
        (workspace/system-dir? dir)))))

(defn- executable-file? [^File f win?]
  (and f (.isFile f) (or win? (.canExecute f))))

(defn- resolve-executable ^File [cmd env]
  (when (and (string? cmd) (not (str/blank? cmd)))
    (let [win? (fs/windows-os?)
          has-win-ext? (boolean (re-find #"(?i)\.(exe|com)$" cmd))
          exts (if win?
                 (if has-win-ext? [""] [".exe" ".com" ""])
                 [""])
          f (io/file cmd)]
      (if (or (.isAbsolute f) (str/includes? cmd File/separator) (str/includes? cmd "/"))
        (let [abs (.getAbsoluteFile f)]
          (some (fn [^String ext]
                  (let [cand (if (empty? ext) abs (io/file (str (.getPath abs) ext)))]
                    (when (executable-file? cand win?) cand)))
                exts))
        (let [raw-path (or (get env "PATH")
                           (some (fn [[k v]]
                                   (when (= "path" (.toLowerCase (str k) Locale/ROOT))
                                     v))
                                 env)
                           (System/getenv "PATH")
                           "")
              sep (if win? #";" #":")]
          (first
            (for [entry (str/split raw-path sep)
                  :let [dir (-> entry str/trim (str/replace #"^\"|\"$" ""))]
                  :when (not (str/blank? dir))
                  ext exts
                  :let [cand (io/file dir (str cmd ext))]
                  :when (executable-file? cand win?)]
              (.getAbsoluteFile cand))))))))

(defn- runtime-root-dir? [^File dir]
  (and dir
       (.isDirectory dir)
       (not (system-dir? dir))
       (boolean
         (some (fn [^String marker] (.exists (io/file dir marker)))
               ["pyvenv.cfg" "lib" "lib64" "Lib" "DLLs" "include" "node_modules" "program" "Frameworks" "Contents"]))))

(defn- root-for-binary [^File exe]
  (when exe
    (let [parent (.getParentFile exe)
          pname (some-> parent .getName str/lower-case)
          grandparent (when parent (.getParentFile parent))
          gname (some-> grandparent .getName str/lower-case)]
      (cond
        (and (= "macos" pname) (= "contents" gname) (some? (.getParentFile grandparent)))
        (let [app-dir (.getParentFile grandparent)]
          (if (system-dir? app-dir) exe app-dir))

        (and (#{"bin" "sbin" "scripts" "program"} pname) (runtime-root-dir? grandparent))
        grandparent

        (runtime-root-dir? parent)
        parent

        :else exe))))

(defn- runtime-exec-paths [^File exe]
  (let [abs (.getAbsoluteFile exe)
        canon (try (.getCanonicalFile abs) (catch IOException _ abs))]
    (vec (distinct (keep identity [abs canon (root-for-binary abs) (root-for-binary canon)])))))

(defn- drain! [^InputStream pipe ^ByteArrayOutputStream out limit]
  (with-open [in pipe]
    (let [buf (byte-array 8192)]
      (loop []
        (let [n (.read in buf)]
          (when (pos? n)
            ;; An extra byte records truncation in the same snapshot as the data.
            (.write out buf 0 (min n (- (inc limit) (.size out))))
            (recur)))))))

(defn- capture [pipe limit]
  (let [out (ByteArrayOutputStream.)
        done (promise)
        read! (fn []
                (try
                  (drain! pipe out limit)
                  (deliver done :eof)
                  (catch IOException e (deliver done e))))]
    (doto (Thread. ^Runnable read! "Cordis tool output") (.setDaemon true) (.start))
    {:pipe pipe :done done :out out}))

(defn- output-text [^bytes bytes]
  (String. bytes 0 (int (min (alength bytes) output-limit)) StandardCharsets/UTF_8))

(defn- supervise [proc deadline stopped? stdout stderr]
  (let [pipes [(:done stdout) (:done stderr)]
        completed? (volatile! false)
        alive? (:alive? proc)
        exit-code (:exit-code proc)
        destroy! (:destroy! proc)
        wait-for (:wait-for proc)]
    (try
      (loop []
        (cond
          (stopped?) "cancelled"
          (>= (System/nanoTime) deadline) "timed_out"
          (and (not (alive?)) (every? realized? pipes))
          (do (vreset! completed? true)
              (cond (some #(instance? IOException @%) pipes) "output_error"
                    (zero? (or (exit-code) -1)) "succeeded"
                    :else "failed"))
          :else
          (let [rem-ms (max 1 (long (quot (- deadline (System/nanoTime)) 1000000)))
                slice-ms (min 50 rem-ms)]
            (cond
              (alive?)
              (if wait-for
                (wait-for slice-ms)
                (Thread/sleep slice-ms))

              (not (realized? (:done stdout)))
              (deref (:done stdout) slice-ms nil)

              :else
              (deref (:done stderr) slice-ms nil))
            (recur))))
      (finally
        (when-not @completed?
          (try (destroy!) (catch Exception _))
          (when wait-for
            (try (wait-for 2000) (catch Exception _)))
          ;; Orphaned writers can retain a pipe. Return the bytes collected so far.
          (doseq [{:keys [done pipe]} [stdout stderr]]
            (when-not (deref done 75 nil)
              (try (.close ^InputStream pipe) (catch IOException _)))))))))

(defn- image-result [result ^bytes bytes]
  (let [header (map #(bit-and 255 %) (take 8 bytes))
        mime (cond (= [137 80 78 71 13 10 26 10] header) "image/png"
                   (= [255 216 255] (take 3 header)) "image/jpeg")]
    (cond
      (:stdout_truncated result) (assoc result :status "output_error" :message "Image exceeded 4 MiB")
      mime (assoc result :image-url (str "data:" mime ";base64," (.encodeToString (Base64/getEncoder) bytes)))
      :else (assoc result :status "output_error" :message "Expected PNG or JPEG image data"))))

(def ^:private sandbox-copy-keys [:network :workspace-access :cwd :work-dir :timeout-ms])
(def ^:private sandbox-bool-keys [:allow-subprocesses? :allow-file-issue-extension? :allow-libreoffice-ipc? :scope-bin-file?])
(def ^:private sandbox-vector-keys
  [:read-paths :write-paths :exec-paths :read-literals :allow-mach-services :allow-iokit-classes])

(defn- merge-sandbox-opts [& maps]
  (reduce
    (fn [acc m]
      (if-not (map? m)
        acc
        (let [acc (reduce (fn [a k] (if (contains? m k) (assoc a k (get m k)) a)) acc sandbox-copy-keys)
              acc (reduce (fn [a k] (if (contains? m k) (assoc a k (boolean (get m k))) a)) acc sandbox-bool-keys)
              acc (cond-> acc (seq (:limits m)) (update :limits merge (:limits m)))]
          (reduce (fn [a k]
                    (if (seq (get m k))
                      (update a k #(vec (distinct (concat % (keep identity (get m k))))))
                      a))
                  acc
                  sandbox-vector-keys))))
    {}
    maps))

(defn- resolve-entrypoint [context k]
  ;; Trusted llm/tools uses its own host lookup first so sanitized tool-ctx (which blocks
  ;; :sandbox/* from untrusted tool code) never prevents llm/tools from spawning in the sandbox.
  (or (try (lookup k) (catch Exception _ nil))
      (when context (optional-entrypoint context k))))

(defn- build-spawn-spec [^File bin prefix env argv sandbox-opts context]
  (let [win? (fs/windows-os?)
        bin-abs (.getAbsoluteFile bin)
        clean-env (sanitize-env env)]
    (when-not (.isFile bin-abs)
      (throw (ex-info (str "Missing tool executable " bin-abs) {:tool-status "launch_error"})))
    (when (and (empty? prefix) (not win?) (not (.canExecute bin-abs)))
      (throw (ex-info (str "Tool executable is not executable: " bin-abs) {:tool-status "launch_error"})))
    (let [interp (when (seq prefix) (resolve-executable (first prefix) clean-env))
          _ (when (and (seq prefix) (nil? interp))
              (throw (ex-info (str "Missing runtime executable " (first prefix)) {:tool-status "launch_error"})))
          cmd-prefix (if (seq prefix)
                       (assoc (vec prefix) 0 (.getAbsolutePath interp))
                       [])
          command (into (conj cmd-prefix (.getAbsolutePath bin-abs)) argv)
          bin-dir (.getParentFile bin-abs)
          bin-sys? (system-dir? bin-dir)
          merged (merge-sandbox-opts sandbox-opts)
          scope-file? (or bin-sys? (boolean (:scope-bin-file? merged)))
          auto-exec (concat (when interp (runtime-exec-paths interp))
                            (if scope-file? [bin-abs] [bin-dir bin-abs]))
          auto-read (if scope-file? [bin-abs] [bin-dir])
          allow-sub? (if (contains? merged :allow-subprocesses?)
                       (boolean (:allow-subprocesses? merged))
                       (empty? prefix))
          cwd (cond
                (contains? merged :cwd) (:cwd merged)
                scope-file? nil
                :else bin-dir)
          sandbox (cond-> {:network (or (:network merged) :none)
                           :read-paths (vec (distinct (concat auto-read (:read-paths merged))))
                           :write-paths (vec (distinct (keep identity (:write-paths merged))))
                           :exec-paths (vec (distinct (concat auto-exec (:exec-paths merged))))
                           :read-literals (vec (distinct (keep identity (:read-literals merged))))
                           :allow-subprocesses? allow-sub?}
                    (contains? merged :workspace-access) (assoc :workspace-access (:workspace-access merged))
                    (contains? merged :allow-file-issue-extension?) (assoc :allow-file-issue-extension? (boolean (:allow-file-issue-extension? merged)))
                    (contains? merged :allow-libreoffice-ipc?) (assoc :allow-libreoffice-ipc? (boolean (:allow-libreoffice-ipc? merged)))
                    (:work-dir merged) (assoc :work-dir (:work-dir merged))
                    (seq (:allow-mach-services merged)) (assoc :allow-mach-services (:allow-mach-services merged))
                    (seq (:allow-iokit-classes merged)) (assoc :allow-iokit-classes (:allow-iokit-classes merged))
                    (seq (:limits merged)) (assoc :limits (:limits merged)))
          policy (resolve-entrypoint context :sandbox/policy)]
      (cond-> {:command command
               :cwd cwd
               :env clean-env
               :stdin :null
               :stderr :pipe
               :sandbox sandbox}
        policy (assoc :policy policy)))))

(defn- spawn-sandboxed! [spec context]
  (let [spawn! (resolve-entrypoint context :sandbox/spawn)]
    (when-not (ifn? spawn!)
      (throw (ex-info "Sandbox spawn entrypoint (:sandbox/spawn) is unavailable; register cordis/plugins/llm/sandbox"
                      {:tool-status "launch_error" :reason :sandbox-unavailable})))
    (try
      (spawn! spec)
      (catch clojure.lang.ExceptionInfo e
        (if (:tool-status (ex-data e))
          (throw e)
          (throw (ex-info (ex-message e) {:tool-status "launch_error"} e))))
      (catch IOException e
        (throw (ex-info (ex-message e) {:tool-status "launch_error"} e))))))

(defn- execute!
  ([bin prefix env argv image? stopped?]
   (execute! bin prefix env argv image? stopped? nil nil))
  ([bin prefix env argv image? stopped? sandbox-opts]
   (execute! bin prefix env argv image? stopped? sandbox-opts nil))
  ([^File bin prefix env argv image? stopped? sandbox-opts context]
   (let [timeout-ms (if (contains? sandbox-opts :timeout-ms)
                      (validate-timeout-ms! (:timeout-ms sandbox-opts) ":tools/run")
                      default-timeout-ms)
         spec (build-spawn-spec bin prefix env argv sandbox-opts context)
         deadline (+ (System/nanoTime) (.toNanos TimeUnit/MILLISECONDS timeout-ms))
         [proc _ :as reg] (register-active-proc! (spawn-sandboxed! spec context))]
     (try
       (let [tool-outputs (when-not image? (resolve-entrypoint context :harness/tool-outputs))
             spill-on? (boolean (and tool-outputs
                                     ((:spill-enabled? tool-outputs) context sandbox-opts)))
             max-cap (if spill-on? (long (:max-spill-bytes tool-outputs)) output-limit)
             capture-limit (if image? image-limit max-cap)
             stderr-limit max-cap
             stdout (capture (:stdout proc) capture-limit)
             stderr (capture (:stderr proc) stderr-limit)
             status (supervise proc deadline stopped? stdout stderr)
             output (.toByteArray ^ByteArrayOutputStream (:out stdout))
             errors (.toByteArray ^ByteArrayOutputStream (:out stderr))
             code (when-not ((:alive? proc)) ((:exit-code proc)))
             failed? (or (not= "succeeded" status) (and (some? code) (not (zero? code))))
             inline-budget (when spill-on? (long (:inline-budget tool-outputs)))
             spilled (when (and spill-on?
                                (or (> (alength output) inline-budget)
                                    (> (alength errors) inline-budget)))
                       (try
                         ((:spill! tool-outputs)
                          context
                          {:stdout-bytes output
                           :stderr-bytes errors
                           :tool-name (:tool-name sandbox-opts)})
                         (catch Exception _ nil)))]
         (if-let [out-id (:output-id spilled)]
           (let [sampled ((:sample-streams tool-outputs) output errors
                          {:failed? failed? :inline-budget inline-budget :max-capture max-cap})
                 cap-trunc? (or (:stdout_capture_truncated sampled) (:stderr_capture_truncated sampled))]
             (cond-> (assoc sampled
                            :status status
                            :output_id out-id
                            :message (str (if cap-trunc?
                                            (str "Truncated output (capped at " (quot max-cap (* 1024 1024)) " MiB/stream) spilled to ")
                                            "Full output spilled to ")
                                          out-id
                                          " (stdout=" (:stdout_bytes sampled) "B, stderr=" (:stderr_bytes sampled)
                                          "B). Use read_tool_output to inspect slices or search."))
               (some? code) (assoc :exit_code code)))
           (cond-> {:status status
                    :stdout (if image? "" (output-text output))
                    :stderr (output-text errors)
                    :stdout_truncated (> (alength output) (if image? image-limit output-limit))
                    :stderr_truncated (> (alength errors) output-limit)}
             (some? code) (assoc :exit_code code)
             (and image? (= "succeeded" status)) (image-result output))))
       (finally
         (unregister-active-proc! reg)
         (try ((:close! proc)) (catch Exception _)))))))

(def ^:private manifest-limit-ceilings
  {:max-procs  64
   :max-memory (* 2 1024 1024 1024)
   :max-fsize  (* 256 1024 1024)})

(defn- check-limits! [limits context-label]
  (when-not (map? limits)
    (throw (ex-info (str "Expected a map for :limits in " context-label) {})))
  (when-let [unknown (seq (remove #{:max-procs :max-memory :max-fsize} (keys limits)))]
    (throw (ex-info (str "Unknown :limits keys in " context-label ": " (str/join ", " (map pr-str unknown))) {})))
  (doseq [[k v] limits]
    (when-not (and (integer? v) (not (instance? clojure.lang.BigInt v)) (pos? v))
      (throw (ex-info (str "Expected a positive integer for " k " in " context-label) {})))
    (when-let [cap (get manifest-limit-ceilings k)]
      (when (> v cap)
        (throw (ex-info (str "Sandbox limit " k " in " context-label " exceeds maximum allowed (" cap ")")
                        {:limit k :value v :max cap}))))))

(defn- check-manifest-sandbox! [sandbox]
  (when-not (map? sandbox)
    (throw (ex-info "Expected a map for :sandbox in tool.edn" {})))
  (when-let [unknown (seq (remove #{:network :allow-subprocesses? :limits :workspace-access} (keys sandbox)))]
    (throw (ex-info (str "Unsupported tool.edn :sandbox options " (str/join ", " (map pr-str unknown))) {})))
  (when (and (contains? sandbox :network) (not (contains? #{:none :outbound} (:network sandbox))))
    (throw (ex-info "Expected :none or :outbound for :sandbox :network" {})))
  (when (and (contains? sandbox :workspace-access)
             (not (contains? #{:read-write :read-only :none} (:workspace-access sandbox))))
    (throw (ex-info "Expected :read-write, :read-only, or :none for :sandbox :workspace-access" {})))
  (when (and (contains? sandbox :allow-subprocesses?) (not (boolean? (:allow-subprocesses? sandbox))))
    (throw (ex-info "Expected a boolean for :sandbox :allow-subprocesses?" {})))
  (when (contains? sandbox :limits)
    (check-limits! (:limits sandbox) "tool.edn :sandbox")))

(defn- check-manifest! [{:keys [handler platform output arguments sandbox timeout-ms] :as options}]
  (when-let [unknown (seq (remove #{:runtime :bind :output :arguments :platform :handler :sandbox :read-only? :barrier? :spill-output? :timeout-ms} (keys options)))]
    (throw (ex-info (str "Unknown tool.edn options " (str/join ", " (map pr-str unknown))) {})))
  (doseq [key [:runtime :bind :handler]
          :let [service (get options key)]
          :when (and (some? service) (not (qualified-keyword? service)))]
    (throw (ex-info (str "Expected a qualified entrypoint keyword for " key) {})))
  (when (and handler (some #(contains? options %) [:runtime :bind :output :sandbox]))
    (throw (ex-info "A :handler tool cannot declare :runtime, :bind, :output or :sandbox." {})))
  (when-not (contains? #{nil :macos :windows} platform)
    (throw (ex-info "Expected :macos or :windows for :platform" {})))
  (when-not (contains? #{nil :image} output)
    (throw (ex-info "Expected :image for :output" {})))
  (doseq [k [:read-only? :barrier? :spill-output?]]
    (when (and (contains? options k) (not (boolean? (get options k))))
      (throw (ex-info (str "Expected a boolean for " k " in tool.edn") {}))))
  (when (contains? options :timeout-ms)
    (validate-timeout-ms! timeout-ms "tool.edn"))
  (when (contains? options :sandbox) (check-manifest-sandbox! sandbox))
  (when (contains? options :arguments) (check-argument-specs! arguments)))

(defn- manifest [^File dir]
  (let [file (io/file dir "tool.edn")]
    (when (.exists file)
      (with-open [reader (PushbackReader. (io/reader file :encoding "UTF-8"))]
        (let [options (edn/read {:eof nil} reader)
              eof (Object.)]
          (when-not (and (map? options) (identical? eof (edn/read {:eof eof} reader)))
            (throw (ex-info "Expected one options map in tool.edn" {})))
          (check-manifest! options)
          options)))))

(defn- platform-matches? [platform os-name]
  (case platform
    nil true
    :macos (= "Mac OS X" os-name)
    :windows (fs/windows-os? os-name)
    false))

(defn- resolve-tool-bin ^File [^File dir {:keys [runtime]} win?]
  (if (and win? (nil? runtime))
    (or (some (fn [^String n]
                (let [f (io/file dir n)]
                  (when (.isFile f) f)))
              ["bin.exe" "bin"])
        (io/file dir "bin.exe"))
    (io/file dir "bin")))

(defn- split-binding [res]
  (if (and (map? res) (or (contains? res :env) (contains? res :sandbox)))
    (do
      (when (and (contains? res :env) (some? (:env res)) (not (map? (:env res))))
        (throw (ex-info "Expected :env in tool binding to be a map" {})))
      {:env (or (:env res) {}) :sandbox (:sandbox res)})
    {:env res :sandbox nil}))

(defn- tool-invoker [tool-name bin context {:keys [handler bind runtime platform output sandbox spill-output? timeout-ms]}]
  (let [host (optional-entrypoint context handler)
        bindings (optional-entrypoint context bind)
        launcher (optional-entrypoint context runtime)
        image? (= :image output)]
    (when (and (or (nil? handler) host) (or (nil? bind) bindings) (or (nil? runtime) launcher)
               (platform-matches? platform (System/getProperty "os.name"))
               (or (not image?) (force (:chat/image-input? context))))
      (if host
        (partial host context)
        (let [env (tool-env)
              manifest-sandbox (merge-sandbox-opts (cond-> {:allow-subprocesses? (nil? runtime)}
                                                     timeout-ms (assoc :timeout-ms timeout-ms))
                                                   sandbox)]
          (fn [argv stopped?]
            (let [{bind-env :env bind-sandbox :sandbox} (split-binding (when bindings (bindings context argv)))
                  merged-sandbox (cond-> (assoc (merge-sandbox-opts manifest-sandbox bind-sandbox)
                                                :tool-name tool-name)
                                   (true? spill-output?) (assoc :spill-output? true))]
              (execute! bin (when launcher (launcher)) (merge env bind-env)
                        argv image? stopped? merged-sandbox context))))))))

(defn- tool [^File dir context]
  (let [name (.getName dir)
        readme (io/file dir "README.md")
        win? (fs/windows-os?)]
    (try
      (when-not (re-matches #"[A-Za-z0-9_-]{1,64}" name)
        (throw (ex-info "Expected a function name of 1–64 letters, digits, underscores, or hyphens" {})))
      (let [{:keys [handler runtime arguments read-only? barrier? spill-output?] :as options} (manifest dir)
            bin (resolve-tool-bin dir options win?)]
        (when-not (or handler
                      (and (.isFile bin)
                           (or (and win? (some? runtime))
                               (.canExecute bin))))
          (throw (ex-info (str "Expected an executable file named " (.getName bin)) {})))
        (when-not (.isFile readme) (throw (ex-info "Expected README.md" {})))
        (let [description (str/trim (Files/readString (.toPath readme)))]
          (when (str/blank? description) (throw (ex-info "README.md is empty" {})))
          (when-let [invoke! (tool-invoker name bin context options)]
            [name (cond-> {:description description
                           :arguments arguments
                           :read-only? (boolean read-only?)
                           :invoke! invoke!}
                    (some? barrier?) (assoc :barrier? (boolean barrier?))
                    (true? spill-output?) (assoc :spill-output? true))])))
      (catch Exception e
        (throw (ex-info (str "Invalid tool " dir ". " (ex-message e)) {:tool name} e))))))

(defn- tool-directories [^File root]
  (let [files (or (.listFiles root)
                  (throw (ex-info (str "Could not read tool directory " root ". Check TOOL_EXECUTABLE_DIR or :tools/executable-dir.") {})))]
    (filter (fn [^File f] (and (.isDirectory f) (not (.isHidden f)))) files)))

(defn- catalog [{:keys [entrypoint-value] :as context}]
  (let [{:tools/keys [executable-dir]} ((entrypoint-value :settings/get) context)
        configured (or (not-empty (System/getenv "TOOL_EXECUTABLE_DIR")) (not-empty executable-dir))
        roots (cond-> (entrypoint-value :tools/directories) configured (conj configured))
        _ (when-let [ws-root (workspace/active-workspace-root (:workspace/root host-config) context)]
            (workspace/check-no-protected-overlap!
              ws-root
              (mapv (fn [r] {:kind :dir :label "tool executable directory" :path r}) roots)))
        dirs (mapcat tool-directories (distinct (map #(.getCanonicalFile (io/file %)) roots)))]
    (reduce (fn [catalog [name definition]]
              (when (contains? catalog name) (throw (ex-info (str "Duplicate tool " name) {})))
              (assoc catalog name definition))
            (sorted-map) (keep #(tool % context) dirs))))

{:provides {:tools/run (with-meta
                         (fn
                           ([bin prefix env argv stopped?]
                            (execute! (io/file bin) prefix (merge (tool-env) env) argv false stopped? nil nil))
                           ([bin prefix env argv stopped? sandbox-opts]
                            (execute! (io/file bin) prefix (merge (tool-env) env) argv false stopped? sandbox-opts nil)))
                         {:cordis/native-tools-run? true})
            :tools/directories []}
 :resources {:llm.tools/active-procs {:adapter :state-cell
                                      :overlap :exclusive
                                      :conflict-key [:llm.tools/active-procs]
                                      :config {:init {:procs {}}
                                               :close-event :close
                                               :close-notify-key :procs}}}
 :options {:tools/run {:accepts? ifn?}
           :tools/directories {:accepts? vector?}}
 :children [{:requires #{:settings/get :tools/directories :llm/optional-entrypoint :llm/check-argument-specs!}
             :provides {:chat/tools catalog}
             :options {:chat/tools {:accepts? ifn?}}}]}
