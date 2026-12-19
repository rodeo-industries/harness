;; Core sandbox policy normalization, path canonicalization, and OS backend dispatch.
;; Evaluated in a fresh anonymous namespace (no ns declaration); returns a module map.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis.fs :as fs]
         '[cordis.workspace :as workspace])
(import '[java.io File IOException InputStream OutputStream]
        '[java.lang ProcessBuilder ProcessBuilder$Redirect ProcessHandle]
        '[java.nio.charset StandardCharsets]
        '[java.nio.file Files LinkOption Path]
        '[java.nio.file.attribute FileAttribute PosixFilePermissions]
        '[java.util Locale]
        '[java.util.concurrent TimeUnit])

(def ^:private here ^File (.getParentFile (.getAbsoluteFile ^File (io/file *file*))))
(def ^:private owned-namespaces (atom []))

(defn- load-sibling-module [^File file label]
  (when (.isFile file)
    (let [space (create-ns (gensym (str "cordis.sandbox." label)))
          gen-ns (ns-name space)]
      (try
        (let [mod (binding [*ns* space
                            *compile-files* false]
                    (refer 'clojure.core)
                    (with-open [reader (Files/newBufferedReader (.toPath file) StandardCharsets/UTF_8)]
                      (clojure.lang.Compiler/load reader (str file) (.getName file))))]
          (swap! owned-namespaces conj gen-ns)
          mod)
        (catch Throwable cause
          (remove-ns gen-ns)
          (throw cause))))))

(def ^:private common-mod
  (load-sibling-module (io/file here "common.clj") "common"))

(def ^:private ^"[Ljava.nio.file.LinkOption;" follow-links (:follow-links common-mod))
(def ^:private ^"[Ljava.nio.file.LinkOption;" no-links (:no-links common-mod))
(def ^:private check-string! (:check-no-nul! common-mod))
(def ^:private to-path (:to-path common-mod))
(def ^:private canonicalize-path (:canonicalize-path common-mod))
(def ^:private strip-trailing-slashes (:strip-trailing-slashes common-mod))
(def ^:private device-root-path? (:device-root-path? common-mod))
(defn- normalize-env [env] ((:sanitize-env common-mod) env true))

(defn- load-backend-module [^File file label]
  (let [loader-ns (create-ns 'cordis.sandbox.loading)
        ^clojure.lang.Var common-var (locking loader-ns
                                       (or (ns-resolve loader-ns '*common*)
                                           (doto ^clojure.lang.Var (intern loader-ns '*common* nil)
                                             (.setDynamic true))))]
    (with-bindings {common-var common-mod}
      (load-sibling-module file label))))

(defn- unavailable-backend [platform-kw message]
  {:available? (fn [] false)
   :spawn!     (fn [_]
                 (throw (ex-info message {:tool-status "launch_error" :platform platform-kw})))})

(declare spawn-process!)

(def ^:private macos-mod
  (if-let [raw (load-backend-module (io/file here "macos.clj") "macos")]
    (let [prepare (:prepare-spawn raw)]
      (assoc raw :spawn! (fn [spec]
                           (spawn-process! (prepare spec)
                                           "Failed to start sandboxed process"))))
    (unavailable-backend :macos "macOS sandbox backend module is not installed")))

(def ^:private win32-mod
  (if-let [raw (load-backend-module (io/file here "win32.clj") "win32")]
    (if-let [prepare (:prepare-spawn raw)]
      (assoc raw :spawn! (fn [spec]
                           (let [prepared (prepare spec)]
                             (try
                               (spawn-process! prepared "Failed to start Windows sandboxed process")
                               (catch Throwable t
                                 (let [pre-start? (false? (:process-started? (ex-data t)))]
                                   (if (and pre-start? (:on-launch-abort prepared))
                                     (try ((:on-launch-abort prepared)) (catch Throwable _ nil))
                                     (when-let [on-close (:on-close prepared)]
                                       (try (on-close (not pre-start?)) (catch Throwable _ nil)))))
                                 (throw t))))))
      raw)
    (unavailable-backend :windows "Windows sandbox backend module is not installed")))

(defn- policy []
  (if-let [^String raw (System/getenv "CORDIS_SANDBOX_POLICY")]
    (if (= "disabled" (.toLowerCase ^String (str/trim raw) Locale/ROOT))
      :disabled
      :enforce)
    :enforce))

(defn- platform []
  (workspace/platform))

(defn- available? []
  (case (platform)
    :macos   (boolean (when-let [f (:available? macos-mod)] (f)))
    :windows (boolean (when-let [f (:available? win32-mod)] (f)))
    false))

(defn- assert-non-surrogate-path!
  "On Windows, verify `path` is not a name-surrogate reparse point (symbolic link,
  NTFS junction/mount point, LX symlink, or APPEXECLINK) via win32.clj's FFM
  FileAttributeTagInfo check. Fails closed under :enforce if the Win32 backend is
  unavailable. Safe no-op off Windows."
  ([path]
   (assert-non-surrogate-path! path (policy)))
  ([path eff-policy]
   (when-not (contains? #{:enforce :disabled} eff-policy)
     (throw (ex-info (str "Invalid sandbox :policy " (pr-str eff-policy) "; expected :enforce or :disabled")
                     {:tool-status "launch_error"
                      :reason :invalid-sandbox-policy
                      :policy eff-policy})))
   (when (fs/windows-os?)
     (let [path-str (str path)
           check-fn (:assert-non-surrogate-path! win32-mod)
           avail-fn (:available? win32-mod)]
       (cond
         (and check-fn avail-fn (avail-fn))
         (check-fn path-str)

         (= :enforce eff-policy)
         (throw (ex-info (str "Windows reparse-point check is unavailable for path: " path-str)
                         {:tool-status "launch_error"
                          :reason :reparse-check-unavailable
                          :path path-str}))

         :else
         nil)))))

(def ^:private default-limits
  {:max-procs  16
   :max-memory (* 512 1024 1024)
   :max-fsize  (* 64 1024 1024)})

(def ^:private allowed-sandbox-keys
  #{:network :read-paths :read-literals :write-paths :exec-paths
    :helper-executables :work-dir :allow-subprocesses? :allow-file-issue-extension?
    :allow-libreoffice-ipc? :allow-mach-services :allow-iokit-classes
    :limits :workspace-access})

(def ^:private max-helper-executables 16)
(def ^:private allowed-limit-keys #{:max-procs :max-memory :max-fsize})
(def ^:private posix-home-env-keys ["HOME" "TMPDIR" "TMP" "TEMP"])
(def ^:private windows-home-env-keys ["HOME" "TMPDIR" "TMP" "TEMP" "USERPROFILE" "APPDATA" "LOCALAPPDATA"])

(defn- norm-overlap-path ^String [^String canonical-str]
  (if (workspace/windows-style-path? canonical-str)
    (workspace/normalize-windows-path canonical-str)
    (let [trimmed (strip-trailing-slashes canonical-str)]
      (if (#{:macos :windows} (platform))
        (.toLowerCase ^String trimmed Locale/ROOT)
        trimmed))))

(defn- paths-overlap? [^String canon-a ^String canon-b]
  ((:posix-paths-overlap? common-mod) (norm-overlap-path canon-a) (norm-overlap-path canon-b) false))

(defn- normalize-path-set [paths label]
  (when (and (some? paths) (not (or (sequential? paths) (set? paths))))
    (throw (ex-info (str "Expected a sequence or set of paths for " label)
                    {:label label :value paths})))
  (into #{} (map #(canonicalize-path % label)) (remove nil? paths)))

(defn- fixed-integer? [v]
  (or (instance? Long v)
      (instance? Integer v)
      (instance? Short v)
      (instance? Byte v)))

(def ^:private limit-specs
  {:max-procs  {:max (long Integer/MAX_VALUE) :nil-ok? false :msg "Expected positive 32-bit integer for sandbox limit :max-procs"}
   :max-memory {:max Long/MAX_VALUE           :nil-ok? false :msg "Expected positive 64-bit integer for sandbox limit :max-memory"}
   :max-fsize  {:max Long/MAX_VALUE           :nil-ok? true  :msg "Expected positive 64-bit integer or nil for sandbox limit :max-fsize"}})

(defn- normalize-limits [limits]
  (when (and (some? limits) (not (map? limits)))
    (throw (ex-info "Expected :limits to be a map" {:limits limits})))
  (when-let [unknown (seq (remove allowed-limit-keys (keys limits)))]
    (throw (ex-info (str "Unknown sandbox :limits keys: " (str/join ", " (map pr-str unknown)))
                    {:unknown (vec unknown)})))
  (doseq [[k v] limits
          :let [{:keys [max nil-ok? msg]} (get limit-specs k)]]
    (when-not (or (and nil-ok? (nil? v))
                  (and (fixed-integer? v)
                       (let [lv (long v)] (<= 1 lv (long max)))))
      (throw (ex-info msg {:limit k :value v}))))
  (merge default-limits limits))

(defn- normalize-string-list [items label]
  (when (and (some? items) (not (or (sequential? items) (set? items))))
    (throw (ex-info (str "Expected " label " to be a sequence of strings") {:value items})))
  (vec (distinct
         (map (fn [s]
                (let [s-str (check-string! s label)]
                  (when (str/blank? s-str)
                    (throw (ex-info (str label " entry must not be blank") {})))
                  s-str))
              (remove nil? items)))))

(defn- apply-home-overrides [env ^File work-dir plat]
  (if (nil? work-dir)
    env
    (let [dir-path (.getPath work-dir)
          override-keys (if (= :windows plat) windows-home-env-keys posix-home-env-keys)
          upper-set (into #{} (map (fn [^String k] (.toUpperCase k Locale/ROOT))) override-keys)
          cleaned (if (= :windows plat)
                    (into {} (remove (fn [[k _]] (contains? upper-set (.toUpperCase ^String k Locale/ROOT)))) env)
                    env)]
      (reduce (fn [m k] (assoc m k dir-path)) cleaned override-keys))))

(defn- opt-bool [m k]
  (let [v (get m k false)]
    (when-not (boolean? v)
      (throw (ex-info (str "Expected boolean for " k) {:value v})))
    v))

(defn- disallowed-workspace-root? [p]
  (or (workspace/system-dir? p)
      (device-root-path? (str p))))

(defn- check-enum! [v allowed msg data]
  (when-not (contains? allowed v)
    (throw (ex-info msg data)))
  v)

(defn- check-non-symlink-path! [raw label eff-policy extra-data]
  (let [^Path p (to-path raw label)
        ^Path p-norm (.normalize (.toAbsolutePath p))]
    (when (or (Files/isSymbolicLink p) (Files/isSymbolicLink p-norm))
      (throw (ex-info (str "Sandbox " label " must not be a symbolic link: " raw)
                      (merge {:tool-status "launch_error"} extra-data))))
    (assert-non-surrogate-path! p-norm eff-policy)))

(defn- normalize-helper-executables [raw allow-subprocesses?]
  (when (some? raw)
    (when-not (or (sequential? raw) (set? raw))
      (throw (ex-info "Expected :helper-executables to be a sequence of executable paths"
                      {:tool-status "launch_error" :value raw})))
    ;; Realize at most (max-helper-executables + 1) items so huge/infinite seqs fail boundedly.
    (let [sample (vec (take (inc max-helper-executables) raw))]
      (when (> (count sample) max-helper-executables)
        (throw (ex-info (str "Too many :helper-executables (>" max-helper-executables "); maximum is " max-helper-executables)
                        {:tool-status "launch_error" :max max-helper-executables})))
      (let [items (mapv (fn [p]
                          (when (nil? p)
                            (throw (ex-info "Nil entry not allowed in :helper-executables"
                                            {:tool-status "launch_error"})))
                          (.toString ^Path (to-path p ":helper-executables")))
                        sample)]
        (when (and (seq items) (not allow-subprocesses?))
          (throw (ex-info ":helper-executables requires :allow-subprocesses? true"
                          {:tool-status "launch_error" :reason :policy-violation})))
        (vec (distinct items))))))

(defn- apply-workspace-access [workspace-root-str workspace-access path-sets base-env]
  (let [strip-ws (fn [ps]
                   (if workspace-root-str
                     (into #{} (remove #(paths-overlap? % workspace-root-str)) ps)
                     ps))
        none? (and workspace-root-str (= :none workspace-access))
        ro-or-none? (and workspace-root-str (#{:read-only :none} workspace-access))]
    {:read-paths    (if none? (strip-ws (:read-paths path-sets)) (:read-paths path-sets))
     :read-literals (if none? (strip-ws (:read-literals path-sets)) (:read-literals path-sets))
     :write-paths   (if ro-or-none? (strip-ws (:write-paths path-sets)) (:write-paths path-sets))
     :exec-paths    (if none? (strip-ws (:exec-paths path-sets)) (:exec-paths path-sets))
     :env           (if (= :none workspace-access)
                      (into {} (remove (fn [[k _]] (= "CORDIS_WORKSPACE" (.toUpperCase ^String k Locale/ROOT)))) base-env)
                      base-env)}))

(defn- normalize-policy*
  "Validate and canonicalize a sandbox launch spec purely (no filesystem writes)
  against an authoritative `host-policy`."
  [spec host-policy]
  (check-enum! host-policy #{:enforce :disabled}
               (str "Invalid host sandbox policy " (pr-str host-policy) "; expected :enforce or :disabled")
               {:tool-status "launch_error" :reason :invalid-sandbox-policy :host-policy host-policy})
  (when-not (map? spec)
    (throw (ex-info "Expected sandbox spec to be a map" {:spec spec})))
  (let [raw-cmd (:command spec)
        _ (when-not (and (sequential? raw-cmd) (seq raw-cmd))
            (throw (ex-info "Expected non-empty :command vector of strings" {:command raw-cmd})))
        command (mapv #(check-string! % "command argument") raw-cmd)
        _ (when (str/blank? (first command))
            (throw (ex-info "Executable path in :command must not be blank" {:command command})))
        eff-policy (check-enum! (if (nil? (:policy spec)) host-policy (:policy spec))
                                #{:enforce :disabled}
                                (str "Invalid sandbox :policy " (pr-str (:policy spec)) "; expected :enforce or :disabled")
                                {:policy (:policy spec)})
        _ (when (and (= :enforce host-policy) (= :disabled eff-policy))
            (throw (ex-info "Cannot weaken sandbox policy from :enforce to :disabled"
                            {:tool-status "launch_error" :reason :policy-violation
                             :host-policy host-policy :requested-policy eff-policy})))
        stdin-mode (check-enum! (if (contains? spec :stdin) (:stdin spec) :null)
                                #{:null :pipe}
                                (str "Invalid :stdin mode " (pr-str (:stdin spec)) "; expected :null or :pipe")
                                {:stdin (:stdin spec)})
        stderr-mode (check-enum! (if (contains? spec :stderr) (:stderr spec) :pipe)
                                 #{:pipe :inherit}
                                 (str "Invalid :stderr mode " (pr-str (:stderr spec)) "; expected :pipe or :inherit")
                                 {:stderr (:stderr spec)})
        base-env (normalize-env (:env spec))
        raw-sandbox (:sandbox spec)
        _ (when (and (some? raw-sandbox) (not (map? raw-sandbox)))
            (throw (ex-info "Expected :sandbox to be a map" {:sandbox raw-sandbox})))
        sandbox (or raw-sandbox {})
        _ (when-let [unknown (seq (remove allowed-sandbox-keys (keys sandbox)))]
            (throw (ex-info (str "Unknown :sandbox keys: " (str/join ", " (map pr-str unknown)))
                            {:unknown (vec unknown)})))
        network (check-enum! (if (contains? sandbox :network) (:network sandbox) :none)
                             #{:none :outbound}
                             (str "Invalid sandbox :network " (pr-str (:network sandbox)) "; expected :none or :outbound")
                             {:network (:network sandbox)})
        workspace-access (check-enum! (if (contains? sandbox :workspace-access) (:workspace-access sandbox) :read-write)
                                      #{:read-write :read-only :none}
                                      (str "Invalid sandbox :workspace-access " (pr-str (:workspace-access sandbox))
                                           "; expected :read-write, :read-only, or :none")
                                      {:tool-status "launch_error" :reason :invalid-workspace-access
                                       :workspace-access (:workspace-access sandbox)})
        allow-subprocesses? (opt-bool sandbox :allow-subprocesses?)
        allow-file-issue-extension? (opt-bool sandbox :allow-file-issue-extension?)
        allow-libreoffice-ipc? (opt-bool sandbox :allow-libreoffice-ipc?)
        helper-executables (or (normalize-helper-executables (:helper-executables sandbox) allow-subprocesses?) [])
        limits (normalize-limits (:limits sandbox))
        mach-services (normalize-string-list (:allow-mach-services sandbox) ":allow-mach-services")
        iokit-classes (normalize-string-list (:allow-iokit-classes sandbox) ":allow-iokit-classes")
        raw-work-dir (or (:work-dir sandbox) (:work-dir spec))
        _ (when raw-work-dir
            (check-non-symlink-path! raw-work-dir ":work-dir" eff-policy {:work-dir (str raw-work-dir)}))
        work-dir-str (when raw-work-dir (canonicalize-path raw-work-dir ":work-dir"))
        work-dir-file (when work-dir-str ^File (io/file work-dir-str))
        raw-workspace-root (:workspace-root spec)
        _ (when (some? raw-workspace-root)
            (check-non-symlink-path! raw-workspace-root ":workspace-root" eff-policy
                                     {:reason :invalid-workspace :workspace-root (str raw-workspace-root)}))
        workspace-root-str (when (some? raw-workspace-root)
                             (let [canon (canonicalize-path raw-workspace-root ":workspace-root")]
                               (when (or (disallowed-workspace-root? raw-workspace-root)
                                         (disallowed-workspace-root? canon))
                                 (throw (ex-info (str "Refusing to use system directory as :workspace-root: " raw-workspace-root)
                                                 {:tool-status "launch_error" :reason :invalid-workspace
                                                  :workspace-root (str raw-workspace-root)})))
                               canon))
        _ (when (and workspace-root-str work-dir-str (#{:read-only :none} workspace-access)
                     (paths-overlap? work-dir-str workspace-root-str))
            (throw (ex-info (str "Sandbox :work-dir must not overlap :workspace-root when :workspace-access is "
                                 (name workspace-access))
                            {:tool-status "launch_error" :reason :policy-violation
                             :workspace-access workspace-access
                             :workspace-root workspace-root-str
                             :work-dir work-dir-str})))
        raw-write-paths (let [wp (normalize-path-set (:write-paths sandbox) ":write-paths")]
                          (if work-dir-str (conj wp work-dir-str) wp))
        {:keys [read-paths read-literals write-paths exec-paths] env-after-ws :env}
        (apply-workspace-access workspace-root-str workspace-access
                                {:read-paths    (normalize-path-set (:read-paths sandbox) ":read-paths")
                                 :read-literals (normalize-path-set (:read-literals sandbox) ":read-literals")
                                 :write-paths   raw-write-paths
                                 :exec-paths    (normalize-path-set (:exec-paths sandbox) ":exec-paths")}
                                base-env)
        effective-workspace-root (when (and workspace-root-str (not= :none workspace-access))
                                   workspace-root-str)
        raw-cwd (cond
                  (some? (:cwd spec))
                  (.toString (.normalize (.toAbsolutePath ^Path (to-path (:cwd spec) ":cwd"))))
                  raw-work-dir
                  (.toString (.normalize (.toAbsolutePath ^Path (to-path raw-work-dir ":work-dir"))))
                  :else nil)
        cwd (cond
              (some? (:cwd spec)) (canonicalize-path (:cwd spec) ":cwd")
              work-dir-str work-dir-str
              :else nil)
        raw-denied-ws (when (and (some? raw-workspace-root) (= :none workspace-access))
                        (.toString (.normalize (.toAbsolutePath ^Path (to-path raw-workspace-root ":workspace-root")))))
        env (apply-home-overrides env-after-ws work-dir-file (platform))]
    (cond-> {:command       command
             :cwd           cwd
             :env           env
             :stdin         stdin-mode
             :stderr        stderr-mode
             :policy        eff-policy
             :work-dir      work-dir-file
             :own-work-dir? false
             :sandbox       (cond-> {:network                     network
                                     :workspace-access            workspace-access
                                     :read-paths                  read-paths
                                     :read-literals               read-literals
                                     :write-paths                 write-paths
                                     :exec-paths                  exec-paths
                                     :work-dir                    work-dir-str
                                     :allow-subprocesses?         allow-subprocesses?
                                     :allow-file-issue-extension? allow-file-issue-extension?
                                     :allow-libreoffice-ipc?      allow-libreoffice-ipc?
                                     :allow-mach-services         mach-services
                                     :allow-iokit-classes         iokit-classes
                                     :limits                      limits}
                              (seq helper-executables) (assoc :helper-executables helper-executables))}
      raw-cwd (assoc :raw-cwd raw-cwd)
      (and workspace-root-str (= :none workspace-access))
      (assoc-in [:sandbox :denied-workspace-root] workspace-root-str)
      raw-denied-ws
      (assoc-in [:sandbox :raw-denied-workspace-root] raw-denied-ws)
      effective-workspace-root (assoc :workspace-root effective-workspace-root))))

(defn- normalize-policy
  "Validate and canonicalize a sandbox launch spec purely (no filesystem writes).
  2-arity accepts an authoritative `host-policy`; 1-arity reads CORDIS_SANDBOX_POLICY."
  ([spec] (normalize-policy* spec (policy)))
  ([spec host-policy] (normalize-policy* spec host-policy)))

(defn- create-ephemeral-work-dir! ^File []
  (let [^Path tmp-dir (.toPath ^File (io/file (System/getProperty "java.io.tmpdir")))
        posix? (contains? (.supportedFileAttributeViews (.getFileSystem tmp-dir)) "posix")
        attrs (into-array FileAttribute
                (when posix?
                  [(PosixFilePermissions/asFileAttribute
                     (PosixFilePermissions/fromString "rwx------"))]))
        ^Path created (Files/createTempDirectory "cordis-sandbox-" attrs)]
    (.toFile (.toRealPath created follow-links))))

(defn- stream-descendants [owner]
  (try
    (with-open [stream (if (instance? ProcessHandle owner)
                         (.descendants ^ProcessHandle owner)
                         (.descendants ^Process owner))]
      (into #{} (iterator-seq (.iterator stream))))
    (catch SecurityException _ #{})
    (catch RuntimeException _ #{})))

(defn- kill-tree! [^Process process]
  (when process
    (let [^ProcessHandle root-handle (try (.toHandle process) (catch Exception _ nil))
          interrupted?
          (loop [pass (long 0)
                 seen #{}
                 was-interrupted? false]
            (let [direct (stream-descendants process)
                  nested (reduce (fn [acc ^ProcessHandle h]
                                   (into acc (stream-descendants h)))
                                 #{}
                                 seen)
                  all-children (into direct nested)
                  next-seen (into seen all-children)
                  alive? (.isAlive process)
                  live-children (filterv (fn [^ProcessHandle h]
                                           (try (.isAlive h) (catch Exception _ false)))
                                         next-seen)]
              ;; Kill descendants before the root process so children are less likely
              ;; to be reparented to PID 1 while still spawning grandchildren.
              (doseq [^ProcessHandle child live-children]
                (try (.destroyForcibly child) (catch Exception _)))
              (when alive?
                (when root-handle
                  (try (.destroyForcibly root-handle) (catch Exception _)))
                (try (.destroyForcibly process) (catch Exception _)))
              (if (and (< pass 4) (or alive? (seq live-children)))
                (let [got-int? (try
                                 (Thread/sleep 15)
                                 false
                                 (catch InterruptedException _ true))
                      still-alive? (or (.isAlive process)
                                       (seq (stream-descendants process))
                                       (boolean (some (fn [^ProcessHandle h]
                                                        (try
                                                          (or (.isAlive h)
                                                              (boolean (seq (stream-descendants h))))
                                                          (catch Exception _ false)))
                                                      next-seen)))]
                  (if still-alive?
                    (recur (inc pass) next-seen (or was-interrupted? got-int?))
                    (or was-interrupted? got-int?)))
                was-interrupted?)))]
      (when interrupted?
        (.interrupt (Thread/currentThread))))
    nil))

(defn- close-quietly! [stream]
  (when stream
    (try (.close ^java.io.Closeable stream) (catch IOException _))))

(defn- spawn-process!
  ([ready-spec] (spawn-process! ready-spec "Failed to start process"))
  ([ready-spec launch-error-msg]
   (let [command (:command ready-spec)
         cwd (:cwd ready-spec)
         env (or (:env ready-spec) {})
         stdin-mode (or (:stdin ready-spec) :null)
         stderr-mode (or (:stderr ready-spec) :pipe)
         ^File work-dir (:work-dir ready-spec)
         own-work-dir? (boolean (:own-work-dir? ready-spec))
         ^File null-file (io/file (if (fs/windows-os?) "NUL" "/dev/null"))
         builder (ProcessBuilder. ^java.util.List command)]
     (when cwd
       (.directory builder ^File (io/file cwd)))
     (case stdin-mode
       :null (.redirectInput builder (ProcessBuilder$Redirect/from null-file))
       :pipe nil)
     (case stderr-mode
       :inherit (.redirectError builder ProcessBuilder$Redirect/INHERIT)
       :pipe nil)
     (let [^java.util.Map variables (.environment builder)]
       (.clear variables)
       (.putAll variables ^java.util.Map env))
     (let [^Process process (try
                              (.start builder)
                              (catch IOException e
                                (throw (ex-info (or (ex-message e) launch-error-msg)
                                                {:tool-status "launch_error" :process-started? false} e))))]
       (try
         (let [pid (try (.pid process) (catch UnsupportedOperationException _ nil))
               ^OutputStream stdin (when (= :pipe stdin-mode) (.getOutputStream process))
               ^InputStream stdout (.getInputStream process)
               ^InputStream stderr (when (= :pipe stderr-mode) (.getErrorStream process))
               closed? (atom false)
               killed? (atom false)
               on-close (:on-close ready-spec)
               destroy! (fn []
                          (when (.isAlive process)
                            (reset! killed? true))
                          (kill-tree! process))
               close! (fn []
                        (when (compare-and-set! closed? false true)
                          (let [was-alive? (or @killed? (.isAlive process))]
                            (try
                              (destroy!)
                              (when (.isAlive process)
                                (try (.waitFor process 250 TimeUnit/MILLISECONDS)
                                     (catch InterruptedException _
                                       (.interrupt (Thread/currentThread)))))
                              (finally
                                (close-quietly! stdin)
                                (close-quietly! stdout)
                                (close-quietly! stderr)
                                (when on-close
                                  (try (on-close was-alive?) (catch Throwable _ nil)))
                                (when (and own-work-dir? work-dir)
                                  (fs/delete-tree-quietly! work-dir))))))
                        nil)]
           {:process   process
            :pid       pid
            :stdin     stdin
            :stdout    stdout
            :stderr    stderr
            :work-dir  work-dir
            :alive?    (fn [] (.isAlive process))
            :exit-code (fn []
                         (when-not (.isAlive process)
                           (try (.exitValue process)
                                (catch IllegalThreadStateException _ nil))))
            :wait-for  (fn [timeout-ms]
                         (boolean (.waitFor process (long (max 0 (or timeout-ms 0))) TimeUnit/MILLISECONDS)))
            :destroy!  destroy!
            :close!    close!})
         (catch Throwable t
           (try (kill-tree! process) (catch Throwable _ nil))
           (try (close-quietly! (.getOutputStream process)) (catch Throwable _ nil))
           (try (close-quietly! (.getInputStream process)) (catch Throwable _ nil))
           (try (close-quietly! (.getErrorStream process)) (catch Throwable _ nil))
           (throw t)))))))

(defn- prepare-work-dir! [normalized]
  (if-let [^File existing (:work-dir normalized)]
    (do
      (when-not (Files/isDirectory (.toPath existing) no-links)
        (throw (ex-info (str "Sandbox :work-dir is not an existing non-symlink directory: " existing)
                        {:tool-status "launch_error" :work-dir (str existing)})))
      normalized)
    (let [^File created (try
                          (create-ephemeral-work-dir!)
                          (catch IOException e
                            (throw (ex-info (str "Failed to create ephemeral sandbox work-dir: " (ex-message e))
                                            {:tool-status "launch_error"} e))))
          work-str (.getPath created)]
      (-> normalized
          (assoc :work-dir created
                 :own-work-dir? true
                 :cwd (or (:cwd normalized) work-str)
                 :env (apply-home-overrides (:env normalized) created (platform)))
          (assoc-in [:sandbox :work-dir] work-str)
          (update-in [:sandbox :write-paths] conj work-str)))))

(defn- spawn!*
  [spec host-policy]
  (let [normalized (normalize-policy spec host-policy)
        ready (prepare-work-dir! normalized)]
    (try
      (case (:policy ready)
        :disabled (spawn-process! ready)
        :enforce
        (case (platform)
          :macos
          (if ((:available? macos-mod))
            ((:spawn! macos-mod) ready)
            (throw (ex-info "macOS Seatbelt sandbox backend is unavailable"
                            {:tool-status "launch_error" :platform :macos})))
          :windows
          (if ((:available? win32-mod))
            ((:spawn! win32-mod) ready)
            (throw (ex-info "Windows AppContainer sandbox backend is unavailable"
                            {:tool-status "launch_error" :platform :windows})))
          (throw (ex-info (str "No OS sandbox backend is available for platform: "
                               (System/getProperty "os.name"))
                          {:tool-status "launch_error" :platform :other}))))
      (catch Throwable cause
        (when (:own-work-dir? ready)
          (fs/delete-tree-quietly! (:work-dir ready)))
        (throw cause)))))

(defn- spawn!
  "Normalize spec, provision ephemeral work-dir if needed, dispatch to active OS
  sandbox backend (or direct ProcessBuilder when :policy is :disabled), and return
  a SandboxProcess map. 2-arity accepts an authoritative `host-policy`."
  ([spec] (spawn!* spec (policy)))
  ([spec host-policy] (spawn!* spec host-policy)))

(defn- close! []
  (when-let [close-win (:close! win32-mod)]
    (try (close-win) (catch Throwable _ nil)))
  nil)

{:policy                     policy
 :platform                   platform
 :available?                 available?
 :assert-non-surrogate-path! assert-non-surrogate-path!
 :normalize-policy           normalize-policy
 :spawn!                     spawn!
 :spawn-process!             spawn-process!
 :close!                     close!
 :system-dir?                workspace/system-dir?
 :delete-tree-quietly!       fs/delete-tree-quietly!
 :owned-namespaces           @owned-namespaces
 :macos                      macos-mod
 :win32                      win32-mod}
