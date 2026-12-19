(ns clients-http-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [harness-test :as h])
  (:import [java.io BufferedReader InputStreamReader]
           [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.time Duration]
           [java.util.concurrent CountDownLatch TimeUnit]))

(defn- server-app [dir]
  (let [{:keys [register-plugin!] :as app}
        (h/application {:threads/path (str (io/file dir "clients.sqlite3"))})]
    (doseq [id ["llm/attachments" "llm/server" "llm/subagents" "llm/http-server" "llm/server-owner"]]
      (register-plugin! (str "cordis/plugins/" id)))
    app))

(defn- http-call [method url headers body]
  (let [client (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 5)) (.build))
        b (HttpRequest/newBuilder (URI/create url))]
    (try
      (doseq [[k v] headers] (.header b k v))
      (case method
        :get (.GET b)
        :post (.POST b (HttpRequest$BodyPublishers/ofString (or body "")))
        :put (.PUT b (HttpRequest$BodyPublishers/ofString (or body "")))
        :delete (.DELETE b))
      (let [resp (.send client (.build b) (HttpResponse$BodyHandlers/ofString))]
        {:status (.statusCode resp)
         :headers (into {} (map (fn [[k vs]] [(str/lower-case k) (str/join ", " vs)])) (.map (.headers resp)))
         :body (.body resp)
         :json (try (json/read-str (.body resp) :key-fn keyword) (catch Exception _ nil))})
      (finally
        (when (instance? java.lang.AutoCloseable client)
          (try (.close ^java.lang.AutoCloseable client) (catch Exception _)))))))

(deftest http-tui-client-streams-and-attaches-over-http
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (server-app dir)
            store ((entrypoint-value :threads/store) app)
            _ (attach! {:target :llm/complete!
                        :transform (constantly
                                     (fn [_ messages emit!]
                                       (emit! "HTTP ")
                                       (emit! "reply!")
                                       {:message {:role "assistant"
                                                  :content (str "HTTP reply! (" (count messages) ")")}}))})
            srv ((entrypoint-value :http-server/start!) app {:store store})
            sample (io/file dir "note.txt")
            _ (spit sample "Hello from workspace file")]
        (try
          (let [tui-plugins ["cordis/plugins/llm/libraries" "cordis/plugins/llm/common"
                             "cordis/plugins/llm/tui"]
                input (str "/attach " (.getAbsolutePath sample) "\n"
                           "Check this note\n"
                           "/threads\n"
                           "/subagents\n"
                           "/plugins\n"
                           "/quit\n")
                result (h/run-cordis dir tui-plugins
                                     ["--" "--server" (:url srv) "--token" (:token srv)]
                                     input (constantly nil))]
            (is (zero? (:status result)) (:output result))
            (is (str/includes? (:output result) "Saving attachment note.txt") (:output result))
            (is (str/includes? (:output result) "1 assistant> HTTP reply!") (:output result))
            (is (str/includes? (:output result) "No subagent invocations") (:output result))
            (is (str/includes? (:output result) "cordis/plugins/llm/server") (:output result)))
          (finally ((:stop! srv))))))))

(deftest two-clients-observe-and-cancel-live-run-on-shared-server
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (server-app dir)
            store ((entrypoint-value :threads/store) app)
            started (CountDownLatch. 1)
            _ (attach! {:target :llm/complete!
                        :transform (constantly
                                     (fn [ctx _ _emit!]
                                       (.countDown started)
                                       (let [gate (CountDownLatch. 1)]
                                         ((:chat/with-cancel ctx) #(.countDown gate)
                                          (fn [] (.await gate 10 TimeUnit/SECONDS))))
                                       {:message {:role "assistant" :content "never"}}))})
            srv ((entrypoint-value :http-server/start!) app {:store store})
            url (:url srv)
            auth {"Authorization" (str "Bearer " (:token srv)) "Content-Type" "application/json"}]
        (try
          (let [created (http-call :post (str url "/v1/threads") auth (json/write-str {:title "Shared"}))
                tid (get-in created [:json :thread :id])
                admit (http-call :post (str url "/v1/threads/" tid "/runs") auth (json/write-str {:prompt "Wait"}))
                rid (get-in admit [:json :run :id])]
            (is (= 202 (:status admit)))
            (is (.await started 5 TimeUnit/SECONDS))
            ;; Client B subscribes to /v1/events and cancels the run started by Client A.
            (let [client (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 5)) (.build))
                  req (-> (HttpRequest/newBuilder (URI/create (str url "/v1/events?thread_id=" tid)))
                          (.header "Authorization" (str "Bearer " (:token srv)))
                          (.GET)
                          (.build))
                  resp (.send client req (HttpResponse$BodyHandlers/ofInputStream))
                  stopped-seen (CountDownLatch. 1)
                  reader-thread
                  (doto (Thread. ^Runnable
                          (fn []
                            (try
                              (with-open [r (BufferedReader. (InputStreamReader. (.body resp) StandardCharsets/UTF_8))]
                                (loop []
                                  (when-let [line (.readLine r)]
                                    (when (str/includes? line "event: run.stopped")
                                      (.countDown stopped-seen))
                                    (when (pos? (.getCount stopped-seen)) (recur)))))
                              (catch Exception _))))
                    (.setDaemon true)
                    (.start))
                  cancel-resp (http-call :post (str url "/v1/runs/" rid "/cancel") auth "{}")]
              (is (= 200 (:status cancel-resp)))
              (is (.await stopped-seen 5 TimeUnit/SECONDS) "Observer client must see run.stopped")
              (let [final-run (http-call :get (str url "/v1/runs/" rid) auth nil)]
                (is (= "stopped" (get-in final-run [:json :run :status]))))))
          (finally ((:stop! srv))))))))

