(ns harness-primitives-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [harness-test :as h])
  (:import [java.io ByteArrayInputStream]
           [java.nio.file Files LinkOption]
           [java.nio.file.attribute BasicFileAttributes PosixFilePermissions]
           [java.util.concurrent CountDownLatch TimeUnit]))

(defn- primitives-app [dir]
  (h/application {:threads/path (str (io/file dir "primitives.sqlite3"))}))

(deftest stateless-thread-views-and-root-visibility
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value] :as app} (primitives-app dir)
            store ((entrypoint-value :threads/store) app)
            threads (entrypoint-value :harness/threads)
            t1 ((:create! threads) app store {:title "Alpha"})
            t2 ((:create! threads) app store {:title "Beta"})
            child ((:create! threads) app store {:title "Child worker" :kind "subagent" :visibility "subagent"})]
        (testing "default listing shows only root threads; include-children? reveals subagent threads"
          (is (= [(:id t2) (:id t1)] (mapv :id ((:list threads) app store))))
          (is (= #{(:id t1) (:id t2) (:id child)}
                 (set (map :id ((:list threads) app store {:include-children? true}))))))
        (testing "independent thread views include explicit head, cursor, and active-run-id"
          (let [v1 ((:view threads) app store (:id t1) {:include-meta? true})
                v2 ((:view threads) app store (:id t2) {:include-meta? true})]
            (is (= (:id t1) (get-in v1 [:thread :id])))
            (is (= (:id t2) (get-in v2 [:thread :id])))
            (is (nil? (:head v1)))
            (is (nat-int? (:cursor v1)))
            (is (nil? (:active-run-id v1)))))))))

(deftest transactional-idempotent-admission-and-stale-head
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value attach!] :as app} (primitives-app dir)
            store ((entrypoint-value :threads/store) app)
            threads (entrypoint-value :harness/threads)
            runs (entrypoint-value :harness/runs)
            events (entrypoint-value :harness/events)
            t ((:create! threads) app store {:title "Idempotent"})
            _ (attach! {:target :llm/complete!
                        :transform (constantly (constantly {:message {:role "assistant" :content "Answer"}}))})
            cursor0 ((:latest-cursor events) app store)
            first-admit ((:admit! runs) app store {:thread-id (:id t)
                                                   :prompt "Hello"
                                                   :expected-head nil
                                                   :has-expected-head? true
                                                   :idempotency-key "req-1"})]
        (is (false? (:duplicate? first-admit)))
        (is (= "queued" (get-in first-admit [:run :status])))
        (let [user-head (get-in first-admit [:thread :head])]
          (is (pos-int? user-head))
          (testing "duplicate admission with same idempotency-key returns original run even with original stale expected-head"
            (let [dup ((:admit! runs) app store {:thread-id (:id t)
                                                 :prompt "Hello"
                                                 :expected-head nil
                                                 :has-expected-head? true
                                                 :idempotency-key "req-1"})]
              (is (true? (:duplicate? dup)))
              (is (= (get-in first-admit [:run :id]) (get-in dup [:run :id])))))
          (testing "reusing idempotency-key with different input fails with :idempotency-conflict"
            (let [err (try ((:admit! runs) app store {:thread-id (:id t)
                                                      :prompt "Different prompt"
                                                      :expected-head nil
                                                      :has-expected-head? true
                                                      :idempotency-key "req-1"})
                           (catch clojure.lang.ExceptionInfo e (ex-data e)))]
              (is (= :idempotency-conflict (:reason err)))))
          (testing "competing run on active thread fails with :thread-busy"
            (let [err (try ((:admit! runs) app store {:thread-id (:id t)
                                                      :prompt "Second"
                                                      :expected-head user-head
                                                      :has-expected-head? true
                                                      :idempotency-key "req-2"})
                           (catch clojure.lang.ExceptionInfo e (ex-data e)))]
              (is (= :thread-busy (:reason err)))))
          (testing "executing run completes and advances head & durable event cursor"
            (let [{:keys [run thread]} ((:execute-run! runs) app store (:run first-admit) (:thread first-admit) {})
                  recorded ((:since events) app store cursor0 {:thread-id (:id t)})]
              (is (= "completed" (:status run)))
              (is (> (:head thread) user-head))
              (is (some #(= "run.queued" (:type %)) recorded))
              (is (some #(= "run.running" (:type %)) recorded))
              (is (some #(= "run.completed" (:type %)) recorded))
              (testing "stale expected-head is rejected after completion"
                (let [err (try ((:admit! runs) app store {:thread-id (:id t)
                                                          :prompt "Stale"
                                                          :expected-head user-head
                                                          :has-expected-head? true
                                                          :idempotency-key "req-3"})
                               (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                  (is (= :thread-advanced (:reason err))))))))))))

(deftest reconcile-marks-only-foreign-unfinished-runs-and-preserves-v3-schema
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value] :as app} (primitives-app dir)
            store ((entrypoint-value :threads/store) app)
            sql (entrypoint-value :threads/sql)
            threads (entrypoint-value :harness/threads)
            runs (entrypoint-value :harness/runs)
            t1 ((:create! threads) app store {:title "Dead owner"})
            t2 ((:create! threads) app store {:title "Live owner"})
            live-admit ((:admit! runs) app store {:thread-id (:id t2) :prompt "Stay alive"})]
        (testing "PRAGMA user_version remains 3 with additive tables"
          (let [uv (sql store false (fn [{:keys [query]}] (:user_version (first (query "PRAGMA user_version")))))
                tables (set (map :name (sql store false (fn [{:keys [query]}]
                                                          (query "SELECT name FROM sqlite_master WHERE type='table'")))))]
            (is (= 3 uv))
            (is (every? tables ["threads" "messages" "workspace_files" "message_attachments" "runs" "events" "subagent_invocations"]))
            (is (not (contains? tables "documents")))
            (is (not (contains? tables "staged_uploads")))))
        (testing "reconcile! marks dead-owner runs failed without touching live-owner runs"
          (sql store true
               (fn [{:keys [execute!]}]
                 (execute! "INSERT INTO runs(id, thread_id, kind, status, owner_id, fencing_token, created_at, updated_at)
                            VALUES ('dead-run-1', ?, 'turn', 'running', 'dead-owner-xyz', 1, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z')"
                           (:id t1))))
          (is (= 1 ((:reconcile! runs) app store)))
          (is (= "failed" (:status ((:get runs) app store "dead-run-1"))))
          (is (= "owner-exited" (get-in ((:get runs) app store "dead-run-1") [:error :reason])))
          (is (= "queued" (:status ((:get runs) app store (get-in live-admit [:run :id]))))))))))

