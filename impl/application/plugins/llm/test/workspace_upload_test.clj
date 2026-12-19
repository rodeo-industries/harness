(ns workspace-upload-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cordis :as cordis]
            [cordis.workspace :as workspace]
            [harness-test :as h])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute FileTime]
           [java.time Instant]
           [java.util Base64 UUID]))

(defn- ws-app
  ([dir] (ws-app dir {} []))
  ([dir opts extra-plugins]
   (let [ws-dir (or (:workspace-dir opts) (io/file dir "workspace"))
         ws-root (workspace/ensure-workspace-root! (.getAbsolutePath ws-dir))
         db-path (str (io/file dir "workspace-test.sqlite3"))
         settings (merge {:threads/path db-path} (:settings opts))
         host-config (merge {:workspace/root ws-root} (:host-config opts))
         {:keys [register-entrypoint register-plugin! attach! entrypoint-value] :as app}
         (cordis/application {:plugin-path h/plugin-path :host-config host-config})]
     (register-entrypoint :app/run (constantly 0))
     (register-entrypoint :workspace/root ws-root {:accepts? string? :unmodifiable true})
     (register-entrypoint :workspace/config {:root ws-root :writable? true :effect-class :workspace-direct}
                          {:accepts? map? :unmodifiable true})
     (doseq [id (concat ["settings" "llm/libraries" "llm/common" "llm/provider" "llm/provider/openai"
                         "llm/sqlite" "llm/sandbox" "llm/events" "llm/threads" "llm/runs"
                         "llm/attachments" "llm/server" "llm/subagents"]
                        extra-plugins)]
       (register-plugin! (str "cordis/plugins/" id)))
     (attach! {:target :settings/get
               :transform (constantly (fn [_] (merge (entrypoint-value :settings/defaults) settings)))})
     (assoc app :workspace/root ws-root :workspace/dir (io/file ws-root)))))

(defn- req [app m]
  (((:entrypoint-value app) :server/request) app m))

(deftest launch-workspace-pinned-and-immune-to-mutable-settings
  (h/with-temp-dir
    (fn [dir]
      (let [decoy (io/file dir "decoy-uploads")
            _ (.mkdirs decoy)
            app (ws-app dir {:settings {:workspace/root (.getAbsolutePath decoy)
                                        :documents/uploads (.getAbsolutePath decoy)}} [])
            ep (:entrypoint-value app)
            resolved-root (.toFile ((ep :attachments/workspace-root) app))]
        (is (= (.getCanonicalPath (:workspace/dir app)) (.getCanonicalPath resolved-root))
            "Mutable settings must NEVER override launch-pinned :workspace/root")
        (is (thrown? clojure.lang.ExceptionInfo
                     ((:attach! app) {:target :workspace/root :transform (constantly (.getAbsolutePath decoy))}))
            ":workspace/root entrypoint must be unmodifiable")))))

(deftest plugin-unload-and-reload-leave-workspace-files-intact
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [reload-plugin! detach-plugin! register-plugin! entrypoint-value] :as app}
            (ws-app dir {} ["llm/tools"])
            up1 (req app {:method :post :uri "/v1/workspace/files"
                          :headers {"X-Workspace-Path" "contracts/nda.txt"
                                    "Content-Type" "text/plain"}
                          :body (.getBytes "Confidential NDA v1" "UTF-8")})
            uuid1 (get-in up1 [:json :uuid])
            disk-file (io/file (:workspace/dir app) "contracts/nda.txt")]
        (is (= 201 (:status up1)))
        (is (.isFile disk-file))
        (is (= "Confidential NDA v1" (slurp disk-file :encoding "UTF-8")))
        (testing "reloading llm/attachments preserves disk file and DB metadata"
          (reload-plugin! "cordis/plugins/llm/attachments")
          (is (.isFile disk-file))
          (is (= "Confidential NDA v1" (slurp disk-file :encoding "UTF-8")))
          (let [dl (req app {:method :get :uri (str "/v1/workspace/files/" uuid1 "/content")})]
            (is (= 200 (:status dl)))
            (is (= "Confidential NDA v1" (slurp (:body dl) :encoding "UTF-8")))))
        (testing "detaching llm/server and llm/attachments leaves concrete workspace files untouched on disk"
          (detach-plugin! "cordis/plugins/llm/server")
          (detach-plugin! "cordis/plugins/llm/attachments")
          (is (.isFile disk-file) "Detaching plugins must NEVER delete workspace files")
          (is (= "Confidential NDA v1" (slurp disk-file :encoding "UTF-8")))
          ;; Re-registering plugins restores full API access to the existing files
          (register-plugin! "cordis/plugins/llm/attachments")
          (register-plugin! "cordis/plugins/llm/server")
          (let [dl (req app {:method :get :uri (str "/v1/workspace/files/" uuid1 "/content")})
                listed (req app {:method :get :uri "/v1/workspace/files"})]
            (is (= 200 (:status dl)))
            (is (= "Confidential NDA v1" (slurp (:body dl) :encoding "UTF-8")))
            (is (= 1 (get-in listed [:json :total])))
            (is (= "contracts/nda.txt" (get-in listed [:json :files 0 :path])))))))))

(deftest direct-upload-human-readable-paths-collision-suffixing-and-windows-reserved-rejection
  (h/with-temp-dir
    (fn [dir]
      (let [app (ws-app dir)
            ws-dir (:workspace/dir app)]
        (testing "binary ?path= and X-Workspace-Path uploads land at human-readable paths"
          (let [r1 (req app {:method :post :uri "/v1/workspace/files?path=briefs%2FExhibit%20A.txt"
                             :headers {"Content-Type" "text/plain"}
                             :body (.getBytes "Exhibit A text" "UTF-8")})
                r2 (req app {:method :post :uri "/v1/workspace/files"
                             :headers {"Content-Type" "text/markdown"
                                       "X-Workspace-Path" "briefs/summary.md"}
                             :body (.getBytes "Markdown payload" "UTF-8")})]
            (is (= 201 (:status r1)))
            (is (= "briefs/Exhibit A.txt" (get-in r1 [:json :path])))
            (is (.isFile (io/file ws-dir "briefs/Exhibit A.txt")))
            (is (= 201 (:status r2)))
            (is (= "briefs/summary.md" (get-in r2 [:json :path])))
            (is (= "Markdown payload" (slurp (io/file ws-dir "briefs/summary.md") :encoding "UTF-8")))))

        (testing "case-insensitive collision suffixing preserves extension and avoids overwrites"
          (let [u1 (req app {:method :post :uri "/v1/workspace/files?filename=Report.md"
                             :body (.getBytes "v1" "UTF-8")})
                u2 (req app {:method :post :uri "/v1/workspace/files?filename=report.md"
                             :body (.getBytes "v2" "UTF-8")})
                u3 (req app {:method :post :uri "/v1/workspace/files?filename=REPORT.MD"
                             :body (.getBytes "v3" "UTF-8")})]
            (is (= "Report.md" (get-in u1 [:json :path])))
            (is (= "report-2.md" (get-in u2 [:json :path])))
            (is (= "REPORT-3.MD" (get-in u3 [:json :path])))
            (is (= "v1" (slurp (io/file ws-dir "Report.md") :encoding "UTF-8")))
            (is (= "v2" (slurp (io/file ws-dir "report-2.md") :encoding "UTF-8")))
            (is (= "v3" (slurp (io/file ws-dir "REPORT-3.MD") :encoding "UTF-8")))
            (testing "overwrite=true updates in place and preserves UUID"
              (let [u1-over (req app {:method :post :uri "/v1/workspace/files?filename=Report.md&overwrite=true"
                                      :body (.getBytes "v1-updated" "UTF-8")})]
                (is (= 201 (:status u1-over)))
                (is (= (get-in u1 [:json :uuid]) (get-in u1-over [:json :uuid])))
                (is (= "v1-updated" (slurp (io/file ws-dir "Report.md") :encoding "UTF-8")))))))

        (testing "Windows reserved names, illegal chars, traversal, and internal prefixes are rejected with 400"
          (doseq [bad ["CON" "CON.txt" "PRN" "AUX" "NUL" "COM1" "LPT9.pdf"
                       "trailing." "dir /file.txt" "a<b.txt" "a:b.txt" "a?b.txt"
                       "../escape.txt" "sub/../escape.txt" "sub\\win.txt" "/abs.txt"
                       ".cordis-meta" ".edit.lock" ".search-index" ".tmp-123"]]
            (let [r (req app {:method :post :uri "/v1/workspace/files"
                              :headers {"X-Workspace-Path" bad}
                              :body (.getBytes "x" "UTF-8")})]
              (is (= 400 (:status r)) (str "Expected 400 for " (pr-str bad))))))))))

