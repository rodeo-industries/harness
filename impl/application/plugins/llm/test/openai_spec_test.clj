(ns openai-spec-test
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [harness-test :as h])
  (:import [com.sun.net.httpserver HttpExchange]
           [java.time Instant ZoneOffset]
           [java.time.format DateTimeFormatter]))

(defn- full-request-data [^HttpExchange x]
  (let [body (slurp (.getRequestBody x) :encoding "UTF-8")
        hdrs (.getRequestHeaders x)]
    {:path (.getPath (.getRequestURI x))
     :method (.getRequestMethod x)
     :auth (.getFirst hdrs "Authorization")
     :org (.getFirst hdrs "OpenAI-Organization")
     :project (.getFirst hdrs "OpenAI-Project")
     :session-id (.getFirst hdrs "X-Session-Id")
     :accept (.getFirst hdrs "Accept")
     :body (when (seq body) (json/read-str body :key-fn keyword))}))

(defn- sse-raw [obj]
  (str "data: " (json/write-str obj :escape-unicode false) "\n\n"))

(deftest openai-headers-and-models-endpoint
  (let [requests (atom [])
        handler (atom nil)]
    (h/with-server
      (fn [x]
        (swap! requests conj (full-request-data x))
        (@handler x))
      (fn [base]
        (let [{:keys [entrypoint-value] :as app}
              (h/application {:llm/base-url base
                              :llm/endpoints {base {:model "gpt-5"
                                                    :organization "org-test-123"
                                                    :project "proj-test-456"}}})]
          (testing "GET /models sends OpenAI-Organization and OpenAI-Project headers and parses ListModelsResponse"
            (reset! requests [])
            (reset! handler
                    #(h/respond-json! % 200
                                      {:object "list"
                                       :data [{:id "gpt-5" :object "model" :created 1740000000
                                               :owned_by "openai" :shutdown_date nil}
                                              {:id "gpt-5-mini" :object "model" :created 1740000001
                                               :owned_by "openai" :shutdown_date "2027-06-01"}]}))
            (is (= ["gpt-5" "gpt-5-mini"] ((entrypoint-value :llm/models) app)))
            (let [req (last @requests)]
              (is (= "GET" (:method req)))
              (is (= "/prefix/v1/models" (:path req)))
              (is (= "org-test-123" (:org req)))
              (is (= "proj-test-456" (:project req)))))

          (testing "GET /models accepts empty data array and rejects invalid payloads"
            (reset! handler #(h/respond-json! % 200 {:object "list" :data []}))
            (is (= [] ((entrypoint-value :llm/models) app)))
            (reset! handler #(h/respond-json! % 200 {:object "list" :data [{:name "no-id"}]}))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"models response"
                                  ((entrypoint-value :llm/models) app))))

          (testing "POST /chat/completions sends OpenAI-Organization and OpenAI-Project without clobbering explicit headers"
            (let [{ep :entrypoint-value :as app2}
                  (h/application {:llm/base-url base
                                  :llm/endpoints {base {:model "gpt-5"
                                                        :organization "org-default"
                                                        :project "proj-default"
                                                        :headers {"openai-organization" "org-explicit"}}}})]
              (reset! requests [])
              (reset! handler #(h/respond-json! % 200 (h/chat-json "ok")))
              (is (= "ok" (get-in ((ep :llm/complete!) app2 [{:role "user" :content "hi"}] identity)
                                  [:message :content])))
              (let [req (last @requests)]
                (is (= "org-explicit" (:org req)))
                (is (= "proj-default" (:project req)))))))))))

