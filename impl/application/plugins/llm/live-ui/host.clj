;; Opt-in host for the live canvas. Only the startup runner receives Cordis's
;; guarded lifecycle API. The running tool can request a bounded program, never
;; supply source text, choose a target, or obtain a host capability.
(require '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.fs :as fs])
(import '[java.nio.charset StandardCharsets]
        '[java.util.concurrent ArrayBlockingQueue CompletableFuture])

(def ^:private lookup (cordis/current-lookup))
(def ^:private plugin-id "cordis/plugins/live-canvas-actions")

;; Build source from a closed vocabulary. No untrusted string is read as a
;; symbol, keyword or form. Even nested keys and values must be plain literals.
(def ^:private fields
  #{:op :theme :layout :title :subtitle :density :motion :id :ids :card :index
    :card_id :item :item_id :patch :kind :body :items :art :tone :span :icon
    :value :done :time :text})

(def ^:private max-buttons 8)
(def ^:private max-ops-per-button 8)
(def ^:private id-pattern #"^[A-Za-z0-9_-]{1,48}$")
(def ^:private button-tool-pattern #"^press_[a-z0-9_]{1,40}$")

(defn- reject! [message]
  (throw (ex-info message {:reason :invalid-program})))

(declare literal)

(defn- check-fields! [data label]
  (when-not (map? data) (reject! (str "Expected " label)))
  (doseq [k (keys data)]
    (when-not (fields k) (reject! "Unknown program field"))))

(defn- emit-map [data separator]
  (check-fields! data "map in program")
  (str "{" (str/join separator
                     (for [k (sort-by name (keys data))]
                       (str k " " (literal (get data k))))) "}"))

(defn- literal [x]
  (cond
    (string? x) (binding [*print-readably* true *print-dup* false
                          *print-length* nil *print-level* nil] (pr-str x))
    (nil? x) "nil"
    (or (boolean? x) (integer? x)) (str x)
    (vector? x) (str "[" (str/join " " (map literal x)) "]")
    (map? x) (emit-map x " ")
    :else (reject! "Unsupported program literal")))

(defn- emit-operation [{:keys [op] :as data}]
  ;; The canvas has validated the values. Compile assignments into native
  ;; Clojure, retaining the reducer's live referential checks for object edits.
  (check-fields! data "operation map")
  (if-let [keys-to-write (case op
                           "set_theme" [:theme :motion :density]
                           "set_layout" [:layout :motion :density]
                           "set_header" [:title :subtitle]
                           nil)]
    (let [allowed (conj (set keys-to-write) :op)
          writes (filterv #(contains? data %) keys-to-write)]
      (when-not (every? allowed (keys data))
        (reject! "Unexpected field in direct assignment"))
      (when (empty? writes)
        (reject! "Direct assignment requires at least one field"))
      (str "(assoc" (apply str (for [k writes]
                                 (str " " k " " (literal (get data k))))) ")"))
    (str "(step " (emit-map data "\n             ") ")")))

(defn- emit-handler [i {:keys [tool_name operations]}]
  (when-not (and (vector? operations) (<= 1 (count operations) max-ops-per-button))
    (reject! "Expected one to eight operations per handler"))
  (str "(defn action-" i " " (literal tool_name) "\n"
       "  [scene step]\n"
       "  (-> scene\n      "
       (str/join "\n      " (map emit-operation operations)) "))\n"))

(defn- compile-source [revision buttons]
  (when-not (and (vector? buttons) (<= (count buttons) max-buttons))
    (reject! "Expected up to eight controls"))
  (doseq [{:keys [id tool_name]} buttons]
    (when-not (and (string? id) (re-matches id-pattern id)
                   (string? tool_name) (re-matches button-tool-pattern tool_name))
      (reject! "Invalid control or tool name")))
  (when-not (and (= (count buttons) (count (distinct (map :id buttons))))
                 (= (count buttons) (count (distinct (map :tool_name buttons)))))
    (reject! "Duplicate control id or tool name"))
  (let [actions (map-indexed (fn [i {:keys [id]}] (str (literal id) " action-" i)) buttons)
        tools (for [{:keys [id tool_name]} buttons]
                (str (literal tool_name) " (tool " (literal id) " " (literal tool_name) ")"))]
    (str "(require '[cordis :as cordis])\n"
         "(def lookup (cordis/current-lookup))\n"
         "(def revision " (long revision) ")\n\n"
         (str/join "\n" (map-indexed emit-handler buttons))
         "\n(def actions {" (str/join "\n              " actions) "})\n\n"
         "(defn tool [id tool-name]\n"
         "  {:description \"Press a live canvas control at the current expected_version.\"\n"
         "   :read-only? false :typed-args? true\n"
         "   :arguments [{:name \"expected_version\" :type :integer :minimum 0\n"
         "                :description \"Current scene version.\"}]\n"
         "   :invoke-with-context!\n"
         "   (fn [site args stopped?]\n"
         "     (when (stopped?) (throw (ex-info \"Stopped\" {:reason :stopped})))\n"
         "     ((lookup :live-ui/invoke-button!) site\n"
         "      {:plugin_revision revision :button_id id :tool_name tool-name\n"
         "       :expected_version (:expected_version args)}))})\n\n"
         "(defn catalog [context]\n"
         "  (if (try (= revision (:plugin_revision ((lookup :live-ui/scene) context)))\n"
         "           (catch Exception _ false))\n"
         "    {" (str/join "\n     " tools) "}\n"
         "    {}))\n\n"
         "{:target :chat/extensions\n"
         " :requires #{:live-ui/scene :live-ui/invoke-button!}\n"
         " :provides {:live-ui/program {:revision revision :actions actions}}\n"
         " :options {:live-ui/program {:accepts? map?}}\n"
         " :extends {:chat/extensions {:assoc-unique [:live-ui-compiled {:tools catalog}]}}}\n")))

(defn- publish! [publish previous buttons]
  (let [source (compile-source (inc (long (or (:revision previous) 0))) buttons)
        digest (fs/sha256-hex (.getBytes ^String source StandardCharsets/UTF_8))
        ;; The host is the authority for the committed revision. Do all
        ;; potentially failing compilation and hashing before publication.
        result (if previous
                 (publish plugin-id source {:expected-revision (:revision previous)})
                 (publish plugin-id source))]
    {:id (:id result) :origin (name (:origin result)) :revision (:revision result)
     :sha256 digest :source source
     :previous_source (:source previous) :previous_sha256 (:sha256 previous)}))

(defn- execute [revision button-id scene step]
  (let [program (lookup :live-ui/program)
        action (get-in program [:actions button-id])]
    (when-not (and (= revision (:revision program)) action)
      (throw (ex-info "The compiled control is no longer active" {:reason :stale-plugin-tool})))
    (action scene step)))

(defn- serve-edits! [^ArrayBlockingQueue inbox reload! initial]
  (loop [current initial]
    (let [request (.take inbox)]
      (when-not (= ::stop request)
        (let [{:keys [expected buttons response]} request
              result (try
                       (when-not (= expected (:revision current))
                         (throw (ex-info "Stale canvas program" {:reason :revision-conflict})))
                       (publish! reload! current buttons)
                       (catch Throwable t t))]
          (.complete ^CompletableFuture response result)
          (recur (if (instance? Throwable result) current result)))))))

(defn- edit-client [^ArrayBlockingQueue inbox accepting?]
  ;; Do not give tool invocations access to the worker, runner or :host/admin.
  ;; A cancellation after submission must still observe the commit outcome.
  (fn [expected buttons]
    (let [response (CompletableFuture.)]
      (locking inbox
        (when-not (and @accepting? (.offer inbox {:expected expected :buttons buttons :response response}))
          (throw (ex-info "Canvas compiler is unavailable" {:reason :unavailable}))))
      (let [result (.join response)]
        (if (instance? Throwable result) (throw result) result)))))

(defn- run-host [run context]
  (let [{:keys [define-plugin! reload-plugin-source!]} (:host/admin context)]
    (when-not (and define-plugin! reload-plugin-source!)
      (throw (ex-info "The live canvas requires the guarded Cordis host" {:reason :unavailable})))
    (let [initial (publish! define-plugin! nil [])
          ;; The state lock permits one outstanding edit. Reserve one extra
          ;; slot for shutdown so even an interrupted runner can signal it.
          inbox (ArrayBlockingQueue. 2)
          accepting? (volatile! true)
          worker (Thread. ^Runnable #(serve-edits! inbox reload-plugin-source! initial)
                          "cordis-live-canvas-compiler")]
      (.start worker)
      (try
        ((lookup :live-ui/install-program!)
         {:initial initial :replace! (edit-client inbox accepting?) :execute execute})
        (run context)
        (finally
          (locking inbox
            (vreset! accepting? false)
            (.add inbox ::stop))
          (.join worker))))))

{:target :app/run
 :requires #{:live-ui/install-program! :live-ui/scene :live-ui/invoke-button! :chat/extensions}
 :transform (fn [run] (fn [context] (run-host run context)))}
