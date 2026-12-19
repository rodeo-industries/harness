(ns subagent-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [harness-test :as h])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(defn- subagent-app
  ([dir] (subagent-app dir {} []))
  ([dir settings extra-plugins]
   (let [{:keys [register-plugin!] :as app}
         (h/application (merge {:threads/path (str (io/file dir "subagents.sqlite3"))} settings))]
     (doseq [id (concat ["llm/attachments" "llm/server" "llm/subagents"] extra-plugins)]
       (register-plugin! (str "cordis/plugins/" id)))
     app)))

(defn- req [app m]
  (((:entrypoint-value app) :server/request) app m))

(defn- tool-call-msg [id tool-name args-map]
  {:message {:role "assistant"
             :content ""
             :tool_calls [{:id id
                           :type "function"
                           :function {:name tool-name
                                      :arguments (json/write-str args-map)}}]}})

(deftest subagent-spawn-await-message-and-http-graph
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (subagent-app dir)
            store ((entrypoint-value :threads/store) app)
            inv-id-atom (atom nil)
            parent-step (atom 0)
            child-calls (atom 0)
            _ (attach! {:target :llm/complete!
                        :transform
                        (constantly
                          (fn [ctx messages _emit!]
                            (let [tid (:chat/thread-id ctx)]
                              (if (= 1 tid)
                                (case (swap! parent-step inc)
                                  1 (tool-call-msg "call-spawn" "spawn_subagent"
                                                   {:task "Inspect exhibit 1" :role "researcher"})
                                  2 (let [spawn-out (json/read-str (:content (peek messages)) :key-fn keyword)
                                          payload (json/read-str (:stdout spawn-out) :key-fn keyword)]
                                      (reset! inv-id-atom (:invocation-id payload))
                                      (tool-call-msg "call-await" "await_subagent"
                                                     {:invocation_ids (:invocation-id payload) :mode "all"}))
                                  3 (let [await-out (json/read-str (:content (peek messages)) :key-fn keyword)
                                          payload (json/read-str (:stdout await-out) :key-fn keyword)]
                                      {:message {:role "assistant"
                                                 :content (str "Parent got: " (get-in payload [:results 0 :summary]))}}))
                                (do
                                  (swap! child-calls inc)
                                  (let [sys (first (filter #(= "system" (:role %)) messages))]
                                    (is (str/includes? (:content sys) "research subagent")))
                                  {:message {:role "assistant"
                                             :content (str "Child reply #" @child-calls)}})))))})
            created (req app {:method :post :uri "/v1/threads" :body {:title "Root inquiry"}})
            tid (get-in created [:json :thread :id])]
        (is (= 1 tid))
        (let [resp (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                             :body {:prompt "Delegate this" :sync true}})]
          (is (= 200 (:status resp)))
          (is (= "Parent got: Child reply #1"
                 (:content (peek (get-in resp [:json :view :messages])))))
          (is (string? @inv-id-atom))
          (testing "HTTP graph route exposes invocation tree and deleted invocation/roles routes return 404"
            (let [roles (entrypoint-value :subagent/roles)
                  graph-resp (req app {:method :get :uri (str "/v1/threads/" tid "/subagents")})]
              (is (= #{"researcher" "reviewer" "planner" "verifier"} (set (keys roles))))
              (is (= 200 (:status graph-resp)))
              (is (= 1 (count (get-in graph-resp [:json :invocations]))))
              (is (= "completed" (get-in graph-resp [:json :invocations 0 :status])))
              (is (= 404 (:status (req app {:method :get :uri "/v1/subagent-roles"}))))
              (is (= 404 (:status (req app {:method :get :uri (str "/v1/invocations/" @inv-id-atom)}))))
              (is (= 404 (:status (req app {:method :post :uri (str "/v1/invocations/" @inv-id-atom "/cancel")}))))
              (is (= 404 (:status (req app {:method :post :uri (str "/v1/invocations/" @inv-id-atom "/message")
                                            :body {:message "nope"}}))))))
          (testing "default GET /v1/threads excludes subagent child thread; include_children=true shows it"
            (let [default-list (req app {:method :get :uri "/v1/threads"})
                  all-list (req app {:method :get :uri "/v1/threads?include_children=true"})]
              (is (= [1] (mapv :id (get-in default-list [:json :threads]))))
              (is (= 2 (count (get-in all-list [:json :threads]))))))
          (testing "message_subagent sends a follow-up turn to the idle child thread"
            (let [sup (entrypoint-value :subagent/supervisor)
                  queued ((:message! sup) app store @inv-id-atom "One more check")]
              (is (= "queued" (:status queued)))
              (let [waited ((:await sup) {:context app :store store}
                            {:invocation-ids [@inv-id-atom] :timeout-ms 5000}
                            (constantly false))]
                (is (= "completed" (:status waited)))
                (is (= "Child reply #2" (get-in waited [:results 0 :summary])))))))))))

(deftest transactional-spawn-identity-recovers-without-duplicating-child
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value close!] :as app} (subagent-app dir)]
        (try
          (let [store ((entrypoint-value :threads/store) app)
                _ (attach! {:target :llm/complete!
                            :transform (constantly (constantly {:message {:role "assistant" :content "Child done"}}))})
                created (req app {:method :post :uri "/v1/threads" :body {:title "Origin"}})
                tid (get-in created [:json :thread :id])
                runs (entrypoint-value :harness/runs)
                sup (entrypoint-value :subagent/supervisor)
                {:keys [run thread]} ((:admit! runs) app store {:thread-id tid :prompt "Start"})
                call-site {:context app :store store :origin-thread-id tid :parent-run-id (:id run)
                           :assistant-message-id (:head thread) :tool-call-id "tc-unique-1"}
                first-spawn ((:spawn! sup) call-site {:task "Do work" :role "planner"})
                second-spawn ((:spawn! sup) call-site {:task "Do work" :role "planner"})]
            (is (false? (:duplicate first-spawn)))
            (is (true? (:duplicate second-spawn)))
            (is (= (:invocation-id first-spawn) (:invocation-id second-spawn)))
            (is (= (:child-thread-id first-spawn) (:child-thread-id second-spawn)))
            (is (= 1 (count ((:list-graph sup) app store tid))))
            (let [result ((:await sup) {:context app :store store}
                          {:invocation-ids [(:invocation-id first-spawn)] :timeout-ms 5000}
                          (constantly false))]
              (is (= "completed" (:status result)))
              (is (= "completed" (get-in result [:results 0 :status])))))
          (finally (close!)))))))

(deftest deadlock-free-nested-await-under-concurrency-limit-1
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach!] :as app}
            (subagent-app dir {:subagents/max-concurrent-workers 1 :subagents/max-depth 3} [])
            steps (atom {})
            _ (attach! {:target :llm/complete!
                        :transform
                        (constantly
                          (fn [ctx messages _emit!]
                            (let [tid (:chat/thread-id ctx)
                                  n (get (swap! steps update tid (fnil inc 0)) tid)]
                              (case tid
                                1 (case n
                                    1 (tool-call-msg "c1" "spawn_subagent" {:task "Level 1"})
                                    2 (let [iid (:invocation-id (json/read-str (:stdout (json/read-str (:content (peek messages)) :key-fn keyword)) :key-fn keyword))]
                                        (tool-call-msg "c2" "await_subagent" {:invocation_ids iid :timeout_ms 5000}))
                                    3 (let [res (json/read-str (:stdout (json/read-str (:content (peek messages)) :key-fn keyword)) :key-fn keyword)]
                                        {:message {:role "assistant" :content (str "Root:" (get-in res [:results 0 :summary]))}}))
                                2 (case n
                                    1 (tool-call-msg "g1" "spawn_subagent" {:task "Level 2"})
                                    2 (let [iid (:invocation-id (json/read-str (:stdout (json/read-str (:content (peek messages)) :key-fn keyword)) :key-fn keyword))]
                                        (tool-call-msg "g2" "await_subagent" {:invocation_ids iid :timeout_ms 5000}))
                                    3 (let [res (json/read-str (:stdout (json/read-str (:content (peek messages)) :key-fn keyword)) :key-fn keyword)]
                                        {:message {:role "assistant" :content (str "Child:" (get-in res [:results 0 :summary]))}}))
                                {:message {:role "assistant" :content "GrandchildOK"}}))))})
            created (req app {:method :post :uri "/v1/threads" :body {:title "Nested"}})
            tid (get-in created [:json :thread :id])
            resp (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                           :body {:prompt "Go deep" :sync true}})]
        (is (= 200 (:status resp)))
        (is (= "Root:Child:GrandchildOK"
               (:content (peek (get-in resp [:json :view :messages])))))))))

