;; Declarative Cordis computer-use plugin (cordis/plugins/llm/computer-use).
;; Owns driver session lifecycle, kill switch, interactive approval coordinator,
;; bounded metadata caches, HTTP control routes, and :resources teardown; delegates
;; pure policy to computer-use/policy.clj, stdio NDJSON-RPC to computer-use/protocol.clj,
;; binary spawning to computer-use/driver.clj, and tool specs/handlers to computer-use/tools.clj.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis :as cordis])
(import '[java.io ByteArrayInputStream File InputStreamReader]
        '[java.lang ProcessHandle]
        '[java.nio.charset CodingErrorAction StandardCharsets]
        '[java.nio.file Files]
        '[java.security MessageDigest]
        '[java.time Instant]
        '[java.util HexFormat UUID]
        '[java.util.concurrent ArrayBlockingQueue ExecutorService Future ThreadFactory
                               ThreadPoolExecutor ThreadPoolExecutor$AbortPolicy TimeUnit])

(def ^:private plugin-dir (.getParentFile (.getAbsoluteFile ^File (io/file *file*))))
(def ^:private lookup (cordis/current-lookup))
(def ^:private state-res (cordis/current-resource :llm.computer-use/state))
(def ^:private sched-res (cordis/current-resource :llm.computer-use/scheduler))
(def ^:private notif-exec-res (cordis/current-resource :llm.computer-use/notif-executor))
(def ^:private kill-exec-res (cordis/current-resource :llm.computer-use/kill-executor))
(def ^:private listener-exec-res (cordis/current-resource :llm.computer-use/listener-executor))
(def ^:private route-owner "cordis/plugins/llm/computer-use")

(defn- read-json [s] ((lookup :json/read) s))
(defn- read-json-untrusted [s] ((lookup :json/read-untrusted) s))
(defn- write-json [v] ((lookup :json/write) v))
(defn- optional-entrypoint [ctx k] ((lookup :llm/optional-entrypoint) ctx k))
(defn- check-argument-specs! [specs] ((lookup :llm/check-argument-specs!) specs))

(def ^:private max-cached-snapshots 8)
(def ^:private max-cached-frames 4)
(def ^:private max-cached-windows 64)
(def ^:private max-tracked-cu-runs 64)

;; ---- Sibling module loader (cached by canonical path + SHA-256 content hash; *compile-files* false) ----

(def ^:private ^HexFormat hex-format (HexFormat/of))

(defn- sha256-hex ^String [^bytes bs]
  (.formatHex hex-format (.digest (MessageDigest/getInstance "SHA-256") bs)))

