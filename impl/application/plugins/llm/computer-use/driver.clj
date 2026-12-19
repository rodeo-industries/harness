;; Platform native helper resolution and process spawning for cordis/plugins/llm/computer-use.
;; Evaluated in a fresh anonymous namespace (no ns declaration); returns a module map.
(require '[clojure.java.io :as io]
         '[clojure.string :as str])
(import '[java.io File]
        '[java.lang ProcessBuilder ProcessHandle]
        '[java.util Locale])

(defn- current-os
  ([] (current-os (System/getProperty "os.name")))
  ([os-name]
   (let [^String raw (if (string? os-name) os-name "")
         os (.toLowerCase raw Locale/ROOT)]
     (cond
       (or (= os "mac os x") (str/starts-with? os "mac") (str/includes? os "darwin")) :macos
       (str/starts-with? os "windows") :windows
       :else :unsupported))))

(defn- executable-candidate? [^File f os]
  (and f (.isFile f) (or (= os :windows) (.canExecute f))))

(defn- ancestor-matching
  "Walk up from `dir` matching directory names from leaf to root."
  (^File [^File dir expected-names] (ancestor-matching dir expected-names false))
  (^File [^File dir expected-names ignore-case?]
   (loop [^File cur dir
          [expected & more] expected-names]
     (when (and cur expected
                (if ignore-case?
                  (= (.toLowerCase ^String expected Locale/ROOT)
                     (.toLowerCase (.getName cur) Locale/ROOT))
                  (= expected (.getName cur))))
       (if (seq more)
         (recur (.getParentFile cur) more)
         cur)))))

(defn- bundled-helper-candidates
  "Locate packaged helper binaries relative to Cordis runtime locations."
  [plugin-dir os]
  (let [plugin-file (when plugin-dir (io/file plugin-dir))
        runtime-home (some-> (not-empty (System/getenv "CORDIS_RUNTIME_HOME")) io/file)
        ^File java-home (some-> (not-empty (System/getProperty "java.home")) io/file)
        contents-from-java (when (and (= os :macos) java-home)
                             (some-> (ancestor-matching (.getParentFile java-home) ["runtimes" "Resources"])
                                     .getParentFile))
        contents-from-plugin (when (and (= os :macos) plugin-file)
                               (ancestor-matching plugin-file ["llm" "plugins" "Resources" "Contents"]))
        resources-from-plugin (when (and (= os :windows) plugin-file)
                                (ancestor-matching plugin-file ["llm" "plugins" "resources"] true))]
    (case os
      :macos
      (vec
        (distinct
          (keep identity
                [(when contents-from-java
                   (io/file contents-from-java "Helpers" "CordisComputerUse.app" "Contents" "MacOS" "CordisComputerUse"))
                 (when contents-from-plugin
                   (io/file contents-from-plugin "Helpers" "CordisComputerUse.app" "Contents" "MacOS" "CordisComputerUse"))
                 (when runtime-home
                   (io/file runtime-home "computer-use" "CordisComputerUse.app" "Contents" "MacOS" "CordisComputerUse"))
                 (when plugin-file
                   (io/file plugin-file "computer-use" "macos" ".build" "CordisComputerUse.app"
                            "Contents" "MacOS" "CordisComputerUse"))])))

      :windows
      (vec
        (distinct
          (keep identity
                [(when runtime-home
                   (io/file runtime-home "computer-use" "CordisComputerUse.exe"))
                 (when java-home
                   (let [p (.getParentFile java-home)]
                     (when (and p (= "runtimes" (.toLowerCase (.getName p) Locale/ROOT)))
                       (io/file p "computer-use" "CordisComputerUse.exe"))))
                 (when resources-from-plugin
                   (io/file resources-from-plugin "runtimes" "computer-use" "CordisComputerUse.exe"))
                 (when resources-from-plugin
                   (io/file resources-from-plugin "helpers" "computer-use" "CordisComputerUse.exe"))
                 (when plugin-file
                   (io/file plugin-file "computer-use" "windows" ".build" "win-x64" "CordisComputerUse.exe"))])))

      [])))

(defn- resolve-helper-binary
  "Resolve the platform-native computer-use helper binary path.
  Priority:
    1. CORDIS_CU_HELPER_BIN environment variable
    2. :helper-bin from settings
    3. Packaged helper in Contents/Helpers (macOS) or runtimes/computer-use (Windows)
    4. Dev build cache under computer-use/{macos,windows}/.build/"
  [{:keys [plugin-dir helper-bin os]}]
  (let [eff-os (or os (current-os))
        explicit (or (not-empty (System/getenv "CORDIS_CU_HELPER_BIN"))
                     (not-empty helper-bin))]
    (if explicit
      (let [f (io/file explicit)]
        (if (executable-candidate? f eff-os)
          {:ok? true :os eff-os :path (.getAbsolutePath f) :source :explicit}
          {:ok? false :os eff-os
           :message (str "Configured computer-use helper binary is missing or not executable: " explicit)}))
      (if-let [^File found (some #(when (executable-candidate? % eff-os) %)
                                 (bundled-helper-candidates plugin-dir eff-os))]
        {:ok? true :os eff-os :path (.getAbsolutePath found) :source :bundled}
        {:ok? false :os eff-os
         :message (case eff-os
                    :macos "macOS computer-use helper binary not found. Run impl/application/plugins/llm/computer-use/macos/script/build.sh to build it."
                    :windows "Windows computer-use helper binary not found. Run impl/application/plugins/llm/computer-use/windows/build.ps1 to build it."
                    (str "Computer use is only supported on macOS and Windows (detected: " (System/getProperty "os.name") ")."))}))))

(def ^:private allowed-env-exact
  #{"PATH" "HOME" "USER" "LOGNAME" "TMPDIR" "TMP" "TEMP" "LANG" "DISPLAY"
    "SYSTEMROOT" "WINDIR" "USERPROFILE" "APPDATA" "LOCALAPPDATA"
    "PROGRAMFILES" "PROGRAMFILES(X86)" "PROGRAMDATA"
    "COMSPEC" "PATHEXT" "OS" "COMPUTERNAME" "USERNAME"
    "HOMEDRIVE" "HOMEPATH" "NUMBER_OF_PROCESSORS" "PROCESSOR_ARCHITECTURE"})

(defn- allowed-env-key? [k]
  (when (string? k)
    (let [u (.toUpperCase ^String k Locale/ROOT)]
      (or (contains? allowed-env-exact u)
          (str/starts-with? u "LC_")
          (str/starts-with? u "XDG_")))))

(defn- sanitize-helper-env
  "Build a clean allowlisted environment map for the native computer-use helper from
  an inherited environment map, excluding all provider API keys and Cordis tokens."
  [inherited-env {:keys [parent-pid]}]
  (let [base (reduce-kv (fn [acc k v]
                          (if (and (allowed-env-key? k) (some? v))
                            (assoc acc (str k) (str v))
                            acc))
                        {}
                        (or inherited-env {}))]
    (cond-> base
      parent-pid (assoc "CORDIS_CU_PARENT_PID" (str parent-pid)))))

(defn- spawn-native-process!
  "Spawn the native computer-use helper directly as a trusted host child process with
  piped stdin/stdout/stderr and minimal sanitized environment."
  [binary-path opts]
  (let [^java.util.List cmd [binary-path]
        pb (ProcessBuilder. cmd)
        env (.environment pb)
        inherited (into {} env)
        clean (sanitize-helper-env inherited opts)]
    (.clear env)
    (doseq [[k v] clean]
      (.put env ^String k ^String v))
    (let [proc (.start pb)
          ^ProcessHandle ph (try (.toHandle proc) (catch Throwable _ nil))
          pid (try (.pid proc) (catch Throwable _ nil))
          ;; Use ProcessHandle.destroy / destroyForcibly so OS signals are sent directly
          ;; without blocking on Java ProcessImpl stream-close locks (e.g. macOS JDK).
          signal-proc! (fn [force?]
                         (if ph
                           (if force? (.destroyForcibly ph) (.destroy ph))
                           (if force? (.destroyForcibly proc) (.destroy proc))))]
      {:process proc
       :pid pid
       :stdin (.getOutputStream proc)
       :stdout (.getInputStream proc)
       :stderr (.getErrorStream proc)
       :alive? #(.isAlive proc)
       :destroy-forcibly! (fn [] (try (signal-proc! true) (catch Throwable _)))
       :destroy! (fn []
                   (try (signal-proc! false) (catch Throwable _))
                   (try
                     (when-not (.waitFor proc 750 java.util.concurrent.TimeUnit/MILLISECONDS)
                       (signal-proc! true))
                     (catch InterruptedException _
                       (.interrupt (Thread/currentThread))
                       (try (signal-proc! true) (catch Throwable _)))
                     (catch Throwable _
                       (try (signal-proc! true) (catch Throwable _)))))})))

{:current-os            current-os
 :resolve-helper-binary resolve-helper-binary
 :sanitize-helper-env   sanitize-helper-env
 :spawn-native-process! spawn-native-process!}
