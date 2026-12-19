(ns compaction-test
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cordis.fs :as fs]
            [harness-test :as h]))

(def ^:private default-base "http://127.0.0.1:1/v1")

(defn- parse-json [s]
  (json/read-str s :key-fn keyword))

(defn- fixture [dir base settings]
  (h/application (merge {:threads/path (str dir "/checkpoints.sqlite3")
                         :llm/base-url base
                         :llm/endpoints {base {:model "test/model" :image-models ["vision"]}}}
                        settings)))

(defn- with-app
  ([f] (with-app {} f))
  ([{:keys [dir base settings]} f]
   (let [run (fn [d]
               (let [b (or base default-base)
                     app (fixture d b (or settings {}))]
                 (try
                   (f app d)
                   (finally ((:close! app))))))]
     (if dir (run dir) (h/with-temp-dir run)))))

(defn- dummy-provider [complete!]
  {:models (constantly ["custom"])
   :model (constantly "custom")
   :set-model! (fn [_ id] id)
   :complete! complete!})

(defn- pairs [n]
  (vec (mapcat (fn [i]
                 [{:message {:role "user" :content (if (= i 15) "Correction: use 23 May only." "x")}}
                  {:message {:role "assistant" :content "y"}
                   :usage {:prompt_tokens 7 :prompt_tokens_details {:cached_tokens 0} :private "never persist"}}])
               (range 1 (inc n)))))

