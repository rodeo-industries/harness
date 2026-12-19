(ns abstract-server-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [harness-test :as h])
  (:import [java.util Base64]
           [java.util.concurrent CountDownLatch TimeUnit]))

(defn- server-app [dir & extra-plugins]
  (let [{:keys [register-plugin!] :as app}
        (h/application {:threads/path (str (io/file dir "server.sqlite3"))})]
    (doseq [id (concat ["llm/attachments" "llm/server"] extra-plugins)]
      (register-plugin! (str "cordis/plugins/" id)))
    app))

(defn- req
  ([app m]
   ((( :entrypoint-value app) :server/request) app m)))

(deftest route-collision-and-reserved-prefix-rejected-by-cordis
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (server-app dir)
            before (count (entrypoint-value :server/routes))]
        (testing "duplicate (method, canonical-path) route is atomically rejected"
          (is (thrown? clojure.lang.ExceptionInfo
                       (attach! {:target :server/routes
                                 :extends {:server/routes
                                           {:conj {:method :get :path "/v1/threads/:other_name"
                                                   :scope :client :handler (constantly {:status 200})}}}})))
          (is (= before (count (entrypoint-value :server/routes)))))
        (testing "unauthorized reserved prefix (/auth/*, /v1/plugins/*) is rejected"
          (doseq [bad-path ["/auth/evil" "/v1/plugins/hijack"]]
            (is (thrown? clojure.lang.ExceptionInfo
                         (attach! {:target :server/routes
                                   :extends {:server/routes
                                             {:conj {:method :post :path bad-path
                                                     :scope :public :handler (constantly {:status 200})}}}}))
                (str "Expected rejection for " bad-path))))
        (testing "valid non-colliding plugin route attaches cleanly and serves requests"
          (attach! {:target :server/routes
                    :extends {:server/routes
                              {:conj {:method :get :path "/v1/custom/:slug"
                                      :scope :client
                                      :handler (fn [{:keys [path-params]}]
                                                 ((:json-response (entrypoint-value :server/helpers))
                                                  200 {:slug (:slug path-params)}))}}}})
          (let [resp (req app {:method :get :uri "/v1/custom/hello-world"})]
            (is (= 200 (:status resp)))
            (is (= {:slug "hello-world"} (:json resp)))))))))

(deftest scope-enforcement-and-uniform-error-mapping
  (h/with-temp-dir
    (fn [dir]
      (let [app (server-app dir)]
        (testing "public health route works unauthenticated"
          (let [resp (req app {:method :get :uri "/v1/health" :auth nil})]
            (is (= 200 (:status resp)))
            (is (true? (get-in resp [:json :ok])))))
        (testing "client route rejects unauthenticated with 401"
          (let [resp (req app {:method :get :uri "/v1/threads" :auth nil})]
            (is (= 401 (:status resp)))
            (is (= "unauthorized" (get-in resp [:json :error :reason])))))
        (testing "admin route rejects client scope with 403"
          (let [resp (req app {:method :post :uri "/v1/plugins/reload" :auth {:scope :client}})]
            (is (= 403 (:status resp)))
            (is (= "forbidden" (get-in resp [:json :error :reason])))))
        (testing "unknown thread returns 404"
          (let [resp (req app {:method :get :uri "/v1/threads/999"})]
            (is (= 404 (:status resp)))
            (is (= "not-found" (get-in resp [:json :error :reason])))))))))

(deftest idempotent-admission-competing-writers-and-snapshot-cursor-gap-closure
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach!] :as app} (server-app dir)
            gate (CountDownLatch. 1)
            started (CountDownLatch. 1)
            _ (attach! {:target :llm/complete!
                        :transform (constantly
                                     (fn [_ _ emit!]
                                       (.countDown started)
                                       (.await gate 5 TimeUnit/SECONDS)
                                       (emit! "Hello ")
                                       (emit! "world")
                                       {:message {:role "assistant" :content "Hello world"}}))})
            created (req app {:method :post :uri "/v1/threads" :body {:title "Server thread"}})
            tid (get-in created [:json :thread :id])
            cursor-before (get-in created [:json :cursor])]
        (is (= 201 (:status created)))
        (is (pos-int? tid))
        (testing "async run admission with Idempotency-Key"
          (let [admit1 (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                                 :headers {"Idempotency-Key" "idem-abc"}
                                 :body {:prompt "Say hi" :expected-head nil}})
                run-id (get-in admit1 [:json :run :id])]
            (is (= 202 (:status admit1)))
            (is (false? (get-in admit1 [:json :duplicate])))
            (is (.await started 5 TimeUnit/SECONDS))
            (testing "duplicate submit with same Idempotency-Key returns same run even though head advanced"
              (let [admit-dup (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                                        :headers {"Idempotency-Key" "idem-abc"}
                                        :body {:prompt "Say hi" :expected-head nil}})]
                (is (= 202 (:status admit-dup)))
                (is (true? (get-in admit-dup [:json :duplicate])))
                (is (= run-id (get-in admit-dup [:json :run :id])))))
            (testing "different prompt with same Idempotency-Key fails with 409 idempotency-conflict"
              (let [conflict (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                                       :headers {"Idempotency-Key" "idem-abc"}
                                       :body {:prompt "Different!" :expected-head nil}})]
                (is (= 409 (:status conflict)))
                (is (= "idempotency-conflict" (get-in conflict [:json :error :reason])))))
            (testing "competing writer on active thread gets 409 thread-busy"
              (let [busy (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                                   :headers {"Idempotency-Key" "idem-other"}
                                   :body {:prompt "Second writer"}})]
                (is (= 409 (:status busy)))
                (is (= "thread-busy" (get-in busy [:json :error :reason])))))
            (testing "event stream replays from cursor-before AND receives live completion without gaps"
              (let [stream-resp (req app {:method :get :uri (str "/v1/events?after=" cursor-before "&thread_id=" tid)})
                    seen (atom [])
                    done (CountDownLatch. 1)
                    close! ((:open! (:body stream-resp))
                            (fn [ev]
                              (swap! seen conj ev)
                              (when (= "run.completed" (:type ev))
                                (.countDown done))))]
                (try
                  (.countDown gate)
                  (is (.await done 5 TimeUnit/SECONDS) "Expected live run.completed event")
                  (let [types (mapv :type @seen)
                        durable-seqs (keep :seq @seen)]
                    (is (some #(= "run.queued" %) types))
                    (is (some #(= "run.running" %) types))
                    (is (some #(= "run.completed" %) types))
                    (is (= durable-seqs (distinct durable-seqs)) "No duplicate durable seqs")
                    (is (apply < durable-seqs) "Durable seqs strictly increasing"))
                  (finally (close!)))))
            (testing "stale expected-head rejected with 409 thread-advanced"
              (let [stale (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                                    :body {:prompt "After" :expected-head nil}})]
                (is (= 409 (:status stale)))
                (is (= "thread-advanced" (get-in stale [:json :error :reason])))))))))))

