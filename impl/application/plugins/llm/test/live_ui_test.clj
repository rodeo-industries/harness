(ns live-ui-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cordis :as cordis]
            [cordis.fs :as fs]
            [harness-test :as h])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]))

(def ^:private alice {:scope :client :principal "browser:alice"})
(def ^:private bob {:scope :client :principal "browser:bob"})

(defn- boot-live-ui-app
  ([dir] (boot-live-ui-app dir {}))
  ([dir extra-config]
   (let [ws (io/file dir "workspace")
         _ (.mkdirs ws)
         ws-path (.getCanonicalPath ws)
         app (cordis/application (merge {:plugin-path h/plugin-path
                                         :host-config {:workspace/root ws-path}}
                                        (select-keys extra-config [:generation-budget])))]
     (try
       ((:register-entrypoint app) :app/run (constantly 0) {:accepts? ifn?})
       ((:register-entrypoint app) :web/extensions {} {:accepts? map? :ownership :disjoint})
       (doseq [id ["cordis/plugins/settings"
                   "cordis/plugins/llm/libraries"
                   "cordis/plugins/llm/common"
                   "cordis/plugins/llm/sqlite"
                   "cordis/plugins/llm/events"
                   "cordis/plugins/llm/threads"
                   "cordis/plugins/llm/compaction"
                   "cordis/plugins/llm/provider"
                   "cordis/plugins/llm/attachments"
                   "cordis/plugins/llm/tools"
                   "cordis/plugins/llm/tool-outputs"
                   "cordis/plugins/llm/runs"
                   "cordis/plugins/llm/server"
                   "cordis/plugins/llm/http-server"
                   "cordis/plugins/llm/live-ui"]]
         ((:register-plugin! app) id))
       (merge app
              {:threads/path (str (io/file dir "threads.sqlite3"))
               :settings/path (str (io/file dir "settings.edn"))
               :workspace/root ws-path}
              (dissoc extra-config :generation-budget))
       (catch Throwable t
         ((:close! app))
         (throw t))))))

(defn- with-live-ui-app
  ([f] (with-live-ui-app {} f))
  ([opts f]
   (h/with-temp-dir
     (fn [dir]
       (let [{:keys [register-plugin! entrypoint-value close!] :as ctx}
             (boot-live-ui-app dir (dissoc opts :plugins))]
         (try
           (doseq [p (:plugins opts)]
             (register-plugin! p))
           (f ctx ((entrypoint-value :threads/store) ctx))
           (finally (close!))))))))

(defn- get-ui [ctx store auth]
  (((:entrypoint-value ctx) :server/request)
   ctx {:method :get :uri "/v1/live-ui" :store store :auth auth}))

(defn- post-mutate [ctx store auth body]
  (((:entrypoint-value ctx) :server/request)
   ctx {:method :post :uri "/v1/live-ui/mutate" :store store :auth auth
        :body (json/write-str body)}))

(defn- post-press [ctx store auth body]
  (((:entrypoint-value ctx) :server/request)
   ctx {:method :post :uri "/v1/live-ui/press-button" :store store :auth auth
        :body (json/write-str body)}))

(defn- post-run [ctx store auth thread-id prompt]
  (((:entrypoint-value ctx) :server/request)
   ctx {:method :post :uri (str "/v1/threads/" thread-id "/runs") :store store :auth auth
        :body (json/write-str {:prompt prompt :sync true})}))

(defn- ext-tools [ctx ext-key auth-ctx]
  ((get-in ((:entrypoint-value ctx) :chat/extensions) [ext-key :tools]) auth-ctx))