(deftest global-cross-thread-read-attach-subagent-and-delete
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (ws-app dir)
            store ((entrypoint-value :threads/store) app)
            seen-subagent-docs (atom nil)
            _ (attach! {:target :llm/complete!
                        :transform (constantly
                                     (fn [ctx _ _emit!]
                                       (when (> (:chat/thread-id ctx) 2)
                                         (reset! seen-subagent-docs (:chat/documents ctx)))
                                       {:message {:role "assistant" :content "Ack"}}))})
            t1 (get-in (req app {:method :post :uri "/v1/threads" :body {:title "Thread 1"}}) [:json :thread :id])
            t2 (get-in (req app {:method :post :uri "/v1/threads" :body {:title "Thread 2"}}) [:json :thread :id])
            up (req app {:method :post :uri "/v1/workspace/files?path=shared%2Fmemo.txt"
                         :body (.getBytes "Initial memo" "UTF-8")})
            uuid (get-in up [:json :uuid])]
        (is (= 201 (:status up)))
        ;; Attach to thread 1 by UUID and thread 2 by relative path
        (let [r1 (req app {:method :post :uri (str "/v1/threads/" t1 "/runs")
                           :body {:prompt "Check memo" :attachments [uuid] :sync true}})
              r2 (req app {:method :post :uri (str "/v1/threads/" t2 "/runs")
                           :body {:prompt "Also check memo" :attachments ["shared/memo.txt"] :sync true}})]
          (is (= 200 (:status r1)))
          (is (= 200 (:status r2)))
          (is (= {:uuid uuid :name "memo.txt" :path "shared/memo.txt"}
                 (get-in r1 [:json :view :messages 0 :attachments 0])))
          (is (= {:uuid uuid :name "memo.txt" :path "shared/memo.txt"}
                 (get-in r2 [:json :view :messages 0 :attachments 0]))))
        ;; Edit directly on disk -> live byte-size & content update immediately
        (spit (io/file (:workspace/dir app) "shared/memo.txt") "Updated memo content on disk!")
        (let [dl (req app {:method :get :uri (str "/v1/workspace/files/" uuid "/content")})]
          (is (= 200 (:status dl)))
          (is (= "Updated memo content on disk!" (slurp (:body dl) :encoding "UTF-8")))
          (is (= (str (count "Updated memo content on disk!"))
                 (get-in dl [:headers "content-length"]))))
        ;; Subagent can receive global workspace file by relative path even when not in parent :chat/documents
        (let [runs (entrypoint-value :harness/runs)
              sup (entrypoint-value :subagent/supervisor)
              {:keys [run thread]} ((:admit! runs) app store {:thread-id t1 :prompt "Delegate"})
              site {:context app :store store :origin-thread-id t1
                    :parent-run-id (:id run) :assistant-message-id (:head thread) :tool-call-id "tc-ws"}
              inv ((:spawn! sup) site {:task "Inspect shared memo" :attachments ["shared/memo.txt"]})]
          ((:await sup) site {:invocation-ids [(:invocation-id inv)] :timeout-ms 5000} (constantly false))
          (is (contains? @seen-subagent-docs uuid))
          (is (= "shared/memo.txt" (get-in @seen-subagent-docs [uuid :path]))))
        ;; Delete removes file globally from disk and DB
        (let [del (req app {:method :delete :uri (str "/v1/workspace/files/" uuid)})]
          (is (= 200 (:status del)))
          (is (not (.exists (io/file (:workspace/dir app) "shared/memo.txt"))))
          (is (= 404 (:status (req app {:method :get :uri (str "/v1/workspace/files/" uuid "/content")})))))))))

(deftest lazy-indexing-of-direct-disk-files-and-hidden-symlink-filtering
  (h/with-temp-dir
    (fn [dir]
      (let [app (ws-app dir)
            ws-dir (:workspace/dir app)
            outside (io/file dir "outside-secret.txt")]
        (spit outside "secret outside workspace")
        ;; Write regular files directly on disk (bypassing upload API)
        (let [f1 (io/file ws-dir "alpha.txt")
              f2 (io/file ws-dir "direct/beta.md")
              f3 (io/file ws-dir "direct/gamma.txt")
              hidden1 (io/file ws-dir ".cordis-internal")
              hidden2 (io/file ws-dir ".edit.lock")
              hidden3 (io/file ws-dir ".tmp-orphan")]
          (io/make-parents f2)
          (spit f1 "Alpha bytes")
          (spit f2 "Beta markdown")
          (spit f3 "Gamma bytes")
          (spit hidden1 "ignore me")
          (spit hidden2 "ignore lock")
          (spit hidden3 "ignore tmp")
          (when (contains? (.supportedFileAttributeViews (.getFileSystem (.toPath ws-dir))) "posix")
            (Files/createSymbolicLink (.toPath (io/file ws-dir "escape-link.txt"))
                                      (.toPath outside)
                                      (make-array FileAttribute 0)))
          (testing "GET /v1/workspace/files lazily indexes regular files, skips dotfiles & symlinks, and paginates"
            (let [p1 (req app {:method :get :uri "/v1/workspace/files?limit=2&offset=0"})
                  p2 (req app {:method :get :uri "/v1/workspace/files?limit=2&offset=2"})
                  prefixed (req app {:method :get :uri "/v1/workspace/files?prefix=direct/"})]
              (is (= 200 (:status p1)))
              (is (= 3 (get-in p1 [:json :total])))
              (is (= 2 (get-in p1 [:json :next-offset])))
              (is (= ["alpha.txt" "direct/beta.md"] (mapv :path (get-in p1 [:json :files]))))
              (is (every? #(= "" (:sha256 %)) (get-in p1 [:json :files]))
                  "list-files lazily registers untracked files without eager full-file SHA-256 hashing")
              (is (= 200 (:status p2)))
              (is (nil? (get-in p2 [:json :next-offset])))
              (is (= ["direct/gamma.txt"] (mapv :path (get-in p2 [:json :files]))))
              (is (= 2 (get-in prefixed [:json :total])))
              (is (= ["direct/beta.md" "direct/gamma.txt"] (mapv :path (get-in prefixed [:json :files]))))))

          (testing "direct content lookup by path lazily indexes brand-new file and rejects symlinks"
            (let [f4 (io/file ws-dir "fresh/on-disk.txt")]
              (io/make-parents f4)
              (spit f4 "Created by tool on disk")
              (let [dl (req app {:method :get :uri "/v1/workspace/files/content?path=fresh%2Fon-disk.txt"})]
                (is (= 200 (:status dl)))
                (is (= "Created by tool on disk" (slurp (:body dl) :encoding "UTF-8"))))
              (let [listed (req app {:method :get :uri "/v1/workspace/files?prefix=fresh/"})
                    u (get-in listed [:json :files 0 :uuid])]
                (is (string? u))
                (is (= 200 (:status (req app {:method :get :uri (str "/v1/workspace/files/" u "/content")})))))
              (when (contains? (.supportedFileAttributeViews (.getFileSystem (.toPath ws-dir))) "posix")
                (let [sym-resp (req app {:method :get :uri "/v1/workspace/files/content?path=escape-link.txt"})]
                  (is (= 403 (:status sym-resp)))))))

          (testing "files deleted directly from disk are omitted from listing and return 404"
            (let [before (req app {:method :get :uri "/v1/workspace/files?prefix=alpha"})
                  alpha-uuid (get-in before [:json :files 0 :uuid])]
              (.delete f1)
              (let [after (req app {:method :get :uri "/v1/workspace/files?prefix=alpha"})]
                (is (= 0 (get-in after [:json :total])))
                (is (= 404 (:status (req app {:method :get :uri (str "/v1/workspace/files/" alpha-uuid "/content")}))))))))))))

(deftest workspace-meta-binds-store-and-rejects-different-workspace
  (h/with-temp-dir
    (fn [dir]
      (let [ws1 (io/file dir "ws-one")
            ws2 (io/file dir "ws-two")
            app1 (ws-app dir {:workspace-dir ws1} [])
            ep1 (:entrypoint-value app1)
            store1 ((ep1 :threads/store) app1)
            _ (is (string? store1))
            ;; Reopening with the same workspace root succeeds.
            app1-again (ws-app dir {:workspace-dir ws1} [])
            store1-again (((:entrypoint-value app1-again) :threads/store) app1-again)
            _ (is (= store1 store1-again))
            ;; Opening the same conversation DB with a different workspace root fails closed.
            app2 (ws-app dir {:workspace-dir ws2} [])
            err (try
                  (((:entrypoint-value app2) :threads/store) app2)
                  nil
                  (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= :workspace-mismatch (:reason err)))
        (is (= (workspace/canonicalize-path ws1) (:expected err)))
        (is (= (workspace/canonicalize-path ws2) (:actual err)))))))

(deftest append-node-resolves-canonical-uuid-on-concurrent-lazy-index-conflict
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (ws-app dir)
            store ((ep :threads/store) app)
            up (req app {:method :post :uri "/v1/workspace/files?path=shared%2Fdoc.txt"
                         :body (.getBytes "Indexed first" "UTF-8")})
            canonical-uuid (get-in up [:json :uuid])
            stale-uuid (str (UUID/randomUUID))
            thread ((ep :threads/new!) store "Concurrent lazy index")
            appended ((ep :threads/append!) store thread
                      {:message {:role "user" :content "Attach raced doc"}
                       :attachments [{:uuid stale-uuid :path "shared/doc.txt" :name "doc.txt"}]})
            hist ((ep :threads/history) store appended)]
        (is (= 1 (count hist)))
        (is (= [{:uuid canonical-uuid :name "doc.txt" :path "shared/doc.txt"
                 :content_type "text/plain; charset=utf-8" :byte_size 13}]
               (:attachments (first hist))))))))

