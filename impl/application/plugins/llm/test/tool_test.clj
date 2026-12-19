(ns tool-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.process :as process]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cordis :as cordis]
            [harness-test :as h])
  (:import [java.lang ProcessHandle]
           [java.sql DriverManager]))

(defn- posix-os? [] (not (h/windows-os?)))

(defn install-tool! [root name script]
  (let [bin (io/file root name (if (h/windows-os?) "bin.exe" "bin"))]
    (io/make-parents bin)
    (spit (io/file root name "README.md") (str "Instructions for " name))
    (if (h/windows-os?)
      (spit bin "stub")
      (do
        (spit bin (str "#!/bin/sh\n" script "\n"))
        (assert (.setExecutable bin true))))
    bin))

(defn named-call [id name arguments]
  {:id id :type "function" :function {:name name :arguments (json/write-str arguments)}})

(defn tool-call [id name argv]
  (named-call id name {:argv argv}))

(defn call-response [calls]
  {:model "tool-model"
   :choices [{:index 0 :finish_reason "tool_calls"
              :message {:role "assistant" :content nil :tool_calls calls}}]})

(defn- config [dir base]
  {:llm/base-url base :llm/endpoints {base {:model "tool-model"}}
   :threads/path (str (io/file dir "threads.db"))
   :tools/executable-dir (str (io/file dir "tools"))})

(defn- session [app]
  ((:register-plugin! app) "cordis/plugins/llm/tools")
  (h/open-test-session app))

(defn- outcome [msg]
  (json/read-str (:content msg) :key-fn keyword))