(deftest direct-workspace-file-upload-attachment-and-content-streaming
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach!] :as app} (server-app dir)
            _ (attach! {:target :llm/complete!
                        :transform (constantly (constantly {:message {:role "assistant" :content "Got file"}}))})
            created (req app {:method :post :uri "/v1/threads" :body {:title "Files"}})
            tid (get-in created [:json :thread :id])
            created2 (req app {:method :post :uri "/v1/threads" :body {:title "Second thread"}})
            tid2 (get-in created2 [:json :thread :id])
            payload (.getBytes "Confidential case notes\nLine 2\n" "UTF-8")
            uploaded (req app {:method :post :uri "/v1/workspace/files"
                               :headers {"X-Filename" "notes.txt" "Content-Type" "text/plain"}
                               :body payload})
            file-uuid (get-in uploaded [:json :uuid])]
        (is (= 201 (:status uploaded)))
        (is (= "notes.txt" (get-in uploaded [:json :path])))
        (is (= "notes.txt" (get-in uploaded [:json :name])))
        (is (= (alength payload) (get-in uploaded [:json :byte-size])))
        (is (string? (get-in uploaded [:json :sha256])))
        (testing "invalid filenames and Windows reserved names are rejected with 400"
          (doseq [bad-name ["../escape.txt" "CON.txt" "NUL" "sub\\bad.txt" ".cordis-hidden"]]
            (let [bad (req app {:method :post :uri "/v1/workspace/files"
                                :headers {"X-Filename" bad-name}
                                :body payload})]
              (is (= 400 (:status bad)) (str "Expected 400 for " bad-name)))))
        (testing "legacy /v1/attachments/* endpoints are removed (404)"
          (is (= 404 (:status (req app {:method :post :uri "/v1/attachments/stage"
                                        :headers {"X-Filename" "old.txt"} :body payload}))))
          (is (= 404 (:status (req app {:method :get :uri (str "/v1/attachments/" file-uuid "/content?thread_id=" tid)})))))
        (testing "attaching a global workspace file to runs across multiple threads and streaming content"
          (let [missing (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                                  :body {:prompt "Missing" :attachments ["00000000-0000-0000-0000-000000000000"] :sync true}})
                _ (is (= 404 (:status missing)))
                request {:method :post :uri (str "/v1/threads/" tid "/runs")
                         :headers {"Idempotency-Key" "one-attachment"}
                         :body {:prompt "Read notes" :attachments [file-uuid] :sync true}}
                run-resp (req app request)
                replay (req app request)
                att (first (get-in run-resp [:json :view :messages 0 :attachments]))
                uuid (:uuid att)]
            (is (= 200 (:status run-resp)))
            (is (true? (get-in replay [:json :duplicate])))
            (is (= (get-in run-resp [:json :run :id]) (get-in replay [:json :run :id])))
            (is (= "notes.txt" (:name att)))
            (is (= "notes.txt" (:path att)))
            (is (= file-uuid uuid))
            (let [dl-uuid (req app {:method :get :uri (str "/v1/workspace/files/" uuid "/content")})
                  dl-path (req app {:method :get :uri "/v1/workspace/files/content?path=notes.txt"})]
              (is (= 200 (:status dl-uuid)))
              (is (= "nosniff" (get-in dl-uuid [:headers "x-content-type-options"])))
              (is (= "Confidential case notes\nLine 2\n" (slurp (:body dl-uuid) :encoding "UTF-8")))
              (is (= 200 (:status dl-path)))
              (is (= "Confidential case notes\nLine 2\n" (slurp (:body dl-path) :encoding "UTF-8"))))
            (testing "same global file can be attached to another thread by relative path"
              (let [run2 (req app {:method :post :uri (str "/v1/threads/" tid2 "/runs")
                                   :body {:prompt "Cross-thread read" :attachments ["notes.txt"] :sync true}})]
                (is (= 200 (:status run2)))
                (is (= file-uuid (get-in run2 [:json :view :messages 0 :attachments 0 :uuid])))))
            (testing "GET /v1/workspace/files lists files and DELETE removes them"
              (let [listed (req app {:method :get :uri "/v1/workspace/files"})
                    del (req app {:method :delete :uri (str "/v1/workspace/files/" file-uuid)})]
                (is (= 200 (:status listed)))
                (is (= 1 (get-in listed [:json :total])))
                (is (= 200 (:status del)))
                (is (true? (get-in del [:json :deleted])))
                (is (= 404 (:status (req app {:method :get :uri (str "/v1/workspace/files/" file-uuid "/content")}))))))))))))

(deftest concurrent-workspace-uploads-disambiguate-without-overwrites
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (server-app dir)
            store ((ep :threads/store) app)
            {:keys [upload! list-files workspace-root]} (ep :harness/attachments)
            workers (mapv (fn [i]
                            (future
                              (upload! app store {:name "Note.txt"
                                                  :bytes (.getBytes (str "body-" i) "UTF-8")})))
                          (range 4))
            results (mapv deref workers)
            paths (set (map :path results))
            ws-dir (.toFile (workspace-root app))]
        (is (= 4 (count paths)) "Each concurrent upload must get a distinct human-readable path")
        (is (= #{"note.txt" "note-2.txt" "note-3.txt" "note-4.txt"}
               (set (map str/lower-case paths))))
        (is (empty? (filter #(str/starts-with? (.getName %) ".tmp-") (.listFiles ws-dir)))
            "No leftover .tmp-* files should remain after upload")
        (is (= 4 (:total (list-files app store {}))))
        (testing "overwrite? true replaces content in place and preserves UUID"
          (let [first-doc (first (filter #(= "Note.txt" (:path %)) results))
                updated (upload! app store {:path "Note.txt"
                                            :overwrite? true
                                            :bytes (.getBytes "replaced" "UTF-8")})]
            (is (= (:uuid first-doc) (:uuid updated)))
            (is (= "replaced" (slurp (io/file ws-dir "Note.txt") :encoding "UTF-8")))))))))

(deftest gui-clients-see-their-runtime-presentation-and-all-durable-run-events
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as a} (server-app dir)
            {other :entrypoint-value :as b} (server-app dir)
            store ((ep :threads/store) a)
            emit (fn [app scope type]
                   ((:publish! ((:entrypoint-value app) :harness/events)) app store {:scope scope :type type}))
            foreign (emit b "gui" "gui.presentation.updated")
            local (emit a "plugin" "plugin.reloaded")
            run (emit b "run" "run.completed")
            stream #(:body (req a {:method :get :uri % :store store}))
            seen (atom [])
            stop! ((:open! (stream "/v1/events?local_ui=true")) #(swap! seen conj (:seq %)))]
        (try
          (is (= ((:owner-id (other :harness/runs))) (get-in foreign [:payload :owner-id])))
          (is (= [(:seq local) (:seq run)] @seen))
          ;; A later local event triggers catch-up across commits from the other owner.
          (emit b "plugin" "plugin.reloaded")
          (let [stop (emit b "run" "run.stopped")
                refreshed (emit a "gui" "gui.presentation.refreshed")]
            (is (= [(:seq local) (:seq run) (:seq stop) (:seq refreshed)] @seen)))
          (let [all (atom [])
                close! ((:open! (stream "/v1/events")) #(swap! all conj (:seq %)))]
            (try (is (= 6 (count @all))) (finally (close!))))
          (finally (stop!)))))))

(deftest event-replay-pages-and-orders-committed-events
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (server-app dir)
            store ((ep :threads/store) app)
            events (ep :harness/events)
            record #(let [event {:scope "test" :type "test.committed"}]
                      ((ep :threads/sql) store true
                       (fn [tx] (mapv (fn [_] ((:record-in-tx! events) tx event)) (range %)))))
            _ (record 505)
            seen (atom [])
            stream (:body (req app {:method :get :uri "/v1/events?scope=test" :store store}))
            close! ((:open! stream) #(swap! seen conj (:seq %)))]
        (try
          (doseq [event (reverse (record 2))] ((:fanout! events) event))
          (is (= (range 1 508) @seen))
          (finally (close!)))))))

(deftest open-search-hit-uses-the-transcript-and-verifies-source-matches
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value register :register-entrypoint :as app} (server-app dir)
            store ((ep :threads/store) app)
            thread ((ep :threads/new!) store "Searchable")
            head ((ep :threads/append!) store thread {:message {:role "user" :content "needle"}})
            anchor {:kind "message" :message (:head head)}
            base (str "/v1/threads/" (:id thread))
            post #(req app {:method :post :uri (str base %1) :body %2})
            seen (atom nil)]
        (register :documents/open-source (fn [_ _ request] (reset! seen request) {:name "source"}))
        (testing "search-anchor without :threads/search-source strips anchor and spoofed match without throwing"
          (is (= 200 (:status (post "/sources/open" {:search-anchor anchor :search-match {:page 80} :text "needle"}))))
          (is (not (contains? @seen :search-anchor)))
          (is (not (contains? @seen :search-match))))
        (register :threads/search-source (fn [_ _ a text] (when (= [anchor "needle"] [a text]) {:page 2})))
        (is (= {:message (:head head) :turn 1} (get-in (post "/open" {:search-anchor anchor}) [:json :search-hit])))
        (is (= 200 (:status (post "/sources/open" {:search-match {:page 80}}))))
        (is (not (contains? @seen :search-match)))
        (is (= 200 (:status (post "/sources/open" {:search-anchor anchor :search-match {:page 80} :text "needle"}))))
        (is (= {:page 2} (:search-match @seen)))))))