(deftest openai-request-parameters-full-spec
  (let [requests (atom [])]
    (h/with-server
      (fn [x]
        (swap! requests conj (full-request-data x))
        (h/respond-json! x 200 (h/chat-json "ok")))
      (fn [base]
        (testing "all current CreateChatCompletionRequest fields serialize per OpenAI spec"
          (let [{ep :entrypoint-value :as app}
                (h/application {:llm/base-url base
                                :llm/endpoints {base {:model "gpt-5.6"
                                                      :strict-openai? true
                                                      :prompt-caching? true
                                                      :include-usage? true}}})
                long-key (apply str (repeat 90 "k"))
                long-safety (apply str (repeat 160 "u"))
                ctx (assoc ((ep :llm/prepare-turn) app)
                           :llm/max-output-tokens 4096
                           :llm/reasoning-effort :xhigh
                           :llm/temperature 0.7
                           :llm/top-p 0.9
                           :llm/frequency-penalty 0.25
                           :llm/presence-penalty -0.5
                           :llm/stop ["END" "STOP" "HALT" "DONE" "IGNORED_5TH"]
                           :llm/logit-bias {"50256" -100}
                           :llm/logprobs true
                           :llm/top-logprobs 3
                           :llm/n 1
                           :llm/seed 42
                           :llm/verbosity :low
                           :llm/service-tier :fast
                           :llm/store false
                           :llm/metadata {"env" "test"}
                           :llm/safety-identifier long-safety
                           :llm/prompt-cache-key long-key
                           :llm/prompt-cache-options {:ttl "30m" :mode "explicit"}
                           :llm/prompt-cache-retention "24h"
                           :llm/include-obfuscation? false
                           :llm/web-search-options {:search_context_size "medium"
                                                    :user_location {:type "approximate"
                                                                    :approximate {:country "US" :city "San Francisco"}}}
                           :llm/modalities ["text" "audio"]
                           :llm/audio {:voice "alloy" :format "wav"}
                           :llm/prediction {:type "content" :content "predicted"}
                           :llm/moderation {:model "omni-moderation-latest"}
                           :llm/response-format {:type "json_schema"
                                                 :json_schema {:name "answer"
                                                               :strict true
                                                               :schema {:type "object"
                                                                        :properties {:ok {:type "boolean"}}
                                                                        :required ["ok"]
                                                                        :additionalProperties false}}}
                           ;; No tools provided -> tool_choice & parallel_tool_calls must NOT be sent
                           :llm/tool-choice "auto"
                           :llm/parallel-tool-calls false)]
            (reset! requests [])
            ((ep :llm/complete!) ctx
             [{:role "developer" :content "Follow instructions."}
              {:role "user" :content "Hello"}]
             identity)
            (let [body (:body (last @requests))]
              (is (= "gpt-5.6" (:model body)))
              (is (= 4096 (:max_completion_tokens body)))
              (is (not (contains? body :max_tokens)))
              (is (= "xhigh" (:reasoning_effort body)))
              (is (= 0.7 (:temperature body)))
              (is (= 0.9 (:top_p body)))
              (is (= 0.25 (:frequency_penalty body)))
              (is (= -0.5 (:presence_penalty body)))
              (is (= ["END" "STOP" "HALT" "DONE"] (:stop body)))
              (is (= {:50256 -100} (:logit_bias body)))
              (is (true? (:logprobs body)))
              (is (= 3 (:top_logprobs body)))
              (is (= 1 (:n body)))
              (is (= 42 (:seed body)))
              (is (= "low" (:verbosity body)))
              (is (= "fast" (:service_tier body)))
              (is (false? (:store body)))
              (is (= {:env "test"} (:metadata body)))
              (is (= 128 (count (:safety_identifier body))))
              (is (= 64 (count (:prompt_cache_key body))))
              (is (= {:ttl "30m" :mode "explicit"} (:prompt_cache_options body)))
              (is (= "24h" (:prompt_cache_retention body)))
              (is (not (contains? body :cache_control))
                  "Strict OpenAI mode must never send Anthropic-specific top-level cache_control")
              (is (= [{:type "text" :text "Follow instructions."
                       :prompt_cache_breakpoint {:mode "explicit"}}]
                     (get-in body [:messages 0 :content])))
              (is (= {:include_usage true :include_obfuscation false} (:stream_options body)))
              (is (= {:search_context_size "medium"
                      :user_location {:type "approximate"
                                      :approximate {:country "US" :city "San Francisco"}}}
                     (:web_search_options body)))
              (is (= ["text" "audio"] (:modalities body)))
              (is (= {:voice "alloy" :format "wav"} (:audio body)))
              (is (= {:type "content" :content "predicted"} (:prediction body)))
              (is (= {:model "omni-moderation-latest"} (:moderation body)))
              (is (= "json_schema" (get-in body [:response_format :type])))
              (is (not (contains? body :tool_choice)))
              (is (not (contains? body :parallel_tool_calls))))))

        (testing "stream_options is omitted when stream is false and measure-request counts max_completion_tokens"
          (let [{ep :entrypoint-value :as app}
                (h/application {:llm/base-url base
                                :llm/endpoints {base {:model "gpt-5"
                                                      :stream? false
                                                      :include-usage? true
                                                      :context-window 10000}}})
                ctx (assoc ((ep :llm/prepare-turn) app)
                           :llm/max-output-tokens 3000
                           :llm/reasoning "invalid-value"
                           :llm/top-logprobs 5)]
            (reset! requests [])
            ((ep :llm/complete!) ctx [{:role "user" :content "hi"}] identity)
            (let [body (:body (last @requests))
                  measured ((:request-size (ep :llm/provider)) ctx [{:role "user" :content "hi"}])]
              (is (not (contains? body :stream)))
              (is (not (contains? body :stream_options)))
              (is (not (contains? body :reasoning_effort)))
              (is (not (contains? body :top_logprobs))
                  "top_logprobs must only be sent when logprobs is true")
              (is (> (get-in measured [:sizes :context-window]) 3000)))))))))

