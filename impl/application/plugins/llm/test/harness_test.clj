(ns harness-test
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.process :as process]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests testing]]
            [cordis :as cordis])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]
           [java.nio.file FileVisitOption Files LinkOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]))

(def plugins (-> (io/resource "harness_test.clj") io/file .getParentFile .getParentFile .getParentFile))
(def base-plugins (io/file (.getParentFile (.getParentFile (io/file (io/resource "cordis.clj")))) "plugins"))
(def plugin-path [plugins base-plugins])
(defn windows-os? []
  (str/starts-with? (str/lower-case (or (System/getProperty "os.name") "")) "windows"))
(def launcher
  (str (.getCanonicalFile (io/file plugins (if (windows-os?) "../../../bin/cordis.cmd" "../../../bin/cordis")))))
(defn launcher-command []
  (if (windows-os?)
    [(or (not-empty (System/getenv "ComSpec")) "cmd.exe") "/d" "/c" launcher]
    [launcher]))
(def ids (mapv #(str "cordis/plugins/" %) ["settings" "llm/libraries" "llm/common" "llm/provider" "llm/provider/openai" "llm/sqlite" "llm/sandbox" "llm/tool-outputs" "llm/events" "llm/threads" "llm/compaction" "llm/runs" "llm/tui"]))
(def tui-ids (into (vec (butlast ids))
                   (mapv #(str "cordis/plugins/" %) ["llm/attachments" "llm/server" "llm/http-server" "llm/tui"])))

(defn open-test-session
  "Test-only stateful cursor facade backed directly by `:harness/threads` and `:harness/runs`."
  [{ep :entrypoint-value :as context}]
  (let [opt (fn [k] (try (ep k) (catch clojure.lang.ExceptionInfo e (when-not (= k (:name (ex-data e))) (throw e)))))
        store (volatile! nil)
        selected (volatile! nil)
        search-client (str (java.util.UUID/randomUUID))
        active (atom nil)
        lock (Object.)
        store! (fn [] (locking store (or @store (vreset! store ((ep :threads/store) context)))))
        db (fn [op & args] (apply (ep op) (store!) args))
        threads-api (fn [] (ep :harness/threads))
        runs-api (fn [] (ep :harness/runs))
        extensions (fn [] (or (opt :chat/extensions) {}))
        session-info (fn [] {:context context :store (store!) :thread @selected})
        scopes (fn [] (into {} (keep (fn [[k {:keys [scope]}]]
                                       (when scope (when-some [v (scope (session-info))] [k v]))))
                            (sort-by key (extensions))))
        current (fn [] (or @selected (throw (ex-info "Select a conversation first" {:reason :no-thread}))))
        select! (fn [t] (vreset! selected t))
        view (fn [] ((:view (threads-api)) context (when (opt :threads/store) (store!)) @selected))
        ensure-thread! (fn [prompt files notify!]
                         (let [{:keys [thread-title thread-info]} (threads-api)]
                           (when-not (or (nil? files) (and (vector? files) (every? #(and (string? %) (not (str/blank? %))) files)))
                             (throw (ex-info "Expected a list of attachment paths" {})))
                           (when (and (seq files) (nil? (opt :documents/with-import!)))
                             (throw (ex-info "Document attachments are unavailable" {})))
                           (when-not (and (string? prompt) (or (seq files) (not (str/blank? prompt))))
                             (throw (ex-info "Enter a message" {:reason :empty-prompt})))
                           (when-not @selected
                             (select! (db :threads/new! (thread-title (if (str/blank? prompt)
                                                                        (.getName (io/file (first files))) prompt))))
                             (notify! {:type :thread :thread (thread-info @selected)}))))
        run-turn! (fn [prompt files notify!]
                    (let [{:keys [admit! execute-run! run-control cancel!]} (runs-api)
                          {:keys [pending?]} (threads-api)
                          {:keys [id head] :as thread} (current)
                          s (store!)
                          control (run-control)]
                      (reset! active control)
                      (try
                        (let [{:keys [run] next-thread :thread}
                              (if (some? prompt)
                                (let [scope (scopes)]
                                  (if (seq files)
                                    ((ep :documents/with-import!) context {} files
                                     {:stopped? (:stopped? control) :progress! #(notify! (assoc % :type :upload))}
                                     (fn [docs]
                                       (admit! context s {:thread-id id :prompt prompt :attachments docs :scope scope
                                                          :expected-head head :has-expected-head? true})))
                                    (admit! context s {:thread-id id :prompt prompt :scope scope
                                                       :expected-head head :has-expected-head? true})))
                                (do
                                  (when-not (pending? thread)
                                    (throw (ex-info "There is no pending prompt" {:reason :no-prompt})))
                                  (admit! context s {:thread-id id :retry? true
                                                     :expected-head head :has-expected-head? true})))]
                          (reset! active (assoc control :stop! #(cancel! context s (:id run))))
                          (select! next-thread)
                          (try
                            (execute-run! context s run next-thread
                                          {:notify! notify! :control control :on-thread-update select!})
                            (view)
                            (catch Exception e
                              (throw (ex-info (or (ex-message e) (.getSimpleName (class e)))
                                              (assoc (ex-data e) :pending (pending? @selected))
                                              e)))))
                        (finally (reset! active nil)))))]
    (fn command
      ([request] (command request (or (:on-event request) identity)))
      ([{:keys [op id thread-id title turn model text files] :as request} notify!]
       (let [notify! (or notify! (:on-event request) identity)]
         (case op
           (:stop :cancel) (boolean (when-let [stop! (:stop! @active)] (stop!)))
           :threads/search ((ep :threads/search) context (store!)
                            (update request :client #(str search-client "/" %)) notify!)
           (locking lock
             (case op
               :state (view)
               (:threads :list) (let [{:keys [thread-info]} (threads-api)]
                                  (mapv thread-info (db :threads/list)))
               :new (do (select! (db :threads/new! (or title "New conversation"))) (view))
               (:open :select) (do (select! (db :threads/open (or id thread-id)))
                                   (let [result (view)
                                         {:keys [search-location]} (threads-api)]
                                     (if-let [anchor (:search-anchor request)]
                                       (assoc result :search-hit (search-location (db :threads/history (current)) anchor))
                                       result)))
               (:open-pdf :open-source)
               (let [s (store!)
                     anchor (:search-anchor request)
                     request (dissoc request :search-match :search-anchor)
                     safe-request (if anchor
                                    (assoc request :search-match
                                           ((ep :threads/search-source) context s anchor (:text request)))
                                    request)
                     thread @selected
                     history (if thread (db :threads/history thread) [])]
                 ((ep :documents/open-source) (assoc context :chat/store s) history safe-request))
               :fork (do (select! (db :threads/fork! (current) turn title)) (view))
               :model ((ep :llm/model) context)
               :set-model ((ep :llm/set-model!) context model)
               :models (try ((ep :llm/models) context)
                            (catch clojure.lang.ExceptionInfo e
                              (if (#{404 405 501} (:status (ex-data e))) [] (throw e))))
               :send (do (ensure-thread! text files notify!) (run-turn! text files notify!))
               :retry (run-turn! nil nil notify!)
               (if-let [action (some #(get-in (val %) [:actions op]) (sort-by key (extensions)))]
                 (action (session-info) request)
                 (throw (ex-info "Unknown chat operation" {:op op})))))))))))

(deftest alternative-provider-and-search
  (let [{:keys [register-entrypoint register-plugin! attach! entrypoint-value] :as app}
        (cordis/application {:plugin-path plugin-path})
        model (atom "first")]
    (register-entrypoint :app/run (constantly 0))
    (register-plugin! "cordis/plugins/llm/provider")
    (attach! {:target :llm/provider
              :transform (constantly {:models (constantly ["first" "second"])
                                      :model (fn [_] @model)
                                      :set-model! (fn [_ id] (reset! model id))
                                      :complete! (fn [_ messages emit!] (emit! (last messages)))})})
    ((entrypoint-value :llm/set-model!) app "second")
    (is (= "second" ((entrypoint-value :llm/model) app)))
    (is (= "hello" ((entrypoint-value :llm/complete!) app ["hello"] identity)))
    (is (identical? app ((entrypoint-value :llm/prepare-turn) app)))
    (is (false? ((entrypoint-value :llm/image-input?) app)))
    (register-plugin! "cordis/plugins/llm/libraries")
    (register-plugin! "cordis/plugins/llm/common")
    (register-plugin! "cordis/plugins/llm/web-search")
    (let [{:keys [server-tools instructions]} (:web-search (entrypoint-value :chat/extensions))]
      (is (empty? (server-tools app)))
      (is (nil? (instructions app)))
      (attach! {:target :llm/web-search :transform (constantly (fn [_] [{:type "fixture-search"}]))})
      (is (= [{:type "fixture-search"}] (server-tools app)))
      (is (string? (instructions (assoc app :chat/server-tools {:web-search (delay (server-tools app))})))))))

(defn workspace-dir ^java.io.File [^java.io.File dir]
  (io/file (.getParentFile (.getAbsoluteFile dir)) (str (.getName dir) "-ws")))

(defn with-temp-dir [f]
  (let [dir (Files/createTempDirectory "cordis-harness-" (make-array FileAttribute 0))
        ws-path (.toPath (workspace-dir (.toFile dir)))]
    (try (f (.toFile dir))
         (finally
           (doseq [root [dir ws-path]]
             (when (Files/exists root (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
               (with-open [paths (Files/walk root (make-array FileVisitOption 0))]
                 (run! #(Files/deleteIfExists %) (reverse (iterator-seq (.iterator paths)))))))))))

(defn with-server [handler f]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        failure (promise)]
    (.createContext server "/" (reify HttpHandler
                                 (handle [_ exchange]
                                   (try (handler exchange)
                                        (catch Throwable t (deliver failure t))
                                        (finally (.close ^HttpExchange exchange))))))
    (.start server)
    (try (let [result (f (str "http://127.0.0.1:" (.getPort (.getAddress server)) "/prefix/v1"))]
           (when (realized? failure) (throw @failure))
           result)
         (finally (.stop server 0)))))

(defn respond! [^HttpExchange x status mime text]
  (let [bytes (.getBytes ^String text StandardCharsets/UTF_8)]
    (.set (.getResponseHeaders x) "Content-Type" mime)
    (.sendResponseHeaders x status (alength bytes))
    (.write (.getResponseBody x) bytes)))

(defn respond-json! [x status value] (respond! x status "application/json" (json/write-str value)))

(defn request-data [^HttpExchange x]
  (let [body (slurp (.getRequestBody x) :encoding "UTF-8")]
    {:path (.getPath (.getRequestURI x)) :method (.getRequestMethod x)
     :auth (.getFirst (.getRequestHeaders x) "Authorization")
     :body (when (seq body) (json/read-str body :key-fn keyword))}))

(defn application [settings]
  (let [{:keys [register-entrypoint register-plugin! attach! entrypoint-value] :as app}
        (cordis/application {:plugin-path plugin-path})]
    (register-entrypoint :app/run (constantly 0))
    (doseq [id (butlast ids)] (register-plugin! id))
    ;; Unit fixtures supply settings through the same public entrypoint as other plugins.
    (attach! {:target :settings/get
              :transform (constantly (fn [_] (merge (entrypoint-value :settings/defaults) settings)))})
    app))

(defn chat-json [text]
  {:model "served-model" :choices [{:index 0 :finish_reason "stop"
                                    :message {:role "assistant" :content text}}]})

(defn sse-chunk [delta finish]
  (str "data: " (json/write-str {:model "served-model" :choices [{:index 0 :delta delta :finish_reason finish}]}
                                :escape-unicode false) "\n\n"))

(deftest http-compatibility
  (let [handler (atom nil) requests (atom [])]
    (with-server
      (fn [x] (swap! requests conj (request-data x)) (@handler x))
      (fn [base]
        (let [{:keys [entrypoint-value] :as ctx}
              (application {:llm/base-url (str base "/") :llm/endpoints {base {:model "manual/id"}}})
              text (atom []) messages [{:role "user" :content "Hello"}]
              complete #((entrypoint-value :llm/complete!) ctx messages (fn [s] (swap! text conj s)))]
          (reset! handler #(respond-json! % 404 {:error {:message "No catalog"}}))
          (is (thrown-with-msg? Exception #"HTTP 404" ((entrypoint-value :llm/models) ctx)))
          (is (= "manual/id" ((entrypoint-value :llm/model) ctx)))
          (is (= {:path "/prefix/v1/models" :method "GET" :auth nil :body nil} (last @requests)))
          (testing "an endpoint can answer a streaming request with JSON"
            (reset! handler #(respond-json! % 200 (chat-json "one response")))
            (is (= {:message {:role "assistant" :content "one response"} :model "served-model" :finish-reason "stop"}
                   (complete)))
            (is (= ["one response"] @text))
            (is (= {:path "/prefix/v1/chat/completions" :method "POST" :auth nil
                    :body {:model "manual/id" :messages messages :stream true}} (last @requests))))
          (testing "an explicit rejection permits one request with the stream field omitted"
            (doseq [reject [#(respond-json! % 400 {:error {:code "unsupported_parameter" :param "stream"}})
                            #(respond! % 501 "text/plain" "Streaming is not supported")]]
              (reset! requests [])
              (reset! handler (fn [x]
                                (if (get-in (last @requests) [:body :stream])
                                  (reject x)
                                  (respond-json! x 200 (chat-json "fallback")))))
              (is (= "fallback" (get-in (complete) [:message :content])))
              (is (= [true false] (mapv #(contains? (:body %) :stream) @requests)))))
          (testing "a profile can select ordinary JSON up front"
            (let [app (application {:llm/base-url base :llm/endpoints {base {:model "direct" :stream? false}}})]
              (reset! requests [])
              (reset! handler #(respond-json! % 200 (chat-json "direct reply")))
              (is (= "direct reply" (get-in (((:entrypoint-value app) :llm/complete!) app messages identity)
                                            [:message :content])))
              (is (= [{:model "direct" :messages messages}] (mapv :body @requests)))))
          (testing "an unrelated error never replays the prompt"
            (reset! requests [])
            (reset! handler #(respond-json! % 429 {:error {:message "Rate limited"}}))
            (is (thrown-with-msg? Exception #"HTTP 429" (complete)))
            (is (= 1 (count @requests))))
          (let [quote-limit (fn [requested available]
                              (str "You requested up to " requested " tokens, but can only afford " available "."))
                reject! (fn [x message] (respond-json! x 402 {:error {:code 402 :message message}}))]
            (testing "an explicit affordable limit survives streaming fallback and subsequent rounds of one turn"
              (reset! requests [])
              (reset! handler (fn [x]
                                (case (count @requests)
                                  1 (reject! x (quote-limit 65536 43519))
                                  2 (respond! x 501 "text/plain" "Streaming is not supported")
                                  (respond-json! x 200 (chat-json "Done")))))
              (let [prepare-turn (entrypoint-value :llm/prepare-turn)
                    turn (prepare-turn ctx)
                    run (fn [context history] ((entrypoint-value :llm/complete!) context history identity))
                    followup (conj messages {:role "assistant" :content "Checking."})]
                (is (= "Done" (get-in (run turn messages) [:message :content])))
                (is (= "Done" (get-in (run turn followup) [:message :content])))
                (is (= "Done" (get-in (run (prepare-turn ctx) messages) [:message :content])))
                (let [bodies (mapv :body @requests)]
                  (is (= [[true nil] [true 43519] [nil 43519] [nil 43519] [true nil]]
                         (mapv (juxt :stream :max_completion_tokens) bodies)))
                  (is (= [messages messages messages followup messages] (mapv :messages bodies))))))
            (testing "only one affordable-limit adjustment is permitted per completion"
              (reset! requests [])
              (reset! handler (fn [x]
                                (case (count @requests)
                                  1 (reject! x (quote-limit 65536 43519))
                                  2 (reject! x (quote-limit 43519 17000))
                                  (respond-json! x 200 (chat-json "Unexpected third request")))))
              (is (thrown-with-msg? Exception #"HTTP 402.*17000" (complete)))
              (is (= [nil 43519] (mapv #(get-in % [:body :max_completion_tokens]) @requests))))
            (testing "payment errors require an explicit, positive, smaller token quote to retry"
              (doseq [message ["Payment required" (quote-limit 50 0) (quote-limit 50 50) (quote-limit 50 51)]]
                (reset! requests [])
                (reset! handler (fn [x] (if (= 1 (count @requests))
                                          (reject! x message)
                                          (respond-json! x 200 (chat-json "Unexpected retry")))))
                (is (thrown-with-msg? Exception #"HTTP 402" (complete)) message)
                (is (= 1 (count @requests)) message))))
          (testing "empty JSON and streamed replies surface the provider's finish reason"
            (doseq [reply [#(respond-json! % 200 (assoc-in (chat-json nil) [:choices 0 :finish_reason] "length"))
                           #(respond-json! % 200 (assoc-in (chat-json "  \n") [:choices 0 :finish_reason] "length"))
                           #(respond! % 200 "text/event-stream" (sse-chunk {} "length"))
                           #(respond! % 200 "text/event-stream" (sse-chunk {:refusal "\n\t"} "length"))]]
              (reset! handler reply)
              (is (thrown-with-msg? Exception #"no assistant text.*finish reason length" (complete)))))
          (testing "multiple data fields, CRLF, BOM, comments, refusals and usage-only events"
            (reset! text [])
            (reset! handler
                    #(respond! % 200 "text/event-stream; charset=utf-8"
                               (str "\uFEFF: keepalive\r\n\r\nevent: message\r\ndata: {\"choices\":\r\n"
                                    "data: [{\"index\":0,\"delta\":{\"refusal\":\"No\"}}]}\r\n\r\n"
                                    (sse-chunk {} "stop") "data: {\"choices\":[],\"usage\":{}}\n\ndata: [DONE]\n\n")))
            (is (= {:role "assistant" :content nil :refusal "No"} (:message (complete))))
            (is (= ["No"] @text)))
          (testing "provider errors after text and premature EOF keep the reply incomplete"
            (doseq [[tail pattern] [["data: {\"error\":{\"message\":\"upstream failed\"}}\n\n" #"upstream failed"]
                                    ["data: [DONE]\n" #"ended before"]]]
              (reset! requests [])
              (reset! text [])
              (reset! handler #(respond! % 200 "text/event-stream" (str (sse-chunk {:content "partial"} nil) tail)))
              (is (thrown-with-msg? Exception pattern (complete)))
              (is (= ["partial"] @text))
              (is (= 1 (count @requests))))))))))

(defn redirect-chat-transport! [{:keys [attach!]} transport-base]
  ;; Extensions see the configured endpoint. Only the HTTP transport uses loopback.
  (attach! {:target :llm/complete!
            :transform (fn [complete]
                         (fn [context messages emit!]
                           (let [endpoint (force (:llm/turn-endpoint context))]
                             (complete (assoc context :llm/turn-endpoint
                                              (delay (assoc endpoint :base transport-base :root transport-base :key-env nil)))
                                       messages emit!))))}))

(defn- web-search-application [dir logical-base profile transport-base]
  (let [{:keys [register-plugin! attach!] :as app}
        (application {:threads/path (str (io/file dir "chat.db"))
                      :llm/base-url logical-base
                      :llm/endpoints {logical-base (merge {:model "fixture" :key-env nil} profile)}})]
    (doseq [id ["llm/web-search" "llm/web-search/openrouter"]]
      (register-plugin! (str "cordis/plugins/" id)))
    (attach! {:target :chat/extensions
              :extends {:chat/extensions
                        {:assoc-unique [:fixture
                                        {:tools (fn [_] {"lookup" {:description "Look up a local record"
                                                                   :invoke! (fn [_ _] {:status "succeeded"})}})}]}}})
    (redirect-chat-transport! app transport-base)
    app))

(deftest openrouter-search-alongside-local-tools
  (with-temp-dir
    (fn [dir]
      (let [requests (atom [])
            citation (fn [slug]
                       {:type "url_citation"
                        :url_citation {:url (str "https://example.org/" slug) :title slug :content "Raw search excerpt"
                                       :start_index 0 :end_index 5}})
            first-source (citation "first")
            second-source (citation "second")
            call {:id "lookup-1" :type "function" :function {:name "lookup" :arguments "{\"argv\":[]}"}}]
        (with-server
          (fn [x]
            (case (count (swap! requests conj (request-data x)))
              1 (respond-json! x 200 {:choices [{:finish_reason "tool_calls"
                                                :message {:role "assistant" :content "Found a source."
                                                          :annotations [first-source] :tool_calls [call]}}]})
              2 (respond! x 200 "text/event-stream"
                          (str (sse-chunk {:content "Found another."} nil)
                               (sse-chunk {:annotations [second-source]} nil)
                               (sse-chunk {:annotations [second-source]} "stop")))
              (respond-json! x 200 (chat-json "Done"))))
          (fn [base]
            (let [{:keys [entrypoint-value] :as app}
                  (web-search-application dir "https://openrouter.ai/api/v1" {} base)
                  state ((open-test-session app) {:op :send :text "Search and check the local record."})
                  id (get-in state [:thread :id])
                  chat (open-test-session app)
                  reopened (chat {:op :open :id id})
                  store ((entrypoint-value :threads/store) app)
                  thread ((entrypoint-value :threads/open) store id)
                  history ((entrypoint-value :threads/history) store thread)
                  sources [first-source second-source]]
              (is (= (:messages state) (:messages reopened)))
              (is (= (mapv (fn [source] [(assoc (select-keys (:url_citation source) [:url :title])
                                                :host "example.org")]) sources)
                     (into [] (keep :web-sources) (:messages reopened))))
              (is (= (mapv (fn [source] [(update source :url_citation dissoc :content)]) sources)
                     (keep #(get-in % [:message :annotations]) history)))
              (chat {:op :send :text "Cite both sources."})
              (let [[initial continuation followup] (map :body @requests)]
                (is (= 3 (count @requests)))
                (is (every? nil? (map :auth @requests)))
                (is (every? #(= "/prefix/v1/chat/completions" (:path %)) @requests))
                (doseq [body [initial continuation followup]]
                  (let [tools (:tools body)]
                    (is (= ["lookup"] (mapv #(get-in % [:function :name]) (filter #(= "function" (:type %)) tools))))
                    (is (= [{:type "openrouter:web_search" :parameters {:max_results 5 :max_total_results 10}}]
                           (filter #(= "openrouter:web_search" (:type %)) tools))))
                  (is (= "system" (get-in body [:messages 0 :role])))
                  (is (re-find #"(?i)web search" (get-in body [:messages 0 :content]))))
                (is (= "lookup-1" (:tool_call_id (peek (:messages continuation)))))
                (is (= "succeeded" (:status (json/read-str (:content (peek (:messages continuation))) :key-fn keyword))))
                (let [answers (filter #(= "assistant" (:role %)) (:messages followup))]
                  (is (= 2 (count answers)))
                  (doseq [[answer source] (map vector answers sources)]
                    (is (str/includes? (:content answer) (get-in source [:url_citation :url])))
                    (is (not (contains? answer :annotations)))))
                (is (not (str/includes? (pr-str [history followup]) "Raw search excerpt")))))))))))

(deftest openrouter-search-follows-endpoint-and-profile
  (with-temp-dir
    (fn [dir]
      (let [request (atom nil)]
        (with-server
          (fn [x] (reset! request (request-data x)) (respond-json! x 200 (chat-json "Done")))
          (fn [base]
            (doseq [[logical-base profile expected-local]
                    [["https://openrouter.ai.example.org/api/v1" {} ["lookup"]]
                     ["https://openrouter.ai/api/v1" {:tools? false} []]
                     ["https://openrouter.ai/api/v1" {:web-search? false} ["lookup"]]]]
              (testing (str logical-base " " profile)
                (let [app (web-search-application dir logical-base profile base)]
                  ((open-test-session app) {:op :send :text "Hello"})
                  (let [{:keys [tools messages]} (:body @request)]
                    (is (nil? (:auth @request)))
                    (is (= ["user"] (mapv :role messages)))
                    (is (= expected-local (mapv #(get-in % [:function :name]) tools)))
                    (is (every? #(= "function" (:type %)) tools))))))))))))

(deftest model-modality-discovery
  (let [requests (atom 0)
        models (atom nil)]
    (with-server
      (fn [x]
        (swap! requests inc)
        (if-let [data @models] (respond-json! x 200 {:data data}) (respond-json! x 503 {:message "Unavailable"})))
      (fn [base]
        (let [{:keys [entrypoint-value attach!] :as app} (application {})
              profile (atom {:model "camera"})
              capable? #((entrypoint-value :llm/image-input?) app)
              discover #((entrypoint-value :llm/models) app)]
          (attach! {:target :settings/get
                    :transform (constantly (fn [_] {:llm/base-url base :llm/endpoints {base @profile}}))})
          ;; image-input? is purely config-driven and must never hit /models.
          (is (false? (capable?)))
          (is (= 0 @requests))
          (swap! profile assoc :image-models ["camera"])
          (is (true? (capable?)))
          (swap! profile assoc :model "plain")
          (is (false? (capable?)))
          (reset! profile {:model "plain" :image-input? true})
          (is (true? (capable?)))
          (swap! profile assoc :image-models [])
          (is (false? (capable?)) "Explicit :image-models takes precedence over :image-input?.")
          (is (= 0 @requests) "image-input? must not issue any /models HTTP requests.")
          ;; Explicit model discovery still queries /models on demand.
          (is (thrown-with-msg? Exception #"HTTP 503" (discover)))
          (is (= 1 @requests))
          (reset! models [{:id "camera"} {:id "plain"}])
          (is (= ["camera" "plain"] (discover)))
          (is (= 2 @requests)))))))

(deftest conversation-transactions
  (with-temp-dir
    (fn [dir]
      ;; Windows NTFS forbids '?' in filenames; keep '?' on POSIX and use '!' on Windows.
      (let [path (.toPath (io/file dir (if (windows-os?) "chat ! ' Ω.db" "chat ? ' Ω.db")))
            {:keys [entrypoint-value] :as app} (application {:threads/path (str path)})
            store ((entrypoint-value :threads/store) app)
            call (fn [op & args] (apply (entrypoint-value op) store args))
            root (call :threads/new! "Original")
            started (System/currentTimeMillis)
            question {:message {:role "user" :content "Question"}}
            answer {:message {:role "assistant" :content "Answer"} :model "actual-model" :finish-reason "length"}
            pending (call :threads/append! root question)
            completed (call :threads/append! pending answer)
            branch (call :threads/fork! completed 1 "Fork")
            later (call :threads/append! completed question)]
        (when (.contains (.supportedFileAttributeViews (.getFileSystem path)) "posix")
          (is (= "rw-------" (PosixFilePermissions/toString
                              (Files/getPosixFilePermissions path (make-array LinkOption 0))))))
        (is (= "https://openrouter.ai/api/v1" (:base (force (:llm/turn-endpoint ((entrypoint-value :llm/prepare-turn) app))))))
        (is (= (:head completed) (:head branch)))
        (is (= (call :threads/history completed) (call :threads/history branch)))
        (let [finished (System/currentTimeMillis)]
          (is (every? #(<= started (.toEpochMilli (java.time.Instant/parse (:created-at %))) finished)
                      (call :threads/history branch))))
        (is (= (select-keys (last (call :threads/history branch)) (keys answer)) answer))
        (is (nil? (:head (call :threads/fork! later 0 nil))))
        (is (thrown-with-msg? Exception #"No completed turn" (call :threads/fork! later 2 nil)))
        (is (thrown-with-msg? Exception #"pending" (call :threads/append! later question)))
        (is (thrown-with-msg? Exception #"advanced" (call :threads/append! completed question)))
        (let [gate (promise)
              attempt #(future @gate
                               (try (call :threads/append! later answer) :ok
                                    (catch clojure.lang.ExceptionInfo e (ex-message e))))
              writers [(attempt) (attempt)]]
          (deliver gate true)
          (let [outcomes (mapv #(deref % 10000 :timeout) writers)]
            (is (= 1 (count (filter #{:ok} outcomes))))
            (is (some #(and (string? %) (str/includes? % "advanced")) outcomes))))
        (is (= 4 (count (call :threads/history (call :threads/open (:id root))))))
        (is (= 2 (count (call :threads/history (call :threads/open (:id branch))))))))))

(defn config-file [dir] (io/file dir "config/cordis/settings.edn"))

(defn run-cordis [dir plugins args input observe & [environment]]
  (let [base-env (cond-> {"XDG_CONFIG_HOME" (str (io/file dir "config"))
                          "XDG_DATA_HOME" (str (io/file dir "data"))
                          "CORDIS_WORKSPACE" (str (workspace-dir dir))
                          "CORDIS_PLUGIN_PATH" (str dir)
                          "CORDIS_TEST_KEY" "local-fixture-key"}
                   (windows-os?)
                   (assoc "APPDATA" (str (io/file dir "config"))
                          "LOCALAPPDATA" (str (io/file dir "data"))))
        env (merge base-env environment)
        cmd (into (launcher-command) (concat plugins args))
        proc (apply process/start {:dir dir :env env :err :stdout} cmd)]
    (try
      (with-open [writer (io/writer (process/stdin proc) :encoding "UTF-8")] (.write writer ^String input))
      (let [output (future
                     (with-open [reader (io/reader (process/stdout proc) :encoding "UTF-8")]
                       (let [out (StringBuilder.) buf (char-array 1024)]
                         (loop []
                           (let [n (.read reader buf)]
                             (if (neg? n) (str out)
                               (do (.append out buf 0 n) (observe proc (str out)) (recur))))))))
            status (deref (process/exit-ref proc) 45000 :timeout)]
        (when (= :timeout status) (throw (ex-info "Cordis timed out" {})))
        {:status status :output @output})
      (finally (.destroyForcibly proc)))))

(deftest launcher-streams-and-resumes
  (with-temp-dir
    (fn [dir]
      (let [observed (promise) requests (atom [])]
        (with-server
          (fn [^HttpExchange x]
            (let [{:keys [method body] :as request} (request-data x)
                  previous (count (filter :body @requests))]
              (swap! requests conj request)
              (if (= "GET" method)
                (respond-json! x 200 {:data [{:id "advertised/model"}]})
                (case previous
                  0 (do
                      (.set (.getResponseHeaders x) "Content-Type" "text/event-stream")
                      (.sendResponseHeaders x 200 0)
                      (let [out (.getResponseBody x)
                            first-frame (.getBytes (sse-chunk {:content "live 雪"} nil) StandardCharsets/UTF_8)]
                        ;; Split the UTF-8 code point across writes.
                        (doseq [b first-frame] (.write out (int b)) (.flush out))
                        (when-not (deref observed 10000 false)
                          (throw (ex-info "First delta never reached the terminal" {})))
                        (.write out (.getBytes (str (sse-chunk {:content " done"} "stop") "data: [DONE]\n\n")
                                               StandardCharsets/UTF_8))))
                  1 (respond! x 200 "text/event-stream" (sse-chunk {:content "abandoned partial"} nil))
                  (respond-json! x 200 (chat-json (str "Answer to " (:content (last (:messages body))))))))))
          (fn [base]
            (let [file (config-file dir)]
              (io/make-parents file)
              (spit file (pr-str {:llm/base-url (str base "/") :llm/endpoints {base {:key-env "CORDIS_TEST_KEY"}}})))
            (let [{:keys [status output]} (run-cordis dir tui-ids [] "/models\n/model manual/model\nhello\ninterrupt\n/quit\n"
                                                     (fn [_ out] (when (str/includes? out "live 雪") (deliver observed true))))]
              (is (= 0 status) output)
              (is (realized? observed))
              (is (str/includes? output "advertised/model"))
              (is (str/includes? output "live 雪 done"))
              (is (str/includes? output "ended before"))
              (is (not (str/includes? output "local-fixture-key"))))
            (let [{:keys [status output]} (run-cordis dir tui-ids [] "/open 1\n/retry\n/fork 1 branch\nalternate\n/open 1\n/threads\n/quit\n"
                                                     (constantly nil))]
              (is (= 0 status) output)
              (is (str/includes? output "Model manual/model"))
              (is (str/includes? output "Pending prompt"))
              (is (str/includes? output "Thread 2  branch"))
              (is (not (str/includes? output "abandoned partial")))
              (is (not (str/includes? output "Error:")) output))
            (let [[first-turn failed retried forked] (keep :body @requests)]
              (is (= "manual/model" (:model first-turn)))
              (is (= ["hello"] (mapv :content (:messages first-turn))))
              (is (= ["hello" "live 雪 done" "interrupt"] (mapv :content (:messages failed))))
              (is (= failed retried))
              (is (= ["hello" "live 雪 done" "alternate"] (mapv :content (:messages forked))))
              (is (every? #(= #{:role :content} (set (keys %)))
                          (mapcat :messages [first-turn failed retried forked]))
                  "History timestamps stay out of provider messages, including after retry and fork.")
              (is (every? #(= "Bearer local-fixture-key" (:auth %)) @requests)))
            (let [file (config-file dir)
                  settings (edn/read-string (slurp file))
                  other (str base "/other")]
              (is (= {:key-env "CORDIS_TEST_KEY" :model "manual/model"}
                     (get-in settings [:llm/endpoints base])))
              (spit file (pr-str (assoc settings :llm/base-url other)))
              (let [{:keys [status output]} (run-cordis dir tui-ids [] "/model other/id\n/quit\n" (constantly nil))
                    profiles (:llm/endpoints (edn/read-string (slurp file)))]
                (is (= 0 status) output)
                (is (str/includes? output "Choose a model"))
                (is (= "other/id" (get-in profiles [other :model])))
                (is (= "manual/model" (get-in profiles [base :model])))))))))))

(deftest killed-client-can-retry
  (with-temp-dir
    (fn [dir]
      (let [killed (promise)
            prompts (atom [])]
        (with-server
          (fn [^HttpExchange x]
            (swap! prompts conj (get-in (request-data x) [:body :messages]))
            (if (= 1 (count @prompts))
              (do (.set (.getResponseHeaders x) "Content-Type" "text/event-stream")
                  (.sendResponseHeaders x 200 0)
                  (let [out (.getResponseBody x)]
                    (.write out (.getBytes (sse-chunk {:content "unfinished output"} nil) StandardCharsets/UTF_8))
                    (.flush out))
                  (deref killed 10000 false))
              (respond-json! x 200 (chat-json "Recovered reply"))))
          (fn [base]
            (io/make-parents (config-file dir))
            (spit (config-file dir) (pr-str {:llm/base-url base :llm/endpoints {base {:model "example"}}}))
            (let [stop (fn [^Process proc out]
                         (when (str/includes? out "unfinished output")
                           (.destroyForcibly (.toHandle proc))
                           (deliver killed true)))]
              (is (not= 0 (:status (run-cordis dir tui-ids [] "recover this\n" stop))))
              (is (realized? killed)))
            (let [{:keys [status output]} (run-cordis dir tui-ids [] "/open 1\n/retry\n/quit\n" (constantly nil))]
              (is (= 0 status) output)
              (is (str/includes? output "Pending prompt"))
              (is (str/includes? output "Recovered reply"))
              (is (not (str/includes? output "unfinished output"))))
            (is (= (repeat 2 [{:role "user" :content "recover this"}]) @prompts))))))))

(deftest concurrent-settings-writers
  (with-temp-dir
    (fn [dir]
      (spit (io/file dir "writer.clj")
            "{:target :app/run :transform (fn [_] (fn [{:keys [args entrypoint-value]}]
               (dotimes [n 8] ((entrypoint-value :settings/set!) [(first args) n] n)) 0))}")
      (let [plugins ["cordis/plugins/settings" "cordis/plugins/writer"]
            run #(run-cordis dir plugins ["--" %] "" (constantly nil))
            writers (mapv #(future (run %)) ["first" "second"])]
        (doseq [writer writers] (is (= 0 (:status @writer)) (:output @writer)))
        (let [saved (edn/read-string (slurp (config-file dir)))
              items (zipmap (range 8) (range 8))]
          (is (= {"first" items "second" items} saved)))
        (spit (config-file dir) "{} trailing")
        (is (not= 0 (:status (run "third"))))
        (is (= "{} trailing" (slurp (config-file dir))))))))

(deftest sessions-share-durable-turns-and-own-their-selection
  (with-temp-dir
    (fn [dir]
      (let [{:keys [attach!] :as app}
            (application {:threads/path (str (io/file dir "chat.db"))})
            first-session (open-test-session app), other (open-test-session app)
            events (atom [])
            reply (fn [_ messages emit!]
                    (is (= [{:role "user" :content "Hello"}] messages))
                    (emit! "Hi")
                    {:message {:role "assistant" :content "Hi"} :model "test" :finish-reason "stop"})]
        (attach! {:target :llm/complete! :transform (constantly reply)})
        (doseq [invalid [nil "  " 42]]
          (let [error (try (first-session {:op :send :text invalid}) (catch Exception e e))]
            (is (= :empty-prompt (:reason (ex-data error))))))
        (is (= {:thread nil :messages [] :pending false} (first-session {:op :state})))
        (let [result (first-session {:op :send :text "Hello"}
                       (fn [event]
                         (swap! events conj (:type event))
                         (when (= :prompt (:type event))
                           (is (:pending (other {:op :open :id (get-in event [:thread :id])}))))))]
          (is (= [:thread :prompt :delta] @events))
          (is (= ["Hello" "Hi"] (mapv :content (:messages result))))
          (is (= [1 1] (mapv :turn (:messages result))))
          (is (false? (:pending result)))
          (let [failure (try (other {:op :retry}) (catch Exception e e))]
            (is (= :thread-advanced (:reason (ex-data failure)))))
          (is (= (:messages result) (:messages (other {:op :open :id 1}))))
          (is (= 2 (get-in (other {:op :fork :turn 1}) [:thread :id])))
          (is (= 1 (get-in (first-session {:op :state}) [:thread :id]))))))))

(deftest failure-reports-the-last-durable-checkpoint
  (with-temp-dir
    (fn [dir]
      (let [{:keys [attach! detach!] :as app}
            (application {:threads/path (str (io/file dir "chat.db"))})
            chat (open-test-session app)
            error-data (fn [op]
                         (try (chat op) (catch clojure.lang.ExceptionInfo e (ex-data e))))
            fail (fn [& _] (throw (ex-info "Fixture failure" {})))
            unavailable (attach! {:target :llm/complete! :transform (constantly fail)})]
        (is (true? (:pending (error-data {:op :send :text "Hello"}))))
        (detach! unavailable)
        (attach! {:target :llm/complete!
                  :transform (constantly (constantly {:message {:role "assistant" :content "Hi"}}))})
        (let [broken-view (attach! {:target :chat/extensions
                                    :extends {:chat/extensions {:assoc-unique [:fixture {:state fail}]}}})]
          (is (false? (:pending (error-data {:op :retry}))))
          (detach! broken-view))
        (is (= ["Hello" "Hi"] (mapv :content (:messages (chat {:op :state})))))
        (is (= :no-prompt (:reason (error-data {:op :retry}))))))))

(deftest plugin-instructions-follow-tool-rounds-and-retry
  (with-temp-dir
    (fn [dir]
      (let [requests (atom [])
            call {:id "call-1" :type "function" :function {:name "fixture" :arguments "{\"argv\":[]}"}}]
        (with-server
          (fn [x]
            (case (count (swap! requests conj (get-in (request-data x) [:body :messages])))
              1 (respond-json! x 200 {:choices [{:finish_reason "tool_calls"
                                                :message {:role "assistant" :content nil :tool_calls [call]}}]})
              2 (respond-json! x 503 {:error {:message "Temporarily unavailable"}})
              (respond-json! x 200 (chat-json "Done"))))
          (fn [base]
            (let [{:keys [register-plugin! attach! entrypoint-value] :as app}
                  (application {:threads/path (str (io/file dir "chat.db")) :llm/base-url base
                                :llm/endpoints {base {:model "fixture"}}})
                  evaluated (atom [])
                  invocations (atom 0)]
              (attach! {:target :chat/extensions
                        :extends {:chat/extensions
                                  {:assoc-unique
                                   [:base-agent
                                    {:instructions (fn [_] "Base agent instructions.")}]}}})
              (attach! {:target :chat/extensions
                        :extends {:chat/extensions
                                  {:assoc-unique
                                   [:test-fixture
                                    {:instructions (fn [context]
                                                     (swap! evaluated conj (:chat/user-message-id context))
                                                     (str "Fixture instructions " (count @evaluated)))
                                     :tools (fn [_] {"fixture" {:description "Fixture"
                                                                :invoke! (fn [_ _]
                                                                           (swap! invocations inc)
                                                                           {:status "succeeded"})}})}]}}})
              (let [chat (open-test-session app)]
                (is (thrown-with-msg? Exception #"Temporarily unavailable" (chat {:op :send :text "Use the tool."})))
                (let [state (chat {:op :retry})
                      store ((entrypoint-value :threads/store) app)
                      thread ((entrypoint-value :threads/open) store (get-in state [:thread :id]))
                      history ((entrypoint-value :threads/history) store thread)
                      [initial followup retry] @requests]
                  (is (= 1 @invocations))
                  (is (= (repeat 2 (:id (first history))) @evaluated))
                  (is (= ["system" "user"] (mapv :role initial)))
                  (is (= ["system" "user" "assistant" "tool"] (mapv :role followup) (mapv :role retry)))
                  (let [base-instructions (get-in (entrypoint-value :chat/extensions) [:base-agent :instructions])]
                    (is (str/starts-with? (:content (first initial)) (base-instructions app))))
                  (is (str/ends-with? (:content (first initial)) "Fixture instructions 1"))
                  (is (= (first initial) (first followup)))
                  (is (str/ends-with? (:content (first retry)) "Fixture instructions 2"))
                  (is (= (rest followup) (rest retry)))
                  (is (= ["user" "assistant" "tool" "assistant"] (mapv #(get-in % [:message :role]) history)))
                  (is (not (str/includes? (pr-str [history state]) "Fixture instructions"))))))))))))

(deftest tool-outcomes-reach-the-model-and-explain-failures-in-the-transcript
  (with-temp-dir
    (fn [dir]
      (let [{:keys [register-plugin! attach!] :as app}
            (application {:threads/path (str (io/file dir "chat.db"))})
            invoked (atom 0)
            ids ["missing" "failed" "python" "succeeded"]
            calls (mapv (fn [id] {:id id :type "function" :function {:name "example" :arguments "{\"argv\":[]}"}}) ids)
            long-line (apply str (repeat 411 "🙂"))
            outputs [nil {:status "failed" :stderr (str "\n " long-line "\nmore diagnostics") :stdout "tool output"}
                     {:status "failed" :stderr (str "Traceback (most recent call last):\n  File \"<Cordis Python>\", line 2\n"
                                                   "ValueError: missing paragraph\nPython exited with status 1.\n")}
                     {:status "succeeded" :message "tool message" :stdout "tool output" :stderr "tool log"}]]
        (register-plugin! "cordis/plugins/llm/tools")
        (attach! {:target :chat/tools
                  :transform (constantly (fn [_] {"example" {:description "Example tool"
                                                             :invoke! (fn [_ _] (outputs (dec (swap! invoked inc))))}}))})
        (attach! {:target :llm/complete!
                  :transform (constantly
                               (fn [_ messages _]
                                 (if (= "user" (:role (peek messages)))
                                   {:message {:role "assistant" :tool_calls calls} :finish-reason "tool_calls"}
                                   (let [results (take-last (count ids) messages)
                                         outcomes (mapv #(json/read-str (:content %) :key-fn keyword) results)]
                                     (is (= ids (mapv :tool_call_id results)))
                                     (is (= "unconfirmed" (:status (first outcomes))))
                                     (is (str/includes? (:message (first outcomes)) "Verify its effect"))
                                     (is (= (rest outputs) (rest outcomes)))
                                     {:message {:role "assistant" :content "Check the result."} :finish-reason "stop"}))))})
        (let [events (atom [])
              result ((open-test-session app) {:op :send :text "Use the tool."} #(swap! events conj %))
              reopened ((open-test-session app) {:op :open :id (get-in result [:thread :id])})
              summaries #(mapv (fn [row] (select-keys row [:status :detail])) %)
              live (summaries (filter #(and (= :tool (:type %)) (not= "running" (:status %))) @events))
              restored (summaries (filter #(= "tool" (:role %)) (:messages reopened)))]
          (is (= (count ids) @invoked))
          (is (= [{:status "unconfirmed" :detail "The tool returned no outcome. Verify its effect before repeating the call."}
                  {:status "failed" :detail (str (apply str (repeat 399 "🙂")) "…")}
                  {:status "failed" :detail "ValueError: missing paragraph"} {:status "succeeded"}]
                 live restored))
          (doseq [hidden ["more diagnostics" "tool output" "tool log" "tool message"]]
            (is (not (str/includes? (pr-str [reopened @events]) hidden))))
          (is (false? (:pending result))))))))

(deftest recovered-call-details-survive-reopening
  (with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app}
            (application {:threads/path (str (io/file dir "chat.db"))})
            store ((entrypoint-value :threads/store) app)
            thread ((entrypoint-value :threads/new!) store "Interrupted call")
            calls (mapv #(hash-map :id % :type "function" :function {:name "example" :arguments "{\"argv\":[]}"})
                        ["first" "second"])
            _ ((entrypoint-value :threads/append-batch!) store thread
               [{:message {:role "user" :content "Run both."}}
                {:message {:role "assistant" :tool_calls calls} :finish-reason "tool_calls"}])
            chat (open-test-session app)
            events (atom [])]
        (attach! {:target :llm/complete! :transform (constantly (fn [_ _ _] {:message {:role "assistant" :content "Recovered."}}))})
        (chat {:op :open :id (:id thread)})
        (chat {:op :retry} #(swap! events conj %))
        (let [live (filter #(= :tool (:type %)) @events)
              reopened ((open-test-session app) {:op :open :id (:id thread)})
              rows (filter #(= "tool" (:role %)) (:messages reopened))]
          (is (= ["unconfirmed" "skipped"] (mapv :status live) (mapv :status rows)))
          (is (= ["No result was saved. Verify external state before repeating this call."
                  "The turn ended before this call started."]
                 (mapv :detail live) (mapv :detail rows))))))))

(deftest event-filtered-replay-and-ephemeral-events
  (with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value] :as app}
            (application {:threads/path (str (io/file dir "events.sqlite3"))})
            store ((entrypoint-value :threads/store) app)
            events (entrypoint-value :harness/events)
            t1 ((entrypoint-value :threads/new!) store "Thread 1")
            t2 ((entrypoint-value :threads/new!) store "Thread 2")
            live (atom [])
            unsub ((:subscribe events) {:store store :scope "search" :on-event #(swap! live conj %)})]
        (try
          ;; Ephemeral :durable? false event fans out live with :seq nil and does not write SQLite.
          (let [ephemeral ((:publish! events) app store
                           {:durable? false :scope "search" :type "search.progress"
                            :payload {:request-id "req-1" :event {:phase "fuzzy"}}})]
            (is (nil? (:seq ephemeral)))
            (is (= 1 (count @live)))
            (is (= "req-1" (get-in (first @live) [:payload :request-id])))
            (is (zero? ((:latest-cursor events) app store))))
          ;; Emit interleaved durable events across two threads.
          (doseq [i (range 1 7)]
            (let [tid (if (odd? i) (:id t1) (:id t2))]
              ((:publish! events) app store {:scope "thread" :thread-id tid :type "tick" :payload {:n i}})))
          (is (= 6 ((:latest-cursor events) app store)))
          ;; Filtered multi-page replay: read page 1 for t1 (limit 1 -> seq 1), then resume.
          (let [page1 ((:events-after events) app store 0 {:thread-id (:id t1) :limit 1})
                page2 ((:events-after events) app store 1 {:thread-id (:id t1) :limit 5})]
            (is (false? (:evicted? page1)))
            (is (= [1] (mapv :seq (:events page1))))
            (is (= 6 (:latest-seq page1)))
            (is (= [3 5] (mapv :seq (:events page2)))))
          (finally
            (unsub)))))))

(deftest workspace-attachments-global-upload-resolve-and-delete
  (with-temp-dir
    (fn [dir]
      (let [{:keys [register-plugin! entrypoint-value close!] :as app}
            (application {:threads/path (str (io/file dir "att.sqlite3"))})
            _ (register-plugin! "cordis/plugins/llm/attachments")
            store ((entrypoint-value :threads/store) app)
            {:keys [upload! resolve-file list-files open-content delete-file!]} (entrypoint-value :harness/attachments)
            ws-root ((entrypoint-value :attachments/workspace-root) app)]
        (try
          (is (instance? java.nio.file.Path ws-root))
          ;; Direct upload writes human-readable path inside workspace and indexes globally in workspace_files.
          (let [doc (upload! app store {:path "briefs/brief.txt" :bytes (.getBytes "Workspace data" "UTF-8")})
                doc2 (upload! app store {:path "briefs/brief.txt" :bytes (.getBytes "Second copy" "UTF-8")})]
            (is (= "briefs/brief.txt" (:path doc)))
            (is (= "briefs/brief-2.txt" (:path doc2)))
            (is (= (:uuid doc) (:uuid (resolve-file app store "briefs/brief.txt"))))
            ;; Global content open works by UUID or relative path without any thread/case scope.
            (let [opened (open-content app store {:uuid (:uuid doc)})
                  opened-by-path (open-content app store {:path "briefs/brief.txt"})]
              (is (= "brief.txt" (:name opened)))
              (is (= "Workspace data" (slurp (:file opened))))
              (is (= "Workspace data" (slurp (:file opened-by-path)))))
            ;; Invalid paths rejected with :bad-request; unknown UUID returns :not-found.
            (is (= :bad-request (try (open-content app store {:path "../escape.txt"})
                                     nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
            (is (= :not-found (try (open-content app store {:uuid "00000000-0000-0000-0000-000000000000"})
                                   nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
            (is (= 2 (:total (list-files app store {}))))
            (is (true? (:deleted (delete-file! app store (:uuid doc)))))
            (is (= 1 (:total (list-files app store {})))))
          (finally
            (close!)))))))

(deftest settings-save-preserves-private-permissions
  (with-temp-dir
    (fn [dir]
      (let [cfg (io/file dir "private" "settings.edn")
            {:keys [status output]}
            (run-cordis dir ["cordis/plugins/settings"] [] "" (constantly nil)
                        {"CORDIS_SETTINGS_FILE" (str cfg)})]
        ;; Invoke settings/set! via a one-off plugin in a subprocess so settings-path binds to cfg.
        (spit (io/file dir "write-setting.clj")
              (pr-str '{:target :app/run
                        :requires #{:settings/set!}
                        :transform (fn [_]
                                     (fn [{ep :entrypoint-value}]
                                       ((ep :settings/set!) [:llm/model] "test-model")
                                       0))}))
        (let [{:keys [status output]}
              (run-cordis dir ["cordis/plugins/settings" "cordis/plugins/write-setting"] [] "" (constantly nil)
                          {"CORDIS_SETTINGS_FILE" (str cfg)})
              p (.toPath cfg)]
          (is (zero? status) output)
          (is (.exists cfg))
          (when (.contains (.supportedFileAttributeViews (.getFileSystem p)) "posix")
            (is (= "rw-------"
                   (java.nio.file.attribute.PosixFilePermissions/toString
                     (java.nio.file.Files/getPosixFilePermissions
                       p (into-array java.nio.file.LinkOption [java.nio.file.LinkOption/NOFOLLOW_LINKS])))))))))))

(deftest prompt-caching-sticky-routing-usage-and-fallback
  (let [handler (atom nil) requests (atom [])]
    (with-server
      (fn [x] (swap! requests conj (request-data x)) (@handler x))
      (fn [base]
        (let [sys-msg {:role "system" :content "Static system instructions."}
              user-msg {:role "user" :content "Hello"}
              messages [sys-msg user-msg]]
          (testing "explicit prompt caching annotates system block, top-level cache_control, prompt_cache_key, stream_options, and parses usage"
            (let [{:keys [entrypoint-value] :as app}
                  (application {:llm/base-url base
                                :llm/endpoints {base {:model "anthropic/claude-sonnet-4.5"
                                                      :prompt-caching? true
                                                      :include-usage? true}}})
                  turn-ctx (assoc ((entrypoint-value :llm/prepare-turn) app) :chat/thread-id 42)]
              (reset! requests [])
              (reset! handler
                      #(respond! % 200 "text/event-stream"
                                 (str (sse-chunk {:content "Cached reply"} "stop")
                                      "data: " (json/write-str
                                                 {:choices []
                                                  :usage {:prompt_tokens 4000
                                                          :completion_tokens 25
                                                          :prompt_tokens_details {:cached_tokens 3600}}})
                                      "\n\n"
                                      "data: [DONE]\n\n")))
              (let [res ((entrypoint-value :llm/complete!) turn-ctx messages (constantly nil))
                    body (:body (last @requests))]
                (is (= "Cached reply" (get-in res [:message :content])))
                (is (= 3600 (get-in res [:usage :prompt_tokens_details :cached_tokens])))
                (is (= {:type "ephemeral"} (:cache_control body)))
                (is (= "cordis-thread-42" (:prompt_cache_key body)))
                (is (= {:include_usage true} (:stream_options body)))
                (is (= [{:type "text" :text "Static system instructions." :cache_control {:type "ephemeral"}}]
                       (get-in body [:messages 0 :content]))))))

          (testing "HTTP 400 rejecting stream_options or cache_control falls back cleanly and memoizes per turn"
            (let [{:keys [entrypoint-value] :as app}
                  (application {:llm/base-url base
                                :llm/endpoints {base {:model "custom/model"
                                                      :prompt-caching? true
                                                      :include-usage? true}}})
                  turn-ctx (assoc ((entrypoint-value :llm/prepare-turn) app) :chat/thread-id 7)]
              (reset! requests [])
              (reset! handler
                      (fn [x]
                        (let [b (:body (last @requests))]
                          (cond
                            (:stream_options b)
                            (respond-json! x 400 {:error {:param "stream_options" :message "Unsupported parameter: stream_options"}})

                            (or (:cache_control b) (:prompt_cache_key b))
                            (respond-json! x 400 {:error {:param "cache_control" :message "Unsupported parameter: cache_control"}})

                            :else
                            (respond-json! x 200
                                           (assoc (chat-json "Recovered")
                                                  :usage {:prompt_tokens 100 :completion_tokens 5}))))))
              (let [r1 ((entrypoint-value :llm/complete!) turn-ctx messages (constantly nil))
                    r2 ((entrypoint-value :llm/complete!) turn-ctx (conj messages {:role "assistant" :content "Recovered"} {:role "user" :content "Next"}) (constantly nil))]
                (is (= "Recovered" (get-in r1 [:message :content])))
                (is (= 100 (get-in r1 [:usage :prompt_tokens])))
                (is (= "Recovered" (get-in r2 [:message :content])))
                ;; Round 1 took 3 tries (drop stream_options -> drop cache_control/prompt_cache_key -> succeed);
                ;; Round 2 succeeded in 1 try because fallbacks were memoized in turn-request-options.
                (is (= 4 (count @requests)))
                (is (not (contains? (:body (last @requests)) :stream_options)))
                (is (not (contains? (:body (last @requests)) :cache_control)))
                (is (not (contains? (:body (last @requests)) :prompt_cache_key))))))

          (testing "tool-parameters serializes property keys in deterministic alphabetical order even with >8 fields"
            (let [{:keys [entrypoint-value]} (application {})
                  tool-params (entrypoint-value :llm/tool-parameters)
                  specs (mapv (fn [n] {:name n :type :string :description (str "Field " n)})
                              ["zebra" "alpha" "mike" "bravo" "yankee" "charlie" "delta" "echo" "foxtrot" "golf"])
                  schema (tool-params {:arguments specs})
                  prop-keys (vec (keys (:properties schema)))]
              (is (= (sort prop-keys) prop-keys)))))))))

(defn -main [& args]
  (let [flags (set args)
        suites (cond-> ['harness-test 'openai-spec-test 'harness-primitives-test 'harness-cure-test 'compaction-test 'live-ui-test 'abstract-server-test 'subagent-test 'http-server-test 'clients-http-test 'computer-use-test 'windows-compat-test 'tool-test 'sandbox-test 'workspace-upload-test 'remote-storage-test 'integrations-test]
                 (flags "--native") (conj 'desktop-test))
        _ (apply require suites)
        {:keys [fail error]} (apply run-tests suites)]
    (shutdown-agents)
    (when (pos? (+ fail error)) (System/exit 1))))