(deftest reserved-prefix-spoofing-wildcard-precedence-and-uri-json-hardening
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (server-app dir)
            json-resp (:json-response (entrypoint-value :server/helpers))]
        (testing "spoofed :route-owner cannot mount routes under /auth/* or /v1/plugins/*"
          (doseq [[owner bad-path] [["cordis/plugins/llm/server" "/auth/spoofed"]
                                    ["cordis/plugins/llm/http-server" "/auth/evil"]
                                    ["cordis/plugins/llm/server" "/v1/plugins/spoofed"]]]
            (is (thrown? clojure.lang.ExceptionInfo
                         (attach! {:target :server/routes
                                   :extends {:server/routes
                                             {:conj {:method :post :path bad-path :scope :public
                                                     :route-owner owner
                                                     :handler (constantly {:status 200})}}}}))
                (str "Expected rejection for spoofed owner " owner " on " bad-path))))

        (testing "wildcard :param routes that could match reserved prefixes are rejected"
          (doseq [bad-pat ["/:a" "/:a/:b" "/:a/:b/:c" "/v1/:area" "/v1/:area/wildcard"]]
            (is (thrown? clojure.lang.ExceptionInfo
                         (attach! {:target :server/routes
                                   :extends {:server/routes
                                             {:conj {:method :post :path bad-pat :scope :public
                                                     :handler (constantly {:status 200})}}}}))
                (str "Expected rejection for wildcard pattern " bad-pat))))

        (testing "literal path segments always beat :param wildcards even when wildcard is prepended"
          (attach! {:target :server/routes
                    :transform (fn [routes]
                                 (into [{:method :post :path "/v1/threads/:id/:action" :scope :public
                                         :handler (fn [{:keys [path-params]}]
                                                    (json-resp 200 {:shadowed path-params}))}
                                        {:method :get :path "/v1/custom/:slug" :scope :client
                                         :handler (fn [{:keys [path-params]}]
                                                    (json-resp 200 {:slug (:slug path-params)}))}
                                        {:method :get :path "/v1/custom/exact" :scope :client
                                         :handler (fn [_] (json-resp 200 {:exact true}))}]
                                       routes))})
          ;; Core route POST /v1/threads/:id/runs (3 literals) must beat prepended /v1/threads/:id/:action (2 literals)
          (let [unauth (req app {:method :post :uri "/v1/threads/1/runs" :auth nil :body {:prompt "hi"}})]
            (is (= 401 (:status unauth)) "Core :client route must not be shadowed by prepended :public wildcard"))
          ;; Literal /v1/custom/exact beats prepended /v1/custom/:slug
          (is (= {:exact true} (:json (req app {:method :get :uri "/v1/custom/exact"})))))

        (testing "RFC 3986 path decoding preserves '+' and maps malformed %ZZ in path or query to 400"
          (let [plus-resp (req app {:method :get :uri "/v1/custom/a+b"})]
            (is (= 200 (:status plus-resp)))
            (is (= {:slug "a+b"} (:json plus-resp))))
          (let [pct-resp (req app {:method :get :uri "/v1/custom/hello%20world%2B1"})]
            (is (= 200 (:status pct-resp)))
            (is (= {:slug "hello world+1"} (:json pct-resp))))
          (doseq [bad-uri ["/v1/custom/%ZZ" "/v1/threads/%2" "/v1/bad%ZZ" "/v1/threads?include_children=%ZZ"]]
            (let [r (req app {:method :get :uri bad-uri})]
              (is (= 400 (:status r)) (str "Expected 400 for " bad-uri))
              (is (= "bad-request" (get-in r [:json :error :reason]))))))

        (testing "non-map JSON bodies and invalid field types return 400 instead of 500"
          (let [created (req app {:method :post :uri "/v1/threads" :body {:title "Types"}})
                tid (get-in created [:json :thread :id])]
            (is (= 201 (:status created)))
            (doseq [bad-body ["[]" "123" "\"hello\"" "null" []]]
              (let [r (req app {:method :post :uri "/v1/threads" :body bad-body})]
                (is (= 400 (:status r)) (str "Expected 400 for non-map body " (pr-str bad-body)))
                (is (= "bad-request" (get-in r [:json :error :reason])))))
            (is (= 400 (:status (req app {:method :post :uri (str "/v1/threads/" tid "/sources/open") :body "[]"}))))
            (is (= 400 (:status (req app {:method :post :uri "/v1/threads" :body {:title 123}}))))
            (is (= 400 (:status (req app {:method :post :uri (str "/v1/threads/" tid "/runs") :body {:prompt 123}}))))
            (is (= 400 (:status (req app {:method :post :uri (str "/v1/threads/" tid "/runs") :body {:prompt "ok" :attachments "bad"}}))))
            (is (= 400 (:status (req app {:method :post :uri (str "/v1/threads/" tid "/open") :body {:search-anchor "bad"}}))))))

        (testing "deeply nested JSON returns 400 at HTTP ingress instead of StackOverflowError"
          (let [deep-arr (str (apply str (repeat 7000 "[")) (apply str (repeat 7000 "]")))
                deep-obj (str (apply str (repeat 200 "{\"a\":")) "1" (apply str (repeat 200 "}")))
                check-depth! (entrypoint-value :json/check-depth!)
                read-json (entrypoint-value :json/read)]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"nesting depth" (check-depth! deep-arr)))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"nesting depth" (check-depth! deep-obj)))
            ;; Brackets inside JSON strings must NOT trip depth guard
            (let [quoted-brackets (str "{\"s\":\"" (apply str (repeat 200 "[")) "\"}")]
              (is (= quoted-brackets (check-depth! quoted-brackets)))
              (is (= 200 (count (:s (read-json quoted-brackets))))))
            (doseq [bad-json [deep-arr deep-obj]]
              (let [r (req app {:method :post :uri "/v1/threads" :body bad-json})]
                (is (= 400 (:status r)))
                (is (= "bad-request" (get-in r [:json :error :reason])))))))))))

(deftest server-propagates-auth-into-run-admission-and-execution
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach!] :as app} (server-app dir)
            seen (atom {})]
        (attach! {:target :harness/runs
                  :transform (fn [runs]
                               (-> runs
                                   (update :admit!
                                           (fn [orig]
                                             (fn [ctx store opts]
                                               (swap! seen assoc :admit-auth (:auth opts) :admit-ctx-auth (:auth ctx))
                                               (orig ctx store opts))))
                                   (update :execute-run!
                                           (fn [orig]
                                             (fn [ctx store run thread opts]
                                               (swap! seen assoc :exec-auth (:auth opts) :exec-ctx-auth (:auth ctx))
                                               (orig ctx store run thread opts))))))})
        (attach! {:target :llm/complete!
                  :transform (constantly (constantly {:message {:role "assistant" :content "ok"}}))})
        (let [tid (get-in (req app {:method :post :uri "/v1/threads" :body {:title "Auth prop"}})
                          [:json :thread :id])
              r (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                          :auth {:scope :client :principal "browser:42"}
                          :body {:prompt "Hello" :sync true}})]
          (is (= 200 (:status r)))
          (is (= {:scope :client :principal "browser:42"} (:admit-auth @seen)))
          (is (= {:scope :client :principal "browser:42"} (:admit-ctx-auth @seen)))
          (is (= {:scope :client :principal "browser:42"} (:exec-auth @seen)))
          (is (= {:scope :client :principal "browser:42"} (:exec-ctx-auth @seen))))))))

(deftest tool-argv-validates-positional-argv-against-declared-schemas
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value]} (server-app dir)
            tool-argv (entrypoint-value :llm/tool-argv)
            spawn-like {:arguments [{:name "task" :type :string :description "Task."}
                                    {:name "role" :type :string :optional true :description "Role."}
                                    {:name "checkpoint" :type :string :optional true :description "Checkpoint."}
                                    {:name "attachments" :type :string :optional true :description "Attachments."}
                                    {:name "max_turns" :type :integer :minimum 1 :maximum 32 :optional true :description "Max turns."}]}
            variant-tool {:variants {"list" []
                                     "copy" [{:name "template" :type :string :enum ["letter" "memo"] :description "Template."}
                                             {:name "provider" :type :string :optional true :enum ["comcast" "verizon"] :description "Provider."}]
                                     "fill" [{:name "uuid" :type :string :description "UUID."}
                                             {:name "edits" :type :object :description "Edits."}]}}
            zero-arg-tool {:arguments []}
            untyped-tool {}]
        (testing "positional argv validates :integer bounds, types, required args, and arity"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid max_turns"
                                (tool-argv spawn-like (json/write-str {:argv ["x" "" "" "" "99999"]}))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid max_turns"
                                (tool-argv spawn-like (json/write-str {:argv ["x" "" "" "" "not-a-number"]}))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Supply task"
                                (tool-argv spawn-like (json/write-str {:argv []}))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Too many arguments"
                                (tool-argv spawn-like (json/write-str {:argv ["a" "b" "c" "d" "4" "extra"]}))))
          (is (= ["x" "" "" "" "8"]
                 (tool-argv spawn-like (json/write-str {:argv ["x" "" "" "" "8"]}))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no arguments"
                                (tool-argv zero-arg-tool (json/write-str {:argv ["unexpected"]}))))
          (is (= [] (tool-argv zero-arg-tool (json/write-str {:argv []})))))

        (testing "positional argv validates :variants actions, enums, objects, and duplicate keys"
          (is (thrown? clojure.lang.ExceptionInfo
                       (tool-argv variant-tool (json/write-str {:argv ["list" "extra"]}))))
          (is (thrown? clojure.lang.ExceptionInfo
                       (tool-argv variant-tool (json/write-str {:argv ["copy" "unknown"]}))))
          (is (thrown? clojure.lang.ExceptionInfo
                       (tool-argv variant-tool (json/write-str {:argv ["copy" "letter" "other"]}))))
          (is (thrown? clojure.lang.ExceptionInfo
                       (tool-argv variant-tool (json/write-str {:argv ["fill" "u1" "not-json"]}))))
          (is (thrown? clojure.lang.ExceptionInfo
                       (tool-argv variant-tool (json/write-str {:argv ["fill" "u1" "{\"a\":\"1\",\"a\":\"2\"}"]}))))
          (is (= ["copy" "letter" "comcast"]
                 (tool-argv variant-tool (json/write-str {:argv ["copy" "letter" "comcast"]}))))
          (is (= ["fill" "u1" "{\"a\":\"1\"}"]
                 (tool-argv variant-tool (json/write-str {:argv ["fill" "u1" "{\"a\":\"1\"}"]})))))

        (testing "untyped tools (no :arguments or :variants) still accept raw argv"
          (is (= ["anything" "99999"]
                 (tool-argv untyped-tool (json/write-str {:argv ["anything" "99999"]})))))

        (testing "deeply nested JSON in tool-argv throws clean invalid_arguments instead of StackOverflowError"
          (let [deep (str (apply str (repeat 7000 "[")) (apply str (repeat 7000 "]")))
                err (try (tool-argv untyped-tool deep)
                         (catch clojure.lang.ExceptionInfo e (ex-data e)))]
            (is (= "invalid_arguments" (:tool-status err)))))))))

