;; OS-level process sandbox plugin providing :sandbox/policy, :sandbox/spawn,
;; and :sandbox/helpers (all :unmodifiable).
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.fs :as fs]
         '[cordis.workspace :as workspace])
(import '[java.io BufferedReader File]
        '[java.nio.charset StandardCharsets]
        '[java.nio.file Files Path]
        '[java.util Locale])

(def ^:private host-config (cordis/current-host-config))
(def ^:private core-res (cordis/current-resource :llm.sandbox/core))
(def ^:private ^File core-file
  (io/file (.getParentFile (.getAbsoluteFile ^File (io/file *file*))) "sandbox" "core.clj"))

(defn- default-env-policy []
  (if-let [^String raw (System/getenv "CORDIS_SANDBOX_POLICY")]
    (if (= "disabled" (.toLowerCase ^String (str/trim raw) Locale/ROOT))
      :disabled
      :enforce)
    :enforce))

(defn- parse-host-policy [raw]
  (let [p (cond
            (keyword? raw) (when (#{:enforce :disabled} raw) raw)
            (string? raw) (case (.toLowerCase ^String (str/trim raw) Locale/ROOT)
                            "enforce" :enforce
                            "disabled" :disabled
                            nil)
            :else nil)]
    (or p
        (throw (ex-info (str "Invalid :sandbox/policy in host-config: " (pr-str raw)
                             " (expected :enforce or :disabled)")
                        {:tool-status "launch_error" :reason :invalid-sandbox-policy :value raw})))))

(defn- remove-namespaces! [ns-syms]
  (doseq [ns-sym ns-syms]
    (when (and (symbol? ns-sym) (find-ns ns-sym))
      (try (remove-ns ns-sym) (catch Throwable _ nil)))))

(defn- load-core-generation! [^File f]
  (let [space (create-ns (gensym "cordis.sandbox.core"))
        gen-ns (ns-name space)]
    (try
      (let [mod (binding [*ns* space
                          *compile-files* false]
                  (refer 'clojure.core)
                  (with-open [^BufferedReader reader (Files/newBufferedReader (.toPath f) StandardCharsets/UTF_8)]
                    (clojure.lang.Compiler/load reader (str f) (.getName f))))]
        {:module mod
         :namespaces (into [gen-ns] (:owned-namespaces mod))})
      (catch Throwable cause
        (when-let [owned-var (ns-resolve space 'owned-namespaces)]
          (let [owned (try @(deref owned-var) (catch Throwable _ nil))]
            (when (sequential? owned)
              (remove-namespaces! owned))))
        (remove-namespaces! [gen-ns])
        (throw cause)))))

(defn- with-core! [f]
  ((:with-resource core-res)
   (fn [cell]
     (let [mod (or (:module @cell)
                   (locking cell
                     (or (:module @cell)
                         (let [{:keys [module namespaces]} (load-core-generation! core-file)]
                           (swap! cell assoc
                                  :module module
                                  :namespaces namespaces
                                  :cleanup {:core (fn [_]
                                                    (when-let [close-fn (:close! module)]
                                                      (try (close-fn) (catch Throwable _ nil)))
                                                    (remove-namespaces! namespaces))})
                           module))))]
       (f mod)))))

(def ^:private resolved-policy
  (if (and (map? host-config) (some? (:sandbox/policy host-config)))
    (parse-host-policy (:sandbox/policy host-config))
    (default-env-policy)))

(defn- parse-host-workspace-root [raw]
  (cond
    (nil? raw) nil

    (not (string? raw))
    (throw (ex-info (str "Invalid :workspace/root in host-config: expected string or nil, got " (pr-str raw))
                    {:tool-status "launch_error" :reason :invalid-workspace :value raw}))

    (or (str/blank? raw) (str/includes? ^String raw "\u0000"))
    (throw (ex-info "Invalid :workspace/root in host-config: must be a non-blank string without NUL bytes"
                    {:tool-status "launch_error" :reason :invalid-workspace :value raw}))

    :else
    (let [trimmed (str/trim ^String raw)
          device-root? (fn [^String s]
                         (boolean (re-find #"(?i)^[\\/]{2}[?.][\\/](?:volume\{[^}]+\}|globalroot)(?:[\\/]|$)" s)))]
      (when (or (workspace/system-dir? raw)
                (workspace/system-dir? trimmed)
                (device-root? raw)
                (device-root? trimmed))
        (throw (ex-info (str "Refusing to use system directory as :workspace/root: " trimmed)
                        {:tool-status "launch_error" :reason :invalid-workspace :value trimmed})))
      trimmed)))

(def ^:private resolved-workspace-root
  (when (map? host-config)
    (parse-host-workspace-root (:workspace/root host-config))))

(defn- strip-workspace-env [env]
  (into {}
        (remove (fn [[k _]]
                  (and (string? k)
                       (= "CORDIS_WORKSPACE" (.toUpperCase ^String k Locale/ROOT)))))
        env))

(defn- append-path [paths ^String p]
  (if (or (nil? paths) (sequential? paths) (set? paths))
    (conj (vec paths) p)
    paths))

(defn- validate-raw-spec-fields! [spec eff-policy]
  (let [raw-sb (:sandbox spec)
        raw-env (:env spec)
        raw-ws (:workspace-root spec)]
    (when (and (some? raw-sb) (not (map? raw-sb)))
      (throw (ex-info "Expected :sandbox to be a map" {:sandbox raw-sb})))
    (when (some? raw-ws)
      (let [s (cond
                (string? raw-ws) raw-ws
                (instance? File raw-ws) (.getPath ^File raw-ws)
                (instance? Path raw-ws) (.toString ^Path raw-ws)
                :else (throw (ex-info "Expected :workspace-root to be a path string, File, or Path"
                                      {:workspace-root raw-ws :tool-status "launch_error"})))]
        (when (or (str/blank? s)
                  (str/includes? s "\u0000")
                  (re-find #"(?i)^[\\/]{2}[?.][\\/](?:volume\{[^}]+\}|globalroot)(?:[\\/]|$)" s))
          (throw (ex-info "Invalid :workspace-root path" {:workspace-root raw-ws :tool-status "launch_error"})))
        (let [^Path p (if (instance? Path raw-ws) ^Path raw-ws (.toPath (io/file s)))
              ^Path p-norm (.normalize (.toAbsolutePath p))]
          (when (or (Files/isSymbolicLink p) (Files/isSymbolicLink p-norm))
            (throw (ex-info (str "Sandbox :workspace-root must not be a symbolic link: " s)
                            {:workspace-root raw-ws :tool-status "launch_error"})))
          ;; Reuse core's Windows name-surrogate / junction validator BEFORE host substitution.
          (with-core! (fn [core] ((:assert-non-surrogate-path! core) p-norm eff-policy)))
          (when (or (workspace/system-dir? p-norm)
                    (workspace/system-dir? (workspace/canonicalize-path p-norm)))
            (throw (ex-info (str "Sandbox :workspace-root must not be a system directory: " s)
                            {:workspace-root raw-ws :tool-status "launch_error"}))))))
    (when (some? raw-env)
      (when-not (map? raw-env)
        (throw (ex-info "Expected :env to be a map of strings" {:env raw-env})))
      (doseq [[k v] raw-env]
        (when-not (and (string? k) (not (str/blank? k)) (not (str/includes? k "=")) (not (str/includes? k "\u0000")))
          (throw (ex-info (str "Invalid environment variable name: " (pr-str k)) {:key k})))
        (when-not (and (string? v) (not (str/includes? v "\u0000")))
          (throw (ex-info (str "Invalid environment variable value for " k) {:key k :value v})))))))

(defn- enforce-policy [spec]
  (when-not (map? spec)
    (throw (ex-info "Expected sandbox spec to be a map" {:spec spec})))
  (let [req (:policy spec)
        eff-policy (if (nil? req) resolved-policy req)]
    (when (and (= :enforce resolved-policy) (= :disabled req))
      (throw (ex-info "Cannot weaken sandbox policy from :enforce to :disabled"
                      {:tool-status "launch_error"
                       :reason :policy-violation
                       :host-policy resolved-policy
                       :requested-policy req})))
    (validate-raw-spec-fields! spec eff-policy)
    (let [raw-sb (:sandbox spec)
          ws-access (if (and (map? raw-sb) (contains? raw-sb :workspace-access))
                      (:workspace-access raw-sb)
                      :read-write)
          _ (when-not (contains? #{:read-write :read-only :none} ws-access)
              (throw (ex-info (str "Invalid sandbox :workspace-access " (pr-str ws-access)
                                   "; expected :read-write, :read-only, or :none")
                              {:tool-status "launch_error"
                               :reason :invalid-workspace-access
                               :workspace-access ws-access})))
          spec1 (if (nil? req)
                  (assoc spec :policy resolved-policy)
                  spec)]
      (if resolved-workspace-root
        (case ws-access
          :read-write
          (-> spec1
              (assoc :workspace-root resolved-workspace-root)
              (update-in [:sandbox :write-paths] append-path resolved-workspace-root)
              (update-in [:sandbox :read-paths] append-path resolved-workspace-root)
              (assoc :env (assoc (strip-workspace-env (or (:env spec1) {}))
                                 "CORDIS_WORKSPACE" resolved-workspace-root)))

          :read-only
          (-> spec1
              (assoc :workspace-root resolved-workspace-root)
              (update-in [:sandbox :read-paths] append-path resolved-workspace-root)
              (assoc :env (assoc (strip-workspace-env (or (:env spec1) {}))
                                 "CORDIS_WORKSPACE" resolved-workspace-root)))

          :none
          (let [clean-spec (assoc spec1 :workspace-root resolved-workspace-root)]
            (if (map? (:env clean-spec))
              (update clean-spec :env strip-workspace-env)
              clean-spec)))
        (if (= :none ws-access)
          (if (map? (:env spec1))
            (update spec1 :env strip-workspace-env)
            spec1)
          spec1)))))

(defn- guarded-spawn! [spec]
  (let [enforced (enforce-policy spec)]
    (with-core! (fn [core] ((:spawn! core) enforced resolved-policy)))))

(defn- guarded-assert-non-surrogate-path!
  ([path]
   (with-core! (fn [core] ((:assert-non-surrogate-path! core) path resolved-policy))))
  ([path req-policy]
   (let [eff (if (nil? req-policy) resolved-policy req-policy)]
     (when-not (contains? #{:enforce :disabled} eff)
       (throw (ex-info (str "Invalid sandbox :policy " (pr-str eff) "; expected :enforce or :disabled")
                       {:tool-status "launch_error"
                        :reason :invalid-sandbox-policy
                        :policy eff})))
     (when (and (= :enforce resolved-policy) (= :disabled eff))
       (throw (ex-info "Cannot weaken sandbox policy from :enforce to :disabled"
                       {:tool-status "launch_error"
                        :reason :policy-violation
                        :host-policy resolved-policy
                        :requested-policy eff})))
     (with-core! (fn [core] ((:assert-non-surrogate-path! core) path eff))))))

(def ^:private helpers
  {:system-dir?                workspace/system-dir?
   :delete-tree-quietly!       fs/delete-tree-quietly!
   :assert-non-surrogate-path! guarded-assert-non-surrogate-path!})

{:resources {:llm.sandbox/core
             {:adapter :state-cell
              :overlap :overlap-allowed
              :config {:init-fn (fn [] {:module nil :namespaces [] :cleanup {}})
                       :close-event :close
                       :close-notify-key :cleanup}}}
 :provides {:sandbox/policy  resolved-policy
            :sandbox/spawn   guarded-spawn!
            :sandbox/helpers helpers}
 :options  {:sandbox/policy  {:accepts? #{:enforce :disabled} :unmodifiable true}
            :sandbox/spawn   {:accepts? ifn? :unmodifiable true}
            :sandbox/helpers {:accepts? map? :unmodifiable true}}}
