;; Durable + live cursor-based event log and subscription bus.
(require '[clojure.string :as str]
         '[cordis :as cordis])
(import '[java.time Instant]
        '[java.util UUID])

(def ^:private lookup (cordis/current-lookup))
(def ^:private bus-res (cordis/current-resource :llm.events/bus))

(defn- read-json [text] ((lookup :json/read) text))
(defn- write-json [value] ((lookup :json/write) value))
(defn- optional-entrypoint [ctx name] ((lookup :llm/optional-entrypoint) ctx name))
(defn- now [] (str (Instant/now)))

(defn- subscribers [bus-state]
  (or (:subscribers @bus-state)
      (:subscribers (swap! bus-state #(if (:subscribers %) % (assoc % :subscribers {}))))))

(defn- matches? [{:keys [store scope thread-id run-id ui-owner auth-principal auth-scope]} event]
  (and (or (nil? store) (= store (:store (meta event))))
       (or (nil? ui-owner) (not (#{"gui" "plugin"} (:scope event))) (= ui-owner (get-in event [:payload :owner-id])))
       (or (nil? scope) (= scope (:scope event)))
       (or (nil? thread-id) (= thread-id (:thread-id event)))
       (or (nil? run-id) (= run-id (:run-id event)))
       (or (not= "search" (:scope event))
           (nil? auth-scope)
           (= :admin auth-scope)
           (let [ev-principal (get-in event [:payload :principal])]
             (and (some? ev-principal) (= auth-principal ev-principal))))))

(defn- fanout! [event]
  ;; Snapshot subscribers under the resource lease, then invoke callbacks OUTSIDE
  ;; the lease so a subscriber calling close! or blocking never quarantines the bus.
  (let [subs ((:with-resource bus-res)
              (fn [bus-state]
                (vec (vals (subscribers bus-state)))))]
    (doseq [sub subs]
      (when (matches? sub event)
        (try
          ((:on-event sub) event)
          (catch Throwable t
            (when (instance? VirtualMachineError t) (throw t))))))))

(defn- record-in-tx! [{:keys [query store]} {:keys [scope thread-id run-id type payload]
                                       :or {scope "global" payload {}}}]
  (let [type-str (if (keyword? type) (name type) (str type))
        created (now)
        row (first (query "INSERT INTO events(scope, thread_id, run_id, type, payload, created_at)
                           VALUES (?, ?, ?, ?, ?, ?) RETURNING seq"
                          (name scope) thread-id run-id type-str (write-json payload) created))]
    (with-meta {:seq (:seq row)
     :scope (name scope)
     :thread-id thread-id
     :run-id run-id
     :type type-str
     :payload payload
     :created-at created} {:store store})))

(defn- attach-ui-owner [context event]
  ;; Presentation changes describe the publishing host's live plugin registry.
  (let [owner (when (and context (#{"gui" "plugin"} (some-> (:scope event) name)))
                (when-let [runs (optional-entrypoint context :harness/runs)] ((:owner-id runs))))]
    (cond-> event owner (assoc-in [:payload :owner-id] owner))))

(defn- record-and-publish-in-tx!
  "Record a durable event inside an active SQLite write transaction `tx` and schedule
  live bus fanout to run only after the outermost transaction commits.
  Fails closed if `tx` is not an active write transaction with `:after-commit!`."
  [context {:keys [write? after-commit!] :as tx} event]
  (when-not (and write? (ifn? after-commit!))
    (throw (ex-info "record-and-publish-in-tx! requires an active SQLite write transaction"
                    {:reason :invalid-transaction})))
  (let [published (record-in-tx! tx (attach-ui-owner context event))]
    (after-commit! #(fanout! published))
    published))

(defn- publish!
  ([event] (publish! nil nil event))
  ([context store {:keys [durable?] :or {durable? true} :as event}]
   (let [sql (when (and durable? store context) (optional-entrypoint context :threads/sql))]
     (if sql
       (sql store true (fn [tx] (record-and-publish-in-tx! context tx event)))
       (let [event (attach-ui-owner context event)
             type (:type event)
             published (assoc (dissoc event :durable?)
                              :seq nil
                              :scope (if (:scope event) (name (:scope event)) "global")
                              :type (if (keyword? type) (name type) (str type))
                              :created-at (now))]
         (fanout! (with-meta published {:store store}))
         published)))))

(defn- parse-event-row [{:keys [seq scope thread_id run_id type payload created_at]}]
  {:seq seq
   :scope scope
   :thread-id thread_id
   :run-id run_id
   :type type
   :payload (try (read-json payload) (catch Exception _ {}))
   :created-at created_at})

(defn- latest-cursor-in-tx [{:keys [query]}]
  (long (or (:seq (first (query "SELECT coalesce(max(seq), 0) AS seq FROM events"))) 0)))

(defn- latest-cursor [context store]
  (if-let [sql (when (and context store) (optional-entrypoint context :threads/sql))]
    (sql store false latest-cursor-in-tx)
    0))

(defn- since-in-tx [{:keys [query]} after-seq {:keys [scope thread-id run-id limit through ui-owner auth-principal auth-scope]
                                               :or {limit 500}}]
  (let [filter-search? (and (some? auth-scope) (not= :admin auth-scope))
        clauses (cond-> ["seq > ?"]
                  through (conj "seq <= ?")
                  scope (conj "scope = ?")
                  thread-id (conj "thread_id = ?")
                  run-id (conj "run_id = ?")
                  ui-owner (conj "(scope NOT IN ('gui','plugin') OR json_extract(payload,'$.owner-id') = ?)")
                  (and filter-search? (some? auth-principal))
                  (conj "(scope != 'search' OR (json_extract(payload,'$.principal') IS NOT NULL AND json_extract(payload,'$.principal') = ?))")
                  (and filter-search? (nil? auth-principal))
                  (conj "scope != 'search'"))
        params (cond-> [(long (or after-seq 0))]
                 through (conj through)
                 scope (conj (name scope))
                 thread-id (conj thread-id)
                 run-id (conj run-id)
                 ui-owner (conj ui-owner)
                 (and filter-search? (some? auth-principal)) (conj auth-principal)
                 true (conj (long (max 1 (min 2000 limit)))))
        query-str (str "SELECT seq, scope, thread_id, run_id, type, payload, created_at
                          FROM events WHERE " (str/join " AND " clauses) "
                         ORDER BY seq ASC LIMIT ?")]
    (mapv parse-event-row (apply query query-str params))))

(defn- since
  ([context store after-seq] (since context store after-seq {}))
  ([context store after-seq opts]
   (if-let [sql (when (and context store) (optional-entrypoint context :threads/sql))]
     (sql store false #(since-in-tx % after-seq opts))
     [])))

(defn- events-after
  ([context store after-seq] (events-after context store after-seq {}))
  ([context store after-seq opts]
   (if-let [sql (when (and context store) (optional-entrypoint context :threads/sql))]
     (let [after (long (or after-seq 0))]
       (sql store false
            (fn [tx]
              {:events (since-in-tx tx after (or opts {}))
               :latest-seq (latest-cursor-in-tx tx)
               :deleted-through 0
               :evicted? false})))
     {:events [] :latest-seq 0 :deleted-through 0 :evicted? false})))

(defn- subscribe [{:keys [store scope thread-id run-id ui-owner auth-principal auth-scope on-event]}]
  (when-not (ifn? on-event)
    (throw (ex-info "Expected an :on-event callback" {})))
  (let [id (str (UUID/randomUUID))
        entry {:store store :scope (when scope (name scope))
               :thread-id thread-id
               :run-id run-id
               :ui-owner ui-owner
               :auth-principal auth-principal
               :auth-scope auth-scope
               :on-event on-event}
        ;; Route unsubscribe! to the originating bus incarnation cell.
        origin-bus ((:with-resource bus-res)
                    (fn [bus-state]
                      (swap! bus-state assoc-in [:subscribers id] entry)
                      bus-state))]
    (fn close! []
      (when (some? @origin-bus)
        (swap! origin-bus (fn [s] (when s (update s :subscribers dissoc id)))))
      true)))

{:requires #{:json/read :json/write :llm/optional-entrypoint}
 :resources {:llm.events/bus {:adapter :state-cell
                              :overlap :overlap-allowed
                              :config {:init {:subscribers {}}
                                       :close-notify-key :subscribers
                                       :close-event {:type :bus-closed}}}}
 :provides {:harness/events {:record-in-tx! record-in-tx!
                             :record-and-publish-in-tx! record-and-publish-in-tx!
                             :fanout! fanout!
                             :publish! publish!
                             :since since
                             :events-after events-after
                             :latest-cursor latest-cursor
                             :subscribe subscribe}}
 :options {:harness/events {:accepts? map?}}}
