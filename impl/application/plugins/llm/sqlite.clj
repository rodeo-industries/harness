(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.fs :as fs]
         '[cordis.workspace :as workspace])
(import '[java.nio.file FileAlreadyExistsException Files LinkOption Path]
        '[java.sql Connection PreparedStatement]
        '[java.time Instant]
        '[java.util Locale]
        '[java.util.concurrent.atomic AtomicLong])

(def ^:private lookup (cordis/current-lookup))
(def ^:private host-workspace-root (:workspace/root (cordis/current-host-config)))
(defn- read-json [text] ((lookup :json/read) text))
(defn- write-json [value] ((lookup :json/write) value))
(defn- check-tool-calls! [calls] ((lookup :llm/check-tool-calls!) calls))
(defn- jdbc-connect ^Connection [url timeout-ms] ((lookup :llm/jdbc-connect) url timeout-ms))

(defn- resolve-default-path
  ([] (resolve-default-path {:os-name (System/getProperty "os.name")
                             :conversations-file (System/getenv "CORDIS_CONVERSATIONS_FILE")
                             :xdg-data-home (System/getenv "XDG_DATA_HOME")
                             :local-appdata (System/getenv "LOCALAPPDATA")
                             :appdata (System/getenv "APPDATA")
                             :user-home (System/getProperty "user.home")}))
  ([{:keys [os-name conversations-file xdg-data-home local-appdata appdata user-home]}]
   (let [xdg-dir (some-> xdg-data-home not-empty io/file)]
     (cond
       (not-empty conversations-file)
       conversations-file

       (and xdg-dir (.isAbsolute xdg-dir))
       (str (io/file xdg-dir "cordis/conversations.sqlite3"))

       (fs/windows-os? os-name)
       (let [base (or (some-> local-appdata not-empty io/file)
                      (some-> appdata not-empty io/file))]
         (str (io/file (if (and base (.isAbsolute base))
                         base
                         (io/file user-home "AppData" "Local"))
                       "Cordis" "conversations.sqlite3")))

       :else
       (str (io/file (io/file user-home ".local/share")
                     "cordis/conversations.sqlite3"))))))

(def ^:private default-path (resolve-default-path))

(defn- store-url [^java.io.File file] (str "jdbc:sqlite:" (.toASCIIString (.toURI file))))

(defn- file-backed-store? [store]
  (and (string? store)
       (str/starts-with? store "jdbc:sqlite:")
       (not (str/includes? store ":memory:"))
       (not (str/includes? store "mode=memory"))))

(defn- bind-params [^PreparedStatement stmt params]
  (doseq [[i value] (map-indexed vector params)]
    (.setObject stmt (int (inc i)) value)))

(defn- rows [^Connection db sql & params]
  (with-open [stmt (.prepareStatement db ^String sql)]
    (bind-params stmt params)
    (with-open [rs (.executeQuery stmt)]
      (let [meta (.getMetaData rs)
            col-count (.getColumnCount meta)
            columns (mapv #(keyword (.getColumnLabel meta (int %))) (range 1 (inc col-count)))]
        (loop [result (transient [])]
          (if (.next rs)
            (let [row (loop [i (int 0) m (transient {})]
                        (if (< i col-count)
                          (recur (unchecked-inc-int i)
                                 (assoc! m (nth columns i) (.getObject rs (unchecked-inc-int i))))
                          (persistent! m)))]
              (recur (conj! result row)))
            (persistent! result)))))))

(defn- execute! [^Connection db sql & params]
  (with-open [stmt (.prepareStatement db ^String sql)]
    (bind-params stmt params)
    (.executeUpdate stmt)))

(defn- connect ^Connection [store]
  (let [db (jdbc-connect store 5000)]
    (when (file-backed-store? store)
      (try
        (execute! db "PRAGMA synchronous = NORMAL")
        (catch Throwable e
          (.close db)
          (throw e))))
    db))

(defn- write-transaction-on [^Connection db f]
  ;; Acquire the writer before reading the expected head.
  (execute! db "BEGIN IMMEDIATE")
  (try
    (let [result (f db)]
      (execute! db "COMMIT")
      result)
    (catch Throwable t
      (try (execute! db "ROLLBACK") (catch Throwable _))
      (throw t))))

(defn- write-transaction [store f]
  (with-open [db (connect store)]
    (write-transaction-on db f)))

(defn- shared-runtime-cell [sym init-fn]
  (let [v (intern (create-ns 'cordis.llm.runtime-state) sym)]
    (alter-var-root v (fn [cur]
                        (if (or (nil? cur) (instance? clojure.lang.Var$Unbound cur))
                          (init-fn)
                          cur)))
    @v))

(def ^:private ^ThreadLocal current-tx
  (shared-runtime-cell 'sqlite-current-tx #(ThreadLocal.)))

(def ^:private ^ThreadLocal rolling-back-tx-id
  (shared-runtime-cell 'sqlite-rolling-back-tx-id #(ThreadLocal.)))

(def ^:private ^AtomicLong savepoint-seq
  (shared-runtime-cell 'sqlite-savepoint-seq #(AtomicLong. 0)))

(defn- tx-ops [store db]
  {:store store :db db :query (partial rows db) :execute! (partial execute! db)})

(defn- with-read [store f]
  (let [tx (.get current-tx)]
    (if (= store (:store tx))
      (f (:db tx))
      (with-open [db (connect store)]
        (f db)))))

(defn- run-tx-hooks! [phase hooks]
  (run! (fn [hook]
          (try (hook)
               (catch Throwable t
                 (when (instance? VirtualMachineError t)
                   (throw t))
                 (binding [*out* *err*]
                   (println (str "SQLite " phase " hook error: " (.getName (class t)) ": " (ex-message t)))))))
        hooks))

(defn- with-rolling-back-tx! [tx-id f]
  (let [prev-rb (.get rolling-back-tx-id)]
    (.set rolling-back-tx-id tx-id)
    (try
      (f)
      (finally
        (if prev-rb
          (.set rolling-back-tx-id prev-rb)
          (.remove rolling-back-tx-id))))))

(defn- sql-tx [store write? f]
  (let [tx (.get current-tx)
        fresh-read? (= :fresh-read write?)
        writer? (and (boolean write?) (not fresh-read?))]
    (cond
      (and (= store (:store tx)) writer? (:write? tx))
      (let [db (:db tx)
            sp-id (.incrementAndGet savepoint-seq)
            sp (str "cordis_sp_" sp-id)
            commit (volatile! [])
            rollback (volatile! [])
            rb-hooks (volatile! nil)
            nested-tx (assoc (tx-ops store db)
                             :write? true
                             :depth (inc (long (or (:depth tx) 1)))
                             :tx-id sp-id
                             :tx-path (conj (or (:tx-path tx) []) sp-id)
                             :rolling-back-tx-id (.get rolling-back-tx-id)
                             :after-commit! #(vswap! commit conj %)
                             :after-rollback! #(vswap! rollback conj %))]
        (execute! db (str "SAVEPOINT " sp))
        (.set current-tx nested-tx)
        (let [result (try
                       (let [res (f nested-tx)]
                         (execute! db (str "RELEASE SAVEPOINT " sp))
                         res)
                       (catch Throwable e
                         (try
                           (execute! db (str "ROLLBACK TO SAVEPOINT " sp))
                           (execute! db (str "RELEASE SAVEPOINT " sp))
                           (catch Throwable rb-err
                             (.addSuppressed e rb-err)))
                         (vreset! rb-hooks (rseq @rollback))
                         (throw e))
                       (finally
                         ;; Restore parent tx BEFORE running savepoint rollback hooks so nested
                         ;; writes inside a rollback hook chain their :after-commit! onto parent.
                         (.set current-tx tx)
                         (when-let [hooks @rb-hooks]
                           (with-rolling-back-tx! sp-id #(run-tx-hooks! "after-rollback" hooks)))))]
          (when-let [parent-commit (:after-commit! tx)]
            (run! parent-commit @commit))
          (when-let [parent-rollback (:after-rollback! tx)]
            (run! parent-rollback @rollback))
          result))

      (and (= store (:store tx)) (not writer?) (or (not fresh-read?) (:write? tx)))
      (f tx)

      writer?
      (let [root-id (.incrementAndGet savepoint-seq)
            commit (volatile! [])
            rollback (volatile! [])
            result (try
                     (write-transaction store
                       (fn [db]
                         (let [root-tx (assoc (tx-ops store db)
                                              :write? true
                                              :depth 1
                                              :tx-id root-id
                                              :tx-path [root-id]
                                              :rolling-back-tx-id (.get rolling-back-tx-id)
                                              :after-commit! #(vswap! commit conj %)
                                              :after-rollback! #(vswap! rollback conj %))]
                           (.set current-tx root-tx)
                           (try (f root-tx)
                                (finally (if tx (.set current-tx tx) (.remove current-tx)))))))
                     (catch Throwable e
                       (with-rolling-back-tx! root-id #(run-tx-hooks! "after-rollback" (rseq @rollback)))
                       (throw e)))]
        (run-tx-hooks! "after-commit" @commit)
        result)

      :else
      (with-open [db (connect store)]
        (execute! db "BEGIN")
        (let [read-tx (assoc (tx-ops store db) :write? false)]
          (.set current-tx read-tx)
          (try
            (f read-tx)
            (finally
              (if tx (.set current-tx tx) (.remove current-tx))
              (try (execute! db "ROLLBACK") (catch Exception _)))))))))

(defn- prepare-file! [^Path path]
  (let [nl (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])
        parent (.getParent path)]
    (when (and parent (not (Files/exists parent nl)))
      (Files/createDirectories parent (fs/private-mode-attrs parent "rwx------")))
    (when-not (Files/exists path nl)
      (try (Files/createFile path (fs/private-mode-attrs path "rw-------"))
           (catch FileAlreadyExistsException _)))))

(defn- ensure-message-timestamps! [db]
  ;; Keep the v3 format readable and writable by older Cordis windows. SQLite
  ;; cannot add a clock-based DEFAULT to a populated table. The insert trigger
  ;; stamps every writer in its own transaction and leaves historical rows NULL.
  (when (empty? (rows db "SELECT 1 FROM pragma_table_info('messages') WHERE name = 'created_at'"))
    (execute! db "ALTER TABLE messages ADD COLUMN created_at TEXT"))
  (execute! db "CREATE TRIGGER IF NOT EXISTS cordis_messages_created_at
                AFTER INSERT ON messages WHEN NEW.created_at IS NULL
                BEGIN
                  UPDATE messages SET created_at = strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE id = NEW.id;
                END"))

(defn- ensure-harness-schema! [db]
  ;; Additive v3-compatible tables and columns for durable runs, events,
  ;; subagent invocations, and global workspace files.
  (let [cols (set (map :name (rows db "SELECT name FROM pragma_table_info('threads')")))]
    (when-not (contains? cols "kind")
      (execute! db "ALTER TABLE threads ADD COLUMN kind TEXT NOT NULL DEFAULT 'root'"))
    (when-not (contains? cols "visibility")
      (execute! db "ALTER TABLE threads ADD COLUMN visibility TEXT NOT NULL DEFAULT 'normal'"))
    (when-not (contains? cols "starred")
      (execute! db "ALTER TABLE threads ADD COLUMN starred INTEGER NOT NULL DEFAULT 0"))
    (when-not (contains? cols "archived")
      (execute! db "ALTER TABLE threads ADD COLUMN archived INTEGER NOT NULL DEFAULT 0"))
    (when-not (contains? cols "unread")
      (execute! db "ALTER TABLE threads ADD COLUMN unread INTEGER NOT NULL DEFAULT 0"))
    (when-not (contains? cols "updated_at")
      (execute! db "ALTER TABLE threads ADD COLUMN updated_at TEXT")))
  (execute! db "CREATE TABLE IF NOT EXISTS run_owners (
                  id TEXT PRIMARY KEY NOT NULL, pid INTEGER NOT NULL, started_at TEXT)")
  (execute! db "CREATE TABLE IF NOT EXISTS runs (
                  id TEXT PRIMARY KEY NOT NULL,
                  thread_id INTEGER NOT NULL REFERENCES threads(id),
                  kind TEXT NOT NULL,
                  status TEXT NOT NULL,
                  idempotency_key TEXT,
                  request_hash TEXT,
                  expected_head INTEGER,
                  owner_id TEXT,
                  fencing_token INTEGER NOT NULL DEFAULT 1,
                  error_json TEXT,
                  created_at TEXT NOT NULL,
                  updated_at TEXT NOT NULL,
                  finished_at TEXT)")
  (execute! db "CREATE UNIQUE INDEX IF NOT EXISTS runs_idempotency
                ON runs(thread_id, idempotency_key) WHERE idempotency_key IS NOT NULL")
  (execute! db "CREATE UNIQUE INDEX IF NOT EXISTS idx_runs_one_active_per_thread
                ON runs(thread_id) WHERE status IN ('queued', 'running', 'cancelling')")
  (execute! db "CREATE INDEX IF NOT EXISTS runs_by_thread ON runs(thread_id, created_at)")
  (when-not (seq (rows db "SELECT 1 FROM pragma_table_info('messages') WHERE name='usage_json'"))
    (execute! db "ALTER TABLE messages ADD COLUMN usage_json TEXT CHECK(json_valid(usage_json))"))
  ;; A checkpoint covers only the immutable prefix ending at its cutoff. Forks
  ;; see it iff they share that ancestor. Orphan GC removes it with the prefix.
  (execute! db "CREATE TABLE IF NOT EXISTS compaction_checkpoints (
                  cutoff_message_id INTEGER PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE,
                  checkpoint_json TEXT NOT NULL CHECK(json_valid(checkpoint_json)))")
  (execute! db "CREATE TABLE IF NOT EXISTS run_budgets (
                  root_run_id TEXT PRIMARY KEY NOT NULL REFERENCES runs(id) ON DELETE CASCADE,
                  request_message_id INTEGER UNIQUE REFERENCES messages(id) ON DELETE CASCADE,
                  max_requests INTEGER, used_requests INTEGER NOT NULL DEFAULT 0,
                  max_active_ms INTEGER, started_ms INTEGER NOT NULL,
                  active_ms INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL)")
  (execute! db "CREATE TABLE IF NOT EXISTS events (
                  seq INTEGER PRIMARY KEY AUTOINCREMENT,
                  scope TEXT NOT NULL,
                  thread_id INTEGER,
                  run_id TEXT,
                  type TEXT NOT NULL,
                  payload TEXT NOT NULL CHECK(json_valid(payload)),
                  created_at TEXT NOT NULL)")
  (execute! db "CREATE INDEX IF NOT EXISTS events_by_thread ON events(thread_id, seq)")
  (execute! db "CREATE TABLE IF NOT EXISTS subagent_invocations (
                  id TEXT PRIMARY KEY NOT NULL,
                  origin_thread_id INTEGER NOT NULL REFERENCES threads(id),
                  parent_run_id TEXT NOT NULL REFERENCES runs(id),
                  assistant_message_id INTEGER NOT NULL REFERENCES messages(id),
                  tool_call_id TEXT NOT NULL,
                  child_thread_id INTEGER NOT NULL REFERENCES threads(id),
                  initial_run_id TEXT NOT NULL REFERENCES runs(id),
                  role TEXT,
                  effective_role TEXT,
                  depth INTEGER NOT NULL,
                  status TEXT NOT NULL,
                  result_json TEXT,
                  grants_json TEXT,
                  created_at TEXT NOT NULL,
                  finished_at TEXT,
                  UNIQUE(origin_thread_id, assistant_message_id, tool_call_id))")
  (let [inv-cols (set (map :name (rows db "SELECT name FROM pragma_table_info('subagent_invocations')")))]
    (when-not (contains? inv-cols "effective_role")
      (execute! db "ALTER TABLE subagent_invocations ADD COLUMN effective_role TEXT"))
    (when-not (contains? inv-cols "grants_json")
      (execute! db "ALTER TABLE subagent_invocations ADD COLUMN grants_json TEXT")))
  (execute! db "CREATE INDEX IF NOT EXISTS invocations_by_parent ON subagent_invocations(parent_run_id)")
  (execute! db "CREATE INDEX IF NOT EXISTS invocations_by_child ON subagent_invocations(child_thread_id)")
  (execute! db "CREATE INDEX IF NOT EXISTS invocations_by_initial_run ON subagent_invocations(initial_run_id)")
  (execute! db "CREATE TABLE IF NOT EXISTS workspace_meta (
                  id INTEGER PRIMARY KEY CHECK(id = 1),
                  workspace_root TEXT NOT NULL)")
  (execute! db "CREATE TABLE IF NOT EXISTS workspace_files (
                  uuid TEXT PRIMARY KEY NOT NULL,
                  rel_path TEXT NOT NULL,
                  rel_path_lower TEXT NOT NULL UNIQUE,
                  name TEXT NOT NULL,
                  content_type TEXT NOT NULL DEFAULT 'application/octet-stream',
                  size_bytes INTEGER NOT NULL DEFAULT 0,
                  sha256 TEXT NOT NULL DEFAULT '',
                  md5 TEXT NOT NULL DEFAULT '',
                  remote_sha256 TEXT NOT NULL DEFAULT '',
                  write_gen INTEGER NOT NULL DEFAULT 0,
                  original_path TEXT,
                  created_at TEXT NOT NULL,
                  updated_at TEXT NOT NULL)")
  (let [wf-cols (set (map :name (rows db "SELECT name FROM pragma_table_info('workspace_files')")))]
    (when-not (contains? wf-cols "md5")
      (execute! db "ALTER TABLE workspace_files ADD COLUMN md5 TEXT NOT NULL DEFAULT ''"))
    (when-not (contains? wf-cols "remote_sha256")
      (execute! db "ALTER TABLE workspace_files ADD COLUMN remote_sha256 TEXT NOT NULL DEFAULT ''"))
    (when-not (contains? wf-cols "write_gen")
      (execute! db "ALTER TABLE workspace_files ADD COLUMN write_gen INTEGER NOT NULL DEFAULT 0")))
  (execute! db "CREATE INDEX IF NOT EXISTS workspace_files_by_name ON workspace_files(name COLLATE NOCASE)")
  (execute! db "CREATE TABLE IF NOT EXISTS message_attachments (
                  message_id INTEGER NOT NULL REFERENCES messages(id),
                  file_uuid TEXT NOT NULL REFERENCES workspace_files(uuid) ON DELETE CASCADE,
                  ord INTEGER NOT NULL DEFAULT 0,
                  PRIMARY KEY (message_id, file_uuid))")
  (execute! db "CREATE INDEX IF NOT EXISTS message_attachments_by_file ON message_attachments(file_uuid)"))

(defn- normalize-ws-compare ^String [^String p]
  (let [canon (workspace/canonicalize-path p)]
    (if (workspace/windows-style-path? canon)
      (workspace/normalize-windows-path canon)
      (let [trimmed (if (= "/" canon) "/" (str/replace canon #"/+$" ""))]
        (if (#{:macos :windows} (workspace/platform))
          (.toLowerCase trimmed Locale/ROOT)
          trimmed)))))

(defn- bind-workspace-root! [db context]
  (when-let [raw-ws (workspace/active-workspace-root host-workspace-root context)]
    (let [current (workspace/canonicalize-path raw-ws)
          existing (:workspace_root (first (rows db "SELECT workspace_root FROM workspace_meta WHERE id = 1")))]
      (cond
        (nil? existing)
        (execute! db "INSERT INTO workspace_meta(id, workspace_root) VALUES (1, ?)" current)

        (not= (normalize-ws-compare existing) (normalize-ws-compare current))
        (throw (ex-info "Conversation store is bound to a different workspace"
                        {:reason :workspace-mismatch :expected existing :actual current}))))))

(defn- sqlite-busy-error? [^Throwable e]
  (loop [cur e]
    (when cur
      (if (and (instance? java.sql.SQLException cur)
               (let [code (.getErrorCode ^java.sql.SQLException cur)
                     msg (str/lower-case (or (.getMessage cur) ""))]
                 (or (= 5 code) (= 6 code)
                     (str/includes? msg "sqlite_busy")
                     (str/includes? msg "database is locked"))))
        true
        (recur (.getCause cur))))))

(defn- ensure-wal-mode! [^Connection db]
  ;; Activate WAL after the schema transaction commits, reusing the same connection.
  ;; Retry briefly if a concurrent opener is switching journal mode simultaneously.
  (loop [attempt 0]
    (let [[status mode]
          (try
            (let [cur (some-> (first (rows db "PRAGMA journal_mode")) :journal_mode str/lower-case)]
              (if (= "wal" cur)
                [:ok cur]
                (let [after (some-> (first (rows db "PRAGMA journal_mode = WAL")) :journal_mode str/lower-case)]
                  (if (= "wal" after) [:ok after] [:retry after]))))
            (catch Throwable e
              (if (and (< attempt 5) (sqlite-busy-error? e))
                [:retry nil]
                (throw e))))]
      (when (= :retry status)
        (if (< attempt 5)
          (do
            (Thread/sleep (long (* 25 (inc attempt))))
            (recur (inc attempt)))
          (throw (ex-info (str "Failed to enable SQLite WAL journal mode (observed: " (pr-str mode) ")")
                          {:reason :storage-unavailable :journal-mode mode})))))))

(defn- open-store [{:keys [entrypoint-value] :as context}]
  (let [path (or (:threads/path context) (:threads/path ((entrypoint-value :settings/get) context)))
        file (.getCanonicalFile (io/file path))
        store (store-url file)]
    (when-let [raw-ws (workspace/active-workspace-root host-workspace-root context)]
      (workspace/check-no-protected-overlap!
        raw-ws
        [{:kind :file :label "conversation database" :path (.getPath file)}]))
    (prepare-file! (.toPath file))
    (with-open [db (connect store)]
      (write-transaction-on db
        (fn [db]
          (let [version (long (:user_version (first (rows db "PRAGMA user_version"))))]
            (when-not (<= 0 version 3)
              (throw (ex-info "Unsupported Cordis conversation database version" {:path path})))
            (when (zero? version)
                (execute! db "CREATE TABLE messages (
                                id INTEGER PRIMARY KEY, parent INTEGER REFERENCES messages(id),
                                payload TEXT NOT NULL CHECK(json_valid(payload)),
                                model TEXT, finish_reason TEXT)")
                (execute! db "CREATE TABLE threads (
                                id INTEGER PRIMARY KEY, title TEXT NOT NULL,
                                head INTEGER REFERENCES messages(id))"))
            (when (< version 3)
              (execute! db "PRAGMA user_version = 3"))
            (ensure-message-timestamps! db)
            (ensure-harness-schema! db)
            (bind-workspace-root! db context))))
      (when (file-backed-store? store)
        (ensure-wal-mode! db)))
    store))

(def ^:private select-thread
  "SELECT t.id, t.title, t.head, t.kind, t.visibility,
          coalesce(t.starred, 0) AS starred,
          coalesce(t.archived, 0) AS archived,
          coalesce(t.unread, 0) AS unread,
          t.updated_at,
          json_extract(m.payload, '$.role') AS role,
          coalesce(json_array_length(m.payload, '$.tool_calls'), 0) AS calls
     FROM threads t LEFT JOIN messages m ON m.id = t.head")

(defn- thread-by-id [db id]
  (or (first (rows db (str select-thread " WHERE t.id = ?") id))
      (throw (ex-info (str "Unknown thread " id) {:id id :reason :not-found}))))

(defn- list-threads
  ([store] (list-threads store {}))
  ([store {:keys [include-children? include-archived? include-hidden?]}]
   (with-read store
     (fn [db]
       (let [clauses (cond-> []
                       (not include-children?) (conj "t.kind = 'root'")
                       (not include-hidden?) (conj (if include-children?
                                                     "(coalesce(t.visibility, 'normal') = 'normal' OR t.visibility = 'subagent')"
                                                     "coalesce(t.visibility, 'normal') = 'normal'"))
                       (not include-archived?) (conj "coalesce(t.archived, 0) = 0"))
             where (if (seq clauses) (str " WHERE " (str/join " AND " clauses)) "")]
         (rows db (str select-thread where
                       " ORDER BY coalesce(t.starred, 0) DESC, coalesce(t.updated_at, '') DESC, t.id DESC")))))))

(defn- open-thread [store id]
  (with-read store #(thread-by-id % id)))

(defn- insert-thread
  ([db title head] (insert-thread db title head "root" "normal"))
  ([db title head kind visibility]
   (let [ts (str (Instant/now))
         row (first (rows db "INSERT INTO threads(title, head, kind, visibility, updated_at) VALUES (?, ?, ?, ?, ?) RETURNING id"
                          title head (or kind "root") (or visibility "normal") ts))]
     (thread-by-id db (:id row)))))

(defn- new-thread-in-tx!
  ([tx title] (new-thread-in-tx! tx title {}))
  ([{:keys [db]} title {:keys [head kind visibility]}]
   (insert-thread db title head kind visibility)))

(defn- new-thread!
  ([store title] (new-thread! store title {}))
  ([store title {:keys [head kind visibility]}]
   (sql-tx store true (fn [{:keys [db]}] (insert-thread db title head kind visibility)))))

(def ^:private allowed-thread-patch-keys #{:title :starred :archived :unread})

(defn- validate-thread-patch! [patch]
  (when-not (and (map? patch) (seq patch))
    (throw (ex-info "Expected a non-empty thread update patch" {:reason :bad-request})))
  (when-let [unknown (seq (remove allowed-thread-patch-keys (keys patch)))]
    (throw (ex-info (str "Unknown thread update field(s): " (str/join ", " (sort (map name unknown))))
                    {:reason :bad-request})))
  (let [title (when (contains? patch :title)
                (let [raw (:title patch)
                      trimmed (when (string? raw) (str/trim raw))]
                  (when-not (and trimmed (not (str/blank? trimmed))
                                 (<= 1 (.codePointCount trimmed 0 (.length trimmed)) 200))
                    (throw (ex-info "Expected title to be a non-blank string of 1 to 200 characters"
                                    {:reason :bad-request})))
                  trimmed))
        parse-flag (fn [k]
                     (let [v (get patch k)]
                       (when-not (boolean? v)
                         (throw (ex-info (str "Expected " (name k) " to be a boolean")
                                         {:reason :bad-request})))
                       (if v 1 0)))]
    (cond-> {}
      (contains? patch :title) (assoc :title title)
      (contains? patch :starred) (assoc :starred (parse-flag :starred))
      (contains? patch :archived) (assoc :archived (parse-flag :archived))
      (contains? patch :unread) (assoc :unread (parse-flag :unread)))))

(defn- update-thread! [store id patch]
  (let [clean (validate-thread-patch! patch)
        entries (vec clean)
        set-sql (str/join ", " (map (fn [[k _]] (str (name k) " = ?")) entries))
        params (conj (mapv second entries) id)]
    (sql-tx store true
      (fn [{:keys [db]}]
        (let [updated (apply execute! db (str "UPDATE threads SET " set-sql " WHERE id = ?") params)]
          (when (zero? updated)
            (throw (ex-info (str "Unknown thread " id) {:id id :reason :not-found})))
          (thread-by-id db id))))))

(def ^:private live-messages-cte
  "WITH RECURSIVE live_msgs(id) AS (
     SELECT head FROM threads WHERE head IS NOT NULL
     UNION
     SELECT assistant_message_id FROM subagent_invocations WHERE assistant_message_id IS NOT NULL
     UNION
     SELECT m.parent FROM messages m JOIN live_msgs l ON m.id = l.id WHERE m.parent IS NOT NULL
   ) ")

(defn- delete-thread! [store id]
  (sql-tx store true
    (fn [{:keys [db]}]
      (thread-by-id db id)
      (let [target-ids (vec (distinct
                              (map :tid
                                   (rows db "WITH RECURSIVE tree(tid) AS (
                                               VALUES (?)
                                               UNION
                                               SELECT si.child_thread_id
                                                 FROM subagent_invocations si
                                                 JOIN tree ON si.origin_thread_id = tree.tid
                                             ) SELECT tid FROM tree"
                                         id))))
            placeholders (str/join "," (repeat (count target-ids) "?"))
            active (first (apply rows db
                                 (str "SELECT id, thread_id FROM runs
                                        WHERE thread_id IN (" placeholders ")
                                          AND status IN ('queued', 'running', 'cancelling')
                                        LIMIT 1")
                                 target-ids))]
        (when active
          (throw (ex-info "Stop the active run before deleting this thread"
                          {:reason :thread-busy :id id :run-id (:id active)})))
        (when-let [hooks (try (lookup :threads/on-delete) (catch Exception _ nil))]
          (let [tx-ops {:query (partial rows db) :execute! (partial execute! db)}]
            (doseq [[_ hook-fn] (sort-by key hooks)]
              (when (ifn? hook-fn)
                (hook-fn tx-ops target-ids)))))
        (apply execute! db
               (str "DELETE FROM subagent_invocations
                      WHERE origin_thread_id IN (" placeholders ")
                         OR child_thread_id IN (" placeholders ")")
               (concat target-ids target-ids))
        (apply execute! db (str "DELETE FROM runs WHERE thread_id IN (" placeholders ")") target-ids)
        (apply execute! db (str "DELETE FROM events WHERE thread_id IN (" placeholders ")") target-ids)
        (apply execute! db (str "DELETE FROM threads WHERE id IN (" placeholders ")") target-ids)
        ;; Fork-safe orphan message GC: preserve all messages reachable from any remaining thread or subagent invocation.
        (let [dead-ids (mapv :id (rows db (str live-messages-cte
                                               "SELECT id FROM messages WHERE id NOT IN (SELECT id FROM live_msgs)")))]
          (when (seq dead-ids)
            (doseq [chunk (partition-all 500 dead-ids)]
              (let [ph (str/join "," (repeat (count chunk) "?"))]
                (apply execute! db (str "DELETE FROM message_attachments WHERE message_id IN (" ph ")") chunk)
                (apply execute! db (str "UPDATE messages SET parent = NULL WHERE id IN (" ph ")") chunk)))
            (doseq [chunk (partition-all 500 dead-ids)]
              (let [ph (str/join "," (repeat (count chunk) "?"))]
                (apply execute! db (str "DELETE FROM messages WHERE id IN (" ph ")") chunk)))))
        {:deleted true :id id}))))

(def ^:private lineage
  "WITH RECURSIVE path(id, parent, depth) AS (
     SELECT id, parent, 0 FROM messages WHERE id = ?
     UNION ALL
     SELECT m.id, m.parent, p.depth + 1 FROM messages m JOIN path p ON m.id = p.parent
   ) ")

(defn- history [store {:keys [head]}]
  (if-not head
    []
    (with-read store
      (fn [db]
        (mapv (fn [{:keys [id payload model finish_reason created_at attachments usage_json checkpoint_json]}]
                (let [message (read-json payload)
                      files (when (not= "[]" attachments) (read-json attachments))]
                  (cond-> {:id id :message message :model model :finish-reason finish_reason :created-at created_at}
                    usage_json (assoc :usage (read-json usage_json))
                    checkpoint_json (assoc :checkpoint (read-json checkpoint_json))
                    files (assoc :attachments (mapv #(dissoc % :sha256) files))
                    (and files (= "tool" (:role message)))
                    (assoc :attachment-digests (mapv :sha256 files)))))
              (rows db (str lineage "SELECT m.id, m.payload, m.model, m.finish_reason, m.created_at, m.usage_json,
                                       (SELECT checkpoint_json FROM compaction_checkpoints WHERE cutoff_message_id = m.id) AS checkpoint_json,
                                       (SELECT json_group_array(json_object('uuid', wf.uuid, 'name', wf.name,
                                                'path', wf.rel_path, 'content_type', wf.content_type, 'sha256', wf.sha256,
                                                'byte_size', wf.size_bytes) ORDER BY ma.ord, ma.rowid)
                                        FROM message_attachments ma
                                        JOIN workspace_files wf ON wf.uuid = ma.file_uuid
                                        WHERE ma.message_id = m.id) AS attachments
                                     FROM path p JOIN messages m ON m.id = p.id ORDER BY p.depth DESC")
                    head))))))

(def ^:private completed-turn
  (str lineage "SELECT p.id FROM path p JOIN messages m ON m.id = p.id
                WHERE json_extract(m.payload, '$.role') = 'assistant'
                  AND coalesce(json_array_length(m.payload, '$.tool_calls'), 0) = 0
                ORDER BY p.depth DESC LIMIT 1 OFFSET ?"))

(defn- fork! [store {:keys [id]} turn title]
  (when-not (nat-int? turn) (throw (ex-info "Expected a nonnegative turn number" {})))
  (sql-tx store true
    (fn [{:keys [db]}]
      (let [{current-head :head} (thread-by-id db id)
            ancestor (when (pos? turn)
                       (or (:id (first (rows db completed-turn current-head (dec turn))))
                           (throw (ex-info (str "No completed turn " turn " in thread " id) {}))))]
        (insert-thread db (or title (str "Fork of " id " at turn " turn)) ancestor)))))

(defn- next-call-id [db head]
  (:call_id (first
              (rows db "WITH RECURSIVE batch(id, n) AS (
                          VALUES (?, 0) UNION ALL
                          SELECT m.parent, n+1 FROM batch JOIN messages m USING(id)
                          WHERE json_extract(m.payload,'$.role') = 'tool')
                        SELECT json_extract(m.payload,'$.tool_calls[' || n || '].id') AS call_id
                        FROM batch JOIN messages m USING(id) WHERE json_extract(m.payload,'$.role')='assistant'"
                    head))))

(defn- usage-counts [usage]
  ;; Only persist reported counters. Never infer a zero for an absent field or
  ;; store arbitrary provider metadata alongside the user's history.
  (when (map? usage)
    (let [counts {:input_tokens (or (:input_tokens usage) (:prompt_tokens usage))
                  :output_tokens (or (:output_tokens usage) (:completion_tokens usage))
                  :cached_tokens (or (:cached_tokens usage) (get-in usage [:prompt_tokens_details :cached_tokens])
                                     (:cache_read_input_tokens usage))
                  :cache_write_tokens (or (:cache_write_tokens usage)
                                          (get-in usage [:prompt_tokens_details :cache_write_tokens])
                                          (:cache_creation_input_tokens usage))
                  :reasoning_tokens (or (:reasoning_tokens usage) (:thought_tokens usage)
                                        (get-in usage [:completion_tokens_details :reasoning_tokens]))}]
      (into {} (filter (comp nat-int? val)) counts))))

(defn- append-node! [db {:keys [id head role calls] :as thread} {:keys [message model finish-reason attachments usage]}]
  (let [pending? (or (#{"user" "tool"} role) (pos? calls))
        due (when (or (= "tool" role) (pos? calls)) (next-call-id db head))
        expected (cond due "tool" pending? "assistant" :else "user")
        next-role (:role message)]
    (when-not (= expected next-role)
      (throw (ex-info (case expected "user" "An assistant reply needs a pending prompt"
                                     "assistant" "A prompt is pending" "A tool result is pending")
                      {:reason (if pending? :prompt-pending :no-prompt) :id id})))
    (when (and due (not= due (:tool_call_id message)))
      (throw (ex-info "Tool result does not match the next requested call" {:id id :expected due})))
    (when (contains? message :tool_calls)
      (when-not (= "assistant" next-role) (throw (ex-info "Only an assistant can request tools" {})))
      (check-tool-calls! (:tool_calls message)))
    (when (and (seq attachments) (not (#{"user" "tool"} next-role)))
      (throw (ex-info "A user message or tool result can own attachments" {})))
    (let [counters (when (= next-role "assistant") (usage-counts usage))
          node (first (rows db "INSERT INTO messages(parent, payload, model, finish_reason, usage_json)
                                VALUES (?, ?, ?, ?, ?) RETURNING id" head (write-json message) model finish-reason
                            (when (seq counters) (write-json counters))))
          ts (str (Instant/now))]
      (doseq [[ord {:keys [uuid name path rel-path content-type byte-size size-bytes sha256 md5 original-path created-at updated-at]}]
              (map-indexed vector attachments)]
        (let [^String rp (or (not-empty rel-path) (not-empty path) (not-empty name) uuid)
              rp-lower (.toLowerCase rp Locale/ROOT)
              display-name (or (not-empty name) (last (str/split rp #"/")))
              ctype (or (not-empty content-type) "application/octet-stream")
              sz (long (or byte-size size-bytes 0))
              digest (or sha256 "")
              md5-digest (or md5 "")
              orig (or original-path rp)
              c-at (or created-at ts)
              u-at (or updated-at ts)]
          (execute! db "INSERT OR IGNORE INTO workspace_files
                        (uuid, rel_path, rel_path_lower, name, content_type, size_bytes, sha256, md5, original_path, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    uuid rp rp-lower display-name ctype sz digest md5-digest orig c-at u-at)
          (let [has-path? (or (not-empty rel-path) (not-empty path) (not-empty name))
                canonical-uuid
                (or (:uuid (first (if has-path?
                                    (rows db "SELECT uuid FROM workspace_files
                                               WHERE uuid = ? OR rel_path_lower = ?
                                               ORDER BY (uuid = ?) DESC LIMIT 1"
                                          uuid rp-lower uuid)
                                    (rows db "SELECT uuid FROM workspace_files WHERE uuid = ? LIMIT 1" uuid))))
                    uuid)]
            (execute! db "INSERT OR IGNORE INTO message_attachments(message_id, file_uuid, ord)
                          VALUES (?, ?, ?)"
                      (:id node) canonical-uuid (long ord)))))
      (assoc thread :head (:id node) :role next-role :calls (count (:tool_calls message))))))

(defn- append-in-tx! [{:keys [db]} {:keys [id head]} entries]
  (let [thread (thread-by-id db id)]
    (when-not (= head (:head thread))
      (throw (ex-info (str "Thread " id " has advanced") {:reason :thread-advanced :id id})))
    (let [next-thread (reduce (partial append-node! db) thread entries)
          ts (str (Instant/now))]
      (execute! db "UPDATE threads SET head = ?, updated_at = ? WHERE id = ?" (:head next-thread) ts id)
      (assoc next-thread :updated_at ts))))

(defn- append-batch! [store thread entries]
  (sql-tx store true #(append-in-tx! % thread entries)))

(defn- after-commit! [store f]
  (let [tx (.get current-tx)]
    (if (and (= store (:store tx)) (:write? tx) (:after-commit! tx))
      ((:after-commit! tx) f)
      (f))))

{:target :settings/defaults
 :requires #{:json/read :json/write :llm/jdbc-connect :llm/check-tool-calls!}
 :extends {:settings/defaults {:merge-defaults {:threads/path default-path}}}
 :provides {:threads/list list-threads
            :threads/open open-thread
            :threads/sql sql-tx
            :threads/after-commit! after-commit!
            :threads/new! new-thread!
            :threads/new-in-tx! new-thread-in-tx!
            :threads/update! update-thread!
            :threads/delete! delete-thread!
            :threads/on-delete {}
            :threads/fork! fork!
            :threads/history history
            :threads/append-in-tx! append-in-tx!
            :threads/append-batch! append-batch!
            :threads/append! (fn [store thread entry] (append-batch! store thread [entry]))}
 :options {:threads/list {:accepts? ifn?}
           :threads/open {:accepts? ifn?}
           :threads/sql {:accepts? ifn?}
           :threads/after-commit! {:accepts? ifn?}
           :threads/new! {:accepts? ifn?}
           :threads/new-in-tx! {:accepts? ifn?}
           :threads/update! {:accepts? ifn?}
           :threads/delete! {:accepts? ifn?}
           :threads/on-delete {:ownership :disjoint
                               :entry-accepts? (fn [k v] (and (keyword? k) (ifn? v)))
                               :accepts? map?}
           :threads/fork! {:accepts? ifn?}
           :threads/history {:accepts? ifn?}
           :threads/append-in-tx! {:accepts? ifn?}
           :threads/append-batch! {:accepts? ifn?}
           :threads/append! {:accepts? ifn?}}
 :children [{:requires #{:settings/get}
             :provides {:threads/store open-store}
             :options {:threads/store {:accepts? ifn?}}}]}