(defn- card-by-id [scene id]
  (some #(when (= id (:id %)) %) (:cards scene)))

(defn- with-ui-events
  ([ctx store f] (with-ui-events ctx store nil f))
  ([ctx store type-pred f]
   (let [events ((:entrypoint-value ctx) :harness/events)
         seen (atom [])
         unsub ((:subscribe events)
                {:store store
                 :on-event #(when (or (nil? type-pred) (type-pred (:type %)))
                              (swap! seen conj %))})]
     (try
       (f seen)
       (finally (unsub))))))

(defn- attach-mock-provider! [ctx model-name complete-fn]
  ((:attach! ctx)
   {:target :llm/provider
    :transform (constantly {:models (constantly [model-name])
                            :model (constantly model-name)
                            :set-model! (constantly nil)
                            :complete! complete-fn})}))

(deftest live-ui-operations-optimistic-concurrency-and-undo-redo-reset
  (with-live-ui-app
    (fn [{:keys [entrypoint-value] :as ctx} store]
      (let [scene-fn (entrypoint-value :live-ui/scene)
            alice-ctx (assoc ctx :auth alice)]
        ;; 1. Initial scene (version 0)
        (let [r0 (get-ui ctx store alice)
              s0 (get-in r0 [:json :scene])]
          (is (= 200 (:status r0)))
          (is (= 0 (:version s0)))
          (is (= "Kyoto weekend" (:title s0)))
          (is (= "bento" (:layout s0)))
          (is (= "daylight" (:theme s0)))
          (is (= "comfortable" (:density s0)))
          (is (= "spring" (:motion s0)))
          (is (= "route" (:focus s0)))
          (is (false? (:can_undo s0)))
          (is (false? (:can_redo s0)))
          (is (= ["kyoto" "route" "weather" "packing" "notes"] (mapv :id (:cards s0))))
          (is (= s0 (scene-fn alice-ctx))))

        ;; 2. Missing expected_version -> 400; wrong expected_version -> 409 with current_version
        (is (= 400 (:status (post-mutate ctx store alice {:operations [{:op "set_layout" :layout "focus"}]}))))
        (let [conflict (post-mutate ctx store alice {:expected_version 99 :operations [{:op "set_layout" :layout "focus"}]})]
          (is (= 409 (:status conflict)))
          (is (= "version-conflict" (get-in conflict [:json :error :reason])))
          (is (= 0 (get-in conflict [:json :error :current_version]))))

        ;; 3. Atomic rollback on partial batch failure
        (let [bad-batch (post-mutate ctx store alice {:expected_version 0
                                                      :operations [{:op "set_layout" :layout "focus"}
                                                                   {:op "remove_card" :id "does-not-exist"}]})]
          (is (= 400 (:status bad-batch)))
          (is (= 0 (:version (scene-fn alice-ctx))))
          (is (= "bento" (:layout (scene-fn alice-ctx)))))

        ;; 4. Multi-op mutation: set_layout + set_theme + set_header + focus_card + update_card + move_card
        (let [r1 (post-mutate ctx store alice
                              {:expected_version 0
                               :label "Evening focus mode"
                               :operations [{:op "set_layout" :layout "focus" :density "compact" :motion "gentle"}
                                            {:op "set_theme" :theme "midnight"}
                                            {:op "set_header" :title "Kyoto evening" :subtitle "Day 1"}
                                            {:op "focus_card" :id "weather"}
                                            {:op "update_card" :id "weather" :patch {:value "18°" :icon "rain" :tone "warn"}}
                                            {:op "move_card" :id "packing" :index 0}]})
              s1 (get-in r1 [:json :scene])
              d1 (get-in r1 [:json :diff])]
          (is (= 200 (:status r1)))
          (is (= 1 (:version s1)))
          (is (= "focus" (:layout s1)))
          (is (= "compact" (:density s1)))
          (is (= "gentle" (:motion s1)))
          (is (= "midnight" (:theme s1)))
          (is (= "Kyoto evening" (:title s1)))
          (is (= "weather" (:focus s1)))
          (is (= "packing" (:id (first (:cards s1)))))
          (is (true? (:can_undo s1)))
          (is (false? (:can_redo s1)))
          (is (true? (:layout_changed d1)))
          (is (true? (:theme_changed d1)))
          (is (true? (:focus_changed d1)))
          (is (= "Evening focus mode" (get-in r1 [:json :transition :label]))))

        ;; 5. Card & item operations: add_card, toggle_item, add_item, update_item, move_item, remove_item
        (let [r2 (post-mutate ctx store alice
                              {:expected_version 1
                               :operations [{:op "add_card" :index 1
                                             :card {:id "dinner" :kind "text" :title "Dinner spot" :body "Pontocho alley"}}
                                            {:op "toggle_item" :card_id "packing" :item_id "c"}
                                            {:op "add_item" :card_id "route" :index 0 :item {:id "z" :time "07:00" :text "Coffee"}}
                                            {:op "update_item" :card_id "route" :item_id "a" :patch {:time "08:15"}}
                                            {:op "move_item" :card_id "route" :item_id "d" :index 1}
                                            {:op "remove_item" :card_id "route" :item_id "b"}]})
              s2 (get-in r2 [:json :scene])
              route-card (card-by-id s2 "route")
              packing-card (card-by-id s2 "packing")]
          (is (= 200 (:status r2)))
          (is (= 2 (:version s2)))
          (is (= "dinner" (:id (second (:cards s2)))))
          (is (= ["z" "d" "a" "c"] (mapv :id (:items route-card))))
          (is (= "08:15" (:time (nth (:items route-card) 2))))
          (is (true? (:done (nth (:items packing-card) 2)))))

        ;; Removing focused card cleanly updates focus to first remaining card
        (let [r3 (post-mutate ctx store alice {:expected_version 2 :operations [{:op "remove_card" :id "weather"}]})
              s3 (get-in r3 [:json :scene])]
          (is (= 200 (:status r3)))
          (is (= 3 (:version s3)))
          (is (not= "weather" (:focus s3)))
          (is (= (:id (first (:cards s3))) (:focus s3))))

        ;; reorder_cards
        (let [cur-ids (mapv :id (:cards (scene-fn alice-ctx)))
              rev-ids (vec (reverse cur-ids))
              r4 (post-mutate ctx store alice {:expected_version 3 :operations [{:op "reorder_cards" :ids rev-ids}]})]
          (is (= 200 (:status r4)))
          (is (= rev-ids (mapv :id (get-in r4 [:json :scene :cards])))))

        ;; 6. Undo / Redo / Reset always increment version monotonically
        (let [ru (post-mutate ctx store alice {:expected_version 4 :operations [{:op "undo"}]})
              rr (post-mutate ctx store alice {:expected_version 5 :operations [{:op "redo"}]})
              rz (post-mutate ctx store alice {:expected_version 6 :operations [{:op "reset"}]})]
          (is (= 5 (get-in ru [:json :scene :version])))
          (is (true? (get-in ru [:json :scene :can_redo])))
          (is (= 6 (get-in rr [:json :scene :version])))
          (is (false? (get-in rr [:json :scene :can_redo])))
          (is (= 7 (get-in rz [:json :scene :version])))
          (is (= "Kyoto weekend" (get-in rz [:json :scene :title])))
          (is (= "bento" (get-in rz [:json :scene :layout]))))))))

(deftest live-ui-principal-and-subagent-isolation
  (with-live-ui-app
    (fn [{:keys [entrypoint-value] :as ctx} store]
      (let [scene-fn (entrypoint-value :live-ui/scene)
            rc-fn (get-in (entrypoint-value :chat/extensions) [:live-ui :request-context])
            admin-other {:scope :admin :principal "master"}]
        ;; Alice claims ownership on first read
        (is (= 200 (:status (get-ui ctx store alice))))
        ;; Different principal (even :admin!) gets 403 on GET & POST
        (is (= 403 (:status (get-ui ctx store bob))))
        (is (= 403 (:status (post-mutate ctx store bob {:expected_version 0 :operations [{:op "reset"}]}))))
        (is (= 403 (:status (get-ui ctx store admin-other))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"different principal"
              (scene-fn (assoc ctx :auth bob))))
        ;; Missing principal fails closed
        (is (= 403 (:status (get-ui ctx store {:scope :client}))))
        ;; Subagent isolation: tools hidden, direct invoke denied, :live-ui/scene denied, :request-context nil
        (let [sub-ctx (assoc ctx :auth alice :chat/subagent-meta {:depth 1 :root-run-id "r1"})]
          (is (= {} (ext-tools ctx :live-ui sub-ctx)) "Live UI tools must be hidden from subagents")
          (is (nil? (rc-fn {:context sub-ctx})) "Live UI request-context must be hidden from subagents")
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Subagents"
                (scene-fn sub-ctx)))
          (let [mut-tool (get (ext-tools ctx :live-ui (assoc ctx :auth alice)) "mutate_live_ui")]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Subagents"
                  ((:invoke-with-context! mut-tool)
                   {:context sub-ctx :store store}
                   {:expected_version 0 :operations_json "[{\"op\":\"reset\"}]"}
                   (constantly false))))))))))