(deftest root-budgets-and-cascading-cancellation-and-role-narrowing
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app}
            (subagent-app dir {:subagents/max-depth 1 :subagents/max-descendants 2}
                          [])
            store ((entrypoint-value :threads/store) app)
            sup (entrypoint-value :subagent/supervisor)
            runs (entrypoint-value :harness/runs)
            child-started (CountDownLatch. 1)
            child-cancelled (CountDownLatch. 1)
            seen-tools (atom nil)
            seen-server-tools (atom nil)
            seen-docs (atom nil)
            _ (attach! {:target :chat/extensions
                        :extends {:chat/extensions
                                  {:assoc-unique
                                   [:custom-server
                                    {:server-tools (fn [_] [{:type "fake_web_search"}])
                                     :tools (fn [_] {"create_text_file" {:description "mutating" :read-only? false :invoke! (constantly {:status "succeeded"})}
                                                     "read_note" {:description "readonly" :read-only? true :invoke! (constantly {:status "succeeded"})}})}]}}})
            _ (attach! {:target :llm/complete!
                        :transform
                        (constantly
                          (fn [ctx _messages _emit!]
                            (let [tid (:chat/thread-id ctx)]
                              (if (= 2 tid)
                                ;; Long-running child waiting for cancellation.
                                (do
                                  (reset! seen-tools (set (keys (force (:chat/tools ctx)))))
                                  (reset! seen-server-tools (vec (force (:llm/server-tools ctx))))
                                  (reset! seen-docs (set (keys (:chat/documents ctx))))
                                  (.countDown child-started)
                                  (let [cancel-latch (CountDownLatch. 1)]
                                    ((:chat/with-cancel ctx) #(.countDown cancel-latch)
                                     (fn []
                                       (.await cancel-latch 5 TimeUnit/SECONDS)
                                       (.countDown child-cancelled))))
                                  {:message {:role "assistant" :content "never"}})
                                {:message {:role "assistant" :content "ok"}}))))})
            created (req app {:method :post :uri "/v1/threads" :body {:title "Budget & Cancel"}})
            tid (get-in created [:json :thread :id])
            {:keys [run thread]} ((:admit! runs) app store {:thread-id tid :prompt "Root"})
            ctx-with-docs (assoc app :chat/documents {"u1" {:uuid "u1" :name "a.txt" :path "a.txt"}
                                                      "u2" {:uuid "u2" :name "b.txt" :path "b.txt"}})
            base-site {:context ctx-with-docs :store store :origin-thread-id tid
                       :parent-run-id (:id run) :assistant-message-id (:head thread)}]
        (testing "narrowed attachment grant & reviewer role strips mutating and server tools"
          (let [sp1 ((:spawn! sup) (assoc base-site :tool-call-id "tc-1")
                     {:task "Review a.txt" :role "reviewer" :attachments ["u1"]})]
            (is (.await child-started 5 TimeUnit/SECONDS))
            (is (contains? @seen-tools "read_note"))
            (is (not (contains? @seen-tools "create_text_file")) "reviewer denies mutating tool")
            (is (empty? @seen-server-tools) "reviewer disables server tools")
            (is (= #{"u1"} @seen-docs) "only granted attachment u1 is visible to child")
            (testing "depth > max-depth is rejected with :budget-exceeded"
              (let [err (try ((:spawn! sup) (assoc base-site :depth 1 :tool-call-id "tc-deep")
                              {:task "Too deep"})
                             (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                (is (= :budget-exceeded (:reason err)))))
            (testing "cancelling parent run cascades cancellation to child run"
              ((:cancel! runs) app store (:id run))
              (is (.await child-cancelled 5 TimeUnit/SECONDS) "child run must receive cancel signal")
              (is (= "cancelled" (:status ((:get-invocation sup) app store (:invocation-id sp1))))))
            (testing "spawning after parent run stopped is rejected"
              (let [err (try ((:spawn! sup) (assoc base-site :tool-call-id "tc-after-cancel")
                              {:task "Too late"})
                             (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                (is (= :stopped (:reason err)))))
            ;; Wait for cancelled child worker thread to finish closing SQLite before temp-dir cleanup.
            (loop [n 0]
              (when (and (seq ((:list-active runs))) (< n 150))
                (Thread/sleep 20)
                (recur (inc n))))))))))

(deftest followup-keeps-spawn-grants
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            sup (ep :subagent/supervisor)
            seen (atom [])
            _ (attach! {:target :llm/complete!
                        :transform (constantly (fn [ctx _ _]
                                                 (swap! seen conj [(keys (:chat/documents ctx))
                                                                   (keys (force (:chat/tools ctx)))])
                                                 {:message {:role "assistant" :content "OK"}}))})
            t ((ep :threads/new!) store "Parent")
            {:keys [run thread]} ((:admit! (ep :harness/runs)) app store {:thread-id (:id t) :prompt "Parent"})
            site {:context (assoc app :chat/documents {"d" {:uuid "d" :name "note"}}) :store store
                  :origin-thread-id (:id t) :parent-run-id (:id run) :assistant-message-id (:head thread)
                  :tool-call-id "grant" :role {:allowed-tools []}}
            inv ((:spawn! sup) site {:task "Inspect" :role "reviewer" :attachments ["d"]})
            id (:invocation-id inv)
            wait! #((:await sup) {:context app :store store} {:invocation-ids [id]} (constantly false))]
        (wait!)
        (is (= 403 (:status (req app {:method :post :uri (str "/v1/threads/" (:child-thread-id inv) "/runs")
                                      :body {:prompt "Follow up"}}))))
        ((:message! sup) app store id "Continue")
        (wait!)
        (is (= [[["d"] nil] [["d"] nil]] @seen))))))

(deftest followup-without-spawn-grants-does-not-inherit-parent-grants
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            sup (ep :subagent/supervisor)
            seen (atom [])
            _ (attach! {:target :llm/complete!
                        :transform (constantly (fn [ctx _ _]
                                                 (swap! seen conj (set (keys (:chat/documents ctx))))
                                                 {:message {:role "assistant" :content "OK"}}))})
            parent ((ep :threads/new!) store "Parent with a private grant")
            _ ((ep :threads/append-batch!) store parent
               [{:message {:role "user" :content "Inspect the note"
                           :scope {:subagent-grants {:documents [{:uuid "private" :name "note"}]}}}}
                {:message {:role "assistant" :content "Inspected"}}])
            {:keys [run thread]} ((:admit! (ep :harness/runs)) app store
                                  {:thread-id (:id parent) :prompt "Delegate"})
            site {:context app :store store :origin-thread-id (:id parent)
                  :parent-run-id (:id run) :assistant-message-id (:head thread) :tool-call-id "delegate"}
            inv ((:spawn! sup) site {:task "Read the conversation"})
            id (:invocation-id inv)
            wait! #((:await sup) site {:invocation-ids [id]} (constantly false))]
        (wait!)
        (dotimes [_ 2]
          ((:message! sup) app store id "Continue")
          (wait!))
        (is (= [#{} #{} #{}] @seen))))))

(deftest message-after-a-failed-child-turn-preserves-the-interrupted-history
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            sup (ep :subagent/supervisor)
            parent ((ep :threads/new!) store "Parent")
            {:keys [run thread]} ((:admit! (ep :harness/runs)) app store {:thread-id (:id parent) :prompt "Delegate"})
            site {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                  :assistant-message-id (:head thread) :tool-call-id "delegate"}
            _ ((:attach! app) {:target :llm/complete! :transform
                               (constantly (fn [_ _ _] (throw (ex-info "Provider disconnected" {}))))})
            {:keys [invocation-id child-thread-id]} ((:spawn! sup) site {:task "Original task"})
            wait! #(-> ((:await sup) site {:invocation-ids [invocation-id]} (constantly false)) :results first)
            child #((ep :threads/open) store child-thread-id)]
        (is (= "failed" (:status (wait!))))
        ;; A worker can also exit after committing a tool request but before saving its results.
        ((ep :threads/append!) store (child)
         {:message {:role "assistant" :tool_calls
                    (mapv (fn [id] {:id id :type "function" :function {:name "lookup" :arguments "{}"}}) ["a" "b"])}})
        ((:attach! app) {:target :llm/complete! :transform
                         (constantly (fn [_ _ _] {:message {:role "assistant" :content "Recovered"}}))})
        ((:message! sup) app store invocation-id "New instructions")
        (is (= "Recovered" (:summary (wait!))))
        (let [history ((ep :threads/history) store (child))
              messages (mapv :message history)]
          (is (= ["user" "assistant" "tool" "tool" "assistant" "user" "assistant"] (mapv :role messages)))
          (is (= ["Original task" "New instructions"] (mapv :content (filter #(= "user" (:role %)) messages))))
          (is (= ["unconfirmed" "skipped"]
                 (mapv #(get (json/read-str (:content %)) "status") (filter #(= "tool" (:role %)) messages))))
          (is (= "interrupted" (:finish-reason (nth history 4)))))))))

(deftest crash-between-child-completion-and-result-publication
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            sup (ep :subagent/supervisor)
            sql (ep :threads/sql)
            parent ((ep :threads/new!) store "Parent")
            {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id parent) :prompt "Delegate"})
            site {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                  :assistant-message-id (:head thread) :tool-call-id "delegate"}
            _ ((:attach! app) {:target :llm/complete! :transform
                               (constantly (fn [_ _ _] {:message {:role "assistant" :content "Final answer"}}))})
            {:keys [invocation-id run-id]} ((:spawn! sup) site {:task "Read"})
            wait! #((:await sup) site {:invocation-ids [invocation-id]} (constantly false))
            _ (wait!)
            cursor ((:latest-cursor (ep :harness/events)) app store)]
        ;; Model the durable state left between the two worker transactions.
        (sql store true (fn [{:keys [execute!]}]
                          (execute! "UPDATE subagent_invocations SET status='running',finished_at=NULL,result_json=NULL WHERE id=?"
                                    invocation-id)))
        ((:reconcile! runs) app store)
        (is (= "running" (:status ((:get-invocation sup) app store invocation-id))) "live owners finish their own work")
        (sql store true #((:execute! %) "UPDATE runs SET owner_id='exited-worker' WHERE id=?" run-id))
        ((:reconcile! runs) app store)
        ((:reconcile! runs) app store)
        (is (= "Final answer" (:summary (first (:results (wait!))))))
        (is (= ["subagent.completed"]
               (mapv :type ((:since (ep :harness/events)) app store cursor {:run-id run-id}))))))))

(deftest root-budgets-enforce-limits-and-renew-for-the-next-root-run
  (h/with-temp-dir
    (fn [dir]
      (let [app (subagent-app dir {:subagents/max-descendants 1 :subagents/max-total-turns 1} [])
            _ ((:attach! app) {:target :llm/complete!
                               :transform (constantly (fn [_ _ _] {:message {:role "assistant" :content "ok"}}))})
            ep (:entrypoint-value app)
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            sup (ep :subagent/supervisor)
            tid (:id ((ep :threads/new!) store "Two turns"))]
        (let [{:keys [run thread]} ((:admit! runs) app store {:thread-id tid :prompt "1"})
              site {:context app :store store :origin-thread-id tid :parent-run-id (:id run)
                    :assistant-message-id (:head thread)}
              first-id (:invocation-id ((:spawn! sup) (assoc site :tool-call-id "spawn-1") {:task "Read"}))]
          ((:await sup) site {:invocation-ids [first-id]} (constantly false))
          ;; Descendant budget (1) rejects a second spawn under the same root run.
          (is (= :budget-exceeded
                 (try ((:spawn! sup) (assoc site :tool-call-id "spawn-2") {:task "Too many"})
                      nil
                      (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
          ((:execute-run! runs) app store run thread {})
          ;; Turn budget (1) rejects a follow-up turn under the same root run.
          ((:message! sup) app store first-id "Follow up")
          ((:await sup) {:context app :store store} {:invocation-ids [first-id]} (constantly false))
          (is (= "failed" (:status ((:get-invocation sup) app store first-id)))))
        ;; A new root run on the same thread gets a fresh budget and evicts the old tree.
        (let [{:keys [run thread]} ((:admit! runs) app store {:thread-id tid :prompt "2"})
              site {:context app :store store :origin-thread-id tid :parent-run-id (:id run)
                    :assistant-message-id (:head thread) :tool-call-id "spawn-next"}
              next-id (:invocation-id ((:spawn! sup) site {:task "Read"}))]
          ((:await sup) site {:invocation-ids [next-id]} (constantly false))
          ((:execute-run! runs) app store run thread {})
          (is (= "completed" (:status ((:get-invocation sup) app store next-id)))))))))

(deftest semaphore-enforces-root-worker-concurrency-limit
  (h/with-temp-dir
    (fn [dir]
      (let [first-started (CountDownLatch. 1)
            second-started (CountDownLatch. 1)
            release-first (CountDownLatch. 1)
            app (subagent-app dir {:subagents/max-concurrent-workers 1} [])
            answer {:message {:role "assistant" :content "done"}}
            _ ((:attach! app) {:target :llm/complete!
                               :transform (constantly
                                            (fn [_ messages _]
                                              (let [prompt (:content (first (filter #(= "user" (:role %)) messages)))]
                                                (if (= "one" prompt)
                                                  (do (.countDown first-started)
                                                      (.await release-first 5 TimeUnit/SECONDS)
                                                      answer)
                                                  (do (.countDown second-started)
                                                      answer)))))})
            ep (:entrypoint-value app)
            store ((ep :threads/store) app)
            sup (ep :subagent/supervisor)
            parent ((ep :threads/new!) store "Workers")
            {:keys [run thread]} ((:admit! (ep :harness/runs)) app store {:thread-id (:id parent) :prompt "Delegate"})
            spawn (fn [call]
                    ((:spawn! sup)
                     {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                      :assistant-message-id (:head thread) :tool-call-id call}
                     {:task call}))
            first-inv (spawn "one")]
        (try
          (is (.await first-started 3 TimeUnit/SECONDS))
          (let [next-inv (spawn "two")]
            (is (not (.await second-started 350 TimeUnit/MILLISECONDS)))
            (.countDown release-first)
            (is (.await second-started 3 TimeUnit/SECONDS))
            (let [result ((:await sup) {:context app :store store}
                          {:invocation-ids (mapv :invocation-id [first-inv next-inv])} (constantly false))]
              (is (= ["completed" "completed"] (mapv :status (:results result))))))
          (finally (.countDown release-first)))))))

(deftest root-deadline-interrupts-a-provider-already-in-flight
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (subagent-app dir {:subagents/deadline-ms 1200} [])
            started (promise) stopped (promise)
            _ ((:attach! app) {:target :llm/complete!
                               :transform (constantly
                                           (fn [ctx _ _]
                                             ((:chat/with-cancel ctx) #(deliver stopped true)
                                              #(do (deliver started true) (deref stopped 5000 nil)))
                                             {:message {:role "assistant" :content "done"}}))})
            store ((ep :threads/store) app)
            parent ((ep :threads/new!) store "Budget")
            {:keys [run thread]} ((:admit! (ep :harness/runs)) app store {:thread-id (:id parent) :prompt "Delegate"})
            sup (ep :subagent/supervisor)
            site {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                  :assistant-message-id (:head thread) :tool-call-id "deadline"}
            child ((:spawn! sup) site {:task "Read"})]
        (is (= true (deref started 3000 nil)))
        (is (= true (deref stopped 3000 nil)))
        (is (= "cancelled" (get-in ((:await sup) site {:invocation-ids [(:invocation-id child)]} (constantly false))
                                   [:results 0 :status])))))))

(deftest spawn-subagent-sparse-optional-args-and-validation
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            tool-argv (ep :llm/tool-argv)
            check-specs! (ep :llm/check-argument-specs!)
            tools ((:tools (get (ep :chat/extensions) :subagents)) app)
            spawn-tool (get tools "spawn_subagent")
            await-tool (get tools "await_subagent")
            sup (ep :subagent/supervisor)]
        (is (not (contains? tools "run_swarm")))
        (is (not (contains? sup :run-swarm!)))
        (doseq [[_ tool] tools]
          (check-specs! (:arguments tool)))
        (testing "sparse optional calls on spawn_subagent decode cleanly as typed maps"
          (is (= {:task "Do work" :role "" :attachments "u1"}
                 (tool-argv spawn-tool (json/write-str {"task" "Do work" "attachments" "u1"}))))
          (is (= {:task "Do work" :role "" :attachments "" :max_turns 3}
                 (tool-argv spawn-tool (json/write-str {"task" "Do work" "max_turns" 3})))))
        (testing "parse-id-list rejects malformed JSON and non-string elements with invalid_arguments"
          (let [site {:context app :store store :origin-thread-id 1 :parent-run-id "r"
                      :assistant-message-id 1 :tool-call-id "tc"}]
            (doseq [bad-ids ["[" "[123]" "[null]" "[\"\"]"]]
              (let [err (try ((:invoke-with-context! await-tool) site
                              {:invocation_ids bad-ids :mode "all" :timeout_ms 1000} (constantly false))
                             (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                (is (= "invalid_arguments" (:tool-status err)) (str "bad ids: " bad-ids))))))
        (testing "GET /v1/threads/:id/subagents returns 404 for nonexistent thread"
          (is (= 404 (:status (req app {:method :get :uri "/v1/threads/99999/subagents"})))))))))

(deftest list-subagents-isolates-siblings-and-omits-non-direct-results
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            sup (ep :subagent/supervisor)
            runs (ep :harness/runs)
            child-b-seen (atom nil)
            b-step (atom 0)
            _ (attach! {:target :llm/complete!
                        :transform
                        (constantly
                          (fn [ctx messages _emit!]
                            (let [content (:content (first (filter #(= "user" (:role %)) messages)))]
                              (cond
                                (= "Task A" content)
                                {:message {:role "assistant" :content "CONFIDENTIAL-WITNESS-INFO-999"}}

                                (= "Task B" content)
                                (case (swap! b-step inc)
                                  1 (tool-call-msg "b-list" "list_subagents" {})
                                  2 (do
                                      (reset! child-b-seen (:content (peek messages)))
                                      (tool-call-msg "b-spawn-c" "spawn_subagent" {:task "Task C"}))
                                  3 (let [inv-c (:invocation-id (json/read-str (:stdout (json/read-str (:content (peek messages)) :key-fn keyword)) :key-fn keyword))]
                                      (tool-call-msg "b-await-c" "await_subagent" {:invocation_ids inv-c :timeout_ms 5000}))
                                  4 {:message {:role "assistant" :content "B done"}})

                                :else
                                {:message {:role "assistant" :content "GRANDCHILD-SECRET-777"}}))))})
            root ((ep :threads/new!) store "Root")
            {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id root) :prompt "Go"})
            site {:context app :store store :origin-thread-id (:id root) :parent-run-id (:id run)
                  :assistant-message-id (:head thread)}
            inv-a ((:spawn! sup) (assoc site :tool-call-id "tc-a") {:task "Task A" :role "researcher"})
            _ ((:await sup) site {:invocation-ids [(:invocation-id inv-a)] :timeout-ms 5000} (constantly false))
            inv-b ((:spawn! sup) (assoc site :tool-call-id "tc-b") {:task "Task B" :role "researcher"})
            _ ((:await sup) site {:invocation-ids [(:invocation-id inv-b)] :timeout-ms 5000} (constantly false))
            tools ((:tools (get (ep :chat/extensions) :subagents)) app)
            list-tool (get tools "list_subagents")]
        (testing "isolated sibling B sees neither sibling A nor its result_json"
          (is (string? @child-b-seen))
          (is (not (str/includes? @child-b-seen "CONFIDENTIAL-WITNESS-INFO-999")))
          (let [b-out (json/read-str (:stdout (json/read-str @child-b-seen :key-fn keyword)) :key-fn keyword)]
            (is (empty? (:invocations b-out)))))
        (testing "root list_subagents includes direct child results but omits non-direct grandchild result"
          (let [root-res ((:invoke-with-context! list-tool)
                          {:context app :store store :origin-thread-id (:id root)} {} (constantly false))
                invs (:invocations (json/read-str (:stdout root-res) :key-fn keyword))
                direct-a (first (filter #(= (:invocation-id inv-a) (:invocation-id %)) invs))
                grandchild (first (filter #(= 2 (:depth %)) invs))]
            (is (= 3 (count invs)))
            (is (= "CONFIDENTIAL-WITNESS-INFO-999" (get-in direct-a [:result :summary])))
            (is (some? grandchild))
            (is (nil? (:result grandchild)) "Grandchild result must be omitted from non-direct parent")))
        (testing "HTTP GET /v1/threads/:id/subagents still returns full root graph with results"
          (let [http-invs (get-in (req app {:method :get :uri (str "/v1/threads/" (:id root) "/subagents")})
                                  [:json :invocations])
                grandchild (first (filter #(= 2 (:depth %)) http-invs))]
            (is (= 3 (count http-invs)))
            (is (= "GRANDCHILD-SECRET-777" (get-in grandchild [:result :summary])))))))))

(deftest error-non-named-reason-and-wedged-cancelling-recovery
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            sup (ep :subagent/supervisor)
            sql (ep :threads/sql)
            t ((ep :threads/new!) store "Error handling")]
        (testing "AssertionError marks run failed and unblocks future runs"
          (attach! {:target :llm/complete!
                    :transform (constantly (fn [_ _ _] (throw (AssertionError. "boom"))))})
          (let [{:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Trip assertion"})]
            (is (thrown? clojure.lang.ExceptionInfo ((:execute-run! runs) app store run thread {})))
            (is (= "failed" (:status ((:get runs) app store (:id run)))))
            (is (empty? ((:list-active runs))))))
        (testing "non-Named :reason stringifies safely without wedging run"
          (attach! {:target :llm/complete!
                    :transform (constantly (fn [_ _ _] (throw (ex-info "weird" {:reason 42}))))})
          (let [{:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :retry? true})]
            (is (thrown? clojure.lang.ExceptionInfo ((:execute-run! runs) app store run thread {})))
            (let [r ((:get runs) app store (:id run))]
              (is (= "failed" (:status r)))
              (is (= "42" (get-in r [:error :reason]))))))
        (testing "cancel-run! forces wedged 'cancelling' row owned by live owner into 'stopped'"
          (let [{:keys [run]} ((:admit! runs) app store {:thread-id (:id t) :retry? true})]
            (sql store true #((:execute! %) "UPDATE runs SET status='cancelling' WHERE id=?" (:id run)))
            ((:cancel! runs) app store (:id run))
            (is (= "stopped" (:status ((:get runs) app store (:id run)))))))
        (testing "stopped child run throwing non-:stopped exception marks invocation cancelled"
          (let [started (CountDownLatch. 1)
                release (CountDownLatch. 1)]
            (attach! {:target :llm/complete!
                      :transform (constantly
                                   (fn [_ _ _]
                                     (.countDown started)
                                     (.await release 5 TimeUnit/SECONDS)
                                     (throw (java.io.IOException. "socket closed"))))})
            (let [{:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :retry? true})
                  site {:context app :store store :origin-thread-id (:id t) :parent-run-id (:id run)
                        :assistant-message-id (:head thread) :tool-call-id "stop-io"}
                  child ((:spawn! sup) site {:task "Child io"})]
              (is (.await started 5 TimeUnit/SECONDS))
              ;; Cancel child run directly without cancelling invocation row first.
              ((:cancel! runs) app store (:run-id child) {:cascade? false})
              (.countDown release)
              (let [waited ((:await sup) site {:invocation-ids [(:invocation-id child)] :timeout-ms 5000} (constantly false))]
                (is (= "stopped" (:status ((:get runs) app store (:run-id child)))))
                (is (= "cancelled" (get-in waited [:results 0 :status]))))
              ((:cancel! runs) app store (:id run)))))))))

(deftest cancel-callback-exception-still-cascades-to-subagents
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            sup (ep :subagent/supervisor)
            parent-started (CountDownLatch. 1)
            child-started (CountDownLatch. 1)
            child-cancelled (CountDownLatch. 1)
            child-inv (atom nil)
            _ (attach! {:target :llm/complete!
                        :transform
                        (constantly
                          (fn [ctx _ _]
                            (if (= 1 (:chat/thread-id ctx))
                              (let [cancel-latch (CountDownLatch. 1)]
                                ((:chat/with-cancel ctx)
                                 (fn []
                                   (.countDown cancel-latch)
                                   (throw (java.io.IOException. "close failed")))
                                 (fn []
                                   (.countDown parent-started)
                                   (.await cancel-latch 5 TimeUnit/SECONDS)))
                                {:message {:role "assistant" :content "never"}})
                              (let [cancel-latch (CountDownLatch. 1)]
                                ((:chat/with-cancel ctx)
                                 #(.countDown cancel-latch)
                                 (fn []
                                   (.countDown child-started)
                                   (.await cancel-latch 5 TimeUnit/SECONDS)
                                   (.countDown child-cancelled)))
                                {:message {:role "assistant" :content "never"}}))))})
            parent ((ep :threads/new!) store "Parent")
            {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id parent) :prompt "Run"})
            fut (future (try ((:execute-run! runs) app store run thread {}) (catch Throwable _ nil)))]
        (is (.await parent-started 5 TimeUnit/SECONDS))
        (reset! child-inv ((:spawn! sup)
                           {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                            :assistant-message-id (:head thread) :tool-call-id "tc-cascade"}
                           {:task "Child"}))
        (is (.await child-started 5 TimeUnit/SECONDS))
        (is (true? ((:cancel! runs) app store (:id run))))
        (is (.await child-cancelled 5 TimeUnit/SECONDS) "cancel cascade must still run when parent cancel hook throws")
        @fut
        (is (= "cancelled" (:status ((:get-invocation sup) app store (:invocation-id @child-inv)))))
        ;; Wait for cancelled child worker thread to finish closing SQLite before temp-dir cleanup.
        (loop [n 0]
          (when (and (seq ((:list-active runs))) (< n 150))
            (Thread/sleep 20)
            (recur (inc n))))))))

(deftest await-subagent-permit-reacquire-failure-aborts-subsequent-tools
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app}
            (subagent-app dir {:subagents/max-concurrent-workers 1 :subagents/deadline-ms 450} [])
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            sup (ep :subagent/supervisor)
            probe-ran? (atom false)
            child-step (atom 0)
            _ (attach! {:target :chat/extensions
                        :extends {:chat/extensions
                                  {:assoc-unique
                                   [:probe
                                    {:tools (fn [_]
                                              {"probe_after_await"
                                               {:description "Probe"
                                                :arguments []
                                                :invoke! (fn [_ _]
                                                           (reset! probe-ran? true)
                                                           {:status "succeeded" :stdout "ran" :stderr ""
                                                            :stdout_truncated false :stderr_truncated false})}})}]}}})
            _ (attach! {:target :llm/complete!
                        :transform
                        (constantly
                          (fn [ctx messages _]
                            (case (:chat/thread-id ctx)
                              2 (case (swap! child-step inc)
                                  1 (tool-call-msg "g-spawn" "spawn_subagent" {:task "Slow grandchild"})
                                  2 (let [iid (:invocation-id (json/read-str (:stdout (json/read-str (:content (peek messages)) :key-fn keyword)) :key-fn keyword))]
                                      {:message {:role "assistant" :content ""
                                                 :tool_calls [{:id "g-await" :type "function"
                                                               :function {:name "await_subagent"
                                                                          :arguments (json/write-str {:invocation_ids iid :timeout_ms 2000})}}
                                                              {:id "g-probe" :type "function"
                                                               :function {:name "probe_after_await" :arguments "{}"}}]}})
                                  {:message {:role "assistant" :content "done"}})
                              3 (do
                                  ;; Hold the single worker permit past the 450ms tree deadline.
                                  (Thread/sleep 550)
                                  {:message {:role "assistant" :content "grandchild done"}})
                              {:message {:role "assistant" :content "ok"}})))})
            parent ((ep :threads/new!) store "Permit test")
            {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id parent) :prompt "Go"})
            site {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                  :assistant-message-id (:head thread) :tool-call-id "tc-permit"}
            child ((:spawn! sup) site {:task "Child"})
            waited ((:await sup) site {:invocation-ids [(:invocation-id child)] :timeout-ms 5000} (constantly false))]
        (is (false? @probe-ran?) "Subsequent tool in batch must NOT run after permit re-acquisition fails")
        (is (#{"failed" "cancelled"} (get-in waited [:results 0 :status])))
        ;; Wait for child/grandchild workers to finish closing SQLite before temp-dir cleanup.
        (loop [n 0]
          (when (and (seq ((:list-active runs))) (< n 150))
            (Thread/sleep 20)
            (recur (inc n))))))))