(deftest round2-server-presentation-redaction-bigint-overflow-and-case-reserved-prefixes
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (server-app dir)]
        (testing "R2-P2: current-presentation strips :windows-executable and :windows-bundle-builder"
          ((:register-entrypoint app) :desktop/presentation
           {:name "WinApp"
            :bundle-builder "/secret/b"
            :watch-files ["/secret/w"]
            :watch-plugin "p"
            :windows-executable "C:\\secret\\Cordis.exe"
            :windows-bundle-builder "C:\\secret\\build.ps1"}
           {:accepts? map?})
          (let [p-resp (req app {:method :get :uri "/v1/presentation" :auth {:scope :client}})
                s-resp (req app {:method :get :uri "/v1/state" :auth {:scope :client}})]
            (is (= 200 (:status p-resp)))
            (is (= 200 (:status s-resp)))
            (doseq [k [:bundle-builder :watch-files :watch-plugin :windows-executable :windows-bundle-builder]]
              (is (not (contains? (:json p-resp) k)) (str "/v1/presentation leaked " k))
              (is (not (contains? (get-in s-resp [:json :presentation]) k)) (str "/v1/state leaked " k)))))

        (testing "R2-P3: JSON BigInt overflow returns HTTP 400 instead of 500"
          (let [tid (get-in (req app {:method :post :uri "/v1/threads" :body {:title "BigInt"}})
                            [:json :thread :id])
                fork-resp (req app {:method :post :uri (str "/v1/threads/" tid "/fork")
                                    :body "{\"turn\": 999999999999999999999999999}"})
                run-resp (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                                   :body "{\"prompt\":\"hi\",\"expected-head\": 999999999999999999999999999}"})
                {:keys [parse-pos-int parse-non-neg-int]} (entrypoint-value :server/helpers)]
            (is (= 400 (:status fork-resp)))
            (is (= "bad-request" (get-in fork-resp [:json :error :reason])))
            (is (= 400 (:status run-resp)))
            (is (= "bad-request" (get-in run-resp [:json :error :reason])))
            (is (= :bad-request (:reason (try (parse-pos-int 999999999999999999999999999N "id")
                                              nil
                                              (catch clojure.lang.ExceptionInfo e (ex-data e))))))
            (is (= :bad-request (:reason (try (parse-non-neg-int 999999999999999999999999999N "turn")
                                              nil
                                              (catch clojure.lang.ExceptionInfo e (ex-data e))))))))

        (testing "R2-P3: matches-reserved-prefix? rejects uppercase/mixed-case reserved prefixes"
          (doseq [bad-path ["/AUTH/evil" "/Auth/pair" "/V1/plugins/hijack" "/v1/Plugins"]]
            (is (thrown? clojure.lang.ExceptionInfo
                         (attach! {:target :server/routes
                                   :extends {:server/routes
                                             {:conj {:method :post :path bad-path
                                                     :scope :public :handler (constantly {:status 200})}}}}))
                (str "Expected case-insensitive reserved-prefix rejection for " bad-path))))))))

(deftest stage3-global-workspace-content-lightweight-reload-and-stream-eviction
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value register-entrypoint] :as app}
            (server-app dir)]
        (testing "workspace content validates relative paths and serves files globally without scope params"
          (let [uploaded (req app {:method :post :uri "/v1/workspace/files"
                                   :headers {"X-Workspace-Path" "cases/scoped.txt"}
                                   :body (.getBytes "Scoped bytes" "UTF-8")})
                uuid (get-in uploaded [:json :uuid])]
            (is (= 201 (:status uploaded)))
            (is (= "cases/scoped.txt" (get-in uploaded [:json :path])))
            (doseq [bad-uri ["/v1/workspace/files/content"
                             "/v1/workspace/files/content?path=..%2Fescape.txt"
                             "/v1/workspace/files/content?path=CON.txt"]]
              (let [r (req app {:method :get :uri bad-uri})]
                (is (= 400 (:status r)) (str "Expected 400 for " bad-uri))
                (is (= "bad-request" (get-in r [:json :error :reason])))))
            (let [r1 (req app {:method :get :uri (str "/v1/workspace/files/" uuid "/content")})
                  r2 (req app {:method :get :uri "/v1/workspace/files/content?path=cases%2Fscoped.txt"})]
              (is (= 200 (:status r1)))
              (is (= "Scoped bytes" (slurp (:body r1) :encoding "UTF-8")))
              (is (= 200 (:status r2)))
              (is (= "Scoped bytes" (slurp (:body r2) :encoding "UTF-8"))))))

        (testing "POST /v1/plugins/reload emits lightweight :durable? false plugin.reloaded without CSS blobs"
          (let [store ((entrypoint-value :threads/store) app)
                published (atom [])]
            (attach! {:target :harness/events
                      :transform (fn [ev]
                                   (update ev :publish!
                                           (fn [orig]
                                             (fn [ctx st event]
                                               (swap! published conj event)
                                               (orig ctx st event)))))})
            (let [r (req (assoc app :reload-plugin! (constantly nil))
                         {:method :post :uri "/v1/plugins/reload"
                          :body {:id "cordis/plugins/llm/server"}})
                  reloaded-ev (some #(when (= "plugin.reloaded" (:type %)) %) @published)]
              (is (= 200 (:status r)))
              (is (some? reloaded-ev))
              (is (false? (:durable? reloaded-ev)))
              (is (= {:id "cordis/plugins/llm/server"} (:payload reloaded-ev)))
              (is (not (contains? (:payload reloaded-ev) :presentation)))
              (is (not (contains? (:payload reloaded-ev) :css))))))

        (testing "stream.evicted is emitted when :events-after reports :evicted? true"
          (attach! {:target :harness/events
                    :transform (fn [ev]
                                 (assoc ev
                                        :latest-cursor (constantly 42)
                                        :events-after (fn [_ _ _ _]
                                                        {:events [] :latest-seq 42 :evicted? true})))})
          (let [stream-resp (req app {:method :get :uri "/v1/events?after=5"})
                seen (atom [])
                close! ((:open! (:body stream-resp)) #(swap! seen conj %))]
            (try
              (is (= 1 (count @seen)))
              (is (= "stream.evicted" (:type (first @seen))))
              (is (= {:reason "cursor-pruned" :cursor 42} (:payload (first @seen))))
              (finally (close!)))))

        (testing "search scope events are isolated by principal for non-admin subscribers"
          (let [store ((entrypoint-value :threads/store) app)
                seen-a (atom [])
                seen-b (atom [])
                seen-admin (atom [])
                open-for (fn [auth sink]
                           (let [resp (req app {:method :get :uri "/v1/events?after=42&scope=search"
                                                :auth auth :store store})]
                             ((:open! (:body resp)) #(swap! sink conj %))))
                c-a (open-for {:scope :client :principal "client-a"} seen-a)
                c-b (open-for {:scope :client :principal "client-b"} seen-b)
                c-adm (open-for {:scope :admin :principal "admin"} seen-admin)]
            (try
              ((:publish! (entrypoint-value :harness/events)) app store
               {:durable? false :scope "search" :type "search.progress"
                :payload {:principal "client-a" :request-id "req-1" :scanned 3}})
              ;; Events without :principal must never broadcast to non-admin clients.
              ((:publish! (entrypoint-value :harness/events)) app store
               {:durable? false :scope "search" :type "search.progress"
                :payload {:request-id "req-anon" :scanned 1}})
              (is (= 1 (count @seen-a)))
              (is (= 0 (count @seen-b)))
              (is (= 2 (count @seen-admin)))
              (finally (c-a) (c-b) (c-adm)))))

        (testing "bulk POST /v1/plugins/reload skips protected sandbox/tools under cordis.main guard while single-id rejects 403"
          (let [protected #{"cordis/plugins/llm/sandbox" "cordis/plugins/llm/tools"}
                reloaded (atom [])
                guarded-ctx (assoc app
                                   :list-plugins (fn []
                                                   [{:id "cordis/plugins/startup" :attached? true :phases [:active]}
                                                    {:id "cordis/plugins/llm/sandbox" :attached? true :phases [:active]}
                                                    {:id "cordis/plugins/llm/tools" :attached? true :phases [:active]}
                                                    {:id "cordis/plugins/llm/events" :attached? true :phases [:active]}])
                                   :reload-plugin! (fn [id]
                                                     (when (contains? protected id)
                                                       (throw (ex-info (str "Protected plugin " id) {:reason :forbidden})))
                                                     (swap! reloaded conj id)
                                                     true))
                bulk-resp (req guarded-ctx {:method :post :uri "/v1/plugins/reload"
                                            :auth {:scope :admin :principal "admin"}
                                            :body {}})
                single-resp (req guarded-ctx {:method :post :uri "/v1/plugins/reload"
                                              :auth {:scope :admin :principal "admin"}
                                              :body {:id "cordis/plugins/llm/sandbox"}})]
            (is (= 200 (:status bulk-resp)))
            (is (empty? (get-in bulk-resp [:json :errors])))
            (is (= ["cordis/plugins/llm/events"] (get-in bulk-resp [:json :reloaded])))
            (is (= ["cordis/plugins/llm/events"] @reloaded))
            (is (= 403 (:status single-resp)))))

        (testing "collect-scopes sorts :chat/extensions deterministically by key"
          (let [order (atom [])]
            (attach! {:target :llm/complete!
                      :transform (constantly (constantly {:message {:role "assistant" :content "ok"}}))})
            (attach! {:target :chat/extensions
                      :extends {:chat/extensions
                                {:merge-unique
                                 {:z-ext {:scope (fn [_] (swap! order conj :z-ext) {:z 1})}
                                  :a-ext {:scope (fn [_] (swap! order conj :a-ext) {:a 1})}
                                  :m-ext {:scope (fn [_] (swap! order conj :m-ext) {:m 1})}}}}})
            (let [tid (get-in (req app {:method :post :uri "/v1/threads" :body {:title "Scope Order"}})
                              [:json :thread :id])
                  r (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                              :body {:prompt "Hi" :sync true}})]
              (is (= 200 (:status r)))
              (is (= [:a-ext :m-ext :z-ext] @order)))))))))

(deftest idempotent-run-retry-succeeds-after-attached-file-deleted
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach!] :as app} (server-app dir)
            _ (attach! {:target :llm/complete!
                        :transform (constantly (constantly {:message {:role "assistant" :content "Ack"}}))})
            tid (get-in (req app {:method :post :uri "/v1/threads" :body {:title "Idem Attachment"}})
                        [:json :thread :id])
            up (req app {:method :post :uri "/v1/workspace/files?filename=ephemeral.txt"
                         :body (.getBytes "Temporary attachment" "UTF-8")})
            uuid (get-in up [:json :uuid])
            first-run (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                                :headers {"Idempotency-Key" "idem-ephemeral-1"}
                                :body {:prompt "Summarize" :attachments [uuid] :sync true}})
            run-id (get-in first-run [:json :run :id])]
        (is (= 200 (:status first-run)))
        (is (= 200 (:status (req app {:method :delete :uri (str "/v1/workspace/files/" uuid)}))))
        ;; Retrying with the same Idempotency-Key and same attachment refs returns 202 duplicate, NOT 404.
        (let [retry (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                              :headers {"Idempotency-Key" "idem-ephemeral-1"}
                              :body {:prompt "Summarize" :attachments [uuid]}})
              conflict (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                                 :headers {"Idempotency-Key" "idem-ephemeral-1"}
                                 :body {:prompt "Summarize" :attachments ["different.txt"]}})]
          (is (= 202 (:status retry)))
          (is (true? (get-in retry [:json :duplicate])))
          (is (= run-id (get-in retry [:json :run :id])))
          (is (= 409 (:status conflict)))
          (is (= "idempotency-conflict" (get-in conflict [:json :error :reason]))))))))

