;; Terminal chat client speaking HTTP/1.1 + SSE to a Cordis server.
;; Default mode starts an in-process loopback server on 127.0.0.1:0 (stopped on exit);
;; --ephemeral spawns an owner-bound child server; --server URL connects externally.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis :as cordis])
(import '[java.io BufferedInputStream BufferedReader ByteArrayOutputStream InputStream Reader]
        '[java.net URI URLEncoder]
        '[java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
        '[java.nio.charset StandardCharsets]
        '[java.time Duration Instant]
        '[java.util Collections UUID WeakHashMap]
        '[java.util.concurrent CountDownLatch LinkedBlockingQueue TimeUnit]
        '[java.util.concurrent.atomic AtomicBoolean])

(defn- optional-entrypoint [ctx k]
  (when-let [ep (:entrypoint-value ctx)]
    (try
      (ep k)
      (catch clojure.lang.ExceptionInfo e
        (when-not (= k (:name (ex-data e))) (throw e))))))

(def ^:private help-text
  (str "/new [title]          Start a conversation\n"
       "/threads              List saved conversations\n"
       "/open ID              Read a conversation and continue it\n"
       "/fork TURN [title]    Branch after a numbered turn (0 starts at the root)\n"
       "/retry                Generate a reply to the pending prompt\n"
       "/attach PATH          Attach a local file to the next message\n"
       "/clear-attachments    Clear queued attachments\n"
       "/subagents            List subagent invocations for the open conversation\n"
       "/models               List models at the configured endpoint\n"
       "/model [ID]           Show or set the model for this endpoint\n"
       "/plugins              List loaded plugins and their phases\n"
       "/reload [ID]          Hot-reload one plugin or all attached plugins\n"
       "/cu status            Show computer-use status, permissions, and pending approvals\n"
       "/cu enable|disable    Enable or disable computer-use tools\n"
       "/cu mode MODE         Set approval mode (read-only|ask-mutating|ask-sensitive|allow-session)\n"
       "/cu kill|reset        Engage or reset the computer-use kill switch\n"
       "/integrations         List Google / MS365 integration providers and connected accounts\n"
       "/integrations connect PROVIDER [LABEL]  Start browser OAuth sign-in\n"
       "/integrations enable|disable|disconnect PROVIDER ACCOUNT  Manage a connected account\n"
       "/help                 Show commands\n"
       "/quit                 Exit\n"
       "Enter a line to chat. Use // to send a leading slash. Ctrl-C stops the active turn."))

(defn- printable [s]
  (str/replace (str s) #"[\u0000-\u0008\u000b-\u001f\u007f-\u009f\u200e-\u200f\u202a-\u202e\u2066-\u2069]" ""))

(defn- url-encode [s]
  (str/replace (URLEncoder/encode (str s) StandardCharsets/UTF_8) "+" "%20"))

(defn- emit! [s] (print (printable s)) (flush))
(defn- show-thread [{:keys [id title]}]
  (println (str "Thread " (printable id) "  " (printable title))))

(defn- report! [e]
  (let [{:keys [reason pending id]} (ex-data e)]
    (binding [*out* *err*]
      (println (str (when-not (= :stopped reason) "Error: ")
                    (printable (or (ex-message e) (.getSimpleName (class e))))
                    (case reason
                      :thread-advanced (str ". Use /open " (printable id) " to reload it.")
                      :model-required ". Use /model ID."
                      :prompt-pending ". Use /retry."
                      "")
                    (when pending (str " Prompt saved in thread " (printable id) ". Use /retry."))))
      (flush))))

(defn- tool-line [{:keys [name status detail]}]
  (str (printable name) " · "
       (str/replace (printable (or status "unknown")) "_" " ")
       (when detail (str " · " (printable detail)))))

(defn- show-web-sources [sources]
  (doseq [{:keys [url title]} sources]
    (println (str "   Source  " (when title (str (printable title) " · ")) (printable url)))))

(defn- show-history [{:keys [thread messages pending]}]
  (show-thread thread)
  (doseq [{:keys [turn role content refusal attachments] :as row} messages]
    (println (str (printable turn) " " (printable role) "> "
                  (if (= "tool" role)
                    (printable (tool-line row))
                    (str (printable content) (printable refusal)))))
    (doseq [{:keys [name]} attachments] (println "   Attachment" (printable name)))
    (show-web-sources (:web-sources row)))
  (when pending (println "Pending prompt. Use /retry.")))

(defn- show-subagents [invocations]
  (if (seq invocations)
    (doseq [{:keys [invocation-id child-thread-id role status depth]} invocations]
      (println (str "  " (printable invocation-id)
                    "  thread=" (printable child-thread-id)
                    "  role=" (printable (or role "default"))
                    "  depth=" (printable depth)
                    "  status=" (printable status))))
    (println "No subagent invocations for this conversation.")))

(def ^:private cu-valid-modes
  #{"read-only" "ask-mutating" "ask-sensitive" "allow-session"})

(defn- format-cu-target [target]
  (cond
    (string? target) (not-empty (str/trim target))
    (map? target)
    (let [app (or (:app-name target) (:app_name target) (:app-id target) (:app_id target))
          title (or (:title target) (:window-title target) (:window_title target))]
      (cond
        (and (not-empty app) (not-empty title) (not= app title))
        (str app " · " title)
        (not-empty app) app
        (not-empty title) title
        :else nil))
    :else nil))

(defn- show-cu-status [st]
  (let [enabled? (boolean (or (:enabled st) (:enabled? st)))
        killed? (boolean (or (:killed st) (:killed? st)))
        active? (boolean (or (:active st) (:active? st)))
        mode (let [m (or (:approval-mode st) (:approval_mode st) "ask-mutating")]
               (if (keyword? m) (name m) (str m)))
        driver (:driver st)
        perms (:permissions st)
        pending (or (:pending-approvals st) (:pending_approvals st) [])]
    (println (str "Computer Use: " (if enabled? "enabled" "disabled")
                  " (mode: " (printable mode)
                  ", active: " active?
                  ", killed: " killed?
                  (when-let [r (and killed? (or (:kill-reason st) (:kill_reason st)))]
                    (str " [" (printable r) "]"))
                  ")"))
    (when (or (:os st) (map? driver))
      (println (str "  OS: " (printable (or (:os st) "unknown"))
                    (when (map? driver)
                      (str "  Driver: "
                           (cond
                             (:running driver) (str "running" (when (:pid driver) (str " (pid " (:pid driver) ")")))
                             (:error driver) (str "error (" (printable (:error driver)) ")")
                             (false? (:available driver)) "unavailable"
                             :else "stopped"))))))
    (when (map? perms)
      (let [ax (:accessibility perms)
            sr (if (contains? perms :screen_recording) (:screen_recording perms) (:screen-recording perms))
            uipi (or (:uipi_integrity perms) (:uipi-integrity perms))]
        (println (str "  Permissions: "
                      (str/join ", "
                                (remove nil?
                                        [(when (some? ax) (str "accessibility=" ax))
                                         (when (some? sr) (str "screen_recording=" sr))
                                         (when (some? uipi) (str "uipi_integrity=" (printable uipi)))]))))))
    (println (str "  Pending approvals: " (count pending)))
    (doseq [ap pending]
      (println (str "    [" (printable (:id ap)) "] "
                    (printable (or (:summary ap) (:action ap) (:tool-name ap) "action"))
                    (when-let [t (format-cu-target (:target ap))]
                      (str " (" (printable t) ")")))))))

(defn- cu-can-allow-app? [approval]
  (let [v (cond
            (contains? approval :can-allow-app) (:can-allow-app approval)
            (contains? approval :can_allow_app) (:can_allow_app approval)
            :else true)]
    (not (false? v))))

(defn- parse-expires-ms [approval]
  (let [raw (or (:expires-at approval) (:expires_at approval))]
    (cond
      (integer? raw) (long raw)
      (string? raw) (try (.toEpochMilli (Instant/parse (str/trim raw)))
                         (catch Exception _ nil))
      :else nil)))

(def ^:private ^java.util.Map reader-owners
  ;; Share one stdin owner per Reader across sessions and plugin reloads (via a shared
  ;; runtime var rather than System/getProperties) so a prior session's blocked readLine
  ;; thread can never consume and discard the next session's first line.
  (let [v (intern (create-ns 'cordis.llm.runtime-state) 'tui-stdin-owners)]
    (alter-var-root v (fn [cur]
                        (if (instance? java.util.Map cur)
                          cur
                          (Collections/synchronizedMap (WeakHashMap.)))))
    @v))

(defn- make-stdin-owner
  "Bounded, session-owned line-reader over `reader` using BufferedReader.readLine so
  EOF, partial lines before EOF, and delayed CR/LF are handled natively, unclaimed
  lines can be handed back on approval retirement, and `:close!` stops the reader."
  [^Reader reader]
  (let [^BufferedReader br (if (instance? BufferedReader reader) reader (BufferedReader. reader))
        q (LinkedBlockingQueue. 64)
        pushback (atom nil)
        eof? (AtomicBoolean. false)
        closed? (AtomicBoolean. false)
        worker (doto (Thread. ^Runnable
                       (fn []
                         (try
                           (loop []
                             (when-not (.get closed?)
                               (let [line (.readLine br)]
                                 (if (some? line)
                                   (loop []
                                     (when-not (.get closed?)
                                       (if (.offer q [:line line] 50 TimeUnit/MILLISECONDS)
                                         true
                                         (recur))))
                                   (do (.set eof? true) (.offer q [:eof nil]))))
                               (when (and (not (.get eof?)) (not (.get closed?)))
                                 (recur))))
                           (catch InterruptedException _
                             (.set eof? true))
                           (catch Throwable _
                             (.set eof? true)
                             (.offer q [:eof nil]))))
                       "cordis-tui-stdin")
                 (.setDaemon true)
                 (.start))
        take-pushback! (fn []
                         (let [[old _] (swap-vals! pushback (constantly nil))]
                           old))]
    {:read-line! (fn []
                   (if-let [[kind val] (take-pushback!)]
                     (when (= :line kind) val)
                     (if (and (.get eof?) (.isEmpty q))
                       nil
                       (let [[kind val] (try (.take q) (catch InterruptedException _ [:eof nil]))]
                         (when (= :line kind) val)))))
     :poll-line! (fn [^long timeout-ms]
                   (if-let [pb (take-pushback!)]
                     pb
                     (if (and (.get eof?) (.isEmpty q))
                       [:eof nil]
                       (let [item (try (.poll q timeout-ms TimeUnit/MILLISECONDS)
                                       (catch InterruptedException _ nil))]
                         (cond
                           (some? item) item
                           (.get eof?) [:eof nil]
                           :else nil)))))
     :unread-line! (fn [item]
                     (when item
                       (reset! pushback item)))
     :close! (fn []
               (.set closed? true)
               (.interrupt worker)
               (.clear q)
               (.offer q [:eof nil])
               true)}))

(defn- ensure-stdin-owner [source]
  (if (and (map? source) (:poll-line! source))
    source
    (locking reader-owners
      (or (.get reader-owners source)
          (let [owner (make-stdin-owner ^Reader source)]
            (.put reader-owners source owner)
            owner)))))

(defn- read-line-while
  "Reads a line via a single stdin owner without blocking past retirement.
  Interrupts wake immediately when an approval is resolved or retired; falls back
  to a 200ms poll for deadline expiration. Returns [:line s], [:eof nil], or [:retired nil]."
  [source still-active?]
  (let [owner (ensure-stdin-owner source)
        poll-line! (:poll-line! owner)]
    (loop []
      (if-not (still-active?)
        [:retired nil]
        (if-let [item (poll-line! 200)]
          (if (still-active?)
            item
            (do
              (when (= :line (first item))
                ((:unread-line! owner) item))
              [:retired nil]))
          (recur))))))

(defn- apply-approval-action! [f ok-msg err-prefix]
  (try
    (f)
    (println ok-msg)
    (catch Exception e
      (println (str err-prefix ": " (printable (ex-message e)))))))

(defn- prompt-cu-approval!
  "Interactively prompt the TUI user for a computer-use approval decision without
  leaving an orphaned thread blocked on stdin. Calls `decide!` with (id decision)
  or `kill!` when the user triggers the kill switch. Exits promptly if
  `(still-active?)` becomes false."
  ([prompt-lock tui-in tui-out approval decide! kill!]
   (prompt-cu-approval! prompt-lock tui-in tui-out approval decide! kill! (constantly true)))
  ([prompt-lock tui-in tui-out approval decide! kill! still-active?]
   (let [id (:id approval)
         summary (or (:summary approval)
                     (str "Execute " (or (:action approval) (:tool-name approval) (:tool_name approval) "desktop action")))
         target-label (format-cu-target (:target approval))
         allow-app? (cu-can-allow-app? approval)
         prompt-str (if allow-app?
                      "Approve? [y=approve once, a=allow app for session, n=deny, k=kill]: "
                      "Approve? [y=approve once, n=deny, k=kill]: ")]
     (when (still-active?)
       (locking prompt-lock
         (when (still-active?)
           (binding [*in* (if (instance? Reader tui-in) tui-in *in*)
                     *out* tui-out]
             (println)
             (println (str "[Computer Use Approval] " (printable summary)))
             (when target-label
               (println (str "  Target: " (printable target-label))))
             (let [owner (ensure-stdin-owner tui-in)]
               (loop []
                 (when (still-active?)
                   (emit! prompt-str)
                   (let [[status raw] (read-line-while owner still-active?)]
                     (case status
                       :retired (do (println) (flush))
                       :eof (when (still-active?)
                              (try (decide! id "deny") (catch Exception _ nil)))
                       :line
                       (if-not (still-active?)
                         (do
                           ((:unread-line! owner) [:line raw])
                           (println)
                           (flush))
                         (let [ans (str/lower-case (str/trim raw))]
                           (cond
                             (#{"y" "yes"} ans)
                             (apply-approval-action! #(decide! id "approve_once") "Approved once." "Approval could not be applied")

                             (#{"a" "allow"} ans)
                             (if allow-app?
                               (apply-approval-action! #(decide! id "approve_app_session") "Allowed app for session." "Approval could not be applied")
                               (do (println "Session app approval is not available for this action. Please enter y, n, or k.")
                                   (recur)))

                             (#{"k" "kill"} ans)
                             (apply-approval-action! kill! "Computer use kill switch engaged." "Kill switch failed")

                             (#{"" "n" "no" "d" "deny"} ans)
                             (apply-approval-action! #(decide! id "deny") "Denied." "Denial could not be applied")

                             :else
                             (do (println (if allow-app? "Please enter y, a, n, or k." "Please enter y, n, or k."))
                                 (recur)))))))))))))))))

(def ^:private max-approval-queue-size 256)
(def ^:private max-approval-history 1024)

(defn- bounded-set-add
  "Insert `id` into a bounded FIFO set using PersistentQueue backing so evicted
  entries are released immediately instead of retaining an unbounded subvec array."
  [{:keys [order members]} id limit]
  (if (contains? members id)
    {:order order :members members}
    (let [q (if (instance? clojure.lang.PersistentQueue order)
              order
              (into clojure.lang.PersistentQueue/EMPTY order))
          nxt-q (conj q id)
          nxt-members (conj members id)]
      (if (> (count nxt-q) (long limit))
        (let [drop-id (peek nxt-q)]
          {:order (pop nxt-q) :members (disj nxt-members drop-id)})
        {:order nxt-q :members nxt-members}))))

(defn- make-approval-prompter
  "Single-owner per-turn coordinator for interactive computer-use approval prompts.
  Lazily starts at most one daemon worker thread when an approval arrives, bounds pending
  queue & history sets (reconciling via `fetch-pending!` on overflow with retry on failure),
  processes approvals sequentially under `prompt-lock`, and retires/joins cleanly before returning to `you> `."
  ([prompt-lock tui-in tui-out decide! kill!]
   (make-approval-prompter prompt-lock tui-in tui-out decide! kill! nil))
  ([prompt-lock tui-in tui-out decide! kill! fetch-pending!]
   (let [queue (LinkedBlockingQueue. (int max-approval-queue-size))
         seen (atom {:order clojure.lang.PersistentQueue/EMPTY :members #{}})
         resolved (atom {:order clojure.lang.PersistentQueue/EMPTY :members #{}})
         overflow-gen (atom (long 0))
         retired? (atom false)
         active-id (atom nil)
         worker (atom nil)
         worker-lock (Object.)
         resolved? (fn [id] (contains? (:members @resolved) id))
         still-active?
         (fn [id expires-ms]
           (and (not @retired?)
                (not (resolved? id))
                (or (nil? expires-ms)
                    (< (System/currentTimeMillis) (+ (long expires-ms) 1000)))))
         reconcile-ref (atom nil)
         ensure-worker!
         (fn []
           (locking worker-lock
             (when (and (not @retired?) (nil? @worker))
               (let [t (Thread. ^Runnable
                         (fn []
                           (loop [retry-backoff-ms (long 250)]
                             (when-not @retired?
                               (let [pending-overflow? (and fetch-pending! (pos? (long @overflow-gen)))
                                     approval (try
                                                (if (and pending-overflow? (.isEmpty queue))
                                                  (.poll queue retry-backoff-ms TimeUnit/MILLISECONDS)
                                                  (.take queue))
                                                (catch InterruptedException _ nil))]
                                 (when (and approval (not @retired?))
                                   (let [id (:id approval)
                                         expires-ms (parse-expires-ms approval)]
                                     (when (still-active? id expires-ms)
                                       (reset! active-id id)
                                       (try
                                         (prompt-cu-approval!
                                           prompt-lock tui-in tui-out approval
                                           decide! kill!
                                           #(still-active? id expires-ms))
                                         (finally
                                           (reset! active-id nil))))))
                                 (let [next-backoff
                                       (if (and (not @retired?)
                                                (.isEmpty queue)
                                                fetch-pending!
                                                (pos? (long @overflow-gen)))
                                         (let [gen @overflow-gen
                                               ok? (try
                                                     (let [aps (fetch-pending!)]
                                                       ;; Use value-equality swap! (never identity-based compare-and-set!
                                                       ;; which breaks for boxed Long values outside the [-128, 127] cache).
                                                       (swap! overflow-gen (fn [cur] (if (= cur gen) (long 0) cur)))
                                                       (when (and aps @reconcile-ref)
                                                         (@reconcile-ref aps))
                                                       true)
                                                     (catch Exception _ false))]
                                           (if ok?
                                             (long 250)
                                             (Math/min (long 2000) (* retry-backoff-ms (long 2)))))
                                         (long 250))]
                                   (recur next-backoff))))))
                         "cordis-tui-cu-approval")]
                 (.setDaemon t true)
                 (.start t)
                 (reset! worker t)))))
         enqueue-one!
         (fn [approval]
           (when (and (not @retired?) (map? approval) (some? (:id approval)))
             (let [id (:id approval)]
               (when-not (resolved? id)
                 (let [[old _] (swap-vals! seen bounded-set-add id max-approval-history)]
                   (when-not (contains? (:members old) id)
                     (if (.offer queue approval)
                       (ensure-worker!)
                       (do
                         ;; Queue is full: do not retain unseen ID; flag for snapshot reconciliation.
                         (swap! seen (fn [{:keys [order members]}]
                                       {:order (into clojure.lang.PersistentQueue/EMPTY (remove #(= % id)) order)
                                        :members (disj members id)}))
                         (swap! overflow-gen inc)
                         (ensure-worker!)))))))))
         reconcile-pending!
         (fn [approvals]
           (when-not @retired?
             (let [live-ids (into #{} (keep :id) approvals)
                   stale-ids (remove live-ids (:members @seen))]
               (when (seq stale-ids)
                 (swap! resolved (fn [st] (reduce #(bounded-set-add %1 %2 max-approval-history) st stale-ids))))
               (let [act @active-id]
                 (when (and act (not (contains? live-ids act)))
                   (when-let [^Thread t @worker]
                     (.interrupt t))))
               (run! enqueue-one! approvals))))]
     (reset! reconcile-ref reconcile-pending!)
     {:enqueue! enqueue-one!
      :resolve!
      (fn [id]
        (when (some? id)
          (swap! resolved bounded-set-add id max-approval-history)
          (when (= id @active-id)
            (when-let [^Thread t @worker]
              (.interrupt t)))))
      :reconcile-pending! reconcile-pending!
      :retire-all!
      (fn []
        (reset! retired? true)
        (.clear queue)
        (when-let [^Thread t @worker]
          (.interrupt t)))
      :close!
      (fn []
        (let [^Thread t (locking worker-lock
                          (reset! retired? true)
                          (.clear queue)
                          @worker)]
          (when t
            (.interrupt t)
            (try (.join t 500) (catch InterruptedException _ nil))))
        (locking prompt-lock nil))})))

;; ---- HTTP + SSE client ----

(def ^:private max-sse-queue-size 4096)
(def ^:private max-sse-line-bytes (* 2 1024 1024))
(def ^:private max-sse-event-bytes (* 4 1024 1024))
(def ^:private default-max-empty-sse-eofs 8)
(def ^:private max-sse-size-overflow-strikes 3)

(defn- strip-sse-space [s]
  (if (str/starts-with? s " ") (subs s 1) s))

(defn- normalize-reason-kw [raw]
  (cond
    (keyword? raw) raw
    (and (string? raw) (not (str/blank? raw))) (keyword raw)
    :else nil))

(defn- build-run-failed-error [tid err-map payload data]
  (let [reason-kw (normalize-reason-kw (or (:reason err-map) (:reason payload) (:reason data)))
        msg (or (when (string? (:message err-map)) (:message err-map))
                (when (string? (:message payload)) (:message payload))
                (when (string? (:error payload)) (:error payload))
                (when (= :owner-exited reason-kw) "Server exited before run completed")
                (when reason-kw (str "Run failed (" (name reason-kw) ")"))
                "Run failed")]
    (ex-info msg
             (cond-> {:id tid :pending true}
               reason-kw (assoc :reason reason-kw)))))

(defn- abort-turn-stream! [{:keys [stream cancelled? cancel-latch]}]
  (reset! cancelled? true)
  (.countDown ^CountDownLatch cancel-latch)
  (when-let [^InputStream in (first (reset-vals! stream nil))]
    (try (.close in) (catch Exception _))))

(defn- read-bounded-sse-line
  "Read one CR/LF-terminated UTF-8 line from `in`, failing fast with `:sse-line-too-large`
  if a single line exceeds `max-bytes`."
  [^BufferedInputStream in ^ByteArrayOutputStream buf skip-lf? ^long max-bytes]
  (.reset buf)
  (loop [n (int 0) skip? skip-lf?]
    (let [b (.read in)]
      (cond
        (neg? b)
        [(when (pos? n) (.toString buf StandardCharsets/UTF_8)) false]

        (and skip? (== b 10))
        (recur n false)

        (== b 10)
        [(.toString buf StandardCharsets/UTF_8) false]

        (== b 13)
        [(.toString buf StandardCharsets/UTF_8) true]

        :else
        (let [next-n (unchecked-inc-int n)]
          (when (> (long next-n) max-bytes)
            (throw (ex-info "SSE line exceeded size cap" {:reason :sse-line-too-large})))
          (.write buf b)
          (recur next-n false))))))

(defn- start-sse-reader-thread! [^InputStream in stream-atom read-json queue-cap turn-state]
  (let [queue (LinkedBlockingQueue. (int queue-cap))
        overflowed? (AtomicBoolean. false)
        enqueue! (fn [item]
                   (when-not (.get overflowed?)
                     (when-not (.offer queue item)
                       (when (.compareAndSet overflowed? false true)
                         (.clear queue)
                         (while (not (.offer queue {:kind :overflow}))
                           (.poll queue))))))
        trigger-overflow! (fn [kind]
                            (when (.compareAndSet overflowed? false true)
                              (.clear queue)
                              (while (not (.offer queue {:kind kind}))
                                (.poll queue))))
        ready (CountDownLatch. 1)
        close! (fn []
                 (compare-and-set! stream-atom in nil)
                 (try (.close in) (catch Exception _)))]
    (when @(:cancelled? turn-state)
      (close!))
    (doto (Thread. ^Runnable
            (fn []
              (try
                (with-open [^InputStream _in in
                            bin (BufferedInputStream. in 8192)]
                  (let [buf (ByteArrayOutputStream. 1024)]
                    (loop [skip-lf? false ev-type nil data-lines [] event-bytes (long 0)]
                      (when-not (.get overflowed?)
                        (let [[line next-skip?] (read-bounded-sse-line bin buf skip-lf? max-sse-line-bytes)]
                          (when (some? line)
                            (.countDown ready)
                            (cond
                              (empty? line)
                              (do
                                (when (seq data-lines)
                                  (let [raw (str/join "\n" data-lines)
                                        data (try (read-json raw) (catch Exception _ nil))]
                                    (enqueue! {:kind :event :event ev-type :data data})))
                                (recur next-skip? nil [] 0))

                              (str/starts-with? line ":")
                              (recur next-skip? ev-type data-lines event-bytes)

                              (str/starts-with? line "event:")
                              (recur next-skip? (str/trim (subs line 6)) data-lines event-bytes)

                              (or (= line "data") (str/starts-with? line "data:"))
                              (let [chunk (if (= line "data") "" (strip-sse-space (subs line 5)))
                                    next-bytes (+ event-bytes (long (alength (.getBytes ^String chunk StandardCharsets/UTF_8))) 1)]
                                (if (> next-bytes max-sse-event-bytes)
                                  (trigger-overflow! :size-overflow)
                                  (recur next-skip? ev-type (conj data-lines chunk) next-bytes)))

                              :else
                              (recur next-skip? ev-type data-lines event-bytes))))))))
                (catch clojure.lang.ExceptionInfo e
                  (when (= :sse-line-too-large (:reason (ex-data e)))
                    (trigger-overflow! :size-overflow)))
                (catch Exception _ nil)
                (finally
                  (.countDown ready)
                  (compare-and-set! stream-atom in nil)
                  (enqueue! {:kind :eof}))))
            "cordis-tui-sse")
      (.setDaemon true)
      (.start))
    {:queue queue :ready ready :close! close!}))

(defn- consume-run-stream! [{:keys [queue close!]} thread-id run-id cursor turn-state notify!]
  (let [done? (volatile! false)
        evicted? (volatile! false)
        size-overflow? (volatile! false)
        saw-event? (volatile! false)
        final-err (volatile! nil)]
    (try
      (loop []
        (if @(:cancelled? turn-state)
          (do (vreset! final-err (ex-info "Turn stopped" {:reason :stopped :id thread-id}))
              (vreset! done? true))
          (let [{:keys [kind event data]} (.take ^LinkedBlockingQueue queue)]
            (case kind
              :overflow (vreset! evicted? true)
              :size-overflow (vreset! size-overflow? true)
              :eof (when @(:cancelled? turn-state)
                     (vreset! final-err (ex-info "Turn stopped" {:reason :stopped :id thread-id}))
                     (vreset! done? true))
              :event
              (do
                (when-let [s (when (map? data) (:seq data))]
                  (when (and (integer? s) (<= 0 s Long/MAX_VALUE))
                    (swap! cursor max (long s))))
                (cond
                  (or (= event "stream.evicted") (= event "bus-closed"))
                  (do
                    (when-let [c (or (when (map? data) (:cursor data))
                                     (when (map? data) (get-in data [:payload :cursor])))]
                      (when (and (integer? c) (<= 0 c Long/MAX_VALUE))
                        (swap! cursor max (long c))))
                    (vreset! evicted? true))

                  (#{"computer_use.approval.requested"
                     "computer_use.approval.resolved"
                     "computer_use.killed"} event)
                  (do
                    (when (map? data)
                      (let [payload (when (map? (:payload data)) (:payload data))]
                        (case event
                          "computer_use.approval.requested"
                          (let [approval (or (:approval payload) payload)]
                            (when (and (map? approval) (some? (:id approval)))
                              (notify! {:type :cu-approval :approval approval})))
                          "computer_use.approval.resolved"
                          (when-let [aid (or (:id payload) (:approval-id payload) (:approval_id payload))]
                            (notify! (assoc (or payload {}) :type :cu-approval-resolved :id aid)))
                          "computer_use.killed"
                          (notify! (assoc (or payload {}) :type :cu-killed))
                          nil)))
                    (when-not @done? (recur)))

                  :else
                  (do
                    (when (map? data)
                      (let [payload (when (map? (:payload data)) (:payload data))
                            rid (or (:run-id data) (:run-id payload))]
                        (when (and (some? run-id) (= run-id rid))
                          (vreset! saw-event? true)
                          (case event
                            "run.delta" (notify! {:type :delta :text (:text payload)})
                            "run.prompt" (notify! (assoc (or payload {}) :type :prompt))
                            "run.tool" (notify! (assoc (or payload {}) :type :tool))
                            "run.tool-preparing" (notify! {:type :tool-preparing})
                            "run.completed" (vreset! done? true)
                            "run.stopped" (do (vreset! final-err (ex-info "Turn stopped" {:reason :stopped :id thread-id}))
                                              (vreset! done? true))
                            "run.failed" (do (vreset! final-err (build-run-failed-error
                                                                  thread-id
                                                                  (when (map? (:error payload)) (:error payload))
                                                                  payload data))
                                             (vreset! done? true))
                            nil))))
                    (when-not @done? (recur)))))
              (when-not @done? (recur))))))
      (finally (close!)))
    (when-let [e @final-err] (throw e))
    {:done? @done? :saw-event? @saw-event? :evicted? @evicted? :size-overflow? @size-overflow?}))

(defn- make-http-client
  "Build a direct HTTP/1.1 + SSE client handle talking to a Cordis server."
  [context {:keys [url token close-fn upload-timeout-ms max-empty-eofs sse-queue-capacity]}]
  (let [raw-read-json (or (optional-entrypoint context :json/read)
                          (throw (ex-info "Load cordis/plugins/llm/libraries for TUI JSON support" {})))
        check-depth! (optional-entrypoint context :json/check-depth!)
        read-json (fn [s]
                    (when check-depth! (check-depth! s))
                    (raw-read-json s))
        write-json (or (optional-entrypoint context :json/write)
                       (throw (ex-info "Load cordis/plugins/llm/libraries for TUI JSON support" {})))
        base (str/replace url #"/+$" "")
        upload-timeout (Duration/ofMillis (long (or upload-timeout-ms 120000)))
        max-empty-eofs (max 1 (long (or max-empty-eofs default-max-empty-sse-eofs)))
        queue-cap (max 1 (int (or sse-queue-capacity max-sse-queue-size)))
        ^HttpClient http-client (-> (HttpClient/newBuilder)
                                    (.followRedirects HttpClient$Redirect/NEVER)
                                    (.connectTimeout (Duration/ofSeconds 10))
                                    (.build))
        selected (atom nil)
        active-turn (atom nil)
        auth-headers (fn [] (cond-> {} (not-empty token) (assoc "Authorization" (str "Bearer " token))))
        http-json
        (fn [method path body extra-headers]
          (let [b (HttpRequest/newBuilder (URI/create (str base path)))
                hdrs (merge (auth-headers)
                            (when (some? body) {"Content-Type" "application/json"})
                            extra-headers)]
            (.timeout b (Duration/ofSeconds 30))
            (doseq [[k v] hdrs] (.header b ^String k ^String v))
            (case method
              :get (.GET b)
              :post (.POST b (HttpRequest$BodyPublishers/ofString (if (string? body) body (write-json (or body {})))))
              :put (.PUT b (HttpRequest$BodyPublishers/ofString (if (string? body) body (write-json (or body {})))))
              :patch (.method b "PATCH" (HttpRequest$BodyPublishers/ofString (if (string? body) body (write-json (or body {})))))
              :delete (.DELETE b))
            (let [resp (.send http-client (.build b) (HttpResponse$BodyHandlers/ofString))
                  status (.statusCode resp)
                  parsed (try (read-json (.body resp)) (catch Exception _ nil))]
              (if (<= 200 status 299)
                parsed
                (let [err (when (and (map? parsed) (map? (:error parsed))) (:error parsed))
                      reason (normalize-reason-kw (:reason err))]
                  (throw (ex-info (or (when (string? (:message err)) (:message err)) (str "HTTP " status))
                                  (cond-> {:status status}
                                    reason (assoc :reason reason)
                                    (contains? err :pending) (assoc :pending (:pending err))
                                    (contains? err :id) (assoc :id (:id err))
                                    (contains? err :run-id) (assoc :run-id (:run-id err))))))))))
        upload-file!
        (fn [path-str notify!]
          (let [f (io/file path-str)]
            (when-not (.isFile f)
              (throw (ex-info (str "Cannot attach " path-str " as a regular file") {})))
            (notify! {:type :upload :name (.getName f) :bytes 0 :size (.length f)})
            (let [name (url-encode (.getName f))
                  b (HttpRequest/newBuilder (URI/create (str base "/v1/workspace/files?filename=" name)))]
              (.timeout b upload-timeout)
              (doseq [[k v] (merge (auth-headers) {"Content-Type" "application/octet-stream"})]
                (.header b ^String k ^String v))
              (.POST b (HttpRequest$BodyPublishers/ofFile (.toPath f)))
              (let [resp (.send http-client (.build b) (HttpResponse$BodyHandlers/ofString))
                    parsed (try (read-json (.body resp)) (catch Exception _ nil))]
                (if (<= 200 (.statusCode resp) 299)
                  (:uuid parsed)
                  (throw (ex-info (or (when (and (map? parsed) (map? (:error parsed)))
                                        (get-in parsed [:error :message]))
                                      (str "Upload failed: HTTP " (.statusCode resp)))
                                  {})))))))
        open-sse-stream!
        (fn [stream-url turn-state]
          (let [stream-atom (:stream turn-state)
                req-b (HttpRequest/newBuilder (URI/create stream-url))
                _ (doseq [[k v] (auth-headers)] (.header req-b ^String k ^String v))
                resp (.send http-client (.build req-b) (HttpResponse$BodyHandlers/ofInputStream))
                ^InputStream in (.body resp)]
            (when-not (= 200 (.statusCode resp))
              (try (.close in) (catch Exception _))
              (throw (ex-info (str "Failed to subscribe to events: HTTP " (.statusCode resp))
                              {:status (.statusCode resp)})))
            (reset! stream-atom in)
            (start-sse-reader-thread! in stream-atom read-json queue-cap turn-state)))
        check-run-terminal!
        (fn [tid rid]
          (when-let [run (try (:run (http-json :get (str "/v1/runs/" (url-encode rid)) nil nil))
                              (catch Exception _ nil))]
            (case (:status run)
              "completed" :completed
              ("stopped" "cancelled") (throw (ex-info "Turn stopped" {:reason :stopped :id tid}))
              "failed" (throw (build-run-failed-error tid (when (map? (:error run)) (:error run)) nil nil))
              nil)))
        ensure-thread!
        (fn [prompt files notify!]
          (if-let [t @selected]
            t
            (let [title (let [raw (if (str/blank? prompt)
                                    (some-> (first files) io/file .getName)
                                    prompt)
                              s (str/trim (str/replace (or raw "New conversation") #"\s+" " "))]
                          (if (> (count s) 64) (str (subs s 0 61) "...") s))
                  created (http-json :post "/v1/threads" {:title title} nil)]
              (reset! selected (:thread created))
              (notify! {:type :thread :thread (:thread created)})
              (:thread created))))
        run-turn!
        (fn [retry? prompt files notify!]
          (let [turn-state {:run-id (atom nil)
                            :stream (atom nil)
                            :cancelled? (atom false)
                            :cancel-latch (CountDownLatch. 1)}]
            (reset! active-turn turn-state)
            (try
              (let [thread (if retry?
                             (or @selected (throw (ex-info "Open a thread before retrying" {:reason :no-prompt})))
                             (ensure-thread! prompt files notify!))
                    tid (:id thread)
                    before-view (http-json :get (str "/v1/threads/" (url-encode tid)) nil nil)
                    cursor (atom (long (or (:cursor before-view) 0)))
                    uploaded (when (and (not retry?) (seq files))
                               (mapv #(upload-file! % notify!) files))
                    _ (when @(:cancelled? turn-state)
                        (throw (ex-info "Turn stopped" {:reason :stopped :id tid})))
                    ;; Subscribe to ONE unfiltered /v1/events stream BEFORE admitting the run
                    ;; so both run.* and computer_use.* events arrive in order without races.
                    initial-stream (open-sse-stream!
                                     (str base "/v1/events?after=" (long @cursor))
                                     turn-state)]
                (try
                  (.await ^CountDownLatch (:ready initial-stream) 50 TimeUnit/MILLISECONDS)
                  (let [idem (str (UUID/randomUUID))
                        admitted (if retry?
                                   (http-json :post (str "/v1/threads/" (url-encode tid) "/retry")
                                              {:expected-head (:head before-view)}
                                              {"Idempotency-Key" idem})
                                   (http-json :post (str "/v1/threads/" (url-encode tid) "/runs")
                                              (cond-> {:prompt (or prompt "")
                                                       :expected-head (:head before-view)}
                                                (seq uploaded) (assoc :attachments uploaded))
                                              {"Idempotency-Key" idem}))
                        rid (get-in admitted [:run :id])]
                    (when-not (some? rid)
                      (throw (ex-info "Server did not return a run id" {})))
                    (reset! (:run-id turn-state) rid)
                    (notify! {:type :admitted :run-id rid})
                    (when @(:cancelled? turn-state)
                      (doto (Thread. ^Runnable
                              (fn []
                                (try (http-json :post (str "/v1/runs/" (url-encode rid) "/cancel") {} nil)
                                     (catch Exception _)))
                              "cordis-tui-cancel")
                        (.setDaemon true)
                        (.start))
                      (throw (ex-info "Turn stopped" {:reason :stopped :id tid})))
                    (loop [stream initial-stream
                           empty-eofs 0
                           size-strikes 0]
                      (let [prev-cursor (long @cursor)
                            {:keys [done? saw-event? evicted? size-overflow?]}
                            (consume-run-stream! stream tid rid cursor turn-state notify!)]
                        (when-not done?
                          (when (or evicted? size-overflow?)
                            (when-let [st (try (http-json :get "/v1/state" nil nil) (catch Exception _ nil))]
                              (when (and (integer? (:cursor st)) (<= 0 (:cursor st) Long/MAX_VALUE))
                                (swap! cursor max (long (:cursor st)))))
                            (when-let [tv (try (http-json :get (str "/v1/threads/" (url-encode tid)) nil nil)
                                               (catch Exception _ nil))]
                              (when (:thread tv) (reset! selected (:thread tv)))
                              (when (and (integer? (:cursor tv)) (<= 0 (:cursor tv) Long/MAX_VALUE))
                                (swap! cursor max (long (:cursor tv)))))
                            (when-let [cu (try (http-json :get "/v1/computer-use/status" nil nil)
                                               (catch Exception _ nil))]
                              (notify! {:type :cu-approvals-snapshot
                                        :approvals (vec (or (:pending-approvals cu) (:pending_approvals cu) []))})))
                          (let [cursor-advanced? (> (long @cursor) prev-cursor)
                                next-strikes (long (cond
                                                     cursor-advanced? 0
                                                     size-overflow? (inc size-strikes)
                                                     :else 0))
                                next-empty (long (if (or saw-event? evicted? cursor-advanced?) 0 (inc empty-eofs)))]
                            (when-not (= :completed (check-run-terminal! tid rid))
                              (when (>= next-strikes (long max-sse-size-overflow-strikes))
                                (throw (ex-info "Server event stream repeatedly exceeded maximum frame size"
                                                {:reason :stream-overflow :id tid :pending true})))
                              (when (>= next-empty (long max-empty-eofs))
                                (throw (ex-info "Lost connection to server event stream"
                                                {:reason :stream-closed :id tid :pending true})))
                              (when (or (not evicted?) size-overflow?)
                                (.await ^CountDownLatch (:cancel-latch turn-state) 250 TimeUnit/MILLISECONDS))
                              (when @(:cancelled? turn-state)
                                (throw (ex-info "Turn stopped" {:reason :stopped :id tid})))
                              (recur (open-sse-stream!
                                       (str base "/v1/events?after=" (long @cursor))
                                       turn-state)
                                     next-empty
                                     next-strikes))))))
                    (let [final-view (http-json :get (str "/v1/threads/" (url-encode tid)) nil nil)]
                      (reset! selected (:thread final-view))
                      final-view))
                  (finally
                    ((:close! initial-stream)))))
              (finally
                (when-let [^InputStream in (first (reset-vals! (:stream turn-state) nil))]
                  (try (.close in) (catch Exception _)))
                (compare-and-set! active-turn turn-state nil)))))
        cancel!
        (fn []
          (if-let [{:keys [run-id] :as ts} @active-turn]
            (let [rid @run-id
                  cancelled-on-server?
                  (boolean
                    (when rid
                      (try (http-json :post (str "/v1/runs/" (url-encode rid) "/cancel") {} nil) true
                           (catch Exception _ false))))]
              (abort-turn-stream! ts)
              cancelled-on-server?)
            false))
        close!
        (fn []
          (when-let [ts @active-turn]
            (abort-turn-stream! ts))
          (when (instance? java.lang.AutoCloseable http-client)
            (try (.close ^java.lang.AutoCloseable http-client) (catch Exception _)))
          (when close-fn (close-fn)))]
    {:http-json http-json
     :run-turn! run-turn!
     :cancel! cancel!
     :selected selected
     :close! close!}))

;; ---- Interactive TUI loop ----

(defn- install-int-handler!
  "Best-effort SIGINT handler registration via sun.misc.Signal. Returns a zero-arg
  restore function, degrading cleanly to a no-op if sun.misc.Signal is unavailable
  or restricted by the JVM."
  [on-int!]
  (try
    (let [sig-cls (Class/forName "sun.misc.Signal")
          handler-cls (Class/forName "sun.misc.SignalHandler")
          sig-ctor (.getConstructor sig-cls (into-array Class [String]))
          handle-m (.getMethod sig-cls "handle" (into-array Class [sig-cls handler-cls]))
          sig (.newInstance sig-ctor (object-array ["INT"]))
          handler (java.lang.reflect.Proxy/newProxyInstance
                    (.getClassLoader handler-cls)
                    (into-array Class [handler-cls])
                    (reify java.lang.reflect.InvocationHandler
                      (invoke [_ _ method _]
                        (when (= "handle" (.getName method))
                          (on-int!))
                        nil)))
          previous (.invoke handle-m nil (object-array [sig handler]))]
      (fn []
        (try
          (.invoke handle-m nil (object-array [sig previous]))
          (catch Throwable _ nil))))
    (catch Throwable _
      (fn [] nil))))

(defn- reply!
  [{:keys [http-json run-turn! cancel!]} retry? prompt files prompt-saved!
   {:keys [prompt-lock tui-in tui-out]}]
  (let [lock (or prompt-lock (Object.))
        in-reader (or tui-in *in*)
        out-writer (or tui-out *out*)
        prompter (make-approval-prompter
                   lock in-reader out-writer
                   (fn [aid decision]
                     (http-json :post (str "/v1/computer-use/approvals/" (url-encode aid) "/decide")
                                {:decision decision} nil))
                   (fn []
                     (http-json :post "/v1/computer-use/kill" {:reason "tui-approval" :source "tui"} nil))
                   (fn []
                     (when-let [cu (http-json :get "/v1/computer-use/status" nil nil)]
                       (vec (or (:pending-approvals cu) (:pending_approvals cu) [])))))
        restore-signal!
        (install-int-handler!
          (fn []
            ((:retire-all! prompter))
            (doto (Thread. ^Runnable
                    (fn []
                      (try (cancel!)
                           (catch Exception _)))
                    "cordis-tui-cancel")
              (.setDaemon true)
              (.start))))
        current-turn (volatile! nil)
        line-open? (atom false)
        prompt-saved? (volatile! false)
        streamed-delta? (volatile! false)
        saw-tool? (volatile! false)
        mark-prompt-saved! (fn []
                             (when-not @prompt-saved?
                               (vreset! prompt-saved? true)
                               (prompt-saved!)))]
    (try
      (let [result (try
                     (run-turn! retry? prompt files
                       (fn [{:keys [type thread turn text name bytes attachments approval reason id] :as event}]
                         (case type
                           :thread (show-thread thread)
                           :admitted (mark-prompt-saved!)
                           :prompt (do (vreset! current-turn turn) (mark-prompt-saved!))
                           :upload (when (zero? bytes) (println "Saving attachment" (printable name)))
                           :tool-preparing (do (when (compare-and-set! line-open? true false) (println))
                                               (emit! "Preparing tool call…\n"))
                           :tool (do (when (compare-and-set! line-open? true false) (println))
                                     (vreset! saw-tool? true)
                                     (vreset! streamed-delta? false)
                                     (emit! (str (printable @current-turn) " tool> " (tool-line event) "\n"))
                                     (doseq [{:keys [name uuid]} attachments]
                                       (if (some? uuid)
                                         (println "   Attachment" (printable name) (printable uuid))
                                         (println "   Attachment" (printable name)))))
                           :cu-approval (when (and (map? approval) (:id approval))
                                          (when (compare-and-set! line-open? true false)
                                            (binding [*out* out-writer] (println) (flush)))
                                          ((:enqueue! prompter) approval))
                           :cu-approvals-snapshot (let [aps (:approvals event)]
                                                    (when (and (seq aps) (compare-and-set! line-open? true false))
                                                      (binding [*out* out-writer] (println) (flush)))
                                                    ((:reconcile-pending! prompter) aps))
                           :cu-approval-resolved ((:resolve! prompter) id)
                           :cu-killed (do ((:retire-all! prompter))
                                          (binding [*out* out-writer]
                                            (when (compare-and-set! line-open? true false) (println))
                                            (println (str "[Computer Use] Kill switch engaged"
                                                          (when reason (str " (" (printable reason) ")")) "."))
                                            (flush)))
                           :delta (when (and (string? text) (pos? (count text)))
                                    (when (compare-and-set! line-open? false true)
                                      (emit! (str (printable @current-turn) " assistant> ")))
                                    (vreset! streamed-delta? true)
                                    (emit! text))
                           nil)))
                     (catch Exception e
                       (when (true? (:pending (ex-data e)))
                         (mark-prompt-saved!))
                       (throw e)))
            _ (mark-prompt-saved!)
            messages (:messages result)
            turn (or @current-turn (:turn (peek messages)))]
        (when-not @streamed-delta?
          (when-let [{:keys [content refusal]} (last (filter #(and (= turn (:turn %))
                                                                   (= "assistant" (:role %))
                                                                   (or (not @saw-tool?) (not (:intermediate %))))
                                                             messages))]
            (let [body (str (when content (printable content))
                            (when refusal (printable refusal)))]
              (when (seq body)
                (when (compare-and-set! line-open? true false) (println))
                (emit! (str (printable turn) " assistant> " body))
                (reset! line-open? true)))))
        (when (= "length" (:finish-reason (peek messages)))
          (emit! "\n[Model output limit reached]"))
        (when-let [sources (seq (mapcat :web-sources (filter #(= turn (:turn %)) messages)))]
          (when (compare-and-set! line-open? true false) (println))
          (show-web-sources (distinct sources))))
      (finally
        ((:close! prompter))
        (restore-signal!)
        (when (compare-and-set! line-open? true false) (println) (flush))))))

(defn- number-arg [s usage] (or (some-> s parse-long) (throw (ex-info usage {}))))

(defn- plugin-http! [http-json method path body unavailable-msg]
  (try
    (http-json method path body nil)
    (catch Exception e
      (if (= 404 (:status (ex-data e)))
        (throw (ex-info unavailable-msg {:status 404}))
        (throw e)))))

(defn- cu-http! [http-json method path body]
  (plugin-http! http-json method path body "Computer-use plugin is not loaded on server"))

(defn- handle-cu-command! [{:keys [http-json]} arg]
  (let [trimmed (str/trim (or arg ""))
        [sub rest-arg] (if (str/blank? trimmed)
                         ["status" nil]
                         (str/split trimmed #"\s+" 2))
        sub-lower (str/lower-case sub)
        rest-clean (when (and rest-arg (not (str/blank? rest-arg))) (str/trim rest-arg))]
    (case sub-lower
      "status"
      (show-cu-status (cu-http! http-json :get "/v1/computer-use/status" nil))

      "enable"
      (show-cu-status (cu-http! http-json :post "/v1/computer-use/policy" {:enabled true}))

      "disable"
      (show-cu-status (cu-http! http-json :post "/v1/computer-use/policy" {:enabled false}))

      "mode"
      (let [mode (some-> rest-clean str/lower-case (str/replace "_" "-"))]
        (when-not (contains? cu-valid-modes mode)
          (throw (ex-info "Usage: /cu mode <read-only|ask-mutating|ask-sensitive|allow-session>" {})))
        (show-cu-status (cu-http! http-json :post "/v1/computer-use/policy" {:approval-mode mode})))

      "kill"
      (do
        (cu-http! http-json :post "/v1/computer-use/kill" {:reason "tui" :source "tui"})
        (println "Computer use kill switch engaged."))

      "reset"
      (let [res (cu-http! http-json :post "/v1/computer-use/reset-kill" {})]
        (println (str "Computer use kill switch reset"
                      (when (some? (:enabled res))
                        (str " (enabled: " (:enabled res) ")"))
                      ".")))

      "permissions"
      (do
        (cu-http! http-json :post "/v1/computer-use/permissions/prompt" {})
        (println "Requested OS computer-use permissions."))

      ("approve" "allow" "deny")
      (do
        (when-not rest-clean
          (throw (ex-info (str "Usage: /cu " sub-lower " <approval-id>") {})))
        (let [decision (case sub-lower
                         "approve" "approve_once"
                         "allow" "approve_app_session"
                         "deny" "deny")]
          (cu-http! http-json :post (str "/v1/computer-use/approvals/" (url-encode rest-clean) "/decide")
                    {:decision decision})
          (println (str "Approval " (printable rest-clean) " -> " decision))))

      (throw (ex-info "Usage: /cu <status|enable|disable|mode <mode>|kill|reset>" {})))))

(defn- integrations-http! [http-json method path body]
  (plugin-http! http-json method path body "Integrations plugin is not loaded on server"))

(defn- show-integrations [{:keys [providers]}]
  (if (seq providers)
    (doseq [{:keys [id label configured missing_config_hint accounts]} providers]
      (println (str (printable label) " (" (printable id) ")"
                    (when-not configured " [not configured]")))
      (when (and (not configured) missing_config_hint)
        (println "  Hint:" (printable missing_config_hint)))
      (if (seq accounts)
        (doseq [{:keys [id email label enabled default needs_reauth]} accounts]
          (println (str "  - " (printable (or email id))
                        " [" (if enabled "enabled" "disabled")
                        (when default ", default")
                        (when label (str ", label=" (printable label)))
                        (when needs_reauth ", reconnect needed")
                        "] (id=" (printable id) ")")))
        (println "  (no accounts connected)")))
    (println "No integration suite plugins are loaded.")))

(defn- handle-integrations-command! [{:keys [http-json]} arg]
  (let [trimmed (str/trim (or arg ""))
        [sub rest-arg] (if (str/blank? trimmed)
                         ["list" nil]
                         (str/split trimmed #"\s+" 2))
        sub-lower (str/lower-case sub)
        rest-clean (when (and rest-arg (not (str/blank? rest-arg))) (str/trim rest-arg))]
    (case sub-lower
      ("list" "status")
      (show-integrations (integrations-http! http-json :get "/v1/integrations" nil))

      "connect"
      (let [[provider label] (when rest-clean (str/split rest-clean #"\s+" 2))]
        (when (str/blank? provider)
          (throw (ex-info "Usage: /integrations connect <google|ms365> [label]" {})))
        (let [res (integrations-http! http-json :post
                                      (str "/v1/integrations/" (url-encode provider) "/connect")
                                      (cond-> {} (and label (not (str/blank? label))) (assoc :label label)))]
          (println "Open this URL in your browser to finish signing in:")
          (println " " (printable (:auth_url res)))
          (println (str "Flow ID: " (printable (:flow_id res))
                        " (expires in " (or (:expires_in_seconds res) 300) "s). Run /integrations to verify once complete."))))

      ("enable" "disable")
      (let [[provider account-id] (when rest-clean (str/split rest-clean #"\s+" 2))]
        (when (or (str/blank? provider) (str/blank? account-id))
          (throw (ex-info (str "Usage: /integrations " sub-lower " <provider> <account-id>") {})))
        (let [res (integrations-http! http-json :patch
                                      (str "/v1/integrations/" (url-encode provider)
                                           "/accounts/" (url-encode account-id))
                                      {:enabled (= "enable" sub-lower)})]
          (println (str "Updated " (printable (or (get-in res [:account :email]) account-id))
                        " (enabled=" (get-in res [:account :enabled]) ")."))))

      "disconnect"
      (let [[provider account-id] (when rest-clean (str/split rest-clean #"\s+" 2))]
        (when (or (str/blank? provider) (str/blank? account-id))
          (throw (ex-info "Usage: /integrations disconnect <provider> <account-id>" {})))
        (integrations-http! http-json :delete
                            (str "/v1/integrations/" (url-encode provider)
                                 "/accounts/" (url-encode account-id))
                            nil)
        (println (str "Disconnected " (printable account-id) " from " (printable provider) ".")))

      (throw (ex-info "Usage: /integrations [list|connect|enable|disable|disconnect] ..." {})))))

(defn- dispatch!
  [{:keys [http-json selected] :as client} files line turn-ctx]
  (if (and (str/starts-with? line "/") (not (str/starts-with? line "//")))
    (let [[command arg] (str/split (str/trim line) #"\s+" 2)]
      (case command
        "/quit" :quit
        "/help" (println help-text)
        "/cu" (handle-cu-command! client arg)
        "/integrations" (handle-integrations-command! client arg)
        "/subagents" (show-subagents
                       (if-let [t @selected]
                         (:invocations (http-json :get (str "/v1/threads/" (url-encode (:id t)) "/subagents") nil nil))
                         []))
        "/plugins" (let [plugins (:plugins (http-json :get "/v1/plugins" nil nil))]
                     (if (seq plugins)
                       (doseq [{:keys [id phases]} plugins]
                         (println (printable id)
                                  (if (seq phases)
                                    (str/join "," (map #(printable (if (instance? clojure.lang.Named %) (name %) %)) phases))
                                    "detached")))
                       (println "No loaded file plugins.")))
        "/reload" (let [{:keys [reloaded errors]}
                        (http-json :post "/v1/plugins/reload"
                                   (if (and arg (not (str/blank? arg))) {:id (str/trim arg)} {})
                                   nil)]
                    (doseq [id reloaded] (println "Reloaded" (printable id)))
                    (doseq [{:keys [id message]} errors]
                      (binding [*out* *err*] (println "Error reloading" (printable id) ":" (printable message)))))
        "/attach" (do
                    (when (str/blank? arg) (throw (ex-info "Usage: /attach PATH" {})))
                    (vswap! files conj arg)
                    (println "Queued" (printable arg)))
        "/clear-attachments" (vreset! files [])
        "/models" (if-let [models (seq (:models (http-json :get "/v1/models" nil nil)))]
                    (run! #(println (printable %)) models)
                    (println "No model list available. Enter an ID directly with /model ID."))
        "/model" (if arg
                   (println "Model" (printable (:model (http-json :put "/v1/model" {:model arg} nil))))
                   (println (printable (or (:model (http-json :get "/v1/state" nil nil))
                                           "Choose a model with /model ID."))))
        "/threads" (if-let [threads (seq (:threads (http-json :get "/v1/threads" nil nil)))]
                     (doseq [{:keys [id title]} threads] (println (printable id) (printable title)))
                     (println "No saved conversations. Enter a message to start one."))
        "/new" (let [v (http-json :post "/v1/threads" {:title (or arg "New conversation")} nil)]
                 (reset! selected (:thread v))
                 (show-thread (:thread v)))
        "/open" (let [v (http-json :get (str "/v1/threads/" (url-encode (number-arg arg "Usage: /open ID"))) nil nil)]
                  (reset! selected (:thread v))
                  (show-history v))
        "/fork" (let [t (or @selected (throw (ex-info "Open a thread before forking" {})))
                      [n title] (when arg (str/split arg #"\s+" 2))
                      v (http-json :post (str "/v1/threads/" (url-encode (:id t)) "/fork")
                                   (cond-> {:turn (number-arg n "Usage: /fork TURN [title]")}
                                     title (assoc :title title))
                                   nil)]
                  (reset! selected (:thread v))
                  (show-thread (:thread v)))
        "/retry" (reply! client true nil nil (constantly nil) turn-ctx)
        (throw (ex-info (str "Unknown command " command ". Use /help.") {}))))
    (when (or (seq @files) (not (str/blank? line)))
      (reply! client false
              (if (str/starts-with? line "//") (subs line 1) line)
              @files
              #(vreset! files [])
              turn-ctx))))

(def ^:private tui-flags #{"--server" "--token" "--ephemeral" "--workspace"})

(defn- parse-tui-args [args]
  (let [require-value
        (fn [flag more]
          (let [v (first more)]
            (if (or (empty? more)
                    (not (string? v))
                    (str/blank? v)
                    (contains? tui-flags v)
                    (if (#{"--server" "--workspace"} flag)
                      (str/starts-with? v "-")
                      (and (str/starts-with? v "-") (< (count v) 32))))
              (throw (ex-info (str "Missing value for " flag)
                              {:reason :invalid-args :flag flag}))
              v)))]
    (loop [xs (seq args) opts {:server nil :token nil :ephemeral? false :workspace-root nil}]
      (if-not xs
        opts
        (let [[flag & more] xs]
          (cond
            (= "--server" flag) (recur (next more) (assoc opts :server (require-value flag more)))
            (= "--token" flag) (recur (next more) (assoc opts :token (require-value flag more)))
            (= "--workspace" flag) (recur (next more) (assoc opts :workspace-root (require-value flag more)))
            (and (string? flag) (str/starts-with? flag "--workspace="))
            (let [v (subs flag (count "--workspace="))]
              (when (str/blank? v)
                (throw (ex-info "Missing value for --workspace=" {:reason :invalid-args :flag flag})))
              (recur more (assoc opts :workspace-root v)))
            (= "--ephemeral" flag) (recur more (assoc opts :ephemeral? true))
            :else
            (throw (ex-info (str "Unknown TUI option: " (printable flag))
                            {:reason :invalid-args :flag flag}))))))))

(defn- start-in-process-server!
  [context eff-workspace]
  (when (nil? (optional-entrypoint context :http-server/start!))
    (when-let [register! (:register-plugin! context)]
      (let [loaded (set (map :id (when-let [lp (:list-plugins context)] (lp))))]
        (doseq [pid ["cordis/plugins/llm/attachments"
                     "cordis/plugins/llm/server"
                     "cordis/plugins/llm/http-server"]]
          (when-not (contains? loaded pid)
            (register! pid))))))
  (let [ctx (cond-> context eff-workspace (assoc :workspace/root eff-workspace))
        start-server! (or (optional-entrypoint ctx :http-server/start!)
                          (throw (ex-info "Load cordis/plugins/llm/http-server for in-process TUI mode" {})))
        store-fn (or (optional-entrypoint ctx :threads/store)
                     (throw (ex-info "Load cordis/plugins/llm/sqlite for in-process TUI mode" {})))
        store (store-fn ctx)]
    (when-let [runs (optional-entrypoint ctx :harness/runs)]
      (when-let [reconcile! (:reconcile! runs)]
        (try (reconcile! ctx store) (catch Exception _ nil))))
    (let [srv (start-server! ctx {:store store :host "127.0.0.1" :port 0})
          stop-once! (let [stopped? (atom false)]
                       (fn []
                         (when (compare-and-set! stopped? false true)
                           (try ((:stop! srv)) (catch Exception _)))))
          unreg! (try
                   (when-let [reg (:shutdown/register-stop! context)]
                     (reg stop-once!))
                   (catch Throwable t
                     (stop-once!)
                     (throw t)))]
      {:url (:url srv)
       :token (:token srv)
       :stop! (fn []
                (when unreg! (try (unreg!) (catch Exception _)))
                (stop-once!))})))

(defn- chat [context]
  (let [{:keys [server token ephemeral? workspace-root]} (parse-tui-args (:args context))
        env-server (not-empty (System/getenv "CORDIS_SERVER_URL"))
        target-url (or server env-server)
        eff-workspace (or workspace-root
                          (:workspace/root context)
                          (not-empty (System/getenv "CORDIS_WORKSPACE")))
        conn (cond
               target-url
               {:url target-url :token (or token (System/getenv "CORDIS_SERVER_TOKEN"))}

               ephemeral?
               (let [ownership (or (optional-entrypoint context :server/ownership)
                                   (throw (ex-info "Load cordis/plugins/llm/server-owner for --ephemeral" {})))]
                 ((:spawn-ephemeral! ownership) context
                  (cond-> {} eff-workspace (assoc :workspace-root eff-workspace))))

               :else
               (start-in-process-server! context eff-workspace))
        {:keys [http-json close!] :as client}
        (try
          (make-http-client context {:url (:url conn) :token (:token conn) :close-fn (:stop! conn)})
          (catch Throwable t
            (when-let [stop! (:stop! conn)]
              (try (stop!) (catch Exception _)))
            (throw t)))
        files (volatile! [])
        process-stdin? (identical? *in* (.getRawRoot #'*in*))
        private-owner-ref (volatile! nil)]
    (try
      (let [stdin-owner (if process-stdin?
                          (ensure-stdin-owner *in*)
                          (vreset! private-owner-ref (make-stdin-owner *in*)))
            turn-ctx {:prompt-lock (Object.)
                      :tui-in stdin-owner
                      :tui-out *out*}]
        (println "Cordis chat. /help lists commands.")
        (try (if-let [model (:model (http-json :get "/v1/state" nil nil))]
               (println "Model" (printable model))
               (println "Choose a model with /model ID. /models lists available IDs."))
             (catch Exception e (report! e)))
        (loop []
          (emit! "you> ")
          (if-some [line ((:read-line! stdin-owner))]
            (if (= :quit (try (dispatch! client files line turn-ctx) (catch Exception e (report! e)))) 0 (recur))
            (do (println) 0))))
      (finally
        (when-let [po @private-owner-ref]
          (try ((:close! po)) (catch Exception _)))
        (close!)))))

{:requires #{}
 :target :app/run
 :transform (constantly chat)}
