# Offline probes for the [Cordis and Autolith review](AUTOLITH_REVIEW.md)

These are reproductions of specific Cordis behaviors at `2ddb5d4`. They use synthetic data, temporary SQLite stores, the test harness, and the gateway validator. The model calls and document supervisor are test doubles. No HTTP server, live account, or provider is needed. Run the blocks in order in the same shell at the Cordis repository root, with its normal Clojure dependencies available and Node 24. I used Node 24.22.1.

The first block exercises a real run loop with a stub completion function. The stub captures the actual message vector before inference and calls the Rodeo adapter’s private projector in the loaded plugin namespace. It adds a fixed model and stream flag. There are no tools, extensions, images or system instructions in the length test. A separate, isolated pass through the projector examines the tool status mapping. It does not execute those tools.

```sh
probe_dir=$(mktemp -d)
cat > "$probe_dir/history.clj" <<'CLJ'
(require '[harness-test :as h] '[clojure.data.json :as json])
(h/with-temp-dir
 (fn [dir]
  (let [{:keys [register-plugin! attach! close!] :as app}
        (h/application {:threads/path (str dir "/probe.db")})
        chat (h/open-test-session app)]
   (try
    (register-plugin! "cordis/plugins/llm/provider/rodeo")
    (let [project (some #(get (ns-interns %) 'cordis-messages->turn-request) (all-ns))
          statuses ["succeeded" "failed" "error" "timed_out" "output_error" "cancelled" "invalid_arguments" "unknown_tool" "unconfirmed" "skipped"]
          tools (mapv (fn [s] {:role "tool" :tool_call_id s :content (json/write-str {:status s})}) statuses)]
     (assert project)
     (prn (zipmap statuses (mapv :is_error (:messages (project tools false)))))
     (attach! {:target :llm/complete!
               :transform (constantly
                 (fn [_ ms _]
                  (when (#{1 127 255 511 513} (count ms))
                   (let [payload (json/write-str (assoc (project ms false) :model "rodeo/light" :stream true))]
                    (println (count ms) (count payload))
                    (spit (str (first *command-line-args*) "/" (count ms) ".json") payload)))
                  {:message {:role "assistant" :content "y"} :model "fake" :finish-reason "stop"}))})
     (dotimes [_ 257] (chat {:op :send :text "x"})))
    (finally (close!))))))
(shutdown-agents)
CLJ
clojure -Srepro -Sdeps '{:paths ["impl/application/plugins/llm/test"] :deps {cordis/application {:local/root "impl/application"}}}' -M "$probe_dir/history.clj" "$probe_dir"
```

The second block calls the actual TypeScript validator on those projected requests. It creates an additional 512-message boundary control by removing the last user message from the 513-message sample. This tests the gateway count check only. A provider may impose other constraints on ending a request with an assistant message.

```sh
node --input-type=module -e 'import {readFileSync} from "node:fs";
import {validateTurnRequest} from "./services/inference-gateway/src/core/handler.ts";
for (const n of [1,127,255,511,512,513]) {
 const req = JSON.parse(readFileSync(process.argv[1]+"/"+(n===512?513:n)+".json"));
 if (n===512) req.messages.pop();
 try { console.log(n, validateTurnRequest(req).messages.length, "accepted"); }
 catch(e) {console.log(n, e.status, e.message);}
}' "$probe_dir"
```

| User turn | Messages | Serialized bytes (ASCII fixture) | Validator |
| ---: | ---: | ---: | --- |
| 1 | 1 | 104 | Accepted |
| 64 | 127 | 5,459 | Accepted |
| 128 | 255 | 10,899 | Accepted |
| 256 | 511 | 21,779 | Accepted |
| 257 | 513 | 21,864 | 400 `messages exceeds maximum count of 512.` |