(deftest phase2-server-quarantine-gate-all-endpoints
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (server-app dir)
            store ((entrypoint-value :threads/store) app)
            tid (get-in (req app {:method :post :uri "/v1/threads" :body {:title "Quarantine Gate"}})
                        [:json :thread :id])
            up-img (req app {:method :post :uri "/v1/workspace/files?path=evidence/suspect.png"
                             :body (.getBytes "fake-png-bytes" "UTF-8")})
            up-vid (req app {:method :post :uri "/v1/workspace/files?path=evidence/suspect.mp4"
                             :body (.getBytes "fake-mp4-bytes" "UTF-8")})
            up-ok (req app {:method :post :uri "/v1/workspace/files?path=evidence/clean.txt"
                            :body (.getBytes "clean-bytes" "UTF-8")})
            img-uuid (get-in up-img [:json :uuid])
            vid-uuid (get-in up-vid [:json :uuid])
            ok-uuid (get-in up-ok [:json :uuid])
            ;; Pre-mint a valid video stream token BEFORE quarantine is active to prove /stream ALSO re-checks quarantine!
            pre-mt (req app {:method :post :uri (str "/v1/attachments/" vid-uuid "/media-token") :body {}})
            stream-tok (get-in pre-mt [:json :token])
            quarantined-uuids (atom #{img-uuid vid-uuid})
            quarantined-paths (atom #{"evidence/suspect.png" "evidence/suspect.mp4"})]
        (is (= 201 (:status pre-mt)))
        (is (string? stream-tok))
        ;; Register 3-arity :workspace/quarantine-check that REQUIRES non-nil context
        (let [seen-ctx-count (atom 0)
              h-q3 (attach! {:provides {:workspace/quarantine-check
                                        (fn
                                          ([_st _file-or-uuid] nil)
                                          ([ctx _st file-or-uuid]
                                           (when (some? ctx)
                                             (swap! seen-ctx-count inc)
                                             (cond
                                               (and (string? file-or-uuid)
                                                    (or (contains? @quarantined-uuids file-or-uuid)
                                                        (contains? @quarantined-paths file-or-uuid)))
                                               {:quarantined true :reason "Quarantined test exhibit"}
                                               (and (map? file-or-uuid)
                                                    (or (contains? @quarantined-uuids (:uuid file-or-uuid))
                                                        (contains? @quarantined-paths (:path file-or-uuid))))
                                               {:quarantined true :reason "Quarantined test exhibit"}
                                               :else nil))))
                                        :documents/open-source
                                        (fn [_ctx _history body]
                                          {:kind :video :uuid (or (:uuid body) vid-uuid) :name "suspect.mp4"})}})]
          (try
            (testing "GET /v1/workspace/files/:uuid/content fails closed with 403 quarantined (passing context to 3-arity checker)"
              (let [r (req app {:method :get :uri (str "/v1/workspace/files/" img-uuid "/content")})]
                (is (= 403 (:status r)))
                (is (= "quarantined" (get-in r [:json :error])))
                (is (= "Quarantined test exhibit" (get-in r [:json :message])))
                (is (pos? @seen-ctx-count))))
            (testing "GET /v1/workspace/files/content?path=... fails closed with 403 quarantined"
              (let [r (req app {:method :get :uri "/v1/workspace/files/content?path=evidence%2Fsuspect.png"})]
                (is (= 403 (:status r)))
                (is (= "quarantined" (get-in r [:json :error])))))
            (testing "POST /v1/attachments/:uuid/media-token fails closed with 403 quarantined"
              (let [r (req app {:method :post :uri (str "/v1/attachments/" vid-uuid "/media-token") :body {}})]
                (is (= 403 (:status r)))
                (is (= "quarantined" (get-in r [:json :error])))
                (is (nil? (get-in r [:json :token])))))
            (testing "GET /v1/attachments/:uuid/stream fails closed with 403 quarantined even with a pre-minted valid token"
              (let [r (req app {:method :get :uri (str "/v1/attachments/" vid-uuid "/stream?mt=" stream-tok)
                                :auth {:scope :public}})]
                (is (= 403 (:status r)))
                (is (= "quarantined" (get-in r [:json :error])))))
            (testing "POST /v1/threads/:id/sources/open and /v1/workspace/sources/open fail closed 403 and never emit URLs"
              (doseq [uri [(str "/v1/threads/" tid "/sources/open")
                           "/v1/workspace/sources/open"]]
                (let [r1 (req app {:method :post :uri uri :body {:uuid vid-uuid}})
                      ;; Also test when request omits uuid/path and open-source returns a quarantined preview map!
                      r2 (req app {:method :post :uri uri :body {:op "open"}})]
                  (is (= 403 (:status r1)))
                  (is (= "quarantined" (get-in r1 [:json :error])))
                  (is (nil? (get-in r1 [:json :content-url])))
                  (is (nil? (get-in r1 [:json :video-viewer-url])))
                  (is (= 403 (:status r2)))
                  (is (= "quarantined" (get-in r2 [:json :error]))))))
            (testing "POST /v1/threads/:id/runs rejects quarantined attachments by UUID or path with 403"
              (doseq [att-ref [img-uuid "evidence/suspect.png"]]
                (let [r (req app {:method :post :uri (str "/v1/threads/" tid "/runs")
                                  :body {:prompt "Inspect exhibit" :attachments [att-ref]}})]
                  (is (= 403 (:status r)))
                  (is (= "quarantined" (get-in r [:json :error]))))))
            (testing "non-quarantined files still serve 200 cleanly"
              (let [r (req app {:method :get :uri (str "/v1/workspace/files/" ok-uuid "/content")})]
                (is (= 200 (:status r)))
                (is (= "clean-bytes" (slurp (:body r) :encoding "UTF-8")))))
            (finally
              ((:detach! app) h-q3))))
        ;; Verify 2-arity :workspace/quarantine-check fallback still works for legacy callers
        (let [h-q2 (attach! {:provides {:workspace/quarantine-check
                                        (fn [_st file-or-uuid]
                                          (when (= img-uuid (if (map? file-or-uuid) (:uuid file-or-uuid) file-or-uuid))
                                            {:quarantined true :reason "Legacy 2-arity quarantine"}))}})]
          (try
            (let [r (req app {:method :get :uri (str "/v1/workspace/files/" img-uuid "/content")})]
              (is (= 403 (:status r)))
              (is (= "quarantined" (get-in r [:json :error]))))
            (finally
              ((:detach! app) h-q2))))))))