(deftest openai-messages-roles-and-sanitization
  (let [requests (atom [])]
    (h/with-server
      (fn [x]
        (swap! requests conj (full-request-data x))
        (h/respond-json! x 200 (h/chat-json "ok")))
      (fn [base]
        (testing "developer role projection, multimodal parts, audio/tool_calls/reasoning sanitization"
          (let [{ep :entrypoint-value :as app}
                (h/application {:llm/base-url base
                                :llm/endpoints {base {:model "gpt-5"
                                                      :strict-openai? true
                                                      :developer-role? true}}})
                ctx ((ep :llm/prepare-turn) app)
                messages [{:role "system" :content "System rules"}
                          {:role "user"
                           :content [{:type "text" :text "Inspect these"}
                                     {:type "image_url" :image_url {:url "https://example.org/pic.png" :detail "original"}}
                                     {:type "input_audio" :input_audio {:data "UklGRg==" :format "wav"}}
                                     {:type "file" :file {:file_id "file-123" :filename "spec.pdf"}}]}
                          {:role "assistant"
                           :content [{:type "text" :text "Cited answer."}]
                           :annotations [{:type "url_citation"
                                          :url_citation {:url "https://example.org/doc" :title "Doc"
                                                         :start_index 0 :end_index 5}}]
                           :audio {:id "audio_abc" :data "BASE64DATA" :transcript "Spoken" :expires_at 1900000000}
                           :reasoning "secret thought"
                           :reasoning_content "secret thought"
                           :reasoning_details [{:type "reasoning.text" :text "thought"}]
                           :tool_calls []
                           :provider_state {:internal 1}}
                          {:role "assistant"
                           :content nil
                           :audio {:data "NO_ID_ONLY"}
                           :tool_calls [{:index 0 :id "call_1" :type "function"
                                         :function {:name "ping" :arguments "{}" :extra "drop"}}]}
                          {:role "tool"
                           :tool_call_id "call_1"
                           :content [{:type "text" :text "Structured tool output"}]}]]
            (reset! requests [])
            ((ep :llm/complete!) ctx messages identity)
            (let [sent (get-in (last @requests) [:body :messages])]
              (is (= ["developer" "user" "assistant" "assistant" "tool"] (mapv :role sent)))
              (is (= (get-in messages [1 :content]) (get-in sent [1 :content])))
              ;; First assistant message: audio reduced to {:id ...}, empty tool_calls/reasoning/annotations/provider_state stripped
              (let [a1 (nth sent 2)]
                (is (= {:id "audio_abc"} (:audio a1)))
                (is (not (contains? a1 :tool_calls)))
                (is (not (contains? a1 :reasoning)))
                (is (not (contains? a1 :reasoning_content)))
                (is (not (contains? a1 :reasoning_details)))
                (is (not (contains? a1 :annotations)))
                (is (not (contains? a1 :provider_state)))
                (is (= [{:type "text" :text "Cited answer."}
                        {:type "text" :text "Web sources\nhttps://example.org/doc"}]
                       (:content a1))))
              ;; Second assistant message: audio without :id dropped; stray :index/:extra stripped from tool_calls
              (let [a2 (nth sent 3)]
                (is (not (contains? a2 :audio)))
                (is (= [{:id "call_1" :type "function" :function {:name "ping" :arguments "{}"}}]
                       (:tool_calls a2))))
              ;; Tool message with array content passes through cleanly
              (is (= [{:type "text" :text "Structured tool output"}] (get-in sent [4 :content]))))))

        (testing "empty messages rejected client-side before sending HTTP"
          (let [{ep :entrypoint-value :as app}
                (h/application {:llm/base-url base :llm/endpoints {base {:model "gpt-5"}}})]
            (reset! requests [])
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"at least one message"
                                  ((ep :llm/complete!) app [] identity)))
            (is (empty? @requests))))))))