(deftest stale-db-row-reclaimed-overwrite-rollback-and-live-checksum-refresh
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (ws-app dir)
            store ((ep :threads/store) app)
            sql (ep :threads/sql)
            attachments (ep :harness/attachments)
            ws-dir (:workspace/dir app)]
        (testing "re-uploading a file deleted directly on disk reclaims stale DB row instead of suffixing -2"
          (let [u1 (req app {:method :post :uri "/v1/workspace/files?filename=Report.md"
                             :body (.getBytes "v1" "UTF-8")})
                uuid1 (get-in u1 [:json :uuid])
                report-file (io/file ws-dir "Report.md")]
            (is (= "Report.md" (get-in u1 [:json :path])))
            (.delete report-file)
            (let [u2 (req app {:method :post :uri "/v1/workspace/files?filename=Report.md"
                               :body (.getBytes "v2" "UTF-8")})
                  uuid2 (get-in u2 [:json :uuid])]
              (is (= 201 (:status u2)))
              (is (= "Report.md" (get-in u2 [:json :path])))
              (is (not= uuid1 uuid2))
              (is (= "v2" (slurp report-file :encoding "UTF-8")))
              (is (empty? (sql store false (fn [{:keys [query]}]
                                             (query "SELECT uuid FROM workspace_files WHERE uuid = ?" uuid1))))))))

        (testing "resolve-file refreshes sha256 and size_bytes after same-size and size-changing direct edits"
          (let [up (req app {:method :post :uri "/v1/workspace/files?filename=live.txt"
                             :body (.getBytes "abc" "UTF-8")})
                uuid (get-in up [:json :uuid])
                sha-abc (get-in up [:json :sha256])
                live-file (io/file ws-dir "live.txt")]
            ;; Same-size direct edit with newer mtime must recompute sha256 and persist to DB.
            (spit live-file "xyz" :encoding "UTF-8")
            (Files/setLastModifiedTime (.toPath live-file) (FileTime/from (.plusSeconds (Instant/now) 5)))
            (let [resolved ((:resolve-file attachments) app store uuid)
                  db-row (first (sql store false (fn [{:keys [query]}]
                                                   (query "SELECT size_bytes, sha256 FROM workspace_files WHERE uuid = ?" uuid))))]
              (is (= 3 (:byte-size resolved) (:size_bytes db-row)))
              (is (not= sha-abc (:sha256 resolved)))
              (is (= (:sha256 resolved) (:sha256 db-row))))
            ;; Different-size direct edit also recomputes size_bytes and sha256.
            (spit live-file "longer direct edit" :encoding "UTF-8")
            (let [resolved2 ((:resolve-file attachments) app store uuid)
                  db-row2 (first (sql store false (fn [{:keys [query]}]
                                                    (query "SELECT size_bytes, sha256 FROM workspace_files WHERE uuid = ?" uuid))))]
              (is (= (count "longer direct edit") (:byte-size resolved2) (:size_bytes db-row2)))
              (is (= (:sha256 resolved2) (:sha256 db-row2))))))

        (testing "overwrite upload rolls back disk and cleans .tmp-*/.bak-* on SQLite failure"
          (let [up (req app {:method :post :uri "/v1/workspace/files?filename=precious.txt"
                             :body (.getBytes "Original precious bytes" "UTF-8")})
                uuid (get-in up [:json :uuid])
                precious (io/file ws-dir "precious.txt")
                fail-next? (atom true)]
            (is (= 201 (:status up)))
            (attach! {:target :threads/sql
                      :transform (fn [orig]
                                   (fn [s write? f]
                                     (orig s write?
                                           (fn [tx]
                                             (let [res (f tx)]
                                               (when (and write? (compare-and-set! fail-next? true false))
                                                 (throw (ex-info "Simulated SQLite commit failure" {:reason :unavailable})))
                                               res)))))})
            (let [failed (req app {:method :post :uri "/v1/workspace/files?filename=precious.txt&overwrite=true"
                                   :body (.getBytes "Updated bytes" "UTF-8")})]
              (is (= 503 (:status failed)))
              (is (= "Original precious bytes" (slurp precious :encoding "UTF-8")))
              (is (not-any? #(or (str/starts-with? % ".tmp-") (str/starts-with? % ".bak-")) (.list ws-dir)))
              (let [reconciled ((:resolve-file attachments) app store uuid)]
                (is (= (count "Original precious bytes") (:byte-size reconciled)))))))))))

(deftest strict-overwrite-validation
  (h/with-temp-dir
    (fn [dir]
      (let [app (ws-app dir {} ["llm/tools" "llm/core-utilities"])
            ws-dir (:workspace/dir app)
            u1 (req app {:method :post :uri "/v1/workspace/files?path=strict.txt"
                         :headers {"Content-Type" "text/plain"}
                         :body (.getBytes "First version" "UTF-8")})]
        (is (= 201 (:status u1)))
        (testing "invalid overwrite header/query values return 400"
          (is (= 400 (:status (req app {:method :post :uri "/v1/workspace/files?filename=strict.txt&overwrite=nope"
                                        :body (.getBytes "No" "UTF-8")}))))
          (is (= 400 (:status (req app {:method :post :uri "/v1/workspace/files?filename=strict.txt"
                                        :headers {"X-Overwrite" "nope"}
                                        :body (.getBytes "No" "UTF-8")}))))
          (is (= "First version" (slurp (io/file ws-dir "strict.txt") :encoding "UTF-8"))))
        (testing "overwrite=false does not overwrite and creates strict-2.txt"
          (let [u2 (req app {:method :post :uri "/v1/workspace/files?path=strict.txt&overwrite=false"
                             :headers {"Content-Type" "text/plain"}
                             :body (.getBytes "Second copy" "UTF-8")})]
            (is (= 201 (:status u2)))
            (is (= "strict-2.txt" (get-in u2 [:json :path])))
            (is (= "First version" (slurp (io/file ws-dir "strict.txt") :encoding "UTF-8")))))))))