(deftest phase2-computer-use-available-flattens-nested-routes
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach!] :as app} (server-app dir)]
        (is (false? (get-in (req app {:method :get :uri "/v1/state"}) [:json :computer_use_available])))
        ;; Register computer-use status route as a nested vector via :conj (exact pattern used by computer-use.clj:1785)
        (attach! {:target :server/routes
                  :extends {:server/routes
                            {:conj [{:method :get :path "/v1/computer-use/status" :scope :client
                                     :handler (constantly {:status 200 :headers {} :body "{}"})}]}}})
        (is (true? (get-in (req app {:method :get :uri "/v1/state"}) [:json :computer_use_available]))
            "/v1/state must flatten nested :server/routes vectors when checking computer_use_available")))))

(deftest phase2-admit-resolves-attachments-outside-sqlite-write-tx-and-no-busy
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (server-app dir)
            store ((entrypoint-value :threads/store) app)
            runs (entrypoint-value :harness/runs)
            attachments (entrypoint-value :harness/attachments)
            sql (entrypoint-value :threads/sql)
            ws-root ((:workspace-root attachments) app)
            disk-file (io/file (.toFile ws-root) "big-unhashed.bin")
            _ (spit disk-file (apply str (repeat 2048 "A")) :encoding "UTF-8")
            ;; list-files inserts the disk file with sha256 = ""
            listed ((:list-files attachments) app store)
            uuid (:uuid (first (:files listed)))
            in-resolve (CountDownLatch. 1)
            release-resolve (CountDownLatch. 1)
            in-write-tx? (atom false)
            observed-in-write? (atom nil)]
        (is (string? uuid))
        ;; 1. open-content must NOT force synchronous SHA-256 hashing when sha256 is blank
        (let [opened ((:open-content attachments) app store {:uuid uuid})
              db-sha (:sha256 (first (sql store false #((:query %) "SELECT sha256 FROM workspace_files WHERE uuid = ?" uuid))))]
          (is (some? (:file opened)))
          (is (= "" db-sha) "open-content/Range path must not synchronously rehash blank sha256"))
        ;; 2. Instrument :threads/sql to detect if resolve-attachments! runs inside BEGIN IMMEDIATE,
        ;;    and prove a concurrent SQLite writer succeeds without SQLITE_BUSY while resolve-attachments! blocks.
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
        (let [tid1 (get-in (req app {:method :post :uri "/v1/threads" :body {:title "T1"}}) [:json :thread :id])
              admit-fut (future
                          ((:admit! runs) app store
                           {:thread-id tid1
                            :prompt "Inspect big file"
                            :attachment-refs [uuid]
                            :resolve-attachments!
                            (fn []
                              (reset! observed-in-write? @in-write-tx?)
                              (.countDown in-resolve)
                              (.await release-resolve 5 TimeUnit/SECONDS)
                              [((:resolve-file attachments) app store uuid)])}))]
          (try
            (is (.await in-resolve 2 TimeUnit/SECONDS))
            (is (false? @observed-in-write?)
                "resolve-attachments! must run OUTSIDE runs/admit!'s BEGIN IMMEDIATE write transaction")
            ;; Concurrent SQLite write must succeed immediately (zero SQLITE_BUSY!) while admit! is resolving/hashing.
            (let [t2 ((entrypoint-value :threads/new!) store "Concurrent writer during hash")]
              (is (pos-int? (:id t2))))
            (.countDown release-resolve)
            (let [res @admit-fut]
              (is (= "queued" (get-in res [:run :status])))
              ((:cancel! runs) app store (get-in res [:run :id])))
            (finally
              (.countDown release-resolve))))))))

(deftest phase2-runs-deadline-uses-scheduler-and-cancels-cleanly
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value inspect-resources] :as app} (server-app dir)
            store ((entrypoint-value :threads/store) app)
            runs (entrypoint-value :harness/runs)
            started (CountDownLatch. 1)
            cancelled (CountDownLatch. 1)]
        (is (contains? (:current (inspect-resources)) :llm.runs/deadline-scheduler)
            "llm/runs must declare managed :llm.runs/deadline-scheduler resource")
        (attach! {:target :llm/complete!
                  :transform (constantly
                               (fn [ctx _ _]
                                 ((:chat/with-cancel ctx)
                                  #(.countDown cancelled)
                                  (fn []
                                    (.countDown started)
                                    (.await cancelled 5 TimeUnit/SECONDS)
                                    (throw (ex-info "interrupted" {}))))))})
        (let [tid (get-in (req app {:method :post :uri "/v1/threads" :body {:title "Deadline"}}) [:json :thread :id])
              {:keys [run thread]} ((:admit! runs) app store {:thread-id tid :prompt "Wait"})
              fut (future
                    (try
                      ((:execute-run! runs) app store run thread
                       {:deadline-at (+ (System/currentTimeMillis) 120)})
                      :completed
                      (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))]
          (is (.await started 2 TimeUnit/SECONDS))
          (is (.await cancelled 2 TimeUnit/SECONDS) "Scheduled deadline must invoke cancel hook")
          (is (= :stopped @fut)))))))