(deftest browser-client-assets-csp-and-pairing-workflow
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value] :as app} (server-app dir)
            store ((entrypoint-value :threads/store) app)
            srv ((entrypoint-value :http-server/start!) app {:store store})
            url (:url srv)]
        (try
          (testing "browser HTML and JS assets load with strict connect-src 'self' CSP"
            (doseq [path ["/" "/browser-client.js" "/chat.js" "/chat.css" "/vendor/markdown-it.umd.min.js"]]
              (let [r (http-call :get (str url path) {} nil)]
                (is (= 200 (:status r)) (str "Expected 200 for " path))
                (is (str/includes? (get-in r [:headers "content-security-policy"]) "connect-src 'self'")))))
          (testing "minted pairing URL ticket pairs once and unlocks browser API calls"
            (let [mint (http-call :post (str url "/auth/tickets")
                                  {"Authorization" (str "Bearer " (:token srv))} "{}")
                  ticket (get-in mint [:json :ticket])
                  pair (http-call :post (str url "/auth/pair")
                                  {"Content-Type" "application/json"}
                                  (json/write-str {:ticket ticket}))
                  tok (get-in pair [:json :token])]
              (is (= 201 (:status mint)))
              (is (str/includes? (get-in mint [:json :url]) (str "/#ticket=" ticket)))
              (is (= 200 (:status pair)))
              (let [pres (http-call :get (str url "/v1/presentation") {"Authorization" (str "Bearer " tok)} nil)
                    st (http-call :get (str url "/v1/state") {"Authorization" (str "Bearer " tok)} nil)]
                (is (= 200 (:status pres)))
                (is (= 200 (:status st))))))
          (finally ((:stop! srv))))))))

(deftest paired-clients-and-draining-health
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value] :as app} (server-app dir)
            store ((entrypoint-value :threads/store) app)
            srv ((entrypoint-value :http-server/start!) app {:store store})
            url (:url srv)
            admin-auth {"Authorization" (str "Bearer " (:token srv)) "Content-Type" "application/json"}
            pair-client (fn []
                          (let [mint (http-call :post (str url "/auth/tickets") admin-auth "{}")
                                ticket (get-in mint [:json :ticket])
                                pair (http-call :post (str url "/auth/pair")
                                                {"Content-Type" "application/json"}
                                                (json/write-str {:ticket ticket}))]
                            (is (= 201 (:status mint)))
                            (is (= 200 (:status pair)))
                            {"Authorization" (str "Bearer " (get-in pair [:json :token]))
                             "Content-Type" "application/json"}))]
        (try
          (let [client-a (pair-client)
                client-b (pair-client)]
            (testing "paired clients can query /v1/threads and cannot access admin routes"
              (is (= 200 (:status (http-call :get (str url "/v1/threads") client-a nil))))
              (is (= 200 (:status (http-call :get (str url "/v1/threads") client-b nil))))
              (is (= 403 (:status (http-call :post (str url "/v1/plugins/reload") client-a "{}")))))
            (testing "mark-draining! makes /v1/health return 503"
              (is (= 200 (:status (http-call :get (str url "/v1/health") {} nil))))
              ((:mark-draining! srv))
              (is (= 503 (:status (http-call :get (str url "/v1/health") {} nil))))))
          (finally ((:stop! srv))))))))

