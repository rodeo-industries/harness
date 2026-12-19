(ns harness-cure-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cordis :as cordis]
            [cordis.fs :as fs]
            [harness-test :as h])
  (:import [java.nio.charset StandardCharsets]
           [java.nio.file Files LinkOption]
           [java.util.concurrent CountDownLatch Executors TimeUnit]
           [java.util.concurrent.atomic AtomicInteger]))

(def ^:private cure-ids
  (mapv #(str "cordis/plugins/" %)
        ["settings" "llm/libraries" "llm/common" "llm/provider" "llm/provider/openai"
         "llm/sqlite" "llm/sandbox" "llm/tools" "llm/tool-outputs"
         "llm/events" "llm/threads" "llm/compaction" "llm/runs"
         "llm/attachments" "llm/server" "llm/subagents"]))

(def ^:private ^"[Ljava.nio.file.LinkOption;" nofollow-arr
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- boot-app [dir extra-settings]
  (.mkdirs (io/file dir "ws"))
  (let [ws-path (.getPath (io/file dir "ws"))
        app (cordis/application {:plugin-path h/plugin-path
                                 :host-config {:workspace/root ws-path}})
        {:keys [register-plugin!]} app]
    (run! register-plugin! cure-ids)
    (merge app
           {:threads/path (str (io/file dir "conversations.sqlite3"))
            :settings/path (str (io/file dir "settings.edn"))
            :workspace/root ws-path}
           extra-settings)))

(defn- with-cure-app
  ([f] (with-cure-app {} f))
  ([extra-settings f]
   (h/with-temp-dir
     (fn [dir]
       (let [{:keys [close!] :as ctx} (boot-app dir extra-settings)]
         (try (f dir ctx)
              (finally (close!))))))))

(defn- attach-mock-provider! [attach! complete-fn]
  (attach! {:target :llm/provider
            :transform (constantly
                         {:models (constantly ["mock"])
                          :model (constantly "mock")
                          :set-model! (constantly nil)
                          :complete! complete-fn})}))

(defn- ok-result [stdout]
  {:status "succeeded" :stdout stdout :stderr ""
   :stdout_truncated false :stderr_truncated false})

(defn- assert-valid-surrogates! [^String s]
  (dotimes [i (.length s)]
    (let [c (.charAt s i)]
      (when (Character/isHighSurrogate c)
        (is (and (< (inc i) (.length s))
                 (Character/isLowSurrogate (.charAt s (inc i))))
            "High surrogate must not be orphaned"))
      (when (Character/isLowSurrogate c)
        (is (and (pos? i)
                 (Character/isHighSurrogate (.charAt s (dec i))))
            "Low surrogate must not be orphaned")))))

(deftest tool-category-mapping
  (with-cure-app
    (fn [_dir {:keys [entrypoint-value]}]
      (let [cat (entrypoint-value :llm/tool-category)]
        (is (= "success" (cat "succeeded")))
        (doseq [s ["skipped" "withheld" "invalid_arguments" "unknown_tool"]]
          (is (= "not_started" (cat s)) (str "status=" s)))
        (doseq [s ["failed" "error" "cancelled" "launch_error"]]
          (is (= "failed" (cat s)) (str "status=" s)))
        (doseq [s ["unconfirmed" "timed_out" "output_error" nil "" "unexpected_custom"]]
          (is (= "uncertain" (cat s)) (str "status=" (pr-str s))))))))

(deftest mechanics-hints-skeletons-and-no-silent-coercion
  (with-cure-app
    (fn [_dir {:keys [entrypoint-value]}]
      (let [tool-argv (entrypoint-value :llm/tool-argv)
            tool-args (entrypoint-value :llm/tool-args)
            spec {:read-only? false
                  :arguments [{:name "start_line" :type :integer :description "1-based start line"}
                              {:name "path" :type :string :description "Workspace path"}]}
            typed-spec (assoc spec :typed-args? true)]
        ;; Valid call completely unchanged
        (is (= ["10" "a.txt"] (tool-argv spec "{\"start_line\":10,\"path\":\"a.txt\"}")))
        (is (= {:start_line 10 :path "a.txt"} (tool-args typed-spec "{\"start_line\":10,\"path\":\"a.txt\"}")))
        ;; Misspelled / kebab-case key: NEVER coerced, returns :mechanics? true + Did you mean + skeleton
        (let [ex (try (tool-argv spec "{\"start-line\":10,\"path\":\"a.txt\"}") nil
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex))
          (is (= "invalid_arguments" (:tool-status (ex-data ex))))
          (is (true? (:mechanics? (ex-data ex))))
          (is (str/includes? (ex-message ex) "Did you mean \"start-line\" -> \"start_line\"?"))
          (is (str/includes? (ex-message ex) "Call skeleton:"))
          (is (string? (:call-skeleton (ex-data ex)))))
        ;; Stringified integer on write: NEVER coerced
        (let [ex (try (tool-args typed-spec "{\"start_line\":\"10\",\"path\":\"a.txt\"}") nil
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex))
          (is (= "invalid_arguments" (:tool-status (ex-data ex))))
          (is (true? (:mechanics? (ex-data ex)))))))))