(deftest pinned-execution-plan-resists-mid-turn-provider-reload
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value attach!] :as app} (primitives-app dir)
            store ((entrypoint-value :threads/store) app)
            threads (entrypoint-value :harness/threads)
            runs (entrypoint-value :harness/runs)
            t ((:create! threads) app store {:title "Pinned"})
            providers-seen (atom [])
            swap-handle (atom nil)]
        (attach! {:target :chat/extensions
                  :extends {:chat/extensions
                            {:assoc-unique
                             [:pin-test
                              {:tools (fn [_]
                                        {"mutate-provider"
                                         {:description "Mutate provider mid-turn"
                                          :invoke! (fn [_ _]
                                                     (reset! swap-handle
                                                             (attach! {:target :llm/provider
                                                                       :transform (constantly
                                                                                    {:models (constantly [])
                                                                                     :model (constantly "v2")
                                                                                     :set-model! (constantly nil)
                                                                                     :complete! (fn [_ _ _]
                                                                                                  (swap! providers-seen conj :v2)
                                                                                                  {:message {:role "assistant" :content "v2"}})})}))
                                                     {:status "succeeded" :stdout "ok"})}})}]}}} )
        (attach! {:target :llm/provider
                  :transform (constantly
                               {:models (constantly [])
                                :model (constantly "v1")
                                :set-model! (constantly nil)
                                :complete! (fn [_ messages _]
                                             (swap! providers-seen conj :v1)
                                             (if (= 1 (count messages))
                                               {:message {:role "assistant" :content ""
                                                          :tool_calls [{:id "call-pin" :type "function"
                                                                        :function {:name "mutate-provider" :arguments "{\"argv\":[]}"}}]}}
                                               {:message {:role "assistant" :content "done-v1"}}))})})
        (let [{:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Go"})
              res ((:execute-run! runs) app store run thread {})]
          (is (= "completed" (get-in res [:run :status])))
          (is (= [:v1 :v1] @providers-seen)
              "Mid-turn provider replacement must not split a single attempt across two providers"))))))