(deftest message-subagent-rejects-cancelled-parent-run
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            sup (ep :subagent/supervisor)
            _ (attach! {:target :llm/complete!
                        :transform (constantly (constantly {:message {:role "assistant" :content "Done"}}))})
            parent ((ep :threads/new!) store "Parent")
            {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id parent) :prompt "Start"})
            site {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                  :assistant-message-id (:head thread) :tool-call-id "tc-msg"}
            child ((:spawn! sup) site {:task "Child task"})]
        ((:await sup) site {:invocation-ids [(:invocation-id child)] :timeout-ms 5000} (constantly false))
        (is (= "completed" (:status ((:get-invocation sup) app store (:invocation-id child)))))
        ;; Cancel parent run -> status becomes "stopped"
        ((:cancel! runs) app store (:id run))
        (is (= "stopped" (:status ((:get runs) app store (:id run)))))
        (let [err (try ((:message! sup) app store (:invocation-id child) "Follow up after parent cancel")
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))]
          (is (= :stopped (:reason err))))))))

(deftest runs-propagates-auth-caller-and-run-id-to-tools
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            seen (atom [])
            step (atom 0)
            _ (attach! {:target :chat/extensions
                        :extends {:chat/extensions
                                  {:assoc-unique
                                   [:ctx-probe
                                    {:tools (fn [_]
                                              {"inspect_ctx"
                                               {:description "Inspect tool context"
                                                :arguments []
                                                :invoke-with-context!
                                                (fn [call-site _ _]
                                                  (swap! seen conj {:auth (get-in call-site [:context :auth])
                                                                    :caller (get-in call-site [:context :run/caller])
                                                                    :run-id (:run-id call-site)})
                                                  {:status "succeeded" :stdout "ok" :stderr ""
                                                   :stdout_truncated false :stderr_truncated false})}})}]}}})
            _ (attach! {:target :llm/complete!
                        :transform (constantly
                                     (fn [_ _ _]
                                       (if (odd? (swap! step inc))
                                         (tool-call-msg (str "tc-" @step) "inspect_ctx" {})
                                         {:message {:role "assistant" :content "done"}})))})
            t ((ep :threads/new!) store "Auth propagation")]
        (let [{:keys [run thread]} ((:admit! runs) app store
                                    {:thread-id (:id t) :prompt "Default auth"})]
          ((:execute-run! runs) app store run thread {})
          (is (= {:auth {:scope :client} :caller :llm :run-id (:id run)} (first @seen))))
        (let [{:keys [run thread]} ((:admit! runs) app store
                                    {:thread-id (:id t) :prompt "Admin auth"})]
          ((:execute-run! runs) app store run thread {:auth {:scope :admin :principal "alice"}})
          (is (= {:auth {:scope :admin :principal "alice"} :caller :llm :run-id (:id run)}
                 (second @seen))))))))

(deftest followup-message-subagent-cascades-cancel-from-calling-turn
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            sup (ep :subagent/supervisor)
            inv-id-atom (atom nil)
            turn2-step (atom 0)
            child-calls (atom 0)
            followup-started (CountDownLatch. 1)
            followup-cancelled (CountDownLatch. 1)
            followup-finished-normally (atom false)
            _ (attach! {:target :llm/complete!
                        :transform
                        (constantly
                          (fn [ctx messages _]
                            (let [tid (:chat/thread-id ctx)]
                              (if (= 1 tid)
                                (let [user-msgs (filter #(= "user" (:role %)) messages)]
                                  (if (= 1 (count user-msgs))
                                    ;; Turn 1: spawn subagent and finish.
                                    (if (some #(= "tool" (:role %)) messages)
                                      (let [out (json/read-str (:content (peek messages)) :key-fn keyword)
                                            payload (json/read-str (:stdout out) :key-fn keyword)]
                                        (when (:invocation-id payload)
                                          (reset! inv-id-atom (:invocation-id payload))
                                          (tool-call-msg "t1-await" "await_subagent"
                                                         {:invocation_ids (:invocation-id payload) :timeout_ms 5000}))
                                        (if (:invocation-id payload)
                                          (tool-call-msg "t1-await" "await_subagent"
                                                         {:invocation_ids (:invocation-id payload) :timeout_ms 5000})
                                          {:message {:role "assistant" :content "Turn 1 done"}}))
                                      (tool-call-msg "t1-spawn" "spawn_subagent" {:task "Initial task"}))
                                    ;; Turn 2: message_subagent then await_subagent.
                                    (case (swap! turn2-step inc)
                                      1 (tool-call-msg "t2-msg" "message_subagent"
                                                       {:invocation_id @inv-id-atom :message "Slow follow-up"})
                                      2 (tool-call-msg "t2-await" "await_subagent"
                                                       {:invocation_ids @inv-id-atom :timeout_ms 5000})
                                      {:message {:role "assistant" :content "Turn 2 done"}})))
                                ;; Child thread
                                (if (= 1 (swap! child-calls inc))
                                  {:message {:role "assistant" :content "Child turn 1 ok"}}
                                  (let [cancel-latch (CountDownLatch. 1)
                                        cancelled? (atom false)]
                                    ((:chat/with-cancel ctx)
                                     (fn []
                                       (reset! cancelled? true)
                                       (.countDown cancel-latch)
                                       (.countDown followup-cancelled))
                                     (fn []
                                       (.countDown followup-started)
                                       (.await cancel-latch 5 TimeUnit/SECONDS)))
                                    (when-not @cancelled?
                                      (reset! followup-finished-normally true))
                                    {:message {:role "assistant" :content "Child turn 2"}}))))))})
            parent ((ep :threads/new!) store "Follow-up cancel")
            ;; Execute Turn 1 to completion.
            {r1 :run t1 :thread} ((:admit! runs) app store {:thread-id (:id parent) :prompt "Turn 1"})
            _ ((:execute-run! runs) app store r1 t1 {})
            _ (is (string? @inv-id-atom))
            ;; Start Turn 2 asynchronously so we can cancel it while follow-up child is running.
            {r2 :run t2 :thread} ((:admit! runs) app store {:thread-id (:id parent) :prompt "Turn 2"})
            fut (future (try ((:execute-run! runs) app store r2 t2 {}) (catch Throwable _ nil)))]
        (is (.await followup-started 5 TimeUnit/SECONDS) "Follow-up child run must start")
        (is (true? ((:cancel! runs) app store (:id r2))))
        (is (.await followup-cancelled 5 TimeUnit/SECONDS) "Cancelling Turn 2 must cascade to follow-up child run")
        @fut
        (is (false? @followup-finished-normally))
        (is (= "cancelled" (:status ((:get-invocation sup) app store @inv-id-atom))))
        (loop [n 0]
          (when (and (seq ((:list-active runs))) (< n 150))
            (Thread/sleep 20)
            (recur (inc n))))))))

(deftest completed-run-never-fires-second-failed-on-finish-callback
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            sup (ep :subagent/supervisor)
            _ (attach! {:target :llm/complete!
                        :transform (constantly (constantly {:message {:role "assistant" :content "All good"}}))})
            t ((ep :threads/new!) store "Double finish")]
        (testing "execute-run! invokes on-finish! at most once even if completed callback throws"
          (let [callbacks (atom [])
                {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Go"})]
            ((:execute-run! runs) app store run thread
             {:on-finish! (fn [{:keys [status]}]
                            (swap! callbacks conj status)
                            (when (= "completed" status)
                              (throw (ex-info "transient post-commit error" {}))))})
            (is (= ["completed"] @callbacks))
            (is (= "completed" (:status ((:get runs) app store (:id run)))))))

        (testing "subagent invocation stays completed even if last-assistant-text fails transiently"
          (let [open-orig (ep :threads/open)
                tripped? (atom false)]
            (attach! {:target :threads/open
                      :transform (constantly
                                   (fn [st tid]
                                     (if (and (not= tid (:id t))
                                              (compare-and-set! tripped? false true))
                                       (throw (ex-info "transient read error" {}))
                                       (open-orig st tid))))})
            (let [{:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Spawn"})
                  site {:context app :store store :origin-thread-id (:id t) :parent-run-id (:id run)
                        :assistant-message-id (:head thread) :tool-call-id "tc-df"}
                  child ((:spawn! sup) site {:task "Child work"})
                  waited ((:await sup) site {:invocation-ids [(:invocation-id child)] :timeout-ms 5000} (constantly false))]
              (is (= "completed" (get-in waited [:results 0 :status]))
                  "Committed completed subagent must not be flipped to failed on transient summary read error")
              (is (= "completed" (:status ((:get runs) app store (:run-id child)))))
              ((:cancel! runs) app store (:id run)))))))))