(deftest quarantine-check-fails-closed-and-search-events-filter-principal-in-sql
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [register-entrypoint entrypoint-value] :as app} (server-app dir)
            store ((entrypoint-value :threads/store) app)
            attachments (entrypoint-value :harness/attachments)
            events (entrypoint-value :harness/events)
            doc ((:upload! attachments) app store {:path "secret.txt"
                                                   :content-type "text/plain"
                                                   :bytes (.getBytes "top secret" "UTF-8")})
            uuid (:uuid doc)
            mode (atom :blocked)]
        (register-entrypoint
          :workspace/quarantine-check
          (fn
            ([_store _ref] {:quarantined false})
            ([_ctx _store _ref]
             (case @mode
               :blocked {:blocked? true :reason "evidence-quarantined"}
               :locked {:quarantined false :locked true :reason "4A locked"}
               :error-map {:error "db down"}
               :empty-map {}
               :arity-throw (throw (clojure.lang.ArityException. 99 "internal-helper"))
               :throw (throw (RuntimeException. "quarantine DB error"))
               :malformed :unexpected
               :allow-nil nil
               :allow {:quarantined false :blocked? false}))))
        (doseq [m [:blocked :locked :error-map :empty-map :arity-throw :throw :malformed]]
          (reset! mode m)
          (let [resp (req app {:method :get :uri (str "/v1/workspace/files/" uuid "/content")})]
            (is (= 403 (:status resp))
                (str "Quarantine check mode " m " must fail closed with 403"))))
        (doseq [m [:allow-nil :allow]]
          (reset! mode m)
          (let [ok-resp (req app {:method :get :uri (str "/v1/workspace/files/" uuid "/content")})]
            (is (= 200 (:status ok-resp)))))

        (testing "events/since filters durable search events by principal in SQL"
          ((:publish! events) app store {:durable? true :scope "search" :type "search.done"
                                         :payload {:principal "browser:alice" :hits 3}})
          ((:publish! events) app store {:durable? true :scope "search" :type "search.done"
                                         :payload {:principal "browser:bob" :hits 1}})
          (let [alice-evs ((:since events) app store 0 {:scope "search" :auth-scope :client :auth-principal "browser:alice"})
                bob-evs ((:since events) app store 0 {:scope "search" :auth-scope :client :auth-principal "browser:bob"})
                admin-evs ((:since events) app store 0 {:scope "search" :auth-scope :admin :auth-principal "master"})]
            (is (= ["browser:alice"] (mapv #(get-in % [:payload :principal]) alice-evs)))
            (is (= ["browser:bob"] (mapv #(get-in % [:payload :principal]) bob-evs)))
            (is (= 2 (count admin-evs)))))

        (testing "Platform P1 #5: runs/cancel! marks local control stopped BEFORE slow external subscriber runs"
          (let [runs (entrypoint-value :harness/runs)
                ctrl ((:run-control runs))
                started (CountDownLatch. 1)
                sub-entered (CountDownLatch. 1)
                release-sub (CountDownLatch. 1)
                stopped-before-sub? (atom nil)
                unsub ((:subscribe events)
                       {:store store
                        :scope "run"
                        :on-event (fn [ev]
                                    (when (= "run.cancelling" (:type ev))
                                      (reset! stopped-before-sub? ((:stopped? ctrl)))
                                      (.countDown sub-entered)
                                      (.await release-sub 3 TimeUnit/SECONDS)))})
                h-llm ((:attach! app) {:target :llm/complete!
                                       :transform (constantly
                                                    (fn [ctx _ _]
                                                      ((:chat/with-cancel ctx)
                                                       (constantly nil)
                                                       (fn []
                                                         (.countDown started)
                                                         (.await release-sub 3 TimeUnit/SECONDS)
                                                         (throw (ex-info "stopped" {:reason :stopped}))))))})]
            (try
              (let [tid (get-in (req app {:method :post :uri "/v1/threads" :body {:title "CancelOrder"}}) [:json :thread :id])
                    {:keys [run thread]} ((:admit! runs) app store {:thread-id tid :prompt "Hold"})
                    exec-fut (future (try ((:execute-run! runs) app store run thread {:control ctrl}) (catch Exception _ :stopped)))
                    _ (is (.await started 2 TimeUnit/SECONDS))
                    cancel-fut (future ((:cancel! runs) app store (:id run)))]
                (is (.await sub-entered 2 TimeUnit/SECONDS))
                (is (true? @stopped-before-sub?)
                    "Local run control must be marked stopped BEFORE run.cancelling subscriber runs")
                (.countDown release-sub)
                @cancel-fut
                @exec-fut)
              (finally
                (.countDown release-sub)
                (unsub)
                ((:detach! app) h-llm)))))

        (testing "missing :workspace/quarantine-check fails closed on restricted store or _ingest, and stripped context resolves host authority"
          (let [att (entrypoint-value :harness/attachments)
                doc ((:upload! att) app store {:path "cases/p07-check.txt"
                                               :content-type "text/plain"
                                               :bytes (.getBytes "sensitive content" "UTF-8")})
                u (:uuid doc)]
            ;; 1. Embedded caller with stripped context {} (no :entrypoint-value) still resolves host :workspace/quarantine-check.
            (reset! mode :quarantined)
            (let [stripped-resp ((entrypoint-value :server/request)
                                 {}
                                 {:method :get :uri (str "/v1/workspace/files/" u "/content") :store store})]
              (is (= 403 (:status stripped-resp))
                  "Stripped embedded context without :entrypoint-value must fall back to host quarantine authority"))
            (reset! mode :nil)
            ;; 2. Separate standalone app WITHOUT :workspace/quarantine-check: clean store allows,
            ;;    registered quarantine detector or _ingest dir fails closed with 403.
            (let [dir2 (io/file dir "standalone-b2")]
              (.mkdirs dir2)
              (let [{ep2 :entrypoint-value attach2! :attach! :as app2} (server-app dir2)
                    store2 ((ep2 :threads/store) app2)
                    att2 (ep2 :harness/attachments)
                    restricted? (atom false)
                    _ (attach2! {:target :workspace/quarantine-detectors
                                 :extends {:workspace/quarantine-detectors
                                           {:assoc-unique [:test-detector (fn [_ _] @restricted?)]}}})
                    doc2 ((:upload! att2) app2 store2 {:path "clean.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "standalone ok" "UTF-8")})
                    u2 (:uuid doc2)]
                (try
                  (is (= 200 (:status (req app2 {:method :get :uri (str "/v1/workspace/files/" u2 "/content") :store store2})))
                      "Clean standalone workspace must allow file access")
                  ;; Trigger detector -> must fail closed 403 without authority!
                  (reset! restricted? true)
                  (is (= 403 (:status (req app2 {:method :get :uri (str "/v1/workspace/files/" u2 "/content") :store store2})))
                      "Workspace with active quarantine detector and missing authority must fail closed 403")
                  ;; Clear detector, create _ingest directory -> must also fail closed 403!
                  (reset! restricted? false)
                  (is (= 200 (:status (req app2 {:method :get :uri (str "/v1/workspace/files/" u2 "/content") :store store2}))))
                  (.mkdirs (io/file (str ((:workspace-root att2) app2)) "_ingest"))
                  (is (= 403 (:status (req app2 {:method :get :uri (str "/v1/workspace/files/" u2 "/content") :store store2})))
                      "Workspace with _ingest directory and missing authority must fail closed 403")
                  ;; Caller context supplying a forged empty :workspace/root must NOT bypass host root _ingest check.
                  (let [host-root-str (str ((:workspace-root att2) app2))
                        _ ((:register-entrypoint app2) :workspace/root host-root-str {:accepts? string? :unmodifiable true})
                        fake-root (io/file dir2 "empty-fake-root")
                        _ (.mkdirs fake-root)
                        forged-ctx (assoc app2 :workspace/root (.getAbsolutePath fake-root))]
                    (is (= 403 (:status ((ep2 :server/request) forged-ctx
                                         {:method :get :uri (str "/v1/workspace/files/" u2 "/content") :store store2})))
                        "Forged caller :workspace/root must not hide host workspace _ingest"))
                  (finally ((:close! app2))))))))))))

(deftest async-title-generation
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (server-app dir)
            app (assoc app :llm/title-model "fast/title-model")
            store ((entrypoint-value :threads/store) app)
            events (entrypoint-value :harness/events)
            att (entrypoint-value :harness/attachments)
            doc ((:upload! att) app store {:path "secret-doc.pdf"
                                           :content-type "application/pdf"
                                           :bytes (.getBytes "%PDF-1.4 secret" "UTF-8")})
            title-calls (atom [])
            title-started (atom (CountDownLatch. 1))
            title-gate (atom (CountDownLatch. 1))
            title-response (atom (fn [_] {:message {:role "assistant"
                                                    :content "  \"**Quarterly Roadmap Draft.**\"\nExtra explanation  "}
                                          :model "fast/title-model"
                                          :finish-reason "stop"}))
            updated-events (atom [])
            updated-latch (atom (CountDownLatch. 1))
            unsub ((:subscribe events)
                   {:store store
                    :scope "thread"
                    :on-event (fn [ev]
                                (when (= "thread.updated" (:type ev))
                                  (swap! updated-events conj ev)
                                  (.countDown ^CountDownLatch @updated-latch)))})]
        (try
          ;; Install a chat extension with sensitive scope & tools to prove
          ;; the title-generation request excludes both.
          (attach! {:target :chat/extensions
                    :extends {:chat/extensions
                              {:assoc-unique
                               [:title-test-ext
                                {:scope (fn [_] {:scope-id 42 :prompt-context "SENSITIVE SCOPE CONTEXT DO NOT LEAK"})
                                 :tools (constantly {"secret_tool" {:description "Secret tool" :arguments []
                                                                    :invoke! (fn [_ _] {:status "succeeded" :stdout "" :stderr ""})}})}]}}})
          (attach! {:target :llm/complete!
                    :transform (constantly
                                 (fn [ctx messages emit!]
                                   (if (= "fast/title-model" (:llm/model-override ctx))
                                     (do
                                       (swap! title-calls conj {:ctx ctx :messages messages})
                                       (.countDown ^CountDownLatch @title-started)
                                       (.await ^CountDownLatch @title-gate 5 TimeUnit/SECONDS)
                                       (@title-response {:ctx ctx :messages messages}))
                                     (do
                                       (emit! "Main assistant reply")
                                       {:message {:role "assistant" :content "Main assistant reply"}
                                        :model "main/model"
                                        :finish-reason "stop"}))))})

          (testing "async invocation, configured title model, prompt-only payload, sanitization, persistence & thread.updated event"
            (let [created (req app {:method :post :uri "/v1/threads" :body {}})
                  tid (get-in created [:json :thread :id])]
              (is (= 201 (:status created)))
              (is (= "New conversation" (get-in created [:json :thread :title])))
              ;; Run admission returns 202 immediately even while title-gen is blocked on title-gate.
              (let [admit (req app {:method :post
                                    :uri (str "/v1/threads/" tid "/runs")
                                    :body {:prompt "Help me draft a quarterly roadmap"
                                           :attachments [(:uuid doc)]}})]
                (is (= 202 (:status admit)))
                (is (.await ^CountDownLatch @title-started 5 TimeUnit/SECONDS)
                    "Title generation must start asynchronously in the background")
                (is (= 1 (count @title-calls)))
                (let [{:keys [ctx messages]} (first @title-calls)
                      content (:content (first messages))]
                  (is (= "fast/title-model" (:llm/model-override ctx))
                      "Title generation must target configured title model")
                  (is (false? (:llm/stream? ctx)))
                  (is (= 16384 (long (or (:llm/max-output-tokens ctx) 0)))
                      "Title generation must give thinking models 16384 output tokens so thinking does not starve visible text")
                  (is (nil? (:chat/tools ctx)) "Title generation must not receive tool definitions")
                  (is (nil? (:llm/server-tools ctx)) "Title generation must not receive server tools")
                  (is (= 1 (count messages)) "Title generation must send only a single user prompt message")
                  (is (= "user" (:role (first messages))))
                  (is (str/includes? content "Help me draft a quarterly roadmap"))
                  (is (not (str/includes? content "secret-doc.pdf"))
                      "Title generation must not include attachment filenames")
                  (is (not (str/includes? content (:uuid doc)))
                      "Title generation must not include attachment UUIDs")
                  (is (not (str/includes? content "SENSITIVE SCOPE CONTEXT"))
                      "Title generation must not include extension scope context"))
                ;; Release title-gen and verify sanitized title persistence & live broadcast.
                (.countDown ^CountDownLatch @title-gate)
                (is (.await ^CountDownLatch @updated-latch 5 TimeUnit/SECONDS)
                    "Persisting generated title must emit thread.updated event")
                (let [ev (last @updated-events)
                      view (req app {:method :get :uri (str "/v1/threads/" tid)})]
                  (is (= "Quarterly Roadmap Draft" (get-in ev [:payload :thread :title])))
                  (is (= "Quarterly Roadmap Draft" (get-in view [:json :thread :title]))))
                ;; Wait for main run to finish, then send a follow-up turn: must NOT re-trigger title-gen.
                (loop [i 0]
                  (let [st (get-in (req app {:method :get :uri (str "/v1/runs/" (get-in admit [:json :run :id]))})
                                   [:json :run :status])]
                    (when (and (< i 50) (not= "completed" st))
                      (Thread/sleep 20)
                      (recur (inc i)))))
                (let [follow (req app {:method :post
                                       :uri (str "/v1/threads/" tid "/runs")
                                       :body {:prompt "Follow-up question" :sync true}})]
                  (is (= 200 (:status follow)))
                  (Thread/sleep 50)
                  (is (= 1 (count @title-calls))
                      "Follow-up turns must not re-trigger title generation")))))

          (testing "custom pre-existing title is never overwritten and does not invoke Hydrogen"
            (reset! title-calls [])
            (let [created (req app {:method :post :uri "/v1/threads" :body {:title "Custom Case Title"}})
                  tid (get-in created [:json :thread :id])
                  run (req app {:method :post
                                :uri (str "/v1/threads/" tid "/runs")
                                :body {:prompt "Analyze the phone extraction" :sync true}})]
              (is (= 200 (:status run)))
              (Thread/sleep 50)
              (is (empty? @title-calls))
              (is (= "Custom Case Title"
                     (get-in (req app {:method :get :uri (str "/v1/threads/" tid)}) [:json :thread :title])))))

          (testing "concurrent manual rename while Hydrogen is in flight is preserved"
            (reset! title-calls [])
            (reset! title-started (CountDownLatch. 1))
            (reset! title-gate (CountDownLatch. 1))
            (reset! title-response (fn [_] {:message {:role "assistant" :content "Late Generated Title"}
                                            :model "fast/title-model"
                                            :finish-reason "stop"}))
            (let [created (req app {:method :post :uri "/v1/threads" :body {:title "New conversation"}})
                  tid (get-in created [:json :thread :id])
                  admit (req app {:method :post
                                  :uri (str "/v1/threads/" tid "/runs")
                                  :body {:prompt "Summarize the call detail records"}})]
              (is (= 202 (:status admit)))
              (is (.await ^CountDownLatch @title-started 5 TimeUnit/SECONDS))
              ;; User manually renames the thread while Hydrogen is still generating.
              (let [renamed (req app {:method :patch
                                      :uri (str "/v1/threads/" tid)
                                      :body {:title "User Renamed Title"}})]
                (is (= 200 (:status renamed))))
              (let [ev-count-before (count @updated-events)]
                (.countDown ^CountDownLatch @title-gate)
                (Thread/sleep 100)
                (is (= "User Renamed Title"
                       (get-in (req app {:method :get :uri (str "/v1/threads/" tid)}) [:json :thread :title]))
                    "Late generated title must not overwrite user's manual rename")
                (is (= ev-count-before (count @updated-events))
                    "Skipped title write must not emit a duplicate thread.updated event"))))

          (testing "attachment-only first message (blank prompt text) autotitles using attachment filename without leaking UUID or scope"
            (reset! title-calls [])
            (reset! title-started (CountDownLatch. 1))
            (reset! title-gate (CountDownLatch. 1))
            (reset! updated-latch (CountDownLatch. 1))
            (reset! title-response (fn [_] {:message {:role "assistant"
                                                      :content "Secret Evidence PDF Review"}
                                            :model "fast/title-model"
                                            :finish-reason "stop"}))
            (let [created (req app {:method :post :uri "/v1/threads" :body {}})
                  tid (get-in created [:json :thread :id])
                  run (req app {:method :post
                                :uri (str "/v1/threads/" tid "/runs")
                                :body {:prompt "   " :attachments [(:uuid doc)] :sync true}})]
              (is (= 200 (:status run)))
              (is (.await ^CountDownLatch @title-started 5 TimeUnit/SECONDS)
                  "Attachment-only first message must trigger async title generation")
              (let [{:keys [messages]} (first @title-calls)
                    content (:content (first messages))]
                (is (str/includes? content "secret-doc.pdf")
                    "Attachment-only title prompt must include the attachment filename")
                (is (not (str/includes? content (:uuid doc)))
                    "Attachment-only title prompt must not include attachment UUIDs")
                (is (not (str/includes? content "SENSITIVE SCOPE CONTEXT"))
                    "Attachment-only title prompt must not include extension scope context"))
              (.countDown ^CountDownLatch @title-gate)
              (is (.await ^CountDownLatch @updated-latch 5 TimeUnit/SECONDS))
              (is (= "Secret Evidence PDF Review"
                     (get-in (req app {:method :get :uri (str "/v1/threads/" tid)}) [:json :thread :title])))))

          (testing "hidden threads never trigger autotitling and expose non-normal visibility in thread-info"
            (reset! title-calls [])
            (let [hidden ((entrypoint-value :threads/new!) store "New conversation" {:visibility "hidden"})
                  hid (:id hidden)
                  run (req app {:method :post
                                :uri (str "/v1/threads/" hid "/runs")
                                :body {:prompt "Background hidden intake pass" :sync true}})]
              (is (= 200 (:status run)))
              (Thread/sleep 50)
              (is (empty? @title-calls) "Hidden threads must never trigger autotitling")
              (let [view (req app {:method :get :uri (str "/v1/threads/" hid)})]
                (is (= "hidden" (get-in view [:json :thread :visibility]))
                    "thread-info must preserve non-normal visibility"))))

          (testing "graceful failure handling when Hydrogen throws an error"
            (reset! title-calls [])
            (reset! title-started (CountDownLatch. 1))
            (reset! title-gate (CountDownLatch. 1))
            (reset! title-response (fn [_] (throw (ex-info "HTTP 503. Upstream unavailable" {:status 503}))))
            (let [created (req app {:method :post :uri "/v1/threads" :body {}})
                  tid (get-in created [:json :thread :id])
                  run (req app {:method :post
                                :uri (str "/v1/threads/" tid "/runs")
                                :body {:prompt "Draft a summary of quarterly metrics" :sync true}})]
              (is (= 200 (:status run)) "Main chat run must succeed even if title generation fails")
              (is (= "completed" (get-in run [:json :run :status])))
              (is (.await ^CountDownLatch @title-started 5 TimeUnit/SECONDS))
              (.countDown ^CountDownLatch @title-gate)
              (Thread/sleep 80)
              (is (= "New conversation"
                     (get-in (req app {:method :get :uri (str "/v1/threads/" tid)}) [:json :thread :title])))))
          (finally
            (.countDown ^CountDownLatch @title-gate)
            (unsub)
            ((:close! app))))))))