The 512-message control passed. The projector set `is_error` to true for `failed` and `error`. It returned false for `succeeded`, `timed_out`, `output_error`, `cancelled`, `invalid_arguments`, `unknown_tool`, `unconfirmed` and `skipped`. The original JSON status is still present in the content.

The final block checks the OpenAI-compatible adapter's public image capability entrypoint and separately calls the real `draft_document` tool with a fake supervisor, using the pattern in `impl/application/plugins/llm/test/document_workflow_test.clj`. The byte array is a stand-in for an artifact. The probe stops at the tool return, before attachment import or display. It makes no claims about rendering, document quality or what a live reviewer would say.

```sh
cat > "$probe_dir/workflow.clj" <<'CLJ'
(require '[harness-test :as h] '[clojure.data.json :as json])
(doseq [[model override] [["text" "vision"] ["vision" "text"]]]
 (let [base "http://127.0.0.1:1/v1"
       {ep :entrypoint-value :as app} (h/application {:llm/base-url base :llm/endpoints {base {:model model :image-models ["vision"]}}})]
  (try
    (println model override ((ep :llm/image-input?) ((ep :llm/prepare-turn) (assoc app :llm/model-override override))))
    (finally ((:close! app))))))
(h/with-temp-dir
 (fn [dir]
  (let [{:keys [register-plugin! register-entrypoint close!] ep :entrypoint-value :as app}
        (h/application {:threads/path (str dir "/probe.db")})
        review (atom nil)
        sup {:spawn! (fn [_ {:keys [role]}] {:invocation-id role :child-thread-id 999 :role role})
             :await (fn [_ {:keys [invocation-ids]} _]
                      (let [id (first invocation-ids)]
                       {:status "completed" :results [(merge {:invocation-id id :child-thread-id 999 :status "completed" :summary "ok"}
                         (when (= id "doc-reviewer") @review))]}))
             :cancel! (fn [& _] nil)
             :list-child-artifacts (fn [& _] [{:name "draft.docx" :bytes (.getBytes "mock" "UTF-8")}])
             :dedupe-latest-artifacts identity}]
   (try
     (register-entrypoint :subagent/roles {})
     (register-entrypoint :subagent/supervisor sup)
     (register-entrypoint :attachments/workspace-root (fn [_] (.toPath dir)))
     (register-plugin! "cordis/plugins/rodeo/document-workflow")
     (let [store ((ep :threads/store) app)
           ctx (assoc app :chat/thread-id 1 :chat/store store)
           draft (get-in ((:tools (:document-workflow (ep :chat/extensions))) ctx) ["draft_document" :invoke-with-context!])]
       (doseq [r [{:status "completed" :summary "VERDICT: PASS"} {:status "completed" :summary "no verdict"} {:status "failed" :summary nil}]]
         (reset! review r)
         (let [out (draft {:context ctx :store store :origin-thread-id 1 :role {}}
                         {:request "Draft a test file" :mode "create" :review true} (constantly false))]
          (let [result (json/read-str (:stdout out) :key-fn keyword)]
           (prn r (:status out)
                (select-keys result [:status :promoted_artifacts :reviewer_summary]))))))
     (finally (close!))))))
(shutdown-agents)
CLJ
clojure -Srepro -Sdeps '{:paths ["impl/application/plugins/llm/test"] :deps {cordis/application {:local/root "impl/application"}}}' -M "$probe_dir/workflow.clj"
```

The first two lines report default model, override, and image capability. They were `text vision false` and `vision text true`. Only `vision` belonged to the configured image model list.

The next three cases reported tool status `succeeded`, workflow status `completed`, and `["draft.docx"]` in `promoted_artifacts`. The summaries were `VERDICT: PASS`, `no verdict`, and null respectively. The last reviewer itself reported `failed`.

The harness cleans up its temporary databases. The two scripts and synthetic request samples remain in `$probe_dir` for inspection. These are observations of the reviewed revision. Once fixes land, encode the new expected outcomes in the existing test suites.