(deftest declarative-read-only-monotonic-intersection-and-legacy-snapshots
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach! register-plugin!] :as app}
            (subagent-app dir {} ["llm/web-search"])
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            sup (ep :subagent/supervisor)
            sql (ep :threads/sql)
            seen-by-label (atom {})]
        (testing ":subagent/roles enforces :ownership :disjoint"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #":assoc-unique and :merge-unique"
                (attach! {:target :subagent/roles
                          :extends {:subagent/roles {:assoc ["dup" {:id "dup" :description "d" :system-prompt "p"}]}}})))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"key conflict"
                (attach! {:target :subagent/roles
                          :extends {:subagent/roles {:assoc-unique ["researcher" {:id "researcher" :description "d" :system-prompt "p"}]}}}))))

        (attach! {:target :llm/web-search :transform (constantly (fn [_] [{:type "web_search"}]))})
        (attach! {:target :chat/extensions
                  :extends {:chat/extensions
                            {:assoc-unique
                             [:ro-probe
                              {:server-tools (fn [_] [{:type "unsafe_server_tool"}])
                               :tools (fn [_]
                                        {"read_ok" {:description "ro" :read-only? true :invoke! (constantly {:status "succeeded"})}
                                         "write_implicit" {:description "implicit mutating" :invoke! (constantly {:status "succeeded"})}
                                         "write_explicit" {:description "explicit mutating" :read-only? false :invoke! (constantly {:status "succeeded"})}
                                         "create_text_file" {:description "verifier exception" :read-only? false :invoke! (constantly {:status "succeeded"})}})}]}}})
        (attach! {:target :llm/complete!
                  :transform
                  (constantly
                    (fn [ctx messages _]
                      (let [prompt (:content (first (filter #(= "user" (:role %)) messages)))
                            tools (set (keys (force (:chat/tools ctx))))
                            srv-tools (vec (force (:llm/server-tools ctx)))]
                        (swap! seen-by-label assoc prompt {:tools tools :server-tools srv-tools})
                        (if (= prompt "researcher-delegates")
                          (if (some #(= "tool" (:role %)) messages)
                            {:message {:role "assistant" :content "delegated"}}
                            (tool-call-msg "tc-r-v" "spawn_subagent" {:task "nested-verifier" :role "verifier"}))
                          {:message {:role "assistant" :content "ok"}}))))})

        (let [parent ((ep :threads/new!) store "Read-only tests")
              {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id parent) :prompt "Root"})
              site {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                    :assistant-message-id (:head thread)}]
          (testing "researcher sees read-only tools and read-only :web-search, never mutating tools or non-read-only server tools"
            (let [inv ((:spawn! sup) (assoc site :tool-call-id "tc-res") {:task "check-researcher" :role "researcher"})]
              ((:await sup) site {:invocation-ids [(:invocation-id inv)] :timeout-ms 5000} (constantly false))
              (let [{:keys [tools server-tools]} (get @seen-by-label "check-researcher")]
                (is (contains? tools "read_ok"))
                (is (not (contains? tools "write_implicit")))
                (is (not (contains? tools "write_explicit")))
                (is (not (contains? tools "create_text_file")))
                (is (= [{:type "web_search"}] server-tools)
                    "researcher gets :web-search (:read-only? true) but not non-read-only server tools"))))

          (testing "verifier gets create_text_file via :allowed-mutating-tools but not other mutating tools"
            (let [inv ((:spawn! sup) (assoc site :tool-call-id "tc-ver") {:task "check-verifier" :role "verifier"})]
              ((:await sup) site {:invocation-ids [(:invocation-id inv)] :timeout-ms 5000} (constantly false))
              (let [{:keys [tools]} (get @seen-by-label "check-verifier")]
                (is (contains? tools "read_ok"))
                (is (contains? tools "create_text_file"))
                (is (not (contains? tools "write_implicit")))
                (is (not (contains? tools "write_explicit"))))))

          (testing "researcher spawning verifier intersects monotonically (no create_text_file escalation)"
            (let [inv ((:spawn! sup) (assoc site :tool-call-id "tc-mono") {:task "researcher-delegates" :role "researcher"})]
              ((:await sup) site {:invocation-ids [(:invocation-id inv)] :timeout-ms 5000} (constantly false))
              ;; Wait briefly for grandchild to finish recording its tool catalog
              (loop [n 0]
                (when (and (nil? (get @seen-by-label "nested-verifier")) (< n 100))
                  (Thread/sleep 20)
                  (recur (inc n))))
              (let [{:keys [tools]} (get @seen-by-label "nested-verifier")]
                (is (some? tools))
                (is (contains? tools "read_ok"))
                (is (not (contains? tools "create_text_file"))
                    "Nested verifier under researcher must NOT escalate to create_text_file"))))

          (testing "legacy persisted effective_role snapshot lacking :read-only? backfills :read-only? from current role catalog"
            (let [inv ((:spawn! sup) (assoc site :tool-call-id "tc-legacy") {:task "legacy-initial" :role "researcher"})
                  iid (:invocation-id inv)]
              ((:await sup) site {:invocation-ids [iid] :timeout-ms 5000} (constantly false))
              ;; Overwrite effective_role with a pre-Stage-3 JSON snapshot (no :read-only? key).
              (sql store true
                   (fn [{:keys [execute!]}]
                     (execute! "UPDATE subagent_invocations SET effective_role = ? WHERE id = ?"
                               (json/write-str {:id "researcher"
                                                :system-prompt "Legacy researcher"
                                                :denied-tools ["create_text_file"]
                                                :allow-server-tools? true
                                                :max-turns 4})
                               iid)))
              ((:message! sup) app store iid "legacy-followup" {:caller-run-id (:id run) :root-run-id (:id run)})
              ((:await sup) site {:invocation-ids [iid] :timeout-ms 5000} (constantly false))
              ;; The first message in child thread is still "legacy-initial"; check latest recorded tools for it.
              (let [{:keys [tools]} (get @seen-by-label "legacy-initial")]
                (is (contains? tools "read_ok"))
                (is (not (contains? tools "write_implicit"))
                    "Legacy researcher snapshot backfills :read-only? true from current role catalog")
                (is (not (contains? tools "create_text_file")) "Legacy denied-tools still enforced"))
              ;; Removed/missing named role on legacy snapshot fails closed with :forbidden.
              (sql store true
                   (fn [{:keys [execute!]}]
                     (execute! "UPDATE subagent_invocations SET role = ? WHERE id = ?" "removed-role" iid)))
              (is (= :forbidden
                     (try ((:message! sup) app store iid "removed-role-followup" {:caller-run-id (:id run) :root-run-id (:id run)})
                          nil
                          (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
              ;; Unnamed legacy snapshot (role = NULL) under a read-only parent still intersects parent restrictions.
              (let [parent-tid (:child-thread-id inv)
                    _ (sql store true
                           (fn [{:keys [execute!]}]
                             (execute! "UPDATE subagent_invocations SET role = 'researcher' WHERE id = ?" iid)))
                    child-inv ((:spawn! sup) (assoc site :origin-thread-id parent-tid :tool-call-id "tc-unnamed-child")
                               {:task "unnamed-child" :role "verifier"})
                    ciid (:invocation-id child-inv)]
                ((:await sup) site {:invocation-ids [ciid] :timeout-ms 5000} (constantly false))
                (sql store true
                     (fn [{:keys [execute!]}]
                       (execute! "UPDATE subagent_invocations SET role = NULL, effective_role = ? WHERE id = ?"
                                 (json/write-str {:system-prompt "Unnamed legacy child" :max-turns 4})
                                 ciid)))
                ((:message! sup) app store ciid "unnamed-followup" {:caller-run-id (:id run) :root-run-id (:id run)})
                ((:await sup) site {:invocation-ids [ciid] :timeout-ms 5000} (constantly false))
                (let [{:keys [tools]} (get @seen-by-label "unnamed-child")]
                  (is (contains? tools "read_ok"))
                  (is (not (contains? tools "write_implicit"))
                      "Unnamed legacy child under read-only parent must inherit parent :read-only? true")))))

          (testing "non-boolean :read-only? on a tool is rejected at catalog build time"
            (let [bad-handle (attach! {:target :chat/extensions
                                       :extends {:chat/extensions
                                                 {:assoc-unique
                                                  [:bad-ro
                                                   {:tools (fn [_] {"bad_tool" {:description "bad" :read-only? "yes"
                                                                                :invoke! (constantly {:status "succeeded"})}})}]}}})
                  t2 ((ep :threads/new!) store "Bad ro")
                  {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t2) :prompt "Run bad"})]
              (try
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Expected boolean :read-only\?"
                      ((:execute-run! runs) app store run thread {})))
                (finally ((:detach! app) bad-handle)))))
          ((:cancel! runs) app store (:id run)))))))

(deftest spawn-narrows-attachments-outside-write-transaction-and-skips-on-replay
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            sup (ep :subagent/supervisor)
            attachments-api (ep :harness/attachments)
            in-write-tx? (atom false)
            resolve-in-write? (atom [])
            resolve-count (atom 0)
            _ (attach! {:target :threads/sql
                        :transform (fn [orig]
                                     (fn [s write? f]
                                       (if write?
                                         (orig s true
                                               (fn [tx]
                                                 (let [prev @in-write-tx?]
                                                   (reset! in-write-tx? true)
                                                   (try (f tx)
                                                        (finally (reset! in-write-tx? prev))))))
                                         (orig s false f))))})
            _ (attach! {:target :harness/attachments
                        :transform (fn [m]
                                     (update m :resolve-file
                                             (fn [orig]
                                               (fn [ctx st ref]
                                                 (swap! resolve-count inc)
                                                 (swap! resolve-in-write? conj @in-write-tx?)
                                                 (orig ctx st ref)))))})
            _ (attach! {:target :llm/complete!
                        :transform (constantly (constantly {:message {:role "assistant" :content "ok"}}))})
            uploaded ((:upload! attachments-api) app store {:path "notes/brief.txt" :bytes (.getBytes "Brief" "UTF-8")})
            parent ((ep :threads/new!) store "Spawn tx test")
            {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id parent) :prompt "Go"})
            site {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                  :assistant-message-id (:head thread) :tool-call-id "tc-outside-tx"}
            inv1 ((:spawn! sup) site {:task "Inspect brief" :attachments [(:path uploaded)]})]
        ((:await sup) site {:invocation-ids [(:invocation-id inv1)] :timeout-ms 5000} (constantly false))
        (is (= [false] @resolve-in-write?)
            "narrow-attachments must run outside the BEGIN IMMEDIATE write transaction")
        (is (= 1 @resolve-count))
        ;; Replaying the same spawn hits the read-only fast path and never calls :resolve-file again.
        (let [inv2 ((:spawn! sup) site {:task "Inspect brief" :attachments [(:path uploaded)]})]
          (is (true? (:duplicate inv2)))
          (is (= (:invocation-id inv1) (:invocation-id inv2)))
          (is (= 1 @resolve-count)))
        ((:cancel! runs) app store (:id run))))))

(deftest phase2-promoted-artifacts-deferred-delete-and-subdirectory-preservation
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            sup (ep :subagent/supervisor)
            attachments-api (ep :harness/attachments)
            ws-root ((:workspace-root attachments-api) app)
            orig-doc ((:upload! attachments-api) app store
                      {:path "reports/Report.docx" :bytes (.getBytes "v1-orig" "UTF-8")})
            suffixed-doc ((:upload! attachments-api) app store
                          {:path "reports/Report.docx" :bytes (.getBytes "v2-fixed" "UTF-8")
                           :original-path "reports/Report.docx"})]
        (is (= "reports/Report-2.docx" (:path suffixed-doc)))
        (let [artifact (assoc suffixed-doc :bytes (.getBytes "v2-fixed" "UTF-8"))
              promoted ((:prepare-promoted-artifacts sup) app store [artifact])]
          ;; 1. Child suffixed file MUST STILL EXIST after prepare-promoted-artifacts (no eager deletion!)
          (is (.isFile (io/file (.toFile ws-root) "reports/Report-2.docx"))
              "prepare-promoted-artifacts must NOT delete superseded child file before import commits")
          (is (some? ((:resolve-file attachments-api) app store {:uuid (:uuid suffixed-doc)})))
          ;; 2. Subdirectory path MUST be preserved (reports/Report.docx, NOT root Report.docx!)
          (is (= ["reports/Report.docx"] (:logical-names promoted)))
          (is (= "reports/Report.docx" (:path (first (:attachment-paths promoted)))))
          (is (= (:uuid suffixed-doc) (:superseded-uuid (first (:attachment-paths promoted)))))
          (is (= [(:uuid suffixed-doc)] (:superseded-uuids promoted)))

          ;; 3. If with-import! FAILS inside save-tool-result!, superseded child file MUST remain intact!
          (let [fail-called? (atom false)
                h-fail-import
                (attach! {:provides {:documents/with-import!
                                     (fn [_ _ _ _ _]
                                       (reset! fail-called? true)
                                       (throw (ex-info "Simulated disk full" {})))}})
                h-tool
                (attach! {:target :chat/extensions
                          :extends {:chat/extensions
                                    {:assoc-unique
                                     [:promo-fail-test
                                      {:tools (fn [_]
                                                {"emit_promo"
                                                 {:description "promo" :read-only? false
                                                  :invoke! (fn [_ _]
                                                             {:status "succeeded" :stdout "ok" :stderr ""
                                                              :stdout_truncated false :stderr_truncated false
                                                              :attachment-paths (:attachment-paths promoted)})}})}]}}})
                step (atom 0)
                h-llm (attach! {:target :llm/complete!
                                :transform (constantly
                                             (fn [_ _ _]
                                               (if (= 1 (swap! step inc))
                                                 (tool-call-msg "tc-p1" "emit_promo" {:argv []})
                                                 {:message {:role "assistant" :content "done"}})))})]
            (try
              (let [t ((ep :threads/new!) store "Promo fail")
                    {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Promote"})]
                ((:execute-run! runs) app store run thread {})
                (is (true? @fail-called?) "Test must actually reach with-import! failure path")
                (is (.isFile (io/file (.toFile ws-root) "reports/Report-2.docx"))
                    "Superseded child file must survive a failed import without data loss")
                (is (= "v1-orig" (slurp (io/file (.toFile ws-root) "reports/Report.docx") :encoding "UTF-8"))))
              (finally
                ((:detach! app) h-llm)
                ((:detach! app) h-tool)
                ((:detach! app) h-fail-import))))

          ;; 4. When with-import! + save! SUCCEED, target is overwritten at reports/Report.docx
          ;;    and superseded reports/Report-2.docx is cleaned up post-commit!
          (let [h-ok-import
                (attach! {:provides {:documents/with-import!
                                     (fn [ctx _ paths _ save!]
                                       (let [docs (mapv (fn [p]
                                                          ((:upload! attachments-api) ctx store
                                                           {:path (:path p) :name (:name p)
                                                            :bytes (:bytes p) :overwrite? (boolean (:overwrite? p))}))
                                                        paths)]
                                         (save! docs)))}})
                h-tool
                (attach! {:target :chat/extensions
                          :extends {:chat/extensions
                                    {:assoc-unique
                                     [:promo-ok-test
                                      {:tools (fn [_]
                                                {"emit_promo"
                                                 {:description "promo" :read-only? false
                                                  :invoke! (fn [_ _]
                                                             {:status "succeeded" :stdout "ok" :stderr ""
                                                              :stdout_truncated false :stderr_truncated false
                                                              :attachment-paths (:attachment-paths promoted)})}})}]}}})
                step (atom 0)
                h-llm (attach! {:target :llm/complete!
                                :transform (constantly
                                             (fn [_ _ _]
                                               (if (= 1 (swap! step inc))
                                                 (tool-call-msg "tc-p2" "emit_promo" {:argv []})
                                                 {:message {:role "assistant" :content "done"}})))})]
            (try
              (let [t ((ep :threads/new!) store "Promo ok")
                    {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Promote"})]
                ((:execute-run! runs) app store run thread {})
                (is (= "v2-fixed" (slurp (io/file (.toFile ws-root) "reports/Report.docx") :encoding "UTF-8")))
                (is (not (.exists (io/file (.toFile ws-root) "reports/Report-2.docx")))
                    "Superseded child file must be deleted post-commit once replacement succeeds"))
              (finally
                ((:detach! app) h-llm)
                ((:detach! app) h-tool)
                ((:detach! app) h-ok-import)))))))))