(deftest request-context-budget-diagnostics-and-user-only-evidence
  (with-cure-app
    (fn [_dir {:keys [attach! entrypoint-value] :as ctx}]
      (let [seen-requests (atom [])
            contrib-calls (AtomicInteger. 0)
            tool-calls-made (AtomicInteger. 0)
            store ((entrypoint-value :threads/store) ctx)
            threads (entrypoint-value :harness/threads)
            runs (entrypoint-value :harness/runs)]
        ;; Mock provider that does 1 tool round then completes
        (attach-mock-provider!
          attach!
          (fn [_context messages _emit!]
            (let [n (count (swap! seen-requests conj messages))]
              (if (= 1 n)
                {:message {:role "assistant" :content nil
                           :tool_calls [{:id "call_1" :type "function"
                                         :function {:name "ping_tool" :arguments "{}"}}]}
                 :model "mock" :finish-reason "tool_calls"}
                {:message {:role "assistant" :content "done"}
                 :model "mock" :finish-reason "stop"}))))
        (attach! {:target :chat/extensions
                  :extends
                  {:chat/extensions
                   {:assoc-unique
                    [:test-rc
                     {:tools (constantly
                               {"ping_tool" {:description "Ping" :read-only? true :arguments []
                                             :invoke! (fn [_ _]
                                                        (.incrementAndGet tool-calls-made)
                                                        (ok-result "pong"))}})
                      :request-context
                      (fn [{:keys [turn]}]
                        (.incrementAndGet contrib-calls)
                        [{:id "mandatory-1" :class :mandatory :priority 1 :dedupe-key "shared-key"
                          :text (str "MANDATORY-INSTR-TURN-" turn)
                          :evidence {:secret_marker (str "UNTRUSTED-DATA-" turn)}}
                         {:id "advice-displacer" :class :advice :priority 999 :dedupe-key "shared-key"
                          :text "SHOULD-NOT-DISPLACE-MANDATORY"}
                         {:id "advice-high" :class :advice :priority 10
                          :text "HIGH-ADVICE"}
                         {:id "advice-huge" :class :advice :priority 1
                          :text (apply str (repeat 8000 "X"))}])}]}}})
        (attach! {:target :chat/extensions
                  :extends
                  {:chat/extensions
                   {:assoc-unique
                    [:failing-rc
                     {:request-context (fn [_] (throw (ex-info "SECRET-LEAK-PAYLOAD" {:reason :bad-ext})))}]}}})
        (let [th ((:create! threads) ctx store "RC Test")
              {:keys [run thread]} ((:admit! runs) ctx store {:thread-id (:id th) :prompt "Hello user"})]
          ((:execute-run! runs) ctx store run thread {})
          (is (= 2 (count @seen-requests)))
          (is (= 2 (.get contrib-calls)) "Contributor runs once per provider iteration")
          (is (= 1 (.get tool-calls-made)))
          ;; Check both request 1 (ends on user) and request 2 (ends on tool)
          (doseq [[idx req] (map-indexed vector @seen-requests)]
            (let [sys-msg (first req)
                  user-msg (first (filter #(= "user" (:role %)) req))
                  tool-msgs (filter #(= "tool" (:role %)) req)]
              (is (= "system" (:role sys-msg)))
              (is (str/includes? (:content sys-msg) (str "MANDATORY-INSTR-TURN-" idx)))
              (is (not (str/includes? (:content sys-msg) "SHOULD-NOT-DISPLACE-MANDATORY"))
                  "Advice must never displace mandatory contribution on :dedupe-key collision")
              (is (str/includes? (:content sys-msg) "HIGH-ADVICE"))
              (is (not (str/includes? (:content sys-msg) "XXXX")) "Oversized advice omitted by 1500-token budget")
              (is (not (str/includes? (:content sys-msg) "UNTRUSTED-DATA"))
                  "Untrusted evidence MUST NEVER be promoted into system role")
              (is (str/includes? (:content user-msg) (str "UNTRUSTED-DATA-" idx))
                  "Untrusted evidence appends to most recent real user message even after a tool batch")
              (doseq [tm tool-msgs]
                (let [parsed (json/read-str (:content tm) :key-fn keyword)]
                  (is (= "succeeded" (:status parsed)))
                  (is (= "pong" (:stdout parsed)) "Tool JSON must never be corrupted")))))
          ;; Ephemeral suffix never persisted to SQLite history
          (let [hist ((entrypoint-value :threads/history) store ((:open threads) ctx store (:id th)))
                user-row (first hist)]
            (is (= "Hello user" (get-in user-row [:message :content]))))
          ;; Payload-free diagnostics recorded in Cordis :state-cell resource (no raw exception message)
          (let [diags ((entrypoint-value :llm/context-diagnostics) (:id th))
                err (first (:errors (first diags)))]
            (is (= 2 (count diags)))
            (is (some #{"mandatory-1"} (:selected (first diags))))
            (is (some #{"advice-huge"} (:omitted (first diags))))
            (is (= 1 (count (:errors (first diags)))))
            (is (= "failing-rc" (:ext err)))
            (is (= "ExceptionInfo" (:error-class err)))
            (is (= :bad-ext (:reason err)))
            (is (not (contains? err :message)))
            (is (not (str/includes? (pr-str diags) "SECRET-LEAK-PAYLOAD"))))
          ;; GET thread view sees full post-tool history cleanly
          (let [view ((:view threads) ctx store (:id th) {:include-meta? true})]
            (is (= 3 (count (:messages view))))
            (is (= ["user" "tool" "assistant"] (mapv :role (:messages view))))))))))

(deftest tool-outputs-opt-in-security-unicode-expiry-and-deletion
  (with-cure-app
    (fn [dir {:keys [entrypoint-value] :as ctx}]
      (let [to-api (entrypoint-value :harness/tool-outputs)
            threads (entrypoint-value :harness/threads)
            store ((entrypoint-value :threads/store) ctx)
            exts (entrypoint-value :chat/extensions)
            to-tools-fn (get-in exts [:tool-outputs :tools])]
        ;; 1. Opt-in: read_tool_output is NOT exposed when spilling is disabled; partial {} context safe
        (is (= {} (to-tools-fn {})) "Partial context without :entrypoint-value must not NPE")
        (is (false? ((:spill-enabled? to-api) {} nil)))
        (is (= {} (to-tools-fn ctx)) "Default visible tool catalog unchanged when spill disabled")
        (is (false? ((:spill-enabled? to-api) ctx nil)))
        ;; Exposed when opted in
        (let [opt-ctx (assoc ctx :tools/spill-outputs? true)
              tools-map (to-tools-fn opt-ctx)]
          (is (contains? tools-map "read_tool_output"))
          ;; 2. Stderr-biased head/tail sampling + Unicode surrogate pair safety + capture cap
          (let [emoji-str (apply str (repeat 6000 "😀"))
                err-str (str (apply str (repeat 7000 "E")) "\nFATAL_STACK_TAIL_MARKER")
                sampled ((:sample-streams to-api)
                         (.getBytes emoji-str StandardCharsets/UTF_8)
                         (.getBytes err-str StandardCharsets/UTF_8)
                         {:failed? true :inline-budget 4096 :max-capture 20000})]
            (is (true? (:stdout_truncated sampled)))
            (is (true? (:stderr_truncated sampled)))
            (is (true? (:stdout_capture_truncated sampled)) "Capture cap >20000B flagged accurately")
            (is (str/includes? (:stderr sampled) "FATAL_STACK_TAIL_MARKER") "Stderr tail preserved on failure")
            (assert-valid-surrogates! (:stdout sampled)))
          ;; 2b. Small-budget sampling never overlaps head/tail or emits [omitted 0 chars]
          (testing "sample-text small-budget non-overlap and surrogate safety"
            (let [src "0123456789abcdefghij0123456789"]
              (doseq [b [0 1 10 20 29]]
                (let [s ((:sample-streams to-api)
                         (.getBytes src StandardCharsets/UTF_8)
                         nil
                         {:failed? false :inline-budget b})]
                  (is (true? (:stdout_truncated s)))
                  (is (= (subs src 0 b) (:stdout s)) (str "budget=" b))
                  (is (not (str/includes? (:stdout s) "[omitted 0 chars]"))))))
            (let [src (apply str (repeat 80 "x"))
                  s ((:sample-streams to-api)
                     (.getBytes src StandardCharsets/UTF_8)
                     nil
                     {:failed? false :inline-budget 70})]
              (is (true? (:stdout_truncated s)))
              (is (<= (count (:stdout s)) 70))
              (is (not (str/includes? (:stdout s) "[omitted 0 chars]"))))
            (let [emojis (apply str (repeat 20 "😀"))
                  s ((:sample-streams to-api)
                     (.getBytes emojis StandardCharsets/UTF_8)
                     nil
                     {:failed? false :inline-budget 15})]
              (is (true? (:stdout_truncated s)))
              (is (<= (.length ^String (:stdout s)) 15))
              (assert-valid-surrogates! (:stdout s))))
          ;; 3. Spill + same-thread & same-principal auth + search + traversal + expiry + delete cleanup
          (let [t1 ((:create! threads) opt-ctx store "Thread 1")
                t2 ((:create! threads) opt-ctx store "Thread 2")
                owner-ctx (assoc opt-ctx :chat/store store :chat/thread-id (:id t1)
                                 :auth {:scope :client :principal "alice"})
                spilled ((:spill! to-api) owner-ctx
                         {:stdout-bytes (.getBytes (str "line1 😀\nneedle_match_here\n" (apply str (repeat 300 "z"))) StandardCharsets/UTF_8)
                          :stderr-bytes (.getBytes "stderr_tail_ok" StandardCharsets/UTF_8)
                          :tool-name "big_tool" :call-id "c1"})
                oid (:output-id spilled)
                invoke! (get-in tools-map ["read_tool_output" :invoke-with-context!])]
            ;; Owner reads slice & searches
            (let [res (invoke! {:context owner-ctx :store store :origin-thread-id (:id t1)}
                               {:output_id oid :stream "stdout" :offset 0 :limit 64} (constantly false))]
              (is (= "succeeded" (:status res)))
              (is (str/includes? (:stdout res) "line1 😀")))
            (let [sres (invoke! {:context owner-ctx :store store :origin-thread-id (:id t1)}
                                {:output_id oid :stream "stdout" :query "needle_match_here"} (constantly false))]
              (is (= 1 (:matches sres)))
              (is (str/includes? (:stdout sres) "needle_match_here")))
            ;; CRLF search offsets match exact UTF-16 offsets and oversize first matching line still returns match
            (testing "search-lines CRLF offsets and oversize first match"
              (let [crlf-text "first\r\nmatch_two\r\nmatch_three\r\n"
                    crlf-spill ((:spill! to-api) owner-ctx
                                {:stdout-bytes (.getBytes crlf-text StandardCharsets/UTF_8)
                                 :tool-name "crlf_tool"})
                    cid (:output-id crlf-spill)
                    sres (invoke! {:context owner-ctx :store store :origin-thread-id (:id t1)}
                                  {:output_id cid :stream "stdout" :query "match_"} (constantly false))]
                (is (= 2 (:matches sres)))
                (is (false? (:stdout_truncated sres)))
                (is (= "2@7: match_two\n3@18: match_three\n" (:stdout sres)))
                ;; Slicing at reported offsets lands directly on each matched line
                (is (= "match_two"
                       (:stdout (invoke! {:context owner-ctx :store store :origin-thread-id (:id t1)}
                                         {:output_id cid :stream "stdout" :offset 7 :limit 9} (constantly false)))))
                (is (= "match_three"
                       (:stdout (invoke! {:context owner-ctx :store store :origin-thread-id (:id t1)}
                                         {:output_id cid :stream "stdout" :offset 18 :limit 11} (constantly false)))))
                ;; Oversize first match returns truncated prefix with :matches 1 instead of 0/empty
                (let [tight (invoke! {:context owner-ctx :store store :origin-thread-id (:id t1)}
                                     {:output_id cid :stream "stdout" :query "match_two" :limit 10} (constantly false))]
                  (is (= 1 (:matches tight)))
                  (is (true? (:stdout_truncated tight)))
                  (is (= 10 (count (:stdout tight))))
                  (is (str/starts-with? (:stdout tight) "2@7: match")))))
            ;; Different thread (even same principal, even :admin scope!) DENIED
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Access denied"
                  (invoke! {:context (assoc owner-ctx :chat/thread-id (:id t2) :auth {:scope :admin :principal "alice"})
                            :store store :origin-thread-id (:id t2)}
                           {:output_id oid :stream "stdout"} (constantly false))))
            ;; Different principal (same thread!) DENIED
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Access denied"
                  (invoke! {:context (assoc owner-ctx :auth {:scope :client :principal "bob"})
                            :store store :origin-thread-id (:id t1)}
                           {:output_id oid :stream "stdout"} (constantly false))))
            ;; Path traversal DENIED
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid output_id"
                  (invoke! {:context owner-ctx :store store :origin-thread-id (:id t1)}
                           {:output_id "../escape" :stream "stdout"} (constantly false))))
            ;; Expiry enforced at read time
            (Thread/sleep 15)
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"expired"
                  (invoke! {:context (assoc owner-ctx :tools/spill-retention-ms 5)
                            :store store :origin-thread-id (:id t1)}
                           {:output_id oid :stream "stdout"} (constantly false))))
            ;; Server DELETE thread cleans up spills AND denies deleted-owner reads
            (let [spilled2 ((:spill! to-api) owner-ctx
                            {:stdout-bytes (.getBytes "keep_me_until_delete" StandardCharsets/UTF_8)
                             :tool-name "big_tool" :call-id "c2"})
                  oid2 (:output-id spilled2)
                  req-fn (entrypoint-value :server/request)
                  del-resp (req-fn opt-ctx {:method :delete :uri (str "/v1/threads/" (:id t1)) :store store})]
              (is (= 200 (:status del-resp)))
              (let [spill-dir ((:dir-for-context to-api) owner-ctx)]
                (is (not (Files/exists (.resolve spill-dir (str oid2 ".meta.json")) nofollow-arr)))))
            ;; Neighbor DB isolation (two DBs in same dir with same thread_id & nil principal) + symlink refusal
            (let [db-b-ctx (assoc opt-ctx :threads/path (str (io/file dir "neighbor.sqlite3")))
                  store-b ((entrypoint-value :threads/store) db-b-ctx)
                  tb1 ((:create! threads) db-b-ctx store-b "Neighbor Thread 1")
                  b-owner (assoc db-b-ctx :chat/store store-b :chat/thread-id (:id tb1) :auth {:scope :client})
                  spilled-b ((:spill! to-api) b-owner
                             {:stdout-bytes (.getBytes "neighbor_secret" StandardCharsets/UTF_8)
                              :tool-name "t" :call-id "cb"})
                  a-reader (assoc opt-ctx :chat/store store :chat/thread-id (:id tb1) :auth {:scope :client})]
              ;; DB A cannot read DB B's spill even with same thread_id and nil principal
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown or expired|Access denied"
                    (invoke! {:context a-reader :store store :origin-thread-id (:id tb1)}
                             {:output_id (:output-id spilled-b) :stream "stdout"} (constantly false))))
              ;; DB A cleanup does NOT touch DB B's spill file
              ((:cleanup-threads! to-api) opt-ctx [(:id tb1)])
              (is (Files/exists (.resolve ((:dir-for-context to-api) b-owner) (str (:output-id spilled-b) ".meta.json"))
                                nofollow-arr))
              ;; Missing store fails closed on owner verification
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Access denied"
                    (invoke! {:context b-owner :store nil :origin-thread-id (:id tb1)}
                             {:output_id (:output-id spilled-b) :stream "stdout"} (constantly false))))
              ;; Thread deletion on a DB that never spilled does NOT create a tool-outputs directory
              (let [clean-db (io/file dir "never-spilled.sqlite3")
                    clean-ctx (assoc ctx :threads/path (.getPath clean-db))
                    clean-store ((entrypoint-value :threads/store) clean-ctx)
                    tc ((:create! threads) clean-ctx clean-store "Clean")
                    clean-digest (subs (fs/sha256-hex (.getPath (.getCanonicalFile clean-db))) 0 16)
                    clean-spill-dir (.toPath (io/file dir (str "tool-outputs-" clean-digest)))]
                (is (= 200 (:status ((entrypoint-value :server/request)
                                     clean-ctx {:method :delete :uri (str "/v1/threads/" (:id tc)) :store clean-store}))))
                (is (not (Files/exists clean-spill-dir nofollow-arr))
                    "Deletion cleanup must not create a tool-outputs directory when spilling was unused"))
              ;; Symlinked spill directory is refused fail-closed
              (let [sym-db (io/file dir "symlinked.sqlite3")
                    sym-ctx (assoc opt-ctx :threads/path (.getPath sym-db))
                    canon-str (.getPath (.getCanonicalFile sym-db))
                    digest (subs (fs/sha256-hex canon-str) 0 16)
                    target-dir (.toPath (io/file dir "real-target"))
                    sym-dir (.toPath (io/file dir (str "tool-outputs-" digest)))]
                (Files/createDirectories target-dir (make-array java.nio.file.attribute.FileAttribute 0))
                (Files/createSymbolicLink sym-dir target-dir (make-array java.nio.file.attribute.FileAttribute 0))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"symlink"
                      ((:dir-for-context to-api) sym-ctx)))))))))))