(deftest live-ui-real-agent-run-sse-privacy-and-untrusted-context
  (with-live-ui-app
    (fn [{:keys [entrypoint-value] :as ctx} store]
      (let [sql (entrypoint-value :threads/sql)
            threads (entrypoint-value :harness/threads)
            seen-requests (atom [])
            step (atom 0)]
        (with-ui-events ctx store
          (fn [seen-events]
            (attach-mock-provider!
              ctx "mock"
              (fn [_ msgs _]
                (swap! seen-requests conj msgs)
                (case (swap! step inc)
                  1 {:message {:role "assistant" :content ""
                               :tool_calls [{:id "call_ui_1" :type "function"
                                             :function {:name "mutate_live_ui"
                                                        :arguments (json/write-str
                                                                     {:expected_version 0
                                                                      :label "PRIVATE_LABEL_DO_NOT_LEAK"
                                                                      :operations_json
                                                                      (json/write-str
                                                                        [{:op "set_layout" :layout "focus"}
                                                                         {:op "update_card" :id "notes"
                                                                          :patch {:body "PRIVATE_NOTE_TEXT"}}])})}}]}
                     :model "mock" :finish-reason "tool_calls"}
                  ;; Second call intentionally sends stale expected_version 0 -> structured version-conflict
                  2 {:message {:role "assistant" :content ""
                               :tool_calls [{:id "call_ui_2" :type "function"
                                             :function {:name "mutate_live_ui"
                                                        :arguments (json/write-str
                                                                     {:expected_version 0
                                                                      :operations_json "[{\"op\":\"set_theme\",\"theme\":\"midnight\"}]"})}}]}
                     :model "mock" :finish-reason "tool_calls"}
                  {:message {:role "assistant" :content "Updated the Kyoto view."}
                   :model "mock" :finish-reason "stop"})))
            ;; Run a REAL Cordis agent turn via HTTP server
            (let [th ((:create! threads) ctx store "Live UI Turn")
                  resp (post-run ctx store alice (:id th) "Focus on my Kyoto route")]
              (is (= 200 (:status resp)))
              ;; 1. Verify untrusted :request-context evidence stayed in user message, NEVER system
              (let [req1 (first @seen-requests)
                    sys-msgs (filter #(= "system" (:role %)) req1)
                    user-msg (first (filter #(= "user" (:role %)) req1))]
                (is (not-any? #(str/includes? (:content %) "live-ui-state") sys-msgs)
                    "Live UI state must NEVER be promoted to system role")
                (is (str/includes? (:content user-msg) "live-ui-state"))
                (is (str/includes? (:content user-msg) "\"kyoto\"")))
              ;; 2. Verify stale tool call got structured version-conflict + current_version 1
              (let [req3 (nth @seen-requests 2)
                    tool-msgs (filter #(= "tool" (:role %)) req3)
                    t2 (json/read-str (:content (second tool-msgs)) :key-fn keyword)]
                (is (= "failed" (:status t2)))
                (is (= "version-conflict" (:reason t2)))
                (is (= 1 (:current_version t2))))
              ;; 3. Verify SSE event carries ONLY :version (plus :owner-id), NO private text/scene/label
              (let [ui-evs (filter #(= "integration.live_ui.updated" (:type %)) @seen-events)]
                (is (= 1 (count ui-evs)))
                (let [ev (first ui-evs)
                      payload (:payload ev)]
                  (is (nil? (:seq ev)) "Non-durable event must not persist to SQLite events table")
                  (is (= 1 (:version payload)))
                  (is (= #{:version :owner-id} (set (keys payload))))
                  (is (not (str/includes? (pr-str ev) "PRIVATE_LABEL_DO_NOT_LEAK")))
                  (is (not (str/includes? (pr-str ev) "PRIVATE_NOTE_TEXT")))))
              ;; 4. Confirm zero rows in SQLite events table for integration.live_ui.updated
              (is (empty? (sql store false #((:query %) "SELECT * FROM events WHERE type = 'integration.live_ui.updated'"))))
              ;; 5. Authorized GET /v1/live-ui returns updated scene + diff + transition
              (let [get-r (get-ui ctx store alice)]
                (is (= 200 (:status get-r)))
                (is (= 1 (get-in get-r [:json :scene :version])))
                (is (= "focus" (get-in get-r [:json :scene :layout])))
                (is (= "PRIVATE_LABEL_DO_NOT_LEAK" (get-in get-r [:json :transition :label])))))))))))

(deftest live-ui-http-paired-browser-client-and-plugin-teardown
  (with-live-ui-app
    (fn [{:keys [entrypoint-value detach-plugin! register-plugin!] :as ctx} store]
      (let [srv ((entrypoint-value :http-server/start!) ctx {:store store})
            base (:url srv)
            client (HttpClient/newHttpClient)
            req (fn [method path hdrs body-str]
                  (let [b (-> (HttpRequest/newBuilder (URI/create (str base path)))
                              (.method method (if body-str
                                                (HttpRequest$BodyPublishers/ofString body-str)
                                                (HttpRequest$BodyPublishers/noBody))))]
                    (doseq [[k v] hdrs] (.header b k v))
                    (.send client (.build b) (HttpResponse$BodyHandlers/ofString))))
            pair-client! (fn []
                           (let [{:keys [ticket]} ((:issue-ticket! srv) {:scope :client :ttl-seconds 60})
                                 e-resp (req "POST" "/auth/pair"
                                             {"Content-Type" "application/json"}
                                             (json/write-str {:ticket ticket}))]
                             (is (= 200 (.statusCode e-resp)))
                             (:token (json/read-str (.body e-resp) :key-fn keyword))))]
        (try
          (let [tok1 (pair-client!)
                tok2 (pair-client!)
                r-get (req "GET" "/v1/live-ui" {"Authorization" (str "Bearer " tok1)} nil)
                r-mut (req "POST" "/v1/live-ui/mutate"
                           {"Authorization" (str "Bearer " tok1)
                            "Content-Type" "application/json"}
                           (json/write-str {:expected_version 0
                                            :operations [{:op "set_theme" :theme "warm"}]}))
                r-other (req "GET" "/v1/live-ui" {"Authorization" (str "Bearer " tok2)} nil)
                r-unauth (req "GET" "/v1/live-ui" {} nil)]
            (is (= 200 (.statusCode r-get)))
            (is (= 200 (.statusCode r-mut)))
            (is (= "warm" (get-in (json/read-str (.body r-mut) :key-fn keyword) [:scene :theme])))
            (is (= 403 (.statusCode r-other)) "Second paired browser principal must be denied")
            (is (= 401 (.statusCode r-unauth)) "Unauthenticated request must be denied"))
          (finally ((:stop! srv)))))
      ;; Cordis teardown: detach live-ui plugin cleanly removes extension, routes, entrypoint, and state cell
      (detach-plugin! "cordis/plugins/llm/live-ui")
      (is (not (contains? (entrypoint-value :chat/extensions) :live-ui)))
      (is (not (contains? (entrypoint-value :web/extensions) :llm-live-ui)))
      ;; Re-registering starts with a fresh declared :state-cell (version 0, no leaked previous owner)
      (register-plugin! "cordis/plugins/llm/live-ui")
      (let [fresh ((entrypoint-value :live-ui/scene) (assoc ctx :auth {:scope :client :principal "browser:fresh"}))]
        (is (= 0 (:version fresh)))
        (is (= "daylight" (:theme fresh)))))))

(deftest live-ui-local-provider-end-to-end-run-tool-event
  (with-live-ui-app
    {:plugins ["cordis/plugins/llm/live-ui/local"]
     :live-ui/cot-delay-ms 0}
    (fn [{:keys [entrypoint-value] :as ctx} store]
      (let [threads (entrypoint-value :harness/threads)
            th ((:create! threads) ctx store "Kyoto Local Demo")]
        (with-ui-events ctx store #(= "integration.live_ui.updated" %)
          (fn [seen-ui-events]
            (is (= "local/live-canvas" ((entrypoint-value :llm/model) ctx)))
            ;; Run 1: "Focus on packing" -> focus layout + packing focused
            (is (= 200 (:status (post-run ctx store alice (:id th) "Focus on packing"))))
            (let [s1 (get-in (get-ui ctx store alice) [:json :scene])]
              (is (= 1 (:version s1)))
              (is (= "focus" (:layout s1)))
              (is (= "packing" (:focus s1))))
            ;; Run 2: "Add a train card" -> board layout + train metric at index 0
            (is (= 200 (:status (post-run ctx store alice (:id th) "Add a train card"))))
            (let [s2 (get-in (get-ui ctx store alice) [:json :scene])]
              (is (= 2 (:version s2)))
              (is (= "board" (:layout s2)))
              (is (= "train" (:id (first (:cards s2))))))
            ;; Run 3: "Pack sunglasses" -> checklist item added to packing
            (is (= 200 (:status (post-run ctx store alice (:id th) "Pack sunglasses"))))
            (let [s3 (get-in (get-ui ctx store alice) [:json :scene])]
              (is (= 3 (:version s3)))
              (is (some #(= "sunglasses" (:text %)) (:items (card-by-id s3 "packing")))))
            ;; Run 4: "undo" -> version advances monotonically to 4, sunglasses removed
            (is (= 200 (:status (post-run ctx store alice (:id th) "undo"))))
            (let [s4 (get-in (get-ui ctx store alice) [:json :scene])]
              (is (= 4 (:version s4)))
              (is (not-any? #(= "sunglasses" (:text %)) (:items (card-by-id s4 "packing")))))
            ;; All 4 SSE pings carried version-only payloads
            (is (= [1 2 3 4] (mapv #(get-in % [:payload :version]) @seen-ui-events)))
            (is (every? #(= #{:version :owner-id} (set (keys (:payload %)))) @seen-ui-events))
            ;; Second principal running a turn against local/live-canvas is rejected by :live-ui/scene
            (let [th-bob ((:create! threads) ctx store "Bob")]
              (is (= 403 (:status (post-run ctx store bob (:id th-bob) "Midnight theme"))))
              (is (= 4 (get-in (get-ui ctx store alice) [:json :scene :version]))))))))))

(deftest live-ui-local-provider-creates-and-uses-a-user-named-control
  (with-live-ui-app
    {:plugins ["cordis/plugins/llm/live-ui/local"]
     :live-ui/cot-delay-ms 0}
    (fn [{:keys [entrypoint-value] :as ctx} store]
      (let [thread ((:create! (entrypoint-value :harness/threads)) ctx store "Custom controls")
            owner {:scope :client :principal "browser:owner"}
            run! #(is (= 200 (:status (post-run ctx store owner (:id thread) %))))
            snapshot #(:json (get-ui ctx store owner))
            buttons #(keys (ext-tools ctx :live-ui-buttons (assoc ctx :auth owner)))]
        (is (empty? (buttons)))
        (run! "Create a button called Reading time: Focus on notes")
        (is (= ["press_reading_time"] (buttons)))
        (is (= "bento" (get-in (snapshot) [:scene :layout])))
        (run! "Press Reading time")
        (is (= "notes" (get-in (snapshot) [:scene :focus])))
        (is (= "focus" (get-in (snapshot) [:scene :layout])))
        (is (= ["rewrite_live_ui" "press_reading_time"] (mapv :tool (:tool_calls (snapshot)))))
        (run! "Restore the weekend")
        (is (empty? (buttons)))
        (run! "Press Reading time")
        (is (= 3 (get-in (snapshot) [:scene :version])))
        (is (= 3 (count (:tool_calls (snapshot)))))))))

(deftest live-ui-local-provider-streams-reasoning-deltas-and-presses-case-insensitively
  (with-live-ui-app
    {:plugins ["cordis/plugins/llm/live-ui/local"]
     :live-ui/cot-delay-ms 0}
    (fn [{:keys [entrypoint-value] :as ctx} store]
      (let [thread ((:create! (entrypoint-value :harness/threads)) ctx store "CoT stream")]
        (with-ui-events ctx store #(= "run.reasoning-delta" %)
          (fn [cot-events]
            (is (= 200 (:status (post-run ctx store alice (:id thread) "Create a rain plan"))))
            (let [chunks (mapv #(get-in % [:payload :text]) @cot-events)
                  combined (apply str chunks)]
              (is (>= (count chunks) 3) "Planning and receipt CoT chunks should stream")
              (is (every? #(nil? (:seq %)) @cot-events) "Reasoning deltas are non-durable")
              (is (str/includes? combined "rewrite_live_ui"))
              (is (str/includes? combined "status=succeeded")))
            ;; Case-insensitive :tool_name press match
            (is (= 200 (:status (post-run ctx store alice (:id thread) "Press PRESS_RAIN_PLAN"))))
            (let [scene (get-in (get-ui ctx store alice) [:json :scene])]
              (is (= "rain-plan" (:focus scene)))
              (is (= "slate" (:theme scene))))))))))

(deftest live-ui-rewrite-button-tools-undo-stale-and-tool-log
  (with-live-ui-app
    (fn [{:keys [detach-plugin! entrypoint-value] :as ctx} store]
      (let [threads (entrypoint-value :harness/threads)
            alice-ctx (assoc ctx :auth alice)
            site {:context alice-ctx :store store}
            rain-button {:id "rain-plan" :label "Rain plan" :icon "rain" :tone "accent"
                         :tool_name "press_rain_plan"
                         :description "Switch Kyoto weekend to indoor rain plan."
                         :operations [{:op "set_layout" :layout "focus"}
                                      {:op "focus_card" :id "weather"}
                                      {:op "update_card" :id "weather"
                                       :patch {:value "17°" :subtitle "Steady rain" :icon "rain" :tone "warn"}}]}
            train-button {:id "evening-train" :label "Evening train" :icon "train" :tone "accent"
                          :tool_name "press_evening_train"
                          :description "Add the evening train card and switch to midnight."
                          :operations [{:op "set_theme" :theme "midnight"}
                                       {:op "add_card" :index 0
                                        :card {:id "train" :kind "metric" :title "Next train"
                                               :value "17:45" :subtitle "Kyoto → Osaka" :icon "train" :tone "accent"}}]}
            turn-num (atom 0)
            invoke-tool (fn [ext-key tool-name args]
                          ((get-in (ext-tools ctx ext-key alice-ctx) [tool-name :invoke-with-context!])
                           site args (constantly false)))]
        (with-ui-events ctx store #(= "integration.live_ui.updated" %)
          (fn [seen-ui-events]
            (attach-mock-provider!
              ctx "mock-rewrite"
              (fn [_ msgs _]
                (if (= "tool" (:role (peek msgs)))
                  {:message {:role "assistant" :content "Done."} :model "mock-rewrite" :finish-reason "stop"}
                  (case (swap! turn-num inc)
                    1 {:message {:role "assistant" :content ""
                                 :tool_calls [{:id "rw_1" :type "function"
                                               :function {:name "rewrite_live_ui"
                                                          :arguments (json/write-str
                                                                       {:expected_version 0
                                                                        :label "Create Rain plan button"
                                                                        :operations_json (json/write-str [{:op "set_layout" :layout "board"}])
                                                                        :buttons_json (json/write-str [rain-button])})}}]}
                       :model "mock-rewrite" :finish-reason "tool_calls"}
                    2 {:message {:role "assistant" :content ""
                                 :tool_calls [{:id "pr_1" :type "function"
                                               :function {:name "press_rain_plan"
                                                          :arguments (json/write-str {:expected_version 1})}}]}
                       :model "mock-rewrite" :finish-reason "tool_calls"}
                    3 {:message {:role "assistant" :content ""
                                 :tool_calls [{:id "rw_2" :type "function"
                                               :function {:name "rewrite_live_ui"
                                                          :arguments (json/write-str
                                                                       {:expected_version 3
                                                                        :label "Replace with Evening train"
                                                                        :buttons_json (json/write-str [train-button])})}}]}
                       :model "mock-rewrite" :finish-reason "tool_calls"}
                    {:message {:role "assistant" :content "Idle."} :model "mock-rewrite" :finish-reason "stop"}))))

            (let [th ((:create! threads) ctx store "Live Rewrite Demo")]
              ;; Turn 1: rewrite declares a button + new agent tool
              (is (= 200 (:status (post-run ctx store alice (:id th) "Create a rain plan"))))
              (let [j1 (:json (get-ui ctx store alice))
                    dyn-tools (ext-tools ctx :live-ui-buttons alice-ctx)
                    tool-desc (get-in dyn-tools ["press_rain_plan" :description])]
                (is (= 1 (:plugin_revision j1)))
                (is (= 1 (get-in j1 [:scene :version])))
                (is (= 1 (get-in j1 [:scene :plugin_revision])))
                (is (= "board" (get-in j1 [:scene :layout])))
                (is (= ["rain-plan"] (mapv :id (get-in j1 [:scene :buttons]))))
                (is (nil? (:operations (first (get-in j1 [:scene :buttons])))) "Internal button operations stay server-side")
                (is (contains? dyn-tools "press_rain_plan"))
                (is (not (str/includes? tool-desc "Rain plan")))
                (is (not (str/includes? tool-desc "indoor rain")))
                (is (= {} (ext-tools ctx :live-ui-buttons (assoc alice-ctx :chat/subagent-meta {:depth 1}))))
                (is (= {} (ext-tools ctx :live-ui-buttons (assoc ctx :auth bob))))
                (is (= 1 (count (:tool_calls j1))))
                (is (= "rewrite_live_ui" (:tool (first (:tool_calls j1)))))
                (is (= "succeeded" (:status (first (:tool_calls j1)))))
                (is (<= (count (:args_preview (first (:tool_calls j1)))) 180)))

              ;; Capture rev-1 press_rain_plan before replacing the catalog
              (let [stale-press-fn (get-in (ext-tools ctx :live-ui-buttons alice-ctx)
                                           ["press_rain_plan" :invoke-with-context!])]
                ;; Turn 2: agent invokes press_rain_plan
                (is (= 200 (:status (post-run ctx store alice (:id th) "Press Rain plan"))))
                (let [j2 (:json (get-ui ctx store alice))]
                  (is (= 2 (get-in j2 [:scene :version])))
                  (is (= "focus" (get-in j2 [:scene :layout])))
                  (is (= "weather" (get-in j2 [:scene :focus])))
                  (is (= "rain-plan" (get-in j2 [:transition :pressed_button])))
                  (is (= "agent" (get-in j2 [:transition :actor])))
                  (is (= ["rewrite_live_ui" "press_rain_plan"] (mapv :tool (:tool_calls j2)))))

                ;; Manual user button press via HTTP (does NOT fake agent tool_calls)
                (let [rp (post-press ctx store alice {:expected_version 2 :button_id "rain-plan"})
                      jp (:json rp)]
                  (is (= 200 (:status rp)))
                  (is (= 3 (get-in jp [:scene :version])))
                  (is (= "user" (get-in jp [:transition :actor])))
                  (is (= "rain-plan" (get-in jp [:transition :pressed_button])))
                  (is (= 2 (count (:tool_calls jp))) "User UI button click must not fake an agent tool call")
                  (is (= 403 (:status (post-press ctx store bob {:expected_version 3 :button_id "rain-plan"})))))

                ;; Turn 3: replace catalog with Evening train
                (is (= 200 (:status (post-run ctx store alice (:id th) "Create an evening train"))))
                (let [j3 (:json (get-ui ctx store alice))
                      dyn-tools (ext-tools ctx :live-ui-buttons alice-ctx)]
                  (is (= 2 (:plugin_revision j3)))
                  (is (= 4 (get-in j3 [:scene :version])))
                  (is (= ["evening-train"] (mapv :id (get-in j3 [:scene :buttons]))))
                  (is (contains? dyn-tools "press_evening_train"))
                  (is (not (contains? dyn-tools "press_rain_plan"))))

                ;; Stale rev-1 press_rain_plan fails closed
                (let [stale-res (stale-press-fn site {:expected_version 4} (constantly false))]
                  (is (= "failed" (:status stale-res)))
                  (is (= "stale-plugin-tool" (:reason stale-res))))

                ;; Failed rewrites rejected at definition time, leaving scene + catalog intact
                (testing "button definition validation rejects invalid tool_name, patches, items, and duplicate reorder IDs"
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid button.tool_name"
                        (invoke-tool :live-ui "rewrite_live_ui"
                                     {:expected_version 4
                                      :operations_json "[{\"op\":\"set_layout\",\"layout\":\"stack\"}]"
                                      :buttons_json (json/write-str [(assoc rain-button :tool_name "evil_eval")])})))
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"update_card cannot change card id or kind"
                        (invoke-tool :live-ui "rewrite_live_ui"
                                     {:expected_version 4
                                      :buttons_json (json/write-str
                                                      [(assoc rain-button
                                                              :operations [{:op "update_card" :id "weather" :patch {:id "hijack"}}])])})))
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid layout"
                        (invoke-tool :live-ui "rewrite_live_ui"
                                     {:expected_version 4
                                      :buttons_json (json/write-str
                                                      [(assoc rain-button
                                                              :operations [{:op "set_layout" :layout "bogus"}])])})))
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Expected array for card\.items"
                        (invoke-tool :live-ui "rewrite_live_ui"
                                     {:expected_version 4
                                      :buttons_json (json/write-str
                                                      [(assoc rain-button
                                                              :operations [{:op "update_card" :id "packing" :patch {:items "bad"}}])])})))
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate item IDs"
                        (invoke-tool :live-ui "rewrite_live_ui"
                                     {:expected_version 4
                                      :buttons_json (json/write-str
                                                      [(assoc rain-button
                                                              :operations [{:op "update_card" :id "packing"
                                                                            :patch {:items [{:id "x" :text "A" :done false}
                                                                                            {:id "x" :text "B" :done true}]}}])])})))
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate card IDs"
                        (invoke-tool :live-ui "rewrite_live_ui"
                                     {:expected_version 4
                                      :buttons_json (json/write-str
                                                      [(assoc rain-button
                                                              :operations [{:op "reorder_cards" :ids ["route" "route"]}])])})))
                  (let [after-fail ((entrypoint-value :live-ui/scene) alice-ctx)]
                    (is (= 4 (:version after-fail)))
                    (is (= 2 (:plugin_revision after-fail)))
                    (is (= ["evening-train"] (mapv :id (:buttons after-fail))))
                    (is (contains? (ext-tools ctx :live-ui-buttons alice-ctx) "press_evening_train"))))

                ;; Undo / Redo / Reset keep dynamic button catalog synchronized
                (let [ru (post-mutate ctx store alice {:expected_version 4 :operations [{:op "undo"}]})]
                  (is (= 200 (:status ru)))
                  (is (= ["rain-plan"] (mapv :id (get-in ru [:json :scene :buttons]))))
                  (is (contains? (ext-tools ctx :live-ui-buttons alice-ctx) "press_rain_plan")))
                (let [rr (post-mutate ctx store alice {:expected_version 5 :operations [{:op "redo"}]})]
                  (is (= 200 (:status rr)))
                  (is (= ["evening-train"] (mapv :id (get-in rr [:json :scene :buttons]))))
                  (is (contains? (ext-tools ctx :live-ui-buttons alice-ctx) "press_evening_train")))
                (let [rz (post-mutate ctx store alice {:expected_version 6 :operations [{:op "reset"}]})]
                  (is (= 200 (:status rz)))
                  (is (= [] (get-in rz [:json :scene :buttons])))
                  (is (= {} (ext-tools ctx :live-ui-buttons alice-ctx))
                      "Reset must clear all dynamically exposed button tools"))

                ;; SSE events remained strictly version-only across all rewrites & button presses
                (is (every? #(= #{:version :owner-id} (set (keys (:payload %)))) @seen-ui-events))

                ;; Pressing a button whose dependent card disappeared fails closed without mutating scene
                (invoke-tool :live-ui "rewrite_live_ui"
                             {:expected_version 7
                              :operations_json "[{\"op\":\"remove_card\",\"id\":\"weather\"}]"
                              :buttons_json (json/write-str [rain-button])})
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown card id"
                      (invoke-tool :live-ui-buttons "press_rain_plan" {:expected_version 8})))
                (is (= 8 (:version ((entrypoint-value :live-ui/scene) alice-ctx)))
                    "Failed button press on disappeared card must leave scene untouched")
                (detach-plugin! "cordis/plugins/llm/live-ui")
                (is (not (contains? (entrypoint-value :chat/extensions) :live-ui)))
                (is (not (contains? (entrypoint-value :chat/extensions) :live-ui-buttons)))))))))))

(defn- check-live-compiler! [{ep :entrypoint-value :as ctx}]
  (let [id "cordis/plugins/live-canvas-actions"
        owner (assoc ctx :auth alice)
        store ((ep :threads/store) ctx)
        site {:context owner :store store}
        thread ((:create! (ep :harness/threads)) ctx store "Compiled controls")
        snap #(:json (get-ui ctx store alice))
        scene #(:scene (snap))
        program #(:program (snap))
        source #((:plugin-source ctx) id)
        compiled #(ext-tools ctx :live-ui-compiled owner)
        invoke! (fn [tool args] ((:invoke-with-context! tool) site args (constantly false)))
        turn! #(is (= 200 (:status (post-run ctx store alice (:id thread) %))))
        history! (fn [op]
                   (invoke! (get (ext-tools ctx :live-ui owner) "mutate_live_ui")
                            {:expected_version (:version (scene)) :operations_json (json/write-str [{:op op}])}))
        rewrite! (fn [buttons]
                   (invoke! (get (ext-tools ctx :live-ui owner) "rewrite_live_ui")
                            {:expected_version (:version (scene))
                             :operations_json (json/write-str [{:op "set_layout" :layout "stack"}])
                             :buttons_json (json/write-str buttons)}))]
    (testing "only the owner can acquire the new plugin through its catalog"
      (is (= {} (ext-tools ctx :live-ui-compiled (assoc ctx :auth bob))))
      (is (= {} (ext-tools ctx :live-ui-compiled ctx)))
      (is (= {:revision 1 :origin "memory" :id id} (select-keys (program) [:revision :origin :id])))
      (is (= (source) (:source (program))))
      (is (= {} (compiled))))
    (turn! "Install Itinerary for rain")
    (let [old-source (source)
          old-tool (get (compiled) "press_itinerary")
          old-action (get-in (ep :live-ui/program) [:actions "itinerary"])]
      (is (ifn? old-action))
      (is (str/includes? old-source "(assoc :theme \"slate\")"))
      (is (= (fs/sha256-hex (.getBytes ^String old-source "UTF-8")) (:sha256 (program))))
      (is (= 2 (:revision (program))))
      (is (= {} (ext-tools ctx :live-ui-buttons owner)) "No interpreter catalog in host mode")
      (is (= {} (ext-tools ctx :live-ui-compiled (assoc owner :chat/subagent-meta {}))))
      (is (= {} (ext-tools ctx :live-ui-compiled (assoc ctx :auth bob))))
      (turn! "Press Itinerary")
      (is (= ["rain-plan" "slate" 2] ((juxt :focus :theme :plugin_revision) (scene))))
      (is (identical? old-action (get-in (ep :live-ui/program) [:actions "itinerary"])))
      (turn! "Rewrite Itinerary for the evening train")
      (let [current (get-in (ep :live-ui/program) [:actions "itinerary"])]
        (is (not (identical? old-action current)))
        (is (= old-source (:previous_source (program))))
        (is (= (source) (:source (program))))
        (is (str/includes? (source) "(assoc :theme \"midnight\")"))
        (is (= 3 (:revision (ep :live-ui/program))))
        (is (= {:revision 3 :origin :memory :active? true}
               (select-keys (first (filter #(= id (:id %)) ((:list-plugins ctx))))
                            [:revision :origin :active?])))
        (is (= "stale-plugin-tool" (:reason (invoke! old-tool {:expected_version 3}))))
        (is (= 3 (:version (scene))))
        (turn! "Press Itinerary")
        (is (= ["evening-train" "midnight" 3] ((juxt :focus :theme :plugin_revision) (scene))))
        (is (= [2 2 3 3 3] (mapv :plugin_revision (:tool_calls (snap))))))
      (testing "undo, redo and reset publish fresh generations only for changed definitions"
        (history! "undo")
        (is (= 3 (:revision (program))))
        (history! "undo")
        (is (= 4 (:revision (program))))
        (is (str/includes? (source) "(assoc :theme \"slate\")"))
        (history! "redo")
        (is (= 5 (:revision (program))))
        (is (str/includes? (source) "(assoc :theme \"midnight\")"))
        (history! "reset")
        (is (= 6 (:revision (program))))
        (is (= {} (compiled)))))
    (let [title "\") (throw (Exception. \"not code\")) ;\n#=(bad) \\ 🎵"
          button {:id "quoted" :label "Quoted" :tool_name "press_quoted"
                  :operations [{:op "set_header" :title title}]}]
      (testing "no strings cross from data into the compiler as code"
        (is (= "succeeded" (:status (rewrite! [button]))))
        (is (str/includes? (source) (pr-str title)))
        (is (= (source) (:source (program)))))
      (testing "the real generation budget rejects the whole edit and leaves the installed code usable"
        (let [before (snap)
              handler (get-in (ep :live-ui/program) [:actions "quoted"])]
          (is (= :budget-exceeded
                 (try (rewrite! []) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
          (is (= before (snap)))
          (is (= (source) (:source (program))))
          (is (identical? handler (get-in (ep :live-ui/program) [:actions "quoted"])))
          (is (= "succeeded" (:status (invoke! (get (compiled) "press_quoted")
                                               {:expected_version (:version (scene))}))))
          (is (= title (:title (scene))))
          (is (= 7 (:revision (program)))))))))

(deftest live-ui-host-replaces-a-running-memory-plugin
  (with-live-ui-app
    {:generation-budget 7
     :live-ui/owner-principal "browser:alice"
     :live-ui/cot-delay-ms 0
     :plugins ["cordis/plugins/llm/live-ui/local"]}
    (fn [{:keys [register-plugin! attach! entrypoint-value] :as ctx} _store]
      (attach! {:target :app/run :transform (constantly check-live-compiler!)})
      (register-plugin! "cordis/plugins/llm/live-ui/host")
      ((entrypoint-value :app/run)
       (assoc ctx :host/admin (select-keys ctx [:define-plugin! :reload-plugin-source!]))))))

(deftest live-ui-host-deterministic-source-and-sha256
  (let [compile-in-fresh-host
        (fn [buttons-json]
          (let [captured (atom nil)]
            (with-live-ui-app
              (fn [{:keys [register-plugin! attach! entrypoint-value] :as ctx} store]
                (let [owner (assoc ctx :auth alice)
                      site {:context owner :store store}]
                  (attach! {:target :app/run
                            :transform (constantly
                                         (fn [run-ctx]
                                           (let [rewrite (get-in (ext-tools run-ctx :live-ui owner)
                                                                 ["rewrite_live_ui" :invoke-with-context!])]
                                             (is (= "succeeded"
                                                    (:status (rewrite site {:expected_version 0
                                                                            :buttons_json buttons-json}
                                                                      (constantly false)))))
                                             (reset! captured (:program (:json (get-ui run-ctx store alice)))))))})
                  (register-plugin! "cordis/plugins/llm/live-ui/host")
                  ((entrypoint-value :app/run)
                   (assoc ctx :host/admin (select-keys ctx [:define-plugin! :reload-plugin-source!]))))))
            @captured))
        ;; Same logical button operations serialized with reversed JSON object key orders
        json-a "[{\"id\":\"storm\",\"label\":\"Storm\",\"tool_name\":\"press_storm\",\"operations\":[{\"op\":\"update_card\",\"id\":\"weather\",\"patch\":{\"value\":\"15°\",\"subtitle\":\"Heavy rain\",\"icon\":\"rain\",\"tone\":\"warn\"}}]}]"
        json-b "[{\"operations\":[{\"patch\":{\"tone\":\"warn\",\"icon\":\"rain\",\"subtitle\":\"Heavy rain\",\"value\":\"15°\"},\"id\":\"weather\",\"op\":\"update_card\"}],\"tool_name\":\"press_storm\",\"label\":\"Storm\",\"id\":\"storm\"}]"
        p1 (compile-in-fresh-host json-a)
        p2 (compile-in-fresh-host json-b)]
    (is (string? (:sha256 p1)))
    (is (= (:source p1) (:source p2)) "host.clj must emit canonical sorted map keys")
    (is (= (:sha256 p1) (:sha256 p2)) "host.clj SHA-256 must be deterministic across key orders")
    (is (str/includes? (:source p1) "{:icon \"rain\" :subtitle \"Heavy rain\" :tone \"warn\" :value \"15°\"}"))))

(deftest live-ui-host-serializes-competing-rewrites-and-rejects-late-edits
  (with-live-ui-app
    (fn [{:keys [register-plugin! attach! entrypoint-value] :as ctx} store]
      (let [owner (assoc ctx :auth {:scope :client :principal "browser:owner"})
            site {:context owner :store store}
            scene #((entrypoint-value :live-ui/scene) owner)
            rewrite (get-in (ext-tools ctx :live-ui owner) ["rewrite_live_ui" :invoke-with-context!])
            submit! (fn [version target]
                      (let [control {:id "jump" :label target :tool_name "press_jump"
                                     :operations [{:op "focus_card" :id target}]}]
                        (rewrite site {:expected_version version :buttons_json (json/write-str [control])}
                                 (constantly false))))
            race! (fn [_]
                    (let [start (promise)
                          writers (mapv (fn [id] (future @start (submit! 0 id))) ["packing" "notes"])]
                      (deliver start true)
                      (let [results (mapv #(deref % 5000 :timeout) writers)
                            winner (get-in (scene) [:buttons 0 :label])
                            tool (get-in (ext-tools ctx :live-ui-compiled owner)
                                         ["press_jump" :invoke-with-context!])]
                        (is (= #{"succeeded" "failed"} (set (map :status results))))
                        (is (= ["version-conflict"] (keep :reason results)))
                        (is (= [1 2] ((juxt :version :plugin_revision) (scene))))
                        (is (= 2 (:revision (entrypoint-value :live-ui/program))))
                        (is (#{"packing" "notes"} winner))
                        (is (= "succeeded" (:status (tool site {:expected_version 1} (constantly false)))))
                        (is (= winner (:focus (scene)))))))]
        (attach! {:target :app/run :transform (constantly race!)})
        (register-plugin! "cordis/plugins/llm/live-ui/host")
        ((entrypoint-value :app/run)
         (assoc ctx :host/admin (select-keys ctx [:define-plugin! :reload-plugin-source!])))
        ;; A retained caller cannot enqueue work behind the shutdown marker.
        (let [before (scene)
              late (future (try (submit! (:version before) "weather") nil
                                (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))]
          (is (= :unavailable (deref late 2000 :timeout)))
          (is (= before (scene))))))))