(deftest phase2-spawn-with-import-runs-outside-sqlite-write-lock
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            sup (ep :subagent/supervisor)
            attachments-api (ep :harness/attachments)
            in-write-tx? (atom false)
            import-saw-write? (atom nil)
            import-entered (CountDownLatch. 1)
            import-release (CountDownLatch. 1)]
        (attach! {:target :threads/sql
                  :transform (fn [orig]
                               (fn [s write? f]
                                 (if write?
                                   (orig s true
                                         (fn [tx]
                                           (let [prev @in-write-tx?]
                                             (reset! in-write-tx? true)
                                             (try (f tx)
                                                  (finally (reset! in-write-tx? prev))))))
                                   (orig s false f))))})
        (attach! {:provides {:documents/with-import!
                             (fn [ctx _ paths _ save!]
                               (reset! import-saw-write? @in-write-tx?)
                               (.countDown import-entered)
                               (.await import-release 5 TimeUnit/SECONDS)
                               (let [docs (mapv #((:upload! attachments-api) ctx store %) paths)]
                                 (save! docs)))}})
        (attach! {:target :llm/complete!
                  :transform (constantly (constantly {:message {:role "assistant" :content "ok"}}))})
        (let [parent ((ep :threads/new!) store "Spawn import lock")
              {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id parent) :prompt "Go"})
              site {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                    :assistant-message-id (:head thread) :tool-call-id "tc-seed-outside-tx"}
              spawn-fut (future
                          ((:spawn! sup) site {:task "Inspect seed"
                                               :seed-artifacts [{:name "seed.txt" :bytes (.getBytes "seed-data" "UTF-8")}]}))]
          (try
            (is (.await import-entered 2 TimeUnit/SECONDS))
            (is (false? @import-saw-write?)
                "spawn! must invoke with-import! OUTSIDE SQLite BEGIN IMMEDIATE write transaction")
            ;; Concurrent SQLite writer must succeed immediately while with-import! is running
            (let [other ((ep :threads/new!) store "Concurrent write during seed import")]
              (is (pos-int? (:id other))))
            (.countDown import-release)
            (let [inv @spawn-fut]
              ((:await sup) site {:invocation-ids [(:invocation-id inv)] :timeout-ms 5000} (constantly false))
              (is (= "queued" (:status inv))))
            (finally
              (.countDown import-release)
              ((:cancel! runs) app store (:id run)))))))))

(deftest subagent-artifact-apis-descendant-budget-in-tx-and-submit-fail-event
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach! resource-value close!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            sql (ep :threads/sql)
            sup (ep :subagent/supervisor)
            att (ep :harness/attachments)
            runs (ep :harness/runs)
            events (ep :harness/events)]
        (try
          (attach! {:target :llm/complete!
                    :transform (constantly (fn [_ _ _] {:message {:role "assistant" :content "ok"}}))})
          (testing "read-child-artifacts preserves byte-bearing contract while list-child-artifacts stays metadata-only"
            (let [child ((ep :threads/new!) store "Child artifacts" {:kind "subagent" :visibility "subagent"})
                  uploaded ((:upload! att) app store {:path "reports/brief.txt"
                                                      :content-type "text/plain"
                                                      :bytes (.getBytes "Brief body" "UTF-8")})
                  rehomed ((:upload! att) app store {:path "reports/draft-2.txt"
                                                     :original-path "reports/draft.txt"
                                                     :content-type "text/plain"
                                                     :bytes (.getBytes "Draft body" "UTF-8")})
                  t1 ((ep :threads/append!) store child {:message {:role "user" :content "Write brief"}})
                  t2 ((ep :threads/append!) store t1 {:message {:role "assistant" :content ""
                                                                :tool_calls [{:id "tc-1" :type "function"
                                                                              :function {:name "save_doc" :arguments "{}"}}]}})
                  _ ((ep :threads/append!) store t2 {:message {:role "tool" :tool_call_id "tc-1" :content "{\"status\":\"succeeded\"}"}
                                                     :attachments [uploaded rehomed]})
                  ;; 1. Existing byte-bearing read-child-artifacts returns :bytes on EVERY artifact (including in-place)
                  full-artifacts ((:read-child-artifacts sup) app store (:id child))
                  ;; 2. Metadata-only list-child-artifacts returns no :bytes and enables streaming :source-ref promotion
                  meta-artifacts ((:list-child-artifacts sup) app store (:id child))
                  promoted ((:prepare-promoted-artifacts sup) app store meta-artifacts)]
              (is (= 2 (count full-artifacts)))
              (is (every? #(bytes? (:bytes %)) full-artifacts)
                  "read-child-artifacts must preserve its byte-bearing contract for all artifacts")
              (is (= 2 (count meta-artifacts)))
              (is (every? #(nil? (:bytes %)) meta-artifacts)
                  "list-child-artifacts must not buffer file bytes in RAM")
              (is (= 1 (count (:existing-attachments promoted))))
              (is (= 1 (count (:attachment-paths promoted))))
              (is (nil? (:bytes (first (:attachment-paths promoted))))
                  "Copied artifacts from list-child-artifacts should use streaming :source-ref rather than eager :bytes")
              (is (= (:uuid rehomed) (get-in (first (:attachment-paths promoted)) [:source-ref :uuid])))))

          (testing "max-descendants is enforced atomically across two spawns inside a single SQLite write transaction"
            (attach! {:target :settings/get
                      :transform (fn [orig] (fn [ctx] (assoc (orig ctx) :subagents/max-descendants 1)))})
            (let [parent ((ep :threads/new!) store "Budget tx parent")
                  {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id parent) :prompt "Budget"})
                  site-1 {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                          :assistant-message-id (:head thread) :tool-call-id "tc-b1"}
                  site-2 {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                          :assistant-message-id (:head thread) :tool-call-id "tc-b2"}
                  first-inv (volatile! nil)]
              (sql store true
                   (fn [_tx]
                     (let [r1 ((:spawn! sup) site-1 {:task "First child"})]
                       (vreset! first-inv (:invocation-id r1))
                       (is (= "queued" (:status r1)))
                       (let [err (try ((:spawn! sup) site-2 {:task "Second child exceeds budget"})
                                      nil
                                      (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                         (is (= :budget-exceeded (:reason err))
                             "Second spawn inside the same writer must hit :budget-exceeded")))))
              ;; Await completion of the spawned child before shutting down the executor below.
              (let [awaited ((:await sup) site-1 {:invocation-ids [@first-inv] :timeout-ms 5000} (constantly false))]
                (is (= "completed" (:status awaited))
                    "Child await must complete before shutting down executor")
                (is (= "completed" (get-in awaited [:results 0 :status]))
                    "First child invocation must reach completed status"))
              (is (= 1 (count ((:list-graph sup) app store (:id parent)))))))

          (testing "subagent worker submission failure atomically fails run + invocation and records run.failed event"
            (let [parent ((ep :threads/new!) store "Submit fail parent")
                  {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id parent) :prompt "Go"})
                  site {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                        :assistant-message-id (:head thread) :tool-call-id "tc-submit-fail"}
                  ^java.util.concurrent.ExecutorService exec (:executor (resource-value :llm.subagents/executor))]
              (.shutdownNow exec)
              (is (.awaitTermination exec 5 java.util.concurrent.TimeUnit/SECONDS)
                  "Subagent executor must terminate cleanly before submit-failure check")
              (is (thrown? java.util.concurrent.RejectedExecutionException
                    ((:spawn! sup) site {:task "Will fail submit"})))
              (let [invs ((:list-graph sup) app store (:id parent))
                    inv (first invs)
                    child-run ((:get runs) app store (:run-id inv))
                    ev-types (set (map :type ((:since events) app store 0 {:run-id (:run-id inv)})))]
                (is (= "failed" (:status inv)))
                (is (= "failed" (:status child-run)))
                (is (contains? ev-types "run.failed"))
                (is (contains? ev-types "subagent.failed")))))
          (finally
            (close!)))))))