(deftest settings-selected-store-cannot-overlap-workspace
  (h/with-temp-dir
    (fn [dir]
      (let [ws-dir (io/file dir "workspace")
            bad-db (io/file ws-dir "nested" "conversations.sqlite3")]
        (testing "settings-selected :threads/path inside workspace is rejected before creating file"
          (let [app (ws-app dir {:workspace-dir ws-dir
                                 :settings {:threads/path (.getAbsolutePath bad-db)}} [])
                ep (:entrypoint-value app)
                err (try
                      ((ep :threads/store) app)
                      nil
                      (catch clojure.lang.ExceptionInfo e (ex-data e)))]
            (is (= :invalid-workspace (:reason err)))
            (is (not (.exists bad-db)))))))))

(deftest subagent-replay-survives-delete
  (h/with-temp-dir
    (fn [dir]
      (testing "subagent spawn! idempotent replay succeeds after attached global workspace file is deleted"
        (let [sub-dir (io/file dir "subagent-replay")
              _ (.mkdirs sub-dir)
              {:keys [attach! close! entrypoint-value] :as app} (ws-app sub-dir)
              store ((entrypoint-value :threads/store) app)
              _ (attach! {:target :llm/complete!
                          :transform (constantly (constantly {:message {:role "assistant" :content "Done"}}))})
              tid (get-in (req app {:method :post :uri "/v1/threads" :body {:title "Subagent Replay"}})
                          [:json :thread :id])
              up (req app {:method :post :uri "/v1/workspace/files?path=sub%2Fephemeral.txt"
                           :body (.getBytes "Subagent input" "UTF-8")})
              uuid (get-in up [:json :uuid])
              runs (entrypoint-value :harness/runs)
              sup (entrypoint-value :subagent/supervisor)
              {:keys [run thread]} ((:admit! runs) app store {:thread-id tid :prompt "Parent"})
              site {:context app :store store :origin-thread-id tid
                    :parent-run-id (:id run) :assistant-message-id (:head thread) :tool-call-id "tc-replay-del"}]
          (try
            (let [inv1 ((:spawn! sup) site {:task "Check ephemeral file" :attachments ["sub/ephemeral.txt"]})]
              ((:await sup) site {:invocation-ids [(:invocation-id inv1)] :timeout-ms 5000} (constantly false))
              (is (= 200 (:status (req app {:method :delete :uri (str "/v1/workspace/files/" uuid)}))))
              (let [inv2 ((:spawn! sup) site {:task "Check ephemeral file" :attachments ["sub/ephemeral.txt"]})]
                (is (true? (:duplicate inv2)))
                (is (= (:invocation-id inv1) (:invocation-id inv2)))))
            (finally
              (close!))))))))

