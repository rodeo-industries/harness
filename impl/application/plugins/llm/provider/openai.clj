(require '[clojure.string :as str]
         '[cordis :as cordis])
(import '[java.io InputStream]
        '[java.time Duration])

(def ^:private lookup (cordis/current-lookup))
(defn- read-json [text] ((lookup :json/read-untrusted) text))
(defn- write-json [value] ((lookup :json/write) value))
(defn- check-tool-calls! [calls] ((lookup :llm/check-tool-calls!) calls))
(defn- tool-parameters [tool] ((lookup :llm/tool-parameters) tool))
(defn- web-sources [annotations] ((lookup :llm/web-sources) annotations))
(defn- http-op [k] (get (lookup :llm/http) k))

(def ^:private openrouter "https://openrouter.ai/api/v1")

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
                                                 "https://api.openai.com/v1" {:key-env "OPENAI_API_KEY" :image-input? true}
                                                 "http://llm.internal/v1" {:image-input? true}} %))))

(defn- endpoint [{:keys [entrypoint-value] :as context}]
  (let [{:llm/keys [base-url endpoints context-window]} (default-settings ((entrypoint-value :settings/get) context))
        {:keys [base] :as parsed} ((http-op :parse-base-url) base-url)]
    (merge {:context-window context-window} (get endpoints base) parsed)))

(defn- set-model! [context model]
  ((http-op :set-model!) endpoint context model))

(defn- with-response [ep path payload on-success on-rejection]
  ((http-op :with-response) transport ep path payload on-success on-rejection))

