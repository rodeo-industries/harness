(require '[clojure.string :as str]
         '[cordis :as cordis])
(import '[java.io InputStream]
        '[java.nio.charset StandardCharsets]
        '[java.security MessageDigest]
        '[java.time Duration])

(def ^:private lookup (cordis/current-lookup))
(defn- read-json [text] ((lookup :json/read-untrusted) text))
(defn- write-json [value] ((lookup :json/write) value))
(defn- check-tool-calls! [calls] ((lookup :llm/check-tool-calls!) calls))
(defn- tool-parameters [tool] ((lookup :llm/tool-parameters) tool))
(defn- web-sources [annotations] ((lookup :llm/web-sources) annotations))
(defn- http-op [k] (get (lookup :llm/http) k))

(def ^:private openrouter "https://openrouter.ai/api/v1")

(def ^:private valid-reasoning-efforts #{"none" "minimal" "low" "medium" "high" "xhigh" "max"})
(def ^:private valid-verbosities #{"low" "medium" "high"})
(def ^:private valid-service-tiers #{"auto" "default" "flex" "scale" "priority" "fast"})
(def ^:private valid-cache-retentions #{"in_memory" "24h"})
(def ^:private valid-tool-choice-modes #{"none" "auto" "required"})

(def ^:private http-client-res (cordis/current-resource :llm.openai/http-client))
(def ^:private timeout-sched-res (cordis/current-resource :llm.openai/timeout-scheduler))
(def ^:private close-exec-res (cordis/current-resource :llm.openai/close-executor))

(def ^:private transport
  {:http-client http-client-res
   :timeout-scheduler timeout-sched-res
   :close-executor close-exec-res
   :close-fallback-name "Cordis OpenAI close fallback"
   :read-json read-json
   :write-json write-json})

(defn- default-settings [settings]
  (-> (merge {:llm/base-url openrouter} settings)
      (update :llm/endpoints #(merge-with merge {openrouter {:key-env "OPENROUTER_API_KEY" :image-input? true}
                                                 "https://api.openai.com/v1" {:key-env "OPENAI_API_KEY"
                                                                              :organization-env "OPENAI_ORG_ID"
                                                                              :project-env "OPENAI_PROJECT_ID"
                                                                              :image-input? true}
                                                 "http://llm.internal/v1" {:image-input? true}} %))))

(defn- endpoint [{:keys [entrypoint-value] :as context}]
  (let [{:llm/keys [base-url endpoints context-window]} (default-settings ((entrypoint-value :settings/get) context))
        {:keys [base] :as parsed} ((http-op :parse-base-url) base-url)]
    (merge {:context-window context-window} (get endpoints base) parsed)))

(defn- set-model! [context model]
  ((http-op :set-model!) endpoint context model))

(defn- header-present? [headers target]
  (let [lower (str/lower-case target)]
    (boolean (some #(and (string? %) (= lower (str/lower-case %))) (keys headers)))))

(defn- env-value [env-name]
  (when (and (string? env-name) (not (str/blank? env-name)))
    (not-empty (System/getenv ^String env-name))))

(defn- with-openai-headers [{:keys [organization organization-env project project-env headers] :as ep}]
  (let [org (or (when (and (string? organization) (not (str/blank? organization))) (str/trim organization))
                (env-value organization-env))
        proj (or (when (and (string? project) (not (str/blank? project))) (str/trim project))
                 (env-value project-env))]
    (cond-> ep
      (and org (not (header-present? headers "OpenAI-Organization")))
      (assoc-in [:headers "OpenAI-Organization"] org)

      (and proj (not (header-present? headers "OpenAI-Project")))
      (assoc-in [:headers "OpenAI-Project"] proj))))

(defn- with-response [ep path payload on-success on-rejection]
  ((http-op :with-response) transport ep path payload on-success on-rejection))

(defn- model-data [ep]
  (let [ep (-> ep
               with-openai-headers
               (update :timeout #(or % (Duration/ofMillis (http-op :default-models-timeout-ms)))))]
    (with-response ep "models" nil
      (fn [_ body]
        (let [parsed (read-json ((http-op :read-body-string) body))
              data (when (map? parsed) (:data parsed))]
          (when-not (and (vector? data) (every? #(and (map? %) (string? (:id %))) data))
            (throw (ex-info "Expected a models response containing a data array of model IDs" {})))
          data))
      (fn [failure] (throw failure)))))

(defn- list-models [context]
  (mapv :id (model-data (endpoint context))))

(defn- turn-endpoint [context]
  ((http-op :turn-endpoint) endpoint context))

(defn- image-input? [context]
  (let [{:keys [model image-models] :as ep} (turn-endpoint context)
        model (or (not-empty (:llm/model-override context)) model)]
    (cond
      (some? image-models) (boolean (some #{model} image-models))
      (contains? ep :image-input?) (boolean (:image-input? ep))
      :else false)))

(defn- normalize-enum [value allowed]
  (let [s (cond
            (keyword? value) (name value)
            (string? value) (str/trim value)
            :else nil)
        s (some-> s str/lower-case)]
    (when (and s (contains? allowed s))
      s)))

(defn- sha256-hex [^String s]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes s StandardCharsets/UTF_8))
        sb (StringBuilder. (* 2 (alength digest)))]
    (dotimes [i (alength digest)]
      (let [v (bit-and (aget digest i) 0xff)]
        (when (< v 16) (.append sb \0))
        (.append sb (Integer/toHexString v))))
    (str sb)))

(defn- bound-identifier [^String s ^long max-len]
  (when (and (string? s) (not (str/blank? s)))
    (let [trimmed (str/trim s)]
      (if (<= (count trimmed) max-len)
        trimmed
        (str (subs trimmed 0 (- max-len 17)) "-" (subs (sha256-hex trimmed) 0 16))))))

(defn- context-or-ep [context ep ctx-k ep-k]
  (if (contains? context ctx-k)
    (get context ctx-k)
    (get ep ep-k)))

(defn- assistant-part [choice]
  (let [part (or (:message choice) (:delta choice))]
    (when (or (:function_call part) (#{"function_call" "error"} (:finish_reason choice)))
      (throw (ex-info "The endpoint returned a failed generation or a legacy function call" {})))
    (when (and (some? (:role part)) (not= "assistant" (:role part)))
      (throw (ex-info "Expected an assistant role in the chat completion" {:role (:role part)})))
    (doseq [value [(:content part) (:refusal part)]]
      (when-not (or (nil? value) (string? value))
        (throw (ex-info "Expected text in the assistant message" {}))))
    (when-not (or (nil? (:audio part)) (map? (:audio part)))
      (throw (ex-info "Expected an object for assistant audio" {})))
    part))

(defn- provider-error! [error]
  (let [msg (or (when (string? error) error)
                (when (map? error) (:message error))
                "The endpoint reported an error")
        data (cond-> {}
               (some? error) (assoc :error error)
               (and (map? error) (:code error)) (assoc :code (:code error))
               (and (map? error) (:type error)) (assoc :error-type (:type error))
               (and (map? error) (:param error)) (assoc :param (:param error)))]
    (throw (ex-info msg data))))

(defn- url-annotations [annotations]
  (when (sequential? annotations)
    (into [] (comp (filter #(and (map? %) (= "url_citation" (:type %))))
                   (filter #(string? (get-in % [:url_citation :url])))
                   (map #(update (select-keys % [:type :url_citation]) :url_citation
                                 select-keys [:url :title :start_index :end_index]))
                   (distinct))
          annotations)))

(defn- sanitize-tool-call [call]
  (when (map? call)
    (case (:type call)
      "custom"
      (cond-> (select-keys call [:id :type])
        (map? (:custom call)) (assoc :custom (select-keys (:custom call) [:name :input])))

      "function"
      (cond-> (select-keys call [:id :type])
        (map? (:function call)) (assoc :function (select-keys (:function call) [:name :arguments])))

      call)))

(defn- non-empty-audio? [audio]
  (and (map? audio)
       (or (and (string? (:id audio)) (not (str/blank? (:id audio))))
           (and (string? (:data audio)) (not (str/blank? (:data audio))))
           (and (string? (:transcript audio)) (not (str/blank? (:transcript audio)))))))

(defn- emit-reasoning-text! [reasoning-emit! text]
  (when (and reasoning-emit! (string? text) (seq text))
    (reasoning-emit! text)))

(defn- emit-reasoning-from-part! [reasoning-emit! part]
  (when (and reasoning-emit! (map? part))
    (cond
      (and (string? (:reasoning_content part)) (seq (:reasoning_content part)))
      (reasoning-emit! (:reasoning_content part))

      (and (string? (:reasoning part)) (seq (:reasoning part)))
      (reasoning-emit! (:reasoning part))

      (sequential? (:reasoning_details part))
      (doseq [d (:reasoning_details part)
              :when (map? d)]
        (emit-reasoning-text! reasoning-emit! (or (:text d) (:summary d)))))))

(defn- extract-response-metadata [parsed choice choices]
  (let [meta-map (cond-> {}
                   (string? (:id parsed)) (assoc :id (:id parsed))
                   (integer? (:created parsed)) (assoc :created (:created parsed))
                   (string? (:service_tier parsed)) (assoc :service_tier (:service_tier parsed))
                   (string? (:system_fingerprint parsed)) (assoc :system_fingerprint (:system_fingerprint parsed))
                   (map? (:moderation parsed)) (assoc :moderation (:moderation parsed))
                   (map? (:prompt_cache_options parsed)) (assoc :prompt_cache_options (:prompt_cache_options parsed))
                   (map? (:logprobs choice)) (assoc :logprobs (:logprobs choice))
                   (and (sequential? choices) (> (count choices) 1)) (assoc :choices (vec choices)))]
    (when (seq meta-map) meta-map)))

(defn- completion
  ([message model finish-reason tools?]
   (completion message model finish-reason tools? nil nil))
  ([message model finish-reason tools? usage]
   (completion message model finish-reason tools? usage nil))
  ([message model finish-reason tools? usage response-metadata]
   ((lookup :llm/validate-completion!)
    {:message message :model model :finish-reason finish-reason
     :tools? tools? :usage usage :response-metadata response-metadata
     :check-tool-calls! check-tool-calls!})))

(defn- primary-choice [choices]
  (when (sequential? choices)
    (or (some #(when (and (map? %) (zero? (or (:index %) 0))) %) choices)
        (first choices))))

(defn- whole-completion [body requested emit! tools? reasoning-emit!]
  (let [parsed (read-json ((http-op :read-body-string) body))
        {:keys [model choices error usage]} (when (map? parsed) parsed)
        choice (primary-choice choices)]
    (when error (provider-error! error))
    (let [{:keys [role content refusal tool_calls audio] :as part} (assistant-part choice)
          citations (url-annotations (:annotations part))
          clean-calls (when (seq tool_calls) (mapv sanitize-tool-call tool_calls))
          audio-map (when (non-empty-audio? audio)
                      (select-keys audio [:id :expires_at :data :transcript]))
          resp-meta (extract-response-metadata parsed choice choices)]
      (when-not (and (= "assistant" role)
                     (or (contains? part :content) (string? refusal) (seq clean-calls) audio-map))
        (throw (ex-info "Expected an assistant message in the chat completion" {})))
      (emit-reasoning-from-part! reasoning-emit! part)
      (doseq [text [content refusal] :when (seq text)] (emit! text))
      (when (and (str/blank? content) (seq (:transcript audio-map)))
        (emit! (:transcript audio-map)))
      (completion (cond-> {:role role :content content}
                    (string? refusal) (assoc :refusal refusal)
                    (some? (:reasoning part)) (assoc :reasoning (:reasoning part))
                    (some? (:reasoning_content part)) (assoc :reasoning_content (:reasoning_content part))
                    (seq (:reasoning_details part)) (assoc :reasoning_details (:reasoning_details part))
                    (seq clean-calls) (assoc :tool_calls clean-calls)
                    audio-map (assoc :audio audio-map)
                    (seq citations) (assoc :annotations citations))
                  (or model requested) (:finish_reason choice) tools? usage resp-meta))))

(defn- append-text! [^StringBuilder buffer ^String text emit!]
  (when (seq text)
    (.append buffer text)
    (emit! text)))

(defn- merge-fragment [previous fragment text-keys]
  (if (map? fragment)
    (reduce-kv (fn [result k v]
                 (cond
                   (nil? v) (if (contains? result k) result (assoc result k nil))
                   (and (text-keys k) (string? v))
                   (let [prev (get result k)
                         ^StringBuilder buf (cond
                                              (instance? StringBuilder prev) prev
                                              (string? prev) (StringBuilder. ^String prev)
                                              :else (StringBuilder.))]
                     (assoc result k (.append buf ^String v)))
                   :else (assoc result k v)))
               previous fragment)
    previous))

(defn- finish-fragment [fragment]
  (when (map? fragment)
    (update-vals fragment #(if (instance? StringBuilder %) (str %) %))))

(defn- collect-call [calls {:keys [index function custom id type] :as fragment}]
  (when-not (and (map? fragment) (nat-int? index))
    (throw (ex-info "A streamed tool call needs an index" {})))
  (let [clean-id (when (and (string? id) (not (str/blank? id))) id)
        clean-type (when (and (string? type) (not (str/blank? type))) type)
        base-frag (-> fragment
                      (dissoc :index :function :custom :id :type)
                      (cond-> clean-id (assoc :id clean-id)
                              clean-type (assoc :type clean-type)))]
    (update calls index
            (fn [call]
              (when (and clean-id (:id call) (not= clean-id (:id call)))
                (throw (ex-info "A streamed tool call changed its ID" {})))
              (cond-> (merge-fragment call base-frag #{})
                function (update :function merge-fragment function #{:name :arguments})
                custom (update :custom merge-fragment custom #{:name :input}))))))

(defn- finish-call [call]
  (let [call (cond-> call
               (:function call) (update :function finish-fragment)
               (:custom call) (update :custom finish-fragment))
        inferred-type (or (:type call)
                          (cond
                            (:custom call) "custom"
                            (:function call) "function"
                            :else nil))]
    (cond-> call
      inferred-type (assoc :type inferred-type))))

(defn- collect-detail [[details id->idx] {:keys [index id] :as fragment}]
  (if (map? fragment)
    (let [i (or (when (nat-int? index) index)
                (when id (get id->idx id))
                (inc (or (ffirst (rseq details)) -1)))
          prev (get details i)
          prev-id (:id prev)
          replaced? (and prev-id id (not= prev-id id))
          next-entry (merge-fragment (when-not replaced? prev) fragment #{:text :summary :data})
          next-details (assoc details i next-entry)
          next-id->idx (cond-> id->idx
                         (and replaced? (= i (get id->idx prev-id))) (dissoc prev-id)
                         id (assoc id i))]
      [next-details next-id->idx])
    [details id->idx]))

(defn- merge-logprobs [acc lp]
  (if (map? lp)
    (cond-> (or acc {})
      (sequential? (:content lp)) (update :content (fnil into []) (:content lp))
      (sequential? (:refusal lp)) (update :refusal (fnil into []) (:refusal lp)))
    acc))

(defn- merge-stream-metadata [acc item choice]
  (cond-> acc
    (string? (:id item)) (assoc :id (:id item))
    (integer? (:created item)) (assoc :created (:created item))
    (string? (:service_tier item)) (assoc :service_tier (:service_tier item))
    (string? (:system_fingerprint item)) (assoc :system_fingerprint (:system_fingerprint item))
    (map? (:moderation item)) (assoc :moderation (:moderation item))
    (map? (:prompt_cache_options item)) (assoc :prompt_cache_options (:prompt_cache_options item))
    (map? (:logprobs choice)) (update :logprobs merge-logprobs (:logprobs choice))))

(defn- stream-event [emit! preparing! reasoning-emit! state event data]
  (let [trimmed (str/trim data)]
    (cond
      (empty? trimmed)
      (if (= event "error") (provider-error! nil) state)

      (= "[DONE]" trimmed)
      (reduced (assoc state :done? true))

      :else
      (let [item (read-json data)
            _ (when-not (map? item)
                (throw (ex-info "Expected a JSON object in the SSE stream" {})))
            {:keys [model choices error usage]} item
            choice (when (sequential? choices)
                     (some #(when (and (map? %) (zero? (or (:index %) 0))) %) choices))]
        (when (or error (= event "error")) (provider-error! (or error item)))
        (when choice
          (let [{:keys [content refusal audio] :as part} (assistant-part choice)]
            (emit-reasoning-from-part! reasoning-emit! part)
            (append-text! (:content state) content emit!)
            (append-text! (:refusal state) refusal emit!)
            (when (and (str/blank? content) (map? audio) (seq (:transcript audio)))
              (emit! (:transcript audio)))))
        (let [delta (when (map? (:delta choice)) (:delta choice))
              calls (reduce collect-call (:calls state) (:tool_calls delta))]
          (when (and preparing! (empty? (:calls state)) (seq calls)) (preparing!))
          (cond-> (-> state
                      (assoc :calls calls)
                      (update :meta merge-stream-metadata item choice))
            model (assoc :model model)
            (map? usage) (assoc :usage usage)
            choice (assoc :seen? true)
            (and (sequential? (:annotations delta)) (seq (:annotations delta)))
            (update :annotations into (:annotations delta))
            (map? (:audio delta))
            (update :audio merge-fragment (:audio delta) #{:data :transcript})
            choice (update :details #(reduce collect-detail % (:reasoning_details delta)))
            choice (update :reasoning merge-fragment
                           (select-keys delta [:reasoning :reasoning_content]) #{:reasoning :reasoning_content})
            (:finish_reason choice) (assoc :finish-reason (:finish_reason choice))))))))

(defn- streamed-completion [^InputStream body requested emit! tools? preparing! reasoning-emit!]
  (let [{:keys [seen? done? finish-reason model content refusal calls details reasoning annotations audio usage meta]}
        ((http-op :reduce-sse-events) body (partial stream-event emit! (when tools? preparing!) reasoning-emit!)
         {:model requested :content (StringBuilder.) :refusal (StringBuilder.)
          :calls (sorted-map) :details [(sorted-map) {}] :annotations [] :meta {}})
        detail-map (first details)
        citations (url-annotations annotations)
        text (str content)
        refused (not-empty (str refusal))
        audio-map (let [a (finish-fragment audio)]
                    (when (non-empty-audio? a)
                      (select-keys a [:id :expires_at :data :transcript])))
        resp-meta (when (seq meta) meta)]
    (when-not (and seen? (or done? finish-reason))
      (throw (ex-info "The stream ended before the reply was complete" {})))
    (when-not (= (keys calls) (seq (range (count calls))))
      (throw (ex-info "The stream is missing a tool call" {})))
    (completion (cond-> (assoc (or (finish-fragment reasoning) {}) :role "assistant"
                               :content (if (or refused (seq calls) audio-map) (not-empty text) text))
                  refused (assoc :refusal refused)
                  audio-map (assoc :audio audio-map)
                  (seq citations) (assoc :annotations citations)
                  (seq calls) (assoc :tool_calls (mapv finish-call (vals calls)))
                  (seq detail-map) (assoc :reasoning_details (mapv finish-fragment (vals detail-map))))
                model finish-reason tools? usage resp-meta)))

(defn- streaming-rejected? [failure]
  (let [{:keys [status error]} (ex-data failure)
        detail (if (string? error) error (:message error))]
    (and (#{400 422 501} status)
         (or (and (= "stream" (:param error))
                  (#{"unsupported_parameter" "unsupported_value" "not_supported"} (:code error)))
             (and (string? detail)
                  (re-find #"(?i)\b(?:stream(?:ing)?['\"]?\s+(?:is\s+)?(?:not supported|unsupported|not implemented)|(?:does not support|unsupported|not support(?:ed)?)\s+['\"]?stream(?:ing)?)\b" detail))))))

(defn- affordable-output-limit [failure]
  ;; OpenRouter can reject the model's default output allowance before
  ;; generation. Only retry when it explicitly quotes a usable smaller limit.
  (let [{:keys [status error]} (ex-data failure)
        message (if (string? error) error (:message error))]
    (when (and (= status 402) (string? message))
      (when-let [[_ requested affordable]
                 (re-find #"(?i)you requested up to (\d+) tokens, but can only afford (\d+)\b" message)]
        (let [limit (parse-long affordable)
              original (parse-long requested)]
          (when (and limit original (< 0 limit original))
            limit))))))

(defn- read-completion [response body model emit! tools? preparing! reasoning-emit!]
  (if (= "text/event-stream" ((http-op :media-type) response))
    (streamed-completion body model emit! tools? preparing! reasoning-emit!)
    (whole-completion body model emit! tools? reasoning-emit!)))

(defn- definitions [catalog]
  (mapv (fn [[name {:keys [type description strict format] :as tool}]]
          (if (= "custom" type)
            {:type "custom"
             :custom (cond-> {:name name}
                       (and (string? description) (not (str/blank? description)))
                       (assoc :description description)
                       (map? format)
                       (assoc :format format))}
            {:type "function"
             :function (cond-> {:name name :parameters (tool-parameters tool)}
                         (and (string? description) (not (str/blank? description)))
                         (assoc :description description)
                         (boolean? strict)
                         (assoc :strict strict))}))
        catalog))

(defn- normalize-tool-choice [tool-choice]
  (cond
    (or (string? tool-choice) (keyword? tool-choice))
    (normalize-enum tool-choice valid-tool-choice-modes)

    (map? tool-choice)
    (let [t (let [raw (:type tool-choice)]
              (cond (keyword? raw) (name raw) (string? raw) raw :else nil))]
      (when (#{"function" "custom" "allowed_tools"} t)
        (assoc tool-choice :type t)))

    :else nil))

(defn- content-text [content]
  (cond
    (string? content) content
    (sequential? content) (str/join "\n" (keep #(when (and (map? %) (string? (:text %))) (:text %)) content))
    :else ""))

(defn- project-web-sources [{:keys [annotations content] :as message}]
  ;; Some endpoints reject response-only annotations in input messages. Keep
  ;; the links available to the next model without replaying page excerpts.
  (let [existing (content-text content)
        urls (remove #(str/includes? existing %) (map :url (web-sources annotations)))
        suffix (when (seq urls) (str "\n\nWeb sources\n" (str/join "\n" urls)))]
    (cond-> (dissoc message :annotations)
      (and suffix (vector? content)) (update :content conj {:type "text" :text (str/triml suffix)})
      (and suffix (not (vector? content))) (update :content str suffix))))

(defn- project-images [messages capable?]
  (into []
    (mapcat
      (fn [batch]
        (let [images (when (and capable? (= "tool" (:role (first batch))))
                       (mapcat (fn [{:keys [image-url tool_call_id]}]
                                 (when image-url
                                   [{:type "text" :text (str "Image returned by tool call " tool_call_id)}
                                    {:type "image_url" :image_url {:url image-url}}]))
                               batch))]
          (cond-> (mapv (fn [{:keys [image-url] :as message}]
                          (cond-> (dissoc message :image-url)
                            image-url (update :content
                                              #(write-json (assoc (read-json %) :message
                                                                  (if capable? "Image supplied below."
                                                                      "Image unavailable to this model."))))))
                        batch)
            (seq images) (conj {:role "user" :content (vec images)})))))
    (partition-by #(= "tool" (:role %)) messages)))

(defn- openrouter-endpoint? [root]
  (boolean
    (and (string? root)
         (or (re-matches #"https://(?i:openrouter\.ai)(?::443)?/api/v1" root)
             (re-matches #"https?://(?i:llm\.internal)(?::\d+)?/v1" root)))))

(defn- openai-endpoint? [root]
  (boolean (and (string? root)
                (re-matches #"https://(?i:api\.openai\.com)(?::443)?/v1" root))))

(defn- anthropic-model? [model]
  (boolean (and (string? model)
                (re-find #"(?i)(?:^|/)claude(?:[-._]|$)" model))))

(defn- cache-session-key [context]
  (bound-identifier
    (or (when-let [k (:llm/prompt-cache-key context)]
          (when (and (string? k) (not (str/blank? k)))
            (str/trim k)))
        (when-let [tid (:chat/thread-id context)]
          (str "cordis-thread-" tid)))
    64))

(defn- attach-breakpoint-to-content [content bp-key bp-val]
  (cond
    (and (string? content) (not (str/blank? content)))
    [{:type "text" :text content bp-key bp-val}]

    (and (vector? content) (seq content))
    (let [idx (loop [i (dec (count content))]
                (when (>= i 0)
                  (if (map? (nth content i)) i (recur (dec i)))))]
      (if idx
        (update content idx #(if (contains? % bp-key) % (assoc % bp-key bp-val)))
        content))

    :else content))

(defn- with-instruction-cache-breakpoint [messages bp-key bp-val]
  ;; Pin the leading static system/developer prompt as an explicit cache breakpoint so
  ;; cross-thread tool+instruction prefixes stay cached independently of conversation tail.
  (if (and (seq messages)
           (#{"system" "developer"} (:role (first messages))))
    (let [first-msg (first messages)
          updated (attach-breakpoint-to-content (:content first-msg) bp-key bp-val)]
      (if (= updated (:content first-msg))
        messages
        (assoc (vec messages) 0 (assoc first-msg :content updated))))
    messages))

(defn- project-outcome [message]
  (if (and (= "tool" (:role message)) (string? (:content message)))
    (let [result (try (read-json (:content message)) (catch Exception _ nil))]
      (if (map? result)
        (let [category ((lookup :llm/tool-category) (:status result))]
          (assoc message :content (write-json (assoc result :outcome_category category))))
        message))
    message))

(defn- normalize-message [m openai? developer-role?]
  (let [m (-> (project-outcome m)
              (cond-> (:provider_state m) (dissoc :provider_state)
                      (:annotations m) project-web-sources
                      (and developer-role? (= "system" (:role m))) (assoc :role "developer")))]
    (if (= "assistant" (:role m))
      (let [audio (:audio m)
            audio-id (when (map? audio) (:id audio))
            calls (:tool_calls m)]
        (cond-> m
          (and (contains? m :tool_calls) (empty? calls)) (dissoc :tool_calls)
          (seq calls) (assoc :tool_calls (mapv sanitize-tool-call calls))
          (and (contains? m :audio) (string? audio-id) (not (str/blank? audio-id)))
          (assoc :audio {:id audio-id})
          (and (contains? m :audio) (not (and (string? audio-id) (not (str/blank? audio-id)))))
          (dissoc :audio)
          openai? (dissoc :reasoning :reasoning_content :reasoning_details)))
      m)))

(defn- param-rejected? [failure param-re]
  (let [{:keys [status error]} (ex-data failure)
        param (when (map? error) (:param error))
        detail (if (string? error) error (:message error))]
    (and (#{400 422} status)
         (if (and (string? param) (not (str/blank? param)))
           (boolean (re-find param-re param))
           (and (string? detail) (boolean (re-find param-re detail)))))))

(defn- normalize-stop [v]
  (cond
    (and (string? v) (seq v)) v
    (and (sequential? v) (seq v) (every? string? v)) (vec (take 4 v))
    :else nil))

(defn- prepare-request [context messages options]
  (let [{:keys [model stream? tools? root prompt-caching? include-usage? legacy-max-tokens?] :as ep}
        (-> (turn-endpoint context)
            (assoc :with-cancel (:chat/with-cancel context))
            with-openai-headers)
        model (or (not-empty (:llm/model-override context)) model)
        openrouter? (openrouter-endpoint? root)
        openai? (openai-endpoint? root)
        strict-openai? (if (contains? ep :strict-openai?) (boolean (:strict-openai? ep)) openai?)
        developer-role? (true? (context-or-ep context ep :llm/developer-role? :developer-role?))

        local-tools (when-not (false? tools?) (definitions (force (:chat/tools context))))
        tools (when-not (false? tools?) (into (vec local-tools) (force (:llm/server-tools context))))
        messages (mapv #(normalize-message % strict-openai? developer-role?) messages)
        messages (if (some :image-url messages)
                   (project-images messages (force (get context :chat/image-input? (delay (image-input? context)))))
                   messages)
        _ (when-not (seq messages)
            (throw (ex-info "Expected at least one message" {:reason :empty-messages})))

        session-key (cache-session-key context)
        allow-cache-hints? (and (not (false? prompt-caching?))
                                (or (true? prompt-caching?) openrouter? openai? strict-openai?))
        ;; Anthropic/OpenRouter cache_control is NOT part of OpenAI's official API schema.
        want-explicit-cc? (and (not strict-openai?)
                               (not (false? prompt-caching?))
                               (or (true? prompt-caching?)
                                   (and openrouter? (anthropic-model? model))))
        want-sticky-key? (and allow-cache-hints? (some? session-key))
        prompt-cache-options (context-or-ep context ep :llm/prompt-cache-options :prompt-cache-options)
        prompt-cache-retention (normalize-enum
                                 (context-or-ep context ep :llm/prompt-cache-retention :prompt-cache-retention)
                                 valid-cache-retentions)
        prompt-cache-breakpoint (or (context-or-ep context ep :llm/prompt-cache-breakpoint :prompt-cache-breakpoint)
                                    (when (and (map? prompt-cache-options)
                                               (= "explicit" (:mode prompt-cache-options)))
                                      {:mode "explicit"}))
        want-stream-usage? (and (not (false? include-usage?))
                                (or (true? include-usage?)
                                    (and (some? session-key) (or openrouter? openai? strict-openai?))))
        include-obfuscation? (context-or-ep context ep :llm/include-obfuscation? :include-obfuscation?)

        {:keys [max-tokens json-only? no-cache-hints? no-stream-options?
                use-legacy-max-tokens? no-temperature? no-reasoning-effort?
                no-top-p? no-frequency-penalty? no-presence-penalty? no-stop?
                no-verbosity? no-service-tier? no-parallel-tool-calls?]} options

        effective-max-tokens (or max-tokens
                                 (:llm/max-completion-tokens context)
                                 (:llm/max-output-tokens context)
                                 (:max-completion-tokens ep)
                                 (:max-tokens ep))
        use-legacy-max? (or (true? use-legacy-max-tokens?) (true? legacy-max-tokens?))
        stream-opt (if (contains? context :llm/stream?)
                     (boolean (:llm/stream? context))
                     (not (false? stream?)))
        stream? (and stream-opt (not json-only?))
        zdr-required? (true? (:llm/zdr-required? context))

        temperature (when-not no-temperature?
                      (context-or-ep context ep :llm/temperature :temperature))
        top-p (when-not no-top-p?
                (context-or-ep context ep :llm/top-p :top-p))
        frequency-penalty (when-not no-frequency-penalty?
                            (context-or-ep context ep :llm/frequency-penalty :frequency-penalty))
        presence-penalty (when-not no-presence-penalty?
                           (context-or-ep context ep :llm/presence-penalty :presence-penalty))
        stop (when-not no-stop?
               (normalize-stop (context-or-ep context ep :llm/stop :stop)))
        reasoning-effort (when-not no-reasoning-effort?
                           (normalize-enum
                             (or (context-or-ep context ep :llm/reasoning-effort :reasoning-effort)
                                 (context-or-ep context ep :llm/reasoning :reasoning))
                             valid-reasoning-efforts))
        verbosity (when-not no-verbosity?
                    (normalize-enum (context-or-ep context ep :llm/verbosity :verbosity)
                                    valid-verbosities))
        service-tier (when-not no-service-tier?
                       (normalize-enum (context-or-ep context ep :llm/service-tier :service-tier)
                                       valid-service-tiers))
        parallel-tool-calls (when (and (seq tools) (not no-parallel-tool-calls?))
                              (context-or-ep context ep :llm/parallel-tool-calls :parallel-tool-calls))
        tool-choice (when (seq tools)
                      (normalize-tool-choice (context-or-ep context ep :llm/tool-choice :tool-choice)))
        logit-bias (context-or-ep context ep :llm/logit-bias :logit-bias)
        logprobs (context-or-ep context ep :llm/logprobs :logprobs)
        top-logprobs (when (true? logprobs)
                       (context-or-ep context ep :llm/top-logprobs :top-logprobs))
        n-choices (context-or-ep context ep :llm/n :n)
        seed (context-or-ep context ep :llm/seed :seed)
        store (context-or-ep context ep :llm/store :store)
        metadata (context-or-ep context ep :llm/metadata :metadata)
        safety-identifier (bound-identifier
                            (context-or-ep context ep :llm/safety-identifier :safety-identifier)
                            128)
        user-id (context-or-ep context ep :llm/user :user)
        response-format (context-or-ep context ep :llm/response-format :response-format)
        web-search-options (context-or-ep context ep :llm/web-search-options :web-search-options)
        modalities (context-or-ep context ep :llm/modalities :modalities)
        audio (context-or-ep context ep :llm/audio :audio)
        prediction (context-or-ep context ep :llm/prediction :prediction)
        moderation (context-or-ep context ep :llm/moderation :moderation)

        use-cc? (and want-explicit-cc? (not no-cache-hints?))
        use-sticky? (and want-sticky-key? (not no-cache-hints?))
        use-pc-options? (and (map? prompt-cache-options) (seq prompt-cache-options) (not no-cache-hints?))
        use-pc-retention? (and (some? prompt-cache-retention) (not no-cache-hints?))
        use-oai-bp? (and (map? prompt-cache-breakpoint) (not use-cc?) (not no-cache-hints?))
        stream-options (when (and stream? (not no-stream-options?))
                         (cond-> {}
                           want-stream-usage? (assoc :include_usage true)
                           (boolean? include-obfuscation?) (assoc :include_obfuscation include-obfuscation?)))
        use-stream-options? (boolean (seq stream-options))

        req-messages (cond
                       use-cc? (with-instruction-cache-breakpoint messages :cache_control {:type "ephemeral"})
                       use-oai-bp? (with-instruction-cache-breakpoint messages :prompt_cache_breakpoint prompt-cache-breakpoint)
                       :else messages)
        req-ep (cond-> ep
                 (some? (:llm/timeout context))
                 (assoc :timeout (:llm/timeout context))

                 (some? (:llm/idle-timeout context))
                 (assoc :idle-timeout (:llm/idle-timeout context))

                 (some? (:llm/read-timeout context))
                 (assoc :read-timeout (:llm/read-timeout context))

                 (and use-sticky? openrouter? (not (header-present? (:headers ep) "X-Session-Id")))
                 (assoc-in [:headers "X-Session-Id"] session-key)

                 zdr-required?
                 (assoc-in [:headers "X-Cordis-Zdr"] "1"))
        payload (cond-> {:model model :messages req-messages}
                  stream? (assoc :stream true)
                  use-stream-options? (assoc :stream_options stream-options)
                  (seq tools) (assoc :tools tools)
                  tool-choice (assoc :tool_choice tool-choice)
                  (boolean? parallel-tool-calls) (assoc :parallel_tool_calls parallel-tool-calls)
                  use-sticky? (assoc :prompt_cache_key session-key)
                  use-pc-options? (assoc :prompt_cache_options prompt-cache-options)
                  use-pc-retention? (assoc :prompt_cache_retention prompt-cache-retention)
                  use-cc? (assoc :cache_control {:type "ephemeral"})
                  (number? temperature) (assoc :temperature temperature)
                  (number? top-p) (assoc :top_p top-p)
                  (number? frequency-penalty) (assoc :frequency_penalty frequency-penalty)
                  (number? presence-penalty) (assoc :presence_penalty presence-penalty)
                  stop (assoc :stop stop)
                  reasoning-effort (assoc :reasoning_effort reasoning-effort)
                  verbosity (assoc :verbosity verbosity)
                  service-tier (assoc :service_tier service-tier)
                  (and (map? logit-bias) (seq logit-bias)) (assoc :logit_bias logit-bias)
                  (boolean? logprobs) (assoc :logprobs logprobs)
                  (nat-int? top-logprobs) (assoc :top_logprobs top-logprobs)
                  (pos-int? n-choices) (assoc :n n-choices)
                  (integer? seed) (assoc :seed seed)
                  (boolean? store) (assoc :store store)
                  (and (map? metadata) (seq metadata)) (assoc :metadata metadata)
                  safety-identifier (assoc :safety_identifier safety-identifier)
                  (and (string? user-id) (not (str/blank? user-id))) (assoc :user user-id)
                  (map? response-format) (assoc :response_format response-format)
                  (map? web-search-options) (assoc :web_search_options web-search-options)
                  (and (sequential? modalities) (seq modalities)) (assoc :modalities (vec modalities))
                  (map? audio) (assoc :audio audio)
                  (map? prediction) (assoc :prediction prediction)
                  (some? moderation) (assoc :moderation moderation)
                  zdr-required? (assoc :provider {:data_collection "deny" :zdr true})
                  (and (pos-int? effective-max-tokens) (not use-legacy-max?))
                  (assoc :max_completion_tokens effective-max-tokens)
                  (and (pos-int? effective-max-tokens) use-legacy-max?)
                  (assoc :max_tokens effective-max-tokens))]
    {:ep req-ep
     :payload payload
     :model model
     :local-tools? (boolean (seq local-tools))
     :stream? stream?
     :stream-options? use-stream-options?
     :cache? (or use-cc? use-sticky? use-pc-options? use-pc-retention? use-oai-bp?)
     :max-completion-tokens? (contains? payload :max_completion_tokens)
     :temperature? (contains? payload :temperature)
     :reasoning-effort? (contains? payload :reasoning_effort)
     :top-p? (contains? payload :top_p)
     :frequency-penalty? (contains? payload :frequency_penalty)
     :presence-penalty? (contains? payload :presence_penalty)
     :stop? (contains? payload :stop)
     :verbosity? (contains? payload :verbosity)
     :service-tier? (contains? payload :service_tier)
     :parallel-tool-calls? (contains? payload :parallel_tool_calls)}))

(defn- request-size [context messages]
  (let [{:keys [ep payload]} (prepare-request context messages (some-> context :llm/turn-request-options deref))]
    ((lookup :llm/measure-request) context ep payload (write-json payload) {})))

(defn- complete! [context messages emit!]
  (let [request-options (or (:llm/turn-request-options context) (atom {}))
        context (assoc context :llm/transient-retries (volatile! 0))
        reasoning-emit! (:chat/reasoning-delta! context)]
    ;; Explicit parameter rejections can only drop optional parameters, switch to legacy max_tokens, or reduce the cap.
    (loop [adjusted? false attempts 0]
      (let [{:keys [ep payload model local-tools? stream? stream-options? cache?
                    max-completion-tokens? temperature? reasoning-effort?
                    top-p? frequency-penalty? presence-penalty? stop?
                    verbosity? service-tier? parallel-tool-calls?]}
            (prepare-request context messages @request-options)
            _ (when (str/blank? model)
                (throw (ex-info "Choose a model before sending a message" {:reason :model-required})))
            result
            ((lookup :llm/dispatch!) context ep payload (write-json payload) {}
             (fn [endpoint]
               (with-response endpoint "chat/completions" payload
                 (fn [response body]
                   (read-completion response body model emit! local-tools?
                                    (:chat/tool-preparing! context) reasoning-emit!))
                 (fn [failure]
                   (if (>= attempts 6)
                     (throw failure)
                     (let [affordable (when-not adjusted? (affordable-output-limit failure))]
                       (cond
                         affordable
                         (do (swap! request-options assoc :max-tokens affordable)
                             ::retry-budget)

                         (and max-completion-tokens?
                              (param-rejected? failure #"(?i)\bmax_completion_tokens\b"))
                         (do (swap! request-options assoc :use-legacy-max-tokens? true)
                             ::retry-options)

                         (and temperature?
                              (param-rejected? failure #"(?i)\btemperature\b"))
                         (do (swap! request-options assoc :no-temperature? true)
                             ::retry-options)

                         (and reasoning-effort?
                              (param-rejected? failure #"(?i)\breasoning_effort\b"))
                         (do (swap! request-options assoc :no-reasoning-effort? true)
                             ::retry-options)

                         (and top-p?
                              (param-rejected? failure #"(?i)\btop_p\b"))
                         (do (swap! request-options assoc :no-top-p? true)
                             ::retry-options)

                         (and frequency-penalty?
                              (param-rejected? failure #"(?i)\bfrequency_penalty\b"))
                         (do (swap! request-options assoc :no-frequency-penalty? true)
                             ::retry-options)

                         (and presence-penalty?
                              (param-rejected? failure #"(?i)\bpresence_penalty\b"))
                         (do (swap! request-options assoc :no-presence-penalty? true)
                             ::retry-options)

                         (and stop?
                              (param-rejected? failure #"(?i)\bstop\b"))
                         (do (swap! request-options assoc :no-stop? true)
                             ::retry-options)

                         (and verbosity?
                              (param-rejected? failure #"(?i)\bverbosity\b"))
                         (do (swap! request-options assoc :no-verbosity? true)
                             ::retry-options)

                         (and service-tier?
                              (param-rejected? failure #"(?i)\bservice_tier\b"))
                         (do (swap! request-options assoc :no-service-tier? true)
                             ::retry-options)

                         (and parallel-tool-calls?
                              (param-rejected? failure #"(?i)\bparallel_tool_calls\b"))
                         (do (swap! request-options assoc :no-parallel-tool-calls? true)
                             ::retry-options)

                         (and stream-options?
                              (param-rejected? failure #"(?i)\b(?:stream_options|include_usage|include_obfuscation)\b"))
                         (do (swap! request-options assoc :no-stream-options? true)
                             ::retry-options)

                         (and cache?
                              (param-rejected? failure #"(?i)\b(?:cache_control|prompt_cache_key|prompt_cache_options|prompt_cache_retention|prompt_cache_breakpoint)\b"))
                         (do (swap! request-options assoc :no-cache-hints? true)
                             ::retry-options)

                         (and stream? (streaming-rejected? failure))
                         (do (swap! request-options assoc :json-only? true)
                             ::retry-json)

                         :else (throw failure))))))))]
        (case result
          (::retry-json ::retry-options) (recur adjusted? (inc attempts))
          ::retry-budget (recur true (inc attempts))
          result)))))

{:requires #{:llm/http :llm/validate-completion! :llm/tool-category :llm/measure-request :llm/dispatch!
             :settings/get :json/read-untrusted :json/write :llm/check-tool-calls! :llm/tool-parameters :llm/web-sources}
 :resources {:llm.openai/http-client {:adapter :http-client
                                      :config {:connect-timeout-ms 20000}}
             :llm.openai/timeout-scheduler {:adapter :scheduler
                                            :config {:threads 2 :name-prefix "Cordis OpenAI response timeout"}}
             :llm.openai/close-executor {:adapter :executor
                                         :config {:cached? true :name-prefix "Cordis OpenAI close"}}}
 :target :llm/provider
 :transform (constantly
              {:models list-models
               :model (comp :model endpoint)
               :prepare-turn (fn [context]
                               (let [ep (delay (endpoint context))]
                                 (assoc context :llm/turn-endpoint ep
                                                :llm/tools? (delay (:tools? @ep))
                                                :llm/turn-request-options (atom {}))))
               :image-input? image-input?
               :set-model! set-model!
               :request-size request-size
               :complete! complete!})}