(deftest one-active-run-unique-index-explicit-auth-and-allowlisted-tool-context
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (primitives-app dir)
            {other-ep :entrypoint-value :as other} (primitives-app dir)
            store ((ep :threads/store) app)
            sql (ep :threads/sql)
            runs (ep :harness/runs)
            t ((:create! (ep :harness/threads)) app store "Busy")
            {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Hello"})]
        (is (zero? ((:reconcile! (other-ep :harness/runs)) other store)))
        (testing "SQLite partial unique index idx_runs_one_active_per_thread enforces single active run at DB level"
          (is (thrown? java.sql.SQLException
                       (sql store true
                            (fn [{:keys [execute!]}]
                              (execute! "INSERT INTO runs(id, thread_id, kind, status, owner_id, created_at, updated_at)
                                         VALUES ('raw-dup-run', ?, 'turn', 'queued', 'other-owner', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z')"
                                        (:id t)))))))
        (testing "explicit :auth option reaches tools inside allowlisted tool-context without host/admin leakage"
          (let [observed (atom nil)]
            (attach! {:target :chat/extensions
                      :extends {:chat/extensions
                                {:assoc-unique
                                 [:auth-probe
                                  {:tools (fn [_]
                                            {"probe"
                                             {:description "Probe tool-context"
                                              :invoke-with-context!
                                              (fn [{:keys [context]} _ _]
                                                (let [blocked-server?
                                                      (try ((:entrypoint-value context) :server/request) false
                                                           (catch clojure.lang.ExceptionInfo e (= :forbidden (:reason (ex-data e)))))
                                                      blocked-sandbox?
                                                      (try ((:entrypoint-value context) :sandbox/spawn) false
                                                           (catch clojure.lang.ExceptionInfo e (= :forbidden (:reason (ex-data e)))))]
                                                  (reset! observed {:auth (:auth context)
                                                                    :caller (:run/caller context)
                                                                    :has-host-admin? (contains? context :host/admin)
                                                                    :has-register? (contains? context :register-plugin!)
                                                                    :blocked-server? blocked-server?
                                                                    :blocked-sandbox? blocked-sandbox?}))
                                                {:status "succeeded" :stdout "ok"})}})}]}}})
            (let [calls (atom 0)]
              (attach! {:target :llm/complete!
                        :transform (constantly
                                     (fn [_ _ _]
                                       (if (= 1 (swap! calls inc))
                                         {:message {:role "assistant" :content ""
                                                    :tool_calls [{:id "tc-probe" :type "function"
                                                                  :function {:name "probe" :arguments "{\"argv\":[]}"}}]}}
                                         {:message {:role "assistant" :content "Done"}})))}))
            (let [ctx-with-admin (assoc app :host/admin {:secret true})
                  res ((:execute-run! runs) ctx-with-admin store run thread
                       {:auth {:scope :admin :principal "alice"}})]
              (is (= "completed" (get-in res [:run :status])))
              (is (= {:auth {:scope :admin :principal "alice"}
                      :caller :llm
                      :has-host-admin? false
                      :has-register? false
                      :blocked-server? true
                      :blocked-sandbox? true}
                     @observed)))))))))

(deftest local-cancel-and-deadline-interrupt-running-provider
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (primitives-app dir)
            started (promise) stopped (promise)
            _ ((:attach! app) {:target :llm/complete!
                               :transform (constantly
                                           (fn [ctx _ _]
                                             ((:chat/with-cancel ctx) #(deliver stopped true)
                                              #(do (deliver started true) (deref stopped 5000 nil)))
                                             {:message {:role "assistant" :content "done"}}))})
            store ((ep :threads/store) app)
            thread ((ep :threads/new!) store "Interrupt")
            runs (ep :harness/runs)
            admission ((:admit! runs) app store {:thread-id (:id thread) :prompt "Start"})
            work (future (try ((:execute-run! runs) app store (:run admission) (:thread admission) {})
                              (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))]
        (is (= true (deref started 3000 nil)))
        ((:cancel! runs) app store (get-in admission [:run :id]))
        (is (= true (deref stopped 3000 nil)))
        (is (= :stopped (deref work 3000 nil)))
        (is (= "stopped" (:status ((:get runs) app store (get-in admission [:run :id]))))))
      (testing "deadline-at stops an active run without cancel-scheduler"
        (let [{ep :entrypoint-value :as app} (primitives-app dir)
              stopped (promise)
              _ ((:attach! app) {:target :llm/complete!
                                 :transform (constantly
                                             (fn [ctx _ _]
                                               ((:chat/with-cancel ctx) #(deliver stopped true)
                                                #(deref stopped 5000 nil))
                                               {:message {:role "assistant" :content "done"}}))})
              store ((ep :threads/store) app)
              thread ((ep :threads/new!) store "Deadline")
              runs (ep :harness/runs)
              admission ((:admit! runs) app store {:thread-id (:id thread) :prompt "Timeout"})
              reason (try
                       ((:execute-run! runs) app store (:run admission) (:thread admission)
                        {:deadline-at (+ (System/currentTimeMillis) 100)})
                       nil
                       (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))]
          (is (= true (deref stopped 3000 nil)))
          (is (= :stopped reason))
          (is (= "stopped" (:status ((:get runs) app store (get-in admission [:run :id]))))))))))

(defn- attachments-app
  ([dir] (attachments-app dir {}))
  ([dir extra-settings]
   (let [{:keys [register-plugin!] :as app}
         (h/application (merge {:threads/path (str (io/file dir "attachments.sqlite3"))} extra-settings))]
     (register-plugin! "cordis/plugins/llm/attachments")
     (register-plugin! "cordis/plugins/llm/server")
     app)))