(defn- model-data [ep]
  (let [ep (update ep :timeout #(or % (Duration/ofMillis (http-op :default-models-timeout-ms))))]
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

(defn- assistant-part [choice]
  (let [part (or (:message choice) (:delta choice))]
    (when (or (:function_call part) (#{"function_call" "error"} (:finish_reason choice)))
      (throw (ex-info "The endpoint returned a failed generation or a legacy function call" {})))
    (doseq [value [(:content part) (:refusal part)]]
      (when-not (or (nil? value) (string? value))
        (throw (ex-info "Expected text in the assistant message" {}))))
    part))

(defn- provider-error! [error]
  (throw (ex-info (or (when (string? error) error) (:message error) "The endpoint reported an error") {})))

(defn- url-annotations [annotations]
  (into [] (comp (filter #(= "url_citation" (:type %)))
                 (filter #(string? (get-in % [:url_citation :url])))
                 (map #(update (select-keys % [:type :url_citation]) :url_citation
                               select-keys [:url :title :start_index :end_index]))
                 (distinct))
        annotations))

(defn- completion
  ([message model finish-reason tools?]
   (completion message model finish-reason tools? nil))
  ([message model finish-reason tools? usage]
   ((lookup :llm/validate-completion!)
    {:message message :model model :finish-reason finish-reason
     :tools? tools? :usage usage :check-tool-calls! check-tool-calls!})))

(defn- whole-completion [body requested emit! tools?]
  (let [parsed (read-json ((http-op :read-body-string) body))
        {:keys [model choices error usage]} (when (map? parsed) parsed)
        choice (when (sequential? choices) (first choices))]
    (when error (provider-error! error))
    (let [{:keys [role content refusal tool_calls] :as part} (assistant-part choice)
          citations (url-annotations (:annotations part))]
      (when-not (and (= "assistant" role) (or (contains? part :content) (string? refusal) (seq tool_calls)))
        (throw (ex-info "Expected an assistant message in the chat completion" {})))
      (doseq [text [content refusal] :when (seq text)] (emit! text))
      (completion (cond-> (select-keys part [:role :content :refusal :reasoning_details :reasoning_content :reasoning])
                    (seq tool_calls) (assoc :tool_calls tool_calls)
                    (seq citations) (assoc :annotations citations))
                  (or model requested) (:finish_reason choice) tools? usage))))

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
  (update-vals fragment #(if (instance? StringBuilder %) (str %) %)))

(defn- collect-call [calls {:keys [index function id] :as fragment}]
  (when-not (and (map? fragment) (nat-int? index))
    (throw (ex-info "A streamed tool call needs an index" {})))
  (update calls index
          (fn [call]
            (when (and id (:id call) (not= id (:id call)))
              (throw (ex-info "A streamed tool call changed its ID" {})))
            (cond-> (merge-fragment call (dissoc fragment :index :function) #{})
              function (update :function merge-fragment function #{:name :arguments})))))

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

(defn- stream-event [emit! preparing! state event data]
  (let [trimmed (str/trim data)]
    (cond
      (empty? trimmed)
      (if (= event "error") (provider-error! nil) state)

      (= "[DONE]" trimmed)
      (reduced (assoc state :done? true))

      :else
      (let [item (read-json data)
            {:keys [model choices error usage]} (when (map? item) item)
            choice (when (sequential? choices)
                     (some #(when (and (map? %) (zero? (or (:index %) 0))) %) choices))]
        (when (or error (= event "error")) (provider-error! (or error item)))
        (when choice
          (let [{:keys [content refusal]} (assistant-part choice)]
            (append-text! (:content state) content emit!)
            (append-text! (:refusal state) refusal emit!)))
        (let [delta (when (map? (:delta choice)) (:delta choice))
              calls (reduce collect-call (:calls state) (:tool_calls delta))]
          (when (and preparing! (empty? (:calls state)) (seq calls)) (preparing!))
          (cond-> (assoc state :calls calls)
            model (assoc :model model)
            (map? usage) (assoc :usage usage)
            choice (assoc :seen? true)
            (seq (:annotations delta)) (update :annotations into (:annotations delta))
            choice (update :details #(reduce collect-detail % (:reasoning_details delta)))
            choice (update :reasoning merge-fragment
                           (select-keys delta [:reasoning :reasoning_content]) #{:reasoning :reasoning_content})
            (:finish_reason choice) (assoc :finish-reason (:finish_reason choice))))))))

(defn- streamed-completion [^InputStream body requested emit! tools? preparing!]
  (let [{:keys [seen? done? finish-reason model content refusal calls details reasoning annotations usage]}
        ((http-op :reduce-sse-events) body (partial stream-event emit! (when tools? preparing!))
         {:model requested :content (StringBuilder.) :refusal (StringBuilder.)
          :calls (sorted-map) :details [(sorted-map) {}] :annotations []})
        detail-map (first details)
        citations (url-annotations annotations)
        text (str content)
        refused (not-empty (str refusal))]
    (when-not (and seen? (or done? finish-reason))
      (throw (ex-info "The stream ended before the reply was complete" {})))
    (when-not (= (keys calls) (seq (range (count calls))))
      (throw (ex-info "The stream is missing a tool call" {})))
    (completion (cond-> (assoc (finish-fragment reasoning) :role "assistant"
                               :content (if (or refused (seq calls)) (not-empty text) text))
                  refused (assoc :refusal refused)
                  (seq citations) (assoc :annotations citations)
                  (seq calls) (assoc :tool_calls (mapv #(update % :function finish-fragment) (vals calls)))
                  (seq detail-map) (assoc :reasoning_details (mapv finish-fragment (vals detail-map))))
                model finish-reason tools? usage)))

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

(defn- read-completion [response body model emit! tools? preparing!]
  (if (= "text/event-stream" ((http-op :media-type) response))
    (streamed-completion body model emit! tools? preparing!)
    (whole-completion body model emit! tools?)))

(defn- definitions [catalog]
  (mapv (fn [[name {:keys [description] :as tool}]]
          {:type "function"
           :function {:name name :description description :parameters (tool-parameters tool)}})
        catalog))

(defn- project-web-sources [{:keys [annotations content] :as message}]
  ;; Some endpoints reject response-only annotations in input messages. Keep
  ;; the links available to the next model without replaying page excerpts.
  (let [urls (remove #(str/includes? (or content "") %) (map :url (web-sources annotations)))]
    (cond-> (dissoc message :annotations)
      (seq urls) (update :content str "\n\nWeb sources\n" (str/join "\n" urls)))))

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
  (or (when-let [k (:llm/prompt-cache-key context)]
        (when (and (string? k) (not (str/blank? k)))
          (str/trim k)))
      (when-let [tid (:chat/thread-id context)]
        (str "cordis-thread-" tid))))

(defn- with-system-cache-breakpoint [messages]
  ;; Pin the leading static system prompt as an explicit ephemeral breakpoint so
  ;; cross-thread tool+system prefixes stay cached independently of conversation tail.
  (if (and (seq messages)
           (= "system" (:role (first messages)))
           (string? (:content (first messages)))
           (not (str/blank? (:content (first messages)))))
    (assoc (vec messages) 0
           (assoc (first messages) :content [{:type "text"
                                              :text (:content (first messages))
                                              :cache_control {:type "ephemeral"}}]))
    messages))

(defn- param-rejected? [failure param-re]
  (let [{:keys [status error]} (ex-data failure)
        param (when (map? error) (:param error))
        detail (if (string? error) error (:message error))]
    (and (#{400 422} status)
         (or (and (string? param) (boolean (re-find param-re param)))
             (and (string? detail) (boolean (re-find param-re detail)))))))

(defn- project-outcome [message]
  (if (and (= "tool" (:role message)) (string? (:content message)))
    (let [result (try (read-json (:content message)) (catch Exception _ nil))]
      (if (map? result)
        (let [category ((lookup :llm/tool-category) (:status result))]
          (assoc message :content (write-json (assoc result :outcome_category category))))
        message))
    message))

(defn- prepare-request [context messages options]
  (let [{:keys [model stream? tools? root prompt-caching? include-usage?] :as ep}
        (assoc (turn-endpoint context) :with-cancel (:chat/with-cancel context))
        model (or (not-empty (:llm/model-override context)) model)

        local-tools (when-not (false? tools?) (definitions (force (:chat/tools context))))
        tools (when-not (false? tools?) (into (vec local-tools) (force (:llm/server-tools context))))
        messages (mapv (fn [m]
                         (cond-> (project-outcome m)
                           (:provider_state m) (dissoc :provider_state)
                           (:annotations m) project-web-sources))
                       messages)
        messages (if (some :image-url messages)
                   (project-images messages (force (get context :chat/image-input? (delay (image-input? context)))))
                   messages)
        openrouter? (openrouter-endpoint? root)
        openai? (openai-endpoint? root)
        session-key (cache-session-key context)
        allow-cache-hints? (and (not (false? prompt-caching?))
                                (or (true? prompt-caching?) openrouter? openai?))
        want-explicit-cc? (and (not (false? prompt-caching?))
                               (or (true? prompt-caching?)
                                   (and openrouter? (anthropic-model? model))))
        want-sticky-key? (and allow-cache-hints? (some? session-key))
        want-stream-usage? (and (not (false? include-usage?))
                                (or (true? include-usage?)
                                    (and (some? session-key) (or openrouter? openai?))))
        {:keys [max-tokens json-only? no-cache-hints? no-stream-options?]} options
        effective-max-tokens (or max-tokens (:llm/max-output-tokens context))
        stream-opt (if (contains? context :llm/stream?)
                     (boolean (:llm/stream? context))
                     (not (false? stream?)))
        stream? (and stream-opt (not json-only?))
        zdr-required? (true? (:llm/zdr-required? context))
        temperature (:llm/temperature context)
        response-format (:llm/response-format context)
        use-cc? (and want-explicit-cc? (not no-cache-hints?))
        use-sticky? (and want-sticky-key? (not no-cache-hints?))
        use-stream-usage? (and stream? want-stream-usage? (not no-stream-options?))
        req-messages (if use-cc? (with-system-cache-breakpoint messages) messages)
        req-ep (cond-> ep
                 (some? (:llm/timeout context))
                 (assoc :timeout (:llm/timeout context))

                 (some? (:llm/idle-timeout context))
                 (assoc :idle-timeout (:llm/idle-timeout context))

                 (some? (:llm/read-timeout context))
                 (assoc :read-timeout (:llm/read-timeout context))

                 (and use-sticky? openrouter?)
                 (assoc-in [:headers "X-Session-Id"] session-key)

                 zdr-required?
                 (assoc-in [:headers "X-Cordis-Zdr"] "1"))
        payload (cond-> {:model model :messages req-messages}
                  stream? (assoc :stream true)
                  use-stream-usage? (assoc :stream_options {:include_usage true})
                  (seq tools) (assoc :tools tools)
                  use-sticky? (assoc :prompt_cache_key session-key)
                  use-cc? (assoc :cache_control {:type "ephemeral"})
                  (number? temperature) (assoc :temperature temperature)
                  (map? response-format) (assoc :response_format response-format)
                  zdr-required? (assoc :provider {:data_collection "deny" :zdr true})
                  effective-max-tokens (assoc :max_tokens effective-max-tokens))]
    {:ep req-ep :payload payload :model model :local-tools? (boolean (seq local-tools))
     :stream? stream? :stream-usage? use-stream-usage? :cache? (or use-cc? use-sticky?)}))

(defn- request-size [context messages]
  (let [{:keys [ep payload]} (prepare-request context messages (some-> context :llm/turn-request-options deref))]
    ((lookup :llm/measure-request) context ep payload (write-json payload) {})))

(defn- complete! [context messages emit!]
  (let [request-options (or (:llm/turn-request-options context) (atom {}))
        context (assoc context :llm/transient-retries (volatile! 0))]
    ;; Explicit parameter rejections can only drop options or reduce the cap.
    (loop [adjusted? false attempts 0]
      (let [{:keys [ep payload model local-tools? stream? stream-usage? cache?]}
            (prepare-request context messages @request-options)
            _ (when (str/blank? model)
                (throw (ex-info "Choose a model before sending a message" {:reason :model-required})))
            result
            ((lookup :llm/dispatch!) context ep payload (write-json payload) {}
             (fn [endpoint]
               (with-response endpoint "chat/completions" payload
                 (fn [response body]
                   (read-completion response body model emit! local-tools? (:chat/tool-preparing! context)))
                 (fn [failure]
                   (if (>= attempts 4)
                     (throw failure)
                     (let [affordable (when-not adjusted? (affordable-output-limit failure))]
                       (cond
                         affordable
                         (do (swap! request-options assoc :max-tokens affordable)
                             ::retry-budget)

                         (and stream-usage? (param-rejected? failure #"(?i)stream_options|include_usage"))
                         (do (swap! request-options assoc :no-stream-options? true)
                             ::retry-options)

                         (and cache?
                              (param-rejected? failure #"(?i)cache_control|prompt_cache_key"))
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
