;; Deterministic, offline provider for bin/cordis-live. It proposes tool calls.
;; Only the ordinary Cordis run loop can execute them. No browser or HTTP access.
(require '[clojure.string :as str] '[cordis :as cordis])
(def ^:private lookup (cordis/current-lookup))
(def ^:private model "local/live-canvas")

(defn- has-id? [coll id]
  (boolean (some #(= id (:id %)) coll)))

(defn- target-card [cards prompt]
  (some (fn [{:keys [id title]}]
          (when (or (str/includes? prompt (str/lower-case id))
                    (str/includes? prompt (str/lower-case title))
                    (some #(str/includes? prompt %) (case id
                                                      "packing" ["checklist" "pack list"]
                                                      "route" ["schedule" "itinerary" "timeline"]
                                                      "kyoto" ["cover" "picture"]
                                                      "weather" ["forecast"]
                                                      "notes" ["note"]
                                                      [])))
            id))
        cards))

(defn- plan [{:keys [cards layout]} text]
  (let [p (str/lower-case (str/trim text))
        id (target-card cards p)
        mode (fn [v] {:op "set_layout" :layout v})
        theme (fn [v] {:op "set_theme" :theme v})
        front (fn [id] {:op "move_card" :id id :index 0})
        added (second (re-matches #"(?is)\s*add (?:a )?note(?: card)?(?: called)?\s*:\s*(.+)" text))
        pack (second (re-matches #"(?is)\s*(?:pack|add to packing list:?)\s+(.+)" text))
        theme-match (re-find #"\b(?:warm|slate)\b" p)
        density-match (re-find #"\b(?:compact|comfortable)\b" p)
        item-id #(str "item-" (random-uuid))]
    (cond
      (= p "undo") ["Undid the last change." [{:op "undo"}]]
      (= p "redo") ["Restored the change." [{:op "redo"}]]
      (contains? #{"reset" "reset canvas"} p) ["Restored the Kyoto weekend." [{:op "reset"}]]
      added ["Added a note." [{:op "add_card" :index 0
                               :card {:kind "note" :id (item-id) :title "Note" :body (str/trim added)}}]]
      (and pack (has-id? cards "packing"))
      ["Updated the packing list." [{:op "add_item" :card_id "packing"
                                      :item {:id (item-id) :text (str/trim pack) :done false}}]]
      (and (re-find #"\b(add|show|bring)\b" p) (str/includes? p "train"))
      ["Brought the train into view."
       [(mode "board")
        (if (has-id? cards "train")
          (front "train")
          {:op "add_card" :index 0 :card {:id "train" :kind "metric" :icon "train" :tone "accent"
                                           :title "Next train" :value "17:45" :subtitle "Kyoto → Osaka"}})]]
      (and id (re-find #"\b(remove|hide|delete)\b" p))
      ["Removed the card. You can undo this." [{:op "remove_card" :id id}]]
      (and id (re-find #"\b(focus|focuses|feature|spotlight|expand|emphasize)\b" p))
      ["Changed the focus." [{:op "focus_card" :id id} (mode "focus")]]
      (and id (re-find #"\b(first|top|last|bottom|front|end)\b" p))
      ["Moved the card." [(mode "board")
                          (if (re-find #"\b(last|bottom|end)\b" p)
                            {:op "move_card" :id id :index (dec (count cards))}
                            (front id))]]
      (re-find #"\b(midnight|night|dark)\b" p) ["Switched to midnight." [(theme "midnight")]]
      (re-find #"\b(daylight|day|light)\b" p) ["Switched to daylight." [(theme "daylight")]]
      theme-match ["Changed the theme." [(theme theme-match)]]
      density-match ["Changed the spacing." [(assoc (mode layout) :density density-match)]]
      (re-find #"\b(stack|vertical|list)\b" p) ["Stacked the cards." [(mode "stack")]]
      (re-find #"\b(split|board|bento|grid)\b" p)
      ["Changed the layout." [(mode (cond (str/includes? p "split") "split"
                                           (str/includes? p "board") "board"
                                           :else "bento"))]]
      (and (seq cards) (re-find #"\b(reverse|flip)\b" p))
      ["Reversed the cards." [(mode "board") {:op "reorder_cards" :ids (mapv :id (reverse cards))}]]
      :else ["Try “Create a rain plan”, “Press Rain plan”, “Create a button called Quiet: Focus on notes”, “Pack sunglasses” or “Add a note: book lunch”."])))

;; Example rewrites are proposals, using the same JSON contract available to
;; a configured provider. Neither the renderer nor the tool knows these trips.
(def ^:private rain-plan
  {:id "rain-plan" :kind "timeline" :title "Indoor stops"
   :items [{:id "museum" :time "09:00" :text "Railway Museum"}
           {:id "tea" :time "11:30" :text "Tea ceremony"}
           {:id "ramen" :time "13:00" :text "Ramen lunch"}
           {:id "art" :time "15:30" :text "Art museum"}]})

(def ^:private evening-train
  {:id "evening-train" :kind "metric" :icon "train" :tone "accent"
   :title "Evening train" :value "17:45" :subtitle "Kyoto → Osaka"})

(defn- replace-itinerary [scene card]
  (let [ids (set (map :id (:cards scene)))
        presets ["rain-plan" "evening-train"]
        index (min 1 (count (apply disj ids presets)))]
    (vec (concat (for [id presets :when (ids id)]
                   {:op "remove_card" :id id})
                 (when card [{:op "add_card" :index index :card card}])
                 (when (ids "weather")
                   [{:op "update_card" :id "weather"
                     :patch {:value "21°" :subtitle "Mostly sunny" :icon "sun"}}])
                 [{:op "set_header" :title "Kyoto weekend"}]
                 [{:op "set_layout" :layout (if card "board" "bento") :motion "spring"}]))))

(defn- itinerary-proposal [scene kind]
  (let [focus (fn [id theme title]
                [{:op "focus_card" :id id} {:op "set_layout" :layout "focus"}
                 {:op "set_theme" :theme theme} {:op "set_header" :title title}])]
    (case kind
      :rain
      {:tool "rewrite_live_ui"
       :label "Added indoor stops and a Rain plan button."
       :ops (replace-itinerary scene rain-plan)
       :buttons [{:id "rain" :label "Rain plan" :icon "rain" :tool_name "press_rain_plan"
                  :description "Show the indoor itinerary with a slate theme."
                  :operations (cond-> (focus "rain-plan" "slate" "Kyoto in the rain")
                                (has-id? (:cards scene) "weather")
                                (conj {:op "update_card" :id "weather"
                                       :patch {:value "17°" :subtitle "Light showers" :icon "rain"}}))}]}
      :evening
      {:tool "rewrite_live_ui"
       :label "Added a departure and an Evening train button."
       :ops (replace-itinerary scene evening-train)
       :buttons [{:id "evening" :label "Evening train" :icon "train" :tool_name "press_evening_train"
                  :description "Bring the Osaka departure forward in night mode."
                  :operations (focus "evening-train" "midnight" "Evening in Osaka")}]})))

(defn- propose [{:keys [buttons] :as scene} text]
  (let [p (str/trim text)
        press (second (re-matches #"(?i)(?:press|push|click|run) (?:the )?(.+?)(?: button)?[.!]?" p))
        [_ label action] (re-matches #"(?i)(?:create|make|add|rewrite|replace) (?:a )?button (?:called |named )?(.{1,36}?)(?:\s*:\s*| that )(.+)" p)]
    (cond
      press
      (if-let [control (some #(when (or (.equalsIgnoreCase ^String (:label %) press)
                                        (.equalsIgnoreCase ^String (:tool_name %) press)) %)
                             buttons)]
        {:tool (:tool_name control)}
        {:reply "That button is not on the canvas. Try “Create a rain plan”."})

      label
      (let [[_ ops] (plan scene action)
            label (str/trim label)
            id (-> label str/lower-case (str/replace #"[^a-z0-9]+" "_") (str/replace #"^_|_$" ""))]
        (if (and (seq id) (seq ops)
                 (every? #(#{"set_theme" "set_layout" "focus_card" "move_card" "reorder_cards"} (:op %)) ops))
          {:tool "rewrite_live_ui" :label (str (if (has-id? buttons id) "Rewrote" "Created") " “" label "”.")
           :buttons [{:id id :label label :icon "spark" :tool_name (str "press_" id)
                      :operations ops}]}
          {:reply "Try “Create a button called Quiet: Focus on notes” or use a theme or layout as the action."}))

      ;; Demonstrate replacement under the same public tool name. Both calls
      ;; resolve against the current catalog in a fresh, ordinary agent turn.
      (re-matches #"(?i)(?:install itinerary for rain|rewrite itinerary for the evening train)[.!]?" p)
      (let [train? (str/starts-with? (str/lower-case p) "rewrite")]
        (-> (itinerary-proposal scene (if train? :evening :rain))
            (assoc :label (if train? "Rewrote Itinerary for the evening train." "Installed Itinerary for rain."))
            (update-in [:buttons 0] assoc :id "itinerary" :label "Itinerary" :tool_name "press_itinerary")))

      (re-matches #"(?i)(?:create|build|make|write) (?:a )?rain plan[.!]?" p)
      (itinerary-proposal scene :rain)

      (re-matches #"(?i)(?:create|build|make|write) (?:an )?evening train[.!]?" p)
      (itinerary-proposal scene :evening)

      (= "restore the weekend" (str/lower-case p))
      {:tool "rewrite_live_ui" :label "Restored the weekend view."
       :ops (conj (replace-itinerary scene nil) {:op "set_theme" :theme "daylight"})
       :buttons []}

      :else
      (let [[reply ops] (plan scene p)]
        (if (seq ops) {:tool "mutate_live_ui" :label reply :ops ops} {:reply reply})))))

(defn- stream-reasoning!
  "Stream concise, step-by-step mock CoT chunks over Cordis's standard
  `:chat/reasoning-delta!` channel (the exact same SSE `run.reasoning-delta`
  path used by real reasoning models). Respects `:chat/stopped?` immediately."
  [context chunks]
  (when-let [think! (:chat/reasoning-delta! context)]
    (let [stopped? (or (:chat/stopped? context) (constantly false))
          delay-ms (long (or (:live-ui/cot-delay-ms context) 36))]
      (doseq [chunk chunks
              :when (and (string? chunk) (not (str/blank? chunk)) (not (stopped?)))]
        (think! chunk)
        (when (pos? delay-ms)
          (try
            (Thread/sleep delay-ms)
            (catch InterruptedException _
              (.interrupt (Thread/currentThread)))))))))

(defn- planning-cot
  [{:keys [version plugin_revision layout theme cards] scene-buttons :buttons}
   {:keys [tool ops buttons label]}]
  (let [rev (long (or plugin_revision 0))
        op-names (when (seq ops) (str/join ", " (distinct (map :op ops))))
        btn-tools (when (seq buttons) (str/join ", " (map :tool_name buttons)))]
    (cond
      (= tool "rewrite_live_ui")
      [(str "Inspecting live canvas v" version " (" layout " / " theme ", plugin r" rev ", " (count cards) " cards). ")
       (if (seq buttons)
         (str "Planning a live plugin rewrite to compile " btn-tools " into cordis/plugins/live-canvas-actions")
         "Planning a live plugin rewrite to clear compiled button tools")
       (if op-names
         (str " alongside atomic scene ops (" op-names "). ")
         ". ")
       (str "Dispatching rewrite_live_ui with expected_version=" version ".")]

      (and tool (str/starts-with? tool "press_"))
      [(str "Inspecting live canvas v" version " (plugin r" rev ", " (count scene-buttons) " active compiled control"
            (when (not= 1 (count scene-buttons)) "s") "). ")
       (str "Verified " tool " is exposed in the active Cordis tool catalog. ")
       (str "Invoking " tool "(expected_version=" version ") directly without rewriting plugin source.")]

      (= tool "mutate_live_ui")
      [(str "Inspecting live canvas v" version " (" layout " / " theme ", " (count cards) " cards). ")
       (str "Composing atomic scene batch (" op-names ") with expected_version=" version ". ")
       (str "Dispatching mutate_live_ui → " (or label "update canvas") ".")]

      :else
      [(str "Inspecting live canvas v" version " (" layout " / " theme "). ")
       "No matching canvas operation requested; replying with suggested prompts."])))

(defn- receipt-cot [outcome]
  (if (= "succeeded" (:status outcome))
    [(str "\nVerified tool receipt: status=succeeded"
          (when-some [v (:version outcome)] (str ", v" v))
          (when-some [r (:plugin_revision outcome)] (str ", plugin r" r))
          (when-let [b (:pressed_button outcome)] (str ", pressed=" b))
          ". Returning concise summary.")]
    [(str "\nTool returned status=" (:status outcome)
          (when-let [m (:message outcome)] (str " (" m ")"))
          ". Reporting failure cleanly.")]))

(defn- safe-read-json [read-json text]
  (when (string? text)
    (try (read-json text) (catch Exception _ nil))))

(defn- answer [text emit!]
  (emit! text)
  {:model model :finish-reason "stop" :message {:role "assistant" :content text}})

(defn- complete! [context messages emit!]
  (when-let [reserve! (:chat/reserve-inference! context)] (reserve!))
  (let [read-json (lookup :json/read)
        write-json (lookup :json/write)
        last-msg (peek messages)]
    (if (= "tool" (:role last-msg))
      (let [outcome (or (safe-read-json read-json (:content last-msg))
                        {:status "failed" :message (not-empty (:content last-msg))})
            call (get-in messages [(- (count messages) 2) :tool_calls 0 :function :arguments])]
        (stream-reasoning! context (receipt-cot outcome))
        (answer (if (= "succeeded" (:status outcome))
                  (or (some-> (safe-read-json read-json call) :label) "Canvas updated.")
                  (str "No change. " (or (not-empty (:message outcome)) "Check the canvas and try again.")))
                emit!))
      ;; Read the original user message, never the injected scene or a quoted
      ;; checkpoint. User-entered note text must not become an instruction.
      (let [text (some (fn [{:keys [message]}]
                         (when (= "user" (:role message)) (:content message)))
                       (reverse (:chat/history context)))
            scene ((lookup :live-ui/scene) context)
            {:keys [tool reply ops buttons label] :as proposal} (propose scene (or text ""))
            args (cond-> {:expected_version (:version scene)}
                   ops (assoc :operations_json (write-json ops))
                   buttons (assoc :buttons_json (write-json buttons))
                   label (assoc :label label))]
        (stream-reasoning! context (planning-cot scene proposal))
        (if (and tool (contains? (force (:chat/tools context)) tool))
          {:model model :finish-reason "tool_calls"
           :message {:role "assistant" :content ""
                     :tool_calls [{:id (str "live-" (random-uuid)) :type "function"
                                   :function {:name tool :arguments (write-json args)}}]}}
          (answer (or reply "The requested tool is unavailable. Refresh the canvas and try again.") emit!))))))

{:target :llm/provider
 :requires #{:live-ui/scene :json/read :json/write}
 :transform (constantly {:models (constantly [model])
                         :model (constantly model)
                         :set-model! (constantly model)
                         :complete! complete!})}
