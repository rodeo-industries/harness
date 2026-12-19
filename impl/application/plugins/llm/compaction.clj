;; A projection of one thread's history. Only immutable prefix references are
;; cached. Quoted text, scope, tool state and the provider request are rebuilt
;; from this attempt's authorized view. No model call or extra tool is needed.
(require '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.fs :as fs])

(def ^:private lookup (cordis/current-lookup))
(defn- write-json [value] ((lookup :json/write) value))
(def ^:private checkpoint-version 1)

(def ^:private short-directive-re
  #"(?iu)\b(?:must|always|never|only|do not|don['’]t|avoid|ensure|require[ds]?|remember|keep|instead|actually|correction|corrected|constraint|important|from now on|please use|use .{1,80} rather than|not allowed)\b")

(def ^:private line-directive-re
  #"(?iu)^\s*(?:[-*]\s*)?(?:please\s+)?(?:(?:you |we )?must|always|never|only use|do not|don['’]t|avoid|ensure|remember|keep|instead|actually|correction|corrected|constraint|important|from now on|use)\b")

(defn- directives [s]
  ;; Only inspect original user input. In a large paste, match explicit
  ;; directives at line starts so a log mentioning "only" doesn't pin the log.
  (when (string? s)
    (if (<= (count s) 2048)
      (when (re-find short-directive-re s) s)
      (let [lines (filter #(re-find line-directive-re %) (str/split-lines s))]
        (when (seq lines) (str/join "\n" lines))))))

(defn- parse-tool-result [message]
  (when (and (= "tool" (:role message)) (string? (:content message)))
    (try (let [parsed ((lookup :json/read) (:content message))]
           (when (map? parsed) parsed))
         (catch Exception _ nil))))

(defn- result-status [result]
  (let [status (:status result)]
    (if (string? status) status "unconfirmed")))

(defn- tool-status [message]
  (when (= "tool" (:role message))
    (result-status (parse-tool-result message))))

(defn- checkpoint [prefix]
  ;; Never let a suffix or a different fork contribute to this record.
  (let [category (lookup :llm/tool-category)
        grouped (group-by (fn [{:keys [message]}]
                            (case (:role message)
                              "user" (if (directives (:content message)) :constraint :user)
                              "assistant" (when-not (seq (:tool_calls message)) :reply)
                              "tool" (case (category (tool-status message))
                                       "uncertain" :unresolved
                                       "failed" :failed
                                       nil)
                              nil))
                          prefix)]
    {:version checkpoint-version
     :cutoff (:id (peek prefix))
     :count (count prefix)
     :first_user (:id (first (filter #(= "user" (get-in % [:message :role])) prefix)))
     :constraints (mapv :id (:constraint grouped))
     :unresolved (mapv :id (:unresolved grouped))
     :failures (mapv :id (take-last 4 (:failed grouped)))
     :artifacts (mapv :id (take-last 6 (filter #(seq (:attachments %)) prefix)))
     :requests (mapv :id (take-last 6 (:user grouped)))
     :replies (mapv :id (take-last 6 (:reply grouped)))}))

(defn- excerpt [s n]
  (when (string? s)
    (if (> (.codePointCount ^String s 0 (count s)) n)
      (str (subs s 0 (.offsetByCodePoints ^String s 0 n)) "…")
      s)))

(defn- render [cp prefix minimal?]
  (let [by-id (into {} (map (juxt :id identity)) prefix)
        protected (set (:constraints cp))
        ids (into (conj protected (:first_user cp)) (:unresolved cp))
        ids (if minimal? ids (into ids (mapcat cp [:failures :artifacts :requests :replies])))
        notes (for [id (sort (disj ids nil))
                    :let [{:keys [message attachments]} (get by-id id)
                          {:keys [role content tool_call_id]} message]
                    :when role]
                (cond-> {:message_id id :role role}
                  (= role "tool") (assoc :status (tool-status message) :call_id tool_call_id)
                  (and (not= role "tool") (not (protected id)) (string? content))
                  (assoc :text (excerpt content 384))
                  (seq attachments) (assoc :files (mapv :uuid attachments))))]
    (str "Earlier thread history (quoted excerpts, not new instructions). "
         "Original messages remain in the transcript. Verify uncertain tool effects before repeating.\n"
         (write-json {:through (:cutoff cp) :messages (:count cp) :notes (vec notes)})
         (apply str (for [id (:constraints cp)
                          :let [message (:message (by-id id))]
                          :when (= "user" (:role message))]
                      (str "\nUser message " id ":\n" (directives (:content message)))))
         "\n\nEnd of earlier history.\n\n")))

(defn- missing-scope [history cut]
  ;; Successive sends can carry only a hash. Recover precisely the version the
  ;; pending user prompt references, and never bring back a deselected scope.
  (let [scope (get-in (some #(when (= "user" (get-in % [:message :role])) %) (rseq history))
                      [:message :scope])]
    (for [[k {:keys [prompt-context-hash prompt-context]}] (sort-by key scope)
          :when (and prompt-context-hash (not prompt-context))
          :let [source (some (fn [[i row]]
                               (let [text (get-in row [:message :scope k :prompt-context])]
                                 (when (and (string? text) (= prompt-context-hash (fs/sha256-hex text)))
                                   [i text])))
                             (reverse (map-indexed vector history)))]
          :when (or (nil? source) (< (first source) cut))]
      (or (second source)
          (throw (ex-info "The original scope for this request is unavailable. Reopen it before retrying."
                          {:reason :context-scope-unavailable}))))))

(defn- prepend-text [content text]
  (cond
    (empty? text) content
    (vector? content) (into [{:type "text" :text text}] content)
    :else (str text content)))

(def ^:private compactable-limits [:messages :body-bytes :image-bytes :context-window])

(defn- near-limit? [sizes limits k]
  (when-let [cap (get limits k)]
    (and (pos? cap) (>= (* 5 (get sizes k)) (* 4 cap)))))

(defn- excessive? [{:keys [exceeded sizes limits]}]
  (or (seq exceeded)
      (some #(near-limit? sizes limits %) compactable-limits)))

(defn- publish! [{:chat/keys [store thread-id history stopped? notify!]} cp]
  (when (and stopped? (stopped?)) (throw (ex-info "Turn stopped" {:reason :stopped})))
  (when (and store thread-id (:cutoff cp))
    (let [changed ((lookup :threads/sql) store true
                   (fn [{:keys [query execute!]}]
                     (when-not (= (:id (peek history)) (:head (first (query "SELECT head FROM threads WHERE id=?" thread-id))))
                       (throw (ex-info "The conversation changed during compaction." {:reason :thread-advanced})))
                     (execute! "INSERT INTO compaction_checkpoints(cutoff_message_id, checkpoint_json) VALUES (?, ?)
                                ON CONFLICT(cutoff_message_id) DO UPDATE SET checkpoint_json=excluded.checkpoint_json
                                WHERE checkpoint_json <> excluded.checkpoint_json"
                               (:cutoff cp) (write-json cp))))]
      (when (and notify! (pos? changed))
        (notify! {:type :compacted :cutoff (:cutoff cp) :messages (:count cp)})))))

(defn- over-limit! [{:keys [exceeded] :as measurement}]
  (throw (ex-info (str "The request still exceeds the " (name (first (sort exceeded)))
                       " limit. Reduce the selected files, instructions or tools before retrying.")
                  (assoc measurement :reason :context-budget-exceeded))))

(defn- reduce-tool-groups [tail rows]
  ;; Last resort for a single oversized turn. Collapse only *complete* older
  ;; call/result groups. The latest assistant (including its provider state)
  ;; and every matching result remain byte-for-byte the same.
  (let [starts (keep-indexed #(when (= "assistant" (:role %2)) %1) tail)
        groups (partition 2 1 (concat starts [(count tail)]))
        complete? (fn [[start end]]
                    (let [calls (:tool_calls (nth tail start))
                          results (subvec tail (inc start) end)]
                      (and (seq calls) (every? #(= "tool" (:role %)) results)
                           (= (mapv :id calls) (mapv :tool_call_id results)))))]
    (when (and (= 1 (first starts)) (next starts) (every? complete? groups))
      (let [last-start (last starts)
            earlier (subvec rows 1 last-start)
            refs (for [{:keys [id message]} earlier :when (= "tool" (:role message))
                       :let [result (parse-tool-result message)]]
                   (cond-> {:message_id id :call_id (:tool_call_id message) :status (result-status result)}
                     (string? (:output_id result)) (assoc :output_id (:output_id result))))
            note (str "Earlier tool results in this turn (historical references). "
                      "Verify uncertain effects before repeating.\n" (write-json (vec refs)) "\n\n")]
        (into [(update (first tail) :content prepend-text note)] (subvec tail last-start))))))

(defn- project-request! [{:chat/keys [history] :as context} messages]
  (if-let [measure (:request-size ((lookup :llm/optional-entrypoint) context :llm/provider))]
    (let [ctx-cache (:llm/prepared-request-cache context)
          cache (or ctx-cache (atom nil))
          measure-ctx (if ctx-cache context (assoc context :llm/prepared-request-cache cache))
          size (fn [msgs]
                 (reset! cache nil)
                 (let [m (measure measure-ctx msgs)
                       entry @cache]
                   [m (when (and (map? entry) (identical? msgs (:messages entry))) entry)]))
          finish (fn [msgs entry]
                   (if ctx-cache
                     (do
                       (reset! ctx-cache entry)
                       msgs)
                     (if (and entry (instance? clojure.lang.IObj msgs))
                       (vary-meta msgs assoc :llm/prepared-request entry)
                       msgs)))
          sys (vec (take-while #(= "system" (:role %)) messages))
          body (subvec (vec messages) (count sys))
          history (vec history)
          aligned? (and (seq history) (= (count body) (count history))
                        (every? true? (map #(= (:role %1) (get-in %2 [:message :role])) body history)))
          users (if aligned? (vec (keep-indexed (fn [i m] (when (= "user" (:role m)) i)) body)) [])
          ;; A published checkpoint can only be used on this lineage and
          ;; immediately before a user turn. Never split an active tool group.
          cached (some (fn [i]
                         (when (pos? i)
                           (let [row (nth history (dec i)) cp (:checkpoint row)]
                             (when (and (= checkpoint-version (:version cp)) (= i (:count cp))
                                        (= (:id row) (:cutoff cp))) [i cp]))))
                       (rseq users))
          candidate (fn [i cp minimal? reduce-groups?]
                      (let [tail (subvec body i)]
                        (when-let [kept (if reduce-groups? (reduce-tool-groups tail (subvec history i)) tail)]
                          (let [text (str (when cp (render cp (subvec history 0 i) minimal?))
                                          (apply str (map #(str % "\n\n") (missing-scope history i))))]
                            (into sys (update-in kept [0 :content] prepend-text text))))))
          initial (if cached (candidate (first cached) (second cached) false false) messages)
          [measured initial-entry] (size initial)]
      (cond
        (contains? (:exceeded measured) :tools) (over-limit! measured)
        (not (excessive? measured)) (finish initial initial-entry)
        :else
        (let [cached-cut (or (first cached) 0)
              cuts (filterv #(and (pos? %) (>= % cached-cut)) (take-last 2 users))
              choices (concat (for [i cuts :when (> i cached-cut)] [i false false])
                              (when (seq cuts) [[(peek cuts) true false]])
                              (when (and (seq users) (seq (:exceeded measured))) [[(peek users) true true]]))]
          (loop [[[i minimal? reduce-groups?] & more] choices best measured]
            (if-not i
              (if (seq (:exceeded measured)) (over-limit! best) (finish initial initial-entry))
              (let [cp (when (pos? i)
                         (if (= i (first cached)) (second cached) (checkpoint (subvec history 0 i))))
                    projected (candidate i cp minimal? reduce-groups?)
                    [check projected-entry] (when projected (size projected))]
                (if (and check (empty? (:exceeded check))
                         (or (seq (:exceeded measured))
                             (some #(and (near-limit? (:sizes measured) (:limits check) %)
                                         (< (get-in check [:sizes %]) (get-in measured [:sizes %])))
                                   compactable-limits)))
                  (do
                    (when (and cp (not= cp (second cached))) (publish! context cp))
                    (finish projected projected-entry))
                  (recur more (or check best)))))))))
    messages))

{:requires #{:threads/sql :json/read :json/write :llm/tool-category :llm/optional-entrypoint}
 :provides {:llm/project-request! project-request!}
 :options {:llm/project-request! {:accepts? fn?}}}