(deftest openai-tools-strict-custom-and-tool-choice
  (let [requests (atom [])
        handler (atom nil)]
    (h/with-server
      (fn [x]
        (swap! requests conj (full-request-data x))
        (@handler x))
      (fn [base]
        (let [{ep :entrypoint-value :as app}
              (h/application {:llm/base-url base :llm/endpoints {base {:model "gpt-5"}}})
              catalog (delay {"calc" {:description "Calculate expression"
                                      :strict true
                                      :arguments [{:name "expr" :type :string :description "Math expression"}]}
                              "nodoc" {:arguments [{:name "x" :type :string :description "Input"}]}
                              "sql_runner" {:type "custom"
                                            :description "Run SQL"
                                            :format {:type "grammar"
                                                     :grammar {:syntax "lark" :definition "start: WORD"}}}})
              base-ctx (assoc ((ep :llm/prepare-turn) app)
                              :chat/tools catalog
                              :llm/parallel-tool-calls false)]

          (testing "function strict, omitted nil description, custom grammar tool, and allowed_tools tool_choice"
            (reset! requests [])
            (reset! handler
                    #(h/respond-json! % 200
                                      {:model "gpt-5"
                                       :choices [{:index 0 :finish_reason "tool_calls"
                                                  :message {:role "assistant" :content nil
                                                            :tool_calls [{:id "call_c1" :type "custom"
                                                                          :custom {:name "sql_runner"
                                                                                   :input "SELECT 1;"}}]}}]}))
            (let [tc {:type "allowed_tools"
                      :allowed_tools {:mode "required"
                                      :tools [{:type "custom" :custom {:name "sql_runner"}}]}}
                  res ((ep :llm/complete!) (assoc base-ctx :llm/tool-choice tc)
                       [{:role "user" :content "Run query"}] identity)
                  body (:body (last @requests))
                  by-name (into {} (map (fn [t] [(or (get-in t [:function :name])
                                                     (get-in t [:custom :name])) t]))
                                (:tools body))]
              (is (true? (get-in by-name ["calc" :function :strict])))
              (is (not (contains? (get-in by-name ["nodoc" :function]) :description))
                  "Nil description must be omitted instead of serialized as null")
              (is (= {:type "custom"
                      :custom {:name "sql_runner"
                               :description "Run SQL"
                               :format {:type "grammar"
                                        :grammar {:syntax "lark" :definition "start: WORD"}}}}
                     (get by-name "sql_runner")))
              (is (= tc (:tool_choice body)))
              (is (false? (:parallel_tool_calls body)))
              (is (= [{:id "call_c1" :type "custom"
                       :custom {:name "sql_runner" :input "SELECT 1;"}}]
                     (get-in res [:message :tool_calls])))))

          (testing "streamed custom tool calls and continuation chunks with empty id/type"
            (reset! requests [])
            (reset! handler
                    #(h/respond! % 200 "text/event-stream"
                                 (str (sse-raw {:choices [{:index 0
                                                           :delta {:role "assistant"
                                                                   :tool_calls [{:index 0 :id "call_f1" :type "function"
                                                                                 :function {:name "calc" :arguments ""}}]}}]})
                                      ;; Empty string id/type on continuation must NOT throw or clobber
                                      (sse-raw {:choices [{:index 0
                                                           :delta {:tool_calls [{:index 0 :id "" :type ""
                                                                                 :function {:name "" :arguments "{\"expr\":\"2+2\"}"}}]}}]})
                                      ;; Custom tool call streamed across chunks with omitted type on chunk 2
                                      (sse-raw {:choices [{:index 0
                                                           :delta {:tool_calls [{:index 1 :id "call_c2" :type "custom"
                                                                                 :custom {:name "sql_runner" :input "SEL"}}]}}]})
                                      (sse-raw {:choices [{:index 0
                                                           :delta {:tool_calls [{:index 1
                                                                                 :custom {:input "ECT 2;"}}]}}]})
                                      (sse-raw {:choices [{:index 0 :delta {} :finish_reason "tool_calls"}]})
                                      "data: [DONE]\n\n")))
            (let [res ((ep :llm/complete!) base-ctx [{:role "user" :content "Run both"}] identity)]
              (is (= "tool_calls" (:finish-reason res)))
              (is (= [{:id "call_f1" :type "function" :function {:name "calc" :arguments "{\"expr\":\"2+2\"}"}}
                      {:id "call_c2" :type "custom" :custom {:name "sql_runner" :input "SELECT 2;"}}]
                     (get-in res [:message :tool_calls])))))

          (testing "genuinely conflicting non-blank tool call ID still throws"
            (reset! handler
                    #(h/respond! % 200 "text/event-stream"
                                 (str (sse-raw {:choices [{:index 0
                                                           :delta {:tool_calls [{:index 0 :id "call_1" :type "function"
                                                                                 :function {:name "calc" :arguments "{"}}]}}]})
                                      (sse-raw {:choices [{:index 0
                                                           :delta {:tool_calls [{:index 0 :id "call_2"
                                                                                 :function {:arguments "}"}}]}}]})
                                      (sse-raw {:choices [{:index 0 :delta {} :finish_reason "tool_calls"}]})
                                      "data: [DONE]\n\n")))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"changed its ID"
                                  ((ep :llm/complete!) base-ctx [{:role "user" :content "Conflict"}] identity)))))))))