(deftest terminal-write-retry-queued-cancel-and-on-attachments-committed
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach! close!] :as app} (subagent-app dir)
            store ((ep :threads/store) app)
            runs (ep :harness/runs)
            sup (ep :subagent/supervisor)
            sql (ep :threads/sql)]
        (try
          (testing "P1-2: transient DB failure during completed terminal write retries and preserves completed (never failed)"
            (let [fail-once? (atom true)
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [_ _ _]
                                                 {:message {:role "assistant" :content "Child completed cleanly."}
                                                  :finish-reason "stop"}))})
                  h-sql (attach! {:target :threads/sql
                                  :transform (fn [orig]
                                               (fn [s write? tx-fn]
                                                 (orig s write?
                                                       (fn [{:keys [execute!] :as tx}]
                                                         (tx-fn (assoc tx :execute!
                                                                       (fn [q & params]
                                                                         (when (and write?
                                                                                    (str/includes? q "UPDATE subagent_invocations")
                                                                                    (= "completed" (first params))
                                                                                    (compare-and-set! fail-once? true false))
                                                                           (throw (ex-info "Transient SQLITE_BUSY" {:reason :busy})))
                                                                         (apply execute! q params))))))))})
                  parent ((ep :threads/new!) store "Terminal retry parent")
                  {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id parent) :prompt "Go"})
                  site {:context app :store store :origin-thread-id (:id parent) :parent-run-id (:id run)
                        :assistant-message-id (:head thread) :tool-call-id "tc-retry"}]
              (try
                (let [spawned ((:spawn! sup) site {:task "Complete cleanly"})
                      awaited ((:await sup) site {:invocation-ids [(:invocation-id spawned)] :timeout-ms 5000} (constantly false))
                      inv ((:get-invocation sup) app store (:invocation-id spawned))
                      child-run ((:get runs) app store (:run-id spawned))]
                  (is (false? @fail-once?) "Injected transient terminal write failure must have fired")
                  (is (= "completed" (:status awaited)))
                  (is (= "completed" (:status inv))
                      "Transient terminal write failure must NOT reclassify child invocation to failed")
                  (is (= "completed" (:status child-run))
                      "Transient terminal write failure must NOT leave run active or failed"))
                (finally
                  ((:detach! app) h-sql)
                  ((:detach! app) h-llm)))))

          (testing "P1-3: queued foreign runs/cancel! atomically marks matching subagent invocation cancelled"
            (let [parent ((ep :threads/new!) store "Queued cancel parent")
                  parent2 ((ep :threads/append!) store parent {:message {:role "user" :content "Spawn"}})
                  child ((ep :threads/new!) store "Queued cancel child")
                  {:keys [run]} ((:admit! runs) app store {:thread-id (:id child) :prompt "Queued child" :kind "subagent"})
                  inv-id (str (java.util.UUID/randomUUID))]
              (sql store true
                   (fn [{:keys [execute!]}]
                     (execute! "INSERT INTO subagent_invocations
                                (id, origin_thread_id, parent_run_id, assistant_message_id, tool_call_id, child_thread_id, initial_run_id, role, status, depth, created_at)
                                VALUES (?, ?, ?, ?, 'tc-qc-1', ?, ?, 'worker', 'queued', 1, '2026-01-01T00:00:00Z')"
                               inv-id (:id parent2) (:id run) (:head parent2) (:id child) (:id run))))
              (is (true? ((:cancel! runs) app store (:id run) {:cascade? false})))
              (is (= "stopped" (:status ((:get runs) app store (:id run)))))
              (is (= "cancelled" (:status ((:get-invocation sup) app store inv-id)))
                  "Queued run cancellation must atomically mark matching invocation cancelled")))

          (testing "#172: :on-attachments-committed runs only after committed tool save and is stripped from persisted result"
            (let [att (ep :harness/attachments)
                  uploaded ((:upload! att) app store {:path "cb/draft.txt"
                                                      :content-type "text/plain"
                                                      :bytes (.getBytes "draft" "UTF-8")})
                  committed-calls (atom [])
                  failed-calls (atom [])
                  call-n (atom 0)
                  h-ext (attach! {:target :chat/extensions
                                  :extends
                                  {:chat/extensions
                                   {:assoc-unique
                                    [:test-commit-cb
                                     {:tools
                                      (fn [_]
                                        {"emit_doc"
                                         {:description "Emit a test attachment with commit callback"
                                          :read-only? true
                                          :typed-args? true
                                          :arguments [{:name "mode" :type :string :description "ok or fail"}]
                                          :invoke! (fn [{:keys [mode]} _]
                                                     {:status "succeeded"
                                                      :stdout "ok"
                                                      :stderr ""
                                                      :stdout_truncated false
                                                      :stderr_truncated false
                                                      :existing-attachments [uploaded]
                                                      :on-attachments-committed
                                                      (fn [docs]
                                                        (if (= "ok" mode)
                                                          (swap! committed-calls conj docs)
                                                          (swap! failed-calls conj docs)))})}})}]}}})
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [_ _ _]
                                                 (if (= 1 (swap! call-n inc))
                                                   {:message {:role "assistant"
                                                              :tool_calls [{:id "tc-cb-1" :type "function"
                                                                            :function {:name "emit_doc"
                                                                                       :arguments "{\"mode\":\"ok\"}"}}]}
                                                    :finish-reason "tool_calls"}
                                                   {:message {:role "assistant" :content "Done."}
                                                    :finish-reason "stop"})))})]
              (try
                (let [t ((ep :threads/new!) store "Callback thread")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Run emit_doc"})
                      res ((:execute-run! runs) app store run thread {})
                      hist ((ep :threads/history) store (:thread res))
                      tool-msg (some #(when (= "tool" (get-in % [:message :role])) (:message %)) hist)]
                  (is (= 1 (count @committed-calls)))
                  (is (= ["draft.txt"] (mapv :name (first @committed-calls))))
                  (is (every? #(string? (:uuid %)) (first @committed-calls)))
                  (is (not (str/includes? (str (:content tool-msg)) "on-attachments-committed"))
                      ":on-attachments-committed must be stripped before persisting tool JSON"))
                ;; Now verify callback does NOT fire when save-tool-result! fails/throws.
                (reset! call-n 0)
                (let [h-llm2 (attach! {:target :llm/complete!
                                       :transform (constantly
                                                    (fn [_ _ _]
                                                      {:message {:role "assistant"
                                                                 :tool_calls [{:id "tc-cb-2" :type "function"
                                                                               :function {:name "emit_doc"
                                                                                          :arguments "{\"mode\":\"fail\"}"}}]}
                                                       :finish-reason "tool_calls"}))})
                      h-fail-save (attach! {:target :threads/append!
                                            :transform (fn [orig]
                                                         (fn [s tr entry]
                                                           (if (= "tool" (get-in entry [:message :role]))
                                                             (throw (ex-info "save-boom" {}))
                                                             (orig s tr entry))))})]
                  (try
                    (let [t2 ((ep :threads/new!) store "Callback fail thread")
                          {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t2) :prompt "Run fail"})]
                      (is (thrown? Exception ((:execute-run! runs) app store run thread {})))
                      (is (empty? @failed-calls)
                          ":on-attachments-committed must NOT fire when save-tool-result! throws"))
                    (finally
                      ((:detach! app) h-fail-save)
                      ((:detach! app) h-llm2))))
                ;; B9 additions: canonical SQLite UUID, outermost commit only, skipped on import failure/empty, exception-safe.
                (let [canonical-doc ((:upload! att) app store {:path "cb/canon.txt"
                                                               :content-type "text/plain"
                                                               :bytes (.getBytes "canonical" "UTF-8")})
                      b9-calls (atom [])
                      b9-notifies (atom [])
                      b9-mode (atom :canonical)
                      b9-turn (atom 0)
                      h-ext-b9 (attach! {:target :chat/extensions
                                         :extends
                                         {:chat/extensions
                                          {:assoc-unique
                                           [:test-b9-cb
                                            {:tools
                                             (fn [_]
                                               {"emit_b9"
                                                {:description "Test B9 attachment callback invariants"
                                                 :read-only? true
                                                 :typed-args? true
                                                 :arguments []
                                                 :invoke! (fn [_ _]
                                                            (case @b9-mode
                                                              :canonical
                                                              {:status "succeeded" :stdout "ok" :stderr ""
                                                               :stdout_truncated false :stderr_truncated false
                                                               :existing-attachments [(assoc canonical-doc :uuid "stale-unlinked-uuid")]
                                                               :on-attachments-committed #(swap! b9-calls conj %)}
                                                              :empty
                                                              {:status "succeeded" :stdout "ok" :stderr ""
                                                               :stdout_truncated false :stderr_truncated false
                                                               :on-attachments-committed #(swap! b9-calls conj %)}
                                                              :import-fail
                                                              {:status "succeeded" :stdout "ok" :stderr ""
                                                               :stdout_truncated false :stderr_truncated false
                                                               :attachment-paths ["/definitely/missing/file.txt"]
                                                               :on-attachments-committed #(swap! b9-calls conj %)}
                                                              :throw-cb
                                                              {:status "succeeded" :stdout "ok" :stderr ""
                                                               :stdout_truncated false :stderr_truncated false
                                                               :existing-attachments [canonical-doc]
                                                               :on-attachments-committed (fn [docs]
                                                                                           (swap! b9-calls conj docs)
                                                                                           (throw (RuntimeException. "callback-boom")))}))}})}]}}})
                      h-llm-b9 (attach! {:target :llm/complete!
                                         :transform (constantly
                                                      (fn [_ _ _]
                                                        (if (= 1 (swap! b9-turn inc))
                                                          {:message {:role "assistant"
                                                                     :tool_calls [{:id (str "tc-b9-" (java.util.UUID/randomUUID))
                                                                                   :type "function"
                                                                                   :function {:name "emit_b9" :arguments "{}"}}]}
                                                           :finish-reason "tool_calls"}
                                                          {:message {:role "assistant" :content "All done."}
                                                           :finish-reason "stop"})))})]
                  (try
                    ;; 1. Canonical SQLite UUID substituted for stale input UUID.
                    (reset! b9-calls [])
                    (reset! b9-turn 0)
                    (reset! b9-mode :canonical)
                    (let [t3 ((ep :threads/new!) store "B9 canon")
                          {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t3) :prompt "Canon"})]
                      ((:execute-run! runs) app store run thread {})
                      (is (= 1 (count @b9-calls)))
                      (is (= [(:uuid canonical-doc)] (mapv :uuid (first @b9-calls)))
                          "Callback must receive canonical SQLite-committed UUID, not stale submitted UUID"))
                    ;; 2. Skipped when zero attachments.
                    (reset! b9-calls [])
                    (reset! b9-turn 0)
                    (reset! b9-mode :empty)
                    (let [t4 ((ep :threads/new!) store "B9 empty")
                          {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t4) :prompt "Empty"})]
                      ((:execute-run! runs) app store run thread {})
                      (is (empty? @b9-calls) "Callback must NOT fire for zero-attachment tool result"))
                    ;; 3. Skipped when import fails (saved failed tool result).
                    (reset! b9-calls [])
                    (reset! b9-turn 0)
                    (reset! b9-mode :import-fail)
                    (let [t5 ((ep :threads/new!) store "B9 import-fail")
                          {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t5) :prompt "FailImport"})]
                      ((:execute-run! runs) app store run thread {})
                      (is (empty? @b9-calls) "Callback must NOT fire after failed attachment import"))
                    ;; 4. Callback exception does NOT skip notification or fail the run.
                    (reset! b9-calls [])
                    (reset! b9-notifies [])
                    (reset! b9-turn 0)
                    (reset! b9-mode :throw-cb)
                    (let [t6 ((ep :threads/new!) store "B9 throw-cb")
                          {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t6) :prompt "ThrowCb"})
                          res ((:execute-run! runs) app store run thread {:notify! #(swap! b9-notifies conj %)})]
                      (is (= "completed" (get-in res [:run :status])))
                      (is (= 1 (count @b9-calls)))
                      (is (some #(= :tool (:type %)) @b9-notifies)
                          "Throwing :on-attachments-committed must not prevent tool notification or fail run"))
                    ;; 5. Rolled-back outer SQL tx skips callback (fires only on outermost commit).
                    (reset! b9-calls [])
                    (reset! b9-turn 0)
                    (reset! b9-mode :canonical)
                    (let [t7 ((ep :threads/new!) store "B9 outer-rb")
                          {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t7) :prompt "OuterRb"})]
                      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"outer-b9-rollback"
                            (sql store true
                                 (fn [_]
                                   ((:execute-run! runs) app store run thread {})
                                   (throw (ex-info "outer-b9-rollback" {}))))))
                      (is (empty? @b9-calls)
                          ":on-attachments-committed must NOT fire when enclosing outer SQL tx rolls back"))
                    (finally
                      ((:detach! app) h-llm-b9)
                      ((:detach! app) h-ext-b9))))
                (finally
                  ((:detach! app) h-llm)
                  ((:detach! app) h-ext)))))

          (testing "P1 API compat: 3-arg :on-terminal-in-tx! continues to work on execute-run!"
            (let [seen (atom nil)
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [_ _ _]
                                                 {:message {:role "assistant" :content "Three arg ok"}
                                                  :finish-reason "stop"}))})]
              (try
                (let [t ((ep :threads/new!) store "Three-arg terminal")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Hi"})
                      res ((:execute-run! runs) app store run thread
                           {:on-terminal-in-tx! (fn [_tx st err] (reset! seen [st err]))})]
                  (is (= "completed" (get-in res [:run :status])))
                  (is (= ["completed" nil] @seen)))
                (finally ((:detach! app) h-llm)))))

          (testing "P1-2 foreground: transient completion-write failure retries and does not strand run in running"
            (let [fail-once? (atom true)
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [_ _ _]
                                                 {:message {:role "assistant" :content "FG completed"}
                                                  :finish-reason "stop"}))})
                  h-sql (attach! {:target :threads/sql
                                  :transform (fn [orig]
                                               (fn [s write? f]
                                                 (if-not write?
                                                   (orig s write? f)
                                                   (orig s true
                                                         (fn [{:keys [execute!] :as tx}]
                                                           (f (assoc tx :execute!
                                                                     (fn [q & params]
                                                                       (when (and (string? q)
                                                                                  (str/includes? q "UPDATE runs SET status=?")
                                                                                  (= "completed" (first params))
                                                                                  (compare-and-set! fail-once? true false))
                                                                         (throw (ex-info "transient-fg-busy" {:reason :busy})))
                                                                       (apply execute! q params)))))))))})]
              (try
                (let [t ((ep :threads/new!) store "FG retry thread")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Finish"})
                      observer-events (atom [])
                      res ((:execute-run! runs) app store run thread
                           {:on-finish! #(swap! observer-events conj %)})]
                  (is (= "completed" (get-in res [:run :status])))
                  (is (= "completed" (:status ((:get runs) app store (:id run))))
                      "Foreground run with ordinary :on-finish! observer must still retry transient completion write failure")
                  (is (= ["completed"] (mapv :status @observer-events))))
                (finally
                  ((:detach! app) h-sql)
                  ((:detach! app) h-llm)))))

          (testing "P1-3: stop-matching-invocations-in-tx! propagates real SQL errors and rejects unrelated archive table names"
            (let [t ((ep :threads/new!) store "P1-3 thread")
                  {:keys [run]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Queued"})
                  h-sql (attach! {:target :threads/sql
                                  :transform (fn [orig]
                                               (fn [s write? f]
                                                 (if-not write?
                                                   (orig s write? f)
                                                   (orig s true
                                                         (fn [{:keys [query] :as tx}]
                                                           (f (assoc tx :query
                                                                     (fn [q & params]
                                                                       (when (and (string? q)
                                                                                  (str/includes? q "FROM subagent_invocations"))
                                                                         (throw (ex-info "no such table: main.subagent_invocations_archive" {})))
                                                                       (apply query q params)))))))))})]
              (try
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"subagent_invocations_archive"
                      ((:cancel! runs) app store (:id run))))
                (is (= "queued" (:status ((:get runs) app store (:id run))))
                    "Unrelated no-such-table error must NOT be misclassified as missing subagent_invocations")
                (finally ((:detach! app) h-sql)))))

          (testing "B8 #231: mismatched :expected-stream-version on :existing-attachments fails closed instead of promoting mutated file"
            (let [att (ep :harness/attachments)
                  doc ((:upload! att) app store {:path "b8/reviewed.txt"
                                                 :content-type "text/plain"
                                                 :bytes (.getBytes "reviewed v1" "UTF-8")})
                  opened ((:open-content att) app store {:uuid (:uuid doc)})
                  stale-sv (:stream-version opened)
                  cb-calls (atom 0)
                  turn-n (atom 0)
                  _ ((:upload! att) app store {:path "b8/reviewed.txt"
                                               :overwrite? true
                                               :content-type "text/plain"
                                               :bytes (.getBytes "mutated v2 after review!" "UTF-8")})
                  h-ext (attach! {:target :chat/extensions
                                  :extends
                                  {:chat/extensions
                                   {:assoc-unique
                                    [:test-b8-sv
                                     {:tools
                                      (fn [_]
                                        {"promote_stale"
                                         {:description "Try promoting a file with stale expected-stream-version"
                                          :read-only? true
                                          :typed-args? true
                                          :arguments []
                                          :invoke! (fn [_ _]
                                                     {:status "succeeded" :stdout "ok" :stderr ""
                                                      :stdout_truncated false :stderr_truncated false
                                                      :existing-attachments [(assoc doc :expected-stream-version stale-sv)]
                                                      :on-attachments-committed (fn [_] (swap! cb-calls inc))})}})}]}}})
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [_ _ _]
                                                 (if (= 1 (swap! turn-n inc))
                                                   {:message {:role "assistant"
                                                              :tool_calls [{:id "tc-b8-1" :type "function"
                                                                            :function {:name "promote_stale" :arguments "{}"}}]}
                                                    :finish-reason "tool_calls"}
                                                   {:message {:role "assistant" :content "Done."}
                                                    :finish-reason "stop"})))})]
              (try
                (let [t ((ep :threads/new!) store "B8 stale sv")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Promote"})
                      res ((:execute-run! runs) app store run thread {})
                      hist ((ep :threads/history) store (:thread res))
                      tool-msg (some #(when (= "tool" (get-in % [:message :role])) (:message %)) hist)]
                  (is (zero? @cb-calls)
                      "Stale :expected-stream-version must fail closed without firing :on-attachments-committed")
                  (is (str/includes? (str (:content tool-msg)) "changed after review")))
                (finally
                  ((:detach! app) h-llm)
                  ((:detach! app) h-ext)))))

          (testing "P1-5: child completion never invokes :threads/history inside BEGIN IMMEDIATE even on stale head"
            (let [in-writer? (atom false)
                  history-in-writer? (atom false)
                  h-sql (attach! {:target :threads/sql
                                  :transform (fn [orig]
                                               (fn [s write? f]
                                                 (if-not write?
                                                   (orig s write? f)
                                                   (orig s true
                                                         (fn [tx]
                                                           (let [prev @in-writer?]
                                                             (reset! in-writer? true)
                                                             (try (f tx)
                                                                  (finally (reset! in-writer? prev)))))))))})
                  h-hist (attach! {:target :threads/history
                                   :transform (fn [orig]
                                                (fn [s tr]
                                                  (when @in-writer?
                                                    (reset! history-in-writer? true))
                                                  (orig s tr)))})
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [_ _ _]
                                                 {:message {:role "assistant" :content "Child projected cleanly"}
                                                  :finish-reason "stop"}))})]
              (try
                (let [origin ((ep :threads/new!) store "P1-5 origin")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id origin) :prompt "Parent"})
                      site {:context app
                            :store store
                            :origin-thread-id (:id origin)
                            :parent-run-id (:id run)
                            :assistant-message-id (:head thread)
                            :tool-call-id "tc-p15-1"}
                      spawned ((:spawn! sup) site {:role "researcher" :task "Do quick task"})
                      awaited ((:await sup) site {:invocation-ids [(:invocation-id spawned)] :timeout-ms 5000} (constantly false))]
                  (is (= "completed" (get-in awaited [:results 0 :status])))
                  (is (false? @history-in-writer?)
                      ":threads/history must NEVER be called while inside BEGIN IMMEDIATE"))
                (finally
                  ((:detach! app) h-llm)
                  ((:detach! app) h-hist)
                  ((:detach! app) h-sql)))))

          (testing "Platform P1 #5: descendant cancel marks child control stopped BEFORE blocked subagent.cancelled subscriber"
            (let [events (ep :harness/events)
                  child-started (java.util.concurrent.CountDownLatch. 1)
                  sub-entered (java.util.concurrent.CountDownLatch. 1)
                  release-sub (java.util.concurrent.CountDownLatch. 1)
                  child-stopped-at-sub (atom nil)
                  child-stopped-fn (atom nil)
                  event-order (atom [])
                  unsub ((:subscribe events)
                         {:store store
                          :on-event (fn [ev]
                                      (when (#{"run.cancelling" "subagent.cancelled"} (:type ev))
                                        (swap! event-order conj (:type ev)))
                                      (when (= "subagent.cancelled" (:type ev))
                                        (when-let [sf @child-stopped-fn]
                                          (reset! child-stopped-at-sub (sf)))
                                        (.countDown sub-entered)
                                        (.await release-sub 3 java.util.concurrent.TimeUnit/SECONDS)))})
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [ctx _ _]
                                                 (let [stopped? (atom false)]
                                                   (reset! child-stopped-fn #(deref stopped?))
                                                   ((:chat/with-cancel ctx)
                                                    #(reset! stopped? true)
                                                    (fn []
                                                      (.countDown child-started)
                                                      (.await release-sub 3 java.util.concurrent.TimeUnit/SECONDS)
                                                      (throw (ex-info "stopped" {:reason :stopped})))))))})]
              (try
                (let [origin ((ep :threads/new!) store "Cascade order origin")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id origin) :prompt "Parent"})
                      _ (sql store true (fn [{:keys [execute!]}]
                                          (execute! "UPDATE runs SET status = 'running' WHERE id = ?" (:id run))))
                      site {:context app
                            :store store
                            :origin-thread-id (:id origin)
                            :parent-run-id (:id run)
                            :assistant-message-id (:head thread)
                            :tool-call-id "tc-plat5-1"}
                      _ ((:spawn! sup) site {:role "researcher" :task "Hold child"})
                      _ (is (.await child-started 3 java.util.concurrent.TimeUnit/SECONDS))
                      cancel-fut (future ((:cancel! runs) app store (:id run)))]
                  (is (.await sub-entered 3 java.util.concurrent.TimeUnit/SECONDS))
                  (is (true? (some? @child-stopped-fn)))
                  ;; Allow asynchronous cancel hook dispatch a tiny moment to flip the hook atom.
                  (let [deadline (+ (System/currentTimeMillis) 1000)]
                    (while (and (not @child-stopped-at-sub)
                                (not (@child-stopped-fn))
                                (< (System/currentTimeMillis) deadline))
                      (Thread/sleep 10)))
                  (is (true? (@child-stopped-fn))
                      "Descendant local cancel hook must be dispatched BEFORE blocked subagent.cancelled subscriber unblocks")
                  (is (= "run.cancelling" (first @event-order))
                      "Parent run.cancelling must be delivered BEFORE descendant subagent.cancelled")
                  (.countDown release-sub)
                  @cancel-fut)
                (finally
                  (.countDown release-sub)
                  (unsub)
                  ((:detach! app) h-llm)))))

          (testing "Platform P1 #5: slow parent subscriber (>350ms) STILL delivers parent run.cancelling before child run.stopped to later subscriber"
            (let [events (ep :harness/events)
                  child-started (java.util.concurrent.CountDownLatch. 1)
                  sub2-events (atom [])
                  child-stopped-seen (java.util.concurrent.CountDownLatch. 1)
                  parent-run-id-ref (atom nil)
                  child-run-id-ref (atom nil)
                  unsub1 ((:subscribe events)
                          {:store store
                           :on-event (fn [ev]
                                       (when (and (= "run.cancelling" (:type ev))
                                                  (= @parent-run-id-ref (:run-id ev)))
                                         ;; Block well past the old 250ms timeout!
                                         (Thread/sleep 400)))})
                  unsub2 ((:subscribe events)
                          {:store store
                           :on-event (fn [ev]
                                       (when (or (and (= "run.cancelling" (:type ev))
                                                      (= @parent-run-id-ref (:run-id ev)))
                                                 (and (= "run.stopped" (:type ev))
                                                      (= @child-run-id-ref (:run-id ev))))
                                         (swap! sub2-events conj [(:type ev) (:run-id ev)])
                                         (when (= "run.stopped" (:type ev))
                                           (.countDown child-stopped-seen))))})
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [ctx _ _]
                                                 (let [p (promise)]
                                                   ((:chat/with-cancel ctx)
                                                    #(deliver p :stopped)
                                                    (fn []
                                                      (.countDown child-started)
                                                      (deref p 3000 :timeout)
                                                      (throw (ex-info "stopped" {:reason :stopped})))))))})]
              (try
                (let [origin ((ep :threads/new!) store "Slow sub cascade")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id origin) :prompt "Parent"})
                      _ (reset! parent-run-id-ref (:id run))
                      _ (sql store true (fn [{:keys [execute!]}]
                                          (execute! "UPDATE runs SET status = 'running' WHERE id = ?" (:id run))))
                      site {:context app
                            :store store
                            :origin-thread-id (:id origin)
                            :parent-run-id (:id run)
                            :assistant-message-id (:head thread)
                            :tool-call-id "tc-plat5-slow"}
                      spawned ((:spawn! sup) site {:role "researcher" :task "Exit fast on cancel"})
                      _ (reset! child-run-id-ref (:run-id spawned))
                      _ (is (.await child-started 3 java.util.concurrent.TimeUnit/SECONDS))]
                  ((:cancel! runs) app store (:id run))
                  (is (.await child-stopped-seen 3 java.util.concurrent.TimeUnit/SECONDS))
                  (is (= [["run.cancelling" (:id run)] ["run.stopped" (:run-id spawned)]]
                         @sub2-events)
                      "Later subscriber must STILL receive parent run.cancelling BEFORE child run.stopped even when subscriber 1 blocks >350ms"))
                (finally
                  (unsub2)
                  (unsub1)
                  ((:detach! app) h-llm)))))

          (testing "Platform P1 #5: second concurrent parent cancel does NOT clobber first active parent fanout barrier"
            (let [events (ep :harness/events)
                  child-started (java.util.concurrent.CountDownLatch. 1)
                  sub1-entered (java.util.concurrent.CountDownLatch. 1)
                  release-sub1 (java.util.concurrent.CountDownLatch. 1)
                  child-stopped-seen (java.util.concurrent.CountDownLatch. 1)
                  sub2-events (atom [])
                  parent-run-id-ref (atom nil)
                  child-run-id-ref (atom nil)
                  unsub1 ((:subscribe events)
                          {:store store
                           :on-event (fn [ev]
                                       (when (and (= "run.cancelling" (:type ev))
                                                  (= @parent-run-id-ref (:run-id ev)))
                                         (.countDown sub1-entered)
                                         (.await release-sub1 3 java.util.concurrent.TimeUnit/SECONDS)))})
                  unsub2 ((:subscribe events)
                          {:store store
                           :on-event (fn [ev]
                                       (when (or (and (= "run.cancelling" (:type ev))
                                                      (= @parent-run-id-ref (:run-id ev)))
                                                 (and (= "run.stopped" (:type ev))
                                                      (= @child-run-id-ref (:run-id ev))))
                                         (swap! sub2-events conj [(:type ev) (:run-id ev)])
                                         (when (= "run.stopped" (:type ev))
                                           (.countDown child-stopped-seen))))})
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [ctx _ _]
                                                 (let [p (promise)]
                                                   ((:chat/with-cancel ctx)
                                                    #(deliver p :stopped)
                                                    (fn []
                                                      (.countDown child-started)
                                                      (deref p 3000 :timeout)
                                                      (throw (ex-info "stopped" {:reason :stopped})))))))})]
              (try
                (let [origin ((ep :threads/new!) store "Double cancel barrier")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id origin) :prompt "Parent"})
                      _ (reset! parent-run-id-ref (:id run))
                      _ (sql store true (fn [{:keys [execute!]}]
                                          (execute! "UPDATE runs SET status = 'running' WHERE id = ?" (:id run))))
                      site {:context app
                            :store store
                            :origin-thread-id (:id origin)
                            :parent-run-id (:id run)
                            :assistant-message-id (:head thread)
                            :tool-call-id "tc-plat5-double"}
                      spawned ((:spawn! sup) site {:role "researcher" :task "Exit on cancel"})
                      _ (reset! child-run-id-ref (:run-id spawned))
                      _ (is (.await child-started 3 java.util.concurrent.TimeUnit/SECONDS))
                      cancel1 (future ((:cancel! runs) app store (:id run)))]
                  (is (.await sub1-entered 3 java.util.concurrent.TimeUnit/SECONDS))
                  ;; Fire a SECOND cancel of the same parent while first fanout is still blocked!
                  ((:cancel! runs) app store (:id run))
                  ;; Give child worker time to commit run.stopped and attempt fanout while sub1 is still blocked.
                  (Thread/sleep 120)
                  (is (empty? @sub2-events)
                      "Child run.stopped must NOT overtake blocked first parent fanout after second parent cancel")
                  (.countDown release-sub1)
                  @cancel1
                  (is (.await child-stopped-seen 3 java.util.concurrent.TimeUnit/SECONDS))
                  (is (= [["run.cancelling" (:id run)] ["run.stopped" (:run-id spawned)]]
                         @sub2-events)))
                (finally
                  (.countDown release-sub1)
                  (unsub2)
                  (unsub1)
                  ((:detach! app) h-llm))))

            ;; Verify parent arms cancel-event barrier BEFORE COMMIT (no post-commit/pre-Hook-1 gap).
            (let [orig-sql (ep :threads/sql)
                  events (ep :harness/events)
                  barrier-armed-before-commit? (atom false)
                  h-sql (attach! {:target :threads/sql
                                  :transform (fn [orig]
                                               (fn [s write? f]
                                                 (if-not write?
                                                   (orig s write? f)
                                                   (orig s true
                                                         (fn [tx]
                                                           (let [r (f tx)]
                                                             ;; Inspect before COMMIT finishes!
                                                             (reset! barrier-armed-before-commit? true)
                                                             r))))))})
                  child-started (java.util.concurrent.CountDownLatch. 1)
                  child-done (java.util.concurrent.CountDownLatch. 1)
                  order (atom [])
                  parent-id-ref (atom nil)
                  child-id-ref (atom nil)
                  unsub ((:subscribe events)
                         {:store store
                          :on-event (fn [ev]
                                      (when (or (and (= "run.cancelling" (:type ev))
                                                     (= @parent-id-ref (:run-id ev)))
                                                (and (= "run.stopped" (:type ev))
                                                     (= @child-id-ref (:run-id ev))))
                                        (swap! order conj (:type ev))
                                        (when (= "run.stopped" (:type ev))
                                          (.countDown child-done))))})
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [ctx _ _]
                                                 (let [p (promise)]
                                                   ((:chat/with-cancel ctx)
                                                    #(deliver p :stopped)
                                                    (fn []
                                                      (.countDown child-started)
                                                      (deref p 3000 :timeout)
                                                      (throw (ex-info "stopped" {:reason :stopped})))))))})]
              (try
                (let [origin ((ep :threads/new!) store "Pre-commit arm")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id origin) :prompt "Parent"})
                      _ (reset! parent-id-ref (:id run))
                      _ (orig-sql store true (fn [{:keys [execute!]}]
                                               (execute! "UPDATE runs SET status = 'running' WHERE id = ?" (:id run))))
                      site {:context app :store store :origin-thread-id (:id origin)
                            :parent-run-id (:id run) :assistant-message-id (:head thread)
                            :tool-call-id "tc-plat5-precommit"}
                      spawned ((:spawn! sup) site {:role "researcher" :task "Pre-commit child"})
                      _ (reset! child-id-ref (:run-id spawned))
                      _ (is (.await child-started 3 java.util.concurrent.TimeUnit/SECONDS))]
                  ((:cancel! runs) app store (:id run))
                  (is (.await child-done 3 java.util.concurrent.TimeUnit/SECONDS))
                  (is (true? @barrier-armed-before-commit?))
                  (is (= ["run.cancelling" "run.stopped"] @order)))
                (finally
                  (unsub)
                  ((:detach! app) h-llm)
                  ((:detach! app) h-sql)))))

          (testing "P1-2: overlapping reconcile! flushes of pending terminal deliver completed ONCE (never [completed stopped])"
            (let [fail-completed? (atom true)
                  enter-retry (java.util.concurrent.CountDownLatch. 1)
                  release-retry (java.util.concurrent.CountDownLatch. 1)
                  retry-sql-hits (atom 0)
                  on-finish-statuses (atom [])
                  h-sql (attach! {:target :threads/sql
                                  :transform (fn [orig]
                                               (fn [s write? f]
                                                 (if-not write?
                                                   (orig s write? f)
                                                   (orig s true
                                                         (fn [{:keys [execute!] :as tx}]
                                                           (f (assoc tx :execute!
                                                                     (fn [q & params]
                                                                       (when (and (string? q)
                                                                                  (str/includes? q "UPDATE runs SET status=?"))
                                                                         (when (= "completed" (first params))
                                                                           (if @fail-completed?
                                                                             (throw (ex-info "transient-p12-busy" {}))
                                                                             (do
                                                                               (swap! retry-sql-hits inc)
                                                                               (.countDown enter-retry)
                                                                               (.await release-retry 2 java.util.concurrent.TimeUnit/SECONDS)))))
                                                                       (apply execute! q params)))))))))})
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [_ _ _]
                                                 {:message {:role "assistant" :content "P1-2 done"}
                                                  :finish-reason "stop"}))})]
              (try
                (let [t ((ep :threads/new!) store "P1-2 overlap")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Go"})]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"transient-p12-busy"
                        ((:execute-run! runs) app store run thread
                         {:on-finish! (fn [info] (swap! on-finish-statuses conj (:status info)))})))
                  (reset! fail-completed? false)
                  (let [f1 (future ((:reconcile! runs) app store))
                        _ (is (.await enter-retry 2 java.util.concurrent.TimeUnit/SECONDS))
                        ;; Launch a second overlapping flush while f1 is mid-retry!
                        f2 (future ((:reconcile! runs) app store))]
                    (Thread/sleep 40)
                    (.countDown release-retry)
                    @f1
                    @f2)
                  (is (= ["completed"] @on-finish-statuses)
                      "Overlapping flushes must deliver completed exactly once and never [completed stopped]")
                  (is (= 1 @retry-sql-hits)
                      "In-flight terminal guard must prevent concurrent execution of the same run retry"))
                (finally
                  (.countDown release-retry)
                  (reset! fail-completed? false)
                  ((:detach! app) h-llm)
                  ((:detach! app) h-sql)))))

          (testing "P1-2: failure finalization reports durable 'stopped' when queued cancel wins during before-start! + retry"
            (let [fail-once? (atom true)
                  statuses (atom [])
                  h-sql (attach! {:target :threads/sql
                                  :transform (fn [orig]
                                               (fn [s write? f]
                                                 (if-not write?
                                                   (orig s write? f)
                                                   (orig s true
                                                         (fn [{:keys [query] :as tx}]
                                                           (f (assoc tx :query
                                                                     (fn [q & params]
                                                                       (when (and (string? q)
                                                                                  (str/includes? q "SELECT thread_id,status,owner_id FROM runs")
                                                                                  (compare-and-set! fail-once? true false))
                                                                         (throw (ex-info "transient-before-start-retry" {})))
                                                                       (apply query q params)))))))))})]
              (try
                (let [t ((ep :threads/new!) store "P1-2 before-start cancel")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Go"})]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"before-start-boom"
                        ((:execute-run! runs) app store run thread
                         {:before-start! (fn []
                                           ;; Queued cancel transitions row to 'stopped' before before-start! throws.
                                           ((:cancel! runs) app store (:id run) {:cascade? false})
                                           (throw (ex-info "before-start-boom" {:reason :internal})))
                          :on-finish! (fn [info] (swap! statuses conj (:status info)))})))
                  (is (= "stopped" (:status ((:get runs) app store (:id run)))))
                  (is (= ["stopped"] @statuses)
                      "Failure finalization must report actual durable 'stopped' status, not hardcoded 'failed'"))
                (finally
                  ((:detach! app) h-sql)))))

          (testing "P1-3: real SQLite missing subagent_invocations table allows queued cancel! to succeed"
            (h/with-temp-dir
              (fn [dir2]
                (let [{ep2 :entrypoint-value close2! :close! :as app2} (subagent-app dir2)
                      store2 ((ep2 :threads/store) app2)
                      sql2 (ep2 :threads/sql)
                      runs2 (ep2 :harness/runs)]
                  (try
                    (let [t ((ep2 :threads/new!) store2 "P1-3 real sqlite")
                          {:keys [run]} ((:admit! runs2) app2 store2 {:thread-id (:id t) :prompt "Drop table"})]
                      (sql2 store2 true (fn [{:keys [execute!]}]
                                          (execute! "DROP TABLE subagent_invocations")))
                      (is (true? ((:cancel! runs2) app2 store2 (:id run) {:cascade? false}))
                          "Real SQLite '(no such table: subagent_invocations)' must be classified cleanly")
                      (is (= "stopped" (:status ((:get runs2) app2 store2 (:id run))))))
                    (finally
                      (close2!)))))))

          (testing "B8: ctime-only diff fails closed and existing-only verification runs inside BEGIN IMMEDIATE writer"
            (let [att (ep :harness/attachments)
                  doc ((:upload! att) app store {:path "b8/ctime-and-tx.txt"
                                                 :content-type "text/plain"
                                                 :bytes (.getBytes "reviewed v1" "UTF-8")})
                  opened ((:open-content att) app store {:uuid (:uuid doc)})
                  real-sv (:stream-version opened)
                  bad-ctime-sv (assoc (into {} real-sv) "ctime" "1999-01-01T00:00:00Z")
                  cb-calls (atom 0)
                  turn-n (atom 0)
                  h-ext (attach! {:target :chat/extensions
                                  :extends
                                  {:chat/extensions
                                   {:assoc-unique
                                    [:test-b8-ctime
                                     {:tools
                                      (fn [_]
                                        {"promote_bad_ctime"
                                         {:description "Try promoting with mismatched ctime"
                                          :read-only? true
                                          :typed-args? true
                                          :arguments []
                                          :invoke! (fn [_ _]
                                                     {:status "succeeded" :stdout "ok" :stderr ""
                                                      :stdout_truncated false :stderr_truncated false
                                                      :existing-attachments [(assoc doc :expected-stream-version bad-ctime-sv)]
                                                      :on-attachments-committed (fn [_] (swap! cb-calls inc))})}})}]}}})
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [_ _ _]
                                                 (if (= 1 (swap! turn-n inc))
                                                   {:message {:role "assistant"
                                                              :tool_calls [{:id "tc-b8-ct" :type "function"
                                                                            :function {:name "promote_bad_ctime" :arguments "{}"}}]}
                                                    :finish-reason "tool_calls"}
                                                   {:message {:role "assistant" :content "Done."}
                                                    :finish-reason "stop"})))})]
              (try
                (let [t ((ep :threads/new!) store "B8 ctime diff")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Promote"})
                      res ((:execute-run! runs) app store run thread {})
                      hist ((ep :threads/history) store (:thread res))
                      tool-msg (some #(when (= "tool" (get-in % [:message :role])) (:message %)) hist)]
                  (is (zero? @cb-calls) "ctime-only mismatch must fail closed without firing :on-attachments-committed")
                  (is (str/includes? (str (:content tool-msg)) "changed after review")))
                (finally
                  ((:detach! app) h-llm)
                  ((:detach! app) h-ext))))

            ;; Verify existing-only verification runs INSIDE BEGIN IMMEDIATE writer (catching same-UUID overwrite
            ;; that lands right after tool invoke! returns, before checkpoint writer commits).
            (let [att (ep :harness/attachments)
                  doc ((:upload! att) app store {:path "b8/writer-race.txt"
                                                 :content-type "text/plain"
                                                 :bytes (.getBytes "reviewed v1" "UTF-8")})
                  fresh-sv (:stream-version ((:open-content att) app store {:uuid (:uuid doc)}))
                  cb-calls (atom 0)
                  turn-n (atom 0)
                  overwrote? (atom false)
                  h-sql (attach! {:target :threads/sql
                                  :transform (fn [orig]
                                               (fn [s write? f]
                                                 (when (and write? (= 1 @turn-n) (compare-and-set! overwrote? false true))
                                                   ;; Simulate same-UUID overwrite committing right before checkpoint writer!
                                                   ((:upload! att) app store {:path "b8/writer-race.txt"
                                                                              :overwrite? true
                                                                              :content-type "text/plain"
                                                                              :bytes (.getBytes "overwritten before writer!" "UTF-8")}))
                                                 (orig s write? f)))})
                  h-ext (attach! {:target :chat/extensions
                                  :extends
                                  {:chat/extensions
                                   {:assoc-unique
                                    [:test-b8-race
                                     {:tools
                                      (fn [_]
                                        {"promote_race"
                                         {:description "Promote with valid sv overwritten right before writer"
                                          :read-only? true
                                          :typed-args? true
                                          :arguments []
                                          :invoke! (fn [_ _]
                                                     {:status "succeeded" :stdout "ok" :stderr ""
                                                      :stdout_truncated false :stderr_truncated false
                                                      :existing-attachments [(assoc doc :expected-stream-version fresh-sv)]
                                                      :on-attachments-committed (fn [_] (swap! cb-calls inc))})}})}]}}})
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [_ _ _]
                                                 (if (= 1 (swap! turn-n inc))
                                                   {:message {:role "assistant"
                                                              :tool_calls [{:id "tc-b8-rc" :type "function"
                                                                            :function {:name "promote_race" :arguments "{}"}}]}
                                                    :finish-reason "tool_calls"}
                                                   {:message {:role "assistant" :content "Done."}
                                                    :finish-reason "stop"})))})]
              (try
                (let [t ((ep :threads/new!) store "B8 writer race")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Promote"})
                      res ((:execute-run! runs) app store run thread {})
                      hist ((ep :threads/history) store (:thread res))
                      tool-msg (some #(when (= "tool" (get-in % [:message :role])) (:message %)) hist)]
                  (is (true? @overwrote?))
                  (is (zero? @cb-calls)
                      "Existing-only attachment overwritten right before checkpoint writer must NOT commit or fire callback")
                  (is (str/includes? (str (:content tool-msg)) "changed after review")))
                (finally
                  ((:detach! app) h-llm)
                  ((:detach! app) h-ext)
                  ((:detach! app) h-sql))))

            ;; Verify checkpoint holds attachment path stripe inside BEGIN IMMEDIATE across verify + append,
            ;; serializing against concurrent built-in `edit` disk replacement between verification and append.
            (let [att (ep :harness/attachments)
                  doc ((:upload! att) app store {:path "b8/edit-stripe-lock.txt"
                                                 :content-type "text/plain"
                                                 :bytes (.getBytes "reviewed v1 text" "UTF-8")})
                  fresh-sv (:stream-version ((:open-content att) app store {:uuid (:uuid doc)}))
                  turn-n (atom 0)
                  stripe-held-during-append? (atom false)
                  orig-att (ep :harness/attachments)
                  in-stripe? (atom false)
                  h-att (attach! {:target :harness/attachments
                                  :transform (fn [a]
                                               (assoc a :with-file-lock
                                                      (fn [ctx path-or-rel f]
                                                        ((:with-file-lock orig-att) ctx path-or-rel
                                                         (fn []
                                                           (let [prev @in-stripe?]
                                                             (reset! in-stripe? true)
                                                             (try (f) (finally (reset! in-stripe? prev)))))))))})
                  h-app (attach! {:target :threads/append!
                                  :transform (fn [orig]
                                               (fn [s tr entry]
                                                 (when (and (= "tool" (get-in entry [:message :role]))
                                                            @in-stripe?)
                                                   (reset! stripe-held-during-append? true))
                                                 (orig s tr entry)))})
                  h-ext (attach! {:target :chat/extensions
                                  :extends
                                  {:chat/extensions
                                   {:assoc-unique
                                    [:test-b8-stripe
                                     {:tools
                                      (fn [_]
                                        {"promote_locked"
                                         {:description "Promote with valid sv under path stripe"
                                          :read-only? true
                                          :typed-args? true
                                          :arguments []
                                          :invoke! (fn [_ _]
                                                     {:status "succeeded" :stdout "ok" :stderr ""
                                                      :stdout_truncated false :stderr_truncated false
                                                      :existing-attachments [(assoc doc :expected-stream-version fresh-sv)]})}})}]}}})
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [_ _ _]
                                                 (if (= 1 (swap! turn-n inc))
                                                   {:message {:role "assistant"
                                                              :tool_calls [{:id "tc-b8-st" :type "function"
                                                                            :function {:name "promote_locked" :arguments "{}"}}]}
                                                    :finish-reason "tool_calls"}
                                                   {:message {:role "assistant" :content "Done."}
                                                    :finish-reason "stop"})))})]
              (try
                (let [t ((ep :threads/new!) store "B8 edit stripe lock")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Promote"})]
                  ((:execute-run! runs) app store run thread {})
                  (is (true? @stripe-held-during-append?)
                      "Checkpoint must hold attachment path stripe inside BEGIN IMMEDIATE across verify and append"))
                (finally
                  ((:detach! app) h-llm)
                  ((:detach! app) h-ext)
                  ((:detach! app) h-app)
                  ((:detach! app) h-att))))

            ;; B8(a)+(b): transient :resolve-file error on UUID-only attachment fails closed (0 appends),
            ;; AND multi-file reviewed docs acquire stripes in strict ascending JVM stripe-index order.
            (let [att (ep :harness/attachments)
                  idx-fn (:file-lock-index att)
                  ;; Find two paths whose stripe-bucket order is the REVERSE of alphabetical order.
                  [p-alpha-first p-alpha-second]
                  (some (fn [i]
                          (let [a (str "b8/a-" i ".txt")
                                z (str "b8/z-" i ".txt")]
                            (when (> (long (idx-fn app a)) (long (idx-fn app z)))
                              [a z])))
                        (range 1000))
                  doc1 ((:upload! att) app store {:path p-alpha-first
                                                  :content-type "text/plain"
                                                  :bytes (.getBytes "file 1" "UTF-8")})
                  doc2 ((:upload! att) app store {:path p-alpha-second
                                                  :content-type "text/plain"
                                                  :bytes (.getBytes "file 2" "UTF-8")})
                  sv1 (:stream-version ((:open-content att) app store {:uuid (:uuid doc1)}))
                  sv2 (:stream-version ((:open-content att) app store {:uuid (:uuid doc2)}))
                  acquired-indices (atom [])
                  orig-att (ep :harness/attachments)
                  turn-n (atom 0)
                  h-att (attach! {:target :harness/attachments
                                  :transform (fn [a]
                                               (assoc a :with-file-lock
                                                      (fn [ctx path-or-rel f]
                                                        (swap! acquired-indices conj (long (idx-fn ctx path-or-rel)))
                                                        ((:with-file-lock orig-att) ctx path-or-rel f))))})
                  h-ext (attach! {:target :chat/extensions
                                  :extends
                                  {:chat/extensions
                                   {:assoc-unique
                                    [:test-b8-order
                                     {:tools
                                      (fn [_]
                                        {"promote_two"
                                         {:description "Promote two reviewed files"
                                          :read-only? true
                                          :typed-args? true
                                          :arguments []
                                          :invoke! (fn [_ _]
                                                     {:status "succeeded" :stdout "ok" :stderr ""
                                                      :stdout_truncated false :stderr_truncated false
                                                      :existing-attachments [(assoc doc1 :expected-stream-version sv1)
                                                                             (assoc doc2 :expected-stream-version sv2)]})}})}]}}})
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [_ _ _]
                                                 (if (= 1 (swap! turn-n inc))
                                                   {:message {:role "assistant"
                                                              :tool_calls [{:id "tc-b8-ord" :type "function"
                                                                            :function {:name "promote_two" :arguments "{}"}}]}
                                                    :finish-reason "tool_calls"}
                                                   {:message {:role "assistant" :content "Done."}
                                                    :finish-reason "stop"})))})]
              (try
                (let [t ((ep :threads/new!) store "B8 stripe index order")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Promote two"})]
                  ((:execute-run! runs) app store run thread {})
                  (is (= [(long (idx-fn app p-alpha-second)) (long (idx-fn app p-alpha-first))]
                         @acquired-indices)
                      "Multi-file reviewed locks must acquire in ascending JVM stripe-bucket index order, not path order"))
                (finally
                  ((:detach! app) h-llm)
                  ((:detach! app) h-ext)
                  ((:detach! app) h-att))))

            (let [att (ep :harness/attachments)
                  doc ((:upload! att) app store {:path "b8/transient-resolve.txt"
                                                 :content-type "text/plain"
                                                 :bytes (.getBytes "uuid-only doc" "UTF-8")})
                  sv (:stream-version ((:open-content att) app store {:uuid (:uuid doc)}))
                  orig-att (ep :harness/attachments)
                  appended-tool? (atom false)
                  turn-n (atom 0)
                  h-att (attach! {:target :harness/attachments
                                  :transform (fn [a]
                                               (assoc a :resolve-file
                                                      (fn [ctx s ref opts]
                                                        (if (and (:read-only? opts) (= (:uuid doc) (:uuid ref)))
                                                          (throw (ex-info "transient-resolve-err" {:reason :busy}))
                                                          ((:resolve-file orig-att) ctx s ref opts)))))})
                  h-app (attach! {:target :threads/append!
                                  :transform (fn [orig]
                                               (fn [s tr entry]
                                                 (when (= "tool" (get-in entry [:message :role]))
                                                   (reset! appended-tool? true))
                                                 (orig s tr entry)))})
                  h-ext (attach! {:target :chat/extensions
                                  :extends
                                  {:chat/extensions
                                   {:assoc-unique
                                    [:test-b8-resolve-err
                                     {:tools
                                      (fn [_]
                                        {"promote_uuid_only"
                                         {:description "Promote uuid-only doc"
                                          :read-only? true
                                          :typed-args? true
                                          :arguments []
                                          :invoke! (fn [_ _]
                                                     {:status "succeeded" :stdout "ok" :stderr ""
                                                      :stdout_truncated false :stderr_truncated false
                                                      :existing-attachments [{:uuid (:uuid doc) :expected-stream-version sv}]})}})}]}}})
                  h-llm (attach! {:target :llm/complete!
                                  :transform (constantly
                                               (fn [_ _ _]
                                                 (if (= 1 (swap! turn-n inc))
                                                   {:message {:role "assistant"
                                                              :tool_calls [{:id "tc-b8-re" :type "function"
                                                                            :function {:name "promote_uuid_only" :arguments "{}"}}]}
                                                    :finish-reason "tool_calls"}
                                                   {:message {:role "assistant" :content "Done."}
                                                    :finish-reason "stop"})))})]
              (try
                (let [t ((ep :threads/new!) store "B8 resolve err")
                      {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id t) :prompt "Promote uuid only"})]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"transient-resolve-err"
                        ((:execute-run! runs) app store run thread {})))
                  (is (false? @appended-tool?)
                      "Transient :resolve-file error on UUID-only attachment must fail closed instead of appending with 0 locks"))
                (finally
                  ((:detach! app) h-llm)
                  ((:detach! app) h-ext)
                  ((:detach! app) h-app)
                  ((:detach! app) h-att)))))
          (finally
            (close!)))))))