(deftest executable-catalog
  (h/with-temp-dir
    (fn [dir]
      (let [root (io/file dir "tool directory")
            app (h/application {:tools/executable-dir (str root)})
            _ ((:register-plugin! app) "cordis/plugins/llm/tools")
            lookup #(((:entrypoint-value app) :chat/tools) app)]
        (is (thrown-with-msg? Exception #"Could not read tool directory" (lookup)))
        (install-tool! root "mix" "head -c 65536 /dev/zero >&2 &\nhead -c \"${1:-40000}\" /dev/zero\nwait\nexit 3")
        (install-tool! root "args" "printf '<%s>' \"$@\"; pwd >&2; if read line; then exit 7; fi")
        (let [tools (lookup)]
          (is (= ["args" "mix"] (vec (keys tools))))
          (is (= "Instructions for args" (get-in tools ["args" :description])))
          ;; Live #!/bin/sh execution assertions require a POSIX shell (bare Windows tools use native .exe or :runtime).
          (when (posix-os?)
            (let [run (fn [name argv] ((get-in tools [name :invoke!]) argv (constantly false)))
                  literal (run "args" ["a b" ";*" "" "雪"])
                  large (run "mix" [])]
              (is (= "<a b><;*><><雪>" (:stdout literal)))
              (is (= (.getCanonicalPath (io/file root "args")) (str/trim (:stderr literal))))
              (is (= ["succeeded" 0 false false] ((juxt :status :exit_code :stdout_truncated :stderr_truncated) literal)))
              (is (= ["failed" 3 true true] ((juxt :status :exit_code :stdout_truncated :stderr_truncated) large)))
              (is (= [32768 32768] (mapv #(count (get large %)) [:stdout :stderr])))
              (doseq [[size truncated?] [[32768 false] [32769 true]]]
                (let [result (run "mix" [(str size)])]
                  (is (= [32768 truncated?] [(count (:stdout result)) (:stdout_truncated result)])))))))
        (let [manifest (io/file root "args/tool.edn")]
          (doseq [[source diagnostic] [["{} {}" #"one options map"]
                                       ["{:argumnts []}" #"Unknown.*:argumnts"]
                                       ["{:runtime :python}" #"qualified.*:runtime"]
                                       ["{:handler :test/args :output :image}" #":handler.*:output"]]]
            (spit manifest source)
            (is (thrown-with-msg? Exception diagnostic (lookup))))
          (spit manifest "{:arguments []} ; trailing comment\n")
          (is (= [] (get-in (lookup) ["args" :arguments]))))
        (.mkdir (io/file root "broken"))
        (is (thrown-with-msg? Exception #"Invalid tool .*broken.*bin" (lookup)))))))

(defn- app-with-workspace [dir settings]
  (let [ws (h/workspace-dir dir)
        _ (.mkdirs ws)
        {:keys [register-entrypoint register-plugin! attach! entrypoint-value] :as app}
        (cordis/application {:plugin-path h/plugin-path
                             :host-config {:workspace/root (str ws)}})]
    (register-entrypoint :app/run (constantly 0))
    (doseq [id (butlast h/ids)] (register-plugin! id))
    (attach! {:target :settings/get
              :transform (constantly (fn [_] (merge (entrypoint-value :settings/defaults) settings)))})
    app))

(deftest executable-deadline
  ;; Uses a POSIX #!/bin/sh subprocess-tree fixture (`sleep 120 & echo $! > "$CORDIS_WORKSPACE/child"; wait`).
  (when (posix-os?)
    (h/with-temp-dir
      (fn [dir]
        (let [root (io/file dir "tools")
              ws (h/workspace-dir dir)]
          (install-tool! root "slow" "printf partial; printf diagnostic >&2; sleep 120 &\necho $! > \"$CORDIS_WORKSPACE/child\"; wait")
          (let [app (app-with-workspace dir {:tools/executable-dir (str root)})
                _ ((:register-plugin! app) "cordis/plugins/llm/tools")
                slow (get (((:entrypoint-value app) :chat/tools) app) "slow")
                start (System/nanoTime)
                result ((:invoke! slow) [] (constantly false))
                seconds (/ (- (System/nanoTime) start) 1e9)
                pid (parse-long (str/trim (slurp (io/file ws "child"))))]
            (is (<= 29.5 seconds 34.0) seconds)
            (is (= ["timed_out" "partial" "diagnostic"] ((juxt :status :stdout :stderr) result)))
            (is (not (.isPresent (ProcessHandle/of pid))))))))))

(deftest configured-environment
  ;; Uses POSIX #!/bin/sh tool fixtures (Windows tool-env filtering is directly unit-tested in windows-compat-test).
  (when (posix-os?)
    (h/with-temp-dir
      (fn [dir]
        (let [root (io/file dir "override tools") requests (atom [])]
          (install-tool! root "ordinary" "printf '%s:%s:%s' \"${CORDIS_FIXTURE_ONLY-unset}\" \"${CORDIS_TEST_KEY-unset}\" \"${PATH:+set}\"")
          (h/with-server
            (fn [x]
              (if (= 1 (count (swap! requests conj (:body (h/request-data x)))))
                (h/respond-json! x 200 (call-response [(tool-call "a" "ordinary" [])]))
                (h/respond-json! x 200 (h/chat-json "Done"))))
            (fn [base]
              (io/make-parents (h/config-file dir))
              (spit (h/config-file dir) (pr-str (config dir base)))
              (let [{:keys [status output]} (h/run-cordis dir (conj h/tui-ids "cordis/plugins/llm/tools") [] "check\n/quit\n" (constantly nil)
                                             {"TOOL_EXECUTABLE_DIR" (str root) "CORDIS_FIXTURE_ONLY" "secret"})
                    result (last (:messages (last @requests)))]
                (is (zero? status) output)
                (is (= "unset:unset:set" (:stdout (outcome result))))))))))))

(deftest independent-plugin-generations-share-active-run-exclusion
  ;; Two independent Cordis applications sharing one SQLite store must enforce
  ;; one-active-run-per-thread via the partial unique index on `runs`.
  (h/with-temp-dir
    (fn [dir]
      (spit (io/file dir "locks.clj")
            (pr-str '{:target :app/run
                      :transform (fn [_]
                                   (fn [{lookup :entrypoint-value :as ctx}]
                                     (let [store ((lookup :threads/store) ctx)
                                           thread ((lookup :threads/new!) store "same JVM")
                                           runs (lookup :harness/runs)
                                           {register :register-plugin! entry :entrypoint-value :as other} (cordis/application)]
                                       ((:register-entrypoint other) :app/run identity)
                                       (doseq [p ["cordis/plugins/settings"
                                                  "cordis/plugins/llm/libraries"
                                                  "cordis/plugins/llm/common"
                                                  "cordis/plugins/llm/sqlite"
                                                  "cordis/plugins/llm/events"
                                                  "cordis/plugins/llm/threads"
                                                  "cordis/plugins/llm/runs"]]
                                         (register p))
                                       (let [other-store ((entry :threads/store) other)
                                             other-runs (entry :harness/runs)]
                                         ((:admit! runs) ctx store {:thread-id (:id thread) :prompt "First"})
                                         (try
                                           ((:admit! other-runs) other other-store {:thread-id (:id thread) :prompt "Second"})
                                           1
                                           (catch Exception e
                                             (if (= :thread-busy (:reason (ex-data e))) 0 2)))))))}))
      (let [{:keys [status output]} (h/run-cordis dir ["cordis/plugins/settings" "cordis/plugins/llm/libraries"
                                                       "cordis/plugins/llm/common" "cordis/plugins/llm/sqlite"
                                                       "cordis/plugins/llm/events" "cordis/plugins/llm/threads"
                                                       "cordis/plugins/llm/runs" "cordis/plugins/locks"]
                                                  [] "" (constantly nil))]
        (is (zero? status) output)))))

(defn- streamed-calls []
  (str (h/sse-chunk {:content "Checking. "
                     :tool_calls [{:index 1 :id "bad" :type "function"
                                   :function {:name "unavailable" :arguments "{\"argv\":"}}
                                  {:index 0 :id "ok" :type "function"
                                   :function {:name "re" :arguments "{\"arg"}}]
                     :reasoning_details [{:type "reasoning.encrypted" :index 0 :data "abc"}]} nil)
       (h/sse-chunk {:tool_calls [{:index 0 :function {:name "cord" :arguments "v\":[\"a b\"]}"}}
                                  {:index 1 :function {:arguments "[]}"}}]
                     :reasoning_details [{:index 0 :data "def"}]} "tool_calls")
       "data: [DONE]\n\n"))

(deftest durable-provider-continuation
  ;; Uses POSIX #!/bin/sh tool fixture for live tool-call continuation.
  (when (posix-os?)
    (h/with-temp-dir
      (fn [dir]
        (let [root (io/file dir "tools")
              ws (h/workspace-dir dir)
              record (install-tool! root "record" "echo ran >> \"$CORDIS_WORKSPACE/count\"; printf '%s' \"$1\"; echo diagnostic >&2")
              requests (atom [])
              invalid (assoc-in (tool-call "invalid" "record" []) [:function :arguments] "{\"argv\":[]} more")]
          (h/with-server
            (fn [x]
              (case (count (swap! requests conj (:body (h/request-data x))))
                1 (h/respond! x 200 "text/event-stream" (streamed-calls))
                2 (do (io/delete-file record)
                      (h/respond-json! x 200 (call-response [invalid (tool-call "removed" "record" [])])))
                3 (h/respond-json! x 429 {:error {:message "Try later"}})
                (h/respond-json! x 200 (h/chat-json "Done"))))
            (fn [base]
              (let [app (app-with-workspace dir (config dir base))
                    chat (session app)
                    events (atom [])
                    send-error (try (chat {:op :send :text "check"} #(swap! events conj %))
                                    (catch Exception e e))
                    state (chat {:op :state})
                    [initial batch next-request] @requests
                    [user assistant ok bad] (:messages batch)
                    [invalid removed] (take-last 2 (:messages next-request))]
                (is (= 429 (:status (ex-data send-error))))
                (is (:pending state))
                (is (= ["record"] (mapv #(get-in % [:function :name]) (:tools initial))))
                (is (= "Instructions for record" (get-in initial [:tools 0 :function :description])))
                (is (= ["argv"] (get-in initial [:tools 0 :function :parameters :required])))
                (is (= (:tools initial) (:tools batch) (:tools next-request)))
                (is (= "check" (:content user)))
                (is (= "Checking. " (:content assistant)))
                (is (= ["ok" "bad"] (mapv :id (:tool_calls assistant))))
                (is (= [{:index 0 :type "reasoning.encrypted" :data "abcdef"}] (:reasoning_details assistant)))
                (is (= ["ok" "bad" "invalid" "removed"] (mapv :tool_call_id [ok bad invalid removed])))
                (is (= ["succeeded" "unknown_tool" "invalid_arguments" "launch_error"]
                       (mapv (comp :status outcome) [ok bad invalid removed])))
                (is (= ["a b" "diagnostic\n"] ((juxt :stdout :stderr) (outcome ok))))
                (is (every? #(= "tool" (:role %)) [ok bad invalid removed]))
                (is (= ["Checking. "] (mapv :text (filter #(= :delta (:type %)) @events))))
                (is (= [{:type :tool-preparing}] (filter #(= :tool-preparing (:type %)) @events)))
                (is (= [:delta :tool-preparing :tool]
                       (take 3 (filter #{:delta :tool-preparing :tool} (map :type @events)))))
                (is (not (str/includes? (pr-str state) "diagnostic")))
                (is (thrown-with-msg? Exception #"No completed turn" (chat {:op :fork :turn 1})))
                (install-tool! root "record" "echo repeated >> \"$CORDIS_WORKSPACE/count\"")
                (let [answer (chat {:op :retry})
                      fork (chat {:op :fork :turn 1})]
                  (is (= next-request (last @requests)))
                  (is (= (:messages answer) (:messages fork)))
                  (is (every? #(= 1 (:turn %)) (:messages fork)))
                  (is (= "Done" (:content (peek (:messages fork)))))
                  (is (= "ran\n" (slurp (io/file ws "count")))))))))))))

(deftest incomplete-or-unsolicited-calls
  ;; Uses POSIX #!/bin/sh tool fixture (`touch "$CORDIS_WORKSPACE/ran"`) for stop/cancel/unsolicited call checks.
  (when (posix-os?)
    (h/with-temp-dir
      (fn [dir]
        (let [ws (h/workspace-dir dir)]
          (install-tool! (io/file dir "tools") "record" "touch \"$CORDIS_WORKSPACE/ran\"")
          (let [response (atom nil)
                call (tool-call "one" "record" [])]
            (h/with-server
              (fn [x] (let [[mime body] @response] (h/respond! x 200 mime body)))
              (fn [base]
                (let [chat (session (app-with-workspace dir (config dir base)))]
                  (doseq [[i pair] (map-indexed vector
                                     [["text/event-stream" (h/sse-chunk {:tool_calls [(assoc call :index 0)]} nil)]
                                      ["application/json" (json/write-str (assoc-in (call-response [call])
                                                                            [:choices 0 :finish_reason] "length"))]
                                      ["application/json" (json/write-str (call-response [call call]))]])]
                    (reset! response pair)
                    (is (thrown? Exception (chat (if (zero? i) {:op :send :text "read"} {:op :retry}))))
                    (is (= ["user"] (mapv :role (:messages (chat {:op :state}))))))
                  (reset! response ["text/event-stream" (h/sse-chunk {:tool_calls [(assoc call :index 0)]} "tool_calls")])
                  (let [events (atom [])
                        failure (try (chat {:op :retry} (fn [event]
                                                          (swap! events conj event)
                                                          (when (= :tool-preparing (:type event)) (chat {:op :stop}))))
                                     (catch Exception e e))]
                    (is (= :stopped (:reason (ex-data failure))))
                    (is (= [{:type :tool-preparing}] (filter #(#{:tool :tool-preparing} (:type %)) @events)))
                    (is (= ["user"] (mapv :role (:messages (chat {:op :state}))))))
                  (is (not (.exists (io/file ws "ran")))))
                (let [settings (assoc-in (config dir base) [:llm/endpoints base :tools?] false)
                      chat (session (h/application (assoc settings :tools/executable-dir "/missing/disabled")))]
                  (reset! response ["application/json" (json/write-str (call-response [call]))])
                  (is (thrown-with-msg? Exception #"unsolicited" (chat {:op :send :text "no tools"})))
                  (reset! response ["application/json" (json/write-str (h/chat-json "text"))])
                  (is (= "text" (:content (peek (:messages (chat {:op :retry})))))))))))))))

(deftest endpoint-rejection-and-unlimited-calls
  ;; Uses POSIX #!/bin/sh tool fixture (`echo ran >> "$CORDIS_WORKSPACE/count"`).
  (when (posix-os?)
    (h/with-temp-dir
      (fn [dir]
        (let [root (io/file dir "tools") ws (h/workspace-dir dir) requests (atom [])]
          (install-tool! root "step" "echo ran >> \"$CORDIS_WORKSPACE/count\"")
          (h/with-server
            (fn [x]
              (let [n (count (swap! requests conj (:body (h/request-data x))))]
                (cond
                  (= 1 n) (h/respond-json! x 400 {:error {:param "tools" :message "Model does not support tools"}})
                  (<= n 18) (h/respond-json! x 200 (call-response [(tool-call (str n) "step" [])]))
                  :else (h/respond-json! x 200 (h/chat-json "Finished")))))
            (fn [base]
              (let [chat (session (app-with-workspace dir (config dir base)))]
                (is (thrown-with-msg? Exception #"Model does not support tools" (chat {:op :send :text "steps"})))
                (is (= 1 (count @requests)))
                (is (:pending (chat {:op :state})))
                (let [answer (chat {:op :retry})]
                  (is (= "Finished" (:content (peek (:messages answer)))))
                  (is (= 17 (count (str/split-lines (slurp (io/file ws "count"))))))
                  (is (= 17 (count (filter #(= "tool" (:role %)) (:messages answer)))))
                  (is (every? #(= (:tools (first @requests)) (:tools %)) @requests)))))))))))

(defn- wait-for-file [file]
  (loop [n 0]
    (cond (.exists file) true
          (= n 400) false
          :else (do (Thread/sleep 25) (recur (inc n))))))

(deftest competing-process-and-crash
  ;; Uses POSIX #!/bin/sh tool fixture with lock-file polling.
  (when (posix-os?)
    (h/with-temp-dir
      (fn [dir]
        (let [root (io/file dir "tools")
              ws-dir (h/workspace-dir dir)
              calls (mapv #(tool-call % "record" [%]) ["first" "second" "third"])
              requests (atom [])]
          (install-tool! root "record"
                         (str "echo \"$1\" >> \"$CORDIS_WORKSPACE/ran\"\nif [ \"$1\" = second ]; then\n"
                              "  touch \"$CORDIS_WORKSPACE/started\"\n  while [ ! -f \"$CORDIS_WORKSPACE/release\" ]; do sleep 0.05; done\nfi"))
          (h/with-server
            (fn [x]
              (if (= 1 (count (swap! requests conj (:body (h/request-data x)))))
                (h/respond-json! x 200 (call-response calls))
                (h/respond-json! x 200 (h/chat-json "Recovered"))))
            (fn [base]
              (io/make-parents (h/config-file dir))
              (spit (h/config-file dir) (pr-str (config dir base)))
              (let [host (promise)
                    plugins (conj h/tui-ids "cordis/plugins/llm/tools")
                    first-run (future (h/run-cordis dir plugins [] "run\n/quit\n" (fn [proc _] (deliver host proc))))
                    run #(h/run-cordis dir plugins [] % (constantly nil))]
                (try
                  (is (wait-for-file (io/file ws-dir "started")))
                  (let [second-run (run "/open 1\n/retry\n/quit\n")]
                    (is (str/includes? (:output second-run) "already has an active run") (:output second-run)))
                  (is (= 1 (count @requests)))
                  (.destroyForcibly (.toHandle ^Process (deref host 1000 nil)))
                  (finally (spit (io/file ws-dir "release") "")))
                (is (not (zero? (:status (deref first-run 10000 nil)))))
                (let [recovery (run "/open 1\n/retry\n/quit\n")
                      results (filter #(= "tool" (:role %)) (:messages (last @requests)))]
                  (is (str/includes? (:output recovery) "Recovered") (:output recovery))
                  (is (= ["succeeded" "unconfirmed" "skipped"] (mapv (comp :status outcome) results)))
                  (is (= "first\nsecond\n" (slurp (io/file ws-dir "ran")))))))))))))

(deftest stop-before-response-headers
  (h/with-temp-dir
    (fn [dir]
      (let [arrived (promise) release (promise)]
        (h/with-server
          (fn [x]
            (deliver arrived true)
            (deref release 10000 nil)
            (try (h/respond-json! x 200 (h/chat-json "Reply"))
                 (catch java.io.IOException _)))
          (fn [base]
            (let [chat (session (h/application (dissoc (config dir base) :tools/executable-dir)))
                  generation (future (try (chat {:op :send :text "wait"})
                                          (catch Exception e (:reason (ex-data e)))))]
              (try
                (is (deref arrived 5000 false))
                (is (true? (chat {:op :stop})))
                (is (= :stopped (deref generation 2000 :timeout)))
                (finally (deliver release true)))
              (is (:pending (chat {:op :state})))
              (is (= "Reply" (:content (peek (:messages (chat {:op :retry})))))))))))))

(deftest terminal-interrupts-inference
  ;; Uses POSIX `/bin/kill -INT` to deliver SIGINT to a background child JVM.
  (when (posix-os?)
    (h/with-temp-dir
      (fn [dir]
        (let [interrupted (promise) requests (atom [])]
          (h/with-server
            (fn [x]
              (if (= 1 (count (swap! requests conj (:body (h/request-data x)))))
                (do (.set (.getResponseHeaders x) "Content-Type" "text/event-stream")
                    (.sendResponseHeaders x 200 0)
                    (doto (.getResponseBody x) (.write (.getBytes (h/sse-chunk {:content "interruptible text"} nil) "UTF-8")) (.flush))
                    ;; No EOF to wake the reader. Retry has to close this body first.
                    (deref interrupted 15000 nil))
                (h/respond-json! x 200 (h/chat-json "Continued"))))
            (fn [base]
              (io/make-parents (h/config-file dir))
              (spit (h/config-file dir) (pr-str (dissoc (config dir base) :tools/executable-dir)))
              (let [signalled (atom false)
                    watch (fn [^Process proc out]
                            (when (and (str/includes? out "interruptible text") (compare-and-set! signalled false true))
                              (process/exec "/bin/kill" "-INT" (str (.pid proc))))
                            (when (str/includes? out "Turn stopped") (deliver interrupted true)))
                    {:keys [status output]} (h/run-cordis dir h/tui-ids [] "hello\n/retry\n/quit\n" watch)]
                (is (zero? status) output)
                (is (realized? interrupted) output)
                (is (str/includes? output "Continued") output)
                (is (= 2 (count @requests)))
                (is (apply = @requests))))))))))

(defn- write-legacy-history! [file version]
  (with-open [db (DriverManager/getConnection (str "jdbc:sqlite:" file)) stmt (.createStatement db)]
    (.execute stmt "CREATE TABLE messages (id INTEGER PRIMARY KEY, parent INTEGER REFERENCES messages(id),
                    payload TEXT NOT NULL CHECK(json_valid(payload)), model TEXT, finish_reason TEXT)")
    (.execute stmt "CREATE TABLE threads (id INTEGER PRIMARY KEY, title TEXT NOT NULL, head INTEGER REFERENCES messages(id))")
    (.execute stmt "INSERT INTO messages(id, parent, payload) VALUES
                    (1, NULL, '{\"role\":\"user\",\"content\":\"Hello\"}'),
                    (2, 1, '{\"role\":\"assistant\",\"content\":\"Hi\"}')")
    (.execute stmt "INSERT INTO threads VALUES (1, 'Original', 2)")
    (when (= version 3)
      (.execute stmt "CREATE TABLE workspace_files (
                        uuid TEXT PRIMARY KEY NOT NULL, rel_path TEXT NOT NULL,
                        rel_path_lower TEXT NOT NULL UNIQUE, name TEXT NOT NULL,
                        content_type TEXT NOT NULL DEFAULT 'application/octet-stream',
                        size_bytes INTEGER NOT NULL DEFAULT 0, sha256 TEXT NOT NULL DEFAULT '',
                        original_path TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL)")
      (.execute stmt "CREATE TABLE message_attachments (
                        message_id INTEGER NOT NULL REFERENCES messages(id),
                        file_uuid TEXT NOT NULL REFERENCES workspace_files(uuid) ON DELETE CASCADE,
                        ord INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (message_id, file_uuid))")
      (.execute stmt "INSERT INTO workspace_files
                      VALUES ('original-file', 'notes.txt', 'notes.txt', 'notes.txt',
                              'text/plain', 10, '', '/example/notes.txt',
                              '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z')")
      (.execute stmt "INSERT INTO message_attachments VALUES (1, 'original-file', 0)"))
    (.execute stmt (str "PRAGMA user_version = " version))))

(deftest legacy-history-gains-insert-timestamps
  (h/with-temp-dir
    (fn [dir]
      (doseq [version [1 3]]
        (testing (str "Upgrade from v" version)
          (let [file (io/file dir (str version ".db"))
                _ (write-legacy-history! file version)
                {:keys [entrypoint-value] :as app} (h/application {:threads/path (str file)})
                open-store #((entrypoint-value :threads/store) app)
                store (open-store)
                db (fn [op & args] (apply (entrypoint-value op) store args))
                history #(db :threads/history %)
                sql #(db :threads/sql true %)
                original (history (db :threads/open 1))]
            (is (= ["Hello" "Hi"] (mapv (comp :content :message) original)))
            (is (= [nil nil] (mapv :created-at original)))
            (when (= version 3)
              (is (= "notes.txt" (get-in original [0 :attachments 0 :name]))))
            ;; An older writer still uses only the original columns.
            (sql (fn [{:keys [execute!]}]
                   (execute! "INSERT INTO messages(id,parent,payload) VALUES(3,2,?)"
                             (json/write-str {:role "user" :content "Continue"}))
                   (execute! "UPDATE threads SET head=3 WHERE id=1")))
            (let [done (db :threads/append! (db :threads/open 1) {:message {:role "assistant" :content "Done"}})
                  saved (history done)
                  raw (sql (fn [{:keys [query]}] (query "SELECT created_at FROM messages ORDER BY id")))
                  times (mapv :created_at raw)
                  fork (db :threads/fork! done 2 "Fork")]
              (is (= 4 (count times)))
              (is (= times (mapv :created-at saved)))
              (is (every? #(and (string? %) (re-matches #"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z" %))
                          (drop 2 times)))
              (is (= saved (history fork)))
              (is (= saved ((entrypoint-value :threads/history) (open-store) done)))
              (is (= [nil nil] (take 2 times)))
              (is (= 3 (sql (fn [{:keys [query]}] (:user_version (first (query "PRAGMA user_version"))))))))))))))

(deftest tool-read-only-and-timeout-metadata-validation
  (h/with-temp-dir
    (fn [dir]
      (let [root (io/file dir "tools")
            app (h/application {:tools/executable-dir (str root)})
            _ ((:register-plugin! app) "cordis/plugins/llm/tools")
            lookup #(((:entrypoint-value app) :chat/tools) app)]
        (install-tool! root "ro_tool" "printf ok")
        (install-tool! root "rw_tool" "printf ok")
        (install-tool! root "fast_timeout" "sleep 10")
        (spit (io/file root "ro_tool/tool.edn") "{:read-only? true}")
        (spit (io/file root "fast_timeout/tool.edn") "{:timeout-ms 400}")
        (let [catalog (lookup)]
          (is (true? (get-in catalog ["ro_tool" :read-only?])))
          (is (false? (get-in catalog ["rw_tool" :read-only?])))
          (is (false? (get-in catalog ["fast_timeout" :read-only?])))
          (when (posix-os?)
            (let [t0 (System/nanoTime)
                  res ((get-in catalog ["fast_timeout" :invoke!]) [] (constantly false))
                  elapsed-ms (/ (- (System/nanoTime) t0) 1e6)]
              (is (= "timed_out" (:status res)))
              (is (< elapsed-ms 4000)))))
        ;; Non-boolean :read-only? and invalid :timeout-ms are rejected.
        (spit (io/file root "ro_tool/tool.edn") "{:read-only? \"yes\"}")
        (is (thrown-with-msg? Exception #"boolean.*:read-only\?" (lookup)))
        (spit (io/file root "ro_tool/tool.edn") "{:timeout-ms 0}")
        (is (thrown-with-msg? Exception #":timeout-ms" (lookup)))
        ;; :tools/run rejects invalid :timeout-ms in sandbox-opts.
        (let [run! ((:entrypoint-value app) :tools/run)
              bin (io/file root "rw_tool" (if (h/windows-os?) "bin.exe" "bin"))]
          (is (thrown-with-msg? Exception #":timeout-ms"
                (run! bin nil {} [] (constantly false) {:timeout-ms -5}))))))))

(deftest typed-args-dispatch
  (let [app (h/application {})
        tool-argv ((:entrypoint-value app) :llm/tool-argv)
        tool-args ((:entrypoint-value app) :llm/tool-args)
        flat-tool {:typed-args? true
                   :arguments [{:name "path" :type :string :description "Path"}
                               {:name "offset" :type :integer :optional true :default 0 :description "Offset"}
                               {:name "case_sensitive" :type :boolean :optional true :default false :description "Case"}
                               {:name "max_bytes" :type :integer :optional true :description "Optional max"}]}
        variant-tool {:typed-args? true
                      :variants {"replace" [{:name "path" :type :string :description "Path"}
                                            {:name "count" :type :integer :optional true :default 1 :description "Count"}]
                                 "delete" [{:name "path" :type :string :description "Path"}]}}]
    (testing "named arguments produce typed Clojure maps with defaults applied and unset optionals omitted"
      (is (= {:path "a.txt" :offset 0 :case_sensitive false}
             (tool-argv flat-tool "{\"path\":\"a.txt\"}")))
      (is (= {:path "a.txt" :offset 12 :case_sensitive true :max_bytes 256}
             (tool-args flat-tool "{\"path\":\"a.txt\",\"offset\":12,\"case_sensitive\":true,\"max_bytes\":256}"))))
    (testing "positional argv calls are parsed into typed maps"
      (is (= {:path "a.txt" :offset 42 :case_sensitive true}
             (tool-argv flat-tool "{\"argv\":[\"a.txt\",\"42\",\"true\"]}"))))
    (testing "variants preserve :action and apply variant defaults"
      (is (= {:action "replace" :path "b.txt" :count 1}
             (tool-argv variant-tool "{\"action\":\"replace\",\"path\":\"b.txt\"}")))
      (is (= {:action "delete" :path "b.txt"}
             (tool-argv variant-tool "{\"argv\":[\"delete\",\"b.txt\"]}"))))
    (testing "invalid types and excessive JSON nesting depth are rejected"
      (is (thrown-with-msg? Exception #"integer"
            (tool-argv flat-tool "{\"path\":\"a.txt\",\"offset\":\"nope\"}")))
      (let [ex (try
                 (tool-argv flat-tool (str (apply str (repeat 140 "{\"a\":")) "1" (apply str (repeat 140 "}"))))
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex))
        (is (= "invalid_arguments" (:tool-status (ex-data ex))))))))