(deftest sqlite-wal-mode-savepoints-reentrant-writes-and-fork-head
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (primitives-app dir)
            store ((ep :threads/store) app)
            sql (ep :threads/sql)
            new-thread! (ep :threads/new!)
            append! (ep :threads/append!)
            append-batch! (ep :threads/append-batch!)
            fork! (ep :threads/fork!)
            open-thread (ep :threads/open)
            history (ep :threads/history)]
        (testing "file-backed open-store enables WAL journal_mode and NORMAL synchronous"
          (let [mode (sql store false (fn [{:keys [query]}] (:journal_mode (first (query "PRAGMA journal_mode")))))
                sync-level (sql store false (fn [{:keys [query]}] (:synchronous (first (query "PRAGMA synchronous")))))]
            (is (= "wal" (some-> mode str/lower-case)))
            (is (= 1 sync-level))))
        (testing "nested sql-tx uses SAVEPOINT so inner failures roll back cleanly while outer commits"
          (let [log (atom [])]
            (sql store true
                 (fn [{:keys [execute! after-commit!]}]
                   (execute! "INSERT INTO threads(title, head, kind, visibility) VALUES ('Outer kept', NULL, 'root', 'normal')")
                   (after-commit! #(swap! log conj :outer-commit))
                   (is (thrown-with-msg? Exception #"inner-fail"
                         (sql store true
                              (fn [{inner-exec :execute! inner-commit :after-commit!}]
                                (inner-exec "INSERT INTO threads(title, head, kind, visibility) VALUES ('Inner rolled back', NULL, 'root', 'normal')")
                                (inner-commit #(swap! log conj :inner-commit))
                                (throw (Exception. "inner-fail"))))))
                   ;; Outer commit has not run yet; inner after-commit was discarded on savepoint rollback.
                   (is (empty? @log))))
            (is (= [:outer-commit] @log))
            (let [titles (set (map :title ((ep :threads/list) store)))]
              (is (contains? titles "Outer kept"))
              (is (not (contains? titles "Inner rolled back"))))))
        (testing "inner savepoint hooks merge into outer tx and are discarded if outer tx fails"
          (let [log (atom [])]
            (is (thrown-with-msg? Exception #"outer-fail"
                  (sql store true
                       (fn [{:keys [execute! after-commit!]}]
                         (execute! "INSERT INTO threads(title, head, kind, visibility) VALUES ('Outer aborted', NULL, 'root', 'normal')")
                         (after-commit! #(swap! log conj :outer-commit))
                         (sql store true
                              (fn [{inner-exec :execute! inner-commit :after-commit!}]
                                (inner-exec "INSERT INTO threads(title, head, kind, visibility) VALUES ('Inner aborted', NULL, 'root', 'normal')")
                                (inner-commit #(swap! log conj :inner-commit))))
                         ;; Inner commit hook must NOT fire before outer COMMIT.
                         (is (empty? @log))
                         (throw (Exception. "outer-fail"))))))
            (is (empty? @log))
            (let [titles (set (map :title ((ep :threads/list) store)))]
              (is (not (contains? titles "Outer aborted")))
              (is (not (contains? titles "Inner aborted"))))))
        (testing "new-thread!, append-batch!, and fork! reuse current-write inside sql-tx without deadlocking"
          (let [t0 (System/nanoTime)
                forked (sql store true
                            (fn [_]
                              (let [t (new-thread! store "Inside TX")
                                    t (append-batch! store t [{:message {:role "user" :content "Hi"}}
                                                              {:message {:role "assistant" :content "Hello"}}])]
                                (fork! store t 1 "Fork inside TX"))))
                elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
            (is (< elapsed-ms 3000) "Nested writes must not hit SQLite's 5s busy timeout")
            (is (= "Fork inside TX" (:title (open-thread store (:id forked)))))
            (is (= 2 (count (history store forked))))))
        (testing "fork! re-reads and validates threads.head inside the write tx instead of trusting caller head"
          (let [t1 (new-thread! store "Target")
                t1-turn1 (append-batch! store t1 [{:message {:role "user" :content "Q1"}}
                                                  {:message {:role "assistant" :content "A1"}}])
                t1-turn2 (append-batch! store t1-turn1 [{:message {:role "user" :content "Q2"}}
                                                        {:message {:role "assistant" :content "A2"}}])
                empty-t (new-thread! store "Empty")]
            ;; Stale caller head (from turn 1) still sees turn 2 by re-reading DB head.
            (let [f (fork! store t1-turn1 2 "From stale snapshot")]
              (is (= (:head t1-turn2) (:head f))))
            ;; Forged cross-thread head must be ignored: empty-t has no completed turn.
            (is (thrown-with-msg? Exception #"No completed turn"
                  (fork! store {:id (:id empty-t) :head (:head t1-turn1)} 1 "Forged head")))
            ;; Non-existent thread ID must fail with :not-found even at turn 0.
            (let [err (try (fork! store {:id 999999 :head nil} 0 "Missing")
                           (catch clojure.lang.ExceptionInfo e (ex-data e)))]
              (is (= :not-found (:reason err))))))))))

(deftest attachments-workspace-root-context-isolation-and-symlink-rejection
  (h/with-temp-dir
    (fn [dir]
      (let [default-dir (io/file dir "default-store")
            custom-dir (io/file dir "custom-store")
            _ (.mkdirs default-dir)
            _ (.mkdirs custom-dir)
            {ep :entrypoint-value :as app} (attachments-app default-dir)
            custom-path (str (io/file custom-dir "custom.sqlite3"))
            custom-ctx (assoc app :threads/path custom-path)
            custom-store ((ep :threads/store) custom-ctx)
            {:keys [upload! open-content workspace-root]} (ep :harness/attachments)]
        (testing "context :threads/path override isolates fallback workspace root from settings :threads/path"
          (let [doc (upload! custom-ctx custom-store {:name "ctx.txt" :bytes (.getBytes "custom" "UTF-8")})
                expected-root (.getCanonicalPath (io/file custom-dir "workspace"))
                opened (open-content custom-ctx custom-store {:uuid (:uuid doc)})]
            (is (= expected-root (.getCanonicalPath (.toFile (workspace-root custom-ctx)))))
            (is (not (.exists (io/file default-dir "workspace"))))
            (is (str/starts-with? (:abs-path opened) expected-root))
            (is (= "custom" (slurp (:file opened) :encoding "UTF-8")))))
        (testing "system directory and symlink workspace roots are rejected fail-closed"
          (let [sys-ctx (assoc app :workspace/root (System/getProperty "user.home"))
                err (try (workspace-root sys-ctx)
                         nil
                         (catch clojure.lang.ExceptionInfo e (ex-data e)))]
            (is (= :invalid-workspace (:reason err))))
          (when (contains? (.supportedFileAttributeViews (.getFileSystem (.toPath dir))) "posix")
            (let [real-target (io/file dir "real-ws-target")
                  link-ws (.toPath (io/file dir "symlink-ws"))]
              (.mkdirs real-target)
              (Files/createSymbolicLink link-ws (.toPath real-target) (make-array java.nio.file.attribute.FileAttribute 0))
              (let [sym-ctx (assoc app :workspace/root (str link-ws))
                    err (try (workspace-root sym-ctx)
                             nil
                             (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                (is (= :invalid-workspace (:reason err)))))))))))

(deftest attachments-direct-upload-size-limit-and-nofollow-containment
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (attachments-app dir {:attachments/max-bytes 900})
            store ((ep :threads/store) app)
            {:keys [upload! open-content workspace-root]} (ep :harness/attachments)
            ws-dir (.toFile (workspace-root app))]
        (testing "max-bytes is enforced for both :bytes and :input-stream without leaving .tmp-* files"
          (let [err1 (try (upload! app store {:name "huge.bin" :bytes (byte-array 950)})
                          nil (catch clojure.lang.ExceptionInfo e (ex-data e)))
                err2 (try (upload! app store {:name "huge-stream.bin" :input-stream (ByteArrayInputStream. (byte-array 950))})
                          nil (catch clojure.lang.ExceptionInfo e (ex-data e)))]
            (is (= :payload-too-large (:reason err1)))
            (is (= :payload-too-large (:reason err2)))
            (is (empty? (filter #(str/starts-with? (.getName %) ".tmp-") (.listFiles ws-dir))))))
        (testing "replacing an indexed workspace file with a symlink is rejected on open-content"
          (when (contains? (.supportedFileAttributeViews (.getFileSystem (.toPath dir))) "posix")
            (let [secret (io/file dir "secret.txt")
                  _ (spit secret "TOP-SECRET")
                  doc (upload! app store {:name "swap.txt" :bytes (.getBytes "benign" "UTF-8")})
                  target-path (.toPath (io/file ws-dir (:path doc)))]
              (Files/delete target-path)
              (Files/createSymbolicLink target-path (.toPath secret) (make-array java.nio.file.attribute.FileAttribute 0))
              (let [err (try (open-content app store {:uuid (:uuid doc)})
                             nil (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                (is (= :forbidden (:reason err)))))))))))

(deftest events-publish-defers-fanout-until-commit-and-transcript-guards-corrupt-tool-json
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (attachments-app dir)
            store ((ep :threads/store) app)
            sql (ep :threads/sql)
            events (ep :harness/events)
            threads (ep :harness/threads)
            received (atom [])
            unsub ((:subscribe events) {:store store :scope "thread" :on-event #(swap! received conj %)})]
        (try
          (testing "events/publish! inside sql-tx defers fanout! until outer COMMIT"
            (sql store true
                 (fn [_]
                   ((:publish! events) app store {:scope "thread" :type "test.committed" :payload {:v 1}})
                   ;; Must not fan out before the transaction commits!
                   (is (empty? @received))))
            (is (= ["test.committed"] (mapv :type @received))))
          (testing "events/publish! inside rolled-back tx or rolled-back savepoint never fans out"
            (reset! received [])
            (is (thrown-with-msg? Exception #"abort-outer"
                  (sql store true
                       (fn [_]
                         ((:publish! events) app store {:scope "thread" :type "test.outer-rolled-back"})
                         (throw (Exception. "abort-outer"))))))
            (is (empty? @received))
            (sql store true
                 (fn [_]
                   (is (thrown-with-msg? Exception #"abort-inner"
                         (sql store true
                              (fn [_]
                                ((:publish! events) app store {:scope "thread" :type "test.inner-rolled-back"})
                                (throw (Exception. "abort-inner"))))))
                   ((:publish! events) app store {:scope "thread" :type "test.outer-survived"})))
            (is (= ["test.outer-survived"] (mapv :type @received)))
            (let [persisted (set (map :type ((:since events) app store 0 {:scope "thread"})))]
              (is (contains? persisted "test.committed"))
              (is (contains? persisted "test.outer-survived"))
              (is (not (contains? persisted "test.outer-rolled-back")))
              (is (not (contains? persisted "test.inner-rolled-back")))))
          (finally (unsub)))
        (testing "threads/transcript guards corrupt tool JSON so GET /v1/threads/:id degrades to unconfirmed instead of 500"
          (let [t ((ep :threads/new!) store "Corrupt tool")
                _ ((ep :threads/append-batch!) store t
                   [{:message {:role "user" :content "Run tool"}}
                    {:message {:role "assistant" :content ""
                               :tool_calls [{:id "call-1" :type "function" :function {:name "demo" :arguments "{}"}}
                                            {:id "call-2" :type "function" :function {:name "demo" :arguments "{}"}}]}}
                    {:message {:role "tool" :tool_call_id "call-1" :content "{not-valid-json"}}
                    {:message {:role "tool" :tool_call_id "call-2" :content ""}}])
                view ((:view threads) app store (:id t) {:include-meta? true})
                tool-rows (filterv #(= "tool" (:role %)) (:messages view))
                resp ((ep :server/request) app {:method :get :uri (str "/v1/threads/" (:id t))})]
            (is (= 2 (count tool-rows)))
            (is (every? #(= "unconfirmed" (:status %)) tool-rows))
            (is (= 200 (:status resp)))
            (is (= ["unconfirmed" "unconfirmed"]
                   (mapv :status (filter #(= "tool" (:role %)) (get-in resp [:json :messages])))))))))))

(deftest round2-concurrent-streaming-uploads-and-sqlite-after-commit-isolation
  (h/with-temp-dir
    (fn [dir]
      (testing "R2-P2: concurrent streaming uploads disambiguate cleanly and leave zero temp files"
        (let [sdir (io/file dir "stream-peak")
              _ (.mkdirs sdir)
              {ep :entrypoint-value :as app} (attachments-app sdir {:attachments/max-bytes 10000})
              store ((ep :threads/store) app)
              att (ep :harness/attachments)
              ws-dir (.toFile ((:workspace-root att) app))
              n-streams 4
              all-ready (CountDownLatch. n-streams)
              go (CountDownLatch. 1)
              make-stream (fn [b]
                            (let [sent (atom false)
                                  payload (byte-array 4096 (byte b))]
                              (proxy [java.io.InputStream] []
                                (read
                                  ([] -1)
                                  ([buf]
                                   (if @sent
                                     -1
                                     (do
                                       (.countDown all-ready)
                                       (.await go 5 TimeUnit/SECONDS)
                                       (reset! sent true)
                                       (System/arraycopy payload 0 buf 0 (alength payload))
                                       (alength payload))))))))
              futs (mapv (fn [i]
                           (future
                             ((:upload! att) app store {:name "shared.bin"
                                                        :input-stream (make-stream (+ 65 i))})))
                         (range n-streams))]
          (is (.await all-ready 5 TimeUnit/SECONDS))
          (.countDown go)
          (let [results (mapv #(deref % 5000 :timeout) futs)]
            (is (= n-streams (count (distinct (map :path results)))))
            (is (every? #(= 4096 (:byte-size %)) results))
            (is (empty? (filter #(str/starts-with? (.getName %) ".tmp-") (.listFiles ws-dir)))))))

      (testing "R2-P3: sqlite after-commit! hooks are isolated per hook so one throwing hook cannot skip others or throw post-commit"
        (let [db-dir (io/file dir "after-commit")
              _ (.mkdirs db-dir)
              {ep :entrypoint-value :as app} (primitives-app db-dir)
              store ((ep :threads/store) app)
              sql (ep :threads/sql)
              ran (atom [])
              res (sql store true
                       (fn [{:keys [execute! after-commit!]}]
                         (execute! "INSERT INTO threads(title, head, kind, visibility) VALUES ('Committed ok', NULL, 'root', 'normal')")
                         (after-commit! #(swap! ran conj :first))
                         (after-commit! #(throw (RuntimeException. "hook boom")))
                         (after-commit! #(throw (AssertionError. "hook assertion")))
                         (after-commit! #(swap! ran conj :fourth))
                         :committed))]
          (is (= :committed res) "sql-tx must return committed result even if an after-commit! hook throws")
          (is (= [:first :fourth] @ran) "Subsequent after-commit! hooks must still run after an earlier hook throws")
          (is (some #(= "Committed ok" (:title %)) ((ep :threads/list) store))))))))

(deftest failed-worker-submit-after-durable-admission-is-fenced
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [close! resource-value] :as app} (primitives-app dir)
            store ((ep :threads/store) app)
            threads (ep :harness/threads)
            runs (ep :harness/runs)
            t ((:create! threads) app store {:title "Submit fence"})
            {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Will fail to submit"})
            finished (atom nil)]
        (try
          (is (= "queued" (:status ((:get runs) app store (:id run)))))
          ;; Shut down the executor pool directly so :submit-leased! rejects submission
          ;; after durable admission, exercising the fenced terminal failure transition.
          (.shutdownNow ^java.util.concurrent.ExecutorService (:executor (resource-value :llm.runs/executor)))
          (is (thrown? java.util.concurrent.RejectedExecutionException
                       ((:start-async! runs) app store run thread
                        {:on-finish! #(reset! finished %)})))
          (let [persisted ((:get runs) app store (:id run))]
            (is (= "failed" (:status persisted)) "Admitted run must be fenced to failed when worker submission fails")
            (is (= "submit-failed" (get-in persisted [:error :reason])))
            (is (= "failed" (:status @finished)))
            ;; Thread is no longer blocked by a wedged 'queued' run; retry admission succeeds!
            (let [next-admit ((:admit! runs) app store {:thread-id (:id t) :retry? true})]
              (is (= "queued" (get-in next-admit [:run :status])))))
          (finally
            (close!))))))

  (h/with-temp-dir
    (fn [dir]
      (testing "runs.clj gracefully handles missing :documents/with-import! when a tool returns :attachment-paths"
        (let [{ep :entrypoint-value :keys [attach! close!] :as app} (primitives-app dir)
              store ((ep :threads/store) app)
              threads (ep :harness/threads)
              runs (ep :harness/runs)
              seen-tool-msg (atom nil)
              step (atom 0)
              tmp-file (io/file dir "out.txt")
              _ (spit tmp-file "hello")
              _ (attach! {:target :chat/extensions
                          :extends {:chat/extensions
                                    {:assoc-unique
                                     [:att-tool
                                      {:tools (fn [_]
                                                {"emit_file"
                                                 {:description "Returns an attachment path"
                                                  :arguments []
                                                  :invoke! (fn [_ _]
                                                             {:status "succeeded" :stdout "created" :stderr ""
                                                              :attachment-paths [tmp-file]})}})}]}}})
              _ (attach! {:target :llm/complete!
                          :transform (constantly
                                       (fn [_ messages _]
                                         (if (= 1 (swap! step inc))
                                           {:message {:role "assistant" :content ""
                                                      :tool_calls [{:id "tc-att" :type "function"
                                                                    :function {:name "emit_file" :arguments "{}"}}]}}
                                           (do (reset! seen-tool-msg (peek messages))
                                               {:message {:role "assistant" :content "Handled missing import"}}))))})
              t ((:create! threads) app store {:title "No documents plugin"})
              {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Emit file"})
              res ((:execute-run! runs) app store run thread {})]
          (is (= "completed" (get-in res [:run :status])))
          (is (str/includes? (:content @seen-tool-msg) "Document import is unavailable"))
          (close!)))))

  (h/with-temp-dir
    (fn [dir]
      (testing "admit! checks idempotency BEFORE calling :resolve-attachments!"
        (let [{ep :entrypoint-value :keys [close!] :as app} (primitives-app dir)
              store ((ep :threads/store) app)
              threads (ep :harness/threads)
              runs (ep :harness/runs)
              t ((:create! threads) app store {:title "Deferred resolve"})
              resolve-calls (atom 0)
              resolver (fn []
                         (swap! resolve-calls inc)
                         [{:uuid "11111111-1111-1111-1111-111111111111"
                           :name "note.txt"
                           :path "note.txt"}])
              first-admit ((:admit! runs) app store {:thread-id (:id t)
                                                     :prompt "Hi"
                                                     :idempotency-key "defer-1"
                                                     :attachment-refs ["note.txt"]
                                                     :resolve-attachments! resolver})
              dup-admit ((:admit! runs) app store {:thread-id (:id t)
                                                   :prompt "Hi"
                                                   :idempotency-key "defer-1"
                                                   :attachment-refs ["note.txt"]
                                                   :resolve-attachments! (fn []
                                                                           (swap! resolve-calls inc)
                                                                           (throw (ex-info "Should not resolve on duplicate" {:reason :not-found})))})]
          (try
            (is (false? (:duplicate? first-admit)))
            (is (true? (:duplicate? dup-admit)))
            (is (= (get-in first-admit [:run :id]) (get-in dup-admit [:run :id])))
            (is (= 1 @resolve-calls))
            (finally
              (close!))))))))

(deftest commit-aware-events-cross-owner-cancel-and-json-depth
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach! close!] :as app} (primitives-app dir)
            store ((ep :threads/store) app)
            sql (ep :threads/sql)
            events (ep :harness/events)
            threads (ep :harness/threads)
            runs (ep :harness/runs)]
        (try
          (testing ":record-and-publish-in-tx! discards rolled-back savepoint events and delivers after outer commit"
            (let [seen (atom [])
                  unsub! ((:subscribe events) {:store store :scope "test" :on-event #(swap! seen conj (:type %))})]
              (try
                (sql store true
                     (fn [tx]
                       ((:record-and-publish-in-tx! events) app tx {:scope "test" :type "outer.ok" :payload {}})
                       (is (thrown-with-msg? Exception #"boom"
                             (sql store true
                                  (fn [inner-tx]
                                    ((:record-and-publish-in-tx! events) app inner-tx {:scope "test" :type "inner.rolled-back" :payload {}})
                                    (throw (Exception. "boom"))))))
                       (is (empty? @seen) "Live fanout must not fire before outermost commit")))
                (is (= ["outer.ok"] @seen))
                (finally (unsub!)))))

          (testing "savepoint rollback hook sees restored parent tx so nested writes retain :after-commit! hooks"
            (let [hook-ran? (atom false)]
              (sql store true
                   (fn [_outer-tx]
                     (is (thrown-with-msg? Exception #"sp-rb"
                           (sql store true
                                (fn [{:keys [after-rollback!]}]
                                  (after-rollback!
                                    (fn []
                                      (sql store true
                                           (fn [{:keys [after-commit!]}]
                                             (after-commit! #(reset! hook-ran? true))))))
                                  (throw (Exception. "sp-rb"))))))
                     (is (false? @hook-ran?) "Nested rollback-hook :after-commit! must wait for outer commit")))
              (is (true? @hook-ran?) "Nested rollback-hook :after-commit! must run when outer tx commits")))

          (testing ":record-and-publish-in-tx! rejects read transactions before inserting or notifying"
            (let [seen (atom [])
                  unsub! ((:subscribe events) {:store store :scope "read-tx-test" :on-event #(swap! seen conj (:type %))})]
              (try
                (let [err (try
                            (sql store false
                                 (fn [read-tx]
                                   ((:record-and-publish-in-tx! events) app read-tx
                                    {:scope "read-tx-test" :type "must.fail" :payload {}})))
                            nil
                            (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                  (is (= :invalid-transaction (:reason err)))
                  (is (empty? @seen))
                  (is (empty? ((:since events) app store 0 {:scope "read-tx-test"}))))
                (finally (unsub!)))))

          (testing "cancel-run! inside a rolled-back savepoint does not stop live control"
            (let [started (CountDownLatch. 1)
                  release (CountDownLatch. 1)
                  stopped-called? (atom false)
                  _ (attach! {:target :llm/complete!
                              :transform (constantly
                                           (fn [ctx _ _]
                                             (let [with-cancel (:chat/with-cancel ctx)]
                                               (with-cancel #(reset! stopped-called? true)
                                                 (fn []
                                                   (.countDown started)
                                                   (.await release 5 TimeUnit/SECONDS)
                                                   {:message {:role "assistant" :content "Done"}})))))})
                  t ((:create! threads) app store {:title "Rollback cancel"})
                  {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Run"})
                  fut (future ((:execute-run! runs) app store run thread {}))]
              (try
                (is (.await started 2 TimeUnit/SECONDS))
                (is (thrown-with-msg? Exception #"rollback-cancel"
                      (sql store true
                           (fn [_tx]
                             ((:cancel! runs) app store (:id run))
                             (throw (Exception. "rollback-cancel"))))))
                (is (false? @stopped-called?)
                    "Rolled-back cancel-run! must not signal live control before outer commit")
                (is (= "running" (:status ((:get runs) app store (:id run)))))
                (finally
                  (.countDown release)
                  (deref fut 3000 :timeout)))))

          (testing ":json/read stays compatible with persisted deep JSON while :json/check-depth! guards untrusted ingress"
            (let [deep (str (apply str (repeat 140 "[")) "1" (apply str (repeat 140 "]")))
                  parsed ((ep :json/read) deep)
                  err (try ((ep :json/check-depth!) deep) nil (catch clojure.lang.ExceptionInfo e (ex-data e)))]
              (is (vector? parsed) "Persisted 140-level JSON must remain readable by :json/read")
              (is (= :bad-request (:reason err)))))

          (testing "cross-owner durable cancellation interrupts an executing live run"
            (let [started (CountDownLatch. 1)
                  cancelled-in-provider (CountDownLatch. 1)
                  _ (attach! {:target :llm/complete!
                              :transform (constantly
                                           (fn [ctx _ _]
                                             (let [with-cancel (:chat/with-cancel ctx)]
                                               (with-cancel #(.countDown cancelled-in-provider)
                                                 (fn []
                                                   (.countDown started)
                                                   (.await cancelled-in-provider 5 TimeUnit/SECONDS)
                                                   {:message {:role "assistant" :content "Late"}})))))})
                  t ((:create! threads) app store {:title "Cross-owner cancel"})
                  {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Wait"})
                  fut (future (try ((:execute-run! runs) app store run thread {})
                                   (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))]
              (is (.await started 2 TimeUnit/SECONDS))
              ;; Simulate another server marking the run cancelling directly in SQLite.
              (sql store true (fn [{:keys [execute!]}]
                                (execute! "UPDATE runs SET status = 'cancelling' WHERE id = ?" (:id run))))
              (is (.await cancelled-in-provider 3 TimeUnit/SECONDS)
                  "Live run owner must observe cross-server durable cancellation and invoke :stop!")
              (is (= :stopped (deref fut 3000 :timeout)))))
          (finally
            (close!)))))))