(deftest spill-failure-falls-back-to-standard-32kib-inline-output
  (with-cure-app
    (fn [dir {:keys [attach! entrypoint-value] :as ctx}]
      (when-not (fs/windows-os?)
        (let [tools-dir (io/file dir "ext-tools")
              tool-dir (io/file tools-dir "bigout")
              bin (io/file tool-dir "bin")]
          (io/make-parents bin)
          (spit (io/file tool-dir "README.md") "Emits N bytes of stdout.")
          (spit bin "#!/bin/sh\nhead -c \"$1\" /dev/zero\n")
          (.setExecutable bin true)
          (attach! {:target :tools/directories
                    :extends {:tools/directories {:conj (.getPath tools-dir)}}})
          ;; :threads/path ":memory:" causes spill! to fail while :tools/spill-outputs? is enabled
          (let [mem-ctx (assoc ctx
                               :tools/spill-outputs? true
                               :threads/path ":memory:")
                catalog ((entrypoint-value :chat/tools) mem-ctx)
                invoke! (get-in catalog ["bigout" :invoke!])]
            (is (fn? invoke!))
            ;; 20 KiB (> 8 KiB spill threshold, < 32 KiB inline limit): full 20 KiB returned inline
            (let [res20 (invoke! ["20480"] (constantly false))]
              (is (= "succeeded" (:status res20)))
              (is (nil? (:output_id res20)))
              (is (= 20480 (count (:stdout res20))))
              (is (false? (:stdout_truncated res20))))
            ;; 40 KiB (> 32 KiB inline limit): cleanly truncated to 32 KiB with :stdout_truncated true
            (let [res40 (invoke! ["40960"] (constantly false))]
              (is (= "succeeded" (:status res40)))
              (is (nil? (:output_id res40)))
              (is (= 32768 (count (:stdout res40))))
              (is (true? (:stdout_truncated res40))))))))))

