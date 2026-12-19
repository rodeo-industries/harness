;; First-class subagent supervisor, declarative :subagent/roles registry,
;; lifecycle tools (spawn/await/message/cancel/list), shared root budgets,
;; deadlock-free permit-releasing await, cascading cancellation, and HTTP graph route.
(require '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.workspace :as workspace])
(import '[java.io ByteArrayOutputStream File]
        '[java.nio.file Files LinkOption OpenOption Path StandardOpenOption]
        '[java.time Instant]
        '[java.util Locale UUID]
        '[java.util.concurrent.atomic AtomicInteger])

(def ^:private lookup (cordis/current-lookup))
(defn- read-json [s] ((lookup :json/read) s))
(defn- read-json-untrusted [s] ((lookup :json/read-untrusted) s))
(defn- write-json [v] ((lookup :json/write) v))
(defn- optional-entrypoint [ctx k] ((lookup :llm/optional-entrypoint) ctx k))
(defn- settings-for [ctx] ((lookup :llm/settings) ctx))
(defn- record-event-in-tx! [ctx tx event] ((lookup :llm/record-event-in-tx!) ctx tx event))
(defn- reason->str [r] ((lookup :llm/reason->str) r))
(defn- error-message [e] ((lookup :llm/error-message) e))

(declare flush-pending-finishes!)

;; Host-managed supervisor state, worker pool, and retry scheduler.
(def ^:private state-res (cordis/current-resource :llm.subagents/state))
(def ^:private executor-res (cordis/current-resource :llm.subagents/executor))
(def ^:private retry-sched-res (cordis/current-resource :llm.subagents/retry-scheduler))

(defn- with-state [f]
  ((:with-resource state-res) f))

(defn- now [] (str (Instant/now)))

(def ^:private terminal-statuses #{"completed" "failed" "stopped" "cancelled"})

(defn- run-after-commit! [context store f]
  (if-let [ac (optional-entrypoint context :threads/after-commit!)]
    (ac store f)
    (f)))

(defn- wrap-permit-error! [^Throwable t]
  (if (or (instance? VirtualMachineError t) (:run-fatal? (ex-data t)))
    (throw t)
    (let [d (or (ex-data t) {})]
      (throw (ex-info (error-message t)
                      (assoc d :run-fatal? true
                             :reason (or (:reason d) :permit-error))
                      t)))))

;; ---- Declarative roles registry ----

;; Computer-use tools are denied on default read-only subagent roles (the 6
;; `:read-only? true` observation tools explicitly, plus `"computer_act"` for
;; defense-in-depth alongside `:read-only? true` filtering in `runs.clj`).
(def ^:private computer-tool-denylist
  ["computer_status" "computer_list_windows" "computer_snapshot"
   "computer_screenshot" "computer_zoom" "computer_clipboard_read" "computer_act"])

(def ^:private base-read-only-role
  {:model-override nil
   :allowed-tools nil
   :denied-tools computer-tool-denylist
   :read-only? true
   :allow-server-tools? false})

(def ^:private default-roles
  (into {}
        (map (fn [[id spec]] [id (merge base-read-only-role {:id id} spec)]))
        {"researcher"
         {:description "Read-only research and document/web search specialist."
          :system-prompt (str "You are a focused research subagent. Gather facts, verify citations, "
                              "and return a concise, well-sourced answer for the parent agent. "
                              "Do not fabricate details; report gaps clearly.")
          :allow-server-tools? true
          :max-turns 8}
         "reviewer"
         {:description "Read-only critical reviewer that checks reasoning, claims, and edge cases."
          :system-prompt (str "You are a critical reviewer subagent. Audit the supplied material for "
                              "errors, missing evidence, contradictions, and edge cases. "
                              "Be direct, structured, and concise.")
          :max-turns 6}
         "planner"
         {:description "Structured planning and task decomposition specialist."
          :system-prompt (str "You are a planning subagent. Break down the task into clear, ordered, "
                              "verifiable steps, highlighting dependencies and risks.")
          :max-turns 6}
         "verifier"
         {:description "Verification specialist that checks outputs, facts, and invariants."
          :system-prompt (str "You are a verification subagent. Independently check every claim, "
                              "calculation, and constraint against primary sources or tools, and report "
                              "pass/fail findings clearly.")
          :allowed-mutating-tools ["create_text_file"]
          :max-turns 8}}))

(defn- string-coll? [xs]
  (or (nil? xs)
      (and (or (vector? xs) (set? xs) (sequential? xs))
           (every? #(and (string? %) (not (str/blank? %))) xs))))

(defn- valid-role? [[k {:keys [id description system-prompt model-override allowed-tools
                               denied-tools read-only? allowed-mutating-tools
                               allow-server-tools? max-turns] :as spec}]]
  (and (string? k) (not (str/blank? k))
       (map? spec)
       (= k id)
       (string? description) (not (str/blank? description))
       (string? system-prompt) (not (str/blank? system-prompt))
       (or (nil? model-override) (and (string? model-override) (not (str/blank? model-override))))
       (string-coll? allowed-tools)
       (string-coll? denied-tools)
       (or (nil? read-only?) (boolean? read-only?))
       (string-coll? allowed-mutating-tools)
       (or (nil? allow-server-tools?) (boolean? allow-server-tools?))
       (or (nil? max-turns) (pos-int? max-turns))))

(defn- valid-role-entry? [k v]
  (valid-role? [k v]))

(defn- valid-roles? [roles]
  (and (map? roles) (not (instance? clojure.lang.Sorted roles)) (every? valid-role? roles)))

(defn- intersect-roles
  "Compute effective child role permissions as the monotonic intersection of parent grants and child role."
  [parent-role child-role]
  (let [p-allow (when (some? (:allowed-tools parent-role)) (set (:allowed-tools parent-role)))
        c-allow (when (some? (:allowed-tools child-role)) (set (:allowed-tools child-role)))
        eff-allow (cond
                    (and p-allow c-allow) (vec (filter c-allow p-allow))
                    p-allow (vec p-allow)
                    c-allow (vec c-allow)
                    :else nil)
        limits (keep :max-turns [parent-role child-role])
        eff-deny (vec (distinct (concat (:denied-tools parent-role) (:denied-tools child-role))))
        p-ro? (true? (:read-only? parent-role))
        c-ro? (true? (:read-only? child-role))
        eff-ro? (or p-ro? c-ro?)
        p-mut (set (:allowed-mutating-tools parent-role))
        c-mut (set (:allowed-mutating-tools child-role))
        eff-mut (cond
                  (and p-ro? c-ro?) (vec (sort (filter c-mut p-mut)))
                  p-ro? (vec (sort p-mut))
                  c-ro? (vec (sort c-mut))
                  :else nil)
        eff-server? (and (not (false? (:allow-server-tools? parent-role)))
                         (not (false? (:allow-server-tools? child-role))))]
    (cond-> {:id (:id child-role)
             :system-prompt (:system-prompt child-role)
             :model-override (or (:model-override child-role) (:model-override parent-role))
             :allowed-tools eff-allow
             :denied-tools eff-deny
             :read-only? eff-ro?
             :allow-server-tools? eff-server?}
      (some? eff-mut) (assoc :allowed-mutating-tools eff-mut)
      (seq limits) (assoc :max-turns (apply min limits)))))

;; ---- In-JVM root budget & worker semaphore management ----

(defn- budget-config [context]
  (let [settings (settings-for context)]
    {:max-depth (long (or (:subagents/max-depth settings) 3))
     :max-descendants (long (or (:subagents/max-descendants settings) 16))
     :max-concurrent (long (or (:subagents/max-concurrent-workers settings) 4))
     :max-total-turns (long (or (:subagents/max-total-turns settings) 32))
     :deadline-ms (long (or (:subagents/deadline-ms settings) (* 10 60 1000)))}))

(defn- root-tree! [context store root-thread-id root-run-id budget-root-id]
  (let [k [store root-run-id]
        canonical-budget-id (or budget-root-id root-run-id)]
    (or (with-state (fn [st] (get-in @st [:trees k])))
        (let [sql ((:entrypoint-value context) :threads/sql)
              _ (when-not (first (sql store false #((:query %) "SELECT 1 FROM runs WHERE id = ?" root-run-id)))
                  (throw (ex-info "Unknown root run" {:reason :not-found})))
              {:keys [max-depth max-descendants max-concurrent max-total-turns deadline-ms]} (budget-config context)
              limit (int (max 1 max-concurrent))
              now-ms (System/currentTimeMillis)
              entry {:root-thread-id root-thread-id
                     :root-run-id root-run-id
                     :budget-root-id canonical-budget-id
                     :max-depth max-depth
                     :max-descendants max-descendants
                     :max-concurrent limit
                     :max-total-turns max-total-turns
                     :deadline-at (+ now-ms deadline-ms)
                     :permit-monitor (Object.)
                     :permits-used (atom 0)
                     :turns-used (AtomicInteger. 0)}]
          (with-state
            (fn [st]
              (get-in
                (swap! st update :trees
                       (fn [trees]
                         (if (contains? trees k)
                           trees
                           (assoc (into {}
                                        (remove (fn [[[t-store _] t]]
                                                  (or (<= (:deadline-at t) now-ms)
                                                      (and (= store t-store)
                                                           (= root-thread-id (:root-thread-id t))))))
                                        trees)
                                  k entry))))
                [:trees k])))))))

(defn- evict-tree! [store root-run-id]
  (try
    (with-state
      (fn [st]
        (swap! st update :trees dissoc [store root-run-id])))
    (catch clojure.lang.ExceptionInfo _ nil)))

(defn- invocation-root-run [context store inv-id]
  (let [sql ((:entrypoint-value context) :threads/sql)]
    (:parent_run_id
      (first (sql store false
               (fn [{:keys [query]}]
                 (query "WITH RECURSIVE ancestors(origin_thread_id,parent_run_id,depth) AS (
                           SELECT origin_thread_id,parent_run_id,depth FROM subagent_invocations WHERE id=?
                           UNION SELECT p.origin_thread_id,p.parent_run_id,p.depth FROM subagent_invocations p
                             JOIN ancestors a ON p.child_thread_id=a.origin_thread_id)
                         SELECT parent_run_id FROM ancestors ORDER BY depth LIMIT 1" inv-id)))))))

;; ---- SQL & event helpers ----

(defn- count-tree-descendants [{:keys [query]} root-run-id]
  (long (or (:n (first
                  (query "WITH RECURSIVE tree(id, child_thread_id) AS (
                            SELECT id, child_thread_id
                              FROM subagent_invocations
                             WHERE parent_run_id = ?
                            UNION
                            SELECT si.id, si.child_thread_id
                              FROM subagent_invocations si
                              JOIN tree t ON si.origin_thread_id = t.child_thread_id
                          )
                          SELECT count(*) AS n FROM tree"
                         root-run-id)))
            0)))

(def ^:private inv-cols
  "id, origin_thread_id, parent_run_id, assistant_message_id,
   tool_call_id, child_thread_id, initial_run_id, role, depth,
   status, result_json, created_at, finished_at")

(def ^:private si-cols
  "si.id, si.origin_thread_id, si.parent_run_id, si.assistant_message_id,
   si.tool_call_id, si.child_thread_id, si.initial_run_id, si.role, si.depth,
   si.status, si.result_json, si.created_at, si.finished_at")

(defn- row->invocation [{:keys [id origin_thread_id parent_run_id assistant_message_id tool_call_id
                                child_thread_id initial_run_id role depth status result_json
                                created_at finished_at]}]
  (cond-> {:invocation-id id
           :origin-thread-id origin_thread_id
           :parent-run-id parent_run_id
           :assistant-message-id assistant_message_id
           :tool-call-id tool_call_id
           :child-thread-id child_thread_id
           :run-id initial_run_id
           :depth depth
           :status status
           :created-at created_at}
    role (assoc :role role)
    result_json (assoc :result (try (read-json result_json) (catch Exception _ {:raw result_json})))
    finished_at (assoc :finished-at finished_at)))

(defn- find-spawn-invocation [{:keys [query]} origin-thread-id assistant-message-id tool-call-id]
  (first (query (str "SELECT " inv-cols "
                        FROM subagent_invocations
                       WHERE origin_thread_id = ? AND assistant_message_id = ? AND tool_call_id = ?")
                origin-thread-id assistant-message-id tool-call-id)))

(defn- get-invocation [context store inv-id]
  (flush-pending-finishes! store [inv-id])
  (let [sql ((:entrypoint-value context) :threads/sql)]
    (some-> (first (sql store false
                        (fn [{:keys [query]}]
                          (query (str "SELECT " inv-cols " FROM subagent_invocations WHERE id = ?")
                                 inv-id))))
            row->invocation)))

(defn- get-invocations [context store ids]
  (flush-pending-finishes! store ids)
  (let [sql ((:entrypoint-value context) :threads/sql)
        placeholders (str/join "," (repeat (count ids) "?"))
        rows (sql store false
                  (fn [{:keys [query]}]
                    (apply query
                           (str "SELECT " inv-cols " FROM subagent_invocations WHERE id IN (" placeholders ")")
                           ids)))
        by-id (into {} (map (fn [row] (let [inv (row->invocation row)] [(:invocation-id inv) inv]))) rows)]
    (mapv (fn [id]
            (or (get by-id id)
                (throw (ex-info (str "Unknown subagent invocation " id)
                                {:reason :not-found :tool-status "invalid_arguments"}))))
          ids)))

(defn- resolve-root-thread-id [context store thread-id]
  (let [sql ((:entrypoint-value context) :threads/sql)]
    (or (:root_id
          (first (sql store false
                      (fn [{:keys [query]}]
                        (query "WITH RECURSIVE anc(tid, depth) AS (
                                  SELECT ?, 0
                                  UNION ALL
                                  SELECT si.origin_thread_id, anc.depth + 1
                                    FROM subagent_invocations si JOIN anc ON si.child_thread_id = anc.tid
                                   WHERE anc.depth < 32
                                )
                                SELECT tid AS root_id FROM anc ORDER BY depth DESC LIMIT 1"
                               thread-id)))))
        thread-id)))

(defn- list-tree [context store root-tid & {:keys [direct-only-results?]}]
  (flush-pending-finishes! store)
  (let [sql ((:entrypoint-value context) :threads/sql)]
    (sql store false
         (fn [{:keys [query]}]
           (mapv (fn [row]
                   (let [inv (row->invocation row)]
                     (if (and direct-only-results? (not= root-tid (:origin-thread-id inv)))
                       (dissoc inv :result)
                       inv)))
                 (query (str "WITH RECURSIVE tree(tid) AS (
                                SELECT ?
                                UNION
                                SELECT si.child_thread_id
                                  FROM subagent_invocations si JOIN tree ON si.origin_thread_id = tree.tid
                              )
                              SELECT " si-cols "
                                FROM subagent_invocations si
                               WHERE si.origin_thread_id IN (SELECT tid FROM tree)
                               ORDER BY si.created_at ASC, si.id ASC")
                        root-tid))))))

(defn- list-graph [context store thread-id]
  (list-tree context store (resolve-root-thread-id context store thread-id)))

(defn- list-descendants [context store origin-thread-id]
  (list-tree context store origin-thread-id :direct-only-results? true))

;; ---- Workspace artifact helpers ----

(def ^:private ^"[Ljava.nio.file.LinkOption;" no-links-arr
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
(def ^:private ^"[Ljava.nio.file.OpenOption;" read-open-opts
  (into-array OpenOption [StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS]))

(def ^:private max-artifact-bytes (* 64 1024 1024))

(defn- read-bounded-regular-bytes! ^bytes [^Path p]
  (when (or (Files/isSymbolicLink p) (not (Files/isRegularFile p no-links-arr)))
    (throw (ex-info (str "Stored artifact is unavailable: " (.getFileName p)) {:tool-status "failed"})))
  (when (> (Files/size p) max-artifact-bytes)
    (throw (ex-info "Stored artifact exceeds the 64 MiB limit" {:tool-status "failed"})))
  (let [buf (byte-array (* 64 1024))
        out (ByteArrayOutputStream.)]
    (with-open [in (Files/newInputStream p read-open-opts)]
      (loop [total 0]
        (let [n (.read in buf)]
          (when (pos? n)
            (let [next-total (+ total n)]
              (when (> next-total max-artifact-bytes)
                (throw (ex-info "Stored artifact exceeds the 64 MiB limit" {:tool-status "failed"})))
              (.write out buf 0 n)
              (recur next-total))))))
    (.toByteArray out)))

(defn- artifact-logical-path
  "Return the normalized workspace-relative target path for `item`, preserving
  subdirectory segments from `:original-path` (falling back to `:path` or `:name`)."
  [item]
  (let [orig (:original-path item)
        norm-orig (when (and (string? orig) (not (str/blank? orig)))
                    (let [fwd (str/replace orig "\\" "/")]
                      (if (workspace/valid-rel-path? fwd)
                        (workspace/normalize-rel-path fwd)
                        (let [parts (remove str/blank? (str/split fwd #"/"))
                              leaf (last parts)]
                          (when (and leaf (workspace/valid-rel-path? leaf))
                            (workspace/normalize-rel-path leaf))))))
        norm-path (when (and (string? (:path item)) (workspace/valid-rel-path? (:path item)))
                    (workspace/normalize-rel-path (:path item)))]
    (or norm-orig norm-path (:name item))))

(defn- artifact-logical-name [item]
  (let [p (artifact-logical-path item)]
    (if (and (string? p) (workspace/valid-rel-path? p))
      (workspace/display-name-of p)
      (or p (:name item)))))

(defn- read-doc-bytes [context store doc]
  (let [uuid (:uuid doc)
        valid-uuid? (and (string? uuid) (boolean (parse-uuid uuid)))
        ref (cond-> {}
              valid-uuid? (assoc :uuid uuid)
              (string? (:path doc)) (assoc :path (:path doc)))]
    (when (empty? ref)
      (throw (ex-info "Cannot locate stored artifact for handoff" {:tool-status "failed"})))
    (let [opened ((:open-content (lookup :harness/attachments)) context store ref)
          ^Path file (.toPath ^File (:file opened))
          stream-current? (:stream-current? opened)
          bs (read-bounded-regular-bytes! file)]
      (when (and stream-current? (not (stream-current?)))
        (throw (ex-info "Stored artifact changed during handoff read" {:tool-status "failed" :reason :conflict})))
      (cond-> {:name (or (:name doc) (:name opened))
               :uuid (or uuid (:uuid opened))
               :path (or (:path doc) (:path opened))
               :content-type (or (:content-type doc) (:content-type opened))
               :byte-size (or (:byte-size doc) (:byte-size opened))
               :bytes bs}
        (:original-path doc) (assoc :original-path (:original-path doc))
        (:sha256 doc) (assoc :sha256 (:sha256 doc))))))

(defn- attachments-from-history [context store child-thread-id history]
  (let [sql ((:entrypoint-value context) :threads/sql)
        raw-docs (vec
                   (for [{:keys [attachments message]} history
                         :when (= "tool" (:role message))
                         doc attachments
                         :when (and (:uuid doc) (:name doc)
                                    (or (nil? (:storage-thread doc))
                                        (= child-thread-id (:storage-thread doc))))]
                     doc))
        need-meta-uuids (vec (distinct (keep #(when (nil? (:original-path %)) (:uuid %)) raw-docs)))
        meta-by-uuid (if (and (seq need-meta-uuids) store)
                       (let [placeholders (str/join "," (repeat (count need-meta-uuids) "?"))]
                         (sql store false
                              (fn [{:keys [query]}]
                                (into {}
                                      (map (juxt :uuid identity))
                                      (apply query
                                             (str "SELECT uuid, rel_path, original_path, content_type, size_bytes, sha256
                                                     FROM workspace_files WHERE uuid IN (" placeholders ")")
                                             need-meta-uuids)))))
                       {})]
    (mapv (fn [doc]
            (let [m (get meta-by-uuid (:uuid doc))]
              (cond-> (select-keys doc [:uuid :name :path :original-path :content-type :byte-size :sha256 :storage-thread])
                (and m (nil? (:original-path doc)) (:original_path m))
                (assoc :original-path (:original_path m))
                (and m (nil? (:path doc)) (:rel_path m))
                (assoc :path (:rel_path m))
                (and m (nil? (:content-type doc)) (:content_type m))
                (assoc :content-type (:content_type m))
                (and m (nil? (:byte-size doc)) (some? (:size_bytes m)))
                (assoc :byte-size (:size_bytes m))
                (and m (nil? (:sha256 doc)) (:sha256 m))
                (assoc :sha256 (:sha256 m)))))
          raw-docs)))

(defn- child-thread-attachments [context store child-thread-id]
  (let [ep (:entrypoint-value context)
        thread ((ep :threads/open) store child-thread-id)
        history ((ep :threads/history) store thread)]
    (attachments-from-history context store child-thread-id history)))

(defn- dedupe-latest-artifacts
  "Keep only the latest artifact per logical workspace path while preserving final order."
  [artifacts]
  (let [v (vec artifacts)
        key-fn (fn [item]
                 (when-let [^String p (artifact-logical-path item)]
                   (.toLowerCase p Locale/ROOT)))
        last-idx (reduce-kv (fn [m idx item] (assoc m (key-fn item) idx)) {} v)]
    (vec (keep-indexed (fn [idx item] (when (= idx (get last-idx (key-fn item))) item)) v))))

(defn- artifact-in-place? [item]
  (let [logical-path (artifact-logical-path item)
        workspace-doc? (boolean (and (:uuid item) (string? (:path item))))
        item-path (when (string? (:path item))
                    (if (workspace/valid-rel-path? (:path item))
                      (workspace/normalize-rel-path (:path item))
                      (:path item)))]
    (boolean (and workspace-doc?
                  (string? logical-path)
                  (string? item-path)
                  (= (.toLowerCase ^String logical-path Locale/ROOT)
                     (.toLowerCase ^String item-path Locale/ROOT))))))

(defn- prepare-promoted-artifacts
  "Prepare child-produced artifacts for parent promotion without duplicating global workspace files
  and WITHOUT destructively deleting superseded child files before the replacement import commits.
  - If an artifact already lives in the global workspace under its logical path, attach it via
    `:existing-attachments`.
  - If a repair/edit cycle produced a collision-suffixed file (e.g. `reports/Report-2.docx`
    whose `:original-path` is `reports/Report.docx`), preserve the normalized logical path
    in `:attachment-paths` with `:overwrite? true` and defer deletion of the superseded UUID
    until after `with-import!` + `save!` succeed (via `:superseded-uuid` / `:superseded-uuids`).
    When the caller supplies metadata-only items (from `:list-child-artifacts` without `:bytes`),
    emits `:source-ref` so promotion streams one file at a time without buffering the batch in RAM."
  [context store artifacts]
  (let [deduped (dedupe-latest-artifacts artifacts)]
    (reduce
      (fn [acc item]
        (let [logical-path (artifact-logical-path item)
              logical-name (artifact-logical-name item)
              workspace-doc? (boolean (and (:uuid item) (string? (:path item))))]
          (if (artifact-in-place? item)
            (-> acc
                (update :logical-names conj logical-path)
                (update :existing-attachments conj
                        (select-keys item [:uuid :name :path :content-type :byte-size :sha256 :original-path])))
            (let [copy-entry (cond
                               (bytes? (:bytes item))
                               (cond-> {:path logical-path
                                        :name logical-name
                                        :bytes (:bytes item)}
                                 workspace-doc? (assoc :overwrite? true
                                                       :superseded-uuid (:uuid item)))

                               workspace-doc?
                               {:path logical-path
                                :name logical-name
                                :content-type (:content-type item)
                                :source-ref {:uuid (:uuid item) :path (:path item)}
                                :overwrite? true
                                :superseded-uuid (:uuid item)}

                               :else
                               {:path logical-path
                                :name logical-name
                                :bytes (when (and context store)
                                         (:bytes (read-doc-bytes context store item)))})]
              (cond-> (-> acc
                          (update :logical-names conj logical-path)
                          (update :attachment-paths conj copy-entry))
                workspace-doc? (update :superseded-uuids conj (:uuid item)))))))
      {:logical-names [] :existing-attachments [] :attachment-paths [] :superseded-uuids []}
      deduped)))

(defn- list-child-artifacts
  "Metadata-only query for tool-produced attachments from `child-thread-id`, deduplicated to latest
  per logical workspace path. Does NOT read bytes or hydrate remote objects."
  ([context store child-thread-id]
   (list-child-artifacts context store child-thread-id (constantly true)))
  ([context store child-thread-id pred]
   (->> (child-thread-attachments context store child-thread-id)
        (filter pred)
        dedupe-latest-artifacts
        (mapv #(assoc % :in-place? (artifact-in-place? %))))))

(defn- read-child-artifacts
  "Read tool-produced attachments (including `:bytes`) from `child-thread-id`,
  deduplicating to latest per path. Preserves the byte-bearing supervisor contract."
  ([context store child-thread-id]
   (read-child-artifacts context store child-thread-id (constantly true)))
  ([context store child-thread-id pred]
   (let [docs (->> (child-thread-attachments context store child-thread-id)
                   (filter pred)
                   dedupe-latest-artifacts)]
     (mapv #(read-doc-bytes context store %) docs))))

(defn- last-assistant-text-from-history [history]
  (some #(when (= "assistant" (get-in % [:message :role]))
           (get-in % [:message :content]))
        (rseq (vec history))))

(defn- prepare-child-completion-projection
  "Read child thread history ONCE outside BEGIN IMMEDIATE to derive both summary and
  artifact list, returning `{:head h :summary s :attachments [...]}`.
  When passed a thread map (e.g. the executor's `@cur-thread`), uses its exact `:head`
  directly instead of reopening the latest head."
  [context store child-thread-or-id]
  (let [ep (:entrypoint-value context)
        thread (if (and (map? child-thread-or-id) (contains? child-thread-or-id :id))
                 child-thread-or-id
                 ((ep :threads/open) store child-thread-or-id))
        child-thread-id (:id thread)
        history ((ep :threads/history) store thread)
        summary (last-assistant-text-from-history history)
        created-docs (try (dedupe-latest-artifacts
                            (attachments-from-history context store child-thread-id history))
                          (catch Throwable _ nil))]
    {:head (:head thread)
     :summary summary
     :attachments (when (seq created-docs)
                    (mapv #(select-keys % [:uuid :name]) created-docs))}))

(defn- update-invocation-status-in-tx! [context {:keys [query execute!] :as tx} inv-id run-id status result-map]
  (let [terminal? (contains? terminal-statuses status)
        ts (now)
        res-str (when result-map (write-json result-map))]
    (when-let [row (first (query "SELECT origin_thread_id, child_thread_id, initial_run_id, status
                                    FROM subagent_invocations WHERE id = ? AND initial_run_id = ?" inv-id run-id))]
      ;; Never overwrite terminal status (e.g. cancelled) with completed/running.
      ;; If a cancelled/stopped invocation is asked to transition to "completed",
      ;; return :invocation-cancelled so update-run-status! rolls back run completion.
      (cond
        (and (= "completed" status) (#{"cancelled" "stopped"} (:status row)))
        :invocation-cancelled

        (contains? terminal-statuses (:status row))
        :already-terminal

        :else
        (do
          (execute! "UPDATE subagent_invocations
                        SET status = ?, result_json = coalesce(?, result_json),
                            finished_at = CASE WHEN ? THEN ? ELSE finished_at END
                      WHERE id = ?"
                    status res-str (if terminal? 1 0) ts inv-id)
          (record-event-in-tx! context tx
                               {:scope "subagent"
                                :thread-id (:origin_thread_id row)
                                :run-id (:initial_run_id row)
                                :type (str "subagent." status)
                                :payload (cond-> {:invocation-id inv-id
                                                  :origin-thread-id (:origin_thread_id row)
                                                  :child-thread-id (:child_thread_id row)
                                                  :run-id (:initial_run_id row)
                                                  :status status}
                                           result-map (assoc :result result-map))})
          :updated)))))

(defn- update-invocation-status! [context store inv-id run-id status result-map]
  (let [sql ((:entrypoint-value context) :threads/sql)]
    (sql store true #(update-invocation-status-in-tx! context % inv-id run-id status result-map))))

;; ---- Child worker execution with monitor-backed permits and wakeup signals ----

(defn- register-waiter! [run-id ^Object monitor]
  (try
    (with-state (fn [st] (swap! st assoc-in [:waiters run-id] monitor)))
    (catch clojure.lang.ExceptionInfo _ nil)))

(defn- unregister-waiter! [run-id ^Object monitor]
  (try
    (with-state (fn [st]
                  (swap! st update :waiters
                         (fn [m] (if (identical? monitor (get m run-id)) (dissoc m run-id) m)))))
    (catch clojure.lang.ExceptionInfo _ nil)))

(defn- wake-waiters! [run-ids]
  (when (seq run-ids)
    (try
      (let [monitors (with-state (fn [st]
                                   (let [w (:waiters @st)]
                                     (vec (distinct (keep #(get w %) run-ids))))))]
        (doseq [^Object mon monitors]
          (locking mon
            (.notifyAll mon))))
      (catch clojure.lang.ExceptionInfo _ nil))))

(defn- try-acquire-permit! [tree]
  (let [limit (long (:max-concurrent tree))
        ^Object mon (:permit-monitor tree)
        used (:permits-used tree)]
    (locking mon
      (if (< @used limit)
        (do (swap! used inc) true)
        false))))

(defn- release-permit! [tree]
  (let [^Object mon (:permit-monitor tree)
        used (:permits-used tree)]
    (locking mon
      (swap! used #(max 0 (dec %)))
      (.notifyAll mon))))

(defn- acquire-worker! [sql store tree run-id]
  (let [^Object mon (:permit-monitor tree)
        limit (long (:max-concurrent tree))
        used (:permits-used tree)
        deadline (long (:deadline-at tree))
        check-live! (fn []
                      (let [status (:status (first (sql store false
                                                        #((:query %) "SELECT status FROM runs WHERE id = ?" run-id))))]
                        (when-not (#{"queued" "running"} status)
                          (throw (ex-info "Subagent stopped while waiting for a worker"
                                          {:reason :stopped :run-fatal? true})))
                        (when (>= (System/currentTimeMillis) deadline)
                          (throw (ex-info "Subagent tree deadline exceeded"
                                          {:reason :budget-exceeded :run-fatal? true})))))]
    (register-waiter! run-id mon)
    (try
      (loop [poll-ms 200]
        (check-live!)
        (let [remaining (- deadline (System/currentTimeMillis))
              wait-ms (long (min poll-ms (max 1 remaining)))
              acquired? (locking mon
                          (if (< @used limit)
                            (do (swap! used inc) true)
                            (do
                              (try
                                (.wait mon wait-ms)
                                (catch InterruptedException e
                                  (.interrupt (Thread/currentThread))
                                  (throw (ex-info "Subagent worker interrupted while waiting for permit"
                                                  {:reason :stopped :run-fatal? true} e))))
                              (if (< @used limit)
                                (do (swap! used inc) true)
                                false))))]
          (if acquired?
            (try
              (check-live!)
              true
              (catch Throwable t
                (release-permit! tree)
                (throw t)))
            (recur (long (min 1000 (* 2 poll-ms)))))))
      (finally
        (unregister-waiter! run-id mon)))))

(defn- non-retryable-persistence-error? [^Throwable t]
  (let [msg (or (ex-message t) "")
        reason (:reason (ex-data t))]
    (boolean
      (or (instance? InterruptedException t)
          (.isInterrupted (Thread/currentThread))
          (#{:resource-closed :resource-unavailable} reason)
          (str/includes? msg "SQLITE_CANTOPEN")
          (str/includes? msg "no such table")))))

(defn- record-pending-finish! [context store inv-id attempt-fn]
  (when (and store inv-id attempt-fn)
    (try
      (let [after-commit! (when context (optional-entrypoint context :threads/after-commit!))]
        (with-state
          (fn [cell]
            (let [k [store inv-id]
                  entry {:store store :inv-id inv-id :attempt-fn attempt-fn :after-commit! after-commit!}]
              (swap! cell assoc-in [:pending-finishes k] entry)))))
      (catch clojure.lang.ExceptionInfo _ nil))))

(defn- flush-pending-finishes!
  "Retry any terminal subagent transitions whose background persistence retries exhausted,
  so live owners never strand terminal invocations. Defers entry removal to :after-commit!
  when flushed inside an enclosing SQLite write transaction."
  ([store] (flush-pending-finishes! store nil))
  ([store inv-ids]
   (let [id-set (when (seq inv-ids) (set inv-ids))
         entries (try
                   (with-state
                     (fn [cell]
                       (let [pf (:pending-finishes @cell)]
                         (when (seq pf)
                           (filterv (fn [[[_ id] entry]]
                                      (and (= store (:store entry))
                                           (or (nil? id-set) (contains? id-set id))))
                                    pf)))))
                   (catch clojure.lang.ExceptionInfo _ nil))]
     (when (seq entries)
       (doseq [[k {:keys [attempt-fn after-commit!] :as entry}] entries]
         (let [outcome (try
                         (if (attempt-fn) :committed :keep)
                         (catch Throwable t
                           (when (instance? VirtualMachineError t) (throw t))
                           (if (non-retryable-persistence-error? t) :fatal :keep)))]
           (when (#{:committed :fatal} outcome)
             (let [remove-entry!
                   (fn []
                     (try
                       (with-state
                         (fn [cell]
                           (swap! cell
                                  (fn [st]
                                    (if (identical? entry (get-in st [:pending-finishes k]))
                                      (update st :pending-finishes dissoc k)
                                      st)))))
                       (catch clojure.lang.ExceptionInfo _ nil)))]
               (if (and (= :committed outcome) after-commit!)
                 (after-commit! store remove-entry!)
                 (remove-entry!))))))))))

(defn- persist-with-retry!
  "Execute `attempt-fn` synchronously; if a transient error occurs, schedule bounded
  exponential-backoff retries on the subagent retry scheduler so terminal child
  status transitions are not stranded. Checks interruption before each attempt,
  stops immediately on teardown/interrupt/missing-schema errors, advances the attempt
  counter when falling back inline after scheduler rejection, and invokes `on-exhausted!`
  if the retry budget is exhausted."
  ([label max-retries attempt-fn]
   (persist-with-retry! label max-retries attempt-fn nil))
  ([label max-retries attempt-fn on-exhausted!]
   (letfn [(log-err! [detail]
             (binding [*out* *err*]
               (println (str "Subagent " label " " detail))))
           (sleep-and-recur [next-attempt delay-ms]
             (if (.isInterrupted (Thread/currentThread))
               false
               (try
                 (Thread/sleep (long delay-ms))
                 (run-attempt next-attempt true)
                 (catch InterruptedException _
                   (.interrupt (Thread/currentThread))
                   false))))
           (run-attempt [attempt inline?]
             (if (.isInterrupted (Thread/currentThread))
               false
               (let [outcome (try
                               (if (attempt-fn) :done :retry)
                               (catch Throwable t
                                 (when (instance? VirtualMachineError t) (throw t))
                                 (if (non-retryable-persistence-error? t)
                                   (do
                                     (when (instance? InterruptedException t)
                                       (.interrupt (Thread/currentThread)))
                                     :fatal)
                                   (do
                                     (log-err! (str "persistence error (attempt "
                                                    (inc attempt) "/" (inc max-retries) "): "
                                                    (.getName (class t)) ": " (ex-message t)))
                                     :retry))))]
                 (cond
                   (= :done outcome) true
                   (= :fatal outcome) false
                   (>= attempt max-retries)
                   (do
                     (log-err! (str "persistence exhausted after " (inc attempt) " attempts"))
                     (when on-exhausted!
                       (try (on-exhausted!) (catch Throwable _ nil)))
                     false)
                   inline?
                   (sleep-and-recur (inc attempt) (min 500 (* 50 (bit-shift-left 1 attempt))))
                   :else
                   (let [delay-ms (long (min 4000 (* 200 (bit-shift-left 1 attempt))))
                         scheduled? (try
                                      ((:schedule-once-leased! retry-sched-res)
                                       delay-ms
                                       #(run-attempt (inc attempt) false))
                                      true
                                      (catch Throwable sched-err
                                        (when (instance? VirtualMachineError sched-err) (throw sched-err))
                                        (log-err! (str "retry scheduler rejected: " (ex-message sched-err)))
                                        false))]
                     (if scheduled?
                       false
                       (sleep-and-recur (inc attempt) (min 500 (* 50 (bit-shift-left 1 attempt))))))))))]
     (run-attempt 0 false))))

(defn- finalize-invocation-status!
  [context store inv-id run-id inv-status payload finished?]
  (let [ok? (some? (update-invocation-status! context store inv-id run-id inv-status payload))]
    (when ok?
      (run-after-commit! context store #(reset! finished? true)))
    ok?))

(defn- dispatch-child-run! [context store inv-id child-thread run eff-role tree depth]
  (let [sql ((:entrypoint-value context) :threads/sql)
        runs (lookup :harness/runs)
        max-turns (:max-turns eff-role)
        before-llm-turn!
        (fn []
          (when (> (System/currentTimeMillis) (:deadline-at tree))
            (throw (ex-info "Subagent tree deadline exceeded" {:reason :budget-exceeded})))
          (let [^AtomicInteger counter (:turns-used tree)
                limit (long (:max-total-turns tree))]
            (loop []
              (let [cur (.get counter)]
                (when (>= cur limit)
                  (throw (ex-info "Subagent root turn budget exceeded" {:reason :budget-exceeded})))
                (when-not (.compareAndSet counter cur (inc cur))
                  (recur))))))]
    (try
      ((:submit-leased! executor-res)
       (bound-fn []
                 (let [held? (atom false)
                       finished? (atom false)
                       finish-called? (atom false)
                       acquire! (fn []
                                  (when-not @held?
                                    (try
                                      (acquire-worker! sql store tree (:id run))
                                      (reset! held? true)
                                      (catch Throwable t (wrap-permit-error! t)))))
                       release! (fn []
                                  (when (compare-and-set! held? true false)
                                    (release-permit! tree)))
                       prepared-ref (atom nil)
                       build-terminal-outcome
                       (fn [status result error error-map prepared tx-query]
                         (if (= "completed" status)
                           ;; Prefer @prepared-ref so a refreshed projection on head-change retry
                           ;; wins over a stale map captured by the initial persist-terminal! closure.
                           (let [eff-prepared (or @prepared-ref prepared)
                                 head-ok? (and (map? eff-prepared)
                                               (or (nil? tx-query)
                                                   (= (:head eff-prepared)
                                                      (:head (first (tx-query "SELECT head FROM threads WHERE id = ?" (:id child-thread)))))))]
                             (if (and tx-query (not head-ok?))
                               ;; NEVER call the replaceable history service inside BEGIN IMMEDIATE;
                               ;; roll back cleanly so execute-run! re-prepares outside the writer.
                               :cordis.runs/reprepare
                               (let [{:keys [summary attachments]}
                                     (if head-ok?
                                       eff-prepared
                                       (try (prepare-child-completion-projection context store (:id child-thread))
                                            (catch Throwable _ nil)))]
                                 ["completed"
                                  (cond-> {:summary summary
                                           :child-thread-id (:id child-thread)
                                           :run-id (or (get-in result [:run :id]) (:id run))}
                                    (seq attachments)
                                    (assoc :attachments attachments))])))
                           (let [data (when error (ex-data error))
                                 stopped? (or (= "stopped" status) (= :stopped (:reason data)))
                                 inv-status (if stopped? "cancelled" "failed")]
                             [inv-status
                              {:error (or (error-message error)
                                          (:message error-map)
                                          (if stopped? "Subagent stopped" "Subagent failed"))
                               :reason (if stopped?
                                         "stopped"
                                         (or (reason->str (:reason data))
                                             (reason->str (:reason error-map))))}])))
                       on-terminal-with-prepared-in-tx!
                       (fn [{:keys [query after-commit!] :as tx} status error-map prepared]
                         (when-not @finished?
                           (let [outcome (build-terminal-outcome status nil nil error-map prepared query)]
                             (if (= :cordis.runs/reprepare outcome)
                               :cordis.runs/reprepare
                               (let [[inv-status payload] outcome
                                     inv-res (update-invocation-status-in-tx!
                                               context tx inv-id (:id run) inv-status payload)]
                                 (if (= :invocation-cancelled inv-res)
                                   :cordis.runs/invocation-cancelled
                                   (when (some? inv-res)
                                     (if after-commit!
                                       (after-commit! #(reset! finished? true))
                                       (reset! finished? true)))))))))
                       finish! (fn [{:keys [status result error error-map prepared persist-terminal! persist-stopped!]}]
                                 (reset! finish-called? true)
                                 (when (map? prepared) (reset! prepared-ref prepared))
                                 (try (release!) (catch Throwable _))
                                 (when-not @finished?
                                   (let [persist-fn
                                         (fn []
                                           (if @finished?
                                             true
                                             (do
                                               ;; Ensure projection is prepared OUTSIDE BEGIN IMMEDIATE before retry.
                                               (when (and (= "completed" status) (not (map? @prepared-ref)))
                                                 (when-let [p (try (prepare-child-completion-projection context store (:id child-thread))
                                                                   (catch Throwable _ nil))]
                                                   (reset! prepared-ref p)))
                                               ;; Retry the WHOLE guarded run+invocation persistence op when provided,
                                               ;; resolving lost-cancel races against BOTH durable rows atomically.
                                               (let [run-res (when persist-terminal!
                                                               (try
                                                                 (persist-terminal!)
                                                                 (catch clojure.lang.ExceptionInfo pe
                                                                   (let [d (ex-data pe)]
                                                                     (cond
                                                                       (:reprepare? d)
                                                                       (do
                                                                         (when-let [p (try (prepare-child-completion-projection context store (:id child-thread))
                                                                                           (catch Throwable _ nil))]
                                                                           (reset! prepared-ref p))
                                                                         (persist-terminal!))

                                                                       (= :stopped (:reason d))
                                                                       {:updated? false :status "cancelling"}

                                                                       :else
                                                                       (throw pe))))))]
                                                 (if @finished?
                                                   true
                                                   (let [durable-run-status (or (:status run-res) status)
                                                         [done? eff-status]
                                                         (if (and (= "cancelling" durable-run-status) persist-stopped!)
                                                           ;; Cancellation beat completion: atomically finalize BOTH run -> stopped
                                                           ;; and invocation -> cancelled in one guarded write transaction.
                                                           (let [stop-res (persist-stopped!)
                                                                 st2 (or (:status stop-res) "stopped")]
                                                             [@finished? (if (contains? terminal-statuses st2) st2 "stopped")])
                                                           [false (if (contains? terminal-statuses durable-run-status)
                                                                    durable-run-status
                                                                    status)])]
                                                     (if done?
                                                       true
                                                       (let [[inv-status payload]
                                                             (build-terminal-outcome eff-status result error error-map @prepared-ref nil)]
                                                         (finalize-invocation-status!
                                                           context store inv-id (:id run) inv-status payload finished?)))))))))]
                                     (persist-with-retry!
                                       (str "finish " inv-id) 5 persist-fn
                                       #(record-pending-finish! context store inv-id persist-fn)))))]
                   (try
                     (let [fresh (get-invocation context store inv-id)]
                       (if (or (nil? fresh) (#{"cancelled" "stopped"} (:status fresh)))
                         (when-not @finished?
                           (let [cancel-fn
                                 (fn []
                                   (or @finished?
                                       (finalize-invocation-status!
                                         context store inv-id (:id run) "cancelled"
                                         {:summary nil :error "Cancelled before start"} finished?)))]
                             (persist-with-retry!
                               (str "pre-start-cancel " inv-id) 5 cancel-fn
                               #(record-pending-finish! context store inv-id cancel-fn))))
                         ((:execute-run! runs) context store run child-thread
                          {:role eff-role :deadline-at (:deadline-at tree)
                           :before-start! (fn [] (acquire!)
                                            (update-invocation-status! context store inv-id (:id run) "running" nil))
                           :max-turns max-turns
                           :before-llm-turn! before-llm-turn!
                           :prepare-terminal (fn [t]
                                               (let [p (prepare-child-completion-projection context store t)]
                                                 (reset! prepared-ref p)
                                                 p))
                           :before-terminal-events! release!
                           :on-terminal-with-prepared-in-tx! on-terminal-with-prepared-in-tx!
                           :on-finish! finish!
                           :caller-owns-terminal-retry? true
                           :subagent-meta {:root-run-id (:root-run-id tree)
                                           :budget-root-id (or (:budget-root-id tree) (:root-run-id tree))
                                           :root-thread-id (:root-thread-id tree)
                                           :depth depth
                                           :role eff-role
                                           :release-permit! release!
                                           :acquire-permit! acquire!}})))
                     (catch Throwable e
                       (when (and (not @finished?) (not @finish-called?))
                         (finish! {:status "failed" :error e}))
                       (when (instance? VirtualMachineError e)
                         (throw e)))
                     (finally
                       (try (release!) (catch Throwable _)))))))
      (catch Throwable e
        (when-not (instance? VirtualMachineError e)
          (let [msg (error-message e)
                err-map {:reason "submit-failed" :message msg}
                submit-fail-fn
                (fn []
                  (sql store true
                       (fn [{:keys [query execute!] :as tx}]
                         (let [ts (now)
                               updated (execute! "UPDATE runs SET status='failed', error_json=?, updated_at=?, finished_at=?
                                                   WHERE id=? AND status='queued'"
                                                 (write-json err-map) ts ts (:id run))]
                           (if (pos? updated)
                             (do
                               (record-event-in-tx! context tx
                                                    {:scope "run"
                                                     :thread-id (:id child-thread)
                                                     :run-id (:id run)
                                                     :type "run.failed"
                                                     :payload {:run-id (:id run) :thread-id (:id child-thread)
                                                               :status "failed" :error err-map}})
                               (update-invocation-status-in-tx!
                                 context tx inv-id (:id run) "failed"
                                 {:error msg :reason "submit-failed"}))
                             ;; Lost race (e.g. queued foreign cancel already transitioned run to stopped):
                             ;; inspect durable run status instead of overwriting with failed.
                             (let [durable-st (:status (first (query "SELECT status FROM runs WHERE id = ?" (:id run))))]
                               (when (#{"stopped" "cancelled"} durable-st)
                                 (update-invocation-status-in-tx!
                                   context tx inv-id (:id run) "cancelled"
                                   {:reason "stopped" :error "Subagent stopped"}))))
                           true))))]
            (persist-with-retry!
              (str "submit-failed " inv-id) 5 submit-fail-fn
              #(record-pending-finish! context store inv-id submit-fail-fn))))
        (throw e)))))

;; ---- Core supervisor operations ----

(defn- narrow-attachments [context store attachment-refs]
  (when (seq attachment-refs)
    (let [visible (merge (:chat/documents context) (some-> (:chat/tool-files context) deref))
          by-path (into {} (keep (fn [[_ d]]
                                   (when-let [p (or (:path d) (:rel-path d))]
                                     [p d])))
                        visible)
          resolve-fn (:resolve-file (lookup :harness/attachments))]
      (mapv (fn [ref]
              (or (get visible ref)
                  (get by-path ref)
                  (when-let [doc (try (resolve-fn context store ref)
                                      (catch clojure.lang.ExceptionInfo _ nil))]
                    (select-keys doc [:uuid :name :path :content-type :byte-size :sha256 :original-path]))
                  (throw (ex-info (str "Attachment " ref " was not found in the workspace or parent turn")
                                  {:reason :invalid-arguments :tool-status "invalid_arguments"}))))
            (distinct attachment-refs)))))

(defn- check-spawn-preconditions! [{:keys [query] :as tx} parent-run-id child-depth tree]
  (let [parent-row (first (query "SELECT status FROM runs WHERE id=? AND NOT EXISTS
                                  (SELECT 1 FROM subagent_invocations WHERE initial_run_id=runs.id
                                    AND status='cancelled')" parent-run-id))]
    (when-not (#{"queued" "running"} (:status parent-row))
      (throw (ex-info "Cannot spawn subagent because parent run is stopping or finished"
                      {:reason :stopped :tool-status "cancelled"})))
    (when (> child-depth (:max-depth tree))
      (throw (ex-info (str "Subagent depth limit exceeded (max " (:max-depth tree) ")")
                      {:reason :budget-exceeded :tool-status "failed"})))
    (when (> (System/currentTimeMillis) (:deadline-at tree))
      (throw (ex-info "Subagent tree deadline exceeded"
                      {:reason :budget-exceeded :tool-status "failed"})))
    (when (>= (count-tree-descendants tx (:root-run-id tree)) (:max-descendants tree))
      (throw (ex-info (str "Subagent descendant budget exceeded (max " (:max-descendants tree) ")")
                      {:reason :budget-exceeded :tool-status "failed"})))))

(defn- spawn!
  "Transactionally spawn a durable subagent invocation keyed by
  `(origin_thread_id, assistant_message_id, tool_call_id)`."
  [call-site {:keys [task role attachments max-turns model-override seed-artifacts]}]
  (when-not (and (string? task) (not (str/blank? task)))
    (throw (ex-info "Provide a non-empty task for spawn_subagent"
                    {:reason :invalid-arguments :tool-status "invalid_arguments"})))
  (let [{:keys [context store origin-thread-id parent-run-id assistant-message-id tool-call-id
                depth root-thread-id root-run-id budget-root-id]
         parent-role :role} call-site
        ep (:entrypoint-value context)
        sql (ep :threads/sql)
        append-in-tx! (ep :threads/append-in-tx!)
        runs (lookup :harness/runs)
        roles (lookup :subagent/roles)
        role-spec (when (and (string? role) (not (str/blank? role)))
                    (or (get roles role)
                        (throw (ex-info (str "Unknown subagent role: " role
                                             ". Available roles: " (str/join ", " (sort (keys roles))))
                                        {:reason :invalid-arguments :tool-status "invalid_arguments"}))))
        eff-role (cond-> (intersect-roles parent-role role-spec)
                   (and (string? model-override) (not (str/blank? model-override)))
                   (assoc :model-override model-override)
                   (pos-int? max-turns)
                   (update :max-turns #(if % (min % (long max-turns)) (long max-turns))))
        cur-depth (long (or depth 0))
        child-depth (inc cur-depth)
        root-id (or root-thread-id (resolve-root-thread-id context store origin-thread-id))
        effective-root-run-id (or root-run-id parent-run-id)
        effective-budget-id (or budget-root-id (:chat/budget-root-id context) effective-root-run-id)
        tree (root-tree! context store root-id effective-root-run-id effective-budget-id)
        title (let [prefix (if role (str "[" role "] ") "[subagent] ")
                    snippet (str/trim (str/replace task #"\s+" " "))]
                (str prefix (if (> (count snippet) 64) (str (subs snippet 0 61) "...") snippet)))
        inv-id (str (UUID/randomUUID))
        child-run-id (str (UUID/randomUUID))
        oid ((:owner-id runs))
        ts (now)]
    ;; 0. Fast-path read-only idempotency check BEFORE resolving attachments or acquiring write lock.
    (if-let [existing (sql store false #(find-spawn-invocation % origin-thread-id assistant-message-id tool-call-id))]
      (assoc (row->invocation existing) :duplicate true)
      (let [narrowed-docs (narrow-attachments context store attachments)
            with-import! (optional-entrypoint context :documents/with-import!)
            existing-seeds (vec (filter #(and (:uuid %) (string? (:path %))) seed-artifacts))
            raw-seeds (vec (remove #(and (:uuid %) (string? (:path %))) seed-artifacts))
            copy-sources (mapv #(select-keys % [:name :bytes]) raw-seeds)
            _ (when (and (seq copy-sources) (nil? with-import!))
                (throw (ex-info "Document import is unavailable to copy attachments into subagent"
                                {:reason :unavailable :tool-status "failed"})))
            ;; Pre-check budgets & parent status read-only before doing disk I/O in with-import!
            _ (when (seq copy-sources)
                (sql store false #(check-spawn-preconditions! % parent-run-id child-depth tree)))
            commit-spawn!
            (fn [imported-docs]
              (let [new-in-tx! (optional-entrypoint context :threads/new-in-tx!)]
                (sql store true
                     (fn [{:keys [execute!] :as tx}]
                       ;; 1. Idempotent spawn identity check BEFORE budget/cancel checks.
                       (if-let [existing (find-spawn-invocation tx origin-thread-id assistant-message-id tool-call-id)]
                         [(assoc (row->invocation existing) :duplicate true) nil]
                         ;; 2. Authoritative parent status & shared root budget checks inside SQLite writer.
                         (do
                           (check-spawn-preconditions! tx parent-run-id child-depth tree)
                           (let [child-row (if new-in-tx!
                                             (new-in-tx! tx title {:kind "subagent" :visibility "subagent"})
                                             ((ep :threads/new!) store title {:kind "subagent" :visibility "subagent"}))
                                 grant-docs (vec (concat
                                                   narrowed-docs
                                                   (map #(select-keys % [:uuid :name :path :content-type :byte-size :sha256 :original-path])
                                                        existing-seeds)))
                                 grants-map (when (seq grant-docs) {:documents grant-docs})
                                 msg (cond-> {:role "user" :content task}
                                       grants-map (assoc :scope {:subagent-grants grants-map}))
                                 child-thread (append-in-tx! tx child-row
                                                             [(cond-> {:message msg}
                                                                (seq imported-docs) (assoc :attachments imported-docs))])]
                             ((:record-owner! runs) tx oid)
                             (execute! "INSERT INTO runs(id, thread_id, kind, status, expected_head, owner_id,
                                                         created_at, updated_at)
                                        VALUES (?, ?, 'subagent', 'queued', NULL, ?, ?, ?)"
                                       child-run-id (:id child-thread) oid ts ts)
                             (execute! "INSERT INTO subagent_invocations
                                        (id, origin_thread_id, parent_run_id, assistant_message_id, tool_call_id,
                                         child_thread_id, initial_run_id, role, effective_role, grants_json,
                                         depth, status, created_at)
                                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'queued', ?)"
                                       inv-id origin-thread-id parent-run-id assistant-message-id tool-call-id
                                       (:id child-thread) child-run-id role (write-json eff-role)
                                       (when grants-map (write-json grants-map))
                                       child-depth ts)
                             (record-event-in-tx! context tx
                                                  {:scope "subagent"
                                                   :thread-id origin-thread-id
                                                   :run-id child-run-id
                                                   :type "subagent.spawned"
                                                   :payload {:invocation-id inv-id
                                                             :origin-thread-id origin-thread-id
                                                             :parent-run-id parent-run-id
                                                             :child-thread-id (:id child-thread)
                                                             :run-id child-run-id
                                                             :role role
                                                             :depth child-depth
                                                             :status "queued"}})
                             (let [run-map {:id child-run-id :thread-id (:id child-thread) :kind "subagent"
                                            :status "queued" :owner-id oid}]
                               [{:invocation-id inv-id
                                 :child-thread-id (:id child-thread)
                                 :run-id child-run-id
                                 :role role
                                 :depth child-depth
                                 :status "queued"
                                 :duplicate false}
                                {:child-thread child-thread :run run-map}]))))))))
            ;; Run with-import! file I/O OUTSIDE SQLite BEGIN IMMEDIATE, inside attachments import rollback scope.
            with-import-tx! (:with-import-tx! (optional-entrypoint context :harness/attachments))
            [result dispatch-info]
            (if (seq copy-sources)
              (let [run-import! #(with-import! context {} copy-sources
                                   {:stopped? (constantly false) :progress! (constantly nil)}
                                   commit-spawn!)]
                (if with-import-tx!
                  (with-import-tx! context store run-import!)
                  (run-import!)))
              (commit-spawn! nil))]
        (when dispatch-info
          (run-after-commit! context store
                             #(dispatch-child-run! context store inv-id (:child-thread dispatch-info)
                                                   (:run dispatch-info) eff-role tree child-depth)))
        result))))

(defn- terminal-inv? [inv]
  (contains? terminal-statuses (:status inv)))

(defn- await-result-entry [inv include-attachments?]
  (cond-> {:invocation-id (:invocation-id inv)
           :child-thread-id (:child-thread-id inv)
           :role (:role inv)
           :status (:status inv)
           :summary (get-in inv [:result :summary])
           :error (get-in inv [:result :error])}
    (and include-attachments? (seq (get-in inv [:result :attachments])))
    (assoc :attachments (get-in inv [:result :attachments]))))

(defn- await-invocations
  "Park the parent run waiting for `invocation-ids` (mode :all or :any),
  RELEASING the parent's worker permit while parked to prevent deadlock.
  Subscribes to :harness/events before the initial DB read and wakes immediately
  on subagent status events or parent cancellation."
  [call-site {:keys [invocation-ids mode timeout-ms] :or {mode "all" timeout-ms 60000}} stopped?]
  (when-not (seq invocation-ids)
    (throw (ex-info "Provide at least one invocation_id to await_subagent"
                    {:reason :invalid-arguments :tool-status "invalid_arguments"})))
  (let [{:keys [context store release-permit! acquire-permit!]} call-site
        ids (vec (distinct invocation-ids))
        id-set (set ids)
        mode-kw (case (str/lower-case (or (name mode) "all"))
                  "all" :all
                  "any" :any
                  (throw (ex-info "mode must be 'all' or 'any'"
                                  {:reason :invalid-arguments :tool-status "invalid_arguments"})))
        deadline (+ (System/currentTimeMillis) (long (max 10 (min 600000 timeout-ms))))
        wake-lock (Object.)
        woken? (atom false)
        wake! (fn []
                (locking wake-lock
                  (reset! woken? true)
                  (.notifyAll wake-lock)))
        events (optional-entrypoint context :harness/events)
        unsub! (when events
                 (try
                   ((:subscribe events)
                    {:store store
                     :scope "subagent"
                     :on-event (fn [ev]
                                 (when (or (= :bus-closed (:type ev))
                                           (contains? id-set (get-in ev [:payload :invocation-id])))
                                   (wake!)))})
                   (catch Throwable _ nil)))
        with-cancel (:chat/with-cancel context)]
    (try
      (when release-permit! (release-permit!))
      (loop []
        (locking wake-lock (reset! woken? false))
        (let [invs (get-invocations context store ids)
              done? (if (= :any mode-kw)
                      (some terminal-inv? invs)
                      (every? terminal-inv? invs))]
          (cond
            done?
            {:status "completed"
             :results (mapv #(await-result-entry % true) invs)}
            (stopped?)
            {:status "cancelled"
             :results (mapv #(select-keys % [:invocation-id :child-thread-id :role :status]) invs)}
            (>= (System/currentTimeMillis) deadline)
            {:status "timeout"
             :results (mapv #(await-result-entry % false) invs)}
            :else
            (let [remaining (- deadline (System/currentTimeMillis))]
              (when (pos? remaining)
                (let [wait-ms (long (min (if unsub! 1000 50) remaining))
                      wait-step! (fn []
                                   (locking wake-lock
                                     (when (and (not @woken?) (not (stopped?)))
                                       (.wait wake-lock wait-ms))))]
                  (if (and with-cancel (not (stopped?)))
                    (try
                      (with-cancel wake! wait-step!)
                      (catch clojure.lang.ExceptionInfo e
                        (when-not (= :stopped (:reason (ex-data e)))
                          (throw e))))
                    (wait-step!))))
              (recur)))))
      (finally
        (when unsub!
          (try (unsub!) (catch Throwable _)))
        (when (and acquire-permit! (not (stopped?)))
          (try
            (acquire-permit!)
            (catch Throwable t (wrap-permit-error! t))))))))

(defn- ancestor-cancelled? [{:keys [query]} inv-id]
  (boolean
    (first (query "WITH RECURSIVE chain(id, origin_thread_id, parent_run_id, initial_run_id, status, depth) AS (
                     SELECT id, origin_thread_id, parent_run_id, initial_run_id, status, depth
                       FROM subagent_invocations WHERE id = ?
                     UNION ALL
                     SELECT p.id, p.origin_thread_id, p.parent_run_id, p.initial_run_id, p.status, p.depth
                       FROM subagent_invocations p
                       JOIN chain c ON p.child_thread_id = c.origin_thread_id
                      WHERE c.depth > 0
                   )
                   SELECT 1 AS blocked
                     FROM chain c
                     LEFT JOIN runs pr ON pr.id = c.parent_run_id
                     LEFT JOIN runs ir ON ir.id = c.initial_run_id
                    WHERE pr.status IN ('cancelling', 'stopped', 'cancelled')
                       OR (c.id != ? AND (c.status IN ('cancelled', 'stopped')
                                          OR ir.status IN ('cancelling', 'stopped', 'cancelled')))
                    LIMIT 1"
                  inv-id inv-id))))

(defn- message-subagent!
  "Queue a follow-up turn on an idle subagent child thread."
  ([context store inv-id message]
   (message-subagent! context store inv-id message nil))
  ([context store inv-id message {:keys [caller-run-id root-run-id]}]
   (when-not (and (string? message) (not (str/blank? message)))
     (throw (ex-info "Provide a non-empty message" {:reason :invalid-arguments :tool-status "invalid_arguments"})))
   (let [inv (or (get-invocation context store inv-id)
                 (throw (ex-info (str "Unknown subagent invocation " inv-id)
                                 {:reason :not-found :tool-status "invalid_arguments"})))
         _ (when-not (#{"completed" "failed" "stopped"} (:status inv))
             (throw (ex-info "Subagent must be idle before it can receive a message" {:reason :conflict :tool-status "failed"})))
         runs (lookup :harness/runs)
         roles (lookup :subagent/roles)
         root-id (resolve-root-thread-id context store (:origin-thread-id inv))
         resolved-root-run (or root-run-id (invocation-root-run context store inv-id))
         resolved-budget-id (or (:chat/budget-root-id context) resolved-root-run)
         tree (root-tree! context store root-id resolved-root-run resolved-budget-id)
         ep (:entrypoint-value context)
         sql (ep :threads/sql)
         caller-cancelled? (fn [{:keys [query]}]
                             (and caller-run-id
                                  (not (#{"queued" "running"}
                                        (:status (first (query "SELECT status FROM runs WHERE id = ?" caller-run-id)))))))
         _ (when (sql store false #(or (ancestor-cancelled? % inv-id) (caller-cancelled? %)))
             (throw (ex-info "Cannot message subagent because parent or ancestor run was cancelled"
                             {:reason :stopped :tool-status "cancelled"})))
         {:keys [eff-role grants]}
         (sql store false
              (fn [{:keys [query]}]
                (let [row (first (query "SELECT role, effective_role, grants_json
                                           FROM subagent_invocations WHERE id = ?" inv-id))
                      parsed (some-> (:effective_role row) read-json)
                      eff (cond
                            (and (map? parsed) (contains? parsed :read-only?))
                            parsed

                            (:role row)
                            (let [cur (or (get roles (:role row))
                                          (throw (ex-info "Subagent role is unavailable" {:reason :forbidden})))]
                              (intersect-roles nil (merge parsed (select-keys cur [:read-only? :allowed-mutating-tools]))))

                            :else
                            (assoc (or parsed {}) :read-only? true))
                      grants (some-> (:grants_json row) read-json)]
                  {:eff-role eff :grants grants})))
         child ((ep :threads/open) store (:child-thread-id inv))
         {:keys [run thread]} ((:admit! runs) context store
                               {:thread-id (:id child) :prompt message :kind "subagent"
                                :expected-head (:head child) :has-expected-head? true
                                :scope (when grants {:subagent-grants grants})
                                :interrupted-subagent-status (:status inv)
                                :on-admitted!
                                (fn [{:keys [execute!] :as tx} rid]
                                  (when (or (ancestor-cancelled? tx inv-id) (caller-cancelled? tx))
                                    (throw (ex-info "Cannot message subagent because parent or ancestor run was cancelled"
                                                    {:reason :stopped :tool-status "cancelled"})))
                                  (let [updated (if caller-run-id
                                                  (execute! "UPDATE subagent_invocations SET status='queued', initial_run_id=?,
                                                             parent_run_id=?, finished_at=NULL, result_json=NULL
                                                             WHERE id=? AND initial_run_id=?
                                                             AND status IN ('completed','failed','stopped')"
                                                            rid caller-run-id inv-id (:run-id inv))
                                                  (execute! "UPDATE subagent_invocations SET status='queued', initial_run_id=?,
                                                             finished_at=NULL, result_json=NULL WHERE id=? AND initial_run_id=?
                                                             AND status IN ('completed','failed','stopped')"
                                                            rid inv-id (:run-id inv)))]
                                    (when (zero? updated)
                                      (throw (ex-info "Subagent changed during admission" {:reason :conflict})))))})]
     (run-after-commit! context store
                        #(dispatch-child-run! context store inv-id thread run eff-role tree (:depth inv)))
     {:invocation-id inv-id
      :child-thread-id (:child-thread-id inv)
      :run-id (:id run)
      :status "queued"})))

(defn- cancel-subtree-in-tx!
  "Atomically cancel all non-terminal invocations AND transition their matching child
  `runs` rows (`queued -> stopped`, `running -> cancelling`) inside the caller's active
  `BEGIN IMMEDIATE` transaction `tx`, recording durable `subagent.cancelled` and child
  `run.stopped`/`run.cancelling` events strictly in-tx."
  [context {:keys [query execute!] :as tx} seeds ts]
  (if (empty? seeds)
    [[] []]
    (let [placeholders (str/join "," (repeat (count seeds) "?"))
          all-rows (apply query
                          (str "WITH RECURSIVE sub(id, child_thread_id, initial_run_id, origin_thread_id, status) AS (
                                  SELECT id, child_thread_id, initial_run_id, origin_thread_id, status
                                    FROM subagent_invocations WHERE id IN (" placeholders ")
                                  UNION
                                  SELECT si.id, si.child_thread_id, si.initial_run_id, si.origin_thread_id, si.status
                                    FROM subagent_invocations si JOIN sub ON si.origin_thread_id = sub.child_thread_id
                                )
                                SELECT id, child_thread_id, initial_run_id, origin_thread_id, status FROM sub")
                          seeds)
          deduped (vals (into {} (map (juxt :id identity)) all-rows))
          rids (into [] (distinct (keep :initial_run_id deduped)))]
      (doseq [{:keys [id origin_thread_id child_thread_id initial_run_id status]} deduped
              :when (not (contains? terminal-statuses status))]
        (execute! "UPDATE subagent_invocations
                      SET status = 'cancelled', finished_at = coalesce(finished_at, ?)
                    WHERE id = ?" ts id)
        (record-event-in-tx! context tx
                             {:scope "subagent"
                              :thread-id origin_thread_id
                              :run-id initial_run_id
                              :type "subagent.cancelled"
                              :payload {:invocation-id id
                                        :origin-thread-id origin_thread_id
                                        :child-thread-id child_thread_id
                                        :run-id initial_run_id
                                        :status "cancelled"}}))
      (when (seq rids)
        (let [rph (str/join "," (repeat (count rids) "?"))
              run-rows (apply query
                              (str "SELECT id, thread_id, status FROM runs WHERE id IN (" rph ")")
                              rids)]
          (doseq [{:keys [id thread_id status]} run-rows]
            (cond
              (= "queued" status)
              (do
                (execute! "UPDATE runs SET status = 'stopped', updated_at = ?, finished_at = ?
                            WHERE id = ? AND status = 'queued'" ts ts id)
                (record-event-in-tx! context tx
                                     {:scope "run" :thread-id thread_id :run-id id
                                      :type "run.stopped"
                                      :payload {:run-id id :thread-id thread_id :status "stopped"}}))
              (= "running" status)
              (do
                (execute! "UPDATE runs SET status = 'cancelling', updated_at = ?
                            WHERE id = ? AND status = 'running'" ts id)
                (record-event-in-tx! context tx
                                     {:scope "run" :thread-id thread_id :run-id id
                                      :type "run.cancelling"
                                      :payload {:run-id id :thread-id thread_id :status "cancelling"}}))))))
      [(mapv :id deduped) rids])))

(defn- cancel-subtree-by-invocations! [context store seed-invocation-ids]
  (let [seeds (vec (distinct seed-invocation-ids))]
    (if (empty? seeds)
      {:cancelled-invocations [] :cancelled-runs []}
      (let [sql ((:entrypoint-value context) :threads/sql)
            runs (lookup :harness/runs)
            ts (now)
            rids-ref (volatile! nil)
            [cancelled-invs run-ids]
            (sql store true
                 (fn [{:keys [after-commit!] :as tx}]
                   (let [stop-local! (fn []
                                       (let [rids @rids-ref]
                                         (when (seq rids)
                                           (wake-waiters! rids)
                                           (when-let [stop-runs! (:stop-local-runs! runs)]
                                             (stop-runs! store rids)))))]
                     ;; Hook 1 (BEFORE event fanout): flip all descendant local controls stopped and
                     ;; wake waiters so a blocked subscriber cannot keep descendants running.
                     (if after-commit!
                       (after-commit! stop-local!)
                       (stop-local!))
                     (let [[inv-ids rids] (cancel-subtree-in-tx! context tx seeds ts)]
                       (vreset! rids-ref rids)
                       [inv-ids rids]))))]
        {:cancelled-invocations cancelled-invs :cancelled-runs run-ids}))))

(defn- cancel-run-tree-in-tx!
  "Invoked inside `runs/cancel-run!`'s single `BEGIN IMMEDIATE` transaction after parent
  event recording: atomically cancels all descendant invocations and child runs (`queued -> stopped`,
  `running -> cancelling`), schedules waiter wakeups & tree eviction, and returns descendant run IDs."
  [context {:keys [query after-commit!] :as tx} store run-id ts]
  (let [direct-ids (mapv :id (query "SELECT id FROM subagent_invocations WHERE parent_run_id = ?" run-id))
        evict! #(evict-tree! store run-id)]
    (if after-commit!
      (after-commit! evict!)
      (evict!))
    (if (empty? direct-ids)
      []
      (let [[_ rids] (cancel-subtree-in-tx! context tx direct-ids ts)]
        (when (seq rids)
          (if after-commit!
            (after-commit! #(wake-waiters! rids))
            (wake-waiters! rids)))
        rids))))

(defn- stop-local-tree!
  "Synchronously mark all descendant local run controls stopped and wake waiters for
  `run-id`'s subagent subtree without emitting events or modifying durable rows."
  [context store run-id]
  (when-let [sql (and store run-id (optional-entrypoint context :threads/sql))]
    (let [runs (lookup :harness/runs)
          desc-rids (sql store false
                         (fn [{:keys [query]}]
                           (into []
                                 (distinct)
                                 (keep :initial_run_id
                                       (query "WITH RECURSIVE sub(id, child_thread_id, initial_run_id) AS (
                                                 SELECT id, child_thread_id, initial_run_id
                                                   FROM subagent_invocations WHERE parent_run_id = ?
                                                 UNION
                                                 SELECT si.id, si.child_thread_id, si.initial_run_id
                                                   FROM subagent_invocations si JOIN sub ON si.origin_thread_id = sub.child_thread_id
                                               )
                                               SELECT initial_run_id FROM sub"
                                              run-id)))))]
      (when (seq desc-rids)
        (wake-waiters! desc-rids)
        (when-let [stop-runs! (:stop-local-runs! runs)]
          (stop-runs! store desc-rids))))))

(defn- cancel-invocation! [context store inv-id]
  (let [inv (or (get-invocation context store inv-id)
                (throw (ex-info (str "Unknown subagent invocation " inv-id)
                                {:reason :not-found :tool-status "invalid_arguments"})))]
    (cancel-subtree-by-invocations! context store [(:invocation-id inv)])))

(defn- cancel-run-tree! [context store run-id]
  (when-let [sql (and store (optional-entrypoint context :threads/sql))]
    (let [direct (sql store false
                      (fn [{:keys [query]}]
                        (query "SELECT id, origin_thread_id FROM subagent_invocations WHERE parent_run_id = ?" run-id)))]
      (evict-tree! store run-id)
      (when (seq direct)
        (cancel-subtree-by-invocations! context store (mapv :id direct))))))

;; ---- Agent tool definitions (via :chat/extensions) ----

(defn- tool-ok [data]
  {:status "succeeded" :stdout (write-json data) :stderr ""
   :stdout_truncated false :stderr_truncated false})

(defn- parse-id-list [raw]
  (let [s (str/trim (or raw ""))]
    (cond
      (str/blank? s) []
      (str/starts-with? s "[")
      (let [parsed (try
                     (read-json-untrusted s)
                     (catch Exception _
                       (throw (ex-info "Invalid JSON array of IDs"
                                       {:reason :invalid-arguments :tool-status "invalid_arguments"}))))]
        (if (and (vector? parsed) (every? #(and (string? %) (not (str/blank? %))) parsed))
          parsed
          (throw (ex-info "Expected a JSON array of non-blank string IDs"
                          {:reason :invalid-arguments :tool-status "invalid_arguments"}))))
      :else (into [] (comp (map str/trim) (remove str/blank?)) (str/split s #",")))))

(defn- owned-invocation! [{:keys [context store origin-thread-id]} inv-id]
  (when-not (= origin-thread-id (:origin-thread-id (get-invocation context store inv-id)))
    (throw (ex-info "Invocation does not belong to this agent" {:reason :forbidden :tool-status "invalid_arguments"})))
  inv-id)

(defn- subagent-tools [_context]
  (let [roles (lookup :subagent/roles)
        role-names (str/join ", " (sort (keys roles)))]
    {"spawn_subagent"
     {:description (str "Spawn an independent subagent on a durable child thread. Returns immediately with "
                        "{invocation-id, child-thread-id, run-id, status}. Use await_subagent to collect results. "
                        "Available roles: " role-names ".")
      :read-only? true
      :typed-args? true
      :arguments [{:name "task" :type :string :description "Clear, self-contained task prompt for the subagent."}
                  {:name "role" :type :string :optional true :default ""
                   :description (str "Optional subagent role (" role-names ").")}
                  {:name "attachments" :type :string :optional true :default ""
                   :description "Optional comma-separated or JSON array of workspace file UUIDs or relative paths to grant."}
                  {:name "max_turns" :type :integer :minimum 1 :maximum 32 :optional true
                   :description "Optional maximum LLM turns for this subagent."}]
      :invoke-with-context!
      (fn [call-site {:keys [task role attachments max_turns]} _stopped?]
        (let [att-ids (when (and attachments (not (str/blank? attachments))) (parse-id-list attachments))]
          (tool-ok (spawn! call-site
                           {:task task
                            :role (not-empty (some-> role str/trim))
                            :attachments att-ids
                            :max-turns max_turns}))))}
     "await_subagent"
     {:description "Wait for one or more spawned subagents to finish. Releases worker permits while waiting."
      :read-only? true
      :typed-args? true
      :arguments [{:name "invocation_ids" :type :string
                   :description "Comma-separated or JSON array of invocation IDs returned by spawn_subagent."}
                  {:name "mode" :type :string :enum ["all" "any"] :optional true :default "all"
                   :description "Wait for 'all' (default) or 'any' invocation to reach a terminal state."}
                  {:name "timeout_ms" :type :integer :minimum 100 :maximum 300000 :optional true :default 60000
                   :description "Maximum wait duration in milliseconds (default 60000)."}]
      :invoke-with-context!
      (fn [call-site {:keys [invocation_ids mode timeout_ms]} stopped?]
        (let [ids (mapv #(owned-invocation! call-site %) (parse-id-list invocation_ids))]
          (tool-ok (await-invocations call-site
                                      {:invocation-ids ids :mode (or mode "all") :timeout-ms (or timeout_ms 60000)}
                                      stopped?))))}
     "message_subagent"
     {:description "Send a follow-up message to an idle subagent child thread."
      :read-only? true
      :typed-args? true
      :arguments [{:name "invocation_id" :type :string :description "Subagent invocation ID."}
                  {:name "message" :type :string :description "Follow-up prompt for the subagent."}]
      :invoke-with-context!
      (fn [{:keys [context store run-id parent-run-id root-run-id] :as site} {:keys [invocation_id message]} _stopped?]
        (let [caller-run-id (or run-id parent-run-id)
              caller-root-run-id (or root-run-id caller-run-id)]
          (tool-ok (message-subagent! context store (owned-invocation! site invocation_id) message
                                      {:caller-run-id caller-run-id
                                       :root-run-id caller-root-run-id}))))}
     "cancel_subagent"
     {:description "Cancel a running or queued subagent and all of its descendant subagents."
      :read-only? true
      :typed-args? true
      :arguments [{:name "invocation_id" :type :string :description "Subagent invocation ID to cancel."}]
      :invoke-with-context!
      (fn [{:keys [context store] :as site} {:keys [invocation_id]} _stopped?]
        (tool-ok (cancel-invocation! context store (owned-invocation! site invocation_id))))}
     "list_subagents"
     {:description "List subagent invocations spawned under the current conversation."
      :read-only? true
      :typed-args? true
      :arguments []
      :invoke-with-context!
      (fn [{:keys [context store origin-thread-id]} _ _stopped?]
        (tool-ok {:invocations (list-descendants context store origin-thread-id)}))}}))

(defn- subagent-instructions [_context]
  (let [roles (lookup :subagent/roles)
        summary (str/join "; " (map (fn [[id {:keys [description]}]] (str id " (" description ")"))
                                    (sort-by key roles)))]
    (str "You can delegate focused independent subtasks to subagents using spawn_subagent and collect results "
         "with await_subagent. Available roles: " summary ".")))

;; ---- Optional HTTP graph route (child fiber requiring :server/routes) ----

(defn- subagent-routes []
  (let [h (fn [k] (get (lookup :server/helpers) k))]
    [{:method :get :path "/v1/threads/:id/subagents" :scope :client
      :handler (fn [{:keys [context] :as req}]
                 (let [tid ((h :parse-pos-int) (get-in req [:path-params :id]) "thread id")
                       store ((h :resolve-store) req)]
                   (((:entrypoint-value context) :threads/open) store tid)
                   ((h :json-response) 200 {:invocations (list-graph context store tid)})))}]))

{:requires #{:json/read :json/read-untrusted :json/write :llm/optional-entrypoint
             :llm/settings :llm/record-event-in-tx! :llm/reason->str :llm/error-message
             :harness/runs :harness/attachments
             :threads/sql :threads/new! :threads/open :threads/history :threads/append-in-tx!}
 :resources {:llm.subagents/state {:adapter :state-cell
                                   :overlap :exclusive
                                   :conflict-key [:llm.subagents/trees]
                                   :config {:init {:trees {} :waiters {} :pending-finishes {}}}}
             :llm.subagents/executor {:adapter :executor
                                      :depends-on [:llm.subagents/state]
                                      :config {:cached? true :name-prefix "Cordis subagent worker"}}
             :llm.subagents/retry-scheduler {:adapter :scheduler
                                             :depends-on [:llm.subagents/state]
                                             :config {:threads 1 :name-prefix "Cordis subagent retry"}}}
 :provides {:subagent/roles {}
            :subagent/supervisor {:spawn! spawn!
                                  :await await-invocations
                                  :message! message-subagent!
                                  :cancel! cancel-invocation!
                                  :cancel-run-tree! cancel-run-tree!
                                  :list-graph list-graph
                                  :get-invocation get-invocation
                                  :list-child-artifacts list-child-artifacts
                                  :read-child-artifacts read-child-artifacts
                                  :dedupe-latest-artifacts dedupe-latest-artifacts
                                  :prepare-promoted-artifacts prepare-promoted-artifacts}
            :subagent/on-run-cancel cancel-run-tree!
            :subagent/cancel-tree-in-tx! cancel-run-tree-in-tx!
            :subagent/stop-local-tree! stop-local-tree!
            :subagent/flush-pending! flush-pending-finishes!}
 :options {:subagent/roles {:ownership :disjoint
                            :entry-accepts? valid-role-entry?
                            :accepts? valid-roles?}
           :subagent/supervisor {:accepts? map?}
           :subagent/on-run-cancel {:accepts? ifn?}
           :subagent/cancel-tree-in-tx! {:accepts? ifn?}
           :subagent/stop-local-tree! {:accepts? ifn?}
           :subagent/flush-pending! {:accepts? ifn?}}
 :children [{:requires #{:subagent/roles}
             :extends {:subagent/roles {:merge-unique default-roles}}}
            {:requires #{:chat/extensions}
             :extends {:chat/extensions
                       {:assoc-unique [:subagents {:tools subagent-tools
                                                   :instructions subagent-instructions}]}}}
            {:requires #{:server/routes :server/helpers}
             :extends {:server/routes {:conj (subagent-routes)}}}]}
