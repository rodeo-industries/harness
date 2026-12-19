;; Opt-in live declarative WebView UI plugin.
;;
;; Maintains an authoritative, versioned declarative scene inside a declared
;; Cordis `:state-cell` resource, bound strictly to a single authenticated
;; principal (blocking other principals and all subagents). Exposes:
;; - `:chat/extensions` `:live-ui` with bounded agent tools (`rewrite_live_ui`,
;;   `mutate_live_ui`, `inspect_live_ui`) and an untrusted-evidence
;;   `:request-context` contributor.
;; - bin/cordis-live installs a host compiler before admitting any requests.
;;   The active memory plugin owns the press_* tools and their function bodies.
;;   The standalone declarative extension is dormant in that composition.
;; - `:live-ui/scene` (`fn [context]`) and `:live-ui/invoke-button!` entrypoints.
;; - `:server/routes` (`GET /v1/live-ui`, `POST /v1/live-ui/mutate`,
;;   `POST /v1/live-ui/press-button`).
;; - `:web/extensions` `:llm-live-ui` static client assets (frozen at startup).
;; - Non-durable version-only SSE notifications (`integration.live_ui.updated`
;;   carrying ONLY `{:version N}`) so no scene contents or tool args leak onto
;;   the event bus.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis :as cordis])
(import '[java.time Instant])

(def ^:private lookup (cordis/current-lookup))
(def ^:private plugin-dir (.getParentFile (io/file *file*)))
(def ^:private live-ui-assets-dir (io/file plugin-dir "live-ui"))
(def ^:private state-res (cordis/current-resource :llm.live-ui/state))

(defn- read-json [text] ((lookup :json/read) text))
(defn- write-json [value] ((lookup :json/write) value))
(defn- check-depth! [text] ((lookup :json/check-depth!) text))
(defn- optional-entrypoint [ctx name] ((lookup :llm/optional-entrypoint) ctx name))
(defn- now-iso [] (str (Instant/now)))

;; ---- Curated enums & hard bounds ----

(def ^:private valid-layouts #{"bento" "board" "focus" "stack" "split"})
(def ^:private valid-themes #{"daylight" "warm" "slate" "midnight"})
(def ^:private valid-densities #{"comfortable" "compact"})
(def ^:private valid-motions #{"spring" "crisp" "gentle"})
(def ^:private valid-tones #{"neutral" "accent" "success" "warn" "danger"})
(def ^:private valid-arts #{"kyoto"})
(def ^:private valid-icons #{"sun" "cloud" "rain" "train" "map" "spark" "clock" "check" "compass" "note"})
(def ^:private card-allowed-keys
  {"cover" #{:id :kind :title :subtitle :art :span :tone}
   "timeline" #{:id :kind :title :subtitle :items :span :tone}
   "metric" #{:id :kind :title :value :subtitle :icon :span :tone}
   "checklist" #{:id :kind :title :subtitle :items :span :tone}
   "note" #{:id :kind :title :subtitle :body :span :tone}
   "text" #{:id :kind :title :subtitle :body :span :tone}})
(def ^:private valid-kinds (set (keys card-allowed-keys)))

(def ^:private max-cards 24)
(def ^:private max-items-per-card 24)
(def ^:private max-buttons 8)
(def ^:private max-ops-per-call 16)
(def ^:private max-ops-per-button 8)
(def ^:private max-undo-depth 32)
(def ^:private max-tool-calls-log 12)
(def ^:private max-short-chars 240)
(def ^:private max-body-chars 2000)
(def ^:private max-label-chars 120)
(def ^:private max-button-label-chars 48)
(def ^:private max-args-preview-chars 180)
(def ^:private max-result-preview-chars 140)
(def ^:private id-pattern #"^[A-Za-z0-9_-]{1,48}$")
(def ^:private button-tool-pattern #"^press_[a-z0-9_]{1,40}$")

;; ---- Initial scene (Kyoto weekend) ----

(def ^:private initial-scene-data
  {:title "Kyoto weekend"
   :subtitle "May 16 – 18 · 3 days"
   :layout "bento"
   :theme "daylight"
   :density "comfortable"
   :motion "spring"
   :focus "route"
   :buttons []
   :cards [{:id "kyoto"
            :kind "cover"
            :title "Kyoto, Japan"
            :subtitle "May 16 – 18 · 3 days"
            :art "kyoto"
            :span 2
            :tone "accent"}
           {:id "route"
            :kind "timeline"
            :title "Saturday’s route"
            :span 1
            :tone "neutral"
            :items [{:id "a" :time "08:00" :text "Fushimi Inari"}
                    {:id "b" :time "10:30" :text "Kiyomizu-dera"}
                    {:id "c" :time "13:00" :text "Nishiki Market"}
                    {:id "d" :time "16:30" :text "Gion district"}]}
           {:id "weather"
            :kind "metric"
            :title "Forecast"
            :value "21°"
            :subtitle "Mostly sunny"
            :icon "sun"
            :span 1
            :tone "neutral"}
           {:id "packing"
            :kind "checklist"
            :title "Packing list"
            :span 1
            :tone "neutral"
            :items [{:id "p" :text "Passport" :done true}
                    {:id "s" :text "Walking shoes" :done true}
                    {:id "c" :text "Camera" :done false}]}
           {:id "notes"
            :kind "note"
            :title "Trip notes"
            :body "Pick up a pocket Wi-Fi at the station."
            :span 1
            :tone "neutral"}]})

;; ---- Error helpers ----

(defn- invalid-op! [message]
  (throw (ex-info message {:reason :bad-request :tool-status "invalid_arguments"})))

(defn- forbidden! [message]
  (throw (ex-info message {:reason :forbidden :tool-status "failed"})))

(defn- version-conflict! [expected actual]
  (throw (ex-info (str "Version conflict: expected " expected ", current version is " actual)
                  {:reason :version-conflict
                   :status 409
                   :tool-status "failed"
                   :expected_version expected
                   :current_version actual})))

(defn- stale-plugin-tool! [message]
  (throw (ex-info message {:reason :stale-plugin-tool :status 409 :tool-status "failed"})))

;; ---- Validation & truncation helpers ----

(defn- truncate-preview [^String s ^long max-chars]
  (when (string? s)
    (let [clean (-> s (str/replace #"\s+" " ") str/trim)
          cp-count (.codePointCount clean 0 (.length clean))]
      (if (> cp-count max-chars)
        (str (subs clean 0 (.offsetByCodePoints clean 0 (max 1 (dec max-chars)))) "…")
        clean))))

(defn- clean-string! [value label max-len allow-blank?]
  (when-not (string? value)
    (invalid-op! (str "Expected string for " label)))
  (when (str/includes? value "\u0000")
    (invalid-op! (str "NUL character not allowed in " label)))
  (when (and (not allow-blank?) (str/blank? value))
    (invalid-op! (str "Expected non-blank string for " label)))
  (when (> (count value) max-len)
    (invalid-op! (str label " exceeds maximum length of " max-len " characters")))
  value)

(defn- valid-id! [value label]
  (let [s (clean-string! value label 48 false)]
    (when-not (re-matches id-pattern s)
      (invalid-op! (str "Invalid " label ": expected 1–48 alphanumeric, underscore, or hyphen characters")))
    s))

(defn- enum-string! [value allowed label]
  (let [s (clean-string! value label 64 false)]
    (when-not (contains? allowed s)
      (invalid-op! (str "Invalid " label " " (pr-str s) ". Allowed: " (str/join ", " (sort allowed)))))
    s))

(defn- check-keys! [m allowed label]
  (when-not (map? m)
    (invalid-op! (str "Expected object for " label)))
  (when-let [extra (seq (remove allowed (keys m)))]
    (invalid-op! (str "Unexpected field(s) in " label ": " (str/join ", " (sort (map name extra)))))))

(defn- check-unique-by! [xs key-fn message]
  (let [vals (mapv key-fn xs)]
    (when-not (= (count vals) (count (distinct vals)))
      (invalid-op! message))))

(defn- validate-span! [v]
  (when-not (#{1 2} v) (invalid-op! "Expected card.span to be 1 or 2"))
  v)

(defn- validate-bool! [v label]
  (when-not (boolean? v) (invalid-op! (str "Expected boolean for " label)))
  v)

(defn- validate-present-fields! [raw validators]
  (reduce-kv (fn [acc k f] (if (contains? raw k) (assoc acc k (f (get raw k))) acc))
             {}
             validators))

(defn- validate-timeline-item! [raw]
  (check-keys! raw #{:id :time :text} "timeline item")
  {:id (valid-id! (:id raw) "item.id")
   :time (clean-string! (:time raw) "item.time" 32 false)
   :text (clean-string! (:text raw) "item.text" max-short-chars false)})

(defn- validate-checklist-item! [raw]
  (check-keys! raw #{:id :text :done} "checklist item")
  {:id (valid-id! (:id raw) "item.id")
   :text (clean-string! (:text raw) "item.text" max-short-chars false)
   :done (validate-bool! (:done raw) "checklist item.done")})

(defn- validate-item! [kind raw]
  (if (= kind "timeline")
    (validate-timeline-item! raw)
    (validate-checklist-item! raw)))

(defn- validate-any-item! [raw]
  (when-not (map? raw) (invalid-op! "Expected object for item"))
  (if (contains? raw :done)
    (validate-checklist-item! raw)
    (validate-timeline-item! raw)))

(defn- validate-items! [kind items]
  (when-not (vector? items)
    (invalid-op! (str "Expected array for " kind " items")))
  (when (> (count items) max-items-per-card)
    (invalid-op! (str "Card cannot exceed " max-items-per-card " items")))
  (let [validated (mapv #(validate-item! kind %) items)]
    (check-unique-by! validated :id "Duplicate item IDs inside card")
    validated))

(defn- validate-any-items! [items]
  (when-not (vector? items)
    (invalid-op! "Expected array for card.items"))
  (if (empty? items)
    []
    (let [first-item (first items)
          kind (if (and (map? first-item) (contains? first-item :done))
                 "checklist"
                 "timeline")]
      (validate-items! kind items))))

(def ^:private card-field-validators
  {:title #(clean-string! % "card.title" max-short-chars false)
   :subtitle #(clean-string! % "card.subtitle" max-short-chars true)
   :art #(enum-string! % valid-arts "card.art")
   :value #(clean-string! % "card.value" 64 false)
   :icon #(enum-string! % valid-icons "card.icon")
   :items validate-any-items!
   :body #(clean-string! % "card.body" max-body-chars true)
   :span validate-span!
   :tone #(enum-string! % valid-tones "card.tone")})

(def ^:private item-field-validators
  {:time #(clean-string! % "item.time" 32 false)
   :text #(clean-string! % "item.text" max-short-chars false)
   :done #(validate-bool! % "checklist item.done")})

(defn- validate-card! [raw]
  (when-not (map? raw) (invalid-op! "Expected object for card"))
  (let [kind (enum-string! (:kind raw) valid-kinds "card.kind")
        _ (check-keys! raw (get card-allowed-keys kind) (str kind " card"))
        base (merge {:id (valid-id! (:id raw) "card.id")
                     :kind kind
                     :title ((:title card-field-validators) (:title raw))
                     :span 1
                     :tone "neutral"}
                    (validate-present-fields! raw (select-keys card-field-validators [:subtitle :span :tone])))]
    (case kind
      "cover"
      (merge base (validate-present-fields! raw (select-keys card-field-validators [:art])))

      "metric"
      (merge base {:value ((:value card-field-validators) (:value raw))}
             (validate-present-fields! raw (select-keys card-field-validators [:icon])))

      ("timeline" "checklist")
      (assoc base :items (validate-items! kind (or (:items raw) [])))

      ("note" "text")
      (assoc base :body ((:body card-field-validators) (or (:body raw) ""))))))

(defn- validate-index! [idx max-inclusive label]
  (when-not (and (integer? idx) (<= 0 idx max-inclusive))
    (invalid-op! (str "Invalid " label ": expected integer from 0 through " max-inclusive)))
  (int idx))

(defn- insert-at [v idx elem]
  (into (conj (subvec v 0 idx) elem) (subvec v idx)))

(defn- remove-at [v idx]
  (into (subvec v 0 idx) (subvec v (inc idx))))

(defn- index-by-id [coll id]
  (loop [i 0]
    (when (< i (count coll))
      (if (= id (:id (nth coll i))) i (recur (inc i))))))

(defn- insert-optional-index [v op elem]
  (let [idx (if (contains? op :index)
              (validate-index! (:index op) (count v) "index")
              (count v))]
    (insert-at v idx elem)))

(defn- move-at [v from target-idx]
  (let [to (validate-index! target-idx (dec (count v)) "index")]
    (insert-at (remove-at v from) to (nth v from))))

(defn- require-card!
  ([scene id] (require-card! scene id nil nil))
  ([scene id allowed-kinds op-name]
   (let [cards (:cards scene)
         idx (index-by-id cards id)]
     (when-not idx
       (invalid-op! (str "Unknown card id " (pr-str id))))
     (let [card (nth cards idx)]
       (when (and allowed-kinds (not (contains? allowed-kinds (:kind card))))
         (invalid-op! (str op-name " is only valid on "
                           (str/join " or " (sort allowed-kinds)) " cards")))
       [idx card]))))

(defn- require-item! [card item-id]
  (let [items (:items card)
        idx (index-by-id items item-id)]
    (when-not idx
      (invalid-op! (str "Unknown item_id " (pr-str item-id) " in card " (pr-str (:id card)))))
    [idx (nth items idx)]))

;; ---- Shared operation validation & pure scene reducer ----

(defn- validate-card-patch! [patch]
  (when-not (and (map? patch) (seq patch))
    (invalid-op! "update_card requires a non-empty patch object"))
  (when (or (contains? patch :id) (contains? patch :kind))
    (invalid-op! "update_card cannot change card id or kind"))
  (check-keys! patch (set (keys card-field-validators)) "update_card.patch")
  (validate-present-fields! patch card-field-validators))

(defn- validate-item-patch! [patch]
  (when-not (and (map? patch) (seq patch))
    (invalid-op! "update_item requires a non-empty patch object"))
  (when (contains? patch :id)
    (invalid-op! "update_item cannot change item id"))
  (check-keys! patch (set (keys item-field-validators)) "update_item.patch")
  (validate-present-fields! patch item-field-validators))

(def ^:private style-field-validators
  {:density #(enum-string! % valid-densities "density")
   :motion #(enum-string! % valid-motions "motion")})

(defn- validate-op-shape!
  "Strictly validate and normalize one declarative scene operation's static
  shape (allowed op, keys, enums, strings, patches, distinctness, and static
  bounds). Shared by both button definition time and live scene execution."
  [{:keys [op] :as raw-op}]
  (let [op-str (clean-string! op "op" 48 false)]
    (case op-str
      ("set_layout" "set_theme")
      (let [[k allowed label] (if (= op-str "set_layout")
                                [:layout valid-layouts "layout"]
                                [:theme valid-themes "theme"])]
        (check-keys! raw-op #{:op k :density :motion} op-str)
        (merge {:op op-str k (enum-string! (get raw-op k) allowed label)}
               (validate-present-fields! raw-op style-field-validators)))

      "set_header"
      (do
        (check-keys! raw-op #{:op :title :subtitle} "set_header")
        (when-not (or (contains? raw-op :title) (contains? raw-op :subtitle))
          (invalid-op! "set_header requires title and/or subtitle"))
        (merge {:op "set_header"}
               (validate-present-fields! raw-op {:title #(clean-string! % "title" max-short-chars false)
                                                 :subtitle #(clean-string! % "subtitle" max-short-chars true)})))

      "focus_card"
      (do (check-keys! raw-op #{:op :id} "focus_card")
          {:op "focus_card" :id (when (some? (:id raw-op)) (valid-id! (:id raw-op) "id"))})

      "add_card"
      (do (check-keys! raw-op #{:op :card :index} "add_card")
          (cond-> {:op "add_card" :card (validate-card! (:card raw-op))}
            (contains? raw-op :index) (assoc :index (validate-index! (:index raw-op) max-cards "index"))))

      "update_card"
      (do (check-keys! raw-op #{:op :id :patch} "update_card")
          {:op "update_card" :id (valid-id! (:id raw-op) "id") :patch (validate-card-patch! (:patch raw-op))})

      "move_card"
      (do (check-keys! raw-op #{:op :id :index} "move_card")
          {:op "move_card" :id (valid-id! (:id raw-op) "id")
           :index (validate-index! (:index raw-op) (dec max-cards) "index")})

      "reorder_cards"
      (do (check-keys! raw-op #{:op :ids} "reorder_cards")
          (let [ids (:ids raw-op)]
            (when-not (and (vector? ids) (seq ids) (<= (count ids) max-cards))
              (invalid-op! "Expected non-empty ids array for reorder_cards"))
            (let [clean-ids (mapv #(valid-id! % "card.id") ids)]
              (check-unique-by! clean-ids identity "Duplicate card IDs in reorder_cards")
              {:op "reorder_cards" :ids clean-ids})))

      "remove_card"
      (do (check-keys! raw-op #{:op :id} "remove_card")
          {:op "remove_card" :id (valid-id! (:id raw-op) "id")})

      "add_item"
      (do (check-keys! raw-op #{:op :card_id :item :index} "add_item")
          (cond-> {:op "add_item"
                   :card_id (valid-id! (:card_id raw-op) "card_id")
                   :item (validate-any-item! (:item raw-op))}
            (contains? raw-op :index) (assoc :index (validate-index! (:index raw-op) max-items-per-card "index"))))

      ("toggle_item" "update_item" "move_item" "remove_item")
      (let [extra-key (case op-str "toggle_item" :done "update_item" :patch "move_item" :index "remove_item" nil)]
        (check-keys! raw-op (cond-> #{:op :card_id :item_id} extra-key (conj extra-key)) op-str)
        (let [base {:op op-str
                    :card_id (valid-id! (:card_id raw-op) "card_id")
                    :item_id (valid-id! (:item_id raw-op) "item_id")}]
          (case op-str
            "toggle_item" (cond-> base (contains? raw-op :done) (assoc :done (validate-bool! (:done raw-op) "done")))
            "update_item" (assoc base :patch (validate-item-patch! (:patch raw-op)))
            "move_item" (assoc base :index (validate-index! (:index raw-op) (dec max-items-per-card) "index"))
            "remove_item" base)))

      (invalid-op! (str "Unknown live UI operation " (pr-str op-str))))))

(defn- apply-single-op [scene raw-op]
  (let [{:keys [op id card patch ids card_id item_id index] :as norm-op} (validate-op-shape! raw-op)]
    (case op
      ("set_layout" "set_theme" "set_header")
      (merge scene (dissoc norm-op :op))

      "focus_card"
      (do (when id (require-card! scene id))
          (assoc scene :focus id))

      "add_card"
      (let [cards (:cards scene)]
        (when (>= (count cards) max-cards)
          (invalid-op! (str "Cannot exceed " max-cards " cards")))
        (when (index-by-id cards (:id card))
          (invalid-op! (str "Card id already exists: " (pr-str (:id card)))))
        (assoc scene :cards (insert-optional-index cards norm-op card)))

      "update_card"
      (let [[idx existing] (require-card! scene id)]
        (assoc-in scene [:cards idx] (validate-card! (merge existing patch))))

      "move_card"
      (let [[from _] (require-card! scene id)]
        (assoc scene :cards (move-at (:cards scene) from index)))

      "reorder_cards"
      (let [cards (:cards scene)
            by-id (into {} (map (juxt :id identity)) cards)]
        (when-not (and (= (count ids) (count cards))
                       (= (set ids) (set (keys by-id))))
          (invalid-op! "reorder_cards ids must be an exact permutation of existing card IDs"))
        (assoc scene :cards (mapv by-id ids)))

      "remove_card"
      (let [[idx _] (require-card! scene id)
            next-cards (remove-at (:cards scene) idx)
            next-focus (if (= id (:focus scene)) (:id (first next-cards)) (:focus scene))]
        (assoc scene :cards next-cards :focus next-focus))

      "toggle_item"
      (let [[cidx c] (require-card! scene card_id #{"checklist"} "toggle_item")
            [iidx item] (require-item! c item_id)
            next-done (if (contains? norm-op :done) (:done norm-op) (not (:done item)))]
        (assoc-in scene [:cards cidx :items iidx :done] next-done))

      "add_item"
      (let [[cidx c] (require-card! scene card_id #{"timeline" "checklist"} "add_item")
            items (:items c)]
        (when (>= (count items) max-items-per-card)
          (invalid-op! (str "Card cannot exceed " max-items-per-card " items")))
        (let [item (validate-item! (:kind c) (:item norm-op))]
          (when (index-by-id items (:id item))
            (invalid-op! (str "Item id already exists in card: " (pr-str (:id item)))))
          (assoc-in scene [:cards cidx :items] (insert-optional-index items norm-op item))))

      "update_item"
      (let [[cidx c] (require-card! scene card_id #{"timeline" "checklist"} "update_item")
            [iidx item] (require-item! c item_id)]
        (assoc-in scene [:cards cidx :items iidx] (validate-item! (:kind c) (merge item patch))))

      "move_item"
      (let [[cidx c] (require-card! scene card_id #{"timeline" "checklist"} "move_item")
            [from _] (require-item! c item_id)]
        (assoc-in scene [:cards cidx :items] (move-at (:items c) from index)))

      "remove_item"
      (let [[cidx c] (require-card! scene card_id #{"timeline" "checklist"} "remove_item")
            [iidx _] (require-item! c item_id)]
        (assoc-in scene [:cards cidx :items] (remove-at (:items c) iidx))))))

;; ---- Declarative button validation ----

(defn- validate-operations-vec!
  ([ops] (validate-operations-vec! ops max-ops-per-call))
  ([ops limit]
   (when-not (and (vector? ops) (seq ops))
     (invalid-op! "Expected non-empty operations array"))
   (when (> (count ops) limit)
     (invalid-op! (str "Cannot apply more than " limit " operations in a single batch")))
   (doseq [op ops]
     (when-not (and (map? op) (string? (:op op)))
       (invalid-op! "Each operation must be an object with a string \"op\" field")))
   ops))

(defn- parse-json-checked! [raw-json label]
  (let [s (clean-string! raw-json label 65536 false)]
    (try
      (check-depth! s)
      (catch Exception e
        (invalid-op! (str "Invalid " label ": " (ex-message e)))))
    (try (read-json s)
         (catch Exception e
           (invalid-op! (str "Malformed " label ": " (ex-message e)))))))

(defn- parse-operations-json! [raw-json]
  (validate-operations-vec! (parse-json-checked! raw-json "operations_json")))

(defn- validate-button! [raw]
  (check-keys! raw #{:id :label :icon :tone :tool_name :description :operations} "button")
  (let [id (valid-id! (:id raw) "button.id")
        label (clean-string! (:label raw) "button.label" max-button-label-chars false)
        icon (if (contains? raw :icon)
               (enum-string! (:icon raw) valid-icons "button.icon")
               "spark")
        tone (if (contains? raw :tone)
               (enum-string! (:tone raw) valid-tones "button.tone")
               "accent")
        tool-name (clean-string! (:tool_name raw) "button.tool_name" 48 false)
        _ (when-not (re-matches button-tool-pattern tool-name)
            (invalid-op! "Invalid button.tool_name: expected press_<1-40 lowercase letters, digits, or underscores>"))
        description (if (contains? raw :description)
                      (clean-string! (:description raw) "button.description" max-short-chars false)
                      (str "Press the \"" label "\" button on the live canvas."))
        ops (mapv validate-op-shape!
                  (validate-operations-vec! (:operations raw) max-ops-per-button))]
    {:id id
     :label label
     :icon icon
     :tone tone
     :tool_name tool-name
     :description description
     :operations ops}))

(defn- validate-buttons! [raw-buttons]
  (when-not (vector? raw-buttons)
    (invalid-op! "Expected array for buttons"))
  (when (> (count raw-buttons) max-buttons)
    (invalid-op! (str "Cannot expose more than " max-buttons " buttons")))
  (let [validated (mapv validate-button! raw-buttons)]
    (check-unique-by! validated :id "Duplicate button IDs")
    (check-unique-by! validated :tool_name "Duplicate button tool_name values")
    validated))

(defn- parse-buttons-json! [raw-json]
  (validate-buttons! (parse-json-checked! raw-json "buttons_json")))

(defn- public-button [btn]
  (select-keys btn [:id :label :icon :tone :tool_name :description]))

;; ---- Structural diff computation ----

(defn- compute-diff [old-scene new-scene]
  (let [old-cards (:cards old-scene)
        new-cards (:cards new-scene)
        old-by-id (into {} (map-indexed (fn [i c] [(:id c) {:idx i :card c}]) old-cards))
        new-by-id (into {} (map-indexed (fn [i c] [(:id c) {:idx i :card c}]) new-cards))
        added (into [] (comp (map :id) (remove #(contains? old-by-id %))) new-cards)
        removed (into [] (comp (map :id) (remove #(contains? new-by-id %))) old-cards)
        moved (into [] (for [{:keys [id]} new-cards
                             :let [o (get old-by-id id)
                                   n (get new-by-id id)]
                             :when (and o (or (not= (:idx o) (:idx n))
                                              (and (:items (:card o))
                                                   (:items (:card n))
                                                   (not= (mapv :id (:items (:card o)))
                                                         (mapv :id (:items (:card n)))))))]
                         id))
        updated (into [] (for [{:keys [id] :as c} new-cards
                               :let [o (get old-by-id id)]
                               :when (and o (not= (:card o) c))]
                           id))
        layout-changed? (not= (:layout old-scene) (:layout new-scene))
        theme-changed? (or (not= (:theme old-scene) (:theme new-scene))
                           (not= (:density old-scene) (:density new-scene))
                           (not= (:motion old-scene) (:motion new-scene)))
        focus-changed? (not= (:focus old-scene) (:focus new-scene))
        buttons-changed? (not= (or (:buttons old-scene) []) (or (:buttons new-scene) []))
        parts (cond-> []
                layout-changed? (conj (str "layout -> " (:layout new-scene)))
                theme-changed? (conj (str "theme -> " (:theme new-scene)))
                focus-changed? (conj (str "focus -> " (or (:focus new-scene) "none")))
                buttons-changed? (conj (if (seq (:buttons new-scene))
                                         (str "buttons -> " (str/join ", " (map :tool_name (:buttons new-scene))))
                                         "buttons cleared"))
                (seq added) (conj (str "added " (str/join ", " added)))
                (seq removed) (conj (str "removed " (str/join ", " removed)))
                (seq moved) (conj (str "moved " (str/join ", " moved)))
                (seq updated) (conj (str "updated " (str/join ", " updated))))]
    {:added added
     :removed removed
     :moved moved
     :updated updated
     :layout_changed layout-changed?
     :theme_changed theme-changed?
     :focus_changed focus-changed?
     :buttons_changed buttons-changed?
     :summary (if (seq parts) (str/join "; " parts) "no-op")}))

;; ---- Authoritative state cell, locking & principal authorization ----

(defn- initial-cell-data [owner-principal]
  {:owner-principal owner-principal
   :version 0
   :plugin-revision 0
   :scene-data initial-scene-data
   :undo-stack []
   :redo-stack []
   :last-diff nil
   :last-transition nil
   :tool-call-seq 0
   :tool-calls []})

(defn- public-scene [{:keys [version plugin-revision scene-data undo-stack redo-stack]}]
  (-> scene-data
      (assoc :version version
             :plugin_revision (long (or plugin-revision 0))
             :buttons (mapv public-button (or (:buttons scene-data) []))
             :can_undo (boolean (seq undo-stack))
             :can_redo (boolean (seq redo-stack)))))

(defn- public-response [s]
  {:scene (public-scene s)
   :program (:program s)
   :plugin_revision (long (or (:plugin-revision s) 0))
   :diff (:last-diff s)
   :transition (:last-transition s)
   :tool_calls (vec (or (:tool-calls s) []))})

(defn- caller-principal [context]
  (let [p (get-in context [:auth :principal])]
    (when (and (string? p) (not (str/blank? p)))
      p)))

(defn- assert-authorized-caller! [context]
  (when (some? (:chat/subagent-meta context))
    (forbidden! "Subagents are not permitted to access or mutate the live UI"))
  (let [p (caller-principal context)]
    (when-not p
      (forbidden! "Authenticated principal required for live UI access"))
    p))

(defn- ensure-and-check-owner! [data context principal]
  (let [configured (let [p (:live-ui/owner-principal context)]
                     (when (and (string? p) (not (str/blank? p))) p))
        s (or data (initial-cell-data (or configured principal)))
        owner (or (:owner-principal s) configured)]
    (cond
      (= (:owner-principal s) principal) s
      (or (nil? owner) (= owner principal)) (assoc s :owner-principal principal)
      :else (forbidden! "Access denied: live UI belongs to a different principal"))))

(defn- push-bounded [stack entry max-size]
  (let [next-stack (conj (vec stack) entry)]
    (if (> (count next-stack) max-size)
      (into [] (subvec next-stack (- (count next-stack) max-size)))
      next-stack)))

(defn- append-tool-call [state {:keys [tool actor status version plugin_revision pressed_button args_preview result_preview]}]
  (let [next-seq (inc (long (or (:tool-call-seq state) 0)))
        entry {:seq next-seq
               :tool tool
               :actor actor
               :status status
               :version (if (some? version) version (:version state))
               :plugin_revision (long (or plugin_revision (:plugin-revision state) 0))
               :pressed_button pressed_button
               :args_preview (truncate-preview (or args_preview "") max-args-preview-chars)
               :result_preview (truncate-preview (or result_preview "") max-result-preview-chars)
               :created_at (now-iso)}]
    (assoc state
           :tool-call-seq next-seq
           :tool-calls (push-bounded (:tool-calls state) entry max-tool-calls-log))))

(defn- publish-program [cur candidate]
  ;; The caller holds the scene lock. Validate and prepare the full candidate
  ;; first. If the host rejects the edit, neither history nor scene advances.
  ;; The generated catalog also takes this lock via :live-ui/scene, so a
  ;; reader can never invoke a half-published program.
  (let [replace! (get-in cur [:compiler :replace!])]
    (if (and replace! (not= (:plugin-revision cur) (:plugin-revision candidate)))
      (let [proof (replace! (:plugin-revision cur) (get-in candidate [:scene-data :buttons]))]
        (assoc candidate :program proof :plugin-revision (:revision proof)))
      candidate)))

(defn- with-state-tx [f]
  ;; Serialize all state reads/mutations and atomic button-catalog revision
  ;; updates under one lock inside the declared `:state-cell` resource.
  ;; `f` returns `[candidate result]`; if `result` is a fn, it is called with
  ;; the final post-publish state so responses always reflect the committed
  ;; host program & revision.
  ((:with-resource state-res)
   (fn [cell]
     (let [{:keys [tx-lock]} (or @cell (swap! cell #(or % {:tx-lock (Object.) :data nil})))]
       (locking tx-lock
         (let [cur (:data @cell)
               [candidate result] (f cur)
               next-data (publish-program cur candidate)]
           (when (not (identical? next-data cur))
             (swap! cell assoc :data next-data))
           (if (fn? result) (result next-data) result)))))))

(defn- install-program! [{:keys [initial replace! execute]}]
  ;; Only the startup runner can bind the compiler, before the first session.
  ;; No host admin functions are stored here or put into the tool context.
  (with-state-tx
    (fn [cur]
      (when (or cur (not (ifn? replace!)) (not (ifn? execute)))
        (throw (ex-info "Canvas compiler must be installed before first use" {:reason :conflict})))
      [(assoc (initial-cell-data nil)
              :program initial :plugin-revision (:revision initial)
              :compiler {:replace! replace! :execute execute})
       nil])))

(defn- with-owner-tx [context f]
  (let [principal (assert-authorized-caller! context)]
    (with-state-tx
      (fn [cur]
        (f (ensure-and-check-owner! cur context principal))))))

(defn- authorized-snapshot [context]
  (with-owner-tx context (fn [owned] [owned public-response])))

(defn- authorized-scene [context]
  (:scene (authorized-snapshot context)))

(defn- publish-version-event! [context store version]
  ;; Non-durable version-only signal over multiplexed SSE (`integration.*` is relayed
  ;; by browser-client.js:592). Never puts scene content, labels, diffs, or tool args
  ;; onto the bus.
  (when-let [events (optional-entrypoint context :harness/events)]
    (when-let [publish! (:publish! events)]
      (try
        (publish! context store {:durable? false
                                 :scope "gui"
                                 :type "integration.live_ui.updated"
                                 :payload {:version version}})
        (catch Exception _ nil)))))

(defn- assert-expected-version! [expected-version]
  (when-not (and (integer? expected-version) (not (neg? expected-version)))
    (invalid-op! "expected_version is required and must be a non-negative integer"))
  (long expected-version))

(defn- commit-scene
  [state new-data {:keys [label actor pressed-button undo-stack redo-stack]}]
  (let [old-data (:scene-data state)
        diff (compute-diff old-data new-data)
        rev (long (or (:plugin-revision state) 0))
        next-rev (if (= (or (:buttons old-data) []) (or (:buttons new-data) [])) rev (inc rev))]
    (assoc state
           :version (inc (long (:version state)))
           :plugin-revision next-rev
           :scene-data new-data
           :undo-stack (or undo-stack (push-bounded (:undo-stack state) old-data max-undo-depth))
           :redo-stack (or redo-stack [])
           :last-diff diff
           :last-transition {:label (or label (:summary diff))
                             :motion (:motion new-data)
                             :actor actor
                             :pressed_button pressed-button})))

(defn- log-and-fail [state tool-entry outcome]
  [(if tool-entry
     (append-tool-call state (assoc tool-entry :status "failed"))
     state)
   outcome])

(defn- run-versioned-tx!
  "Execute a versioned, owner-authorized state transaction, handling auth,
  optimistic concurrency, optional pre-checks (e.g. stale button tool check
  before version-conflict), conflict logging/throws, and SSE version pings."
  [context store expected-version {:keys [prepare! pre-check conflict-log apply!]}]
  (let [_ (assert-authorized-caller! context)
        expected (assert-expected-version! expected-version)
        prepared (when prepare! (prepare!))
        result (with-owner-tx
                 context
                 (fn [owned]
                   (or (when pre-check (pre-check owned prepared))
                       (if-not (= expected (long (:version owned)))
                         (let [actual (:version owned)
                               msg (str "Version conflict: expected " expected ", current version is " actual)]
                           (log-and-fail owned
                                         (when conflict-log (conflict-log owned prepared msg))
                                         {:conflict? true :expected expected :actual actual}))
                         (apply! owned prepared)))))]
    (when (:stale? result)
      (stale-plugin-tool! (:message result)))
    (when (:conflict? result)
      (version-conflict! (:expected result) (:actual result)))
    (publish-version-event! context store (get-in result [:scene :version]))
    result))

(defn- apply-history-or-batch [state ops label actor]
  (let [old-data (:scene-data state)
        single-special (when (= 1 (count ops)) (:op (first ops)))]
    (case single-special
      "undo"
      (do
        (check-keys! (first ops) #{:op} "undo")
        (when-not (seq (:undo-stack state))
          (invalid-op! "Nothing to undo"))
        (commit-scene state (peek (:undo-stack state))
                      {:label (or label "Undo")
                       :actor actor
                       :undo-stack (pop (:undo-stack state))
                       :redo-stack (push-bounded (:redo-stack state) old-data max-undo-depth)}))

      "redo"
      (do
        (check-keys! (first ops) #{:op} "redo")
        (when-not (seq (:redo-stack state))
          (invalid-op! "Nothing to redo"))
        (commit-scene state (peek (:redo-stack state))
                      {:label (or label "Redo")
                       :actor actor
                       :redo-stack (pop (:redo-stack state))}))

      "reset"
      (do
        (check-keys! (first ops) #{:op} "reset")
        (commit-scene state initial-scene-data
                      {:label (or label "Reset scene")
                       :actor actor}))

      (do
        (when (some #(#{"undo" "redo" "reset"} (:op %)) ops)
          (invalid-op! "undo, redo, and reset must be invoked as a single-operation batch"))
        (commit-scene state (reduce apply-single-op old-data ops)
                      {:label label :actor actor})))))

(defn- mutate-scene!
  [context store expected-version ops label actor tool-log]
  (run-versioned-tx!
    context store expected-version
    {:prepare! (fn []
                 (let [clean-label (when (some? label)
                                     (clean-string! label "label" max-label-chars false))]
                   (validate-operations-vec! ops)
                   clean-label))
     :conflict-log (when tool-log
                     (fn [_ _ msg]
                       {:tool (:tool tool-log) :actor actor
                        :args_preview (:args-preview tool-log) :result_preview msg}))
     :apply! (fn [owned clean-label]
               (let [committed (apply-history-or-batch owned ops clean-label actor)
                     final-state (if tool-log
                                   (append-tool-call
                                     committed
                                     {:tool (:tool tool-log)
                                      :actor actor
                                      :status "succeeded"
                                      :args_preview (:args-preview tool-log)
                                      :result_preview (str "v" (:version committed) " · " (:summary (:last-diff committed)))})
                                   committed)]
                 [final-state public-response]))}))

(defn- rewrite-scene-and-plugin!
  "Apply optional scene operations and/or replace the canvas controls. The
  host publishes new code before the scene lock is released. Standalone
  installations without the host retain their declarative catalog."
  [context store expected-version ops buttons-present? buttons label args-preview]
  (run-versioned-tx!
    context store expected-version
    {:prepare! (fn []
                 (when-not (or (some? ops) buttons-present?)
                   (invalid-op! "rewrite_live_ui requires operations_json and/or buttons_json"))
                 (let [clean-label (when (some? label)
                                     (clean-string! label "label" max-label-chars false))]
                   (when (some? ops)
                     (validate-operations-vec! ops)
                     (when (some #(#{"undo" "redo" "reset"} (:op %)) ops)
                       (invalid-op! "rewrite_live_ui does not accept undo, redo, or reset; use mutate_live_ui")))
                   {:clean-label clean-label
                    :validated-buttons (when buttons-present? (validate-buttons! buttons))}))
     :conflict-log (fn [_ _ msg]
                     {:tool "rewrite_live_ui" :actor "agent"
                      :args_preview args-preview :result_preview msg})
     :apply! (fn [owned {:keys [clean-label validated-buttons]}]
               (let [old-data (:scene-data owned)
                     after-ops (if (seq ops) (reduce apply-single-op old-data ops) old-data)
                     next-buttons (if buttons-present? validated-buttons (or (:buttons old-data) []))
                     committed (commit-scene owned (assoc after-ops :buttons next-buttons)
                                             {:label clean-label :actor "agent"})
                     exposed (mapv :tool_name next-buttons)
                     result-msg (str "v" (:version committed)
                                     " · rev " (:plugin-revision committed)
                                     (when (seq exposed)
                                       (str " · exposed " (str/join ", " exposed)))
                                     " · " (:summary (:last-diff committed)))
                     final-state (append-tool-call committed
                                                   {:tool "rewrite_live_ui"
                                                    :actor "agent"
                                                    :status "succeeded"
                                                    :args_preview args-preview
                                                    :result_preview result-msg})]
                 [final-state #(assoc (public-response %) :exposed_tools exposed)]))}))

(defn- press-button!
  "Execute a declarative button's validated operations. When invoked by an agent
  via a dynamically exposed `press_*` tool, verifies that `plugin_revision`,
  `button_id`, and `tool_name` still match the live plugin state (failing closed
  for stale in-flight tool definitions) and records the tool call receipt."
  [context store {:keys [expected_version button_id tool_name plugin_revision actor]}]
  (let [agent-call? (= "agent" actor)
        args-preview (when agent-call? (write-json {:expected_version expected_version}))
        stale-fail (fn [owned bid cur-rev msg]
                     (log-and-fail owned
                                   {:tool (or tool_name "press_button")
                                    :actor "agent"
                                    :plugin_revision cur-rev
                                    :pressed_button bid
                                    :args_preview args-preview
                                    :result_preview msg}
                                   {:stale? true :message msg}))]
    (run-versioned-tx!
      context store expected_version
      {:prepare! #(valid-id! button_id "button_id")
       :pre-check (fn [owned bid]
                    (let [cur-rev (long (or (:plugin-revision owned) 0))
                          btn (some #(when (= bid (:id %)) %) (:buttons (:scene-data owned)))]
                      (cond
                        (and agent-call? (not= (long (or plugin_revision -1)) cur-rev))
                        (stale-fail owned bid cur-rev
                                    (str "Stale button tool " tool_name
                                         " (plugin revision " plugin_revision ", current is " cur-rev ")"))

                        (or (nil? btn)
                            (and agent-call? (not= tool_name (:tool_name btn))))
                        (if agent-call?
                          (stale-fail owned bid cur-rev
                                      (str "Stale button tool " tool_name ": button " (pr-str bid) " is no longer active"))
                          (invalid-op! (str "Unknown button_id " (pr-str bid)))))))
       :conflict-log (when agent-call?
                       (fn [_ bid msg]
                         {:tool tool_name :actor "agent" :pressed_button bid
                          :args_preview args-preview :result_preview msg}))
       :apply! (fn [owned bid]
                 (let [cur-rev (long (or (:plugin-revision owned) 0))
                       old-data (:scene-data owned)
                       btn (some #(when (= bid (:id %)) %) (:buttons old-data))
                       new-data (if-let [execute (get-in owned [:compiler :execute])]
                                  (execute cur-rev bid old-data apply-single-op)
                                  (reduce apply-single-op old-data (:operations btn)))
                       committed (commit-scene owned new-data
                                               {:label (str "Pressed " (:label btn))
                                                :actor actor
                                                :pressed-button bid})
                       final-state (if agent-call?
                                     (append-tool-call committed
                                                       {:tool tool_name
                                                        :actor "agent"
                                                        :status "succeeded"
                                                        :pressed_button bid
                                                        :args_preview args-preview
                                                        :result_preview (str "v" (:version committed)
                                                                             " · pressed " bid
                                                                             " · " (:summary (:last-diff committed)))})
                                     committed)]
                   [final-state #(assoc (public-response %) :pressed_button bid)]))})))

;; ---- Agent tools & untrusted :request-context contributor ----

(defn- tool-result [status extra]
  (merge {:status status
          :stdout ""
          :stderr ""
          :stdout_truncated false
          :stderr_truncated false}
         extra))

(defn- with-tool-errors [handled-reasons f]
  (try
    (f)
    (catch clojure.lang.ExceptionInfo e
      (let [{:keys [reason current_version]} (ex-data e)]
        (if (contains? handled-reasons reason)
          (tool-result "failed"
                       (cond-> {:reason (name reason)
                                :message (ex-message e)}
                         (= :version-conflict reason) (assoc :current_version current_version)))
          (throw e))))))

(defn- scene-tool-result [res extra-keys]
  (tool-result "succeeded"
               (assoc (select-keys res (into [:plugin_revision :scene :diff :transition] extra-keys))
                      :version (get-in res [:scene :version]))))

(defn- invoke-inspect-live-ui! [{:keys [context]} _args _stopped?]
  (let [scene (with-owner-tx
                context
                (fn [owned]
                  (let [pub (public-scene owned)
                        logged (append-tool-call owned
                                                 {:tool "inspect_live_ui"
                                                  :actor "agent"
                                                  :status "succeeded"
                                                  :args_preview "{}"
                                                  :result_preview (str "v" (:version owned) " · " (:layout pub)
                                                                       " · " (count (:cards pub)) " cards"
                                                                       (when (seq (:buttons pub))
                                                                         (str ", " (count (:buttons pub)) " buttons")))})]
                    [logged pub])))]
    (tool-result "succeeded" {:scene scene})))

(defn- invoke-mutate-live-ui! [{:keys [context store]} {:keys [expected_version operations_json label]} _stopped?]
  (let [ops (parse-operations-json! operations_json)
        args-preview (write-json (cond-> {:expected_version expected_version
                                          :operations_json operations_json}
                                   label (assoc :label label)))]
    (with-tool-errors #{:version-conflict}
      #(scene-tool-result
         (mutate-scene! context store expected_version ops label "agent"
                        {:tool "mutate_live_ui" :args-preview args-preview})
         nil))))

(defn- invoke-rewrite-live-ui!
  [{:keys [context store]} {:keys [expected_version operations_json buttons_json label]} _stopped?]
  (let [ops (when (some? operations_json) (parse-operations-json! operations_json))
        buttons-present? (some? buttons_json)
        buttons (when buttons-present? (parse-buttons-json! buttons_json))
        args-preview (write-json (cond-> {:expected_version expected_version}
                                   operations_json (assoc :operations_json operations_json)
                                   buttons_json (assoc :buttons_json buttons_json)
                                   label (assoc :label label)))]
    (with-tool-errors #{:version-conflict}
      #(scene-tool-result
         (rewrite-scene-and-plugin! context store expected_version ops buttons-present? buttons label args-preview)
         [:exposed_tools]))))

(defn- invoke-generated-button!
  [{:keys [context store]} {:keys [button_id tool_name plugin_revision expected_version]}]
  (with-tool-errors #{:version-conflict :stale-plugin-tool}
    #(scene-tool-result
       (press-button! context store {:expected_version expected_version
                                     :button_id button_id
                                     :tool_name tool_name
                                     :plugin_revision plugin_revision
                                     :actor "agent"})
       [:pressed_button])))

(defn- enum-doc [values]
  (str/join "|" (sort values)))

(def ^:private op-shapes-doc
  (str "Operation shapes (zero-based index): "
       "{\"op\":\"set_layout\",\"layout\":\"" (enum-doc valid-layouts) "\",\"density\":\"" (enum-doc valid-densities) "\"?,\"motion\":\"" (enum-doc valid-motions) "\"?}; "
       "{\"op\":\"set_theme\",\"theme\":\"" (enum-doc valid-themes) "\",\"density\"?,\"motion\"?}; "
       "{\"op\":\"set_header\",\"title\":\"...\"?,\"subtitle\":\"...\"?}; "
       "{\"op\":\"focus_card\",\"id\":\"<card_id>|null\"}; "
       "{\"op\":\"add_card\",\"index\":0?,\"card\":{\"id\":\"...\",\"kind\":\"" (enum-doc valid-kinds) "\",\"title\":\"...\",\"subtitle\"?,\"body\"?,\"value\"?,\"icon\":\"" (enum-doc valid-icons) "\"?,\"art\":\"" (enum-doc valid-arts) "\"?,\"items\":[{\"id\":\"...\",\"text\":\"...\",\"done\":false}|{\"id\":\"...\",\"time\":\"08:00\",\"text\":\"...\"}]?,\"span\":1|2?,\"tone\":\"" (enum-doc valid-tones) "\"?}}; "
       "{\"op\":\"update_card\",\"id\":\"...\",\"patch\":{...}}; "
       "{\"op\":\"move_card\",\"id\":\"...\",\"index\":0}; "
       "{\"op\":\"reorder_cards\",\"ids\":[\"...\",...]}; "
       "{\"op\":\"remove_card\",\"id\":\"...\"}; "
       "{\"op\":\"toggle_item\",\"card_id\":\"...\",\"item_id\":\"...\",\"done\":true?}; "
       "{\"op\":\"add_item\",\"card_id\":\"...\",\"index\":0?,\"item\":{...}}; "
       "{\"op\":\"update_item\",\"card_id\":\"...\",\"item_id\":\"...\",\"patch\":{...}}; "
       "{\"op\":\"move_item\",\"card_id\":\"...\",\"item_id\":\"...\",\"index\":0}; "
       "{\"op\":\"remove_item\",\"card_id\":\"...\",\"item_id\":\"...\"}."))

(def ^:private live-ui-tools-spec
  {"inspect_live_ui"
   {:description "Inspect the current live interactive WebView UI scene, including its current version, plugin_revision, layout, theme, focus, cards, and dynamically exposed buttons."
    :read-only? true
    :typed-args? true
    :arguments []
    :invoke-with-context! invoke-inspect-live-ui!}
   "mutate_live_ui"
   {:description (str "Atomically mutate the live interactive WebView UI with smooth animated element transitions. "
                      "Always pass current integer expected_version and operations_json (JSON array of 1–16 ops, or single-op history [{\"op\":\"undo\"|\"redo\"|\"reset\"}]). "
                      op-shapes-doc)
    :read-only? false
    :typed-args? true
    :arguments [{:name "expected_version" :type :integer :minimum 0
                 :description "Required current scene version for optimistic concurrency."}
                {:name "operations_json" :type :string
                 :description "JSON array of 1–16 operation objects to apply atomically."}
                {:name "label" :type :string :optional true
                 :description "Optional short human-readable caption describing this UI transition."}]
    :invoke-with-context! invoke-mutate-live-ui!}
   "rewrite_live_ui"
   {:description (str "Rewrite the canvas and define its press_* tools. With the live host, changing buttons_json "
                      "compiles and replaces the running Clojure actions plugin. Editing only scene data leaves its code alone. "
                      "Supply expected_version plus operations_json and/or buttons_json. "
                      "Each button in buttons_json: {\"id\":\"rain-plan\",\"label\":\"Rain plan\",\"icon\":\"rain\"?,\"tone\":\"accent\"?,\"tool_name\":\"press_rain_plan\",\"description\":\"...\"?,\"operations\":[...]}. "
                      "Exposed press_* tools become available on the next turn and accept {\"expected_version\":N}. "
                      op-shapes-doc)
    :read-only? false
    :typed-args? true
    :arguments [{:name "expected_version" :type :integer :minimum 0
                 :description "Required current scene version for optimistic concurrency."}
                {:name "operations_json" :type :string :optional true
                 :description "Optional JSON array of 1–16 non-history scene operations to apply as part of this rewrite."}
                {:name "buttons_json" :type :string :optional true
                 :description "Optional JSON array of 0–8 declarative button specs to expose dynamically as press_* tools."}
                {:name "label" :type :string :optional true
                 :description "Optional short human-readable caption describing this live rewrite."}]
    :invoke-with-context! invoke-rewrite-live-ui!}})

(defn- live-ui-tools [context]
  ;; Hide live UI tools from subagents completely so they cannot even attempt to call them.
  (if (some? (:chat/subagent-meta context))
    {}
    live-ui-tools-spec))

(def ^:private fixed-button-tool-description
  "Press a dynamically defined button on the live canvas. Pass the current expected_version.")

(defn- eligible-principal [context]
  (when (and (map? context) (nil? (:chat/subagent-meta context)))
    (caller-principal context)))

(defn- dynamic-button-tools
  "Reads active declarative button specs atomically from `:llm.live-ui/state`
  and dynamically exposes one `press_*` tool per button for the authorized
  owner principal (never for subagents or other principals). Uses ONLY a fixed
  trusted tool description (never untrusted rewritten `:label` or `:description`,
  which stay in GET and untrusted `:evidence`). Each exposed tool closes over
  the exact `:plugin-revision` and fails closed if stale."
  [context]
  (if-let [principal (eligible-principal context)]
    (try
      (let [snap (with-state-tx
                   (fn [cur]
                     (let [owned (ensure-and-check-owner! cur context principal)]
                       [owned {:plugin-rev (long (or (:plugin-revision owned) 0))
                               :buttons (when-not (:compiler owned) (:buttons (:scene-data owned)))}])))
            rev (:plugin-rev snap)]
        (into {}
              (for [{:keys [id tool_name]} (:buttons snap)]
                [tool_name
                 {:description fixed-button-tool-description
                  :read-only? false
                  :typed-args? true
                  :arguments [{:name "expected_version" :type :integer :minimum 0
                               :description "Required current scene version for optimistic concurrency."}]
                  :invoke-with-context!
                  (fn [call-site args _stopped?]
                    (invoke-generated-button!
                      call-site
                      {:button_id id
                       :tool_name tool_name
                       :plugin_revision rev
                       :expected_version (:expected_version args)}))}])))
      (catch Exception _ {}))
    {}))

(defn- live-ui-request-context [{:keys [context]}]
  ;; Deliver compact live UI summary strictly as untrusted :evidence (never system instructions).
  (when (eligible-principal context)
    (try
      (let [scene (authorized-scene context)]
        [{:id "live-ui-state"
          :class :advice
          :priority 20
          :dedupe-key "live-ui-state"
          :evidence {:version (:version scene)
                     :plugin_revision (:plugin_revision scene)
                     :title (:title scene)
                     :layout (:layout scene)
                     :theme (:theme scene)
                     :density (:density scene)
                     :motion (:motion scene)
                     :focus (:focus scene)
                     :can_undo (:can_undo scene)
                     :can_redo (:can_redo scene)
                     :buttons (mapv #(select-keys % [:id :label :tool_name :description]) (:buttons scene))
                     :cards (mapv (fn [c]
                                    (cond-> {:id (:id c) :kind (:kind c) :title (:title c)}
                                      (seq (:items c)) (assoc :item_ids (mapv :id (:items c)))))
                                  (:cards scene))}}])
      (catch Exception _ nil))))

;; ---- HTTP routes (/v1/live-ui, /v1/live-ui/mutate, /v1/live-ui/press-button) ----

(defn- latest-cursor-for [context store]
  (or (when-let [events (optional-entrypoint context :harness/events)]
        (when-let [lc (:latest-cursor events)]
          (try (lc context store) (catch Exception _ 0))))
      0))

(def ^:private error-status
  {:version-conflict 409
   :stale-plugin-tool 409
   :forbidden 403
   :unavailable 503})

(defn- live-ui-error-response [json-response ^Throwable e]
  (if (instance? clojure.lang.ExceptionInfo e)
    (let [{:keys [reason current_version]} (ex-data e)
          status (get error-status reason 400)
          error (cond-> {:message (ex-message e)
                         :reason (if reason (name reason) "bad-request")}
                  (= :version-conflict reason) (assoc :current_version current_version))]
      (json-response status {:error error}))
    (throw e)))

(defn- live-ui-handler [parse-body? f]
  (fn [{:keys [context auth] :as req}]
    (let [{:keys [json-response parse-json-body resolve-store]} (lookup :server/helpers)
          store (try (resolve-store req) (catch Exception _ nil))
          authed-ctx (cond-> context auth (assoc :auth auth))]
      (try
        (let [body (when parse-body?
                     (let [b (parse-json-body req)]
                       (when-not (map? b)
                         (invalid-op! "Expected JSON object body"))
                       b))
              snap (f authed-ctx store body)]
          (json-response 200 (assoc snap :cursor (latest-cursor-for authed-ctx store))))
        (catch clojure.lang.ExceptionInfo e
          (live-ui-error-response json-response e))))))

(defn- live-ui-routes []
  [{:method :get :path "/v1/live-ui" :scope :client
    :handler (live-ui-handler false (fn [ctx _ _] (authorized-snapshot ctx)))}
   {:method :post :path "/v1/live-ui/mutate" :scope :client
    :handler (live-ui-handler true
                              (fn [ctx store body]
                                (let [ops (cond
                                            (contains? body :operations) (validate-operations-vec! (:operations body))
                                            (contains? body :operations_json) (parse-operations-json! (:operations_json body))
                                            :else (invalid-op! "Expected operations array or operations_json string"))]
                                  (mutate-scene! ctx store (:expected_version body) ops (:label body) "user" nil))))}
   {:method :post :path "/v1/live-ui/press-button" :scope :client
    :handler (live-ui-handler true
                              (fn [ctx store body]
                                (press-button! ctx store {:expected_version (:expected_version body)
                                                          :button_id (:button_id body)
                                                          :actor "user"})))}])

{:target :chat/extensions
 :requires #{:json/read :json/write :json/check-depth! :llm/optional-entrypoint}
 :resources {:llm.live-ui/state {:adapter :state-cell
                                 :overlap :overlap-allowed
                                 :config {:init nil}}}
 :extends {:chat/extensions
           {:assoc-unique [:live-ui {:tools live-ui-tools
                                     :request-context live-ui-request-context}]}}
 :provides {:live-ui/scene authorized-scene
            :live-ui/install-program! install-program!
            :live-ui/invoke-button! invoke-generated-button!}
 :options {:live-ui/scene {:accepts? ifn?}
           :live-ui/install-program! {:accepts? ifn?}
           :live-ui/invoke-button! {:accepts? ifn?}}
 :children [{:requires #{:chat/extensions}
             :extends {:chat/extensions
                       {:assoc-unique [:live-ui-buttons {:tools dynamic-button-tools}]}}}
            {:requires #{:server/routes :server/helpers}
             :extends {:server/routes {:conj (live-ui-routes)}}}
            {:requires #{:web/extensions}
             :extends {:web/extensions
                       {:assoc-unique [:llm-live-ui
                                       {:id "llm-live-ui"
                                        :order 10
                                        :root (.getCanonicalPath live-ui-assets-dir)
                                        :scripts ["live-ui.js"]
                                        :styles ["live-ui.css"]
                                        :assets ["kyoto.webp"]}]}}}]}