(defn- load-sibling-module [^String rel-name]
  (let [^File f (io/file plugin-dir "computer-use" rel-name)
        canonical (.getCanonicalPath f)
        ^bytes raw-bytes (Files/readAllBytes (.toPath f))
        stamp (sha256-hex raw-bytes)
        cache-ns (create-ns 'cordis.computer-use.loader-cache)
        cache-atom @(locking cache-ns
                      (or (ns-resolve cache-ns 'cache)
                          (intern cache-ns 'cache (atom {}))))]
    (locking cache-atom
      (let [cached (get @cache-atom canonical)]
        (if (and cached (= stamp (:stamp cached)))
          (:module cached)
          (let [space (create-ns (gensym (str "cordis.computer-use." (str/replace rel-name #"\.clj$" ""))))
                mod (try
                      (binding [*ns* space
                                *compile-files* false]
                        (refer 'clojure.core)
                        (let [dec (-> StandardCharsets/UTF_8
                                      (.newDecoder)
                                      (.onMalformedInput CodingErrorAction/REPORT)
                                      (.onUnmappableCharacter CodingErrorAction/REPORT))]
                          (with-open [reader (InputStreamReader. (ByteArrayInputStream. raw-bytes) dec)]
                            (clojure.lang.Compiler/load reader (str f) (.getName f)))))
                      (catch Throwable cause
                        (remove-ns (ns-name space))
                        (throw cause)))]
            (swap! cache-atom assoc canonical {:stamp stamp :module mod :ns (ns-name space)})
            (when-let [old-ns (:ns cached)]
              (try (remove-ns old-ns) (catch Throwable _ nil)))
            mod))))))

(def ^:private policy (load-sibling-module "policy.clj"))
(def ^:private protocol (load-sibling-module "protocol.clj"))
(def ^:private driver-mod (load-sibling-module "driver.clj"))
(def ^:private tools-mod (load-sibling-module "tools.clj"))

(defn- now-ms [] (System/currentTimeMillis))
(defn- now-str [] (str (Instant/now)))
(defn- current-jvm-pid [] (try (.pid (ProcessHandle/current)) (catch Throwable _ nil)))
(defn- env-desktop-pid []
  (try (some-> (not-empty (System/getenv "CORDIS_DESKTOP_PID")) str/trim parse-long)
       (catch Throwable _ nil)))

(declare ensure-teardown-hook! teardown-driver!)

(defn- with-state [f]
  ((:with-resource state-res)
   (fn [st]
     (ensure-teardown-hook! st)
     (f st))))
(defn- safe-with-state [f] (try (with-state f) (catch clojure.lang.ExceptionInfo _ nil)))

;; Lock ordering invariant: ALWAYS acquire `driver-lock` BEFORE `kill-rpc-lock`, never reverse.
(def ^:private driver-lock (Object.))
(def ^:private kill-rpc-lock (Object.))

(defn- resolve-store [context explicit-store]
  (or explicit-store
      (:chat/store context)
      (when context
        (try
          (when-let [store-fn (optional-entrypoint context :threads/store)]
            (store-fn context))
          (catch Throwable _ nil)))))

(defn- publish-event! [context store event]
  (let [eff-ctx (or context (safe-with-state #(-> @% :last-context)))
        eff-store (or store (resolve-store eff-ctx nil) (safe-with-state #(-> @% :last-store)))
        events (or (when eff-ctx (optional-entrypoint eff-ctx :harness/events))
                   (try (lookup :harness/events) (catch Throwable _ nil)))]
    (when events
      (try ((:publish! events) eff-ctx eff-store event)
           (catch Throwable _ nil)))))

(defn- remember-context! [context store]
  (when (or context store)
    (safe-with-state
      (fn [st]
        (when-let [ctx-factory (:computer-use/driver-factory context)]
          (locking driver-lock
            (when-not (identical? ctx-factory (:driver-factory @st))
              (teardown-driver! st "Switching computer-use driver factory.")
              (swap! st assoc
                     :driver-factory ctx-factory
                     :last-permissions nil
                     :window-cache {} :window-order []
                     :snapshot-cache {} :snapshot-order []
                     :frame-cache {} :frame-order []))))
        (swap! st (fn [s]
                    (if (map? s)
                      (cond-> s
                        context (assoc :last-context context)
                        store (assoc :last-store store))
                      s)))))))

(defn- raw-settings [context]
  (try
    (if-let [getter (or (when context (optional-entrypoint context :settings/get))
                        (lookup :settings/get))]
      (or (getter context) {})
      {})
    (catch Throwable _ {})))

(defn- effective-policy [context]
  (let [overrides (or (safe-with-state #(:session-overrides @%)) {})]
    ((:effective-settings policy) (raw-settings context) overrides)))

(defn- self-pids-from-state
  ([snap] (self-pids-from-state snap nil))
  ([snap extra-pids]
   (let [sess (:session snap)]
     (vec (distinct (keep #(when (integer? %) (long %))
                          (concat [(current-jvm-pid)
                                   (env-desktop-pid)
                                   (get-in sess [:info :pid])
                                   (some-> (:handle sess) :pid)]
                                  extra-pids)))))))

(defn- effective-os [snap]
  (or ((:normalize-os policy) (get-in snap [:session :info :os]))
      ((:current-os driver-mod))))

(defn- ready-handle [snap]
  (let [sess (:session snap)]
    (when (and (= :ready (:status sess)) (:handle sess))
      (:handle sess))))

(defn- guard-state-from-snap [snap]
  (let [s (or snap {})]
    {:killed? (boolean (:killed? s))
     :session-approved-apps (or (:session-approved-apps s) #{})
     :self-pids (self-pids-from-state s)
     :os (effective-os s)
     :driver-os (or (get-in s [:session :info :os]) (name ((:current-os driver-mod))))
     :capture-epoch (long (or (:capture-policy-epoch s) 0))}))

;; ---- Resource teardown & idle timer management ----

(defn- cancel-idle-timer! [st]
  (when-let [t (:idle-timer @st)]
    (swap! st assoc :idle-timer nil)
    (when-let [cancel! (:cancel! t)]
      (try (cancel! false) (catch Throwable _ nil)))))

(defn- drain-pending-approvals!
  "Atomically remove pending approvals matching `pred` and deliver their promises immediately."
  [st pred decision-kw reason]
  (let [resolved-at (now-str)
        [old _] (swap-vals! st (fn [s]
                                 (if (map? s)
                                   (update s :pending-approvals
                                           (fn [m] (into {} (remove (fn [[_ v]] (pred v))) (or m {}))))
                                   s)))
        entries (vec (filter pred (vals (:pending-approvals old))))]
    (doseq [{:keys [promise]} entries]
      (deliver promise {:decision decision-kw :reason reason :resolved-at resolved-at}))
    {:entries entries :ctx (:last-context old) :store (:last-store old)
     :decision-kw decision-kw :resolved-at resolved-at}))

(defn- publish-approval-resolutions! [{:keys [entries ctx store decision-kw resolved-at]}]
  (doseq [{:keys [public]} entries]
    (publish-event! ctx store
                    {:scope "computer_use"
                     :thread-id (:thread-id public)
                     :run-id (:run-id public)
                     :type "computer_use.approval.resolved"
                     :payload {:id (:id public)
                               :decision (name decision-kw)
                               :resolved-at resolved-at}})))

(defn- fail-pending-approvals! [st pred decision-kw reason]
  (publish-approval-resolutions! (drain-pending-approvals! st pred decision-kw reason)))

(defn- close-driver-handle!
  ([drv reason] (close-driver-handle! drv reason false))
  ([drv reason force?]
   (when drv
     (let [close! (:close! drv)]
       (try
         (if force? (close! reason true) (close! reason))
         (catch clojure.lang.ArityException _
           (try (close! reason)
                (catch Throwable _ (try (close!) (catch Throwable _ nil)))))
         (catch Throwable _
           (try (close!) (catch Throwable _ nil))))))))

(defn- submit-managed!
  "Submit `f` onto a managed `:executor` resource without pinning its drain lease across
  potentially blocking subscriber/listener callbacks."
  [exec-res f]
  (try
    ((:with-resource exec-res)
     (fn [{:keys [^ExecutorService executor]}]
       (when (and executor (not (.isShutdown executor)))
         (.submit executor ^Runnable (fn [] (try (f) (catch Throwable _ nil)))))))
    (catch Throwable _ nil)))

(defn- submit-tracked-listener! [st listener-fn public-approval]
  (let [tok (Object.)
        done? (atom false)
        fut (submit-managed!
              listener-exec-res
              (fn []
                (try
                  (listener-fn public-approval)
                  (finally
                    (reset! done? true)
                    (swap! st (fn [s] (if (map? s) (update s :listener-futures dissoc tok) s)))))))]
    (when fut
      (swap! st (fn [s]
                  (if (and (map? s) (not @done?))
                    (assoc-in s [:listener-futures tok] fut)
                    s))))
    fut))

(defn- abort-driver-handles!
  "Non-blocking termination of any active or starting session handle WITHOUT acquiring
  `driver-lock`, unblocking any startup RPC stuck on a dead or stalled helper."
  [st reason]
  (let [snap @st]
    (when (map? snap)
      (when-let [drv (get-in snap [:session :handle])]
        (close-driver-handle! drv reason true)))))

(defn- teardown-driver! [st reason]
  (abort-driver-handles! st reason)
  (locking driver-lock
    (cancel-idle-timer! st)
    (let [[old _] (swap-vals! st (fn [s] (if (map? s) (assoc s :session nil) s)))]
      (when-let [drv (get-in old [:session :handle])]
        (close-driver-handle! drv reason false)))))

(defn- teardown-driver-if-gen! [st expected-gen reason]
  (when expected-gen
    (let [snap @st]
      (when (and (map? snap) (= (get-in snap [:session :id]) expected-gen))
        (when-let [drv (get-in snap [:session :handle])]
          (close-driver-handle! drv reason true))))
    (locking driver-lock
      (when (= (get-in @st [:session :id]) expected-gen)
        (teardown-driver! st reason)))))

(defn- ensure-teardown-hook! [st]
  (let [cur @st]
    (when (and (map? cur) (nil? (get-in cur [:teardown-hooks :computer-use])))
      (swap! st (fn [s]
                  (if (and (map? s) (nil? (get-in s [:teardown-hooks :computer-use])))
                    (assoc-in s [:teardown-hooks :computer-use]
                              (fn [_]
                                ;; Drain approvals, retire driver, and cancel listeners FIRST so
                                ;; slow external subscribers never delay driver retirement.
                                (let [drained (try (drain-pending-approvals! st (constantly true) :closed "Computer-use plugin closed.")
                                                   (catch Throwable _ nil))]
                                  (try (teardown-driver! st "Computer-use plugin closed.") (catch Throwable _ nil))
                                  (let [[old _] (swap-vals! st (fn [cur]
                                                                 (if (map? cur)
                                                                   (assoc cur :listener-futures {} :cancel-inflight {})
                                                                   cur)))]
                                    (doseq [^Future f (vals (:listener-futures old))]
                                      (try (.cancel f true) (catch Throwable _ nil)))
                                    (doseq [{:keys [^Future future promise]} (vals (:cancel-inflight old))]
                                      (when future (try (.cancel future true) (catch Throwable _ nil)))
                                      (when promise (deliver promise nil)))
                                    (when-let [^ThreadPoolExecutor cpool (:cancel-pool old)]
                                      (try (.shutdownNow cpool) (catch Throwable _ nil))))
                                  (when (seq (:entries drained))
                                    (when-not (submit-managed! notif-exec-res #(publish-approval-resolutions! drained))
                                      (try (publish-approval-resolutions! drained) (catch Throwable _ nil)))))))
                    s))))))

(defn- schedule-idle-check! [idle-ms]
  (when (and idle-ms (pos? (long idle-ms)))
    (when-not (safe-with-state #(some? (:idle-timer @%)))
      (let [period-ms (max 50 (min 5000 (long (quot (long idle-ms) 2))))]
        (try
          (let [reg ((:schedule-periodic-leased! sched-res)
                     period-ms period-ms
                     (fn []
                       (try
                         (safe-with-state
                           (fn [st]
                             (let [snap @st
                                   eff-idle (long (or (get-in snap [:session-overrides :computer-use/idle-shutdown-ms])
                                                      idle-ms))]
                               (when (and (map? snap)
                                          (ready-handle snap)
                                          (empty? (:pending-approvals snap))
                                          (empty? (:active-cu-runs snap))
                                          (>= (- (now-ms) (long (or (:last-activity-ms snap) 0)))
                                              eff-idle))
                                 (teardown-driver! st "Computer-use helper closed after idle timeout.")))))
                         (catch Throwable _ nil))))]
            (safe-with-state
              (fn [st]
                (let [[old _] (swap-vals! st (fn [s]
                                               (if (and (map? s) (nil? (:idle-timer s)))
                                                 (assoc s :idle-timer reg)
                                                 s)))]
                  (when (some? (:idle-timer old))
                    (try ((:cancel! reg) false) (catch Throwable _ nil)))))))
          (catch Throwable _ nil))))))

;; ---- Kill switch & active run cancellation ----

(declare status-payload)

(defn- current-permissions [snap]
  (let [sp (get-in snap [:session :permissions])]
    (if (some? sp) sp (:last-permissions snap))))

(defn- publish-status-event! [context store]
  (let [cfg (effective-policy context)
        snap (or (safe-with-state #(deref %)) {})
        perms (current-permissions snap)]
    (publish-event! context store
                    {:scope "computer_use"
                     :type "computer_use.status"
                     :payload (cond-> {:enabled (boolean (:enabled? cfg))
                                       :approval-mode (name (:approval-mode cfg))
                                       :killed (boolean (:killed? snap))
                                       :active (boolean (and (:enabled? cfg) (not (:killed? snap))))}
                                (map? perms) (assoc :permissions perms))})))

(defn- make-cancel-pool ^ThreadPoolExecutor []
  (let [tf (reify ThreadFactory
             (newThread [_ r]
               (doto (Thread. ^Runnable r "Cordis CU cancel")
                 (.setDaemon true))))
        ;; core=16 with allowCoreThreadTimeOut=true so blocked workers never queue targets 3..16
        ;; behind them, while AbortPolicy makes saturation observable so rejected :cancel-inflight
        ;; entries are always cleared and retriable.
        pool (ThreadPoolExecutor.
               (int 16) (int 16) (long 30) TimeUnit/SECONDS
               (ArrayBlockingQueue. 64)
               tf
               (ThreadPoolExecutor$AbortPolicy.))]
    (.allowCoreThreadTimeOut pool true)
    pool))

(defn- dispatch-coalesced-cancel!
  "Coalesce in-flight run cancellation per `rid` onto the bounded, state-owned
  ThreadPoolExecutor (up to 16 concurrent workers, `.shutdownNow` on teardown with no
  self-wait deadlock or drain-lease quarantine) so repeated hotkeys never duplicate
  blocked workers and 4 blocked completions cannot delay a 5th target."
  [st runs-api rid r-ctx explicit-store last-store]
  (let [fresh-p (promise)
        [old _] (swap-vals! st (fn [s]
                                 (if (and (map? s) (not (contains? (:cancel-inflight s) rid)))
                                   (assoc-in s [:cancel-inflight rid] {:promise fresh-p :future nil})
                                   s)))
        existing (get-in old [:cancel-inflight rid])]
    (if existing
      (:promise existing)
      (let [^ThreadPoolExecutor cpool (:cancel-pool @st)
            fut (when (and cpool (not (.isShutdown cpool)))
                  (try
                    (.submit cpool
                             ^Runnable
                             (fn []
                               (try
                                 (let [r-store (or explicit-store (resolve-store r-ctx nil) last-store)]
                                   (deliver fresh-p
                                            (try (when ((:cancel! runs-api) r-ctx r-store rid) rid)
                                                 (catch Throwable _ nil))))
                                 (finally
                                   (swap! st (fn [s]
                                               (if (and (map? s) (identical? fresh-p (get-in s [:cancel-inflight rid :promise])))
                                                 (update s :cancel-inflight dissoc rid)
                                                 s)))))))
                    (catch Throwable _ nil)))]
        (if fut
          (do
            (swap! st (fn [s]
                        (if (and (map? s) (identical? fresh-p (get-in s [:cancel-inflight rid :promise])))
                          (assoc-in s [:cancel-inflight rid :future] fut)
                          s)))
            fresh-p)
          (do
            (swap! st (fn [s]
                        (if (and (map? s) (identical? fresh-p (get-in s [:cancel-inflight rid :promise])))
                          (update s :cancel-inflight dissoc rid)
                          s)))
            (deliver fresh-p nil)
            fresh-p))))))

(defn- cancel-active-cu-runs!
  "Cancel all active/tracked computer-use runs with per-run coalescing on the bounded
  state-owned `:cancel-pool` so a blocked subscriber in one store/run never stalls other
  runs, duplicates blocked workers, wedges `:kill-executor`, or faults teardown."
  [context store snap]
  (let [deadline (+ (System/nanoTime) (* 500 1000000))
        eff-ctx (or context (:last-context snap))
        runs-api (or (when eff-ctx (optional-entrypoint eff-ctx :harness/runs))
                     (try (lookup :harness/runs) (catch Throwable _ nil)))
        live-active (when runs-api (try ((:list-active runs-api)) (catch Throwable _ [])))
        live-ids (set (keep :run-id live-active))
        tracked-map (merge (:cu-runs snap) (:active-cu-runs snap))
        target-ids (vec (distinct (concat (keys (:active-cu-runs snap))
                                          (filter (set (keys (:cu-runs snap))) live-ids))))]
    (if (and runs-api (seq target-ids))
      (or (safe-with-state
            (fn [st]
              (let [promises (mapv (fn [rid]
                                     (let [entry (get tracked-map rid)
                                           r-ctx (or (:context entry) eff-ctx)
                                           explicit-store (or (:store entry) store)]
                                       (dispatch-coalesced-cancel! st runs-api rid r-ctx explicit-store (:last-store snap))))
                                   target-ids)]
                (vec (keep (fn [p]
                             (let [rem-ns (- deadline (System/nanoTime))]
                               (if (pos? rem-ns)
                                 (deref p (max 1 (quot rem-ns 1000000)) nil)
                                 (when (realized? p) @p))))
                           promises)))))
          [])
      [])))

(defn- send-kill-rpc!
  "Issue kill.engage or kill.reset RPC to `drv` (caller must hold `kill-rpc-lock`)."
  [drv killed? reason source]
  (let [method (if killed? "kill.engage" "kill.reset")
        params (if killed?
                 {:reason (or reason "Kill switch active")
                  :source (or source "api")}
                 {})]
    (try
      ((:call! drv) method params {:timeout-ms 2000})
      (catch Throwable t
        {:ok? false
         :error_code "KILLED"
         :message (str "Failed to synchronize kill switch (" method ") with helper: "
                       (or (ex-message t) (.getSimpleName (class t))))}))))

(defn- sync-kill-state-to-driver!
  "Serialize kill.engage / kill.reset RPCs under `kill-rpc-lock` reading the LATEST host
  kill state. Never acquires `driver-lock` while holding `kill-rpc-lock`."
  [st]
  (let [retire (locking kill-rpc-lock
                 (let [snap @st
                       drv (ready-handle snap)
                       gen (get-in snap [:session :id])]
                   (when (and drv ((:alive? drv)))
                     (let [killed? (boolean (:killed? snap))
                           res (send-kill-rpc! drv killed? (:kill-reason snap) (:kill-source snap))]
                       (when-not (:ok? res)
                         {:gen gen
                          :reason (str "Retiring helper after " (if killed? "kill.engage" "kill.reset")
                                       " failed: " (or (:message res) "unacknowledged"))})))))]
    (when retire
      (teardown-driver-if-gen! st (:gen retire) (:reason retire)))))

(defn- latch-kill-and-drain!
  "Atomically engage global kill latch, drain pending approvals, and (when `bump-hotkey?`
  for matching/unspecified generation) advance `:hotkey-seq`. Delivers all drained promises."
  [st reason source originating-gen bump-hotkey?]
  (let [resolved-at (now-str)
        [old after] (swap-vals!
                      st
                      (fn [s]
                        (if (map? s)
                          (cond-> (assoc s
                                         :killed? true
                                         :kill-reason reason
                                         :kill-source source
                                         :pending-approvals {})
                            (and bump-hotkey?
                                 (or (nil? originating-gen) (= (get-in s [:session :id]) originating-gen)))
                            (update-in [:session :hotkey-seq] (fnil inc 0)))
                          s)))
        entries (vec (vals (:pending-approvals old)))]
    (doseq [{:keys [promise]} entries]
      (deliver promise {:decision :killed
                        :reason (str "Computer-use kill switch engaged: " reason)
                        :resolved-at resolved-at}))
    {:old old :after after :entries entries :resolved-at resolved-at}))

(defn- engage-kill! [context {:keys [reason source store from-driver?] :or {reason "Kill switch activated" source "api"}}]
  (remember-context! context store)
  (with-state
    (fn [st]
      (let [{:keys [old after entries resolved-at]} (latch-kill-and-drain! st reason source nil false)
            sess (:session after)]
        (when (and (= :starting (:status sess)) (:handle sess))
          (close-driver-handle! (:handle sess) (str "Computer-use kill switch engaged: " reason) true))
        (when-not from-driver?
          (sync-kill-state-to-driver! st))
        (let [cancelled (cancel-active-cu-runs! context store after)]
          (publish-event! context store
                          {:scope "computer_use"
                           :type "computer_use.killed"
                           :payload {:killed true :reason reason :source source}})
          (publish-approval-resolutions! {:entries entries :ctx (or context (:last-context old))
                                          :store (or store (:last-store old))
                                          :decision-kw :killed :resolved-at resolved-at})
          (publish-status-event! context store)
          {:killed true :reason reason :source source :cancelled-runs cancelled})))))

(defn- reset-kill!
  ([context] (reset-kill! context {}))
  ([context {:keys [store]}]
   (remember-context! context store)
   (with-state
     (fn [st]
       (swap! st assoc :killed? false :kill-reason nil :kill-source nil)
       (sync-kill-state-to-driver! st)
       (let [cfg (effective-policy context)]
         (publish-status-event! context store)
         {:killed false
          :enabled (boolean (:enabled? cfg))
          :active (boolean (:enabled? cfg))})))))

;; ---- Driver spawning, handshake, configuration & notifications ----

(defn- driver-policy-fingerprint [cfg self-pids]
  {:spec ((:denylist-spec-for-driver policy) cfg self-pids)
   :max-image-edge (:max-image-edge cfg)})

(defn- configure-driver!
  ([st drv cfg] (configure-driver! st drv cfg nil nil))
  ([st drv cfg extra-pids] (configure-driver! st drv cfg extra-pids nil))
  ([st drv cfg extra-pids stopped?]
   (let [snap @st
         fp (driver-policy-fingerprint cfg (self-pids-from-state snap extra-pids))
         cfg-res (try
                   ((:call! drv) "driver.configure"
                    (assoc (:spec fp) :max_image_edge (:max-image-edge fp))
                    (cond-> {:timeout-ms 5000} stopped? (assoc :stopped? stopped?)))
                   (catch Throwable t
                     {:ok? false :error_code "DRIVER_ERROR"
                      :message (or (ex-message t) (.getSimpleName (class t)))}))]
     (if-not (:ok? cfg-res)
       {:ok? false
        :error_code (or (:error_code cfg-res) "DRIVER_CONFIGURE_FAILED")
        :message (or (:message cfg-res) "Computer-use helper failed to apply policy configuration.")}
       {:ok? true :result (:result cfg-res) :policy-fingerprint fp}))))

(defn- merge-perm-keys
  "Merge `next-perms` into `cur-perms` respecting per-key `perm-seqs` so a delayed RPC
  reply (`obs-seq`) never overwrites a newer notification for the same key."
  [cur-perms cur-seqs next-perms obs-seq]
  (reduce-kv
    (fn [[ps sq] k v]
      (let [prev-seq (long (get sq k 0))]
        (if (>= (long obs-seq) prev-seq)
          [(assoc ps k v) (assoc sq k (long obs-seq))]
          [ps sq])))
    [(or cur-perms {}) (or cur-seqs {})]
    next-perms))

(defn- record-permissions-and-check-recycle!
  "Record `next-perms` into session (when `originating-gen` is nil or still current) using
  per-key observation sequences (`obs-seq` for delayed RPC replies, or fresh monotonic seq
  when nil). Returns {:ctx :store :gen :recycle?} where :recycle? is true iff macOS
  accessibility or screen_recording transitioned false -> true."
  ([originating-gen next-perms] (record-permissions-and-check-recycle! originating-gen next-perms nil))
  ([originating-gen next-perms obs-seq]
   (when (map? next-perms)
     (safe-with-state
       (fn [cell]
         (let [[old new]
               (swap-vals!
                 cell
                 (fn [s]
                   (let [sess (:session s)]
                     (if (and (map? s)
                              (or (nil? originating-gen) (= (:id sess) originating-gen)))
                       (let [next-seq (if obs-seq (long obs-seq) (inc (long (or (:perm-seq s) 0))))
                             eff-seq (max next-seq (long (or (:perm-seq s) 0)))
                             [merged-p merged-sq] (merge-perm-keys (if sess (:permissions sess) (:last-permissions s))
                                                                   (when sess (:perm-seqs sess))
                                                                   next-perms next-seq)
                             s' (assoc s :perm-seq eff-seq :last-permissions merged-p)]
                         (if sess
                           (assoc s' :session (assoc sess :permissions merged-p :perm-seqs merged-sq))
                           s'))
                       s))))
               same-driver? (and (map? old)
                                 (or (nil? originating-gen) (= (get-in old [:session :id]) originating-gen)))]
           (if same-driver?
             (let [prev (current-permissions old)
                   after (current-permissions new)
                   gained? (or (and (false? (:accessibility prev)) (true? (:accessibility after)))
                               (and (false? (:screen_recording prev)) (true? (:screen_recording after))))
                   os (effective-os old)]
               {:ctx (:last-context old)
                :store (:last-store old)
                :gen (or originating-gen (get-in old [:session :id]))
                :permissions after
                :recycle? (and gained? (= :macos os))})
             ;; Retired/stale generation: return current authoritative projection without recycling or publishing.
             {:stale? true
              :permissions (current-permissions old)})))))))

(defn- recycle-macos-driver! [expected-gen]
  (safe-with-state
    (fn [cell]
      (let [msg "Restarting helper to pick up newly granted macOS permissions."]
        (if expected-gen
          (teardown-driver-if-gen! cell expected-gen msg)
          (teardown-driver! cell msg))))))

(defn- handle-driver-notification! [originating-gen method params]
  (case method
    "event.kill_switch"
    (safe-with-state
      (fn [st]
        (let [reason (or (:reason params)
                         (when-let [hk (:hotkey params)] (str "Global kill-switch hotkey (" hk ") triggered"))
                         "Global kill-switch hotkey triggered")
              source (or (:source params) "hotkey")
              {:keys [after entries resolved-at]} (latch-kill-and-drain! st reason source originating-gen true)
              ctx (:last-context after)
              store (:last-store after)]
          (submit-managed!
            notif-exec-res
            (fn []
              (publish-event! ctx store
                              {:scope "computer_use"
                               :type "computer_use.killed"
                               :payload {:killed true :reason reason :source source}})
              (publish-approval-resolutions! {:entries entries :ctx ctx :store store
                                              :decision-kw :killed :resolved-at resolved-at})
              (publish-status-event! ctx store)))
          (submit-managed!
            kill-exec-res
            (fn []
              (cancel-active-cu-runs! ctx store after))))))

    "event.permissions_changed"
    (let [next-perms (select-keys (or params {}) [:accessibility :screen_recording :uipi_integrity])]
      (when-let [{:keys [ctx store gen recycle? stale?]} (record-permissions-and-check-recycle! originating-gen next-perms nil)]
        (when-not stale?
          (submit-managed!
            notif-exec-res
            (fn []
              (when recycle?
                (recycle-macos-driver! gen))
              (publish-status-event! ctx store))))))

    nil))

(defn- sync-driver-policy-locked!
  "Synchronize a live driver under `driver-lock` until the helper matches the latest
  effective policy fingerprint. Fails closed if concurrent updates fail to converge."
  ([st drv context extra-pids] (sync-driver-policy-locked! st drv context extra-pids nil))
  ([st drv context extra-pids stopped?]
   (loop [attempt 0]
     (let [cfg (effective-policy context)
           cfg-res (configure-driver! st drv cfg extra-pids stopped?)]
       (if-not (:ok? cfg-res)
         cfg-res
         (let [after-snap @st
               latest-cfg (effective-policy context)
               latest-fp (driver-policy-fingerprint latest-cfg (self-pids-from-state after-snap extra-pids))]
           (cond
             (= latest-fp (:policy-fingerprint cfg-res))
             {:ok? true :policy-fingerprint (:policy-fingerprint cfg-res) :cfg latest-cfg}

             (< attempt 4)
             (recur (inc attempt))

             :else
             {:ok? false
              :error_code "DRIVER_CONFIGURE_FAILED"
              :message "Computer-use policy did not converge after concurrent updates."})))))))

(defn- check-driver-admission [cfg snap {:keys [allow-disabled? allow-killed? mutating?]}]
  (cond
    (and (not allow-disabled?) (not (:enabled? cfg)))
    {:ok? false :error_code "POLICY_DENIED"
     :message "Computer use is disabled. Enable it in Settings > Computer Use."}

    (and (not allow-killed?) (:killed? snap))
    {:ok? false :error_code "KILLED"
     :message (or (:kill-reason snap) "Computer-use kill switch is active. Reset it before resuming.")}

    (and mutating? (= :read-only (:approval-mode cfg)))
    {:ok? false :error_code "POLICY_DENIED"
     :message "Computer use is in :read-only mode; mutating desktop actions are disabled."}

    :else nil))

(defn- spawn-driver-transport! [factory cfg callbacks]
  (if factory
    (try
      {:ok? true :driver (factory (assoc callbacks :cfg cfg))}
      (catch Throwable t
        {:ok? false :error_code "DRIVER_UNAVAILABLE"
         :message (str "Custom computer-use driver factory failed: "
                       (or (ex-message t) (.getSimpleName (class t))))}))
    (let [bin ((:resolve-helper-binary driver-mod)
               {:plugin-dir plugin-dir :helper-bin (:helper-bin cfg)})]
      (if-not (:ok? bin)
        {:ok? false :error_code "DRIVER_UNAVAILABLE" :message (:message bin)}
        (try
          (let [proc ((:spawn-native-process! driver-mod) (:path bin) {:parent-pid (current-jvm-pid)})
                client ((:start-stdio-client protocol) proc
                        (assoc callbacks :read-json read-json-untrusted :write-json write-json))]
            {:ok? true :driver client})
          (catch Throwable t
            {:ok? false :error_code "DRIVER_UNAVAILABLE"
             :message (str "Failed to spawn computer-use helper: "
                           (or (ex-message t) (.getSimpleName (class t))))}))))))

(defn- reconcile-and-publish-driver-locked!
  "Reconcile startup kill.engage/kill.reset AND policy fingerprint, then publish `:session`
  as `:ready` under `kill-rpc-lock` (caller holds `driver-lock`). Reads settings, driver
  liveness, and clock OUTSIDE `swap-vals!` and requires current desired policy fingerprint
  to match the helper's acknowledged fingerprint before publishing."
  [st context gen-id drv info hello-perms final-sync start-hk extra-pids {:keys [allow-disabled? allow-killed? stopped?]} abort!]
  (locking kill-rpc-lock
    (loop [attempt (long 0)
           helper-killed? false
           seen-hk (long start-hk)
           cur-sync final-sync]
      (let [cur-snap @st
            cur-hk (long (or (get-in cur-snap [:session :hotkey-seq]) 0))
            cur-helper-killed? (or helper-killed? (not= cur-hk seen-hk))
            want-killed? (boolean (:killed? cur-snap))]
        (if (and want-killed? (not allow-killed?))
          (abort! "Kill switch engaged during startup"
                  {:ok? false :error_code "KILLED"
                   :message (or (:kill-reason cur-snap) "Computer-use kill switch engaged during startup.")})
          (let [sync-kill-res (if (= cur-helper-killed? want-killed?)
                                {:ok? true}
                                (send-kill-rpc! drv want-killed?
                                                (or (:kill-reason cur-snap) "Kill switch active")
                                                (or (:kill-source cur-snap) "latched")))]
            (if-not (:ok? sync-kill-res)
              (abort! "Failed to synchronize kill switch"
                      {:ok? false :error_code "KILLED"
                       :message (or (:message sync-kill-res)
                                    "Computer-use helper failed to acknowledge kill switch state.")})
              ;; Read settings, liveness, and clock strictly OUTSIDE swap-vals!.
              (let [base-settings (raw-settings context)
                    drv-alive? (boolean ((:alive? drv)))
                    ts (now-ms)
                    ack-fp (:policy-fingerprint cur-sync)
                    [_ pub-snap]
                    (swap-vals!
                      st
                      (fn [s]
                        (let [sess (:session s)
                              cand-cfg ((:effective-settings policy) base-settings (:session-overrides s))
                              desired-fp (driver-policy-fingerprint cand-cfg (self-pids-from-state s extra-pids))]
                          (if (and (map? s)
                                   drv-alive?
                                   (= (:id sess) gen-id)
                                   (= (boolean (:killed? s)) want-killed?)
                                   (= (long (or (:hotkey-seq sess) 0)) cur-hk)
                                   (= desired-fp ack-fp)
                                   (or allow-disabled? (:enabled? cand-cfg)))
                            (let [;; Preserve any startup notification delta over fresh hello-perms.
                                  merged-perms (cond
                                                 (and (map? hello-perms) (map? (:permissions sess)))
                                                 (merge hello-perms (:permissions sess))
                                                 (map? hello-perms) hello-perms
                                                 :else (:permissions sess))
                                  next-sess (assoc sess
                                                   :status :ready
                                                   :handle drv
                                                   :info info
                                                   :policy-fp ack-fp
                                                   :permissions merged-perms)]
                              (cond-> (assoc s :session next-sess :last-activity-ms ts)
                                (some? merged-perms) (assoc :last-permissions merged-perms)))
                            s))))
                    pub-sess (:session pub-snap)
                    published? (and (= (:id pub-sess) gen-id)
                                    (= :ready (:status pub-sess))
                                    (identical? (:handle pub-sess) drv))
                    pub-cfg ((:effective-settings policy) base-settings (:session-overrides pub-snap))
                    pub-fp (driver-policy-fingerprint pub-cfg (self-pids-from-state pub-snap extra-pids))]
                (cond
                  published?
                  {:ok? true
                   :driver drv
                   :driver-gen gen-id
                   :policy-fp ack-fp
                   :info info
                   :cfg pub-cfg
                   :snap pub-snap
                   :missing-permissions?
                   (boolean (and hello-perms
                                 (or (false? (:accessibility (:permissions pub-sess)))
                                     (false? (:screen_recording (:permissions pub-sess))))))}

                  (and (< attempt 4)
                       drv-alive?
                       (= (:id pub-sess) gen-id)
                       (or allow-disabled? (:enabled? pub-cfg))
                       (or (not= (boolean (:killed? pub-snap)) want-killed?)
                           (not= (long (or (:hotkey-seq pub-sess) 0)) cur-hk)
                           (not= pub-fp ack-fp)))
                  (let [next-sync (if (= pub-fp ack-fp)
                                    cur-sync
                                    (sync-driver-policy-locked! st drv context extra-pids stopped?))]
                    (if (:ok? next-sync)
                      (recur (inc attempt) want-killed? cur-hk next-sync)
                      (abort! "Policy changed before publication" next-sync)))

                  :else
                  (abort! "Driver state changed during publication"
                          (if (and (not allow-killed?) (:killed? pub-snap))
                            {:ok? false :error_code "KILLED"
                             :message (or (:kill-reason pub-snap) "Computer-use kill switch engaged during startup.")}
                            {:ok? false :error_code "DRIVER_CLOSED"
                             :message "Computer-use helper closed or disabled during startup."})))))))))))

(defn- handshake-and-publish-driver-locked! [st context init-cfg {:keys [stopped?] :as opts}]
  (let [gen-id (str (UUID/randomUUID))
        clear-gen! (fn []
                     (swap! st (fn [s]
                                 (if (and (map? s) (= (get-in s [:session :id]) gen-id))
                                   (assoc s :session nil)
                                   s))))
        callbacks {:on-notification (fn [m p] (handle-driver-notification! gen-id m p))
                   :on-stderr (fn [_line] nil)
                   :on-close (fn [_reason] (safe-with-state (fn [_] (clear-gen!))))}
        ;; Reserve starting generation BEFORE spawning so early callbacks bind cleanly.
        [_ pre-start] (swap-vals! st assoc :session {:id gen-id :status :starting :handle nil
                                                     :info nil :policy-fp nil :permissions nil
                                                     :perm-seqs {} :hotkey-seq 0})
        start-hk (long (or (get-in pre-start [:session :hotkey-seq]) 0))
        spawned (spawn-driver-transport! (:driver-factory @st) init-cfg callbacks)]
    (if-not (:ok? spawned)
      (do (clear-gen!) spawned)
      (let [drv (:driver spawned)
            abort! (fn [reason res]
                     (close-driver-handle! drv reason true)
                     (clear-gen!)
                     res)
            [_ after-reg] (swap-vals! st (fn [s]
                                           (if (and (map? s) (= (get-in s [:session :id]) gen-id))
                                             (assoc-in s [:session :handle] drv)
                                             s)))]
        (if (not= (get-in after-reg [:session :id]) gen-id)
          (abort! "Driver closed during startup"
                  {:ok? false :error_code "DRIVER_CLOSED" :message "Computer-use helper closed during startup."})
          (let [hello (try
                        ((:call! drv) "driver.hello" {:protocol_version 1 :parent-pid (current-jvm-pid)}
                         (cond-> {:timeout-ms 5000} stopped? (assoc :stopped? stopped?)))
                        (catch Throwable t
                          {:ok? false :error_code "DRIVER_ERROR"
                           :message (or (ex-message t) (.getSimpleName (class t)))}))]
            (if (or (not (:ok? hello))
                    (and (some? (get-in hello [:result :protocol_version]))
                         (not= 1 (get-in hello [:result :protocol_version]))))
              (abort! "Handshake failed"
                      {:ok? false
                       :error_code (or (:error_code hello) "HANDSHAKE_FAILED")
                       :message (or (:message hello) "Computer-use helper protocol version mismatch (expected 1).")})
              (let [info (merge {:os (name ((:current-os driver-mod))) :pid (:pid drv) :protocol_version 1}
                                (:result hello))
                    hello-perms (when (map? (get-in hello [:result :permissions]))
                                  (get-in hello [:result :permissions]))
                    extra-pids [(:pid drv) (:pid info)]
                    sync-res (sync-driver-policy-locked! st drv context extra-pids stopped?)]
                (if-not (:ok? sync-res)
                  (abort! "Configuration failed" sync-res)
                  (if-let [denied-pub (check-driver-admission (effective-policy context) @st opts)]
                    (abort! "Admission denied before publication" denied-pub)
                    (let [final-fp (driver-policy-fingerprint (effective-policy context)
                                                              (self-pids-from-state @st extra-pids))
                          final-sync (if (= final-fp (:policy-fingerprint sync-res))
                                       sync-res
                                       (sync-driver-policy-locked! st drv context extra-pids stopped?))]
                      (if-not (:ok? final-sync)
                        (abort! "Policy changed before publication" final-sync)
                        (reconcile-and-publish-driver-locked!
                          st context gen-id drv info hello-perms final-sync start-hk extra-pids opts abort!)))))))))))))

(defn- ensure-driver!
  ([context] (ensure-driver! context {}))
  ([context {:keys [stopped?] :as opts}]
   (remember-context! context nil)
   (let [res
         (with-state
           (fn [st]
             (locking driver-lock
               (loop [attempt (long 0)]
                 (let [snap @st
                       init-cfg (effective-policy context)]
                   (if-let [denied (check-driver-admission init-cfg snap opts)]
                     denied
                     (let [existing (ready-handle snap)
                           existing-gen (get-in snap [:session :id])
                           cur-fp (driver-policy-fingerprint init-cfg (self-pids-from-state snap))]
                       (if (and existing ((:alive? existing)))
                         (let [needs-sync? (not= cur-fp (get-in snap [:session :policy-fp]))
                               sync-res (if needs-sync?
                                          (sync-driver-policy-locked! st existing context nil stopped?)
                                          {:ok? true :policy-fingerprint cur-fp :cfg init-cfg})]
                           (if-not (:ok? sync-res)
                             (do
                               (teardown-driver-if-gen! st existing-gen
                                                        (str "Retiring computer-use helper after policy sync failed: "
                                                             (or (:message sync-res) "driver.configure failed")))
                               sync-res)
                             (let [base-settings (raw-settings context)
                                   ts (now-ms)
                                   ack-fp (:policy-fingerprint sync-res)
                                   [_ after-snap]
                                   (swap-vals!
                                     st
                                     (fn [s]
                                       (let [sess (:session s)
                                             cand-cfg ((:effective-settings policy) base-settings (:session-overrides s))
                                             desired-fp (driver-policy-fingerprint cand-cfg (self-pids-from-state s))]
                                         (if (and (map? s)
                                                  (= (:id sess) existing-gen)
                                                  (= :ready (:status sess))
                                                  (identical? (:handle sess) existing))
                                           ;; ALWAYS record actual acknowledged `ack-fp` on the live session so an
                                           ;; A -> B -> A policy reversal cannot leave stale A and skip re-configure!
                                           (let [s' (assoc-in s [:session :policy-fp] ack-fp)]
                                             (if (and (= desired-fp ack-fp)
                                                      (nil? (check-driver-admission cand-cfg s' opts)))
                                               (assoc s' :last-activity-ms ts)
                                               s'))
                                           s))))
                                   after-sess (:session after-snap)
                                   after-cfg ((:effective-settings policy) base-settings (:session-overrides after-snap))
                                   after-fp (driver-policy-fingerprint after-cfg (self-pids-from-state after-snap))
                                   admitted? (and (= (:id after-sess) existing-gen)
                                                  (= :ready (:status after-sess))
                                                  (identical? (:handle after-sess) existing)
                                                  (= ack-fp after-fp)
                                                  (= (:policy-fp after-sess) ack-fp)
                                                  (nil? (check-driver-admission after-cfg after-snap opts)))]
                               (cond
                                 admitted?
                                 {:ok? true :driver existing :driver-gen existing-gen :policy-fp ack-fp
                                  :info (:info after-sess) :cfg after-cfg :snap after-snap}

                                 (< attempt 4)
                                 (recur (inc attempt))

                                 :else
                                 (or (check-driver-admission after-cfg after-snap opts)
                                     {:ok? false :error_code "DRIVER_CLOSED"
                                      :message "Computer-use helper state changed during policy synchronization."})))))
                         (handshake-and-publish-driver-locked! st context init-cfg opts)))))))))]
     (when (:ok? res)
       (schedule-idle-check! (:idle-shutdown-ms (or (:cfg res) (effective-policy context))))
       (when (:missing-permissions? res)
         (publish-status-event! context nil)))
     res)))

(defn- call-driver!
  ([context method params] (call-driver! context method params {}))
  ([context method params {:keys [retry-on-close? pre-call-check] :as opts}]
   (loop [attempt (long 0)
          policy-retries (long 0)]
     (let [ensured (ensure-driver! context opts)]
       (if-not (:ok? ensured)
         ensured
         (let [base-settings (raw-settings context)
               live-snap (or (safe-with-state #(deref %)) {})
               live-cfg ((:effective-settings policy) base-settings (:session-overrides live-snap))
               live-sess (:session live-snap)
               drv (:driver ensured)
               drv-gen (:driver-gen ensured)
               ack-fp (:policy-fp ensured)
               desired-fp (driver-policy-fingerprint live-cfg (self-pids-from-state live-snap))
               session-current? (and (= (:id live-sess) drv-gen)
                                     (= :ready (:status live-sess))
                                     (identical? (:handle live-sess) drv)
                                     (= ack-fp desired-fp)
                                     (= (:policy-fp live-sess) ack-fp))
               live-denied (check-driver-admission live-cfg live-snap opts)
               short-circuit (or live-denied
                                 (when pre-call-check
                                   (pre-call-check live-cfg (guard-state-from-snap live-snap))))]
           (cond
             short-circuit
             short-circuit

             (not session-current?)
             (if (< policy-retries 4)
               (recur attempt (inc policy-retries))
               {:ok? false :error_code "DRIVER_CLOSED"
                :message "Computer-use helper policy or session changed before dispatch; retry."})

             :else
             (let [obs-seq (long (or (safe-with-state #(get (swap! % update :perm-seq (fnil inc 0)) :perm-seq)) 0))
                   res (try
                         ((:call! drv) method params opts)
                         (catch clojure.lang.ExceptionInfo e
                           (let [d (ex-data e)]
                             {:ok? false :error_code (or (:error_code d) "DRIVER_ERROR")
                              :message (ex-message e) :data d}))
                         (catch Throwable t
                           {:ok? false :error_code "DRIVER_ERROR"
                            :message (or (ex-message t) (.getSimpleName (class t)))}))]
               (when (= "DRIVER_CLOSED" (:error_code res))
                 (safe-with-state
                   (fn [st]
                     (swap! st (fn [s]
                                 (if (and (map? s) (identical? (get-in s [:session :handle]) drv))
                                   (assoc s :session nil)
                                   s))))))
               (cond
                 (and (= "DRIVER_CLOSED" (:error_code res)) retry-on-close? (zero? attempt))
                 (recur 1 policy-retries)

                 (:ok? res)
                 (assoc res :driver-gen drv-gen :obs-seq obs-seq)

                 :else res)))))))))

;; ---- Permissions, Status & Policy ----

(defn- query-permissions [context]
  (let [res (call-driver! context "permissions.status" {} {:timeout-ms 5000 :retry-on-close? true
                                                           :allow-disabled? true :allow-killed? true})]
    (if (:ok? res)
      (let [p (:result res)
            rec (record-permissions-and-check-recycle! (:driver-gen res) p (:obs-seq res))]
        (if (or (nil? rec) (:stale? rec))
          (or (:permissions rec) {:accessibility nil :screen_recording nil :uipi_integrity nil})
          (or (:permissions rec) p)))
      {:accessibility nil :screen_recording nil :uipi_integrity nil :error (:message res)})))

(defn- request-permissions!
  ([context] (request-permissions! context {}))
  ([context {:keys [store accessibility screen_recording] :as opts}]
   (remember-context! context store)
   (let [parse-bool (:parse-bool-opt policy)
         prompt-params (cond-> {}
                         (contains? opts :accessibility)
                         (assoc :accessibility (parse-bool accessibility "accessibility"))
                         (contains? opts :screen_recording)
                         (assoc :screen_recording (parse-bool screen_recording "screen_recording")))
         res (call-driver! context "permissions.prompt" prompt-params
                           {:timeout-ms 10000 :allow-disabled? true :allow-killed? true})
         next-perms (when (:ok? res) (:result res))
         rec (record-permissions-and-check-recycle! (:driver-gen res) next-perms (:obs-seq res))
         {:keys [gen recycle? stale?] accepted-perms :permissions} rec
         final-perms (when (:ok? res)
                       (if (or (nil? rec) stale?)
                         (or accepted-perms {:accessibility nil :screen_recording nil :uipi_integrity nil})
                         (or accepted-perms next-perms)))]
     (when (and recycle? (not stale?))
       (recycle-macos-driver! gen)
       (when (:enabled? (effective-policy context))
         (query-permissions context)))
     (publish-status-event! context store)
     {:permissions (if (:ok? res) final-perms {:error (:message res) :error_code (:error_code res)})
      :status (status-payload context)})))

(defn- list-approvals
  ([] (list-approvals nil))
  ([_context]
   (or (safe-with-state
         (fn [st]
           (->> (vals (:pending-approvals @st))
                (map :public)
                (sort-by :created-at)
                vec)))
       [])))

(defn- status-payload [context]
  (remember-context! context nil)
  (let [cfg (effective-policy context)
        snap (or (safe-with-state #(deref %)) {})
        drv (ready-handle snap)
        alive? (boolean (and drv ((:alive? drv))))
        factory (or (:computer-use/driver-factory context) (:driver-factory snap))
        bin (when-not factory
              ((:resolve-helper-binary driver-mod)
               {:plugin-dir plugin-dir :helper-bin (:helper-bin cfg)}))
        cur-perms (current-permissions snap)
        perms (cond
                (some? cur-perms) cur-perms
                alive? (query-permissions context)
                :else {:accessibility nil :screen_recording nil :uipi_integrity nil})
        pending (->> (vals (:pending-approvals snap)) (map :public) (sort-by :created-at) vec)]
    (merge ((:policy-projection policy) cfg)
           {:killed (boolean (:killed? snap))
            :kill-reason (:kill-reason snap)
            :active (boolean (and (:enabled? cfg) (not (:killed? snap))))
            :os (or (get-in snap [:session :info :os]) (name ((:current-os driver-mod))))
            :driver {:running alive?
                     :pid (or (get-in snap [:session :info :pid]) (when drv (:pid drv)))
                     :available (boolean (or factory (:ok? bin)))
                     :error (when (and (not factory) (not (:ok? bin))) (:message bin))}
            :permissions perms
            :pending-approvals pending
            :session-approved-apps (vec (sort (:session-approved-apps snap)))})))

(defn- policy-payload [context]
  (remember-context! context nil)
  (let [cfg (effective-policy context)]
    (assoc ((:policy-projection policy) cfg)
           :approval-timeout-ms (:approval-timeout-ms cfg)
           :idle-shutdown-ms (:idle-shutdown-ms cfg))))

(defn- set-policy!
  ([context updates] (set-policy! context updates {}))
  ([context updates {:keys [store persist?]}]
   (remember-context! context store)
   (let [parsed ((:normalize-policy-updates policy) updates)
         cap-keys (:capture-policy-keys policy)
         persist-outcome (atom nil)]
     (with-state
       (fn [st]
         (let [base-settings (raw-settings context)
               [_ new-st] (swap-vals!
                            st
                            (fn [s]
                              (let [prev-cfg ((:effective-settings policy) base-settings (:session-overrides s))
                                    next-ov (merge (:session-overrides s) parsed)
                                    next-cfg ((:effective-settings policy) base-settings next-ov)
                                    cap-changed? (not= (select-keys prev-cfg cap-keys)
                                                       (select-keys next-cfg cap-keys))]
                                (cond-> (assoc s :session-overrides next-ov)
                                  cap-changed?
                                  (-> (update :capture-policy-epoch (fnil inc 0))
                                      (assoc :frame-cache {} :frame-order []
                                             :snapshot-cache {} :snapshot-order []))))))
               cfg ((:effective-settings policy) base-settings (:session-overrides new-st))]
           (when persist?
             (if-let [setter (optional-entrypoint context :settings/set!)]
               (let [err (try
                           (doseq [[k v] parsed] (setter [k] v))
                           nil
                           (catch Throwable t (or (ex-message t) (.getSimpleName (class t)))))]
                 (reset! persist-outcome (if err {:persisted false :persist-error err} {:persisted true})))
               (reset! persist-outcome {:persisted false
                                        :persist-error "Settings persistence (:settings/set!) is unavailable."})))
           (when (= :read-only (:approval-mode cfg))
             (fail-pending-approvals! st :mutating? :denied "Computer use switched to :read-only mode."))
           (when-not (:enabled? cfg)
             (fail-pending-approvals! st (constantly true) :denied "Computer use was disabled.")
             (abort-driver-handles! st "Computer use disabled."))
           (locking driver-lock
             (let [snap @st
                   latest-cfg (effective-policy context)
                   latest-fp (driver-policy-fingerprint latest-cfg (self-pids-from-state snap))
                   drv (ready-handle snap)]
               (if-not (:enabled? latest-cfg)
                 (when (:session snap)
                   (teardown-driver! st "Computer use disabled."))
                 (when (and drv ((:alive? drv)) (not= (get-in snap [:session :policy-fp]) latest-fp))
                   (let [drv-gen (get-in snap [:session :id])
                         sync-res (sync-driver-policy-locked! st drv context nil)]
                     (if (:ok? sync-res)
                       (swap! st (fn [s]
                                   (if (and (map? s)
                                            (= (get-in s [:session :id]) drv-gen)
                                            (identical? (get-in s [:session :handle]) drv))
                                     (assoc-in s [:session :policy-fp] (:policy-fingerprint sync-res))
                                     s)))
                       (teardown-driver-if-gen! st drv-gen
                                                (str "Retiring computer-use helper after policy update failed: "
                                                     (or (:message sync-res) "driver.configure failed"))))))))))))
     (publish-status-event! context store)
     (cond-> (status-payload context)
       persist? (merge @persist-outcome)))))

;; ---- Interactive Approval Coordinator ----

(defn- register-approval-listener! [listener-fn]
  (when-not (ifn? listener-fn)
    (throw (ex-info "Expected an invokable approval listener function" {:reason :bad-request})))
  (let [token (str (UUID/randomUUID))]
    (with-state (fn [st] (swap! st assoc-in [:approval-listeners token] listener-fn)))
    (fn []
      (safe-with-state (fn [st] (swap! st update :approval-listeners dissoc token)))
      nil)))

(defn- parse-approval-decision [raw]
  (let [s (cond
            (keyword? raw) (str/replace (name raw) "-" "_")
            (string? raw) (str/replace (str/lower-case (str/trim raw)) "-" "_")
            :else nil)]
    (case s
      "approve_once" [:approve-once "approve_once"]
      "approve_app_session" [:approve-app-session "approve_app_session"]
      "deny" [:deny "deny"]
      (throw (ex-info "Invalid approval decision; expected approve_once, approve_app_session, or deny"
                      {:reason :bad-request})))))

(defn- valid-app-key [k]
  (when (and (string? k) (not (str/blank? k)) (not= "unknown" k)) k))

(defn- entry-deadline-ms [entry]
  (or (when (number? (:deadline-ms entry)) (long (:deadline-ms entry)))
      (when-let [exp (get-in entry [:public :expires-at])]
        (try (.toEpochMilli (Instant/parse (str exp))) (catch Throwable _ nil)))))

(defn- decide-approval!
  ([context approval-id decision] (decide-approval! context approval-id decision {}))
  ([context approval-id decision {:keys [store]}]
   (remember-context! context store)
   (let [[dec-kw dec-wire] (parse-approval-decision decision)
         now (now-ms)
         resolved-at (str (Instant/ofEpochMilli now))
         [old new]
         (with-state
           (fn [st]
             (swap-vals!
               st
               (fn [s]
                 (if-let [e (get-in s [:pending-approvals approval-id])]
                   (let [deadline (entry-deadline-ms e)
                         expired? (and (number? deadline) (>= now (long deadline)))
                         app-key (valid-app-key (:app-key e))]
                     (cond
                       expired? (update s :pending-approvals dissoc approval-id)
                       (and (= :approve-app-session dec-kw) (nil? app-key)) s
                       :else (cond-> (update s :pending-approvals dissoc approval-id)
                               (and (= :approve-app-session dec-kw) app-key)
                               (update :session-approved-apps (fnil conj #{}) app-key))))
                   s)))))
         entry (get-in old [:pending-approvals approval-id])
         removed? (and entry (not (contains? (:pending-approvals new) approval-id)))
         deadline (when entry (entry-deadline-ms entry))
         expired? (and (number? deadline) (>= now (long deadline)))]
     (cond
       (nil? entry)
       (throw (ex-info (str "Unknown or already resolved approval " approval-id) {:reason :not-found}))

       expired?
       (do
         (when removed?
           (deliver (:promise entry) {:decision :timeout :reason "Approval request timed out." :resolved-at resolved-at})
           (publish-event! context store
                           {:scope "computer_use"
                            :thread-id (get-in entry [:public :thread-id])
                            :run-id (get-in entry [:public :run-id])
                            :type "computer_use.approval.resolved"
                            :payload {:id approval-id :decision "timeout" :resolved-at resolved-at}}))
         (throw (ex-info (str "Approval " approval-id " has expired") {:reason :conflict})))

       (and (= :approve-app-session dec-kw) (nil? (valid-app-key (:app-key entry))))
       (throw (ex-info "Cannot grant app-session approval without a concrete target application identity; use approve_once or deny."
                       {:reason :bad-request}))

       (not removed?)
       (throw (ex-info (str "Unknown or already resolved approval " approval-id) {:reason :not-found}))

       :else
       (do
         (deliver (:promise entry) {:decision dec-kw :wire dec-wire :resolved-at resolved-at})
         (publish-event! context store
                         {:scope "computer_use"
                          :thread-id (get-in entry [:public :thread-id])
                          :run-id (get-in entry [:public :run-id])
                          :type "computer_use.approval.resolved"
                          :payload {:id approval-id :decision dec-wire :resolved-at resolved-at}})
         {:id approval-id :decision dec-wire :resolved-at resolved-at})))))

(defn- await-approval! [call-site cfg {:keys [tool-name action summary target app-key mutating?]} stopped?]
  (let [id (str (UUID/randomUUID))
        created-ms (now-ms)
        timeout-ms (long (:approval-timeout-ms cfg))
        deadline-ms (+ created-ms timeout-ms)
        effective-app-key (valid-app-key app-key)
        public-approval {:id id :tool-name tool-name :action action :summary summary :target target
                         :can-allow-app (boolean effective-app-key)
                         :created-at (str (Instant/ofEpochMilli created-ms))
                         :expires-at (str (Instant/ofEpochMilli deadline-ms))
                         :run-id (:run-id call-site) :thread-id (:origin-thread-id call-site)}
        p (promise)
        listeners (with-state
                    (fn [st]
                      (swap! st assoc-in [:pending-approvals id]
                             {:public public-approval :promise p :app-key effective-app-key
                              :mutating? (boolean mutating?) :deadline-ms deadline-ms})
                      (vals (:approval-listeners @st))))
        cancel-or-expire!
        (fn [decision-kw wire-str reason]
          (let [[old _] (safe-with-state
                          (fn [st]
                            (swap-vals! st (fn [s]
                                             (if (contains? (:pending-approvals s) id)
                                               (update s :pending-approvals dissoc id)
                                               s)))))]
            (when (contains? (:pending-approvals old) id)
              (deliver p {:decision decision-kw :reason reason})
              (publish-event! (:context call-site) (:store call-site)
                              {:scope "computer_use"
                               :thread-id (:origin-thread-id call-site)
                               :run-id (:run-id call-site)
                               :type "computer_use.approval.resolved"
                               :payload {:id id :decision wire-str :resolved-at (now-str)}}))))]
    (publish-event! (:context call-site) (:store call-site)
                    {:scope "computer_use"
                     :thread-id (:origin-thread-id call-site)
                     :run-id (:run-id call-site)
                     :type "computer_use.approval.requested"
                     :payload {:approval public-approval}})
    (safe-with-state
      (fn [st]
        (doseq [listener listeners]
          (submit-tracked-listener! st listener public-approval))))
    (loop []
      (let [res (deref p 20 ::waiting)]
        (cond
          (not= res ::waiting)
          (case (:decision res)
            (:approve-once :approve-app-session)
            {:approved? true :decision (or (:wire res) (name (:decision res)))}
            {:approved? false
             :decision (or (:wire res) (name (:decision res)))
             :killed? (= :killed (:decision res))
             :timed-out? (= :timeout (:decision res))
             :reason (or (:reason res) "User denied the computer-use action.")})

          (and stopped? (stopped?))
          (do (cancel-or-expire! :cancelled "cancelled" "The turn was stopped.")
              {:approved? false :cancelled? true :reason "The turn was stopped while awaiting approval."})

          (>= (now-ms) deadline-ms)
          (do (cancel-or-expire! :timeout "timeout" "Approval request timed out.")
              {:approved? false :timed-out? true
               :reason (str "Computer-use approval request timed out after " timeout-ms "ms.")})

          :else (recur))))))

;; ---- Bounded metadata caches (windows, snapshots, frames) & CU run tracking ----

(defn- put-lru [state cache-k order-k max-size id value]
  (let [order (conj (vec (remove #{id} (get state order-k))) id)
        overflow (- (count order) max-size)
        evicted (when (pos? overflow) (subvec order 0 overflow))
        order' (if (pos? overflow) (subvec order overflow) order)
        cache' (apply dissoc (assoc (or (get state cache-k) {}) id value) evicted)]
    (assoc state cache-k cache' order-k order')))

(defn- put-windows [state windows]
  (reduce (fn [acc w]
            (if-let [wid (some-> (:window_id w) str)]
              (let [cleaned (into {} (remove (comp nil? val)) w)
                    merged (merge (get-in acc [:window-cache wid]) cleaned)]
                (put-lru acc :window-cache :window-order max-cached-windows wid merged))
              acc))
          state windows))

(defn- cache-windows! [windows]
  (when (seq windows)
    (safe-with-state
      (fn [st]
        (swap! st (fn [s] (if (map? s) (put-windows s windows) s)))))))

(defn- cache-snapshot! [snap-result expected-epoch]
  (let [sid (:snapshot_id snap-result)
        win (:window snap-result)
        elems (when sid (into {} (keep (fn [e] (when-let [r (:ref e)] [r e]))) (:elements snap-result)))]
    (boolean
      (safe-with-state
        (fn [st]
          (let [[_ after]
                (swap-vals! st (fn [s]
                                 (if (and (map? s)
                                          (or (nil? expected-epoch) (= (:capture-policy-epoch s) expected-epoch)))
                                   (cond-> s
                                     win (put-windows [win])
                                     sid (put-lru :snapshot-cache :snapshot-order max-cached-snapshots sid {:window win :elements elems}))
                                   s)))]
            (or (nil? expected-epoch) (= (:capture-policy-epoch after) expected-epoch))))))))

(defn- cache-frame! [frame-result expected-epoch]
  (let [fid (:frame_id frame-result)
        target (:target frame-result)
        entry (when fid (select-keys frame-result [:frame_id :target :image_width :image_height :parent_frame_id]))]
    (boolean
      (safe-with-state
        (fn [st]
          (let [[_ after]
                (swap-vals! st (fn [s]
                                 (if (and (map? s)
                                          (or (nil? expected-epoch) (= (:capture-policy-epoch s) expected-epoch)))
                                   (cond-> s
                                     (and target (:window_id target)) (put-windows [target])
                                     fid (put-lru :frame-cache :frame-order max-cached-frames fid entry))
                                   s)))]
            (or (nil? expected-epoch) (= (:capture-policy-epoch after) expected-epoch))))))))

(defn- lookup-cached-window [window-id]
  (when (and window-id (not (str/blank? (str window-id))))
    (safe-with-state #(get-in @% [:window-cache (str window-id)]))))

(defn- lookup-cached-ref [ref-str]
  (when (string? ref-str)
    (when-let [[_ sid] (re-matches #"^@(s[A-Za-z0-9_-]+):e[0-9]+$" (str/trim ref-str))]
      (safe-with-state
        (fn [st]
          (when-let [snap (get-in @st [:snapshot-cache sid])]
            {:window (:window snap)
             :element (get-in snap [:elements (str/trim ref-str)])}))))))

(defn- lookup-cached-frame [frame-id]
  (when (and frame-id (not (str/blank? (str frame-id))))
    (safe-with-state #(get-in @% [:frame-cache (str frame-id)]))))

(defn- put-cu-run [state rid entry live-ids]
  (let [order (conj (vec (remove #{rid} (get state :cu-run-order))) rid)
        cache (assoc (or (get state :cu-runs) {}) rid entry)]
    (if (<= (count order) max-tracked-cu-runs)
      (assoc state :cu-runs cache :cu-run-order order)
      (let [active-keys (into (set (keys (:active-cu-runs state))) live-ids)
            [keep-order evicted]
            (loop [rem order, kept [], dropped []]
              (if (or (empty? rem) (<= (+ (count kept) (count rem)) max-tracked-cu-runs))
                [(into kept rem) dropped]
                (let [id (first rem)]
                  (if (contains? active-keys id)
                    (recur (subvec rem 1) (conj kept id) dropped)
                    (recur (subvec rem 1) kept (conj dropped id))))))]
        (assoc state :cu-runs (apply dissoc cache evicted) :cu-run-order keep-order)))))

(defn- with-tracked-cu-run [call-site f]
  (let [rid (:run-id call-site)
        ctx (:context call-site)
        entry (when rid {:run-id rid :store (:store call-site)
                         :thread-id (:origin-thread-id call-site) :context ctx})]
    (remember-context! ctx (:store call-site))
    (when rid
      (let [runs-api (or (when ctx (optional-entrypoint ctx :harness/runs))
                         (try (lookup :harness/runs) (catch Throwable _ nil)))
            live-ids (when runs-api (try (set (keep :run-id ((:list-active runs-api)))) (catch Throwable _ nil)))]
        (safe-with-state
          (fn [st]
            (swap! st (fn [s]
                        (if (map? s)
                          (-> s
                              (assoc-in [:active-cu-runs rid] entry)
                              (put-cu-run rid entry live-ids))
                          s)))))))
    (try
      (f)
      (finally
        (when rid
          (safe-with-state
            (fn [st]
              (swap! st (fn [s] (if (map? s) (update s :active-cu-runs dissoc rid) s))))))))))

;; ---- Per-app tool bundle (narrow ops boundary to computer-use/tools.clj) ----

(def ^:private tool-bundle
  ((:make-tool-bundle tools-mod)
   policy
   {:effective-policy      effective-policy
    :guard-state           #(guard-state-from-snap (safe-with-state deref))
    :with-tracked-run      with-tracked-cu-run
    :remember-context!     remember-context!
    :call-driver!          call-driver!
    :await-approval!       await-approval!
    :record-permissions!   record-permissions-and-check-recycle!
    :cache-windows!        cache-windows!
    :cache-snapshot!       cache-snapshot!
    :cache-frame!          cache-frame!
    :lookup-window         lookup-cached-window
    :lookup-ref            lookup-cached-ref
    :lookup-frame          lookup-cached-frame
    :check-argument-specs! check-argument-specs!}))

;; ---- :llm/complete! historical CU screenshot pruning decorator ----

(defn- wrap-complete! [complete!]
  (fn [context messages emit!]
    (let [cfg (effective-policy context)
          pruned (if (some :image-url messages)
                   ((:prune-computer-use-images policy)
                    messages (:max-recent-screenshots cfg) read-json write-json)
                   messages)]
      (complete! context pruned emit!))))

;; ---- HTTP routes (:server/routes) ----

(defn- non-blank-str [s]
  (when (and (string? s) (not (str/blank? s))) (str/trim s)))

(defn- cu-routes []
  (let [h (fn [k] (get (lookup :server/helpers) k))
        req-store (fn [req] (try ((h :resolve-store) req) (catch Throwable _ nil)))
        route (fn [method path scope f]
                {:method method :path path :scope scope :route-owner route-owner
                 :handler (fn [req] ((h :json-response) 200 (f req)))})]
    [(route :get  "/v1/computer-use/status" :client #(status-payload (:context %)))
     (route :get  "/v1/computer-use/policy" :client #(policy-payload (:context %)))
     (route :post "/v1/computer-use/policy" :admin
            (fn [{:keys [context] :as req}]
              (let [body ((h :parse-json-body) req)]
                (set-policy! context body {:store (req-store req) :persist? (boolean (:persist body))}))))
     (route :post "/v1/computer-use/permissions/prompt" :admin
            (fn [{:keys [context] :as req}]
              (let [body ((h :parse-json-body) req)]
                (request-permissions! context
                                      (cond-> {:store (req-store req)}
                                        (contains? body :accessibility) (assoc :accessibility (:accessibility body))
                                        (contains? body :screen_recording) (assoc :screen_recording (:screen_recording body)))))))
     (route :get  "/v1/computer-use/approvals" :client (fn [{:keys [context]}] {:approvals (list-approvals context)}))
     (route :post "/v1/computer-use/approvals/:id/decide" :client
            (fn [{:keys [context] :as req}]
              (let [body ((h :parse-json-body) req)]
                (decide-approval! context (get-in req [:path-params :id]) (:decision body) {:store (req-store req)}))))
     (route :post "/v1/computer-use/kill" :client
            (fn [{:keys [context] :as req}]
              (let [body ((h :parse-json-body) req)]
                (engage-kill! context {:reason (or (non-blank-str (:reason body)) "Kill switch activated via API")
                                       :source (or (non-blank-str (:source body)) "api")
                                       :store (req-store req)}))))
     (route :post "/v1/computer-use/reset-kill" :client
            (fn [{:keys [context] :as req}]
              (reset-kill! context {:store (req-store req)})))]))

{:requires #{:settings/get :json/read :json/read-untrusted :json/write :llm/optional-entrypoint :llm/check-argument-specs!}
 :resources {:llm.computer-use/state
             {:adapter :state-cell
              :overlap :exclusive
              :conflict-key [:llm.computer-use/state]
              :config {:init {:session nil
                              :driver-factory nil
                              :capture-policy-epoch 0
                              :session-overrides {}
                              :session-approved-apps #{}
                              :pending-approvals {}
                              :approval-listeners {}
                              :listener-futures {}
                              :cancel-inflight {}
                              :cancel-pool (make-cancel-pool)
                              :active-cu-runs {}
                              :cu-runs {}
                              :cu-run-order []
                              :window-cache {}
                              :window-order []
                              :snapshot-cache {}
                              :snapshot-order []
                              :frame-cache {}
                              :frame-order []
                              :last-permissions nil
                              :perm-seq 0
                              :killed? false
                              :kill-reason nil
                              :kill-source nil
                              :last-activity-ms 0
                              :idle-timer nil
                              :last-context nil
                              :last-store nil
                              :teardown-hooks {}}
                       :close-event :close
                       :close-notify-key :teardown-hooks}}
             :llm.computer-use/scheduler
             {:adapter :scheduler
              :depends-on [:llm.computer-use/state]
              :config {:threads 1 :name-prefix "Cordis computer-use"}}
             ;; Callback executors intentionally do NOT depend on :llm.computer-use/state so
             ;; state teardown ALWAYS runs first on close! (settling pending approvals,
             ;; retiring drivers, and cancelling blocked listeners with 0 quarantined resources).
             :llm.computer-use/notif-executor
             {:adapter :executor
              :config {:threads 1 :name-prefix "Cordis CU notif" :stop-timeout-ms 500}}
             :llm.computer-use/kill-executor
             {:adapter :executor
              :config {:threads 1 :name-prefix "Cordis CU kill" :stop-timeout-ms 500}}
             :llm.computer-use/listener-executor
             {:adapter :executor
              :config {:threads 2 :name-prefix "Cordis CU approval listener" :stop-timeout-ms 500}}}
 :provides {:computer-use/service
            {:status status-payload
             :set-policy! set-policy!
             :request-permissions! request-permissions!
             :list-approvals list-approvals
             :decide-approval! decide-approval!
             :kill! (fn
                      ([context] (engage-kill! context {}))
                      ([context opts] (engage-kill! context (or opts {}))))
             :reset-kill! reset-kill!
             :register-approval-listener! register-approval-listener!}}
 :options {:computer-use/service {:accepts? map? :unmodifiable true}}
 :children [{:requires #{:settings/defaults}
             :extends {:settings/defaults {:merge-defaults (:default-settings policy)}}}
            {:requires #{:chat/extensions}
             :extends {:chat/extensions
                       {:assoc-unique [:computer-use {:tools (:tools tool-bundle)
                                                      :instructions (:instructions tool-bundle)}]}}}
            {:requires #{:llm/complete!}
             :extends {:llm/complete! {:transform wrap-complete!}}}
            {:requires #{:server/routes :server/helpers}
             :extends {:server/routes {:conj (cu-routes)}}}]}