(deftest transactional-delete-rollback-whitespace-rejection-and-missing-backup-error
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach! close!] :as app} (ws-app dir)
            store ((ep :threads/store) app)
            sql (ep :threads/sql)
            attachments (ep :harness/attachments)
            ws-dir (:workspace/dir app)]
        (try
          (testing "leading/trailing whitespace in ?path= or resolve-file ref is rejected with 400"
            (let [up (req app {:method :post :uri "/v1/workspace/files?filename=report.txt"
                               :body (.getBytes "clean report" "UTF-8")})]
              (is (= 201 (:status up)))
              (is (= 400 (:status (req app {:method :get :uri "/v1/workspace/files/content?path=%20report.txt"}))))
              (is (= 400 (:status (req app {:method :get :uri "/v1/workspace/files/content?path=report.txt%20"}))))
              (is (= :bad-request (try ((:resolve-file attachments) app store " report.txt")
                                       nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
              (is (= :bad-request (try ((:resolve-file attachments) app store {:path " report.txt"})
                                       nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))))

          (testing "delete-file! rolls back disk removal when SQLite DELETE fails"
            (let [up (req app {:method :post :uri "/v1/workspace/files?filename=keep-me.txt"
                               :body (.getBytes "Must survive failed delete" "UTF-8")})
                  uuid (get-in up [:json :uuid])
                  disk-file (io/file ws-dir "keep-me.txt")
                  fail-delete? (atom true)
                  h-fail (attach! {:target :threads/sql
                                   :transform (fn [orig]
                                                (fn [s write? f]
                                                  (orig s write?
                                                        (fn [tx]
                                                          (let [res (f tx)]
                                                            (when (and write? (compare-and-set! fail-delete? true false))
                                                              (throw (ex-info "Simulated delete DB error" {:reason :unavailable})))
                                                            res)))))})]
              (try
                (is (= 503 (:status (req app {:method :delete :uri (str "/v1/workspace/files/" uuid)}))))
                (is (.isFile disk-file) "Disk file must be restored when SQLite DELETE rolls back")
                (is (= "Must survive failed delete" (slurp disk-file :encoding "UTF-8")))
                (is (not-any? #(str/starts-with? % ".tmp-del-") (.list ws-dir)))
                (finally ((:detach! app) h-fail)))))

          (testing "path-based delete-file! removes concurrently registered DB row inside per-dest lock"
            (let [untracked (io/file ws-dir "raced-delete.txt")
                  _ (spit untracked "raced bytes" :encoding "UTF-8")
                  ;; Simulate a concurrent registration landing between initial read and lock acquisition:
                  ;; wrap :threads/sql so the first read returns no row, while the in-lock read sees the row.
                  _ (is (some? ((:resolve-file attachments) app store "raced-delete.txt")))
                  first-read? (atom true)
                  h-race (attach! {:target :threads/sql
                                   :transform (fn [orig]
                                                (fn [s write? f]
                                                  (if (and (not write?) (compare-and-set! first-read? true false))
                                                    nil
                                                    (orig s write? f))))})]
              (try
                (let [del ((:delete-file! attachments) app store {:path "raced-delete.txt"})]
                  (is (true? (:deleted del)))
                  (is (string? (:uuid del)))
                  (is (not (.exists untracked)))
                  (is (empty? (sql store false (fn [{:keys [query]}]
                                                 (query "SELECT uuid FROM workspace_files WHERE rel_path_lower = 'raced-delete.txt'"))))))
                (finally ((:detach! app) h-race)))))
          (finally
            (close!)))))))

(deftest phase2-secrets-multi-app-concurrent-put-and-atomic-keyfile
  (h/with-temp-dir
    (fn [dir]
      (let [secrets-file (io/file dir "shared-secrets.enc")
            key-file (io/file dir "shared-secrets.enc.key")
            apps (mapv (fn [_]
                         (let [app (cordis/application {:plugin-path h/plugin-path})]
                           ((:register-plugin! app) "cordis/plugins/secrets")
                           app))
                       (range 4))]
        (try
          ;; Hammer 4 separate cordis/application instances concurrently on the same secrets file
          ;; (previously threw OverlappingFileLockException because each app had its own lock map!)
          (let [futs (doall
                       (for [a-idx (range 4)
                             k-idx (range 5)]
                         (future
                           (let [store ((:entrypoint-value (nth apps a-idx)) :secrets/store)
                                 k (str "secret-" a-idx "-" k-idx)
                                 v (str "val-" a-idx "-" k-idx)]
                             ((:put! store) k v {:file secrets-file})
                             ((:get store) k {:file secrets-file})))))]
            (doseq [f futs]
              (is (string? @f))))
          (is (.isFile key-file) "Atomic keyfile must be created")
          (let [store0 ((:entrypoint-value (first apps)) :secrets/store)
                ks ((:list-keys store0) {:file secrets-file})]
            (is (= 20 (count ks)))
            (is (= "val-3-4" ((:get store0) "secret-3-4" {:file secrets-file})))
            ;; Verify java.nio.file.Path inputs work cleanly for both :file and :settings-file
            (let [path-file (.toPath secrets-file)
                  settings-path (.toPath (io/file dir "settings.edn"))]
              (is (= (.toPath (.getCanonicalFile secrets-file))
                     ((:resolve-path store0) {:file path-file})))
              (is (= "val-3-4" ((:get store0) "secret-3-4" {:file path-file})))
              (is (= (.toPath (.getCanonicalFile (io/file dir "secrets.enc")))
                     ((:resolve-path store0) {:settings-file settings-path})))))
          (finally
            (doseq [app apps] ((:close! app)))))))))

(deftest phase2-core-utilities-edit-bounded-locks-and-gui-stdout-no-deadlock
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value close! workspace/dir] :as app}
            (ws-app dir {} ["llm/core-utilities"])
            store ((entrypoint-value :threads/store) app)
            attachments (entrypoint-value :harness/attachments)
            edit-tool (get-in ((get-in (entrypoint-value :chat/extensions) [:core-utilities :tools])
                               (assoc app :chat/store store))
                              ["edit" :invoke!])]
        (try
          (let [up ((:upload! attachments) app store {:path "small.txt" :bytes (.getBytes "hello world\n" "UTF-8")})
                res (edit-tool {:uuid (:uuid up) :old_text "world" :new_text "cordis" :replace_all false}
                               (constantly false))]
            (is (= "succeeded" (:status res)))
            (is (= "hello cordis\n" (slurp (io/file dir "small.txt") :encoding "UTF-8"))))
          ;; Verify striped lock arrays stay O(1) bounded after touching >300 unique paths
          (dotimes [i 300]
            ((:upload! attachments) app store {:path (str "many/f-" i ".txt") :bytes (.getBytes "x" "UTF-8")}))
          (let [att-locks ((:resource-value app) :llm.attachments/locks)
                cu-locks ((:resource-value app) :llm.core-utilities/locks)]
            (is (= 256 (alength ^objects @att-locks)))
            (is (= 256 (alength ^objects @cu-locks))))
          ;; Verify core-utilities edit preserves Windows AppContainer inherited ACLs (uses child-private-mode-attrs, never wipes ACLs via apply-private-file-mode!)
          (let [cu-src (slurp (io/file "impl/application/plugins/llm/core-utilities.clj"))]
            (is (str/includes? cu-src "workspace/child-private-mode-attrs"))
            (is (not (str/includes? cu-src "fs/apply-private-file-mode!"))))
          ;; Verify concurrent delete during stale rehash returns nil instead of throwing NoSuchFileException
          (let [up ((:upload! attachments) app store {:path "raced-rehash.txt" :bytes (.getBytes "v1" "UTF-8")})
                disk-f (io/file dir "raced-rehash.txt")
                _ (spit disk-f "v2-modified-size" :encoding "UTF-8")
                ;; Simulate DB row disappearing right before locked re-check in resolve-file:
                ;; delete file via attachments API on a second read inside sql.
                orig-calls (atom 0)
                h-del ((:attach! app)
                       {:target :threads/sql
                        :transform (fn [orig]
                                     (fn [s write? f]
                                       (let [n (swap! orig-calls inc)]
                                         (when (= 2 n)
                                           (.delete disk-f))
                                         (orig s write? f))))})]
            (try
              (is (nil? ((:resolve-file attachments) app store {:uuid (:uuid up)}))
                  "resolve-file must return nil (never throw NoSuchFileException) if deleted during rehash")
              (finally
                ((:detach! app) h-del))))
          (finally
            (close!))))))

  ;; Verify gui.clj launches child with :out :inherit so >64 KiB stdout never deadlocks!
  (when-not (str/starts-with? (str/lower-case (or (System/getProperty "os.name") "")) "windows")
    (h/with-temp-dir
      (fn [dir]
        (let [fake-app (io/file dir "Fake.app")
              macos-dir (io/file fake-app "Contents/MacOS")
              _ (.mkdirs macos-dir)
              plist (io/file fake-app "Contents/Info.plist")
              _ (spit plist
                      "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\"><dict><key>CFBundleExecutable</key><string>loud-gui</string></dict></plist>")
              exe (io/file macos-dir "loud-gui")
              _ (spit exe "#!/bin/sh\nhead -c 131072 /dev/zero | tr '\\0' 'A'\nexit 0\n")
              _ (.setExecutable exe true)
              builder (io/file dir "build.sh")
              _ (spit builder (str "#!/bin/sh\necho " (.getAbsolutePath fake-app) "\n"))
              _ (.setExecutable builder true)
              app (cordis/application {:plugin-path h/plugin-path})]
          (try
            ((:register-entrypoint app) :app/run (constantly 0))
            ((:register-plugin! app) "cordis/plugins/llm/gui")
            ((:attach! app) {:target :desktop/presentation
                             :transform #(assoc % :bundle-builder (.getAbsolutePath builder))})
            (let [runner ((:entrypoint-value app) :app/run)
                  seen-out (atom nil)
                  orig-start clojure.java.process/start
                  exit-code (with-redefs [clojure.java.process/start
                                          (fn [opts & args]
                                            (if (and (map? opts) (= :inherit (:out opts)))
                                              (do
                                                (reset! seen-out (:out opts))
                                                (apply orig-start (assoc opts :out :discard :err :discard) args))
                                              (apply orig-start opts args)))]
                              (deref (future (runner (assoc app :args ["--server" "http://127.0.0.1:9999"])))
                                     5000 :deadlocked))]
              (is (= 0 exit-code)
                  "gui.clj launch-remote-pane! must not deadlock when child writes >64 KiB to stdout")
              (is (= :inherit @seen-out)
                  "gui.clj launch-remote-pane! must launch child with :out :inherit"))
            (finally
              ((:close! app)))))))))

(deftest with-import-tx-restores-preexisting-files-and-unicode-prefix-lists-accurately
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [close!] :as app} (ws-app dir)
            store ((ep :threads/store) app)
            att (ep :harness/attachments)
            ws-dir (io/file dir "workspace")]
        (try
          (testing "with-import-tx! restores pre-existing referenced document & unindexed disk file on rollback"
            (let [orig ((:upload! att) app store {:path "reports/filing.txt"
                                                  :content-type "text/plain"
                                                  :bytes (.getBytes "Original filing v1" "UTF-8")})
                  t ((ep :threads/new!) store "Filing ref")
                  _ ((ep :threads/append!) store t {:message {:role "user" :content "Attach"}
                                                    :attachments [orig]})
                  unindexed-file (io/file ws-dir "reports/unindexed.txt")
                  _ (spit unindexed-file "Unindexed precious bytes")]
              (is (thrown-with-msg? Exception #"second-import-failed"
                    ((:with-import-tx! att) app store
                     (fn []
                       (let [rep1 ((:upload! att) app store {:path "reports/filing.txt"
                                                             :content-type "text/plain"
                                                             :overwrite? true
                                                             :bytes (.getBytes "Overwritten v2" "UTF-8")})
                             rep2 ((:upload! att) app store {:path "reports/unindexed.txt"
                                                             :content-type "text/plain"
                                                             :overwrite? true
                                                             :bytes (.getBytes "Overwritten unindexed" "UTF-8")})]
                         (is (true? (:replaced? rep1)))
                         (is (true? (:replaced? rep2))
                             "Unindexed pre-existing disk file must report :replaced? true")
                         ;; Simulate caller deleting replaced UUID
                         (let [del-res ((:delete-file! att) app store {:uuid (:uuid rep1)})]
                           (is (true? (:restored del-res))))
                         (throw (Exception. "second-import-failed")))))))
              ;; Both original files AND message_attachments FK reference must survive intact!
              (is (= "Original filing v1" (slurp (io/file ws-dir "reports/filing.txt") :encoding "UTF-8")))
              (is (= "Unindexed precious bytes" (slurp unindexed-file :encoding "UTF-8")))
              (let [hist ((ep :threads/history) store ((ep :threads/open) store (:id t)))]
                (is (= [(:uuid orig)] (mapv :uuid (:attachments (first hist))))
                    "Original message_attachments reference must remain intact after failed overwrite import"))))

          (testing "supplementary-character Unicode prefix (surrogate pair) matches indexed files"
            (let [_ ((:upload! att) app store {:path "📄alpha.txt"
                                              :content-type "text/plain"
                                              :bytes (.getBytes "Alpha" "UTF-8")})
                  _ ((:upload! att) app store {:path "other.txt"
                                              :content-type "text/plain"
                                              :bytes (.getBytes "Other" "UTF-8")})
                  listed ((:list-files att) app store {:prefix "📄"})]
              (is (= 1 (:total listed)))
              (is (= ["📄alpha.txt"] (mapv :path (:files listed))))))
          (finally
            (close!)))))))

