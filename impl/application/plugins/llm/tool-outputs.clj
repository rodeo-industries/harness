;; Opt-in durable off-SQLite tool-output spill logs with Unicode-safe stderr-biased
;; head/tail sampling, read-time expiry, deleted-owner denial, and strict same-thread
;; + same-principal retrieval (`read_tool_output`).
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.fs :as fs])
(import '[java.io File]
        '[java.nio.charset StandardCharsets]
        '[java.nio.file Files LinkOption OpenOption Path StandardOpenOption]
        '[java.security SecureRandom]
        '[java.time Instant]
        '[java.util Arrays]
        '[java.util.regex Pattern])

(def ^:private lookup (cordis/current-lookup))
(defn- read-json [text] ((lookup :json/read) text))
(defn- write-json [value] ((lookup :json/write) value))
(defn- optional-entrypoint [ctx name] ((lookup :llm/optional-entrypoint) ctx name))
(defn- settings-for [ctx] ((lookup :llm/settings) ctx))

(def ^:private ^SecureRandom rng (SecureRandom.))
(def ^:private ^"[Ljava.nio.file.LinkOption;" nofollow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
(def ^:private ^"[Ljava.nio.file.OpenOption;" read-opts
  (into-array OpenOption [StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS]))

(def ^:private default-inline-budget 8192)
(def ^:private max-spill-bytes (* 16 1024 1024))
(def ^:private max-total-spill-bytes (* 256 1024 1024))
(def ^:private default-retention-ms (* 7 24 60 60 1000))
(def ^:private valid-output-id-re #"^to_[0-9a-f]{16,48}$")

(defn- random-output-id []
  (let [bs (byte-array 12)
        sb (StringBuilder. 27)]
    (.nextBytes rng bs)
    (.append sb "to_")
    (dotimes [i 12]
      (.append sb (format "%02x" (bit-and (aget bs i) 0xff))))
    (str sb)))

(defn- retention-ms-for [context]
  (let [configured (or (:tools/spill-retention-ms context)
                       (:tools/spill-retention-ms (settings-for context)))]
    (if (and (integer? configured) (pos? configured))
      (long configured)
      default-retention-ms)))

(defn- spill-enabled?
  "Spill capture is strictly opt-in via `:tools/spill-outputs? true` (context or
  settings) or per-tool `:spill-output? true` so sensitive tools never retain raw
  unencrypted stdout/stderr on disk unexpectedly."
  [context tool-opts]
  (boolean
    (or (true? (:spill-output? tool-opts))
        (true? (:tools/spill-outputs? context))
        (true? (:tools/spill-outputs? (settings-for context))))))

(defn- sqlite-file-path [context]
  (let [raw (or (:threads/path context)
                (:threads/path (settings-for context)))]
    (when (and (string? raw)
               (not (str/blank? raw))
               (not (str/includes? raw ":memory:"))
               (not (str/includes? raw "mode=memory")))
      raw)))

(defn- canonical-db-info
  "Resolve canonical file-backed DB parent dir and 16-hex SHA-256 digest of the
  canonical DB path. Fails closed if no private file-backed DB path is configured
  or if the parent directory is a symlink."
  [context]
  (let [db-path (sqlite-file-path context)]
    (when-not db-path
      (throw (ex-info "Tool-output spilling requires a file-backed conversation database"
                      {:reason :unavailable :tool-status "failed"})))
    (let [^File f (.getCanonicalFile (io/file db-path))
          ^Path fp (.toPath f)
          ^Path parent (.getParent fp)]
      (when (or (nil? parent) (Files/isSymbolicLink parent))
        (throw (ex-info "Refusing symlinked database parent directory for tool outputs"
                        {:reason :forbidden :tool-status "failed"})))
      (let [canon-str (.getPath f)
            digest (subs (fs/sha256-hex canon-str) 0 16)]
        {:parent parent :db-digest digest}))))

(defn- resolve-spill-dir
  "Resolve the DB-scoped `tool-outputs-<digest>/` directory and canonical DB digest.
  When `create?` is false, never creates anything on disk (`:dir` is nil if absent).
  Always refuses symlinks and non-directory paths."
  [context create?]
  (let [{:keys [^Path parent db-digest]} (canonical-db-info context)
        ^Path p (.resolve parent (str "tool-outputs-" db-digest))]
    (when (Files/isSymbolicLink p)
      (throw (ex-info "Refusing symlinked tool-outputs directory"
                      {:reason :forbidden :tool-status "failed"})))
    (if (Files/exists p nofollow)
      (do
        (when-not (Files/isDirectory p nofollow)
          (throw (ex-info "Tool-outputs path is not a directory"
                          {:reason :forbidden :tool-status "failed"})))
        {:dir p :db-digest db-digest})
      (if create?
        (do
          (Files/createDirectories p (fs/private-mode-attrs p "rwx------"))
          (when (Files/isSymbolicLink p)
            (throw (ex-info "Refusing symlinked tool-outputs directory"
                            {:reason :forbidden :tool-status "failed"})))
          {:dir p :db-digest db-digest})
        {:dir nil :db-digest db-digest}))))

(defn- dir-for-context ^Path [context]
  (:dir (resolve-spill-dir context true)))

(defn- write-private-bytes! [^Path path ^bytes data]
  ;; Exclusive creation on a fresh random output ID: fails closed if the target
  ;; already exists or is a symlink, never overwriting any existing path.
  (Files/createFile path (fs/private-mode-attrs path "rw-------"))
  (with-open [out (Files/newOutputStream path (into-array OpenOption [StandardOpenOption/WRITE LinkOption/NOFOLLOW_LINKS]))]
    (.write out data)))

(defn- delete-spill-files! [^Path dir ^String output-id]
  (doseq [ext [".out" ".err" ".meta.json"]]
    (try (Files/deleteIfExists (.resolve dir (str output-id ext))) (catch Exception _))))

(defn- prune-old-spills! [context ^Path dir]
  (try
    (let [pinned (or (when-let [pin-fn (optional-entrypoint context :tool-outputs/pinned-ids)]
                       (try (set (pin-fn context)) (catch Exception _ #{})))
                     #{})
          ret-ms (retention-ms-for context)
          now-ms (System/currentTimeMillis)
          files (with-open [s (Files/list dir)]
                  (into [] (filter #(Files/isRegularFile ^Path % nofollow)) (iterator-seq (.iterator s))))
          by-id (group-by (fn [^Path p]
                            (let [n (str (.getFileName p))]
                              (first (str/split n #"\." 2))))
                          files)
          groups (sort-by :mtime
                          (for [[id paths] by-id
                                :when (and (re-matches valid-output-id-re id)
                                           (not (contains? pinned id)))]
                            {:id id
                             :paths paths
                             :size (reduce + 0 (map #(try (Files/size ^Path %) (catch Exception _ 0)) paths))
                             :mtime (reduce max 0 (map #(try (.toMillis (Files/getLastModifiedTime ^Path % nofollow))
                                                             (catch Exception _ 0)) paths))}))]
      (loop [[{:keys [paths size mtime]} & more] groups
             total (reduce + 0 (map :size groups))]
        (when paths
          (let [expired? (> (- now-ms mtime) ret-ms)
                over-cap? (> total max-total-spill-bytes)]
            (when (or expired? over-cap?)
              (doseq [^Path p paths]
                (try (Files/deleteIfExists p) (catch Exception _)))
              (recur more (- total size)))))))
    (catch Exception _ nil)))

(defn- read-private-file-string ^String [^Path path]
  (when (and (Files/exists path nofollow) (Files/isRegularFile path nofollow))
    (with-open [in (Files/newInputStream path read-opts)]
      (String. (.readAllBytes in) StandardCharsets/UTF_8))))

(defn- cleanup-threads!
  "Purge all spilled files owned by any thread ID in `thread-ids` for this DB.
  Never creates a `tool-outputs-<digest>/` directory when none already exists."
  [context thread-ids]
  (let [tid-set (set (keep identity thread-ids))]
    (when (seq tid-set)
      (try
        (let [{:keys [^Path dir db-digest]} (resolve-spill-dir context false)]
          (when dir
            (let [metas (with-open [s (Files/list dir)]
                          (into []
                                (filter (fn [^Path p]
                                          (and (Files/isRegularFile p nofollow)
                                               (str/ends-with? (str (.getFileName p)) ".meta.json"))))
                                (iterator-seq (.iterator s))))]
              (doseq [^Path mp metas]
                (when-let [text (try (read-private-file-string mp) (catch Exception _ nil))]
                  (let [meta (try (read-json text) (catch Exception _ nil))]
                    (when (and (map? meta)
                               (= db-digest (:db_digest meta))
                               (contains? tid-set (:thread_id meta)))
                      (when-let [id (:id meta)]
                        (when (and (string? id) (re-matches valid-output-id-re id))
                          (delete-spill-files! dir id))))))))))
        (catch Exception _ nil)))))

;; ---- Unicode code-point-safe slicing & head/tail sampling ----

(defn- clamp-surrogate-idx
  "Clamp UTF-16 index `pos` into [0, len] without splitting a surrogate pair.
  Adjusts by `delta` (-1 for end boundary, +1 for start boundary) if `pos` lands
  between a high and low surrogate."
  ^long [^String s ^long pos ^long delta]
  (let [len (.length s)
        idx (min len (max 0 pos))]
    (if (and (pos? idx) (< idx len)
             (Character/isHighSurrogate (.charAt s (int (dec idx))))
             (Character/isLowSurrogate (.charAt s (int idx))))
      (+ idx delta)
      idx)))

(defn- sample-text
  "Sample UTF-8 string `s` to at most `budget` chars using 25% head / 75% tail
  without ever splitting UTF-16 surrogate pairs."
  [^String s ^long budget]
  (let [len (.length s)
        budget (max 0 budget)]
    (cond
      (<= len budget)
      {:text s :truncated? false :omitted-chars 0}

      (<= budget 64)
      (let [end (clamp-surrogate-idx s budget -1)
            omitted (- len end)]
        {:text (if (pos? end) (.substring s 0 (int end)) "")
         :truncated? true
         :omitted-chars omitted})

      :else
      (let [usable (- budget 64)
            head-n (quot usable 4)
            tail-n (- usable head-n)
            head-end (clamp-surrogate-idx s head-n -1)
            tail-start (max head-end (clamp-surrogate-idx s (- len tail-n) 1))
            omitted (- tail-start head-end)
            head (if (pos? head-end) (.substring s 0 (int head-end)) "")
            tail (if (< tail-start len) (.substring s (int tail-start)) "")]
        {:text (str head "\n... [omitted " omitted " chars] ...\n" tail)
         :truncated? true
         :omitted-chars omitted}))))

(defn- byte-len ^long [^bytes data]
  (if data (long (alength data)) 0))

(defn- sample-streams
  "Allocate inline budget across stdout and stderr. On non-zero exit / failure
  when both streams are present, bias 2/3 of the inline budget to stderr so
  trailing stack traces are preserved."
  [^bytes stdout-bytes ^bytes stderr-bytes {:keys [failed? inline-budget max-capture]
                                            :or {inline-budget default-inline-budget
                                                 max-capture max-spill-bytes}}]
  (let [raw-out-len (byte-len stdout-bytes)
        raw-err-len (byte-len stderr-bytes)
        out-cap-trunc? (> raw-out-len max-capture)
        err-cap-trunc? (> raw-err-len max-capture)
        out-len (min raw-out-len max-capture)
        err-len (min raw-err-len max-capture)
        out-str (if (pos? out-len)
                  (String. stdout-bytes 0 (int out-len) StandardCharsets/UTF_8)
                  "")
        err-str (if (pos? err-len)
                  (String. stderr-bytes 0 (int err-len) StandardCharsets/UTF_8)
                  "")
        has-out? (pos? (.length out-str))
        has-err? (pos? (.length err-str))
        [out-budget err-budget]
        (cond
          (and has-out? has-err? failed?)
          [(quot inline-budget 3) (- inline-budget (quot inline-budget 3))]

          (and has-out? has-err?)
          [(- inline-budget (quot inline-budget 3)) (quot inline-budget 3)]

          has-err? [0 inline-budget]
          :else [inline-budget 0])
        out-sample (sample-text out-str (long out-budget))
        err-sample (sample-text err-str (long err-budget))]
    {:stdout (:text out-sample)
     :stderr (:text err-sample)
     :stdout_truncated (or (:truncated? out-sample) out-cap-trunc?)
     :stderr_truncated (or (:truncated? err-sample) err-cap-trunc?)
     :stdout_capture_truncated out-cap-trunc?
     :stderr_capture_truncated err-cap-trunc?
     :stdout_bytes out-len
     :stderr_bytes err-len}))

(defn- slice-to-cap ^bytes [^bytes data ^long cap]
  (when (and data (pos? (alength data)))
    (if (> (alength data) cap)
      (Arrays/copyOf data (int cap))
      data)))

(defn- spill!
  "Persist captured stdout/stderr bytes (up to `max-spill-bytes` each) to the
  DB-scoped sibling `tool-outputs-<digest>/` directory, bound strictly to the
  canonical DB digest, owning thread ID, and auth principal."
  [context {:keys [stdout-bytes stderr-bytes tool-name call-id]}]
  (let [{:keys [^Path dir db-digest]} (resolve-spill-dir context true)
        id (random-output-id)
        tid (:chat/thread-id context)
        principal (get-in context [:auth :principal])
        out-cap-trunc? (> (byte-len stdout-bytes) max-spill-bytes)
        err-cap-trunc? (> (byte-len stderr-bytes) max-spill-bytes)
        out-data (slice-to-cap stdout-bytes max-spill-bytes)
        err-data (slice-to-cap stderr-bytes max-spill-bytes)
        out-len (byte-len out-data)
        err-len (byte-len err-data)
        meta-map {:id id
                  :db_digest db-digest
                  :thread_id tid
                  :auth_principal principal
                  :run_id (:chat/run-id context)
                  :call_id call-id
                  :tool_name tool-name
                  :stdout_bytes out-len
                  :stderr_bytes err-len
                  :stdout_capture_truncated out-cap-trunc?
                  :stderr_capture_truncated err-cap-trunc?
                  :created_at (str (Instant/now))
                  :created_at_ms (System/currentTimeMillis)}]
    (when out-data
      (write-private-bytes! (.resolve dir (str id ".out")) out-data))
    (when err-data
      (write-private-bytes! (.resolve dir (str id ".err")) err-data))
    (write-private-bytes! (.resolve dir (str id ".meta.json"))
                          (.getBytes ^String (write-json meta-map) StandardCharsets/UTF_8))
    (prune-old-spills! context dir)
    {:output-id id
     :stdout-bytes out-len
     :stderr-bytes err-len
     :stdout-capture-truncated out-cap-trunc?
     :stderr-capture-truncated err-cap-trunc?}))

(defn- owner-thread-status
  "Fail-closed check verifying the owning thread still exists in the file-backed
  conversation store. Returns `:exists`, `:deleted`, or `:unverifiable`."
  [context store thread-id]
  (if-let [sql (and store thread-id (optional-entrypoint context :threads/sql))]
    (try
      (if (first (sql store false
                      (fn [{:keys [query]}]
                        (query "SELECT 1 FROM threads WHERE id = ?" thread-id))))
        :exists
        :deleted)
      (catch Exception _ :unverifiable))
    :unverifiable))

(defn- check-spill-authorized!
  "Require exact same canonical DB digest, owning `thread_id`, AND
  `auth_principal` (no sibling-tree, neighbor-DB, or admin bypass via the model
  tool), enforce expiry at read time, and deny reads whose owning thread has
  been deleted or cannot be verified."
  [context store caller-tid ^Path dir db-digest output-id meta]
  (let [meta-digest (:db_digest meta)
        meta-tid (:thread_id meta)
        meta-principal (:auth_principal meta)
        caller-principal (get-in context [:auth :principal])
        created-ms (long (or (:created_at_ms meta) 0))
        expired? (> (- (System/currentTimeMillis) created-ms) (retention-ms-for context))]
    (when expired?
      (delete-spill-files! dir output-id)
      (throw (ex-info (str "Tool output " output-id " has expired")
                      {:reason :expired :tool-status "failed"})))
    (when-not (and (= db-digest meta-digest)
                   (some? meta-tid)
                   (= caller-tid meta-tid)
                   (= meta-principal caller-principal))
      (throw (ex-info "Access denied: tool output belongs to a different database, thread, or principal"
                      {:reason :forbidden :tool-status "failed"})))
    (case (owner-thread-status context store meta-tid)
      :exists nil
      :deleted (do (delete-spill-files! dir output-id)
                   (throw (ex-info "Access denied: owning thread no longer exists"
                                   {:reason :forbidden :tool-status "failed"})))
      (throw (ex-info "Access denied: unable to verify owning thread"
                      {:reason :forbidden :tool-status "failed"})))))

(defn- load-authorized-stream [context store caller-tid output-id stream]
  (when-not (and (string? output-id) (re-matches valid-output-id-re output-id))
    (throw (ex-info "Invalid output_id" {:tool-status "invalid_arguments"})))
  (let [{:keys [^Path dir db-digest]} (resolve-spill-dir context false)
        meta-path (when dir (.resolve dir (str output-id ".meta.json")))
        meta-text (when meta-path (read-private-file-string meta-path))]
    (when-not meta-text
      (throw (ex-info (str "Unknown or expired tool output " output-id) {:tool-status "failed"})))
    (let [meta (read-json meta-text)
          _ (check-spill-authorized! context store caller-tid dir db-digest output-id meta)
          ext (if (= "stderr" stream) ".err" ".out")
          stream-path (.resolve dir (str output-id ext))
          text (or (read-private-file-string stream-path) "")]
      {:meta meta :text text})))

(def ^:private ^Pattern line-break-pattern (Pattern/compile "\\R"))

(defn- search-lines [^String text ^String query ^long limit]
  (let [len (.length text)
        m (.matcher line-break-pattern text)
        sb (StringBuilder.)]
    (loop [idx 1
           offset 0
           matches 0]
      (let [found? (.find m)
            line-end (if found? (.start m) len)
            next-offset (if found? (.end m) len)
            line (.substring text offset line-end)]
        (if (str/includes? line query)
          (let [entry (str idx "@" offset ": " line "\n")]
            (cond
              (<= (+ (.length sb) (.length entry)) limit)
              (do (.append sb entry)
                  (if found?
                    (recur (inc idx) next-offset (inc matches))
                    {:matches (inc matches) :truncated false :text (str sb)}))

              (zero? (.length sb))
              (let [cut (clamp-surrogate-idx entry limit -1)]
                (when (pos? cut) (.append sb entry 0 (int cut)))
                {:matches 1 :truncated true :text (str sb)})

              :else
              {:matches matches :truncated true :text (str sb)}))
          (if found?
            (recur (inc idx) next-offset matches)
            {:matches matches :truncated false :text (str sb)}))))))

(defn- invoke-read-tool-output!
  [{:keys [context store origin-thread-id]} args _stopped?]
  (let [output-id (:output_id args)
        stream (or (:stream args) "stdout")
        offset (long (or (:offset args) 0))
        limit (long (or (:limit args) 4096))
        query (:query args)
        caller-tid (or origin-thread-id (:chat/thread-id context))
        {:keys [meta ^String text]} (load-authorized-stream context store caller-tid output-id stream)
        total (.length text)
        base {:status "succeeded"
              :stderr ""
              :stderr_truncated false
              :output_id output-id
              :stream stream
              :total_chars total
              :tool_name (:tool_name meta)}]
    (if (and (string? query) (not (str/blank? query)))
      (let [{:keys [matches truncated] match-text :text} (search-lines text query limit)]
        (assoc base :stdout match-text :stdout_truncated truncated :matches matches))
      (let [start (clamp-surrogate-idx text (min total (max 0 offset)) 1)
            end (clamp-surrogate-idx text (min total (+ start limit)) -1)
            slice (if (< start end) (.substring text (int start) (int end)) "")]
        (assoc base :stdout slice :stdout_truncated (< end total) :offset start :next_offset end)))))

(def ^:private read-tool-output-spec
  {"read_tool_output"
   {:description "Read a slice or search literal text inside an opted-in spilled tool output log belonging to this conversation."
    :read-only? true
    :typed-args? true
    :arguments [{:name "output_id" :type :string :description "The tool_output identifier returned when output was spilled."}
                {:name "stream" :type :string :enum ["stdout" "stderr"] :optional true :default "stdout"
                 :description "Which captured stream to inspect (stdout or stderr)."}
                {:name "offset" :type :integer :minimum 0 :optional true :default 0
                 :description "Zero-based character offset into the stream."}
                {:name "limit" :type :integer :minimum 1 :maximum 16384 :optional true :default 4096
                 :description "Maximum number of characters to return."}
                {:name "query" :type :string :optional true
                 :description "Optional literal substring to search across lines instead of slicing by offset."}]
    :invoke-with-context! invoke-read-tool-output!}})

(defn- conditional-tools
  "Expose `read_tool_output` only when explicitly opted in via `:tools/spill-outputs? true`
  or `:tools/expose-read-tool-output? true` (context or settings). Per-tool `:spill-output? true`
  in `tool.edn` intentionally does not mutate the global visible tool catalog unless one of
  those opt-in flags is enabled, keeping catalog composition deterministic and cycle-free."
  [context]
  (let [settings (settings-for context)]
    (if (or (true? (:tools/spill-outputs? context))
            (true? (:tools/spill-outputs? settings))
            (true? (:tools/expose-read-tool-output? context))
            (true? (:tools/expose-read-tool-output? settings)))
      read-tool-output-spec
      {})))

{:target :chat/extensions
 :requires #{:json/read :json/write :llm/optional-entrypoint :llm/settings}
 :extends {:chat/extensions {:assoc-unique [:tool-outputs {:tools conditional-tools}]}}
 :provides {:harness/tool-outputs {:dir-for-context dir-for-context
                                   :max-spill-bytes max-spill-bytes
                                   :inline-budget default-inline-budget
                                   :spill-enabled? spill-enabled?
                                   :sample-streams sample-streams
                                   :spill! spill!
                                   :cleanup-threads! cleanup-threads!
                                   :load-authorized-stream load-authorized-stream}}
 :options {:harness/tool-outputs {:accepts? map?}}}