(deftest openai-streaming-reasoning-audio-metadata-and-usage
  (let [handler (atom nil)]
    (h/with-server
      (fn [x] (@handler x))
      (fn [base]
        (h/with-temp-dir
          (fn [dir]
            (let [{ep :entrypoint-value :as app}
                  (h/application {:threads/path (str dir "/spec.sqlite3")
                                  :llm/base-url base
                                  :llm/endpoints {base {:model "gpt-5.6"}}})]

              (testing "full OpenAI SSE stream with obfuscation, logprobs, metadata, reasoning deltas, and detailed usage"
                (let [text-deltas (atom [])
                      reasoning-deltas (atom [])
                      ctx (assoc ((ep :llm/prepare-turn) app)
                                 :chat/reasoning-delta! #(swap! reasoning-deltas conj %))]
                  (reset! handler
                          #(h/respond! % 200 "text/event-stream"
                                       (str (sse-raw {:id "chatcmpl-999" :object "chat.completion.chunk"
                                                      :created 1750000000 :model "gpt-5.6-2026"
                                                      :service_tier "priority" :system_fingerprint "fp_abc"
                                                      :obfuscation "rand123"
                                                      :choices [{:index 0 :delta {:role "assistant" :content "" :refusal nil
                                                                                  :reasoning_content "Step 1. "}
                                                                 :logprobs nil :finish_reason nil}]
                                                      :usage nil})
                                            (sse-raw {:id "chatcmpl-999" :created 1750000000 :model "gpt-5.6-2026"
                                                      :choices [{:index 0 :delta {:reasoning_content "Step 2."
                                                                                  :content "Hello"}
                                                                 :logprobs {:content [{:token "Hello" :logprob -0.1}]}
                                                                 :finish_reason nil}]
                                                      :usage nil})
                                            (sse-raw {:id "chatcmpl-999" :created 1750000000 :model "gpt-5.6-2026"
                                                      :choices [{:index 0 :delta {:content " world"}
                                                                 :logprobs {:content [{:token " world" :logprob -0.2}]}
                                                                 :finish_reason nil}]
                                                      :usage nil})
                                            (sse-raw {:id "chatcmpl-999" :created 1750000000 :model "gpt-5.6-2026"
                                                      :prompt_cache_options {:ttl "30m" :mode "implicit"}
                                                      :choices [{:index 0 :delta {} :finish_reason "stop"}]
                                                      :usage nil})
                                            (sse-raw {:id "chatcmpl-999" :created 1750000000 :model "gpt-5.6-2026"
                                                      :choices []
                                                      :usage {:prompt_tokens 200 :completion_tokens 50 :total_tokens 250
                                                              :prompt_tokens_details {:cached_tokens 120 :cache_write_tokens 80}
                                                              :completion_tokens_details {:reasoning_tokens 30 :text_tokens 20}}})
                                            "data: [DONE]\n\n")))
                  (let [res ((ep :llm/complete!) ctx [{:role "user" :content "Hi"}] #(swap! text-deltas conj %))
                        store ((ep :threads/store) app)
                        t ((ep :threads/new!) store "Usage test")
                        t ((ep :threads/append!) store t {:message {:role "user" :content "Hi"}})
                        t ((ep :threads/append!) store t res)
                        saved (peek ((ep :threads/history) store t))]
                    (is (= ["Hello" " world"] @text-deltas))
                    (is (= ["Step 1. " "Step 2."] @reasoning-deltas))
                    (is (= "Hello world" (get-in res [:message :content])))
                    (is (= "Step 1. Step 2." (get-in res [:message :reasoning_content])))
                    (is (= "gpt-5.6-2026" (:model res)))
                    (is (= "stop" (:finish-reason res)))
                    (is (= {:id "chatcmpl-999"
                            :created 1750000000
                            :service_tier "priority"
                            :system_fingerprint "fp_abc"
                            :prompt_cache_options {:ttl "30m" :mode "implicit"}
                            :logprobs {:content [{:token "Hello" :logprob -0.1}
                                                 {:token " world" :logprob -0.2}]}}
                           (:response-metadata res)))
                    ;; Verify SQLite persists OpenAI's prompt_tokens_details.cache_write_tokens & reasoning_tokens
                    (is (= {:input_tokens 200 :output_tokens 50 :cached_tokens 120
                            :cache_write_tokens 80 :reasoning_tokens 30}
                           (:usage saved))))))

              (testing "streamed audio deltas accumulate id, data, transcript, and final expires_at-only update"
                (let [emitted (atom [])]
                  (reset! handler
                          #(h/respond! % 200 "text/event-stream"
                                       (str (sse-raw {:choices [{:index 0 :delta {:role "assistant"
                                                                                  :audio {:id "audio_42" :data "AAA"}}}]})
                                            (sse-raw {:choices [{:index 0 :delta {:audio {:data "BBB" :transcript "Hi "}}}]})
                                            (sse-raw {:choices [{:index 0 :delta {:audio {:transcript "there!"}}}]})
                                            (sse-raw {:choices [{:index 0 :delta {:audio {:expires_at 1800000000}}
                                                                 :finish_reason "stop"}]})
                                            "data: [DONE]\n\n")))
                  (let [res ((ep :llm/complete!) app [{:role "user" :content "Speak"}] #(swap! emitted conj %))]
                    (is (= ["Hi " "there!"] @emitted))
                    (is (nil? (get-in res [:message :content])))
                    (is (= {:id "audio_42" :data "AAABBB" :transcript "Hi there!" :expires_at 1800000000}
                           (get-in res [:message :audio]))))))

              (testing "whole JSON audio response and nil refusal normalization"
                (let [emitted (atom [])]
                  (reset! handler
                          #(h/respond-json! % 200
                                            {:id "chatcmpl-aud" :model "gpt-audio"
                                             :choices [{:index 0 :finish_reason "stop"
                                                        :message {:role "assistant" :content nil :refusal nil
                                                                  :audio {:id "audio_whole" :data "WAVDATA"
                                                                          :transcript "Spoken reply" :expires_at 1800000001}}}]}))
                  (let [res ((ep :llm/complete!) app [{:role "user" :content "Speak"}] #(swap! emitted conj %))]
                    (is (= ["Spoken reply"] @emitted))
                    (is (not (contains? (:message res) :refusal)))
                    (is (= {:id "audio_whole" :data "WAVDATA" :transcript "Spoken reply" :expires_at 1800000001}
                           (get-in res [:message :audio]))))))

              (testing "content_filter finish reason succeeds with partial text and surfaces finish reason when blank"
                (reset! handler
                        #(h/respond-json! % 200
                                          {:model "gpt-5"
                                           :choices [{:index 0 :finish_reason "content_filter"
                                                      :message {:role "assistant" :content "Partial safe text"}}]}))
                (let [res ((ep :llm/complete!) app [{:role "user" :content "Test"}] identity)]
                  (is (= "content_filter" (:finish-reason res)))
                  (is (= "Partial safe text" (get-in res [:message :content]))))
                (reset! handler
                        #(h/respond-json! % 200
                                          {:model "gpt-5"
                                           :choices [{:index 0 :finish_reason "content_filter"
                                                      :message {:role "assistant" :content nil}}]}))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"finish reason content_filter"
                                      ((ep :llm/complete!) app [{:role "user" :content "Test"}] identity))))

              (testing "non-object SSE JSON frame fails cleanly"
                (reset! handler #(h/respond! % 200 "text/event-stream" "data: [1, 2, 3]\n\n"))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"JSON object"
                                      ((ep :llm/complete!) app [{:role "user" :content "Test"}] identity)))))))))))