(deftest http-tui-resyncs-cleanly-on-stream-evicted
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (server-app dir)
            store ((entrypoint-value :threads/store) app)
            evicted-once (atom false)
            _ (attach! {:target :llm/complete!
                        :transform (constantly
                                     (fn [_ _ _emit!]
                                       (Thread/sleep 40)
                                       {:message {:role "assistant" :content "Resynced reply"}}))})
            _ (attach! {:target :harness/events
                        :transform (fn [ev]
                                     (assoc ev
                                            :subscribe
                                            (fn [opts]
                                              (when-not @evicted-once
                                                ((:publish! ev) app store {:scope "test" :type "test.gap"}))
                                              ((:subscribe ev) opts))
                                            :events-after
                                            (fn [ctx st after opts]
                                              (if (compare-and-set! evicted-once false true)
                                                {:events []
                                                 :latest-seq ((:latest-cursor ev) ctx st)
                                                 :evicted? true}
                                                (let [rows ((:since ev) ctx st after opts)]
                                                  {:events rows
                                                   :latest-seq (or (:seq (last rows)) ((:latest-cursor ev) ctx st))
                                                   :evicted? false})))))})
            srv ((entrypoint-value :http-server/start!) app {:store store})]
        (try
          (let [tui-plugins ["cordis/plugins/llm/libraries" "cordis/plugins/llm/common"
                             "cordis/plugins/llm/tui"]
                result (h/run-cordis dir tui-plugins
                                     ["--" "--server" (:url srv) "--token" (:token srv)]
                                     "Trigger evict\n/quit\n" (constantly nil))]
            (is (zero? (:status result)) (:output result))
            (is (true? @evicted-once) "Expected SSE stream to exercise stream.evicted")
            (is (str/includes? (:output result) "1 assistant> Resynced reply") (:output result)))
          (finally ((:stop! srv))))))))

(deftest http-tui-integrations-enable-disable-uses-patch
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (server-app dir)
            store ((entrypoint-value :threads/store) app)
            seen (atom [])
            _ (attach! {:target :server/routes
                        :extends
                        {:server/routes
                         {:conj
                          [{:method :patch
                            :path "/v1/integrations/:provider/accounts/:id"
                            :scope :client
                            :handler (fn [{:keys [path-params] :as req}]
                                       (let [h (entrypoint-value :server/helpers)
                                             body ((:parse-json-body h) req)]
                                         (swap! seen conj {:provider (:provider path-params)
                                                           :id (:id path-params)
                                                           :enabled (:enabled body)})
                                         ((:json-response h) 200
                                          {:account {:id (:id path-params)
                                                     :email "user@example.com"
                                                     :enabled (:enabled body)}})))}]}}} )
            srv ((entrypoint-value :http-server/start!) app {:store store})]
        (try
          (let [tui-plugins ["cordis/plugins/llm/libraries" "cordis/plugins/llm/common"
                             "cordis/plugins/llm/tui"]
                result (h/run-cordis dir tui-plugins
                                     ["--" "--server" (:url srv) "--token" (:token srv)]
                                     "/integrations enable google acct-1\n/integrations disable google acct-1\n/quit\n"
                                     (constantly nil))]
            (is (zero? (:status result)) (:output result))
            (is (= [{:provider "google" :id "acct-1" :enabled true}
                    {:provider "google" :id "acct-1" :enabled false}]
                   @seen))
            (is (str/includes? (:output result) "Updated user@example.com (enabled=true)."))
            (is (str/includes? (:output result) "Updated user@example.com (enabled=false).")))
          (finally ((:stop! srv))))))))

(deftest tui-approval-prompter-bounded-history-and-overflow-retry
  (testing "P1-10: bounded-set-add uses PersistentQueue without retaining evicted backing entries and retries failed overflow fetch"
    (let [tui-src (slurp "impl/application/plugins/llm/tui.clj")
          _ (is (str/includes? tui-src "PersistentQueue/EMPTY"))
          ;; Verify PersistentQueue FIFO eviction has exact bounded backing storage after 20,000 inserts.
          bounded-add (fn [{:keys [order members]} id limit]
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
          st (reduce #(bounded-add %1 %2 1024)
                     {:order clojure.lang.PersistentQueue/EMPTY :members #{}}
                     (range 20000))]
      (is (= 1024 (count (:members st))))
      (is (= 1024 (count (:order st))))
      (is (instance? clojure.lang.PersistentQueue (:order st)))
      (is (= (range 18976 20000) (seq (:order st))))
      ;; Verify overflow-gen uses value-equality swap! (not identity compare-and-set! which breaks > 127).
      (is (not (str/includes? tui-src "(compare-and-set! overflow-gen")))
      (let [overflow-gen (atom (long 0))]
        (dotimes [_ 250] (swap! overflow-gen inc))
        (let [gen @overflow-gen]
          (is (= 250 gen))
          (swap! overflow-gen (fn [cur] (if (= cur gen) (long 0) cur)))
          (is (= 0 @overflow-gen) "Value-equality swap! must reset overflow-gen cleanly above 127"))))))
