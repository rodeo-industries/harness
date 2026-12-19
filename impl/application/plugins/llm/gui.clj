(require '[clojure.java.io :as io]
         '[clojure.java.process :as process]
         '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.fs :as fs]
         '[cordis.workspace :as workspace])

(def ^:private plugin-dir (.getParentFile (io/file *file*)))
(def ^:private host-config (cordis/current-host-config))

(defn- optional-service [{:keys [entrypoint-value]} k]
  (when entrypoint-value
    (try
      (entrypoint-value k)
      (catch clojure.lang.ExceptionInfo e
        (when-not (= k (:name (ex-data e))) (throw e))))))

(defn- resolve-store [context]
  (or (:chat/store context)
      (try
        (when-let [store-fn (optional-service context :threads/store)]
          (store-fn context))
        (catch Exception _ nil))))

(defn- powershell-command []
  (or (fs/find-on-path ["pwsh.exe" "powershell.exe"])
      "powershell.exe"))

(defn- windows-builder-script [pres]
  (let [explicit (some-> (:windows-bundle-builder pres) not-empty io/file)
        cordis-ps1 (io/file plugin-dir "native/windows/build_and_run.ps1")
        ordered (cond-> []
                  explicit (conj explicit)
                  true (conj cordis-ps1))]
    (some #(when (.isFile ^java.io.File %) (.getAbsolutePath ^java.io.File %)) ordered)))

(defn- resolve-windows-executable [{:keys [entrypoint-value]}]
  (let [pres (try (entrypoint-value :desktop/presentation) (catch Exception _ {}))
        env-exe (some-> (System/getenv "CORDIS_DESKTOP_EXE") not-empty io/file)
        pres-exe (some-> (:windows-executable pres) not-empty io/file)
        builder (windows-builder-script pres)
        prebuilt (for [dir-rel ["native/windows/.build/dev-win-x64"
                                "native/windows/bin/Release/net8.0-windows/win-x64/publish"
                                "native/windows/bin/Release/net8.0-windows"]]
                   (io/file plugin-dir dir-rel "Cordis.exe"))]
    (or (when (and env-exe (.isFile env-exe)) (.getAbsolutePath env-exe))
        (when (and pres-exe (.isFile pres-exe)) (.getAbsolutePath pres-exe))
        (when builder
          (let [out (process/exec (powershell-command)
                                  "-NoProfile" "-ExecutionPolicy" "Bypass"
                                  "-File" builder "-BuildOnly")
                path (last (remove str/blank? (map str/trim (str/split-lines (or out "")))))]
            (when (and path (.isFile (io/file path)))
              (.getAbsolutePath (io/file path)))))
        (some #(when (.isFile ^java.io.File %) (.getAbsolutePath ^java.io.File %)) prebuilt)
        (throw (ex-info "Could not locate or build Cordis.exe for Windows" {})))))

(defn- resolve-desktop-executable [{:keys [entrypoint-value] :as context}]
  (let [os (System/getProperty "os.name")]
    (cond
      (= "Mac OS X" os)
      (let [pres (optional-service context :desktop/presentation)
            build (or (:bundle-builder pres)
                      (str (io/file plugin-dir "native/script/build_and_run.sh")))
            bundle (str/trim (process/exec build "--build"))
            executable (str/trim (process/exec "/usr/bin/plutil" "-extract" "CFBundleExecutable" "raw"
                                               (str (io/file bundle "Contents/Info.plist"))))]
        (str (io/file bundle "Contents/MacOS" executable)))

      (fs/windows-os? os)
      (resolve-windows-executable context)

      :else
      (throw (ex-info "The Cordis desktop window requires macOS or Windows" {})))))

(defn- ensure-http-server! [context]
  (or (optional-service context :http-server/start!)
      (when-let [register! (:register-plugin! context)]
        (when-not (optional-service context :harness/attachments)
          (register! "cordis/plugins/llm/attachments"))
        (when-not (optional-service context :server/handler)
          (register! "cordis/plugins/llm/server"))
        (register! "cordis/plugins/llm/http-server")
        (optional-service context :http-server/start!))
      (throw (ex-info "HTTP server plugin is unavailable; load cordis/plugins/llm/http-server" {}))))

(defn- launch-pane! [context]
  (let [start-http! (ensure-http-server! context)
        store (resolve-store context)
        runs (optional-service context :harness/runs)
        _ (when (and store runs (:reconcile! runs))
            ((:reconcile! runs) context store))
        server (start-http! context {:host "127.0.0.1"
                                     :port 0
                                     :store store})]
    (try
      (let [desktop-session (when-let [issue-desktop! (:issue-desktop-session! server)]
                              (issue-desktop!))
            executable (resolve-desktop-executable context)
            env (cond-> {"CORDIS_SERVER_TOKEN" (:token server)}
                  (:token desktop-session) (assoc "CORDIS_DESKTOP_TOKEN" (:token desktop-session))
                  (:workspace/root context) (assoc "CORDIS_WORKSPACE" (:workspace/root context)))
            child (process/start {:out :inherit :err :inherit :env env} executable "--server" (:url server))]
        (try
          (.waitFor child)
          (finally
            (when (.isAlive child) (.destroy child)))))
      (finally
        (when-let [mark-draining! (:mark-draining! server)]
          (try (mark-draining!) (catch Exception _)))
        (when (and store runs (:list-active runs) (:cancel! runs))
          (doseq [{:keys [run-id]} (try ((:list-active runs)) (catch Exception _ nil))]
            (try ((:cancel! runs) context store run-id) (catch Exception _))))
        (when-let [stop! (:stop! server)]
          (try (stop! 1) (catch Exception _)))))))

(defn- launch-remote-pane! [context server-url]
  (let [executable (resolve-desktop-executable context)
        opts (cond-> {:out :inherit :err :inherit}
               (:workspace/root context) (assoc :env {"CORDIS_WORKSPACE" (:workspace/root context)}))
        child (process/start opts executable "--server" server-url)]
    (try
      (.waitFor child)
      (finally (when (.isAlive child) (.destroy child))))))

(defn- desktop [{:keys [args] :as context}]
  (let [{:keys [workspace] remaining :args} (workspace/extract-workspace-arg args)
        ws (or (some-> (not-empty (some-> workspace str str/trim)) io/file .getCanonicalPath)
               (:workspace/root context)
               (:workspace/root host-config)
               (not-empty (System/getenv "CORDIS_WORKSPACE")))
        context (cond-> (assoc context :args remaining)
                  ws (assoc :workspace/root ws))]
    (cond
      (empty? remaining) (launch-pane! context)
      (and (= 2 (count remaining)) (= "--server" (first remaining)))
      (launch-remote-pane! context (second remaining))
      :else (throw (ex-info "Expected no desktop arguments, --server URL, or --workspace PATH" {})))))

(defn- text? [s] (and (string? s) (not (str/blank? s))))

(defn- home? [{:keys [greetings prompt] :as home}]
  (and (map? home) (string? prompt) (vector? greetings)
       (every? (fn [item]
                 (and (vector? item) (= 2 (count item)) (integer? (first item))
                      (<= 0 (first item) 23) (text? (second item))))
               greetings)
       (= 0 (ffirst greetings))
       (apply < (map first greetings))))

(defn- model-preset? [{:keys [label model description default] :as preset}]
  (and (map? preset)
       (text? label)
       (text? model)
       (or (nil? description) (string? description))
       (or (nil? default) (boolean? default))))

(defn- presentation? [{:keys [name css labels bundle-builder windows-executable windows-bundle-builder
                              asset-root assets home model_presets watch-files watch-plugin] :as presentation}]
  (and (map? presentation) (text? name)
       (or (nil? bundle-builder) (text? bundle-builder))
       (or (nil? windows-executable) (text? windows-executable))
       (or (nil? windows-bundle-builder) (text? windows-bundle-builder))
       (or (nil? asset-root) (and (text? asset-root) (not (str/includes? asset-root "\u0000"))))
       (or (nil? assets) (and (vector? assets)
                              (every? #(and (text? %) (not (str/includes? % "\u0000"))) assets)))
       (or (nil? css) (string? css))
       (or (nil? labels) (and (map? labels) (every? string? (vals labels))))
       (or (nil? home) (home? home))
       (or (nil? model_presets) (and (vector? model_presets) (seq model_presets) (every? model-preset? model_presets)))
       (or (and (nil? watch-plugin) (nil? watch-files))
           (and (text? watch-plugin) (vector? watch-files)
                (every? #(and (text? %) (not (str/includes? % "\u0000"))) watch-files)))))

{:requires #{}
 :target :app/run
 :transform (constantly desktop)
 :provides {:desktop/presentation {:name "Cordis"}}
 :options {:desktop/presentation {:accepts? presentation?}}}