(deftest openai-parameter-rejection-fallbacks-and-retry-after
  (let [requests (atom [])
        handler (atom nil)]
    (h/with-server
      (fn [x]
        (swap! requests conj (full-request-data x))
        (@handler x))
      (fn [base]
        (testing "max_completion_tokens -> max_tokens, temperature, and reasoning_effort fallbacks memoize per turn"
          (let [{ep :entrypoint-value :as app}
                (h/application {:llm/base-url base
                                :llm/endpoints {base {:model "legacy-or-reasoning"}}})
                turn-ctx (assoc ((ep :llm/prepare-turn) app)
                                :llm/max-output-tokens 2048
                                :llm/temperature 0.2
                                :llm/reasoning "minimal")]
            (reset! requests [])
            (reset! handler
                    (fn [x]
                      (let [b (:body (last @requests))]
                        (cond
                          (contains? b :max_completion_tokens)
                          (h/respond-json! x 400 {:error {:type "invalid_request_error"
                                                          :code "unsupported_parameter"
                                                          :param "max_completion_tokens"
                                                          :message "Unsupported parameter: max_completion_tokens"}})

                          (contains? b :temperature)
                          (h/respond-json! x 400 {:error {:type "invalid_request_error"
                                                          :code "unsupported_value"
                                                          :param "temperature"
                                                          :message "Only default temperature is supported"}})

                          (contains? b :reasoning_effort)
                          (h/respond-json! x 400 {:error {:type "invalid_request_error"
                                                          :code "unsupported_value"
                                                          :param "reasoning_effort"
                                                          :message "Unsupported value: 'minimal'"}})

                          :else
                          (h/respond-json! x 200 (h/chat-json "Recovered"))))))
            (let [r1 ((ep :llm/complete!) turn-ctx [{:role "user" :content "First"}] identity)
                  r2 ((ep :llm/complete!) turn-ctx [{:role "user" :content "Second"}] identity)]
              (is (= "Recovered" (get-in r1 [:message :content])))
              (is (= "Recovered" (get-in r2 [:message :content])))
              ;; Round 1: 4 requests (drop max_completion_tokens -> drop temperature -> drop reasoning_effort -> succeed)
              ;; Round 2: 1 request (all fallbacks memoized in turn-request-options!)
              (is (= 5 (count @requests)))
              (let [last-body (:body (last @requests))]
                (is (= 2048 (:max_tokens last-body)))
                (is (not (contains? last-body :max_completion_tokens)))
                (is (not (contains? last-body :temperature)))
                (is (not (contains? last-body :reasoning_effort)))))))

        (testing "error naming a different param does NOT falsely drop temperature"
          (let [{ep :entrypoint-value :as app}
                (h/application {:llm/base-url base :llm/endpoints {base {:model "gpt-5"}}})
                ctx (assoc ((ep :llm/prepare-turn) app) :llm/temperature 0.5)]
            (reset! requests [])
            (reset! handler
                    (fn [x]
                      (.set (.getResponseHeaders x) "x-request-id" "req_abc123")
                      (h/respond-json! x 400 {:error {:type "invalid_request_error"
                                                      :code "invalid_messages"
                                                      :param "messages"
                                                      :message "Bad message text mentioning temperature"}})))
            (let [ex (try ((ep :llm/complete!) ctx [{:role "user" :content "Hi"}] identity)
                          nil
                          (catch clojure.lang.ExceptionInfo e e))]
              (is (some? ex))
              (is (= 1 (count @requests)) "Must not drop :temperature when :param is \"messages\"")
              (is (= "req_abc123" (:request-id (ex-data ex))))
              (is (= "invalid_request_error" (:error-type (ex-data ex))))
              (is (= "messages" (:param (ex-data ex))))
              (is (= "invalid_messages" (:code (ex-data ex)))))))

        (testing "Retry-After supports fractional seconds and RFC 1123 HTTP-date"
          (let [{ep :entrypoint-value :as app}
                (h/application {:llm/base-url base :llm/endpoints {base {:model "gpt-5"}}})]
            (doseq [hdr ["0.01"
                         (.format DateTimeFormatter/RFC_1123_DATE_TIME
                                  (.atOffset (Instant/now) ZoneOffset/UTC))]]
              (reset! requests [])
              (reset! handler
                      (fn [x]
                        (if (= 1 (count @requests))
                          (do (.set (.getResponseHeaders x) "Retry-After" hdr)
                              (h/respond-json! x 429 {:error {:message "Rate limited"}}))
                          (h/respond-json! x 200 (h/chat-json "Retried ok")))))
              (is (= "Retried ok"
                     (get-in ((ep :llm/complete!) app [{:role "user" :content "Go"}] identity)
                             [:message :content]))
                  (str "Retry-After header: " hdr))
              (is (= 2 (count @requests)) (str "Retry-After header: " hdr)))))))))
