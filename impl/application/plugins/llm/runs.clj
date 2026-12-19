;; Durable run admission, pinned execution planning, cancellation supervision, and turn execution.
(require '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.fs :as fs])
(import '[java.io File]
        '[java.nio.file Files LinkOption OpenOption StandardOpenOption]
        '[java.sql SQLException]
        '[java.time Instant]
        '[java.util UUID]
        '[java.util.concurrent CountDownLatch TimeUnit])

(def ^:private lookup (cordis/current-lookup))
(def ^:private supervisor-res (cordis/current-resource :llm.runs/supervisor))
(def ^:private executor-res (cordis/current-resource :llm.runs/executor))
(def ^:private deadline-sched-res (cordis/current-resource :llm.runs/deadline-scheduler))
(def ^:private cancel-sched-res (cordis/current-resource :llm.runs/cancel-scheduler))
(def ^:private cancel-poll-exec-res (cordis/current-resource :llm.runs/cancel-poll-executor))

(defn- write-json [value] ((lookup :json/write) value))
(defn- read-json [text] ((lookup :json/read) text))
(defn- optional-entrypoint [ctx name] ((lookup :llm/optional-entrypoint) ctx name))
(defn- settings-for [ctx] ((lookup :llm/settings) ctx))
(defn- record-event-in-tx! [ctx tx event] ((lookup :llm/record-event-in-tx!) ctx tx event))
(defn- reason->str [r] ((lookup :llm/reason->str) r))
(defn- error-message [e] ((lookup :llm/error-message) e))
(defn- conj-bounded [v x max-n] ((lookup :llm/conj-bounded) v x max-n))
(defn- missing-optional-table-error? [e table-name] ((lookup :llm/missing-optional-table-error?) e table-name))
(defn- outstanding-calls [messages] ((lookup :llm/outstanding-calls) messages))
(defn- tool-argv [tool text] ((lookup :llm/tool-argv) tool text))
(defn- threads-api [] (lookup :harness/threads))
(defn- now [] (str (Instant/now)))

(def ^:private ^"[Ljava.nio.file.OpenOption;" read-open-opts
  (into-array OpenOption [StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS]))

(defn- ensure-supervisor-state! [st]
  (or (when (:owner-id @st) @st)
      (swap! st
             (fn [s]
               (if (:owner-id s)
                 s
                 (assoc (or s {})
                        :owner-id (str (UUID/randomUUID))
                        :active-runs (or (:active-runs s) {})
                        :cancel-watches (or (:cancel-watches s) {})
                        :in-flight-stores (or (:in-flight-stores s) #{})
                        :cancel-poller (:cancel-poller s)))))))

(defn- with-supervisor [f]
  ((:with-resource supervisor-res)
   (fn [st]
     (ensure-supervisor-state! st)
     (f st))))

(defn- owner-id []
  (with-supervisor (fn [st] (:owner-id @st))))

(defn- safe-swap-cell! [cell f & args]
  (when cell
    (swap! cell (fn [s] (when (some? s) (apply f s args))))))

(defn- stopped-error [] (ex-info "Turn stopped" {:reason :stopped}))

(defn- run-fatal? [e]
  (let [data (ex-data e)]
    (boolean (or (:run-fatal? data)
                 (and (nil? (:tool-status data))
                      (contains? #{:stopped :budget-exceeded} (:reason data)))))))

(defn- run-control []
  ;; Stop only interrupts a registered external operation. SQLite checkpoints
  ;; always get to finish, including the result of a cancelled tool.
  (let [state (atom {})
        mark-stopped! (fn []
                        (let [[old _] (swap-vals! state assoc :stopped? true)]
                          (when (and (:cancel old) (not (:stopped? old)))
                            (:cancel old))))]
    {:stopped? #(:stopped? @state)
     :mark-stopped! mark-stopped!
     :stop! (fn []
              (when-let [cancel (mark-stopped!)]
                (try (cancel) (catch Throwable _)))
              true)
     :with-cancel (fn [cancel work]
                    (try
                      (if (:stopped? (swap! state assoc :cancel cancel))
                        (do (try (cancel) (catch Throwable _)) (throw (stopped-error)))
                        (work))
                      (catch Exception e
                        (throw (if (:stopped? @state) (stopped-error) e)))
                      (finally (swap! state dissoc :cancel))))}))

(defn- emit-event! [context store event]
  (when-let [events (optional-entrypoint context :harness/events)]
    ((:publish! events) context store event)))

(defn- result-entry [call result]
  {:message (cond-> {:role "tool" :tool_call_id (:id call) :content (write-json (dissoc result :image-url :terminal-reply))}
              (:image-url result) (assoc :image-url (:image-url result)))})

(defn- tool-call-name [call]
  (or (get-in call [:function :name])
      (get-in call [:custom :name])))

(defn- tool-call-raw-input [call]
  (if (= "custom" (:type call))
    (or (get-in call [:custom :input]) "")
    (or (get-in call [:function :arguments]) "")))

(defn- tool-event [call result]
  (let [{:keys [tool-outcome]} (threads-api)]
    (assoc (tool-outcome result) :type :tool :id (:id call)
           :name (tool-call-name call))))

(defn- run-tool [tool argv stopped? call-site]
  (let [{:keys [checked-outcome empty-result]} (threads-api)]
    (try
      (checked-outcome
        (if-let [invoke-ctx! (:invoke-with-context! tool)]
          (invoke-ctx! call-site argv stopped?)
          ((:invoke! tool) argv stopped?)))
      (catch Throwable t
        (cond
          (instance? VirtualMachineError t) (throw t)
          (run-fatal? t) (throw t)
          :else (empty-result (or (:tool-status (ex-data t)) "unconfirmed")
                              (error-message t)))))))

(defn- invoke-tool [catalog call stopped? notify! call-site]
  (let [{:keys [empty-result]} (threads-api)
        custom? (= "custom" (:type call))
        name (tool-call-name call)
        arguments (if custom? (get-in call [:custom :input]) (get-in call [:function :arguments]))]
    (if-let [tool (get catalog name)]
      (try
        (let [argv (if custom? [arguments] (tool-argv tool arguments))]
          (notify! (tool-event call {:status "running"}))
          (if (stopped?)
            (empty-result "skipped" "The turn stopped before launch.")
            (run-tool tool argv stopped? call-site)))
        (catch clojure.lang.ExceptionInfo e
          (let [d (ex-data e)]
            (if (and (not (run-fatal? e)) (= "invalid_arguments" (:tool-status d)))
              (cond-> (empty-result "invalid_arguments" (ex-message e))
                (:mechanics? d) (assoc :mechanics true))
              (throw e)))))
      (assoc (empty-result "unknown_tool" (str "Unknown tool " name)) :mechanics true))))

(defn- interrupted-tool-results [messages]
  ;; A call can start only after its predecessor's result is durable.
  (when-let [calls (seq (outstanding-calls messages))]
    (let [{:keys [empty-result]} (threads-api)]
      (map vector calls
           (cons (empty-result "unconfirmed" "No result was saved. Verify external state before repeating this call.")
                 (repeat (empty-result "skipped" "The turn ended before this call started.")))))))

(defn- recover-batch! [messages save-batch! notify!]
  (if-let [results (interrupted-tool-results messages)]
    (let [entries (mapv #(apply result-entry %) results)
          saved-thread (save-batch! entries)]
      (doseq [[call outcome] results] (notify! (tool-event call outcome)))
      [(into messages (map :message) entries) saved-thread])
    [messages nil]))

(defn- cleanup-superseded-attachments! [context store superseded-uuids kept-docs]
  (when (and store (seq superseded-uuids))
    (when-let [delete-file! (:delete-file! (optional-entrypoint context :harness/attachments))]
      (let [kept-uuids (into #{} (keep :uuid) kept-docs)]
        (doseq [u (distinct superseded-uuids)
                :when (and (string? u) (not (contains? kept-uuids u)))]
          (try (delete-file! context store {:uuid u})
               (catch Exception _ nil)))))))

(defn- source-ref-item? [item]
  (boolean (and (map? item) (:source-ref item) (not (bytes? (:bytes item))))))

(defn- sv-get [m str-k kw-k]
  (when (instance? java.util.Map m)
    (let [^java.util.Map jm m]
      (cond
        (.containsKey jm str-k) (.get jm str-k)
        (.containsKey jm kw-k) (.get jm kw-k)
        :else nil))))

(defn- stream-version-matches? [expected actual]
  (cond
    (nil? expected) true
    (nil? actual) false
    (= expected actual) true
    (and (instance? java.util.Map expected) (instance? java.util.Map actual))
    (let [e-size (sv-get expected "size" :size)
          a-size (sv-get actual "size" :size)
          e-mtime (sv-get expected "lastModifiedTime" :lastModifiedTime)
          a-mtime (sv-get actual "lastModifiedTime" :lastModifiedTime)
          e-ctime (sv-get expected "ctime" :ctime)
          a-ctime (sv-get actual "ctime" :ctime)
          e-crtime (sv-get expected "creationTime" :creationTime)
          a-crtime (sv-get actual "creationTime" :creationTime)
          e-dev (sv-get expected "dev" :dev)
          a-dev (sv-get actual "dev" :dev)
          e-ino (sv-get expected "ino" :ino)
          a-ino (sv-get actual "ino" :ino)
          e-fk (sv-get expected "fileKey" :fileKey)
          a-fk (sv-get actual "fileKey" :fileKey)]
      (and (= (some-> e-size long) (some-> a-size long))
           (= (some-> e-mtime str) (some-> a-mtime str))
           (if (or (some? e-ctime) (some? a-ctime))
             (= (some-> e-ctime str) (some-> a-ctime str))
             true)
           (if (or (some? e-crtime) (some? a-crtime))
             (= (some-> e-crtime str) (some-> a-crtime str))
             true)
           (cond
             (or (some? e-dev) (some? e-ino))
             (and (= e-dev a-dev) (= e-ino a-ino))
             (some? e-fk)
             (= e-fk a-fk)
             :else true)))
    :else false))

(defn- verify-expected-stream-version! [context store attachments doc]
  (when-let [expected (:expected-stream-version doc)]
    (let [open-content (:open-content attachments)
          stream-file-info (:stream-file-info attachments)
          ref (or (when-let [u (:uuid doc)] {:uuid u})
                  (when-let [p (or (:path doc) (:rel-path doc))] {:path p}))
          live-sv (try
                    (cond
                      (and open-content store ref)
                      (:stream-version (open-content context store ref))

                      (and stream-file-info (or (:file doc) (:abs-path doc)))
                      (let [^File f (if (instance? File (:file doc))
                                      (:file doc)
                                      (File. (str (:abs-path doc))))]
                        (:stream-version (stream-file-info (.toPath f))))

                      :else nil)
                    (catch clojure.lang.ExceptionInfo e
                      (if (= :not-found (:reason (ex-data e)))
                        nil
                        (throw e))))]
      (when-not (stream-version-matches? expected live-sv)
        (throw (ex-info "Workspace attachment changed after review"
                        {:reason :conflict ::stream-version-conflict true
                         :uuid (:uuid doc) :path (or (:path doc) (:rel-path doc))}))))))

(defn- stream-single-source-ref!
  [context store attachments {:keys [path rel-path name content-type overwrite? source-ref expected-stream-version]}]
  (let [open-content (:open-content attachments)
        upload! (:upload! attachments)
        opened (open-content context store source-ref)
        exp-sv (or expected-stream-version (when (map? source-ref) (:expected-stream-version source-ref)))
        ^File f (:file opened)
        stream-current? (:stream-current? opened)]
    (when (and exp-sv (not (stream-version-matches? exp-sv (:stream-version opened))))
      (throw (ex-info "Workspace source file changed after review"
                      {:reason :conflict :source-ref source-ref})))
    (with-open [in (Files/newInputStream (.toPath f) read-open-opts)]
      (when (and stream-current? (not (stream-current?)))
        (throw (ex-info "Workspace source file changed before import"
                        {:reason :conflict :source-ref source-ref})))
      (upload! context store
               {:rel-path (or rel-path path name)
                :content-type (or content-type (:content-type opened))
                :input-stream in
                :overwrite? (boolean overwrite?)
                :original-path (or rel-path path name)}))))

(defn- with-reviewed-file-locks
  "Acquire attachment path stripes in global ascending JVM stripe-index order (nested inside
  an already-held BEGIN IMMEDIATE writer) for every doc carrying `:expected-stream-version`,
  serializing against concurrent built-in `edit` disk replacements between verification and
  append without deadlocking across independent stores sharing the JVM stripe table.
  Fails closed if a UUID-only reviewed doc cannot be resolved to a lock target."
  [context store attachments docs f]
  (let [with-lock (:with-file-lock attachments)
        lock-index-fn (:file-lock-index attachments)
        resolve-file (:resolve-file attachments)
        reviewed-docs (filter #(and (map? %) (some? (:expected-stream-version %))) docs)]
    (if-not (and with-lock (seq reviewed-docs))
      (f)
      (let [targets
            (mapv (fn [doc]
                    (let [t (or (when (and resolve-file store (:uuid doc))
                                  (let [resolved (try
                                                   (resolve-file context store {:uuid (:uuid doc)}
                                                                 {:compute-hash? false :read-only? true})
                                                   (catch clojure.lang.ExceptionInfo e
                                                     (if (= :not-found (:reason (ex-data e)))
                                                       nil
                                                       (throw e))))]
                                    (or (:path resolved)
                                        (throw (ex-info "Workspace attachment changed after review"
                                                        {:reason :conflict ::stream-version-conflict true
                                                         :uuid (:uuid doc)})))))
                                (not-empty (str (or (:path doc) (:rel-path doc) "")))
                                (when-let [f-or-p (or (:file doc) (:abs-path doc))]
                                  (let [^File jf (if (instance? File f-or-p) f-or-p (File. (str f-or-p)))]
                                    (.toPath jf))))]
                      (when-not t
                        (throw (ex-info "Workspace attachment changed after review"
                                        {:reason :conflict ::stream-version-conflict true
                                         :uuid (:uuid doc)})))
                      t))
                  reviewed-docs)
            ordered-targets
            (if lock-index-fn
              (->> targets
                   (map (fn [t] [(long (lock-index-fn context t)) t]))
                   (sort-by first)
                   (reduce (fn [{:keys [seen out] :as acc} [idx t]]
                             (if (contains? seen idx)
                               acc
                               {:seen (conj seen idx) :out (conj out t)}))
                           {:seen #{} :out []})
                   :out)
              (->> targets distinct (sort-by str)))]
        (letfn [(nest [remaining]
                  (if-let [t (first remaining)]
                    (with-lock context t #(nest (next remaining)))
                    (f)))]
          (nest ordered-targets))))))

(defn- save-tool-result!
  [context call {paths :attachment-paths existing :existing-attachments superseded :superseded-uuids :as result}
   stopped? save! on-attachments-committed]
  (let [{:keys [file-info empty-result]} (threads-api)
        result (dissoc result :attachment-paths :existing-attachments :superseded-uuids :artifact?)
        raw-existing-docs (vec existing)
        existing-docs (mapv #(if (map? %) (dissoc % :expected-stream-version) %) raw-existing-docs)
        attachments (optional-entrypoint context :harness/attachments)
        store (:chat/store context)
        has-expected-sv? (boolean (some #(and (map? %) (some? (:expected-stream-version %))) raw-existing-docs))
        verify-existing! (fn []
                           (doseq [doc raw-existing-docs]
                             (verify-expected-stream-version! context store attachments doc)))
        wrap-existing-in-tx! (when has-expected-sv?
                               (fn [proceed!]
                                 (with-reviewed-file-locks context store attachments raw-existing-docs
                                   (fn []
                                     (verify-existing!)
                                     (proceed!)))))
        path-superseded (keep #(when (map? %) (:superseded-uuid %)) paths)
        all-superseded (vec (distinct (concat superseded path-superseded)))
        clean-paths (when (seq paths)
                      (mapv #(if (map? %) (dissoc % :superseded-uuid) %) paths))
        record! (fn record-fn
                  ([outcome docs cb] (record-fn outcome docs cb nil))
                  ([outcome docs cb wrap-append-in-tx!]
                   (let [outcome (cond-> outcome (seq docs) (assoc :attachments (mapv file-info docs)))
                         entry (cond-> (result-entry call outcome) (seq docs) (assoc :attachments docs))
                         committed-docs (volatile! (vec docs))
                         save-opts (cond-> {:on-canonical-docs #(vreset! committed-docs (vec %))}
                                     (fn? wrap-append-in-tx!)
                                     (assoc :wrap-append-in-tx! wrap-append-in-tx!)
                                     (and (fn? cb) (= "succeeded" (:status outcome)) (seq docs))
                                     (assoc :on-attachments-committed cb))
                         saved-thread (save! entry save-opts)]
                     (let [final-docs @committed-docs
                           final-entry (cond-> entry
                                         (seq final-docs) (assoc :attachments final-docs)
                                         (and (map? saved-thread) (some? (:head saved-thread)))
                                         (assoc :id (:head saved-thread)))
                           final-outcome (cond-> outcome (seq final-docs) (assoc :attachments (mapv file-info final-docs)))]
                       [final-entry final-outcome]))))]
    (cond
      (and (= "succeeded" (:status result)) (seq clean-paths))
      (let [with-import! (optional-entrypoint context :documents/with-import!)
            can-stream-refs? (boolean (and attachments (:open-content attachments) (:upload! attachments)))
            has-source-refs? (boolean (some source-ref-item? clean-paths))
            has-non-refs? (boolean (some (complement source-ref-item?) clean-paths))]
        (if (and (or (not has-source-refs?) can-stream-refs?)
                 (or (not has-non-refs?) (some? with-import!)))
          (let [saving? (volatile! false)
                saved-docs (volatile! nil)
                with-import-tx! (:with-import-tx! attachments)
                save-imported! (fn [docs]
                                 (when has-expected-sv? (verify-existing!))
                                 (let [all-docs (into existing-docs docs)]
                                   (vreset! saving? true)
                                   (let [[entry :as r] (record! result all-docs on-attachments-committed
                                                                wrap-existing-in-tx!)]
                                     (vreset! saved-docs (or (:attachments entry) all-docs))
                                     r)))
                run-import! (fn []
                              (if-not has-source-refs?
                                (with-import!
                                  context {} clean-paths {:stopped? stopped? :progress! (constantly nil)}
                                  save-imported!)
                                ;; Source-ref or mixed batch: select adapter per item inside the single with-import-tx! rollback scope.
                                (let [docs (mapv (fn [item]
                                                   (when (stopped?) (throw (stopped-error)))
                                                   (if (source-ref-item? item)
                                                     (stream-single-source-ref! context store attachments item)
                                                     (first (with-import!
                                                              context {} [item]
                                                              {:stopped? stopped? :progress! (constantly nil)}
                                                              identity))))
                                                 clean-paths)]
                                  (when (stopped?) (throw (stopped-error)))
                                  (save-imported! docs))))
                res (try
                      (if with-import-tx!
                        (with-import-tx! context store run-import!)
                        (run-import!))
                      (catch Exception e
                        ;; A checkpoint failure belongs to turn recovery. An import or stream-version conflict is a tool result.
                        (cond (::stream-version-conflict (ex-data e))
                              (record! (empty-result "failed" (or (ex-message e) "Workspace attachment changed after review")) nil nil)
                              @saving? (throw e)
                              (stopped?) (record! (empty-result "cancelled" "File copy cancelled") nil nil)
                              :else (record! (empty-result "failed" "Could not copy the file into the workspace") nil nil))))]
            (when (and @saved-docs (seq all-superseded))
              (let [after-commit! (optional-entrypoint context :threads/after-commit!)
                    cleanup! #(cleanup-superseded-attachments! context store all-superseded @saved-docs)]
                (if (and after-commit! store)
                  (after-commit! store cleanup!)
                  (cleanup!))))
            res)
          (record! (empty-result "failed" "Document import is unavailable") nil nil)))

      (and (= "succeeded" (:status result)) (seq existing-docs))
      (try
        (record! result existing-docs on-attachments-committed wrap-existing-in-tx!)
        (catch clojure.lang.ExceptionInfo e
          (if (or (::stream-version-conflict (ex-data e))
                  (= :conflict (:reason (ex-data e))))
            (record! (empty-result "failed" (or (ex-message e) "Workspace attachment changed after review")) nil nil)
            (throw e))))

      :else
      (record! result nil nil))))

(def ^:private tool-ctx-keys
  [:auth
   :workspace/root
   :threads/path
   :chat/store
   :chat/thread-id
   :chat/root-thread-id
   :chat/run-id
   :chat/budget-root-id
   :chat/user-message-id
   :chat/scopes
   :chat/thread-files
   :chat/tool-files
   :chat/documents
   :chat/subagent-meta
   :chat/with-cancel
   :chat/image-input?
   :chat/tools
   :chat/server-tools
   :llm/turn-endpoint
   :llm/tools?
   :llm/model-override
   :llm/server-tools])

(def ^:private allowed-tool-entrypoint-namespaces
  #{"attachments" "chat" "documents" "harness" "json" "llm" "media"
    "runtime" "settings" "subagent" "test" "threads" "tools" "workspace"})

(defn- allowed-tool-entrypoint? [k]
  (and (keyword? k)
       (contains? allowed-tool-entrypoint-namespaces (namespace k))))

(defn- tool-context
  "Construct an explicit allowlisted context map for tool catalog construction
  and tool invocation, excluding host admin/lifecycle capabilities and restricting
  `:entrypoint-value` to allowlisted tool/domain namespaces."
  [context]
  (let [ep (:entrypoint-value context)
        narrow-ep (when ep
                    (fn [k]
                      (when-not (allowed-tool-entrypoint? k)
                        (throw (ex-info (str "Tool context is not permitted to access " k)
                                        {:reason :forbidden :name k :tool-status "failed"})))
                      (ep k)))
        allowed (select-keys context tool-ctx-keys)]
    (cond-> (assoc allowed :run/caller :llm)
      (nil? (:auth allowed)) (assoc :auth {:scope :client})
      narrow-ep (assoc :entrypoint-value narrow-ep))))

(def ^:private default-storm-identical-limit 12)
(def ^:private storm-window-size 8)

(defn- canonical-call-signature [call]
  (let [nm (tool-call-name call)
        raw (tool-call-raw-input call)
        norm (try
               (let [parsed (read-json raw)]
                 (if (map? parsed) (write-json (into (sorted-map) parsed)) raw))
               (catch Exception _ (str/trim raw)))]
    [nm norm]))

(defn- oscillation-window? [window]
  (and (= (count window) storm-window-size)
       (let [[a b c d e f g h] window]
         (and (not= a b) (= a c e g) (= b d f h)))))

(defn- result-progress-fingerprint [result]
  (when (map? result)
    [(:status result)
     (fs/sha256-hex (str (or (:stdout result) "") "\u0000"
                         (or (:stderr result) "") "\u0000"
                         (or (:message result) "")))]))

(defn- check-storm-guard!
  "Opt-in pre-execution loop guard for mutating calls (`:read-only?` exempt).
  Checks whether prior stuck repeats (identical non-progress or A-B-A-B stuck
  cycles) already reached the limit."
  [storm-state sig]
  (let [{:keys [counts window limit]} @storm-state
        lim (long (or limit default-storm-identical-limit))
        prev-count (long (get counts sig 0))
        candidate-window (conj-bounded window sig storm-window-size)]
    (cond
      (>= prev-count lim)
      {:reason :identical-storm
       :message (str "Tool call withheld by loop guard: identical non-progress call to "
                     (first sig) " repeated " prev-count
                     " times in this run. Reassess your approach or report the blocker.")}

      (oscillation-window? candidate-window)
      {:reason :oscillation-storm
       :message (str "Tool call withheld by loop guard: alternating A-B-A-B stuck oscillation detected for "
                     (first sig) ". Stop repeating the cycle and reassess.")}

      :else nil)))

(defn- record-storm-outcome!
  "Update loop-guard state after a mutating call finishes. Legitimate progress
  (a `succeeded` call whose output changed from its prior identical invocation)
  resets the identical-repeat streak and clears the oscillation window."
  [storm-state sig result]
  (when (map? result)
    (let [status (:status result)
          fp (result-progress-fingerprint result)]
      (when-not (#{"skipped" "withheld"} status)
        (swap! storm-state
               (fn [{:keys [counts window last-fps] :as s}]
                 (let [prev-fp (get last-fps sig)
                       made-progress? (and (= "succeeded" status)
                                           (some? prev-fp)
                                           (not= prev-fp fp))
                       next-counts (if made-progress?
                                     (assoc counts sig 1)
                                     (assoc counts sig (inc (long (get counts sig 0)))))
                       next-window (if made-progress?
                                     [sig]
                                     (conj-bounded window sig storm-window-size))]
                   (assoc s
                          :counts next-counts
                          :window next-window
                          :last-fps (assoc (or last-fps {}) sig fp)))))))))

(defn- normalize-terminal-reply [reply]
  (when (map? reply)
    (let [role (or (:role reply) "assistant")
          content (:content reply)]
      (when (and (= "assistant" role)
                 (string? content)
                 (not (str/blank? content))
                 (empty? (:tool_calls reply)))
        (assoc (dissoc reply :tool_calls) :role "assistant")))))

(defn- commit-tool-call-result!
  [context call result stopped? save! notify!]
  (let [artifact? (if (and (map? result) (contains? result :artifact?))
                    (boolean (:artifact? result))
                    true)
        on-committed (when (map? result) (:on-attachments-committed result))
        clean-result (if (map? result) (dissoc result :on-attachments-committed :artifact? :terminal-reply) result)
        [entry outcome] (save-tool-result! context call clean-result stopped? save! on-committed)]
    (when-let [docs (seq (:attachments entry))]
      (swap! (:chat/tool-files context) into
             (map (fn [doc] [(:uuid doc) doc]) docs))
      (when artifact?
        (when-let [on-tool-files! (optional-entrypoint context :artifacts/on-tool-files!)]
          (try
            (on-tool-files! {:context context
                             :store (:chat/store context)
                             :thread-id (:chat/thread-id context)
                             :message-id (:id entry)
                             :tool-name (tool-call-name call)
                             :docs (vec docs)})
            (catch Throwable t
              (when (instance? VirtualMachineError t) (throw t))
              (binding [*out* *err*]
                (println "[artifacts] on-tool-files! failed:" (or (ex-message t) (str t)))))))))
    (notify! (cond-> (tool-event call outcome)
               (seq (:attachments entry)) (assoc :attachments (:attachments outcome))))
    entry))

(defn- run-batch!
  "Execute a turn's tool calls, running contiguous groups of `:read-only? true`
  (non-`:barrier?`) calls concurrently (bounded to 6 at a time) while committing
  every call's result durably to SQLite in exact original call order. Mutating
  and `:barrier?` calls execute strictly serially."
  ([context calls catalog stopped? check-remote-cancel! save! notify! assistant-message-id]
   (run-batch! context calls catalog stopped? check-remote-cancel! save! notify! assistant-message-id nil))
  ([context calls catalog stopped? check-remote-cancel! save! notify! assistant-message-id storm-state]
   (let [{:keys [empty-result]} (threads-api)
         tool-ctx (tool-context context)
         barrier-hit? (volatile! false)
         make-call-site (fn [call]
                          (merge {:context tool-ctx
                                  :store (:chat/store context)
                                  :origin-thread-id (:chat/thread-id context)
                                  :parent-run-id (:chat/run-id context)
                                  :run-id (:chat/run-id context)
                                  :assistant-message-id assistant-message-id
                                  :tool-call-id (:id call)
                                  :catalog catalog}
                                 (:chat/subagent-meta context)))
         parallel-ro? (fn [call]
                        (let [tool (get catalog (tool-call-name call))]
                          (and (true? (:read-only? tool))
                               (not (true? (:barrier? tool)))
                               (not (true? (:terminal? tool))))))
         run-one-serial!
         (fn [call]
           (when (and check-remote-cancel! (not (stopped?)))
             (check-remote-cancel! false))
           (let [tool (get catalog (tool-call-name call))
                 call-site (make-call-site call)
                 result (cond
                          @barrier-hit?
                          (empty-result "skipped" "Call deferred: preceding tool requires a provider round-trip.")

                          (stopped?)
                          (empty-result "skipped" "The turn stopped before this call started.")

                          :else
                          (let [storm-sig (when (and storm-state (not (true? (:read-only? tool))))
                                            (canonical-call-signature call))]
                            (if-let [withheld (when storm-sig (check-storm-guard! storm-state storm-sig))]
                              (do
                                (notify! {:type :tool-withheld
                                          :id (:id call)
                                          :name (tool-call-name call)
                                          :reason (:reason withheld)})
                                (empty-result "withheld" (:message withheld)))
                              (let [res (invoke-tool catalog call stopped? notify! call-site)]
                                (when storm-sig (record-storm-outcome! storm-state storm-sig res))
                                res))))
                 entry (commit-tool-call-result! context call result stopped? save! notify!)
                 terminal-reply (when (and (true? (:terminal? tool))
                                           (= "succeeded" (:status result)))
                                  (normalize-terminal-reply (:terminal-reply result)))]
             (when (and (not @barrier-hit?)
                        (or (true? (:barrier? tool))
                            (true? (:terminal? tool))))
               (vreset! barrier-hit? true))
             (with-meta entry
               (cond-> {::tool-status (:status result)}
                 terminal-reply (assoc ::terminal-reply terminal-reply)))))
         segments (partition-by parallel-ro? calls)]
     (into []
           (mapcat
             (fn [seg]
               (let [seg-vec (vec seg)]
                 (if (and (> (count seg-vec) 1)
                          (parallel-ro? (first seg-vec))
                          (not @barrier-hit?)
                          (not (stopped?)))
                   (mapcat
                     (fn [chunk]
                       (when (and check-remote-cancel! (not (stopped?)))
                         (check-remote-cancel! false))
                       (if (or @barrier-hit? (stopped?))
                         (mapv run-one-serial! chunk)
                         (let [futs (mapv (fn [call]
                                            (let [cs (make-call-site call)]
                                              [call (future (invoke-tool catalog call stopped? notify! cs))]))
                                          chunk)]
                           (mapv (fn [[call fut]]
                                   (let [result @fut
                                         entry (commit-tool-call-result! context call result stopped? save! notify!)]
                                     (with-meta entry {::tool-status (:status result)})))
                                 futs))))
                     (partition-all 6 seg-vec))
                   (mapv run-one-serial! seg-vec)))))
           segments))))

(defn- with-instructions
  ([context extensions messages role-prompt]
   (with-instructions context extensions messages role-prompt true))
  ([context extensions messages role-prompt include-ext-instructions?]
   (let [ext-blocks (when include-ext-instructions?
                      (keep (fn [[key {:keys [instructions]}]]
                              (when instructions
                                (let [text (instructions context)]
                                  (when-not (or (nil? text) (string? text))
                                    (throw (ex-info (str "Expected instruction text from " key) {})))
                                  (when-not (str/blank? text) (str/trim text)))))
                            (sort-by key extensions)))
         blocks (cond-> (vec ext-blocks)
                  (and (string? role-prompt) (not (str/blank? role-prompt)))
                  (into [(str/trim role-prompt)]))]
     (if (seq blocks)
       (into [{:role "system" :content (str/join "\n\n" blocks)}] messages)
       messages))))

(defn- validate-tool-read-only! [name tool]
  (when (map? tool)
    (doseq [k [:read-only? :barrier? :terminal?]]
      (when (and (contains? tool k) (not (boolean? (get tool k))))
        (throw (ex-info (str "Expected boolean " k " for tool " name)
                        {:tool name k (get tool k)})))))
  tool)

(defn- filter-catalog [catalog {:keys [allowed-tools denied-tools read-only? allowed-mutating-tools]}]
  (let [allow-set (when (some? allowed-tools) (set allowed-tools))
        deny-set (set denied-tools)
        ro? (true? read-only?)
        mut-allow-set (set allowed-mutating-tools)]
    (into (sorted-map)
          (filter (fn [[tool-name tool-spec]]
                    (and (or (nil? allow-set) (contains? allow-set tool-name))
                         (not (contains? deny-set tool-name))
                         (or (not ro?)
                             (true? (:read-only? tool-spec))
                             (contains? mut-allow-set tool-name)))))
          catalog)))

(defn- pin-execution-plan
  "Resolve a coherent execution plan for one run attempt so mid-turn reloads
  do not mix provider/tool definitions."
  [context control notify! {:keys [role]}]
  (let [{:keys [stopped? with-cancel]} control
        ep (:entrypoint-value context)
        ;; Pin concrete provider map AND the :llm/complete! chain once for this attempt
        ;; so mid-turn reloads do not mix provider/tool definitions while honoring
        ;; any :llm/complete! decorators.
        pinned-provider (optional-entrypoint context :llm/provider)
        pinned-ep (fn [k]
                    (if (and (= k :llm/provider) (some? pinned-provider))
                      pinned-provider
                      (ep k)))
        prepare (optional-entrypoint context :llm/prepare-turn)
        image-input? (optional-entrypoint context :llm/image-input?)
        complete! (ep :llm/complete!)
        context (cond-> (assoc context
                               :entrypoint-value pinned-ep
                               :chat/with-cancel with-cancel
                               :chat/tool-preparing! #(when-not (stopped?) (notify! {:type :tool-preparing}))
                               :chat/reasoning-delta! #(when-not (stopped?) (notify! {:type :reasoning-delta :text %})))
                  (not-empty (:model-override role)) (assoc :llm/model-override (:model-override role))
                  (and (string? (:reasoning role)) (not (str/blank? (:reasoning role))))
                  (assoc :llm/reasoning (str/trim (:reasoning role)))
                  (contains? role :include-thought-summaries?)
                  (assoc :llm/include-thought-summaries? (boolean (:include-thought-summaries? role)))
                  (number? (:temperature role))
                  (assoc :llm/temperature (:temperature role))
                  (pos-int? (:max-output-tokens role))
                  (assoc :llm/max-output-tokens (:max-output-tokens role))
                  (and (string? (:prompt-cache-key role)) (not (str/blank? (:prompt-cache-key role))))
                  (assoc :llm/prompt-cache-key (str/trim (:prompt-cache-key role))))
        context (if prepare (prepare context) context)
        context (assoc context :chat/image-input?
                       (delay (when image-input? (image-input? context))))
        extensions (or (optional-entrypoint context :chat/extensions) {})
        sorted-extensions (vec (sort-by key extensions))
        allow-server-tools? (not (false? (:allow-server-tools? role)))
        role-read-only? (true? (:read-only? role))
        chat-tools-fn (optional-entrypoint context :chat/tools)
        tool-ctx (tool-context context)
        catalog (delay
                  (let [base-tools (if chat-tools-fn
                                     (reduce-kv (fn [m name tool]
                                                  (assoc m name (validate-tool-read-only! name tool)))
                                                (sorted-map)
                                                (chat-tools-fn tool-ctx))
                                     (sorted-map))
                        raw (reduce (fn [tools [_ extension]]
                                      (if-let [add-tools (:tools extension)]
                                        (reduce-kv (fn [catalog name tool]
                                                     (when (contains? catalog name)
                                                       (throw (ex-info (str "Duplicate tool " name) {})))
                                                     (assoc catalog name (validate-tool-read-only! name tool)))
                                                   tools (add-tools tool-ctx))
                                        tools))
                                    base-tools
                                    sorted-extensions)]
                    (if role (filter-catalog raw role) raw)))
        server-tools (if allow-server-tools?
                       (into {} (keep (fn [[id {:keys [server-tools read-only?]}]]
                                        (when (and server-tools
                                                   (or (not role-read-only?)
                                                       (true? read-only?)))
                                          [id (delay (when-not (false? (force (:llm/tools? context)))
                                                       (server-tools tool-ctx)))])))
                             sorted-extensions)
                       {})
        context (assoc context
                       :chat/tools catalog
                       :chat/server-tools server-tools
                       :llm/server-tools (delay (into [] (mapcat #(force (get server-tools (key %)))) sorted-extensions)))]
    {:context context
     :extensions extensions
     :catalog catalog
     :complete! complete!
     :role-prompt (:system-prompt role)
     :include-extension-instructions? (not (false? (:include-extension-instructions? role)))
     :include-request-context? (not (false? (:include-request-context? role)))}))

(defn- apply-request-context
  "Attach resolved `:request-context` blocks without inventing roles,
  corrupting tool result JSON, or promoting untrusted evidence into the
  privileged `system` role. Trusted instruction text merges into the leading
  system slot; untrusted evidence ALWAYS appends to the most recent real `user`
  message's text in the projection (even when the conversation currently ends
  with a tool batch)."
  [messages {:keys [system-instructions untrusted-evidence]}]
  (let [has-sys? (seq system-instructions)
        has-ev? (seq untrusted-evidence)]
    (if-not (or has-sys? has-ev?)
      messages
      (let [msgs (vec messages)
            append-to-system (fn [ms blocks]
                               (if-not (seq blocks)
                                 ms
                                 (let [joined (str/join "\n\n" blocks)]
                                   (if (and (seq ms) (#{"system" "developer"} (:role (first ms))))
                                     (update-in ms [0 :content]
                                                #(if (str/blank? %) joined (str % "\n\n" joined)))
                                     (into [{:role "system" :content joined}] ms)))))
            append-to-latest-user (fn [ms blocks]
                                    (if-let [idx (loop [i (dec (count ms))]
                                                   (when (>= i 0)
                                                     (if (= "user" (:role (nth ms i)))
                                                       i
                                                       (recur (dec i)))))]
                                      (let [joined (str/join "\n\n" blocks)
                                            u (nth ms idx)
                                            c (:content u)]
                                        (assoc ms idx
                                               (assoc u :content
                                                      (cond
                                                        (string? c) (str c "\n\n" joined)
                                                        (vector? c) (conj c {:type "text" :text joined})
                                                        :else (str (or c "") "\n\n" joined)))))
                                      ms))]
        (cond-> msgs
          has-sys? (append-to-system system-instructions)
          has-ev? (append-to-latest-user untrusted-evidence))))))

(defn- effective-max-turns [context settings max-turns]
  ;; Preserve README guarantee: ordinary root turns have no hard turn ceiling
  ;; unless `:max-turns` or `:llm/max-root-turns` is explicitly configured.
  (if (some? max-turns)
    max-turns
    (let [configured (or (:llm/max-root-turns context) (:llm/max-root-turns settings))]
      (when (pos-int? configured) configured))))

(defn- init-storm-state [context settings]
  ;; Preserve README guarantee: loop-storm withholding is opt-in via
  ;; `:llm/storm-guard? true` (context or settings).
  (let [enabled? (or (true? (:llm/storm-guard? context))
                     (true? (:llm/storm-guard? settings)))
        lim (or (:llm/storm-identical-limit context)
                (:llm/storm-identical-limit settings)
                default-storm-identical-limit)]
    (when enabled?
      (atom {:counts {} :window [] :last-fps {} :limit lim}))))

(defn- continue-turn! [context messages control save! notify! {:keys [max-turns before-llm-turn! check-remote-cancel!] :as opts}]
  (let [{:keys [stopped?]} control
        {:keys [context extensions catalog complete! role-prompt
                include-extension-instructions? include-request-context?]}
        (pin-execution-plan context control notify! opts)
        settings (settings-for context)
        max-turns (effective-max-turns context settings max-turns)
        resolve-rc (optional-entrypoint context :llm/resolve-request-context)
        has-rc? (boolean (and include-request-context?
                              resolve-rc
                              (some (comp ifn? :request-context val) extensions)))
        storm-state (init-storm-state context settings)]
    (loop [messages (with-instructions context extensions messages role-prompt include-extension-instructions?)
           history-vec (vec (or (:chat/history context) []))
           turns 0]
      (when (stopped?) (throw (stopped-error)))
      (when (and (pos-int? max-turns) (>= turns max-turns))
        (throw (ex-info (str "Run exceeded maximum turn budget (" max-turns ")")
                        {:reason :budget-exceeded :max-turns max-turns})))
      (when before-llm-turn! (before-llm-turn!))
      (let [rc (when has-rc?
                 (resolve-rc context extensions
                             {:context context
                              :store (:chat/store context)
                              :thread-id (:chat/thread-id context)
                              :run-id (:chat/run-id context)
                              :turn turns
                              :history history-vec
                              :model-messages messages}))
            with-suffix (if rc (apply-request-context messages rc) messages)
            iter-ctx (cond-> (assoc context
                                    :chat/history history-vec
                                    :llm/prepared-request-cache (atom nil))
                       rc (assoc :chat/request-context-diagnostic (:diagnostic rc)))
            projected (if-let [project (optional-entrypoint iter-ctx :llm/project-request!)]
                        (project iter-ctx with-suffix)
                        with-suffix)
            {:keys [message] :as reply} (complete! iter-ctx projected #(notify! {:type :delta :text %}))]
        (when check-remote-cancel! (check-remote-cancel! true))
        (when (stopped?) (throw (stopped-error)))
        (let [saved-thread (save! reply)
              assistant-msg-id (:head saved-thread)
              history-with-asst (conj history-vec (assoc reply :id assistant-msg-id))]
          (when-let [calls (seq (:tool_calls message))]
            (let [saved-entries (run-batch! iter-ctx calls @catalog stopped? check-remote-cancel!
                                            save! notify! assistant-msg-id storm-state)
                  terminal-reply (some #(::terminal-reply (meta %)) saved-entries)
                  sibling-failed? (some (fn [e]
                                          (let [st (::tool-status (meta e))]
                                            (and (some? st) (not (#{"succeeded" "skipped"} st)))))
                                        saved-entries)]
              (if (and terminal-reply (not sibling-failed?))
                (do
                  (when (stopped?) (throw (stopped-error)))
                  (when-let [text (:content terminal-reply)]
                    (when (seq text)
                      (notify! {:type :delta :text text})))
                  (save! (cond-> {:message terminal-reply
                                  :finish-reason "stop"}
                           (:model reply) (assoc :model (:model reply))))
                  nil)
                (let [result-msgs (mapv :message saved-entries)]
                  (recur (into (conj messages message) result-msgs)
                         (into history-with-asst saved-entries)
                         (inc turns)))))))))))

(declare cancel-run!)

(defn- resolve-budget-config [context opts]
  (let [settings (settings-for context)
        max-reqs (or (:max-requests opts)
                     (get-in opts [:subagent-meta :max-requests])
                     (:llm/max-request-budget context)
                     (:llm/max-request-budget settings))
        max-active (or (:max-active-ms opts)
                       (get-in opts [:subagent-meta :max-active-ms])
                       (:llm/max-active-ms context)
                       (:llm/max-active-ms settings))]
    {:max-requests (when (pos-int? max-reqs) (long max-reqs))
     :max-active-ms (when (pos-int? max-active) (long max-active))}))

(defn- ensure-run-budget!
  "Ensure a durable `run_budgets` row exists for the original root request
  (matched by explicit `:root-run-id` for child subagents or by original root
  user `request_message_id` for retries), updating `started_ms` for the current
  active attempt without charging idle user pauses."
  [context store run-id request-msg-id opts attempt-started-ms]
  (let [explicit-root (or (get-in opts [:subagent-meta :budget-root-id])
                          (get-in opts [:subagent-meta :root-run-id]))
        child? (some? explicit-root)
        sql (when store (optional-entrypoint context :threads/sql))]
    (if-not sql
      {:budget-root-id (or explicit-root run-id) :durable? false :child? child?}
      (try
        (let [{:keys [max-requests max-active-ms]} (resolve-budget-config context opts)
              unbudgeted-root? (and (nil? max-requests) (nil? max-active-ms) (not child?))
              existing-unbudgeted
              (when unbudgeted-root?
                (sql store false
                     (fn [{:keys [query]}]
                       (or (when request-msg-id
                             (first (query "SELECT root_run_id FROM run_budgets WHERE request_message_id = ?"
                                           request-msg-id)))
                           (first (query "SELECT root_run_id FROM run_budgets WHERE root_run_id = ?"
                                         run-id))))))]
          (if (and unbudgeted-root? (nil? existing-unbudgeted))
            {:budget-root-id run-id :durable? false :child? false}
            (let [ts (now)]
              (sql store true
                   (fn [{:keys [query execute!]}]
                     (let [existing (or (when explicit-root
                                          (first (query "SELECT root_run_id FROM run_budgets WHERE root_run_id = ?"
                                                        explicit-root)))
                                        (when (and (not child?) request-msg-id)
                                          (first (query "SELECT root_run_id FROM run_budgets WHERE request_message_id = ?"
                                                        request-msg-id)))
                                        (first (query "SELECT root_run_id FROM run_budgets WHERE root_run_id = ?"
                                                      run-id)))]
                       (if existing
                         (let [rid (:root_run_id existing)]
                           (when-not child?
                             (execute! "UPDATE run_budgets SET started_ms = ?, updated_at = ? WHERE root_run_id = ?"
                                       (long attempt-started-ms) ts rid))
                           {:budget-root-id rid :durable? true :child? child?})
                         (let [rid (or explicit-root run-id)]
                           (execute! "INSERT OR IGNORE INTO run_budgets
                                        (root_run_id, request_message_id, max_requests, used_requests,
                                         max_active_ms, active_ms, started_ms, updated_at)
                                      VALUES (?, ?, ?, 0, ?, 0, ?, ?)"
                                     rid (when-not child? request-msg-id)
                                     max-requests max-active-ms (long attempt-started-ms) ts)
                           {:budget-root-id rid :durable? true :child? child?}))))))))
        (catch Throwable e
          (if (missing-optional-table-error? e "run_budgets")
            {:budget-root-id (or explicit-root run-id) :durable? false :child? child?}
            (throw e)))))))

(defn- settle-run-budget-active-ms!
  "Add the elapsed active time of a completed/failed/stopped root attempt to
  `run_budgets.active_ms` so user pauses between attempts are never charged."
  [context store {:keys [budget-root-id durable? child?]} attempt-started-ms]
  (when (and durable? (not child?) store budget-root-id)
    (when-let [sql (optional-entrypoint context :threads/sql)]
      (let [elapsed (max 0 (- (System/currentTimeMillis) (long attempt-started-ms)))
            ts (now)]
        (try
          (sql store true
               (fn [{:keys [execute!]}]
                 (execute! "UPDATE run_budgets
                               SET active_ms = active_ms + ?, started_ms = ?, updated_at = ?
                             WHERE root_run_id = ?"
                           (long elapsed) (System/currentTimeMillis) ts budget-root-id)))
          (catch Throwable e
            (when (instance? VirtualMachineError e) (throw e))))))))

(defn- make-reserve-inference!
  "Create a 0-arg callback that atomically reserves one physical provider
  request against `run_budgets` (enforcing `max_requests` and `max_active_ms`
  across the original root request, its children, and retries) and triggers
  supervisor cancellation across budget root, active retry root, and current
  run on exhaustion."
  [context store run-id current-root-run-id control {:keys [budget-root-id durable?]}]
  (fn reserve-inference! []
    (when ((:stopped? control))
      (throw (stopped-error)))
    (when (and durable? store budget-root-id)
      (when-let [sql (optional-entrypoint context :threads/sql)]
        (let [now-ms (System/currentTimeMillis)
              ts (now)
              reserved (try
                         (sql store true
                              (fn [{:keys [query]}]
                                (first
                                  (query "UPDATE run_budgets
                                             SET used_requests = used_requests + 1, updated_at = ?
                                           WHERE root_run_id = ?
                                             AND (max_requests IS NULL OR used_requests < max_requests)
                                             AND (max_active_ms IS NULL OR (active_ms + MAX(0, ? - started_ms)) < max_active_ms)
                                          RETURNING used_requests, max_requests"
                                         ts budget-root-id now-ms))))
                         (catch Throwable e
                           (if (missing-optional-table-error? e "run_budgets")
                             {:skipped true}
                             (throw e))))]
          (when-not reserved
            (doseq [cid (distinct (keep identity [budget-root-id current-root-run-id run-id]))]
              (try (cancel-run! context store cid {:cascade? true})
                   (catch Throwable _ nil)))
            (throw (ex-info "Shared request budget exhausted"
                            {:reason :budget-exceeded
                             :root-run-id budget-root-id
                             :active-root-run-id current-root-run-id
                             :run-id run-id})))
          reserved)))))

(defn- resume-turn!
  "Resume a saved prompt from its durable history. Checkpoint interrupted tool calls
   before handing the conversation to the provider."
  [{:keys [context store thread run-id]} control save! save-batch! notify! opts]
  (let [{:keys [thread-info display-message model-message model-history]} (threads-api)
        history-fn ((:entrypoint-value context) :threads/history)
        history (history-fn store thread)
        prompts (filterv #(= "user" (get-in % [:message :role])) history)
        latest (peek prompts)
        scope (get-in latest [:message :scope])
        files (into [] (mapcat :attachments) history)
        attempt-started-ms (System/currentTimeMillis)
        budget-info (ensure-run-budget! context store run-id (:id latest) opts attempt-started-ms)
        current-root-run-id (or (get-in opts [:subagent-meta :root-run-id]) run-id)
        reserve-inference! (make-reserve-inference! context store run-id current-root-run-id control budget-info)]
    (notify! {:type :prompt :thread (thread-info thread) :turn (count prompts)
              :message (dissoc (display-message latest) :scope)})
    (try
      (let [projected-msgs (if model-history
                             (model-history context history)
                             (mapv model-message history))
            [messages recovered-thread] (recover-batch! projected-msgs save-batch! notify!)
            full-history (if recovered-thread (history-fn store recovered-thread) (vec history))
            context (cond-> (assoc context :chat/store store :chat/thread-id (:id thread)
                                   :chat/root-thread-id (or (get-in opts [:subagent-meta :root-thread-id]) (:id thread))
                                   :chat/run-id run-id
                                   :chat/budget-root-id (:budget-root-id budget-info)
                                   :chat/history full-history
                                   :chat/stopped? (:stopped? control)
                                   :chat/notify! notify!
                                   :chat/reserve-inference! reserve-inference!
                                   :run/caller :llm
                                   :auth (or (:auth context) {:scope :client})
                                   :chat/user-message-id (:id latest) :chat/scopes scope
                                   :chat/thread-files files :chat/tool-files (atom {})
                                   :chat/documents (into {} (map (juxt :uuid identity))
                                                         (concat files (mapcat :documents (vals scope)))))
                      (:subagent-meta opts) (assoc :chat/subagent-meta
                                                   (assoc (:subagent-meta opts)
                                                          :budget-root-id (:budget-root-id budget-info))))]
        (continue-turn! context messages control save! notify! opts))
      (finally
        (settle-run-budget-active-ms! context store budget-info attempt-started-ms)))))

;; ---- Durable run queries & state transitions ----

(defn- row->run [{:keys [id thread_id kind status idempotency_key request_hash expected_head
                         owner_id error_json created_at updated_at finished_at]}]
  (cond-> {:id id
           :thread-id thread_id
           :kind kind
           :status status
           :expected-head expected_head
           :owner-id owner_id
           :created-at created_at
           :updated-at updated_at}
    idempotency_key (assoc :idempotency-key idempotency_key)
    request_hash (assoc :request-hash request_hash)
    error_json (assoc :error (try (read-json error_json) (catch Exception _ {:message error_json})))
    finished_at (assoc :finished-at finished_at)))

(def ^:private run-cols
  "id, thread_id, kind, status, idempotency_key, request_hash,
   expected_head, owner_id, error_json, created_at, updated_at, finished_at")

(defn- get-run [context store run-id]
  (when-let [sql (optional-entrypoint context :threads/sql)]
    (some-> (first (sql store false
                        (fn [{:keys [query]}]
                          (query (str "SELECT " run-cols " FROM runs WHERE id = ?")
                                 run-id))))
            row->run)))

(defn- list-runs
  ([context store] (list-runs context store {}))
  ([context store {:keys [thread-id status limit] :or {limit 100}}]
   (if-let [sql (optional-entrypoint context :threads/sql)]
     (let [clauses (cond-> ["1=1"]
                     thread-id (conj "thread_id = ?")
                     status (conj "status = ?"))
           params (cond-> []
                    thread-id (conj thread-id)
                    status (conj (reason->str status))
                    true (conj (long (max 1 (min 500 limit)))))
           q (str "SELECT " run-cols "
                     FROM runs WHERE " (str/join " AND " clauses) "
                    ORDER BY created_at DESC LIMIT ?")]
       (sql store false (fn [{:keys [query]}] (mapv row->run (apply query q params)))))
     [])))

(defn- record-owner! [{:keys [execute!]} oid]
  (let [proc (java.lang.ProcessHandle/current)]
    (execute! "INSERT OR IGNORE INTO run_owners(id,pid,started_at) VALUES(?,?,?)"
              oid (.pid proc) (some-> (.orElse (.startInstant (.info proc)) nil) str))))

(defn- live-process-owner? [query owner]
  (when-let [{:keys [pid started_at]} (first (query "SELECT pid,started_at FROM run_owners WHERE id=?" owner))]
    (when-let [^java.lang.ProcessHandle proc (.orElse (java.lang.ProcessHandle/of (long pid)) nil)]
      (let [^java.lang.ProcessHandle$Info info (.info proc)
            ^java.util.Optional start-opt (.startInstant info)
            started (.orElse start-opt nil)]
        (and (.isAlive proc) (or (nil? started) (nil? started_at) (= started_at (str started))))))))

(defn- sqlite-active-run-conflict? [^Throwable e]
  (loop [cur e]
    (when cur
      (if (and (instance? SQLException cur)
               (let [msg (str/lower-case (or (.getMessage cur) ""))]
                 (or (str/includes? msg "idx_runs_one_active_per_thread")
                     (and (= 19 (.getErrorCode ^SQLException cur))
                          (str/includes? msg "runs.thread_id")))))
        true
        (recur (.getCause cur))))))

(defn- arm-cancel-event-barrier! [rids ^CountDownLatch latch]
  (when (seq rids)
    (try
      (with-supervisor
        (fn [st]
          (safe-swap-cell! st update :cancel-event-barriers
                           (fn [m]
                             (reduce (fn [acc rid]
                                       (update acc rid (fnil conj #{}) latch))
                                     (or m {})
                                     rids)))))
      (catch Throwable _ nil))))

(defn- release-cancel-event-barrier! [rids ^CountDownLatch latch]
  (.countDown latch)
  (when (seq rids)
    (try
      (with-supervisor
        (fn [st]
          (safe-swap-cell! st update :cancel-event-barriers
                           (fn [m]
                             (reduce (fn [acc rid]
                                       (let [cur (disj (get acc rid) latch)]
                                         (if (seq cur)
                                           (assoc acc rid cur)
                                           (dissoc acc rid))))
                                     (or m {})
                                     rids)))))
      (catch Throwable _ nil))))

(defn- active-cancel-event-barriers [run-id]
  (when-let [latches (try
                       (with-supervisor
                         (fn [st] (get-in @st [:cancel-event-barriers run-id])))
                       (catch Throwable _ nil))]
    (let [active (filterv #(pos? (.getCount ^CountDownLatch %)) latches)]
      (when (seq active) active))))

(declare submit-with-fallback!)

(defn- update-run-status!
  "Update run status guarded by owner-id and valid state transition.
  `opts-or-fn` may be nil, an `on-terminal-in-tx!` fn, or a map
  `{:on-terminal-in-tx! fn :before-terminal-events! fn :return-detail? bool}` where
  `:before-terminal-events!` is registered on `:after-commit!` BEFORE terminal event
  fanout so worker permits are released ahead of subscriber delivery."
  ([context store run-id status error-map]
   (update-run-status! context store run-id status error-map (owner-id) nil))
  ([context store run-id status error-map oid]
   (update-run-status! context store run-id status error-map oid nil))
  ([context store run-id status error-map oid opts-or-fn]
   (let [sql ((:entrypoint-value context) :threads/sql)
         {:keys [on-terminal-in-tx! before-terminal-events! return-detail?]}
         (if (map? opts-or-fn)
           opts-or-fn
           {:on-terminal-in-tx! opts-or-fn})
         res
         (sql store true
              (fn [{:keys [query execute! after-commit!] :as tx}]
                (let [row (first (query "SELECT r.thread_id, r.status, r.owner_id,
                                                coalesce(t.visibility, 'normal') AS thread_visibility
                                           FROM runs r
                                           LEFT JOIN threads t ON t.id = r.thread_id
                                          WHERE r.id = ?" run-id))
                      owned? (and row (= oid (:owner_id row)))
                      prior (:status row)
                      allowed (case status
                                "running" #{"queued"}
                                "completed" #{"running"}
                                "failed" #{"queued" "running" "cancelling"}
                                "stopped" #{"queued" "running" "cancelling"})]
                  (if (and owned? (allowed prior))
                    (let [ts (now)
                          terminal? (not= "running" status)]
                      (execute! "UPDATE runs SET status=?, error_json=?, updated_at=?, finished_at=? WHERE id=?"
                                status (when error-map (write-json error-map)) ts (when terminal? ts) run-id)
                      (when (= "completed" status)
                        (execute! "UPDATE threads SET unread = 1, updated_at = ?
                                    WHERE id = ? AND kind = 'root' AND coalesce(visibility, 'normal') = 'normal'"
                                  ts (:thread_id row)))
                      (when (and terminal? before-terminal-events!)
                        (if after-commit!
                          (after-commit! before-terminal-events!)
                          (before-terminal-events!)))
                      ;; Defer only live bus fanout behind any active parent cancel-fanout barrier
                      ;; (without blocking the child worker thread or using a premature timeout),
                      ;; preserving causal parent-before-child subscriber order with zero deadlock.
                      (let [deferred-fanouts (when (and terminal? after-commit!) (atom []))
                            event-tx (if deferred-fanouts
                                       (assoc tx :after-commit! (fn [f] (swap! deferred-fanouts conj f)))
                                       tx)]
                        (record-event-in-tx! context event-tx
                          {:scope "run" :thread-id (:thread_id row) :run-id run-id :type (str "run." status)
                           :payload (cond-> {:run-id run-id :thread-id (:thread_id row) :status status}
                                      (and (:thread_visibility row) (not= "normal" (:thread_visibility row)))
                                      (assoc :thread-visibility (:thread_visibility row))
                                      error-map (assoc :error error-map))})
                        (when deferred-fanouts
                          (after-commit!
                            (fn []
                              (let [cbs @deferred-fanouts
                                    run-cbs! (fn []
                                               (doseq [cb cbs]
                                                 (try (cb)
                                                      (catch Throwable t
                                                        (when (instance? VirtualMachineError t) (throw t))))))]
                                (if-let [latches (active-cancel-event-barriers run-id)]
                                  (submit-with-fallback!
                                    (fn []
                                      (doseq [^CountDownLatch latch latches]
                                        (try (.await latch) (catch InterruptedException _ nil)))
                                      (when-let [more (active-cancel-event-barriers run-id)]
                                        (doseq [^CountDownLatch latch more]
                                          (try (.await latch) (catch InterruptedException _ nil))))
                                      (run-cbs!))
                                    "Cordis child terminal event fanout")
                                  (run-cbs!)))))))
                      (when (and terminal? on-terminal-in-tx!)
                        (let [r (on-terminal-in-tx! tx status error-map)]
                          (case r
                            :cordis.runs/reprepare
                            (throw (ex-info "Terminal projection requires re-preparation outside writer"
                                            {::reprepare true :reprepare? true}))
                            :cordis.runs/invocation-cancelled
                            (throw (ex-info "Invocation was already cancelled"
                                            {::invocation-cancelled true :reason :stopped}))
                            nil)))
                      {:updated? true :status status})
                    {:updated? false :status prior}))))]
     (if return-detail? res (boolean (:updated? res))))))

(defn- latest-user-scope-in-tx
  "Fetch the most recent prior user message's `:scope` map along `head`'s lineage."
  [{:keys [query]} head]
  (when head
    (when-let [raw (:scope_json
                     (first (query "WITH RECURSIVE path(id, parent, depth) AS (
                                      SELECT id, parent, 0 FROM messages WHERE id = ?
                                      UNION ALL
                                      SELECT m.id, m.parent, p.depth + 1
                                        FROM messages m JOIN path p ON m.id = p.parent
                                    )
                                    SELECT json_extract(m.payload, '$.scope') AS scope_json
                                      FROM path p JOIN messages m ON m.id = p.id
                                     WHERE json_extract(m.payload, '$.role') = 'user'
                                     ORDER BY p.depth ASC
                                     LIMIT 1"
                                   head)))]
      (when (and (string? raw) (not (str/blank? raw)))
        (try (read-json raw) (catch Exception _ nil))))))

(defn- dedupe-scope-prompt-contexts
  "Avoid duplicating unchanged multi-KiB `:prompt-context` blobs (e.g. case metadata
  and investigator notes) on every subsequent user turn, while preserving all scope
  metadata (`:cases`, `:files`, `:documents`) and never mutating earlier turns."
  [scope prev-scope]
  (if-not (seq scope)
    scope
    (reduce-kv
      (fn [acc k v]
        (if (and (map? v) (string? (:prompt-context v)) (not (str/blank? (:prompt-context v))))
          (let [h (fs/sha256-hex (:prompt-context v))
                prev-entry (when (map? prev-scope) (get prev-scope k))
                prev-h (when (map? prev-entry)
                         (or (:prompt-context-hash prev-entry)
                             (when (and (string? (:prompt-context prev-entry))
                                        (not (str/blank? (:prompt-context prev-entry))))
                               (fs/sha256-hex (:prompt-context prev-entry)))))]
            (assoc acc k (if (= h prev-h)
                           (-> v (dissoc :prompt-context) (assoc :prompt-context-hash h))
                           (assoc v :prompt-context-hash h))))
          (assoc acc k v)))
      {}
      scope)))

(defn- check-idempotency-row [existing req-hash thread-id idempotency-key]
  (when existing
    (if (= req-hash (:request_hash existing))
      {:run (row->run existing) :duplicate? true}
      (throw (ex-info "Idempotency key already used with different request input"
                      {:reason :idempotency-conflict :id thread-id :idempotency-key idempotency-key})))))

(defn- assert-admit-preconditions! [thread active-row thread-id kind has-expected-head? expected-head]
  (when-not thread
    (throw (ex-info (str "Unknown thread " thread-id) {:reason :not-found :id thread-id})))
  (when (and (= "subagent" (:kind thread)) (not= kind "subagent"))
    (throw (ex-info "Use the invocation to continue a subagent" {:reason :forbidden})))
  (when active-row
    (throw (ex-info (str "Thread " thread-id " already has an active run")
                    {:reason :thread-busy :id thread-id :run-id (:id active-row)})))
  (when (and has-expected-head? (not= expected-head (:head thread)))
    (throw (ex-info (str "Thread " thread-id " has advanced")
                    {:reason :thread-advanced :id thread-id}))))

(defn- find-idempotent-run-in-tx [query thread-id idempotency-key]
  (first (query (str "SELECT " run-cols " FROM runs WHERE thread_id = ? AND idempotency_key = ?")
                thread-id idempotency-key)))

(defn- admit!
  "Transactionally admit a durable run for `thread-id`.
  Checks `(thread-id, idempotency-key)` BEFORE checking `expected-head` or
  resolving deferred attachment refs so lost responses retry cleanly without
  double execution or false 404s."
  [context store {:keys [thread-id prompt attachments attachment-refs resolve-attachments!
                         scope expected-head has-expected-head?
                         idempotency-key retry? kind on-admitted!
                         interrupted-subagent-status]
                  :or {kind "turn"}}]
  (let [oid (owner-id)
        ep (:entrypoint-value context)
        sql (ep :threads/sql)
        append-in-tx! (ep :threads/append-in-tx!)
        {:keys [pending?]} (threads-api)
        interrupted-entries
        (when (and (= kind "subagent") has-expected-head? (#{"failed" "stopped"} interrupted-subagent-status))
          (let [history ((ep :threads/history) store {:head expected-head})
                results (interrupted-tool-results (mapv :message history))]
            (conj (mapv #(apply result-entry %) results)
                  {:message {:role "assistant" :content (str "[Subagent run " interrupted-subagent-status
                                                            " before completing this turn.]")}
                   :finish-reason "interrupted"})))
        hash-attachments (if (some? attachment-refs)
                           (vec attachment-refs)
                           (mapv #(select-keys % [:uuid :name :path]) attachments))
        req-hash (fs/sha256-hex (write-json {:prompt prompt
                                             :attachments hash-attachments
                                             :retry (boolean retry?)
                                             :kind kind}))
        run-id (str (UUID/randomUUID))
        ts (now)
        has-idem? (and (string? idempotency-key) (not (str/blank? idempotency-key)))
        need-preflight-attachments? (and (not retry?) (nil? attachments) (ifn? resolve-attachments!))
        ;; 0. Single read-only preflight snapshot checking idempotency AND thread/active/head
        ;;    preconditions atomically BEFORE resolving/hashing deferred attachments outside
        ;;    BEGIN IMMEDIATE, so concurrent retries with the same key see the duplicate run
        ;;    instead of racing into thread-busy / thread-advanced.
        preflight (when (or has-idem? need-preflight-attachments?)
                    (sql store false
                         (fn [{:keys [query]}]
                           (if-let [existing (when has-idem? (find-idempotent-run-in-tx query thread-id idempotency-key))]
                             {:existing existing}
                             (when need-preflight-attachments?
                               {:thread (first (query "SELECT id, head, kind FROM threads WHERE id = ?" thread-id))
                                :active-row (first (query "SELECT id FROM runs
                                                            WHERE thread_id = ? AND status IN ('queued', 'running', 'cancelling')
                                                            LIMIT 1"
                                                          thread-id))})))))
        fast-dup (check-idempotency-row (:existing preflight) req-hash thread-id idempotency-key)]
    (if fast-dup
      fast-dup
      (let [pre-resolved-attachments
            (when need-preflight-attachments?
              (assert-admit-preconditions! (:thread preflight) (:active-row preflight)
                                           thread-id kind has-expected-head? expected-head)
              (resolve-attachments!))]
        (try
          (sql store true
               (fn [{:keys [query execute!] :as tx}]
                 (record-owner! tx oid)
                 ;; 1. Authoritative idempotency check inside write tx (handles concurrent races).
                 (or (when has-idem?
                       (check-idempotency-row (find-idempotent-run-in-tx query thread-id idempotency-key)
                                              req-hash thread-id idempotency-key))
                     ;; 2. Active run check + expected-head check (also enforced by idx_runs_one_active_per_thread).
                     (let [thread (first (query "SELECT t.id, t.title, t.head, t.kind, t.visibility,
                                                        json_extract(m.payload, '$.role') AS role,
                                                        coalesce(json_array_length(m.payload, '$.tool_calls'), 0) AS calls
                                                   FROM threads t LEFT JOIN messages m ON m.id = t.head
                                                  WHERE t.id = ?"
                                                thread-id))
                           active-row (first (query "SELECT id FROM runs
                                                      WHERE thread_id = ? AND status IN ('queued', 'running', 'cancelling')
                                                      LIMIT 1"
                                                    thread-id))]
                       (assert-admit-preconditions! thread active-row thread-id kind has-expected-head? expected-head)
                       (let [next-thread
                             (if retry?
                               (do
                                 (when-not (pending? thread)
                                   (throw (ex-info "There is no pending prompt" {:reason :no-prompt :id thread-id})))
                                 thread)
                               (let [resolved-attachments (or attachments pre-resolved-attachments)
                                     deduped-scope (when (seq scope)
                                                     (dedupe-scope-prompt-contexts
                                                       scope
                                                       (latest-user-scope-in-tx tx (:head thread))))
                                     msg (cond-> {:role "user" :content prompt}
                                           (seq deduped-scope) (assoc :scope deduped-scope))
                                     entry (cond-> {:message msg}
                                             (seq resolved-attachments) (assoc :attachments resolved-attachments))]
                                 (append-in-tx! tx thread (if (and interrupted-entries (pending? thread))
                                                            (conj interrupted-entries entry) [entry]))))]
                         (execute! "INSERT INTO runs(id, thread_id, kind, status, idempotency_key, request_hash,
                                                     expected_head, owner_id, created_at, updated_at)
                                    VALUES (?, ?, ?, 'queued', ?, ?, ?, ?, ?, ?)"
                                   run-id thread-id kind idempotency-key req-hash (:head thread) oid ts ts)
                         (when on-admitted! (on-admitted! tx run-id))
                         (record-event-in-tx! context tx
                                              {:scope "run"
                                               :thread-id thread-id
                                               :run-id run-id
                                               :type "run.queued"
                                               :payload (cond-> {:run-id run-id :thread-id thread-id :status "queued"
                                                                 :idempotency-key idempotency-key :head (:head next-thread)}
                                                          (and (:visibility thread) (not= "normal" (:visibility thread)))
                                                          (assoc :thread-visibility (:visibility thread)))})
                         {:run {:id run-id :thread-id thread-id :kind kind :status "queued"
                                :idempotency-key idempotency-key :request-hash req-hash
                                :expected-head (:head thread) :owner-id oid
                                :created-at ts :updated-at ts}
                          :thread next-thread
                          :duplicate? false})))))
          (catch Throwable e
            (if (sqlite-active-run-conflict? e)
              (throw (ex-info (str "Thread " thread-id " already has an active run")
                              {:reason :thread-busy :id thread-id} e))
              (throw e))))))))

(defn- submit-with-fallback! [f ^String thread-name]
  (let [safe-fn (fn [] (try (f) (catch Throwable _)))]
    (try
      ((:submit-leased! executor-res) safe-fn)
      (catch Throwable _
        ;; Never block the deadline/cancel scheduler when executor is closed/rejecting.
        (doto (Thread. ^Runnable safe-fn thread-name)
          (.setDaemon true)
          (.start))))))

(defn- dispatch-stop-async! [control]
  ;; Flip local :stopped? synchronously so immediate caller/run-body checks observe stop,
  ;; then dispatch any potentially blocking cancel hook off the calling scheduler thread.
  (if-let [mark-stopped! (:mark-stopped! control)]
    (when-let [cancel (mark-stopped!)]
      (submit-with-fallback! cancel "Cordis run cancel fallback"))
    (submit-with-fallback! (:stop! control) "Cordis run cancel fallback")))

(defn- watch-deadline! [control deadline-at]
  (when deadline-at
    (let [delay-ms (- (long deadline-at) (System/currentTimeMillis))]
      (if (<= delay-ms 0)
        (do (dispatch-stop-async! control) nil)
        (let [task ((:schedule-once-leased! deadline-sched-res)
                    (long delay-ms)
                    (fn []
                      (when-not ((:stopped? control))
                        (dispatch-stop-async! control))))]
          (fn []
            (try ((:cancel! task) false) (catch Throwable _))))))))

(defn- register-active-run! [sup-cell run-id store thread-id control]
  (swap! sup-cell update-in [:active-runs run-id]
         (fn [existing]
           (when existing (throw (ex-info "Run already executing" {:reason :thread-busy :run-id run-id})))
           {:run-id run-id :store store :thread-id thread-id :control control})))

(defn- unregister-active-run! [sup-cell run-id]
  (safe-swap-cell! sup-cell update :active-runs dissoc run-id))

(defn- stop-local-runs!
  "Synchronously flip local controls stopped (and dispatch cancel hooks off-thread)
  for every active local run in `run-ids` belonging to `store`, without emitting events."
  [store run-ids]
  (when (seq run-ids)
    (let [controls (try
                     (with-supervisor
                       (fn [st]
                         (let [active (:active-runs @st)]
                           (into []
                                 (keep (fn [rid]
                                         (when-let [r (get active rid)]
                                           (when (= store (:store r))
                                             (:control r)))))
                                 (distinct run-ids)))))
                     (catch clojure.lang.ExceptionInfo _ []))]
      (doseq [ctrl controls]
        (try (dispatch-stop-async! ctrl) (catch Throwable _))))))

(defn- stop-matching-invocations-in-tx! [context {:keys [query execute!] :as tx} run-id ts]
  (let [invs (try
               (query "SELECT id, origin_thread_id, child_thread_id, status
                         FROM subagent_invocations
                        WHERE initial_run_id = ? AND status IN ('queued', 'running')"
                      run-id)
               (catch Exception e
                 (if (missing-optional-table-error? e "subagent_invocations")
                   nil
                   (throw e))))
        res-map {:reason "stopped" :error "Subagent stopped"}
        res-json (when (seq invs) (write-json res-map))]
    (doseq [{:keys [id origin_thread_id child_thread_id]} invs]
      (execute! "UPDATE subagent_invocations
                    SET status = 'cancelled', result_json = coalesce(result_json, ?), finished_at = coalesce(finished_at, ?)
                  WHERE id = ? AND status IN ('queued', 'running')"
                res-json ts id)
      (record-event-in-tx! context tx
                           {:scope "subagent" :thread-id origin_thread_id :run-id run-id
                            :type "subagent.cancelled"
                            :payload {:invocation-id id :origin-thread-id origin_thread_id
                                      :child-thread-id child_thread_id :run-id run-id
                                      :status "cancelled" :result res-map}}))))

(defn- cancel-run!
  ([context store run-id] (cancel-run! context store run-id {:cascade? true}))
  ([context store run-id {:keys [cascade?]}]
   (let [lookup-local (fn []
                        (try
                          (with-supervisor
                            (fn [st]
                              (let [s @st
                                    r (get-in s [:active-runs run-id])]
                                [(:owner-id s) (when (= store (:store r)) r)])))
                          (catch clojure.lang.ExceptionInfo _ [nil nil])))
         [oid live] (lookup-local)
         cancel-tree-in-tx! (when cascade? (optional-entrypoint context :subagent/cancel-tree-in-tx!))
         desc-rids-ref (volatile! nil)
         parent-fanout-latch (CountDownLatch. 1)
         stop-local-controls!
         (fn []
           (let [rids @desc-rids-ref]
             (when-let [control (or (:control (second (lookup-local))) (:control live))]
               (try (dispatch-stop-async! control) (catch Throwable _)))
             (if (seq rids)
               (stop-local-runs! store rids)
               (when-let [stop-tree! (when (and cascade? (nil? cancel-tree-in-tx!))
                                       (optional-entrypoint context :subagent/stop-local-tree!))]
                 (try (stop-tree! context store run-id) (catch Throwable _))))))
         release-parent-barrier!
         (fn []
           (release-cancel-event-barrier! @desc-rids-ref parent-fanout-latch))
         cascade-durable-fallback!
         (fn []
           (when (and cascade? (nil? cancel-tree-in-tx!))
             (when-let [on-cancel (optional-entrypoint context :subagent/on-run-cancel)]
               (try (on-cancel context store run-id) (catch Throwable _)))))
         sql (when store (optional-entrypoint context :threads/sql))
         existed?
         (if sql
           (let [ts (now)]
             (sql store true
                  (fn [{:keys [query execute! after-commit! after-rollback!] :as tx}]
                    (let [row (first (query "SELECT id, thread_id, status, owner_id FROM runs WHERE id = ?" run-id))]
                      ;; Hook 1 (BEFORE parent event fanout): mark parent + descendant local controls
                      ;; stopped so a blocked subscriber cannot keep any run alive.
                      (when (or row live)
                        (if after-commit!
                          (after-commit! stop-local-controls!)
                          (stop-local-controls!)))
                      (when row
                        (cond
                          (= "queued" (:status row))
                          (do
                            (execute! "UPDATE runs SET status = 'stopped', updated_at = ?, finished_at = ?
                                        WHERE id = ? AND status = 'queued'" ts ts run-id)
                            (record-event-in-tx! context tx
                                                 {:scope "run" :thread-id (:thread_id row) :run-id run-id
                                                  :type "run.stopped"
                                                  :payload {:run-id run-id :thread-id (:thread_id row) :status "stopped"}})
                            (stop-matching-invocations-in-tx! context tx run-id ts))
                          (= "running" (:status row))
                          (do
                            (execute! "UPDATE runs SET status = 'cancelling', updated_at = ?
                                        WHERE id = ? AND status = 'running'" ts run-id)
                            (record-event-in-tx! context tx
                                                 {:scope "run" :thread-id (:thread_id row) :run-id run-id
                                                  :type "run.cancelling"
                                                  :payload {:run-id run-id :thread-id (:thread_id row) :status "cancelling"}}))
                          (and (= "cancelling" (:status row))
                               (= oid (:owner_id row))
                               (nil? (second (lookup-local))))
                          (do
                            (execute! "UPDATE runs SET status = 'stopped', updated_at = ?, finished_at = ?
                                        WHERE id = ? AND status = 'cancelling' AND owner_id = ?" ts ts run-id oid)
                            (record-event-in-tx! context tx
                                                 {:scope "run" :thread-id (:thread_id row) :run-id run-id
                                                  :type "run.stopped"
                                                  :payload {:run-id run-id :thread-id (:thread_id row) :status "stopped"}})
                            (stop-matching-invocations-in-tx! context tx run-id ts))))
                      ;; Hook 3 (IMMEDIATELY AFTER parent event fanout): release barrier so child workers'
                      ;; terminal events may deliver after every subscriber has seen the parent event.
                      (when (or row live)
                        (if after-commit!
                          (after-commit! release-parent-barrier!)
                          (release-parent-barrier!)))
                      ;; Inside the SAME BEGIN IMMEDIATE tx: atomically cancel all descendant invocations
                      ;; and queued/running child runs (so queued children cannot start while a parent
                      ;; subscriber blocks, and running children cannot commit completed), recording their
                      ;; durable events strictly AFTER the parent event.
                      (when (and (or row live) cancel-tree-in-tx!)
                        (let [rids (cancel-tree-in-tx! context tx store run-id ts)]
                          (when (seq rids)
                            (vreset! desc-rids-ref rids)
                            ;; Arm BEFORE COMMIT so no child observing durable cancellation can finish
                            ;; and fan out run.stopped ahead of this parent's post-commit fanout.
                            (when after-commit!
                              (arm-cancel-event-barrier! rids parent-fanout-latch)
                              (when after-rollback!
                                (after-rollback! release-parent-barrier!))))))
                      (when (and (or row live) (nil? cancel-tree-in-tx!))
                        (if after-commit!
                          (after-commit! cascade-durable-fallback!)
                          (cascade-durable-fallback!)))
                      (boolean row)))))
           (do
             (stop-local-controls!)
             (release-parent-barrier!)
             (cascade-durable-fallback!)
             false))]
     (boolean (or live existed?)))))

(defn- list-active-runs []
  (with-supervisor
    (fn [st]
      (mapv #(dissoc % :control :store) (vals (:active-runs @st))))))

(defn- recover-child-results! [context {:keys [query execute!] :as tx} live?]
  ;; A child may have committed its terminal run before its worker published the invocation result.
  (let [rows (query "SELECT si.id,si.origin_thread_id,si.child_thread_id,r.id AS run_id,r.owner_id,
                            r.status,r.error_json,r.finished_at,json_extract(m.payload,'$.content') AS summary
                       FROM subagent_invocations si JOIN runs r ON r.id=si.initial_run_id
                       JOIN threads t ON t.id=si.child_thread_id LEFT JOIN messages m ON m.id=t.head
                      WHERE si.status IN ('queued','running') AND r.status IN ('completed','failed','stopped')")]
    (mapv (fn [{:keys [id origin_thread_id child_thread_id run_id status error_json finished_at summary]}]
            (let [status (if (= status "stopped") "cancelled" status)
                  err (when error_json (try (read-json error_json) (catch Exception _ {:message error_json})))
                  result (case status
                           "completed" {:summary summary :child-thread-id child_thread_id :run-id run_id}
                           "cancelled" {:reason "stopped" :error "Subagent stopped"}
                           {:reason (:reason err) :error (or (:message err) "Subagent failed")})]
              (execute! "UPDATE subagent_invocations SET status=?,result_json=?,finished_at=? WHERE id=?"
                        status (write-json result) finished_at id)
              (record-event-in-tx! context tx
                {:scope "subagent" :thread-id origin_thread_id :run-id run_id :type (str "subagent." status)
                 :payload {:invocation-id id :origin-thread-id origin_thread_id :child-thread-id child_thread_id
                           :run-id run_id :status status :result result}})))
          (remove #(live? (:owner_id %)) rows))))

(defn- flush-pending-terminals!
  ([sup-cell] (flush-pending-terminals! sup-cell nil))
  ([sup-cell target-store]
   (when sup-cell
     (let [entries (try (:pending-terminals @sup-cell) (catch Throwable _ nil))
           matching (if target-store
                      (filter (fn [[_ {:keys [store]}]] (= store target-store)) entries)
                      entries)]
       (doseq [[rid {:keys [retry!]}] matching]
         (let [claimed? (locking sup-cell
                          (let [cur @sup-cell]
                            (when (and (contains? (:pending-terminals cur) rid)
                                       (not (contains? (:in-flight-terminals cur) rid)))
                              (safe-swap-cell! sup-cell update :in-flight-terminals (fnil conj #{}) rid)
                              true)))]
           (when claimed?
             (let [done-ref (volatile! false)]
               (try
                 (vreset! done-ref
                          (try (boolean (retry!))
                               (catch Throwable t
                                 (when (instance? VirtualMachineError t) (throw t))
                                 false)))
                 (finally
                   (let [done? @done-ref]
                     (locking sup-cell
                       (let [st (safe-swap-cell!
                                  sup-cell
                                  (fn [s]
                                    (cond-> (update s :in-flight-terminals disj rid)
                                      done? (update :pending-terminals dissoc rid))))]
                         (when (and done? (map? st) (empty? (:pending-terminals st)))
                           (when-let [task (:pending-terminal-task st)]
                             (safe-swap-cell! sup-cell assoc :pending-terminal-task nil)
                             (try ((:cancel! task) false) (catch Throwable _)))))))))))))))))

(defn- enqueue-pending-terminal! [sup-cell store run-id retry!]
  (when sup-cell
    (locking sup-cell
      (safe-swap-cell! sup-cell assoc-in [:pending-terminals run-id] {:store store :retry! retry!})
      (when-not (:pending-terminal-task @sup-cell)
        (try
          (let [task ((:schedule-periodic-leased! cancel-sched-res)
                      250 250
                      #(submit-with-fallback! (fn [] (flush-pending-terminals! sup-cell))
                                              "Cordis run terminal retry"))]
            (safe-swap-cell! sup-cell assoc :pending-terminal-task task))
          (catch Throwable _ nil))))))

(defn- reconcile!
  "Recover unfinished runs and child results after their owning process exits."
  ([context store] (reconcile! context store nil))
  ([context store live-owners]
   (try
     (with-supervisor #(flush-pending-terminals! % store))
     (catch Throwable _ nil))
   (when-let [flush! (when store (optional-entrypoint context :subagent/flush-pending!))]
     (try (flush! store) (catch Exception _ nil)))
   (if-let [sql (when store (optional-entrypoint context :threads/sql))]
     (let [live-set (set live-owners)
           ts (now)]
       (sql store true
            (fn [{:keys [query execute!] :as tx}]
              (let [live? (fn [oid]
                            (if (some? live-owners) (contains? live-set oid)
                                (or (= oid (owner-id)) (live-process-owner? query oid))))
                    stale (remove #(live? (:owner_id %))
                                  (query "SELECT id,thread_id,owner_id FROM runs
                                           WHERE status IN ('queued','running','cancelling')"))]
                (doseq [{:keys [id thread_id]} stale]
                  (execute! "UPDATE runs SET status='failed',error_json=?,updated_at=?,finished_at=?
                              WHERE id=?"
                            (write-json {:reason "owner-exited" :message "Server exited before run completed"})
                            ts ts id)
                  (record-event-in-tx! context tx
                    {:scope "run" :thread-id thread_id :run-id id :type "run.failed"
                     :payload {:run-id id :thread-id thread_id :status "failed" :reason "owner-exited"}}))
                (recover-child-results! context tx live?)
                (count stale)))))
     0)))

(defn- safe-on-finish! [on-finish! payload]
  (when on-finish!
    (try (on-finish! payload)
         (catch Throwable t
           (when (instance? VirtualMachineError t) (throw t))))))

(defn- remote-cancelled? [sql store run-id]
  (when (and sql store run-id)
    (try
      (let [st (:status (first (sql store false
                                    (fn [{:keys [query]}]
                                      (query "SELECT status FROM runs WHERE id = ?" run-id)))))]
        (boolean (#{"cancelling" "stopped"} st)))
      (catch Exception _ false))))

(def ^:private cancel-poll-chunk-size 200)

(defn- control-stopped-safe? [control]
  (try (boolean ((:stopped? control))) (catch Throwable _ true)))

(defn- poll-store-cancellations! [sup-cell store entries]
  (try
    ;; Filter :stopped? OFF the single scheduler thread and poll ALL sql accessor
    ;; generations registered for this store inside the single outstanding store task.
    (let [live (filter (fn [[_ {:keys [control]}]] (not (control-stopped-safe? control))) entries)
          by-sql (group-by (fn [[_ {:keys [sql]}]] sql) live)]
      (doseq [[sql sql-entries] by-sql]
        (try
          (doseq [chunk (partition-all cancel-poll-chunk-size sql-entries)]
            (let [ids (mapv key chunk)
                  placeholders (str/join "," (repeat (count ids) "?"))
                  cancelled-ids (sql store false
                                     (fn [{:keys [query]}]
                                       (mapv :id
                                             (apply query
                                                    (str "SELECT id FROM runs WHERE id IN (" placeholders
                                                         ") AND status IN ('cancelling', 'stopped')")
                                                    ids))))]
              (let [chunk-map (into {} chunk)]
                (doseq [rid cancelled-ids]
                  (let [cur (get-in @sup-cell [:cancel-watches rid])
                        expected (get chunk-map rid)]
                    (when (and cur expected
                               (identical? (:control cur) (:control expected))
                               (not (control-stopped-safe? (:control cur))))
                      (dispatch-stop-async! (:control cur))))))))
          (catch Exception _ nil))))
    (finally
      (try
        (swap! sup-cell (fn [s] (when (map? s) (update s :in-flight-stores (fnil disj #{}) store))))
        (catch Throwable _)))))

(defn- poll-remote-cancellations! [sup-cell]
  (when-let [watches (seq (:cancel-watches @sup-cell))]
    (let [by-store (group-by (fn [[_ {:keys [store]}]] store) watches)]
      (doseq [[store entries] by-store]
        (let [[prev _] (swap-vals! sup-cell
                                   (fn [s]
                                     (if (or (not (map? s)) (contains? (:in-flight-stores s) store))
                                       s
                                       (update s :in-flight-stores (fnil conj #{}) store))))]
          (when (and (map? prev) (not (contains? (:in-flight-stores prev) store)))
            (try
              ((:submit-leased! cancel-poll-exec-res)
               #(poll-store-cancellations! sup-cell store entries))
              (catch Throwable _
                (try
                  (swap! sup-cell (fn [s] (when (map? s) (update s :in-flight-stores (fnil disj #{}) store))))
                  (catch Throwable _))))))))))

(defn- watch-remote-cancel! [sup-cell sql store run-id control]
  (when (and sup-cell sql store run-id)
    (let [entry {:store store :sql sql :control control}]
      (locking sup-cell
        (swap! sup-cell assoc-in [:cancel-watches run-id] entry)
        (when-not (:cancel-poller @sup-cell)
          (try
            (let [task ((:schedule-periodic-leased! cancel-sched-res)
                        300 300
                        #(poll-remote-cancellations! sup-cell))]
              (swap! sup-cell assoc :cancel-poller task))
            (catch Throwable e
              (swap! sup-cell update :cancel-watches
                     (fn [m] (if (identical? entry (get m run-id)) (dissoc m run-id) m)))
              (dispatch-stop-async! control)
              (throw e)))))
      (fn []
        (locking sup-cell
          (let [st (swap! sup-cell
                          (fn [s]
                            (when (some? s)
                              (update s :cancel-watches
                                      (fn [m]
                                        (if (identical? entry (get m run-id))
                                          (dissoc m run-id)
                                          m))))))]
            (when (and (map? st) (empty? (:cancel-watches st)))
              (when-let [task (:cancel-poller st)]
                (swap! sup-cell assoc :cancel-poller nil)
                (try ((:cancel! task) false) (catch Throwable _))))))))))

(defn- query-canonical-attachments [query message-id]
  (when (and query message-id)
    (mapv (fn [r]
            (cond-> {:uuid (:uuid r)
                     :path (:rel_path r)
                     :name (:name r)
                     :content-type (:content_type r)
                     :byte-size (:size_bytes r)
                     :sha256 (or (:sha256 r) "")
                     :created-at (:created_at r)
                     :updated-at (:updated_at r)}
              (:original_path r) (assoc :original-path (:original_path r))))
          (query "SELECT wf.uuid, wf.rel_path, wf.name, wf.content_type, wf.size_bytes,
                         wf.sha256, wf.original_path, wf.created_at, wf.updated_at
                    FROM message_attachments ma
                    JOIN workspace_files wf ON wf.uuid = ma.file_uuid
                   WHERE ma.message_id = ?
                   ORDER BY ma.ord ASC"
                 message-id))))

(defn- invoke-attachments-committed! [cb docs]
  (when (and (fn? cb) (seq docs))
    (try
      (cb (vec docs))
      (catch Throwable t
        (when (instance? VirtualMachineError t) (throw t))
        (binding [*out* *err*]
          (println "Tool :on-attachments-committed callback error:" (ex-message t)))))))

(defn- deadline-expired? [deadline-at]
  (boolean (and deadline-at (<= (long deadline-at) (System/currentTimeMillis)))))

(defn- completed-run-result [context store run cur-thread]
  {:run (try (get-run context store (:id run))
             (catch Throwable _ (assoc run :status "completed")))
   :thread @cur-thread})

(defn- retry-foreground-terminal! [sup-cell store run-id persist-fn persist-stopped! on-bg-committed!]
  (let [attempt-once!
        (fn []
          (let [{:keys [updated? status] :as detail} (persist-fn)]
            (cond
              updated? {:ok? true :detail detail}
              (= "cancelling" status)
              (let [sres (persist-stopped!)]
                (if (or (:updated? sres)
                        (#{"completed" "failed" "stopped" "cancelled"} (:status sres)))
                  {:ok? true :detail {:updated? false :status "stopped"}}
                  {:ok? false}))
              :else {:ok? true :detail detail})))]
    (loop [i (long 0)
           delay-ms (long 20)
           last-err nil]
      (if (>= i 4)
        (do
          (enqueue-pending-terminal!
            sup-cell store run-id
            #(let [r (attempt-once!)]
               (when (and (:ok? r) on-bg-committed!)
                 (on-bg-committed! (:detail r)))
               (boolean (:ok? r))))
          {:ok? false :error last-err})
        (do
          (try (Thread/sleep delay-ms) (catch InterruptedException _ nil))
          (let [res (try (attempt-once!)
                         (catch Throwable e
                           (when (instance? VirtualMachineError e) (throw e))
                           {:ok? false :error e}))]
            (if (:ok? res)
              res
              (recur (inc i) (* delay-ms (long 2)) (:error res)))))))))

(defn- execute-run!
  "Execute an already-admitted durable run synchronously, publishing transient
  deltas/tool events to both `notify!` and the live event bus."
  [context store run thread {:keys [notify! control role on-thread-update
                                    max-turns before-start! before-llm-turn!
                                    prepare-terminal on-terminal-in-tx!
                                    on-terminal-with-prepared-in-tx! before-terminal-events!
                                    on-finish! caller-owns-terminal-retry?
                                    subagent-meta deadline-at auth
                                    supervisor-cell owner-id-override]
                             :or {notify! (constantly nil)}}]
  (let [{:keys [id]} run
        [sup-cell oid] (if supervisor-cell
                         [supervisor-cell (or owner-id-override (:owner-id run) (:owner-id @supervisor-cell))]
                         (with-supervisor (fn [st] [st (or owner-id-override (:owner-id run) (:owner-id @st))])))
        ep (:entrypoint-value context)
        sql (optional-entrypoint context :threads/sql)
        {:keys [pending?]} (threads-api)
        effective-auth (or auth (:auth context) {:scope :client})
        run-context (assoc context :auth effective-auth :run/caller :llm :chat/run-id id)
        control (or control (run-control))
        cur-thread (volatile! thread)
        finish-delivered? (atom false)
        deliver-finish! (fn [payload]
                          (when (compare-and-set! finish-delivered? false true)
                            (safe-on-finish! on-finish! payload)))
        save-entries! (fn [entries batch? {:keys [on-attachments-committed on-canonical-docs wrap-append-in-tx!]}]
                        (let [prev @cur-thread
                              first-att (when-not batch? (seq (:attachments (first entries))))
                              append-fn (fn [t]
                                          (if batch?
                                            ((ep :threads/append-batch!) store t entries)
                                            ((ep :threads/append!) store t (first entries))))
                              run-wrapped (fn [f] (if wrap-append-in-tx! (wrap-append-in-tx! f) (f)))
                              appended-event (fn [nt]
                                               {:scope "thread" :thread-id (:id nt) :run-id id
                                                :type "message.appended"
                                                :payload {:thread-id (:id nt) :run-id id :head (:head nt)}})
                              notify-committed! (fn [defer! nt docs]
                                                  (when on-thread-update (defer! #(on-thread-update nt)))
                                                  (when (and (fn? on-attachments-committed) (seq docs))
                                                    (defer! #(invoke-attachments-committed! on-attachments-committed docs))))]
                          (if sql
                            (sql store true
                                 (fn [{:keys [query after-commit! after-rollback!] :as tx}]
                                   (run-wrapped
                                     (fn []
                                       (let [nt (append-fn prev)
                                             docs (when (and first-att (:head nt))
                                                    (query-canonical-attachments query (:head nt)))
                                             defer! (if after-commit! after-commit! (fn [f] (f)))]
                                         (when (and on-canonical-docs (seq docs)) (on-canonical-docs docs))
                                         (record-event-in-tx! context tx (appended-event nt))
                                         (vreset! cur-thread nt)
                                         (when after-rollback! (after-rollback! #(vreset! cur-thread prev)))
                                         (notify-committed! defer! nt docs)
                                         nt)))))
                            (run-wrapped
                              (fn []
                                (let [nt (append-fn prev)
                                      docs (when first-att (vec first-att))]
                                  (when (and on-canonical-docs (seq docs)) (on-canonical-docs docs))
                                  (vreset! cur-thread nt)
                                  (notify-committed! (fn [f] (f)) nt docs)
                                  (emit-event! context store (appended-event nt))
                                  nt))))))
        save! (fn
                ([entry] (save-entries! [entry] false nil))
                ([entry opts] (save-entries! [entry] false opts)))
        save-batch! (fn [entries] (save-entries! entries true nil))
        dispatch-notify! (fn [ev]
                           (emit-event! context store
                                        {:durable? false
                                         :scope "run"
                                         :thread-id (:id @cur-thread)
                                         :run-id id
                                         :type (str "run." (name (:type ev)))
                                         :payload (assoc ev :run-id id :thread-id (:id @cur-thread))})
                           (notify! ev))
        check-remote-cancel! (fn [throw?]
                               (when (and (not ((:stopped? control)))
                                          (remote-cancelled? sql store id))
                                 ((:stop! control))
                                 (when throw? (throw (stopped-error)))))
        wrapped-before-llm-turn! (fn []
                                   (check-remote-cancel! true)
                                   (when before-llm-turn! (before-llm-turn!)))
        make-persist-terminal!
        (fn [status err-map prepared]
          (fn []
            (update-run-status!
              context store id status err-map oid
              {:return-detail? true
               :before-terminal-events! before-terminal-events!
               :on-terminal-in-tx! (cond
                                     on-terminal-with-prepared-in-tx!
                                     (fn [tx st em]
                                       (let [r1 (when on-terminal-in-tx! (on-terminal-in-tx! tx st em))]
                                         (if (= :cordis.runs/reprepare r1)
                                           r1
                                           (on-terminal-with-prepared-in-tx! tx st em prepared))))
                                     on-terminal-in-tx!
                                     (fn [tx st em]
                                       (on-terminal-in-tx! tx st em)))})))
        persist-stopped! (make-persist-terminal! "stopped" nil nil)
        finalize-failure! (fn [e stopped? wrap?]
                            (let [data (ex-data e)
                                  status (if stopped? "stopped" "failed")
                                  reason-str (if stopped? "stopped" (reason->str (:reason data)))
                                  err-map (cond-> {:message (error-message e)}
                                            reason-str (assoc :reason reason-str))
                                  out-err (if (or (not wrap?) (instance? VirtualMachineError e))
                                            e
                                            (ex-info (:message err-map)
                                                     (cond-> (assoc (or data {})
                                                                    :pending (try (pending? @cur-thread) (catch Throwable _ false))
                                                                    :id (:id @cur-thread)
                                                                    :run-id id)
                                                       stopped? (assoc :reason :stopped))
                                                     e))
                                  persist! (make-persist-terminal! status (when-not stopped? err-map) nil)
                                  persist-res (try {:detail (persist!)} (catch Throwable pe {:error pe}))
                                  persist-err (:error persist-res)
                                  finish-payload-for
                                  (fn [detail]
                                    (let [durable-status (let [s (:status detail)]
                                                           (if (#{"completed" "failed" "stopped"} s) s status))]
                                      (if (= "stopped" durable-status)
                                        {:status "stopped"
                                         :error (if stopped? out-err (stopped-error))}
                                        {:status durable-status
                                         :error out-err
                                         :error-map (when (= "failed" durable-status) err-map)})))
                                  fg-res (when (and persist-err (not caller-owns-terminal-retry?)
                                                    (not (instance? VirtualMachineError persist-err)))
                                           (retry-foreground-terminal!
                                             sup-cell store id persist! persist-stopped!
                                             #(deliver-finish! (finish-payload-for %))))]
                              (cond
                                caller-owns-terminal-retry?
                                (deliver-finish!
                                  (cond-> (assoc (finish-payload-for (:detail persist-res))
                                                 :persist-terminal! persist!
                                                 :persist-stopped! persist-stopped!)
                                    persist-err (assoc :persist-error persist-err)))

                                (nil? persist-err)
                                (deliver-finish! (finish-payload-for (:detail persist-res)))

                                (:ok? fg-res)
                                (deliver-finish! (finish-payload-for (:detail fg-res)))

                                :else nil)
                              out-err))]
    (register-active-run! sup-cell id store (:id thread) control)
    (try
      (when (deadline-expired? deadline-at)
        (dispatch-stop-async! control)
        (throw (finalize-failure! (stopped-error) true false)))
      (when before-start!
        (try (before-start!)
             (catch Throwable e
               (throw (finalize-failure! e (= :stopped (:reason (ex-data e))) false)))))
      (when-not (update-run-status! context store id "running" nil oid nil)
        (let [err (ex-info "Run is no longer queued" {:reason :stopped :run-id id})]
          (deliver-finish! {:status "stopped" :error err})
          (throw err)))
      (let [watch (volatile! nil)
            cancel-watch (volatile! nil)
            turn-outcome
            (try
              (when (deadline-expired? deadline-at)
                (dispatch-stop-async! control)
                (throw (stopped-error)))
              (vreset! watch (watch-deadline! control deadline-at))
              (vreset! cancel-watch (watch-remote-cancel! sup-cell sql store id control))
              (when (or ((:stopped? control)) (deadline-expired? deadline-at))
                (throw (stopped-error)))
              (resume-turn! {:context run-context :store store :thread @cur-thread :run-id id}
                              control save! save-batch! dispatch-notify!
                              {:role role :max-turns max-turns
                               :before-llm-turn! wrapped-before-llm-turn!
                               :check-remote-cancel! check-remote-cancel!
                               :subagent-meta subagent-meta})
              {:ok? true}
              (catch Throwable e
                {:ok? false :error e})
              (finally
                (when-let [stop-cancel! @cancel-watch]
                  (try (stop-cancel!) (catch Throwable _)))
                (when-let [stop-watch! @watch]
                  (try (stop-watch!) (catch Throwable _)))))]
        (if-not (:ok? turn-outcome)
          (let [e (:error turn-outcome)
                budget-exceeded? (= :budget-exceeded (:reason (ex-data e)))
                stopped? (and (not budget-exceeded?)
                              (or ((:stopped? control))
                                  (= :stopped (:reason (ex-data e)))
                                  (deadline-expired? deadline-at)))]
            (throw (finalize-failure! e stopped? true)))
          ;; Inference succeeded: prepare projections OUTSIDE BEGIN IMMEDIATE, then persist "completed"
          ;; without EVER reclassifying a transient DB write failure as an inference "failed" outcome.
          (loop [prep-attempt (long 0)]
            (let [prepared (when prepare-terminal
                             (try (prepare-terminal @cur-thread) (catch Throwable _ nil)))
                  persist! (make-persist-terminal! "completed" nil prepared)
                  commit-res (try {:detail (persist!)} (catch Throwable pe {:error pe}))]
              (cond
                (and (:error commit-res) (::invocation-cancelled (ex-data (:error commit-res))))
                (throw (finalize-failure! (stopped-error) true true))

                (and (:error commit-res) (::reprepare (ex-data (:error commit-res))) (< prep-attempt 3))
                (recur (inc prep-attempt))

                (:error commit-res)
                (let [pe (:error commit-res)
                      fg-res (when (and (not caller-owns-terminal-retry?) (not (instance? VirtualMachineError pe)))
                               (retry-foreground-terminal!
                                 sup-cell store id persist! persist-stopped!
                                 (fn [detail]
                                   (case (:status detail)
                                     "completed"
                                     (deliver-finish! {:status "completed"
                                                       :result (completed-run-result context store run cur-thread)
                                                       :prepared prepared})
                                     "failed"
                                     (let [r (try (get-run context store id) (catch Throwable _ nil))
                                           err-map (or (:error r) {:message "Run failed"})]
                                       (deliver-finish! {:status "failed"
                                                         :error (ex-info (or (:message err-map) "Run failed") {:run-id id})
                                                         :error-map err-map}))
                                     (deliver-finish! {:status "stopped" :error (stopped-error)})))))]
                  (if (:ok? fg-res)
                    (if-not (or (get-in fg-res [:detail :updated?])
                                (= "completed" (get-in fg-res [:detail :status])))
                      (throw (finalize-failure! (stopped-error) true true))
                      (let [res (completed-run-result context store run cur-thread)]
                        (deliver-finish! {:status "completed" :result res :prepared prepared})
                        res))
                    (do
                      (when caller-owns-terminal-retry?
                        (let [fallback-res {:run (assoc run :status "completed") :thread @cur-thread}]
                          (deliver-finish! {:status "completed"
                                            :result fallback-res
                                            :prepared prepared
                                            :persist-terminal! persist!
                                            :persist-stopped! persist-stopped!
                                            :persist-error pe})))
                      (throw pe))))

                :else
                (let [{:keys [updated?]} (:detail commit-res)]
                  (if-not updated?
                    (throw (finalize-failure! (stopped-error) true true))
                    (let [res (completed-run-result context store run cur-thread)]
                      (deliver-finish! {:status "completed" :result res :prepared prepared})
                      res))))))))
      (finally
        (unregister-active-run! sup-cell id)))))

(defn- fail-submitted-run! [context store run-id oid on-finish! e]
  (when-not (instance? VirtualMachineError e)
    (when oid
      (try
        (update-run-status! context store run-id "failed"
                            {:reason "submit-failed"
                             :message (error-message e)}
                            oid)
        (catch Throwable _)))
    (safe-on-finish! on-finish! {:status "failed" :error e})))

(defn- start-async!
  "Execute an already-admitted run asynchronously on the supervisor pool.
  Marks the queued run failed if worker submission fails after durable admission."
  [context store run thread opts]
  (let [[sup-cell oid] (try
                         (with-supervisor (fn [st] [st (or (:owner-id run) (:owner-id @st))]))
                         (catch Throwable e
                           (fail-submitted-run! context store (:id run) (:owner-id run) (:on-finish! opts) e)
                           (throw e)))
        worker-opts (assoc (or opts {}) :supervisor-cell sup-cell :owner-id-override oid)]
    (try
      (let [fut ((:submit-leased! executor-res)
                 (bound-fn []
                   (try
                     (execute-run! context store run thread worker-opts)
                     (catch Throwable e
                       (if (instance? VirtualMachineError e)
                         (throw e)
                         {:error e})))))]
        (assoc run :future fut))
      (catch Throwable e
        (fail-submitted-run! context store (:id run) oid (:on-finish! opts) e)
        (throw e)))))

{:requires #{:json/read :json/write :llm/optional-entrypoint
             :llm/settings :llm/record-event-in-tx! :llm/reason->str :llm/error-message
             :llm/conj-bounded :llm/missing-optional-table-error?
             :llm/outstanding-calls :llm/tool-argv :harness/threads
             :threads/sql :threads/history :threads/append! :threads/append-batch!
             :threads/append-in-tx!}
 :resources {:llm.runs/supervisor {:adapter :state-cell
                                   :overlap :exclusive
                                   :conflict-key [:llm.runs/supervisor]
                                   :config {:init {:active-runs {} :pending-terminals {}}}}
             :llm.runs/executor {:adapter :executor
                                 :depends-on [:llm.runs/supervisor]
                                 :config {:cached? true :name-prefix "Cordis run worker"}}
             :llm.runs/deadline-scheduler {:adapter :scheduler
                                           :depends-on [:llm.runs/supervisor]
                                           :config {:threads 1 :name-prefix "Cordis run deadline"}}
             :llm.runs/cancel-scheduler {:adapter :scheduler
                                         :depends-on [:llm.runs/supervisor]
                                         :config {:threads 1 :name-prefix "Cordis run cancel"}}
             :llm.runs/cancel-poll-executor {:adapter :executor
                                             :depends-on [:llm.runs/supervisor]
                                             :config {:threads 4 :name-prefix "Cordis run cancel poll"}}}
 :provides {:harness/runs {:owner-id owner-id
                           :record-owner! record-owner!
                           :run-control run-control
                           :admit! admit!
                           :execute-run! execute-run!
                           :start-async! start-async!
                           :get get-run
                           :list list-runs
                           :list-active list-active-runs
                           :cancel! cancel-run!
                           :stop-local-runs! stop-local-runs!
                           :reconcile! reconcile!}}
 :options {:harness/runs {:accepts? map?}}}