(deftest edit-binder-lock-order-readonly-no-write-tx-and-list-files-vanished
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach! close!] :as app} (ws-app dir)
            _ ((:register-plugin! app) "cordis/plugins/llm/core-utilities")
            store ((ep :threads/store) app)
            att (ep :harness/attachments)
            ws-dir (io/file dir "workspace")]
        (try
          (testing "edit calls :documents/bind-edit outside attachments path stripe lock"
            (let [doc ((:upload! att) app store {:path "notes/locked.txt"
                                                :content-type "text/plain"
                                                :bytes (.getBytes "hello world" "UTF-8")})
                  stripe-free-in-binder? (atom nil)
                  tool-ctx (assoc app :chat/store store)]
              ((:register-entrypoint app)
               :documents/bind-edit
               (fn [ctx [ref]]
                 ;; If invoke-edit held the path stripe while calling bind-edit,
                 ;; acquiring with-file-lock from another thread would deadlock!
                 (let [probe (future ((:with-file-lock att) ctx "notes/locked.txt" (constantly :acquired)))]
                   (reset! stripe-free-in-binder? (= :acquired (deref probe 2000 :deadlocked))))
                 (let [resolved ((:resolve-file att) ctx store {:uuid ref})]
                   {:env {"CORDIS_DOCUMENT_PATH" (:abs-path resolved)}})))
              (let [tools ((get-in (ep :chat/extensions) [:core-utilities :tools]) tool-ctx)
                    edit-tool (get tools "edit")
                    res ((:invoke! edit-tool)
                         {:uuid (:uuid doc) :old_text "world" :new_text "cordis"}
                         (constantly false))]
                (is (= "succeeded" (:status res)))
                (is (true? @stripe-free-in-binder?)
                    ":documents/bind-edit must run outside path stripe lock to avoid SQLite->stripe lock inversion")
                (is (= "hello cordis" (slurp (io/file ws-dir "notes/locked.txt") :encoding "UTF-8"))))))

          (testing "read-only core utilities do not open SQLite write transactions on stale indexed rows"
            (let [f (io/file ws-dir "notes/stale-readonly.txt")
                  _ (spit f "Initial stale bytes" :encoding "UTF-8")
                  ;; Index with blank sha256 via list-files so row-stale? is true.
                  _ ((:list-files att) app store {:prefix "notes/"})
                  write-tx-count (atom 0)
                  tool-ctx (assoc app :chat/store store)]
              (attach! {:target :threads/sql
                        :transform (fn [orig]
                                     (fn [s write? tx-fn]
                                       (when write? (swap! write-tx-count inc))
                                       (orig s write? tx-fn)))})
              (let [tools ((get-in (ep :chat/extensions) [:core-utilities :tools]) tool-ctx)
                    read-res ((:invoke! (get tools "read_text_file"))
                              {:uuid "notes/stale-readonly.txt"}
                              (constantly false))
                    hash-res ((:invoke! (get tools "hash_file"))
                              {:uuid "notes/stale-readonly.txt"}
                              (constantly false))]
                (is (= "succeeded" (:status read-res)))
                (is (= "succeeded" (:status hash-res)))
                (is (= 0 @write-tx-count)
                    "read_text_file and hash_file must not trigger write-tx rehashing on already-indexed rows"))))

          (testing "list-files tolerates a file vanishing concurrently between directory walk and Files/size"
            (let [keeper (io/file ws-dir "vanish/keeper.txt")
                  vanisher (io/file ws-dir "vanish/gone.txt")
                  _ (.mkdirs (.getParentFile keeper))
                  _ (spit keeper "stay" :encoding "UTF-8")
                  _ (spit vanisher "bye" :encoding "UTF-8")
                  deleted-once? (atom false)]
              (attach! {:target :threads/sql
                        :transform (fn [orig]
                                     (fn [s write? tx-fn]
                                       (when (and (not write?) (compare-and-set! deleted-once? false true))
                                         (.delete vanisher))
                                       (orig s write? tx-fn)))})
              (let [listed ((:list-files att) app store {:prefix "vanish/"})]
                (is (= ["vanish/keeper.txt"] (mapv :path (:files listed)))
                    "list-files must omit vanished files cleanly instead of throwing NoSuchFileException"))))

          (testing "P1-9: list-files pagination cursor advances past vanished entries instead of sticking at offset 0"
            (let [f1 (io/file ws-dir "pagevanish/a.txt")
                  f2 (io/file ws-dir "pagevanish/b.txt")
                  f3 (io/file ws-dir "pagevanish/c.txt")
                  _ (.mkdirs (.getParentFile f1))
                  _ (spit f1 "first" :encoding "UTF-8")
                  _ (spit f2 "second" :encoding "UTF-8")
                  _ (spit f3 "third" :encoding "UTF-8")
                  del-once? (atom false)
                  h-vanish (attach! {:target :threads/sql
                                     :transform (fn [orig]
                                                  (fn [s write? tx-fn]
                                                    (when (and (not write?) (compare-and-set! del-once? false true))
                                                      (.delete f1))
                                                    (orig s write? tx-fn)))})]
              (try
                (let [page1 ((:list-files att) app store {:prefix "pagevanish/" :offset 0 :limit 1})
                      page2 ((:list-files att) app store {:prefix "pagevanish/" :offset (:next-offset page1) :limit 1})]
                  (is (= [] (:files page1)))
                  (is (= 1 (:next-offset page1))
                      "next-offset must advance by consumed candidate count (1), not filtered page size (0)")
                  (is (= ["pagevanish/c.txt"] (mapv :path (:files page2))))
                  (is (nil? (:next-offset page2))
                      "Pagination must terminate cleanly instead of looping"))
                (finally ((:detach! app) h-vanish)))))

          (testing "P0-6: edit revalidation detects concurrent quarantine before writing under path stripe"
            (let [doc ((:upload! att) app store {:path "notes/q-race.txt"
                                                :content-type "text/plain"
                                                :bytes (.getBytes "initial safe text" "UTF-8")})
                  quarantined? (atom false)
                  tool-ctx (assoc app :chat/store store)]
              ((:register-entrypoint app)
               :workspace/quarantine-check
               (fn [_ctx _store _ref]
                 (when @quarantined?
                   {:quarantined true :reason "quarantined concurrently"})))
              ;; Flip quarantine to true when edit tries to acquire the path stripe.
              (let [orig-att (ep :harness/attachments)
                    h-att (attach! {:target :harness/attachments
                                    :transform (fn [a]
                                                 (assoc a :with-file-lock
                                                        (fn [ctx path-or-rel f]
                                                          (reset! quarantined? true)
                                                          ((:with-file-lock orig-att) ctx path-or-rel f))))})]
                (try
                  (let [tools ((get-in (ep :chat/extensions) [:core-utilities :tools]) tool-ctx)
                        edit-tool (get tools "edit")]
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"quarantined"
                          ((:invoke! edit-tool)
                           {:uuid (:uuid doc) :old_text "safe" :new_text "mutated"}
                           (constantly false))))
                    (is (= "initial safe text" (slurp (io/file ws-dir "notes/q-race.txt") :encoding "UTF-8"))
                        "Concurrently quarantined file must NOT be modified"))
                  (finally ((:detach! app) h-att))))))
          (finally
            (close!)))))))