(deftest provider-retries-only-explicit-rejections
  (let [mode (atom :transient) requests (atom [])]
    (h/with-server
      (fn [x]
        (swap! requests conj (h/request-data x))
        (case @mode
          :partial (h/respond! x 200 "text/event-stream"
                               (str (h/sse-chunk {:content "partial"} nil) "data: {\"error\":{\"message\":\"lost\"}}\n\n"))
          :transient (if (= 1 (count @requests))
                       (do (.set (.getResponseHeaders x) "Retry-After" "0")
                           (h/respond-json! x 429 {:error {:message "slow down"}}))
                       (h/respond-json! x 200 (h/chat-json "ok")))
          :quota (do (.set (.getResponseHeaders x) "Retry-After" "0")
                     (h/respond-json! x 429 {:error {:code "insufficient_quota"}}))
          :fallback (if (= 2 (count @requests))
                      (h/respond-json! x 400 {:error {:code "unsupported_parameter" :param "stream"}})
                      (do (.set (.getResponseHeaders x) "Retry-After" "0")
                          (h/respond-json! x 503 {:error {:message "busy"}})))
          :cancel (do (.set (.getResponseHeaders x) "Retry-After" "1")
                      (h/respond-json! x 503 {:error {:message "unavailable"}}))))
      (fn [base]
        (with-app {:base base}
          (fn [{ep :entrypoint-value :as app} _]
            (let [stopped (atom false) sent (atom 0) output (atom [])
                  ctx (assoc ((ep :llm/prepare-turn) app)
                             :chat/stopped? #(deref stopped)
                             :chat/notify! #(when (and (= :cancel @mode) (= :provider-retrying (:type %)))
                                              (reset! stopped true))
                             :chat/reserve-inference! #(swap! sent inc))
                  run #((ep :llm/complete!) ctx [{:role "user" :content "go"}] (fn [s] (swap! output conj s)))]
              (is (= "ok" (get-in (run) [:message :content])))
              (is (= 2 @sent (count @requests)))
              (is (apply = @requests))
              (reset! requests [])
              (reset! sent 0)
              (reset! mode :fallback)
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"HTTP 503" (run)))
              (is (= 4 @sent (count @requests)))
              (is (= [true true nil nil] (mapv #(get-in % [:body :stream]) @requests))
                  "Compatibility fallback cannot reset the transient retry allowance")
              (doseq [scenario [:partial :quota :cancel]]
                (reset! requests [])
                (reset! sent 0)
                (reset! mode scenario)
                (is (thrown? Exception (run)) (name scenario))
                (is (= 1 @sent (count @requests)) (name scenario)))
              (is @stopped)
              (is (= ["ok" "partial"] @output)))))))))

(defn- assert-version-projections! [{ep :entrypoint-value :as ctx} store out draft]
  (let [msg {:role "tool" :tool_call_id "write" :content (json/write-str (dissoc out :attachment-paths))}
        call {:id "write" :type "function" :function {:name "draft_document" :arguments "{}"}}
        thread ((ep :threads/append-batch!) store ((ep :threads/new!) store "Reviewed draft")
                [{:message {:role "user" :content "Draft"}}
                 {:message {:role "assistant" :tool_calls [call]}}
                 {:message msg :attachments [{:uuid "d" :name "draft.docx" :sha256 (fs/sha256-hex draft)}]}])
        {:keys [model-history view]} (ep :harness/threads)
        history #(peek ((ep :threads/history) store thread))
        statuses (fn []
                   (let [m (peek (model-history ctx [(history)]))
                         r (parse-json (:content m))]
                     [(:review_status r) (:review_status (parse-json (:stdout r)))
                      (:verification-status (peek (:messages (view ctx store thread))))]))]
    (is (= ["passed" "passed" "passed"] (statuses)))
    ((ep :threads/sql) store true
     #((:execute! %) "UPDATE workspace_files SET sha256 = ? WHERE uuid = ?" (fs/sha256-hex "edited") "d"))
    (is (= ["stale" "stale" "stale"] (statuses)))
    (is (= msg (:message (history))) "The original review receipt was not rewritten")))

(deftest provider-and-projection-are-replaceable-on-a-live-thread
  (with-app
    (fn [{:keys [attach! detach! reload-plugin!] ep :entrypoint-value :as app} _]
      (let [seen (atom [])
            chat (h/open-test-session app)
            provider (dummy-provider (fn [_ messages _]
                                       (swap! seen conj messages)
                                       {:message {:role "assistant" :content "custom output"}}))
            install! (fn [p] (attach! {:target :llm/provider :transform (constantly p)}))
            handle (install! provider)]
        (is (= "custom output" (:content (peek (:messages (chat {:op :send :text "first"}))))))
        (is (= [{:role "user" :content "first"}] (first @seen)))
        (let [encoder (attach! {:target :harness/threads
                                :transform #(update % :model-message
                                                    (fn [encode] (fn [entry] (assoc (encode entry) :custom true))))})
              encode-history #((:model-history (ep :harness/threads)) app
                               [{:message {:role "user" :content "probe"}}])]
          (is (true? (:custom (first (encode-history)))))
          (detach! encoder)
          (is (not (contains? (first (encode-history)) :custom))))
        (reload-plugin! "cordis/plugins/llm/compaction")
        (detach! handle)
        (let [measured (install! (assoc provider :request-size
                                        (fn [_ messages]
                                          {:sizes {:messages (count messages)}
                                           :limits {:messages 2}
                                           :exceeded (if (> (count messages) 2) #{:messages} #{})})))]
          (is (= "custom output" (:content (peek (:messages (chat {:op :send :text "second"}))))))
          (is (= 1 (count (peek @seen))))
          (is (str/includes? (:content (first (peek @seen))) "first"))
          (detach! measured))
        (is (= "test/model" ((ep :llm/model) app)))
        (is (= ["first" "custom output" "second" "custom output"] (mapv :content (:messages (chat {:op :state})))))))))

(deftest physical-provider-attempts-share-the-saved-user-request
  (let [calls (atom 0)]
    (h/with-server
      (fn [x]
        (h/request-data x)
        (swap! calls inc)
        (.set (.getResponseHeaders x) "Retry-After" "0")
        (h/respond-json! x 503 {:error {:message "temporarily unavailable"}}))
      (fn [base]
        (with-app {:base base :settings {:llm/max-request-budget 1}}
          (fn [{ep :entrypoint-value :as app} _]
            (let [chat (h/open-test-session app)
                  store ((ep :threads/store) app)]
              (doseq [request [{:op :send :text "budget"} {:op :retry}]]
                (let [result (try (chat request) (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                  (is (= :budget-exceeded (:reason result)))
                  (is (:pending result))
                  (is (= 1 @calls))))
              (is (= [{:used_requests 1 :max_requests 1}]
                     ((ep :threads/sql) store false #((:query %) "SELECT used_requests, max_requests FROM run_budgets")))))))))))

(deftest elapsed-budget-survives-reopening-and-changing-settings
  (h/with-temp-dir
    (fn [dir]
      (let [calls (atom 0)
            offline (dummy-provider (fn [ctx _ _]
                                      ((:chat/reserve-inference! ctx))
                                      (swap! calls inc)
                                      (throw (ex-info "Offline" {:reason :provider}))))
            thread-id
            (with-app {:dir dir :settings {:llm/max-active-ms 60000}}
              (fn [{:keys [attach!] ep :entrypoint-value :as app} _]
                (attach! {:target :llm/provider :transform (constantly offline)})
                (let [chat (h/open-test-session app)
                      store ((ep :threads/store) app)
                      id (get-in (chat {:op :new}) [:thread :id])]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Offline" (chat {:op :send :text "original"})))
                  ;; Deterministic elapsed-time boundary, with no real one-minute sleep.
                  ((ep :threads/sql) store true #((:execute! %) "UPDATE run_budgets SET active_ms = 60000"))
                  id)))]
        (with-app {:dir dir}
          (fn [{:keys [attach!] :as app} _]
            (attach! {:target :llm/provider :transform (constantly offline)})
            (let [chat (h/open-test-session app)]
              (chat {:op :open :id thread-id})
              (is (= :budget-exceeded
                     (try (chat {:op :retry}) (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
              (is (= 1 @calls)))))))))