(deftest serial-barrier-opt-in-storm-guard-and-max-turns
  (with-cure-app
    (fn [_dir {:keys [attach! entrypoint-value] :as ctx}]
      (let [store ((entrypoint-value :threads/store) ctx)
            threads (entrypoint-value :harness/threads)
            runs (entrypoint-value :harness/runs)
            counter (AtomicInteger. 0)
            barrier-order (atom [])]
        ;; Test 1: :barrier? true defers subsequent calls in the same batch as "skipped"
        (attach! {:target :chat/extensions
                  :extends
                  {:chat/extensions
                   {:assoc-unique
                    [:barrier-ext
                     {:tools (constantly
                               {"gate_tool" {:description "Barrier tool" :read-only? true :barrier? true :arguments []
                                             :invoke! (fn [_ _]
                                                        (swap! barrier-order conj :gate)
                                                        (ok-result "opened"))}
                                "after_gate" {:description "After barrier" :read-only? true :arguments []
                                              :invoke! (fn [_ _]
                                                         (swap! barrier-order conj :after)
                                                         (ok-result "ran"))}
                                "mut_tool" {:description "Mutating tool" :read-only? false
                                            :arguments [{:name "mode" :type :string :description "mode"}]
                                            :invoke! (fn [[mode] _]
                                                       (let [n (.incrementAndGet counter)]
                                                         (if (= mode "progress")
                                                           (ok-result (str "step-" n))
                                                           {:status "failed" :message "same failure" :stdout "" :stderr ""
                                                            :stdout_truncated false :stderr_truncated false})))}})}]}}} )
        (let [step (AtomicInteger. 0)]
          (attach-mock-provider!
            attach!
            (fn [_ _ _]
              (if (= 1 (.incrementAndGet step))
                {:message {:role "assistant" :content nil
                           :tool_calls [{:id "b1" :type "function" :function {:name "gate_tool" :arguments "{}"}}
                                        {:id "b2" :type "function" :function {:name "after_gate" :arguments "{}"}}]}
                 :model "mock" :finish-reason "tool_calls"}
                {:message {:role "assistant" :content "ok"}
                 :model "mock" :finish-reason "stop"})))
          (let [th ((:create! threads) ctx store "Barrier")
                {:keys [run thread]} ((:admit! runs) ctx store {:thread-id (:id th) :prompt "Go"})]
            ((:execute-run! runs) ctx store run thread {})
            (is (= [:gate] @barrier-order) "Call after :barrier? tool must not execute in same batch")
            (let [hist ((entrypoint-value :threads/history) store ((:open threads) ctx store (:id th)))
                  tool-rows (filter #(= "tool" (get-in % [:message :role])) hist)
                  statuses (mapv #(:status (json/read-str (get-in % [:message :content]) :key-fn keyword)) tool-rows)]
              (is (= ["succeeded" "skipped"] statuses)))))

        ;; Test 2: Opt-in storm guard with progress exemption (progressing calls succeed; stuck repeats withheld)
        (let [turn-idx (AtomicInteger. 0)
              withheld-events (atom [])]
          (.set counter 0)
          (attach-mock-provider!
            attach!
            (fn [_ _ _]
              (let [i (.incrementAndGet turn-idx)]
                (cond
                  (<= i 4)
                  {:message {:role "assistant" :content nil
                             :tool_calls [{:id (str "p" i) :type "function"
                                           :function {:name "mut_tool" :arguments "{\"mode\":\"progress\"}"}}]}
                   :model "mock" :finish-reason "tool_calls"}
                  (<= i 8)
                  {:message {:role "assistant" :content nil
                             :tool_calls [{:id (str "s" i) :type "function"
                                           :function {:name "mut_tool" :arguments "{\"mode\":\"stuck\"}"}}]}
                   :model "mock" :finish-reason "tool_calls"}
                  :else
                  {:message {:role "assistant" :content "stopped"}
                   :model "mock" :finish-reason "stop"}))))
          (let [storm-ctx (assoc ctx :llm/storm-guard? true :llm/storm-identical-limit 2)
                th ((:create! threads) storm-ctx store "Storm")
                {:keys [run thread]} ((:admit! runs) storm-ctx store {:thread-id (:id th) :prompt "Loop"})]
            ((:execute-run! runs) storm-ctx store run thread
             {:notify! #(when (= :tool-withheld (:type %)) (swap! withheld-events conj %))})
            ;; 4 progressing calls all executed + 2 stuck calls executed; 3rd & 4th stuck calls withheld
            (is (= 6 (.get counter)))
            (is (= 2 (count @withheld-events)))))

        ;; Test 3: Opt-in :llm/max-root-turns ceiling
        (let [turn-idx (AtomicInteger. 0)]
          (attach-mock-provider!
            attach!
            (fn [_ _ _]
              (let [i (.incrementAndGet turn-idx)]
                {:message {:role "assistant" :content nil
                           :tool_calls [{:id (str "m" i) :type "function"
                                         :function {:name "gate_tool" :arguments "{}"}}]}
                 :model "mock" :finish-reason "tool_calls"})))
          (let [cap-ctx (assoc ctx :llm/max-root-turns 2)
                th ((:create! threads) cap-ctx store "Cap")
                {:keys [run thread]} ((:admit! runs) cap-ctx store {:thread-id (:id th) :prompt "Cap"})
                ex (try ((:execute-run! runs) cap-ctx store run thread {}) nil
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex))
            (is (= :budget-exceeded (:reason (ex-data ex))))))))))

(deftest durable-shared-run-budgets-across-retry-and-concurrent-race
  (with-cure-app
    (fn [_dir {:keys [attach! entrypoint-value] :as ctx}]
      (let [store ((entrypoint-value :threads/store) ctx)
            sql (entrypoint-value :threads/sql)
            threads (entrypoint-value :harness/threads)
            runs (entrypoint-value :harness/runs)
            calls (AtomicInteger. 0)]
        ;; Provider calls :chat/reserve-inference! before each attempt (budget = 2):
        ;; Attempt 1 reserves slot 1 and throws transient failure; retry attempt 2
        ;; reuses the same run_budgets row, reserves slot 2, and succeeds.
        (attach-mock-provider!
          attach!
          (fn [pctx _ _]
            (when-let [reserve! (:chat/reserve-inference! pctx)]
              (reserve!))
            (let [n (.incrementAndGet calls)]
              (case n
                1 (throw (ex-info "transient failure" {:reason :provider}))
                2 {:message {:role "assistant" :content "ok"}
                   :model "mock" :finish-reason "stop"}
                {:message {:role "assistant" :content "extra"}
                 :model "mock" :finish-reason "stop"}))))
        (let [bctx (assoc ctx :llm/max-request-budget 2)
              th ((:create! threads) bctx store "Budget")
              {:keys [run thread]} ((:admit! runs) bctx store {:thread-id (:id th) :prompt "Original prompt"})]
          ;; Run 1 fails after reserving 1 request
          (is (thrown? clojure.lang.ExceptionInfo
                ((:execute-run! runs) bctx store run thread {})))
          ;; Retry reuses the same run_budgets row without charging idle user pause
          (let [retry-admit ((:admit! runs) bctx store {:thread-id (:id th) :retry? true
                                                        :expected-head (:head thread) :has-expected-head? true})]
            ((:execute-run! runs) bctx store (:run retry-admit) (:thread retry-admit) {})
            (is (= 2 (.get calls)))
            ;; Confirm durable run_budgets row shows used_requests=2 on the ORIGINAL root_run_id
            (let [rows (sql store false #((:query %) "SELECT root_run_id, used_requests, max_requests FROM run_budgets"))]
              (is (= 1 (count rows)))
              (is (= (:id run) (:root_run_id (first rows))))
              (is (= 2 (:used_requests (first rows))))))
          ;; Retry-child budget exhaustion cancels the active retry root run too
          (let [th-rc ((:create! threads) bctx store "Retry Child Cancel")
                admit-1 ((:admit! runs) bctx store {:thread-id (:id th-rc) :prompt "Retry child"})
                orig-root-id (get-in admit-1 [:run :id])
                _ (sql store true
                       (fn [{:keys [execute!]}]
                         (execute! "UPDATE runs SET status = 'failed' WHERE id = ?" orig-root-id)))
                admit-retry ((:admit! runs) bctx store {:thread-id (:id th-rc) :retry? true
                                                        :expected-head (get-in admit-1 [:thread :head])
                                                        :has-expected-head? true})
                retry-root-id (get-in admit-retry [:run :id])
                _ (sql store true
                       (fn [{:keys [execute!]}]
                         (execute! "UPDATE runs SET status = 'running' WHERE id = ?" retry-root-id)
                         (execute! "INSERT OR REPLACE INTO run_budgets
                                      (root_run_id, request_message_id, max_requests, used_requests,
                                       max_active_ms, active_ms, started_ms, updated_at)
                                    VALUES (?, ?, 1, 1, NULL, 0, ?, ?)"
                                   orig-root-id (get-in admit-1 [:run :request-message-id])
                                   (System/currentTimeMillis) (str (java.time.Instant/now)))))
                child-th ((:create! threads) bctx store "Child Thread")
                child-admit ((:admit! runs) bctx store {:thread-id (:id child-th) :prompt "Subtask"})
                ex (try ((:execute-run! runs) bctx store (:run child-admit) (:thread child-admit)
                         {:subagent-meta {:root-run-id retry-root-id
                                          :budget-root-id orig-root-id
                                          :root-thread-id (:id th-rc)}})
                        nil
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex))
            (is (= :budget-exceeded (:reason (ex-data ex))))
            (is (contains? #{"cancelling" "stopped" "cancelled"}
                           (:status ((:get runs) bctx store retry-root-id)))
                "Exhausting shared budget in a retry child must cancel the active retry root run")))

        ;; Concurrent last-slot race: 2 threads race on a budget with 1 remaining slot -> strictly 1 wins!
        (let [th2 ((:create! threads) ctx store "Race")
              {:keys [run]} ((:admit! runs) ctx store {:thread-id (:id th2) :prompt "Race"})
              _ (sql store true
                     (fn [{:keys [execute!]}]
                       (execute! "INSERT OR REPLACE INTO run_budgets
                                    (root_run_id, request_message_id, max_requests, used_requests,
                                     max_active_ms, active_ms, started_ms, updated_at)
                                  VALUES (?, NULL, 1, 0, NULL, 0, ?, ?)"
                                 (:id run) (System/currentTimeMillis) (str (java.time.Instant/now)))))
              latch (CountDownLatch. 1)
              pool (Executors/newFixedThreadPool 2)
              worker (fn []
                       (.await latch 5 TimeUnit/SECONDS)
                       (try
                         (sql store true
                              (fn [{:keys [query]}]
                                (if (first (query "UPDATE run_budgets
                                                      SET used_requests = used_requests + 1
                                                    WHERE root_run_id = ?
                                                      AND (max_requests IS NULL OR used_requests < max_requests)
                                                   RETURNING used_requests"
                                                  (:id run)))
                                  :won
                                  :exhausted)))
                         (catch Throwable _ :exhausted)))]
          (try
            (let [f1 (.submit pool ^Callable worker)
                  f2 (.submit pool ^Callable worker)]
              (.countDown latch)
              (let [results (sort [(.get f1 5 TimeUnit/SECONDS) (.get f2 5 TimeUnit/SECONDS)])]
                (is (= [:exhausted :won] results) "Strictly 1 concurrent worker may claim the final slot")))
            (finally (.shutdownNow pool))))))))

(deftest live-self-modification-define-reload-detach-extensions
  (with-cure-app
    (fn [_dir {:keys [attach! define-plugin! reload-plugin-source! detach-plugin! entrypoint-value] :as ctx}]
      (let [store ((entrypoint-value :threads/store) ctx)
            threads (entrypoint-value :harness/threads)
            req-fn (entrypoint-value :server/request)
            seen-sys (atom [])
            seen-hooks (atom [])
            plugin-src (fn [ver]
                         (str "{:target :chat/extensions\n"
                              " :extends {:chat/extensions\n"
                              "           {:assoc-unique\n"
                              "            [:dynamic-mod\n"
                              "             {:tools (constantly\n"
                              "                       {\"dyn_tool\" {:description \"Dynamic v" ver "\" :read-only? true :arguments []\n"
                              "                                     :invoke! (fn [_ _] {:status \"succeeded\" :stdout \"v" ver "\" :stderr \"\"\n"
                              "                                                         :stdout_truncated false :stderr_truncated false})}})\n"
                              "              :request-context (fn [_] [{:id \"dyn-ctx\" :class :mandatory :priority 1 :text \"DYN-V" ver "\"}])}]}}}"))]
        (attach-mock-provider!
          attach!
          (fn [_ msgs _]
            (swap! seen-sys conj (:content (first msgs)))
            {:message {:role "assistant" :content "done"}
             :model "mock" :finish-reason "stop"}))
        ;; 1. Dynamically define a new plugin via Cordis define-plugin!
        (define-plugin! "cordis/plugins/dynamic-mod" (plugin-src 1))
        (is (contains? ((get-in (entrypoint-value :chat/extensions) [:dynamic-mod :tools]) ctx) "dyn_tool"))
        ;; Also verify opt-in :on-first-turn! fires once on opening turn, skips duplicates & budgeted runs,
        ;; and still fires when budget settings are disabled (0 / false).
        (attach! {:target :chat/extensions
                  :extends {:chat/extensions
                            {:assoc-unique
                             [:hook-spy
                              {:on-first-turn! (fn [{:keys [thread-id prompt]}]
                                                 (swap! seen-hooks conj [thread-id prompt]))}]}}})
        (let [th1 ((:create! threads) ctx store "T1")
              r1 (req-fn ctx {:method :post :uri (str "/v1/threads/" (:id th1) "/runs")
                              :store store :headers {"idempotency-key" "k1"}
                              :body (json/write-str {:prompt "Hello dynamic" :sync true})})
              r1-dup (req-fn ctx {:method :post :uri (str "/v1/threads/" (:id th1) "/runs")
                                  :store store :headers {"idempotency-key" "k1"}
                                  :body (json/write-str {:prompt "Hello dynamic" :sync true})})
              ;; Follow-up run on existing thread omitting expected-head must NOT re-fire :on-first-turn!
              r1-follow (req-fn ctx {:method :post :uri (str "/v1/threads/" (:id th1) "/runs")
                                     :store store
                                     :body (json/write-str {:prompt "Follow-up without expected-head" :sync true})})
              th2 ((:create! threads) ctx store "T2 Budgeted")
              r2 (req-fn (assoc ctx :llm/max-request-budget 3)
                         {:method :post :uri (str "/v1/threads/" (:id th2) "/runs")
                          :store store :body (json/write-str {:prompt "Budgeted" :sync true})})
              th2z ((:create! threads) ctx store "T2 Budget Zero")
              r2z (req-fn (assoc ctx :llm/max-request-budget 0 :llm/max-active-ms false)
                          {:method :post :uri (str "/v1/threads/" (:id th2z) "/runs")
                           :store store :body (json/write-str {:prompt "Zero budget" :sync true})})
              th2f ((:create! threads) ctx store "T2 Budget False")
              r2f (req-fn (assoc ctx :llm/max-request-budget false :llm/max-active-ms 0)
                          {:method :post :uri (str "/v1/threads/" (:id th2f) "/runs")
                           :store store :body (json/write-str {:prompt "False budget" :sync true})})]
          (is (= 200 (:status r1)))
          (is (= 202 (:status r1-dup)))
          (is (= 200 (:status r1-follow)))
          (is (= 200 (:status r2)))
          (is (= 200 (:status r2z)))
          (is (= 200 (:status r2f)))
          (is (= [[(:id th1) "Hello dynamic"]
                  [(:id th2z) "Zero budget"]
                  [(:id th2f) "False budget"]]
                 @seen-hooks)
              ":on-first-turn! fires when prior head is nil unless positive budget is configured (0/false do not suppress)")
          (is (str/includes? (first @seen-sys) "DYN-V1")))
        ;; 2. Live-reload plugin source -> v2 takes effect immediately
        (reload-plugin-source! "cordis/plugins/dynamic-mod" (plugin-src 2))
        (let [th3 ((:create! threads) ctx store "T3")]
          (is (= 200 (:status (req-fn ctx {:method :post :uri (str "/v1/threads/" (:id th3) "/runs")
                                           :store store :body (json/write-str {:prompt "After reload" :sync true})}))))
          (is (str/includes? (last @seen-sys) "DYN-V2")))
        ;; 3. Detach plugin -> cleanly removed with zero residual tool/context
        (detach-plugin! "cordis/plugins/dynamic-mod")
        (is (not (contains? (entrypoint-value :chat/extensions) :dynamic-mod)))
        (let [th4 ((:create! threads) ctx store "T4")]
          (is (= 200 (:status (req-fn ctx {:method :post :uri (str "/v1/threads/" (:id th4) "/runs")
                                           :store store :body (json/write-str {:prompt "After detach" :sync true})}))))
          (is (not (str/includes? (or (last @seen-sys) "") "DYN-V"))))))))
