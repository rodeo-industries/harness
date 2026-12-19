;; Connection-stateless thread views, transcript projection, and formatting primitives.
(require '[clojure.string :as str]
         '[cordis :as cordis])

(def ^:private lookup (cordis/current-lookup))
(defn- read-json [text] ((lookup :json/read) text))
(defn- write-json [value] ((lookup :json/write) value))
(defn- optional-entrypoint [ctx name] ((lookup :llm/optional-entrypoint) ctx name))
(defn- web-sources [annotations] ((lookup :llm/web-sources) annotations))

(defn- thread-title [^String prompt]
  (let [line (str/trim (first (str/split (str/trim prompt) #"\R" 2)))]
    (subs line 0 (.offsetByCodePoints line 0 (min 60 (.codePointCount line 0 (.length line)))))))

(defn- truthy-flag [v]
  (boolean (if (number? v) (not (zero? (long v))) v)))

(defn- enrich-thread-meta [base thread]
  (let [updated (if (contains? thread :updated-at) (:updated-at thread) (:updated_at thread))]
    (cond-> base
      (contains? thread :starred) (assoc :starred (truthy-flag (:starred thread)))
      (contains? thread :archived) (assoc :archived (truthy-flag (:archived thread)))
      (contains? thread :unread) (assoc :unread (truthy-flag (:unread thread)))
      (or (contains? thread :updated-at) (contains? thread :updated_at))
      (assoc :updated-at updated))))

(defn- thread-info [thread]
  (when thread
    (cond-> (enrich-thread-meta (select-keys thread [:id :title]) thread)
      (and (:visibility thread) (not= "normal" (:visibility thread)))
      (assoc :visibility (:visibility thread)))))

(defn- pending? [{:keys [role calls]}]
  (boolean (or (#{"user" "tool"} role) (pos? (or calls 0)))))

(defn- thread-summary [thread]
  (when thread
    (cond-> (enrich-thread-meta (select-keys thread [:id :title :head :kind :visibility]) thread)
      (contains? thread :role) (assoc :pending (pending? thread)))))

(defn- file-info [file]
  (select-keys file [:uuid :name :path]))

(def ^:private attachment-extension-types
  (into {}
        (for [[kind exts]
              {"pdf" ["pdf"]
               "docx" ["docx"]
               "richtext" ["doc" "rtf" "odt"]
               "image" ["png" "jpg" "jpeg" "jfif" "gif" "webp" "tif" "tiff" "bmp" "heic" "heif" "avif" "svg" "ico" "jp2"]
               "archive" ["zip" "tar" "gz" "tgz" "bz2" "xz" "7z" "rar"]
               "spreadsheet" ["xlsx" "xls" "ods"]
               "table" ["csv" "tsv"]
               "presentation" ["pptx" "odp"]
               "email" ["eml" "msg"]
               "html" ["html" "htm" "mhtml" "mht"]
               "video" ["mp4" "mov" "m4v" "webm" "mkv" "avi" "wmv" "mts" "m2ts"]
               "audio" ["mp3" "wav" "m4a" "ogg" "flac" "aac"]
               "text" ["txt" "md" "markdown" "log" "json" "jsonl" "xml" "yaml" "yml" "edn"
                       "srt" "vtt" "sql" "ini" "cfg" "py" "js" "ts" "css"]}
              ext exts]
          [ext kind])))

(defn- detect-attachment-type [file]
  (let [name (some-> (or (:name file) (:path file)) str str/lower-case)
        ext (some->> name (re-find #"\.([^./\\]+)$") second)
        ctype (some-> (or (:content_type file) (:content-type file))
                      str
                      (str/split #";" 2)
                      first
                      str/trim
                      str/lower-case)]
    (or (get attachment-extension-types ext)
        (cond
          (str/blank? ctype) nil
          (= ctype "application/pdf") "pdf"
          (str/starts-with? ctype "image/") "image"
          (str/starts-with? ctype "video/") "video"
          (str/starts-with? ctype "audio/") "audio"
          (= ctype "text/html") "html"
          (#{"text/csv" "text/tab-separated-values"} ctype) "table"
          (= ctype "message/rfc822") "email"
          (#{"application/zip" "application/x-tar" "application/gzip"
             "application/x-bzip2" "application/x-xz" "application/x-7z-compressed"
             "application/vnd.rar"} ctype) "archive"
          (str/starts-with? ctype "text/") "text"
          :else "binary"))))

(defn- prompt-file-info [file]
  (let [ctype (or (:content_type file) (:content-type file))
        bsize (or (:byte_size file) (:byte-size file) (:size_bytes file))
        kind (detect-attachment-type file)]
    (cond-> (file-info file)
      kind (assoc :type kind)
      (and (string? ctype) (not (str/blank? ctype))) (assoc :content_type ctype)
      (integer? bsize) (assoc :byte_size bsize))))

(defn- display-message [{:keys [message attachments]}]
  (cond-> message
    (seq attachments) (assoc :attachments (mapv file-info attachments))))

(defn- project-entry [projectors {:keys [message attachments attachment-digests] :as entry}]
  ;; Read-only extensions can refresh evidence for a historical tool result.
  ;; Never rewrite the receipt, its execution status, call ID or role.
  (if-let [result (when (and (= "tool" (:role message)) (seq projectors) (string? (:content message)))
                    (try (let [r (read-json (:content message))] (when (map? r) r))
                         (catch Exception _ nil)))]
    (let [hashes (or attachment-digests (mapv :sha256 attachments))
          projected (reduce (fn [out project]
                              (let [next-out (project out hashes)]
                                (when-not (and (map? next-out) (= (:status result) (:status next-out)))
                                  (throw (ex-info "Invalid tool result projection." {:reason :invalid-projection})))
                                next-out))
                            result projectors)]
      (if (= projected result) entry (assoc-in entry [:message :content] (write-json projected))))
    entry))

(defn- project-history [installed history]
  (let [projectors (keep :project-tool-result installed)]
    (if (seq projectors) (map #(project-entry projectors %) history) history)))

(defn- model-message [{:keys [message attachments]}]
  (let [prompt-attachments (when (seq attachments) (mapv prompt-file-info attachments))]
    (cond-> (dissoc message :scope :attachments)
      (and (= "user" (:role message)) (seq prompt-attachments))
      (update :content str "\n\nAttached documents (UUID and name)\n" (write-json prompt-attachments))
      (seq (:scope message))
      (update :content str (apply str (for [[_ {:keys [prompt-context]}] (sort-by key (:scope message))
                                            :when (seq prompt-context)]
                                        (str "\n\n" prompt-context)))))))

(defn- model-history [context history]
  ;; Respect an application that has already replaced the per-message encoder.
  (let [installed (map val (sort-by key (optional-entrypoint context :chat/extensions)))
        encode (:model-message (optional-entrypoint context :harness/threads))]
    (mapv (or encode model-message) (project-history installed history))))

(defn- empty-result [status message]
  {:status status :message message :stdout "" :stderr "" :stdout_truncated false :stderr_truncated false})

(defn- checked-outcome [result]
  (if (and (map? result) (string? (:status result)) (not (str/blank? (:status result))))
    result
    (empty-result "unconfirmed" "The tool returned no outcome. Verify its effect before repeating the call.")))

(defn- diagnostic-line [text]
  (when (string? text)
    (let [lines (keep #(not-empty (str/trim (str/replace % #"\p{Cc}" " "))) (str/split text #"\R"))
          first-line (first lines)]
      (if (= first-line "Traceback (most recent call last):")
        (or (last (filter #(re-find #"^(?:[\w.]+:\s|[\w.]*(?:Error|Exception|Exit|Interrupt)$)" %) lines))
            first-line)
        first-line))))

(defn- tool-outcome [result]
  (let [{:keys [status message stderr exit_code verification_status]} (checked-outcome result)
        ^String detail (when-not (#{"running" "succeeded"} status)
                         (or (diagnostic-line message) (diagnostic-line stderr)
                             (when (and (integer? exit_code) (not (zero? exit_code)))
                               (str "Process exited with code " exit_code "."))))]
    (cond-> {:status status}
      (not= status "running") (assoc :category ((lookup :llm/tool-category) status))
      (string? verification_status) (assoc :verification-status verification_status)
      detail (assoc :detail (if (> (.codePointCount detail 0 (.length detail)) 400)
                              (str (subs detail 0 (.offsetByCodePoints detail 0 399)) "…")
                              detail)))))

(defn- transcript [thread history citations annotation-hooks]
  (loop [entries (seq history), turn 0, names {}, tool-results [], rows []]
    (if-let [{:keys [id model finish-reason] :as entry} (first entries)]
      (let [{:keys [role content refusal tool_calls tool_call_id] :as message}
            (display-message entry)
            turn (if (= "user" role) (inc turn) turn)
            names (cond
                    (= "user" role) {}
                    (seq tool_calls) (into {} (map (fn [c] [(:id c) [id (or (get-in c [:function :name])
                                                                             (get-in c [:custom :name]))]])) tool_calls)
                    :else names)
            [call-message tool-name] (get names tool_call_id)
            outcome (when (and (= "tool" role) (string? content))
                      (try (read-json content) (catch Exception _ nil)))
            tool-results (cond
                           (= "user" role) []
                           (and (seq annotation-hooks) tool-name outcome)
                           (conj tool-results {:id tool_call_id :name tool-name :outcome outcome})
                           :else tool-results)
            sources (when (= "assistant" role)
                      (web-sources (concat (when (and (empty? tool_calls) (seq tool-results))
                                             (mapcat #(% tool-results) annotation-hooks))
                                           (:annotations message))))
            row (if (= "tool" role)
                  (cond-> (assoc (tool-outcome outcome) :role role :turn turn :name tool-name :id id
                                 :call-id tool_call_id :call-message call-message)
                    (seq (:attachments message)) (assoc :attachments (:attachments message)))
                  (when (or (empty? tool_calls) (seq content) (seq refusal) (seq sources))
                    (cond-> (assoc (select-keys message [:role :content :refusal :attachments]) :turn turn :id id)
                      (seq sources) (assoc :web-sources sources)
                      (get citations id) (assoc :citations
                                                (mapv #(dissoc % :text :offset :next-offset) (get citations id)))
                      model (assoc :model model)
                      (:usage entry) (assoc :usage (:usage entry))
                      finish-reason (assoc :finish-reason finish-reason)
                      (seq tool_calls) (assoc :intermediate true))))]
        (recur (next entries) turn names tool-results (cond-> rows row (conj row))))
      {:thread (thread-info thread) :pending (pending? thread) :messages rows})))

(defn- search-location [history {target :message kind :kind}]
  (loop [[entry & more] history, turn 0]
    (when entry
      (let [message (:message entry)
            turn (if (= "user" (:role message)) (inc turn) turn)]
        (if (= target (:id entry))
          (cond-> {:message target :turn turn}
            (and (= "tool-image" kind) (= "tool" (:role message)))
            (assoc :image (:image-url message)))
          (recur more turn))))))

(defn- list-threads
  ([context store] (list-threads context store {}))
  ([context store opts]
   (let [raw (((:entrypoint-value context) :threads/list) store opts)]
     (mapv thread-summary raw))))

(defn- open-thread [context store id]
  (((:entrypoint-value context) :threads/open) store id))

(defn- create-thread!
  ([context store title-or-opts]
   (if (map? title-or-opts)
     (create-thread! context store (:title title-or-opts) (dissoc title-or-opts :title))
     (create-thread! context store title-or-opts {})))
  ([context store title opts]
   (((:entrypoint-value context) :threads/new!) store (or title "New conversation") opts)))

(defn- fork-thread! [context store thread-or-id turn title]
  (let [thread (if (map? thread-or-id) thread-or-id (open-thread context store thread-or-id))]
    (((:entrypoint-value context) :threads/fork!) store thread turn title)))

(defn- update-thread! [context store id patch]
  (let [updater (or (optional-entrypoint context :threads/update!)
                    (throw (ex-info "Thread updates are unavailable" {:reason :unavailable})))]
    (updater store id patch)))

(defn- delete-thread! [context store id]
  (let [deleter (or (optional-entrypoint context :threads/delete!)
                    (throw (ex-info "Thread deletion is unavailable" {:reason :unavailable})))]
    (deleter store id)))

(defn- active-run-id-for [context store thread-id]
  (when (and thread-id store)
    (when-let [sql (optional-entrypoint context :threads/sql)]
      (:id (first (sql store false
                       (fn [{:keys [query]}]
                         (query "SELECT id FROM runs
                                  WHERE thread_id = ? AND status IN ('queued', 'running', 'cancelling')
                                  ORDER BY created_at DESC LIMIT 1"
                                thread-id))))))))

(defn- thread-view
  "Build a stateless, consistent transcript view for `thread` (map, id, or nil for home view).
  When `include-meta?` is true, also returns `:head`, `:cursor`, and `:active-run-id`."
  ([context store thread] (thread-view context store thread {}))
  ([context store thread-or-id {:keys [include-meta? search-anchor]}]
   (let [ep (:entrypoint-value context)
         events (optional-entrypoint context :harness/events)
         sql (when store (optional-entrypoint context :threads/sql))
         read-core (fn []
                     ;; Capture the replay boundary and core thread/history/run projection
                     ;; within one read-only SQLite snapshot.
                     (let [cursor (when (and include-meta? events store)
                                    ((:latest-cursor events) context store))
                           thread (when thread-or-id
                                    (if (and (map? thread-or-id) (not include-meta?))
                                      thread-or-id
                                      (open-thread context store (if (map? thread-or-id) (:id thread-or-id) thread-or-id))))
                           history (when thread ((ep :threads/history) store thread))
                           active-run-id (when (and include-meta? thread)
                                           (active-run-id-for context store (:id thread)))]
                       {:cursor cursor :thread thread :history history :active-run-id active-run-id}))
         {:keys [cursor thread history active-run-id]} (if sql
                                                         (sql store false (fn [_] (read-core)))
                                                         (read-core))
         extensions (or (optional-entrypoint context :chat/extensions) {})
         installed (map val (sort-by key extensions))
         projected (project-history installed history)
         citations (when-let [cite (optional-entrypoint context :documents/citations)]
                     (try
                       (cite (assoc context :chat/store store) history)
                       (catch clojure.lang.ArityException _
                         (cite history))))
         source-types (optional-entrypoint context :documents/source-extensions)
         session-info {:context context :store store :thread thread}
         base (cond-> (reduce (fn [result {:keys [state]}]
                                (if state (merge result (state session-info)) result))
                              (transcript thread projected citations (keep :answer-annotations installed))
                              installed)
                (optional-entrypoint context :documents/with-import!) (assoc :can-attach true)
                source-types (assoc :source-extensions source-types)
                search-anchor (assoc :search-hit (search-location history search-anchor)))]
     (if include-meta?
       (cond-> (assoc base
                      :head (:head thread)
                      :cursor (or cursor 0))
         thread (assoc :active-run-id active-run-id))
       base))))

{:requires #{:json/read :json/write :llm/optional-entrypoint :llm/web-sources :llm/tool-category
             :threads/list :threads/open :threads/new! :threads/fork! :threads/history}
 :provides {:harness/threads {:list list-threads
                              :open open-thread
                              :create! create-thread!
                              :update! update-thread!
                              :delete! delete-thread!
                              :fork! fork-thread!
                              :view thread-view
                              :search-location search-location
                              :thread-title thread-title
                              :thread-info thread-info
                              :thread-summary thread-summary
                              :file-info file-info
                              :display-message display-message
                              :model-message model-message
                              :model-history model-history
                              :pending? pending?
                              :empty-result empty-result
                              :checked-outcome checked-outcome
                              :diagnostic-line diagnostic-line
                              :tool-outcome tool-outcome
                              :transcript transcript}}
 :options {:harness/threads {:accepts? map?}}}