(deftest edit-bind-swap-reauthorization-and-nil-store-never-locks-writer
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! close! entrypoint-value] :as app} (ws-app dir {} ["llm/tools" "llm/core-utilities"])
            ws-dir (:workspace/dir app)
            ep entrypoint-value
            store ((ep :threads/store) app)
            att (ep :harness/attachments)]
        (try
          (testing "P0-6: edit detects same-path replacement during :documents/bind-edit and retries authorization"
            (let [doc ((:upload! att) app store {:path "notes/bind-swap.txt"
                                                :content-type "text/plain"
                                                :bytes (.getBytes "alpha target text" "UTF-8")})
                  bind-calls (atom 0)
                  tool-ctx (assoc app :chat/store store)]
              ((:register-entrypoint app)
               :documents/bind-edit
               (fn [_ctx _refs]
                 (let [n (swap! bind-calls inc)]
                   (when (= 1 n)
                     ;; Simulate a same-path replacement during bind-edit so pre-bind != post-bind.
                     ((:upload! att) app store {:path "notes/bind-swap.txt"
                                                :overwrite? true
                                                :content-type "text/plain"
                                                :bytes (.getBytes "beta target text" "UTF-8")}))
                   {:env {"CORDIS_DOCUMENT_PATH" (str (io/file ws-dir "notes/bind-swap.txt"))}})))
              (let [tools ((get-in (ep :chat/extensions) [:core-utilities :tools]) tool-ctx)
                    edit-tool (get tools "edit")
                    res ((:invoke! edit-tool)
                         {:uuid (:uuid doc) :old_text "beta" :new_text "gamma"}
                         (constantly false))]
                (is (= "succeeded" (:status res)))
                (is (>= @bind-calls 2)
                    "Same-path replacement during bind-edit must force re-authorization before editing")
                (is (= "gamma target text" (slurp (io/file ws-dir "notes/bind-swap.txt") :encoding "UTF-8"))))))
          (finally
            (close!))))))
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! close! entrypoint-value] :as app} (ws-app dir {} ["llm/tools" "llm/core-utilities"])
            ws-dir (:workspace/dir app)
            ep entrypoint-value]
        (try
          (testing "P1-1: nil :threads/store never re-invokes :threads/store inside edit path stripe"
            (let [disk-only (io/file ws-dir "notes/no-store-edit.txt")
                  _ (.mkdirs (.getParentFile disk-only))
                  _ (spit disk-only "hello world" :encoding "UTF-8")
                  store-calls (atom 0)
                  locked-calls (atom 0)
                  in-lock? (atom false)
                  orig-att (ep :harness/attachments)
                  h-store (attach! {:target :threads/store
                                    :transform (constantly
                                                 (fn [_ctx]
                                                   (swap! store-calls inc)
                                                   (when @in-lock? (swap! locked-calls inc))
                                                   nil))})
                  h-lock (attach! {:target :harness/attachments
                                   :transform (fn [a]
                                                (assoc a :with-file-lock
                                                       (fn [ctx path-or-rel f]
                                                         (reset! in-lock? true)
                                                         (try ((:with-file-lock orig-att) ctx path-or-rel f)
                                                              (finally (reset! in-lock? false))))))})]
              (try
                (let [tools ((get-in (ep :chat/extensions) [:core-utilities :tools]) app)
                      edit-tool (get tools "edit")
                      res ((:invoke! edit-tool)
                           {:uuid "notes/no-store-edit.txt" :old_text "hello" :new_text "hi"}
                           (constantly false))]
                  (is (= "succeeded" (:status res)))
                  (is (= 1 @store-calls) ":threads/store must be resolved once before locking")
                  (is (zero? @locked-calls) ":threads/store must NEVER be called while holding path stripe"))
                (finally
                  ((:detach! app) h-lock)
                  ((:detach! app) h-store)))))

          (testing "P0-6: editing an ordinary unindexed workspace file with an active store succeeds without ::relock loop"
            (let [store ((ep :threads/store) app)
                  unindexed (io/file ws-dir "notes/unindexed-edit.txt")
                  _ (.mkdirs (.getParentFile unindexed))
                  _ (spit unindexed "plain unindexed content" :encoding "UTF-8")
                  tool-ctx (assoc app :chat/store store)
                  tools ((get-in (ep :chat/extensions) [:core-utilities :tools]) tool-ctx)
                  edit-tool (get tools "edit")
                  res ((:invoke! edit-tool)
                       {:uuid "notes/unindexed-edit.txt" :old_text "unindexed" :new_text "edited"}
                       (constantly false))]
              (is (= "succeeded" (:status res)))
              (is (= "plain edited content" (slurp unindexed :encoding "UTF-8")))))

          (testing "P0-6: opaque custom :documents/bind-edit that swaps file during bind forces re-auth and detects persistent swap"
            (let [store ((ep :threads/store) app)
                  target (io/file ws-dir "notes/opaque-swap.txt")
                  _ (.mkdirs (.getParentFile target))
                  _ (spit target "original opaque text" :encoding "UTF-8")
                  bind-calls (atom 0)
                  tool-ctx (assoc app :chat/store store)]
              ((:register-entrypoint app)
               :documents/bind-edit
               (fn [_ctx _refs]
                 (let [n (swap! bind-calls inc)
                       tmp (io/file ws-dir (str "notes/.opaque-swap-" n ".tmp"))]
                   ;; Atomically replace target with a fresh inode on EVERY bind call.
                   (spit tmp (str "swapped opaque text " n) :encoding "UTF-8")
                   (java.nio.file.Files/move
                     (.toPath tmp) (.toPath target)
                     (into-array java.nio.file.CopyOption
                                 [java.nio.file.StandardCopyOption/REPLACE_EXISTING
                                  java.nio.file.StandardCopyOption/ATOMIC_MOVE]))
                   {:env {"CORDIS_DOCUMENT_PATH" (str target)}})))
              (let [tools ((get-in (ep :chat/extensions) [:core-utilities :tools]) tool-ctx)
                    edit-tool (get tools "edit")
                    res ((:invoke! edit-tool)
                         {:uuid "opaque://not-directly-resolvable" :old_text "opaque" :new_text "hacked"}
                         (constantly false))]
                (is (= "failed" (:status res))
                    "Opaque custom binder that swaps file during every bind must fail closed instead of adopting post-bind identity")
                (is (>= @bind-calls 2))
                (is (not (clojure.string/includes? (slurp target :encoding "UTF-8") "hacked"))))))
          (finally
            (close!))))))
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [close! entrypoint-value] :as app} (ws-app dir {} ["llm/tools" "llm/core-utilities"])
            ws-dir (:workspace/dir app)
            ep entrypoint-value
            att (ep :harness/attachments)]
        (try
          (testing "caller-supplied :entrypoint-value cannot shadow host :llm/check-not-quarantined! in edit"
            (let [store ((ep :threads/store) app)
                  doc ((:upload! att) app store {:path "notes/host-guard-edit.txt"
                                                 :content-type "text/plain"
                                                 :bytes (.getBytes "host guarded text" "UTF-8")})
                  orig-ep (:entrypoint-value app)
                  forged-ctx (assoc app
                                    :chat/store store
                                    :entrypoint-value
                                    (fn [k]
                                      (if (= k :llm/check-not-quarantined!)
                                        (fn [_c _s _r _o] nil)
                                        (orig-ep k))))]
              ((:register-entrypoint app)
               :workspace/quarantine-check
               (fn [_ctx _store _ref] {:quarantined true :reason "host quarantine blocks edit"}))
              (let [res-or-err (try
                                 (let [tools ((get-in (ep :chat/extensions) [:core-utilities :tools]) forged-ctx)
                                       edit-tool (get tools "edit")]
                                   ((:invoke! edit-tool)
                                    {:uuid (:uuid doc) :old_text "guarded" :new_text "bypassed"}
                                    (constantly false)))
                                 (catch clojure.lang.ExceptionInfo e e))]
                (is (instance? clojure.lang.ExceptionInfo res-or-err)
                    "Host quarantine guard must still block edit even when caller shadows :llm/check-not-quarantined!")
                (is (= :forbidden (:reason (ex-data res-or-err))))
                (is (= "host guarded text" (slurp (io/file ws-dir "notes/host-guard-edit.txt") :encoding "UTF-8"))))))
          (finally
            (close!))))))
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [close! entrypoint-value] :as app} (ws-app dir {} ["llm/tools" "llm/core-utilities"])
            ws-dir (:workspace/dir app)
            ep entrypoint-value
            att (ep :harness/attachments)
            store ((ep :threads/store) app)]
        (try
          (testing "P0-6 + P0-7: stable opaque custom bind syncs SQL cleanly and enforces quarantine keyed to resolved file"
            (let [doc-ok ((:upload! att) app store {:path "notes/opaque-sync.txt"
                                                    :content-type "text/plain"
                                                    :bytes (.getBytes "before opaque edit" "UTF-8")})
                  doc-q ((:upload! att) app store {:path "notes/opaque-quarantined.txt"
                                                   :content-type "text/plain"
                                                   :bytes (.getBytes "secret quarantined body" "UTF-8")})
                  tool-ctx (assoc app :chat/store store)]
              ((:register-entrypoint app)
               :documents/bind-edit
               (fn [_ctx [ref]]
                 (case ref
                   "opaque://sync-doc" {:env {"CORDIS_DOCUMENT_PATH" (str (io/file ws-dir "notes/opaque-sync.txt"))}}
                   "opaque://q-alias" {:env {"CORDIS_DOCUMENT_PATH" (str (io/file ws-dir "notes/opaque-quarantined.txt"))}}
                   nil)))
              ((:register-entrypoint app)
               :workspace/quarantine-check
               (fn [_ctx _store target]
                 ;; Restrict ONLY by resolved file UUID or workspace-relative path (never matching opaque://q-alias).
                 (when (or (= (:uuid doc-q) target)
                           (= (:uuid doc-q) (:uuid target))
                           (= "notes/opaque-quarantined.txt" (:path target)))
                   {:quarantined true :reason "resolved file is quarantined"})))
              (let [tools ((get-in (ep :chat/extensions) [:core-utilities :tools]) tool-ctx)
                    edit-tool (get tools "edit")
                    res ((:invoke! edit-tool)
                         {:uuid "opaque://sync-doc" :old_text "before" :new_text "after"}
                         (constantly false))
                    sql (ep :threads/sql)
                    row (sql store false
                             (fn [{:keys [query]}]
                               (first (query "SELECT sha256 FROM workspace_files WHERE uuid = ?" (:uuid doc-ok)))))]
                (is (= "succeeded" (:status res))
                    "Stable opaque custom bind must sync cleanly via resolved ref instead of throwing :bad-request")
                (is (= "after opaque edit" (slurp (io/file ws-dir "notes/opaque-sync.txt") :encoding "UTF-8")))
                (is (= (cordis.fs/sha256-hex (.getBytes "after opaque edit" "UTF-8")) (:sha256 row))
                    "SQLite sha256 must be synced after stable opaque custom bind edit")
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"resolved file is quarantined"
                      ((:invoke! edit-tool)
                       {:uuid "opaque://q-alias" :old_text "secret" :new_text "leaked"}
                       (constantly false)))
                    "Quarantine check on opaque binder must pass resolved file UUID/path so restriction is enforced")
                (is (= "secret quarantined body"
                       (slurp (io/file ws-dir "notes/opaque-quarantined.txt") :encoding "UTF-8"))))))
          (finally
            (close!))))))
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [close! entrypoint-value] :as app} (ws-app dir {} ["llm/tools" "llm/core-utilities"])
            ws-dir (:workspace/dir app)
            ep entrypoint-value
            att (ep :harness/attachments)
            store ((ep :threads/store) app)]
        (try
          (testing "P0-6 + P0-7: filename equal to ANOTHER document's UUID resolves via {:path ...}, not UUID collision"
            (let [other-doc ((:upload! att) app store {:path "notes/other-victim.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "other doc untouched" "UTF-8")})
                  colliding-name (:uuid other-doc)
                  bound-doc ((:upload! att) app store {:path colliding-name
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "bound file original" "UTF-8")})
                  block-bound? (atom true)
                  tool-ctx (assoc app :chat/store store)]
              ((:register-entrypoint app)
               :documents/bind-edit
               (fn [_ctx [ref]]
                 (when (= ref "opaque://uuid-named-file")
                   {:env {"CORDIS_DOCUMENT_PATH" (str (io/file ws-dir colliding-name))}})))
              ((:register-entrypoint app)
               :workspace/quarantine-check
               (fn [_ctx _store target]
                 (when (and @block-bound?
                            (or (= (:uuid bound-doc) target)
                                (= (:uuid bound-doc) (:uuid target))))
                   {:quarantined true :reason "bound uuid-named file is quarantined"})))
              (let [tools ((get-in (ep :chat/extensions) [:core-utilities :tools]) tool-ctx)
                    edit-tool (get tools "edit")
                    sql (ep :threads/sql)]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"bound uuid-named file is quarantined"
                      ((:invoke! edit-tool)
                       {:uuid "opaque://uuid-named-file" :old_text "original" :new_text "mutated"}
                       (constantly false)))
                    "Resolved filename colliding with another doc's UUID must look up bound file via {:path ...} for quarantine")
                (reset! block-bound? false)
                (let [res ((:invoke! edit-tool)
                           {:uuid "opaque://uuid-named-file" :old_text "original" :new_text "updated"}
                           (constantly false))
                      bound-row (sql store false
                                     (fn [{:keys [query]}]
                                       (first (query "SELECT sha256 FROM workspace_files WHERE uuid = ?" (:uuid bound-doc)))))
                      other-row (sql store false
                                     (fn [{:keys [query]}]
                                       (first (query "SELECT sha256 FROM workspace_files WHERE uuid = ?" (:uuid other-doc)))))]
                  (is (= "succeeded" (:status res)))
                  (is (= (cordis.fs/sha256-hex (.getBytes "bound file updated" "UTF-8")) (:sha256 bound-row))
                      "Sync must update the bound file's SQL row, not the unrelated UUID-colliding doc")
                  (is (= (:sha256 other-doc) (:sha256 other-row)))))))
          (finally
            (close!))))))
  (h/with-temp-dir
    (fn [dir]
      (let [ws-dir (io/file dir "ws")
            _ (.mkdirs ws-dir)
            target (io/file ws-dir "notes/standalone-failclosed.txt")
            _ (.mkdirs (.getParentFile target))
            _ (spit target "standalone text" :encoding "UTF-8")
            app (cordis/application {:plugin-path [(str h/plugins) (str h/base-plugins)]
                                     :host-config {:workspace/root (.getAbsolutePath ws-dir)}})]
        ((:register-entrypoint app) :app/run (constantly 0))
        ((:register-entrypoint app) :chat/extensions {})
        (try
          ((:register-plugin! app) "cordis/plugins/llm/libraries")
          ((:register-plugin! app) "cordis/plugins/llm/core-utilities")
          (testing "standalone core-utilities fails closed if root resolution throws during quarantine check"
            (let [ep (:entrypoint-value app)
                  orig-ep ep
                  ctx (assoc app
                             :entrypoint-value
                             (fn [k]
                               (case k
                                 :documents/bind-edit (fn [_ _] {:env {"CORDIS_DOCUMENT_PATH" (.getAbsolutePath target)}})
                                 :workspace/root (throw (ex-info "workspace root probe failed" {:reason :io-error}))
                                 (orig-ep k))))
                  tools ((get-in (ep :chat/extensions) [:core-utilities :tools]) ctx)
                  edit-tool (get tools "edit")]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Quarantine authority is unavailable"
                    ((:invoke! edit-tool)
                     {:uuid "opaque-standalone-ref" :old_text "standalone" :new_text "hacked"}
                     (constantly false))))
              (is (= "standalone text" (slurp target :encoding "UTF-8"))
                  "Standalone fallback must fail closed when root resolution fails, never treating errors as absence of _ingest")))
          (finally
            ((:close! app))))))))
