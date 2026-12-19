(ns remote-storage-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cordis :as cordis]
            [cordis.workspace :as workspace]
            [harness-test :as h])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.io ByteArrayOutputStream]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.security MessageDigest]))

(defn- sha256-hex [^bytes bs]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md bs)))))

(defn- with-mock-storage
  "Spin up a loopback HTTP server implementing StorageGateway's /files/<uuid> contract."
  [f]
  (let [blobs (atom {})
        opts (atom {:stale-epoch? false :corrupt-get? false :calls []})
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        send-resp (fn [^HttpExchange ex status ^bytes body]
                    (if body
                      (do
                        (.sendResponseHeaders ex (int status) (long (alength body)))
                        (with-open [out (.getResponseBody ex)]
                          (.write out body)))
                      (do
                        (.sendResponseHeaders ex (int status) -1)
                        (.close ex))))]
    (.createContext server "/files/"
      (reify HttpHandler
        (handle [_ exchange]
          (let [method (.getRequestMethod exchange)
                path (.getPath (.getRequestURI exchange))
                uuid (subs path (count "/files/"))]
            (swap! opts update :calls conj [method uuid])
            (cond
              (= "PUT" method)
              (let [body (with-open [in (.getRequestBody exchange)]
                           (let [out (ByteArrayOutputStream.)]
                             (.transferTo in out)
                             (.toByteArray out)))]
                (if (:stale-epoch? @opts)
                  (send-resp exchange 409 (.getBytes "Stale epoch" StandardCharsets/UTF_8))
                  (do
                    (swap! blobs assoc uuid body)
                    (send-resp exchange 204 nil))))

              (= "GET" method)
              (if-let [^bytes data (get @blobs uuid)]
                (let [payload (cond
                                (:corrupt-same-len-get? @opts)
                                (let [ba (byte-array (alength data))]
                                  (java.util.Arrays/fill ba (byte 88))
                                  ba)
                                (:corrupt-get? @opts)
                                (.getBytes "CORRUPTED-BYTES" StandardCharsets/UTF_8)
                                :else data)]
                  (when-let [hdrs (:get-headers @opts)]
                    (doseq [[k v] hdrs]
                      (.add (.getResponseHeaders exchange) (str k) (str v))))
                  (send-resp exchange 200 payload))
                (send-resp exchange 404 nil))

              (= "DELETE" method)
              (cond
                (:stale-epoch? @opts)
                (send-resp exchange 409 (.getBytes "Stale epoch" StandardCharsets/UTF_8))

                (:delete-502-after-apply? @opts)
                (do
                  (swap! blobs dissoc uuid)
                  (swap! opts assoc :delete-502-after-apply? false)
                  (send-resp exchange 502 (.getBytes "Bad Gateway" StandardCharsets/UTF_8)))

                (:drop-delete-reply? @opts)
                (do
                  (swap! blobs dissoc uuid)
                  (swap! opts assoc :drop-delete-reply? false)
                  (.close exchange))

                :else
                (do
                  (swap! blobs dissoc uuid)
                  (send-resp exchange 204 nil)))

              :else
              (send-resp exchange 405 nil))))))
    (.start server)
    (try
      (let [url (str "http://127.0.0.1:" (.getPort (.getAddress server)))]
        (f {:url url :blobs blobs :opts opts}))
      (finally
        (.stop server 0)))))

(defn- cloud-ws-app [dir storage-url]
  (let [ws-dir (io/file dir "workspace")
        ws-root (workspace/ensure-workspace-root! (.getAbsolutePath ws-dir))
        db-path (str (io/file dir "cloud-test.sqlite3"))
        settings {:threads/path db-path}
        host-config {:workspace/root ws-root :storage/url storage-url}
        {:keys [register-entrypoint register-plugin! attach! entrypoint-value] :as app}
        (cordis/application {:plugin-path h/plugin-path :host-config host-config})]
    (register-entrypoint :app/run (constantly 0))
    (register-entrypoint :workspace/root ws-root {:accepts? string? :unmodifiable true})
    (register-entrypoint :workspace/config {:root ws-root :writable? true :effect-class :workspace-direct}
                         {:accepts? map? :unmodifiable true})
    (doseq [id ["settings" "llm/libraries" "llm/common" "llm/provider" "llm/provider/openai"
                "llm/sqlite" "llm/sandbox" "llm/core-utilities" "llm/events" "llm/threads"
                "llm/runs" "llm/attachments" "llm/server"]]
      (register-plugin! (str "cordis/plugins/" id)))
    (attach! {:target :settings/get
              :transform (constantly (fn [_] (merge (entrypoint-value :settings/defaults) settings)))})
    (assoc app :workspace/root ws-root :workspace/dir (io/file ws-root))))

(deftest remote-storage-upload-hydrate-edit-collision-and-delete
  (with-mock-storage
    (fn [{:keys [url blobs opts]}]
      (h/with-temp-dir
        (fn [dir]
          (let [app (cloud-ws-app dir url)
                ep (:entrypoint-value app)
                store ((ep :threads/store) app)
                att (ep :harness/attachments)
                ws-dir (:workspace/dir app)]
            (try
              (testing "upload! persists to remote blob store, survives ephemeral disk wipe, and hydrates on demand"
                (let [doc ((:upload! att) app store {:path "cases/memo.txt"
                                                    :content-type "text/plain"
                                                    :bytes (.getBytes "Confidential case memo v1" StandardCharsets/UTF_8)})
                      uuid (:uuid doc)
                      disk-file (io/file ws-dir "cases/memo.txt")]
                  (is (.isFile disk-file))
                  (is (= "Confidential case memo v1" (String. ^bytes (get @blobs uuid) StandardCharsets/UTF_8)))

                  ;; Simulate container restart with empty ephemeral workspace disk.
                  (Files/delete (.toPath disk-file))
                  (is (not (.exists disk-file)))

                  ;; list-files still surfaces the cold-stored remote file.
                  (let [listed ((:list-files att) app store {})]
                    (is (= 1 (:total listed)))
                    (is (= uuid (get-in listed [:files 0 :uuid])))
                    (is (= "cases/memo.txt" (get-in listed [:files 0 :path]))))

                  ;; Non-overwrite upload with the same path disambiguates instead of clobbering cold remote file.
                  (let [doc2 ((:upload! att) app store {:path "cases/memo.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Second memo" StandardCharsets/UTF_8)})]
                    (is (not= "cases/memo.txt" (:path doc2)))
                    (is (= 2 (:total ((:list-files att) app store {})))))

                  ;; open-content lazily hydrates the missing file from remote storage.
                  (let [opened ((:open-content att) app store {:uuid uuid})]
                    (is (.isFile disk-file))
                    (is (= "Confidential case memo v1" (slurp (:file opened) :encoding "UTF-8"))))

                  ;; In-place edit via core-utilities pushes updated content to remote storage.
                  (let [edit-tool (get ((get-in (ep :chat/extensions) [:core-utilities :tools])
                                        (assoc app :chat/store store))
                                       "edit")
                        res ((:invoke! edit-tool) {:uuid uuid :old_text "v1" :new_text "v2-edited"} (constantly false))]
                    (is (= "succeeded" (:status res)))
                    (is (= "Confidential case memo v2-edited"
                           (String. ^bytes (get @blobs uuid) StandardCharsets/UTF_8)))
                    ;; Wipe disk again and verify re-hydration returns v2-edited.
                    (Files/delete (.toPath disk-file))
                    (let [opened2 ((:open-content att) app store {:uuid uuid})]
                      (is (= "Confidential case memo v2-edited" (slurp (:file opened2) :encoding "UTF-8")))))

                  ;; Delete removes both remote blob and DB/local file.
                  (let [del ((:delete-file! att) app store {:uuid uuid})]
                    (is (true? (:deleted del)))
                    (is (nil? (get @blobs uuid)))
                    (is (not (.exists disk-file))))))

              (testing "hydration fails closed on SHA-256 integrity mismatch"
                (let [doc ((:upload! att) app store {:path "integrity.txt"
                                                    :bytes (.getBytes "Trusted content" StandardCharsets/UTF_8)})
                      disk-file (io/file ws-dir "integrity.txt")]
                  (Files/delete (.toPath disk-file))
                  (swap! opts assoc :corrupt-get? true)
                  (try
                    (let [err (try
                                ((:open-content att) app store {:uuid (:uuid doc)})
                                nil
                                (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                      (is (= :integrity-error (:reason err)))
                      (is (not (.exists disk-file))))
                    (finally
                      (swap! opts assoc :corrupt-get? false)))))

              (testing "stale lease epoch (HTTP 409) fails closed on upload! and delete-file!"
                (let [doc ((:upload! att) app store {:path "fenced.txt"
                                                    :bytes (.getBytes "Before fence" StandardCharsets/UTF_8)})]
                  (swap! opts assoc :stale-epoch? true)
                  (try
                    (let [up-err (try
                                   ((:upload! att) app store {:path "blocked.txt"
                                                              :bytes (.getBytes "Should fail" StandardCharsets/UTF_8)})
                                   nil
                                   (catch clojure.lang.ExceptionInfo e (ex-data e)))
                          del-err (try
                                    ((:delete-file! att) app store {:uuid (:uuid doc)})
                                    nil
                                    (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                      (is (= :storage-unavailable (:reason up-err)))
                      (is (= 409 (:status up-err)))
                      (is (not (.exists (io/file ws-dir "blocked.txt"))))
                      (is (= :storage-unavailable (:reason del-err)))
                      (is (= 409 (:status del-err)))
                      (is (.exists (io/file ws-dir "fenced.txt"))))
                    (finally
                      (swap! opts assoc :stale-epoch? false)))))

              (testing "register-remote! registers a pre-uploaded remote blob and hydrates it on demand"
                (let [raw (.getBytes "Large pre-uploaded evidence payload" StandardCharsets/UTF_8)
                      uuid "remote-upload-1234"
                      _ (swap! blobs assoc uuid raw)
                      reg ((:register-remote! att) app store {:uuid uuid
                                                              :path "evidence/bodycam-note.txt"
                                                              :content-type "text/plain"
                                                              :byte-size (alength raw)
                                                              :sha256 (sha256-hex raw)})]
                  (is (= uuid (:uuid reg)))
                  (is (not (.exists (io/file ws-dir "evidence/bodycam-note.txt"))))
                  (let [opened ((:open-content att) app store {:uuid uuid})]
                    (is (= "Large pre-uploaded evidence payload" (slurp (:file opened) :encoding "UTF-8"))))))

              (testing "register-remote! invalidates stale local disk bytes so open-content hydrates new remote blob"
                (let [old-doc ((:upload! att) app store {:path "evidence/replaced.txt"
                                                         :content-type "text/plain"
                                                         :bytes (.getBytes "Stale local bytes v1" StandardCharsets/UTF_8)})
                      disk-file (io/file ws-dir "evidence/replaced.txt")
                      _ (is (.isFile disk-file))
                      fresh-bytes (.getBytes "Fresh remote bytes v2" StandardCharsets/UTF_8)
                      fresh-uuid "remote-fresh-uuid-999"
                      _ (swap! blobs assoc fresh-uuid fresh-bytes)
                      reg ((:register-remote! att) app store {:uuid fresh-uuid
                                                              :path "evidence/replaced.txt"
                                                              :content-type "text/plain"
                                                              :byte-size (alength fresh-bytes)
                                                              :sha256 (sha256-hex fresh-bytes)})]
                  (is (= fresh-uuid (:uuid reg)))
                  (is (not= (:uuid old-doc) (:uuid reg)))
                  (is (not (.exists disk-file))
                      "Stale local materialized copy must be invalidated by register-remote!")
                  (let [opened ((:open-content att) app store {:uuid fresh-uuid})]
                    (is (= "Fresh remote bytes v2" (slurp (:file opened) :encoding "UTF-8"))))))

              (testing "register-remote! returns clean :conflict when replacing a message-referenced UUID"
                (let [referenced ((:upload! att) app store {:path "evidence/pinned.txt"
                                                            :content-type "text/plain"
                                                            :bytes (.getBytes "Pinned content" StandardCharsets/UTF_8)})
                      thread ((ep :threads/new!) store "FK check")
                      _ ((ep :threads/append!) store thread
                         {:message {:role "user" :content "Attach pinned"}
                          :attachments [referenced]})
                      alt-bytes (.getBytes "Competing content" StandardCharsets/UTF_8)
                      alt-uuid "remote-conflict-uuid-777"
                      _ (swap! blobs assoc alt-uuid alt-bytes)
                      err (try
                            ((:register-remote! att) app store {:uuid alt-uuid
                                                                :path "evidence/pinned.txt"
                                                                :content-type "text/plain"
                                                                :byte-size (alength alt-bytes)
                                                                :sha256 (sha256-hex alt-bytes)})
                            nil
                            (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                  (is (= :conflict (:reason err)))
                  (is (= "Pinned content"
                         (slurp (:file ((:open-content att) app store {:uuid (:uuid referenced)})) :encoding "UTF-8")))
                  (is (.isFile (io/file ws-dir "evidence/pinned.txt"))
                      "Local file must be restored when register-remote! hits FK conflict")))

              (testing "register-remote! rejects ambiguous blank-digest identity changes while preserving identical retries"
                (let [local-only (io/file ws-dir "evidence/unindexed-local.txt")
                      _ (spit local-only "Precious local only")
                      err (try
                            ((:register-remote! att) app store {:uuid "remote-no-digest-888"
                                                                :path "evidence/unindexed-local.txt"
                                                                :content-type "text/plain"
                                                                :byte-size 19
                                                                :sha256 ""})
                            nil
                            (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                  (is (= :conflict (:reason err))
                      "Blank-digest registration over an unindexed local file must reject with :conflict")
                  (is (.isFile local-only))
                  (is (= "Precious local only" (slurp local-only :encoding "UTF-8")))
                  (is (nil? ((:resolve-file att) app store {:uuid "remote-no-digest-888"}))
                      "Rejected blank-digest registration must not publish a row pointing at local bytes"))
                (let [existing ((:upload! att) app store {:path "evidence/idempotent-retry.txt"
                                                          :content-type "text/plain"
                                                          :bytes (.getBytes "Same UUID content" StandardCharsets/UTF_8)})
                      retried ((:register-remote! att) app store {:uuid (:uuid existing)
                                                                  :path "evidence/idempotent-retry.txt"
                                                                  :content-type "text/plain"
                                                                  :byte-size 17
                                                                  :sha256 ""})]
                  (is (= (:uuid existing) (:uuid retried)))
                  (is (= "Same UUID content"
                         (slurp (io/file ws-dir "evidence/idempotent-retry.txt") :encoding "UTF-8")))))

              (testing "two overwrites of same path in one tx or import scope cleanly roll back to A"
                (let [sql (ep :threads/sql)
                      doc-a ((:upload! att) app store {:path "evidence/chained.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Version A" StandardCharsets/UTF_8)})
                      uuid-a (:uuid doc-a)
                      disk-a (io/file ws-dir "evidence/chained.txt")]
                  ;; 1. Raw outer SQLite write transaction rollback across B -> C
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"outer-boom"
                        (sql store true
                             (fn [_]
                               ((:upload! att) app store {:path "evidence/chained.txt"
                                                          :overwrite? true
                                                          :content-type "text/plain"
                                                          :bytes (.getBytes "Version B" StandardCharsets/UTF_8)})
                               ((:upload! att) app store {:path "evidence/chained.txt"
                                                          :overwrite? true
                                                          :content-type "text/plain"
                                                          :bytes (.getBytes "Version C" StandardCharsets/UTF_8)})
                               (throw (ex-info "outer-boom" {}))))))
                  (is (= "Version A" (slurp disk-a :encoding "UTF-8")))
                  (is (= "Version A" (String. ^bytes (get @blobs uuid-a) StandardCharsets/UTF_8)))
                  (is (= (:sha256 doc-a) (:sha256 ((:resolve-file att) app store {:uuid uuid-a}))))

                  ;; 1b. Nested savepoint overwrite rollback: outer A->B, savepoint C->D rolls back to B, outer commits B
                  (let [b-sha (volatile! nil)]
                    (sql store true
                         (fn [_]
                           (let [doc-b ((:upload! att) app store {:path "evidence/chained.txt"
                                                                  :overwrite? true
                                                                  :content-type "text/plain"
                                                                  :bytes (.getBytes "Version B-nested" StandardCharsets/UTF_8)})]
                             (vreset! b-sha (:sha256 doc-b)))
                           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"sp-boom"
                                 (sql store true
                                      (fn [_]
                                        ((:upload! att) app store {:path "evidence/chained.txt"
                                                                   :overwrite? true
                                                                   :content-type "text/plain"
                                                                   :bytes (.getBytes "Version C-nested" StandardCharsets/UTF_8)})
                                        ((:upload! att) app store {:path "evidence/chained.txt"
                                                                   :overwrite? true
                                                                   :content-type "text/plain"
                                                                   :bytes (.getBytes "Version D-nested" StandardCharsets/UTF_8)})
                                        (throw (ex-info "sp-boom" {}))))))))
                    (is (= "Version B-nested" (slurp disk-a :encoding "UTF-8")))
                    (is (= "Version B-nested" (String. ^bytes (get @blobs uuid-a) StandardCharsets/UTF_8)))
                    (is (= @b-sha (:sha256 ((:resolve-file att) app store {:uuid uuid-a}))))
                    ;; Restore A for subsequent assertions
                    ((:upload! att) app store {:path "evidence/chained.txt"
                                               :overwrite? true
                                               :content-type "text/plain"
                                               :bytes (.getBytes "Version A" StandardCharsets/UTF_8)}))

                  ;; 2. Standalone with-import-tx! rollback across ordinary create + two overwrites
                  (let [created-uuid (volatile! nil)]
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"scope-boom"
                          ((:with-import-tx! att) app store
                           (fn []
                             (let [created ((:upload! att) app store {:path "evidence/new-mixed.txt"
                                                                      :content-type "text/plain"
                                                                      :bytes (.getBytes "Created item" StandardCharsets/UTF_8)})]
                               (vreset! created-uuid (:uuid created)))
                             ((:upload! att) app store {:path "evidence/chained.txt"
                                                        :overwrite? true
                                                        :content-type "text/plain"
                                                        :bytes (.getBytes "Version B2" StandardCharsets/UTF_8)})
                             ((:upload! att) app store {:path "evidence/chained.txt"
                                                        :overwrite? true
                                                        :content-type "text/plain"
                                                        :bytes (.getBytes "Version C2" StandardCharsets/UTF_8)})
                             (throw (ex-info "scope-boom" {}))))))
                    (is (not (.exists (io/file ws-dir "evidence/new-mixed.txt")))
                        "Ordinary create must be removed on import scope failure")
                    (is (nil? (get @blobs @created-uuid))
                        "Ordinary create remote blob must be deleted on import scope failure")
                    (is (nil? ((:resolve-file att) app store {:uuid @created-uuid}))
                        "Ordinary create DB row must be deleted on import scope failure")
                    (is (= "Version A" (slurp disk-a :encoding "UTF-8")))
                    (is (= "Version A" (String. ^bytes (get @blobs uuid-a) StandardCharsets/UTF_8)))
                    (is (= (:sha256 doc-a) (:sha256 ((:resolve-file att) app store {:uuid uuid-a})))))

                  ;; 3. open-content :stream-current? detects same-UUID overwrite generation change
                  (let [opened ((:open-content att) app store {:uuid uuid-a})
                        current? (:stream-current? opened)]
                    (is (true? (current?)))
                    ((:upload! att) app store {:path "evidence/chained.txt"
                                               :overwrite? true
                                               :content-type "text/plain"
                                               :bytes (.getBytes "Version D" StandardCharsets/UTF_8)})
                    (is (false? (current?))
                        "open-content :stream-current? must reject same-UUID generation changes"))))

              (testing "sync-file! indexes an unindexed file using a single consistent snapshot for SQL and remote"
                (let [unindexed (io/file ws-dir "evidence/sync-unindexed.txt")
                      raw (.getBytes "Synced snapshot bytes" StandardCharsets/UTF_8)
                      _ (spit unindexed "Synced snapshot bytes")
                      synced ((:sync-file! att) app store "evidence/sync-unindexed.txt")]
                  (is (some? (:uuid synced)))
                  (is (= (sha256-hex raw) (:sha256 synced)))
                  (is (= "Synced snapshot bytes"
                         (String. ^bytes (get @blobs (:uuid synced)) StandardCharsets/UTF_8)))
                  ;; Local edit followed by hashing resolve-file updates SQLite to new digest while remote still holds old;
                  ;; sync-file! must succeed instead of failing backup integrity verification.
                  (spit unindexed "Locally edited before sync")
                  (let [resolved ((:resolve-file att) app store {:uuid (:uuid synced)})
                        synced2 ((:sync-file! att) app store {:uuid (:uuid synced)})]
                    (is (= (:sha256 resolved) (:sha256 synced2)))
                    (is (= "Locally edited before sync"
                           (String. ^bytes (get @blobs (:uuid synced)) StandardCharsets/UTF_8))))))

              (testing "remote delete rolled back by outer SQL transaction restores remote blob"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc ((:upload! att) app store {:path "evidence/del-rollback.txt"
                                                     :content-type "text/plain"
                                                     :bytes (.getBytes "Precious remote bytes" StandardCharsets/UTF_8)})
                      uuid (:uuid doc)
                      disk-file (io/file ws-dir "evidence/del-rollback.txt")]
                  (is (= "Precious remote bytes" (String. ^bytes (get @blobs uuid) StandardCharsets/UTF_8)))
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"outer-delete-boom"
                        (sql store true
                             (fn [_]
                               ((:delete-file! att) app store {:uuid uuid})
                               (throw (ex-info "outer-delete-boom" {}))))))
                  (is (= "Precious remote bytes" (String. ^bytes (get @blobs uuid) StandardCharsets/UTF_8))
                      "Outer SQL rollback after delete-file! must restore the deleted remote blob")
                  ;; Removing ephemeral local disk file must still hydrate intact bytes from remote storage.
                  (.delete disk-file)
                  (let [hydrated ((:resolve-file att) app store {:uuid uuid})]
                    (is (some? hydrated))
                    (is (= "Precious remote bytes" (slurp disk-file :encoding "UTF-8"))))))

              (testing "overwrite rollback restores exact remote bytes when local disk differs from remote"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc ((:upload! att) app store {:path "evidence/mismatch-rollback.txt"
                                                     :content-type "text/plain"
                                                     :bytes (.getBytes "Remote Version A" StandardCharsets/UTF_8)})
                      uuid (:uuid doc)
                      disk-file (io/file ws-dir "evidence/mismatch-rollback.txt")]
                  ;; Simulate local disk edit B without syncing to remote (remote still holds A).
                  (spit disk-file "Local Edited B" :encoding "UTF-8")
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"overwrite-mismatch-boom"
                        (sql store true
                             (fn [_]
                               ((:upload! att) app store {:path "evidence/mismatch-rollback.txt"
                                                          :overwrite? true
                                                          :content-type "text/plain"
                                                          :bytes (.getBytes "Overwritten C" StandardCharsets/UTF_8)})
                               (throw (ex-info "overwrite-mismatch-boom" {}))))))
                  (is (= "Remote Version A" (String. ^bytes (get @blobs uuid) StandardCharsets/UTF_8))
                      "Overwrite rollback must restore prior remote blob A, not unsynced local disk bytes B")
                  (is (= "Local Edited B" (slurp disk-file :encoding "UTF-8"))
                      "Overwrite rollback must restore prior local disk bytes B")))

              (testing "raw SQL create -> overwrite -> outer rollback removes both disk file and remote blob"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      created-uuid (volatile! nil)
                      disk-file (io/file ws-dir "evidence/create-then-overwrite.txt")]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"create-overwrite-boom"
                        (sql store true
                             (fn [_]
                               (let [c ((:upload! att) app store {:path "evidence/create-then-overwrite.txt"
                                                                  :content-type "text/plain"
                                                                  :bytes (.getBytes "Initial create" StandardCharsets/UTF_8)})]
                                 (vreset! created-uuid (:uuid c)))
                               ((:upload! att) app store {:path "evidence/create-then-overwrite.txt"
                                                          :overwrite? true
                                                          :content-type "text/plain"
                                                          :bytes (.getBytes "Second overwrite" StandardCharsets/UTF_8)})
                               (throw (ex-info "create-overwrite-boom" {}))))))
                  (is (not (.exists disk-file))
                      "File created and overwritten in rolled-back SQL tx must be removed from disk")
                  (is (nil? (get @blobs @created-uuid))
                      "Remote blob created and overwritten in rolled-back SQL tx must be deleted")
                  (is (nil? ((:resolve-file att) app store {:uuid @created-uuid})))))

              (testing "P0-1: ambiguous remote DELETE (applied then reply lost) retains backup and restores blob on rollback"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc ((:upload! att) app store {:path "evidence/ambig-del.txt"
                                                     :content-type "text/plain"
                                                     :bytes (.getBytes "Survive lost delete reply" StandardCharsets/UTF_8)})
                      uuid (:uuid doc)
                      disk-file (io/file ws-dir "evidence/ambig-del.txt")]
                  (swap! opts assoc :drop-delete-reply? true)
                  (is (thrown? clojure.lang.ExceptionInfo
                        (sql store true
                             (fn [_]
                               ((:delete-file! att) app store {:uuid uuid})))))
                  (is (= "Survive lost delete reply" (String. ^bytes (get @blobs uuid) StandardCharsets/UTF_8))
                      "Ambiguous DELETE failure must restore blob from retained .delbak- on rollback")
                  (.delete disk-file)
                  (is (some? ((:resolve-file att) app store {:uuid uuid})))
                  (is (= "Survive lost delete reply" (slurp disk-file :encoding "UTF-8")))))

              (testing "P0-2: same-UUID register-remote! refresh followed by delete and outer rollback restores remote blob"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      raw (.getBytes "Same-UUID ancestor bytes" StandardCharsets/UTF_8)
                      doc ((:upload! att) app store {:path "evidence/same-uuid-del.txt"
                                                     :content-type "text/plain"
                                                     :bytes raw})
                      uuid (:uuid doc)
                      disk-file (io/file ws-dir "evidence/same-uuid-del.txt")]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ancestor-del-boom"
                        (sql store true
                             (fn [_]
                               ;; Refresh updated_at via same-UUID register-remote!, then delete, then roll back outer tx.
                               ((:register-remote! att) app store {:uuid uuid
                                                                   :path "evidence/same-uuid-del.txt"
                                                                   :content-type "text/plain"
                                                                   :byte-size (alength raw)
                                                                   :sha256 (:sha256 doc)})
                               ((:delete-file! att) app store {:uuid uuid})
                               (throw (ex-info "ancestor-del-boom" {}))))))
                  (is (= "Same-UUID ancestor bytes" (String. ^bytes (get @blobs uuid) StandardCharsets/UTF_8))
                      "Delete rollback must match pre-refresh ancestor row and restore remote blob")
                  (.delete disk-file)
                  (is (some? ((:resolve-file att) app store {:uuid uuid})))
                  (is (= "Same-UUID ancestor bytes" (slurp disk-file :encoding "UTF-8")))))

              (testing "P0-5: import receipt restoration inside rolled-back savepoint leaves outer committed B intact"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc-a ((:upload! att) app store {:path "evidence/sp-restore.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Version A-sp" StandardCharsets/UTF_8)})
                      uuid-a (:uuid doc-a)
                      disk-file (io/file ws-dir "evidence/sp-restore.txt")]
                  (sql store true
                       (fn [_]
                         ((:with-import-tx! att) app store
                          (fn []
                            (let [doc-b ((:upload! att) app store {:path "evidence/sp-restore.txt"
                                                                   :overwrite? true
                                                                   :content-type "text/plain"
                                                                   :bytes (.getBytes "Version B-sp" StandardCharsets/UTF_8)})]
                              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"inner-sp-boom"
                                    (sql store true
                                         (fn [_]
                                           ((:delete-file! att) app store {:uuid (:uuid doc-b)})
                                           (throw (ex-info "inner-sp-boom" {})))))))))))
                  (is (= "Version B-sp" (slurp disk-file :encoding "UTF-8"))
                      "Rolling back savepoint that restored A must restore B on local disk")
                  (is (= "Version B-sp" (String. ^bytes (get @blobs uuid-a) StandardCharsets/UTF_8))
                      "Rolling back savepoint that restored A must restore B in remote storage")))

              (testing "P1-8: lowering :attachments/max-bytes does not block deleting larger pre-existing remote file (even with omitted register-remote! size)"
                (let [big-bytes (.getBytes (apply str (repeat 2048 "Z")) StandardCharsets/UTF_8)
                      doc ((:upload! att) app store {:path "evidence/preexisting-large.txt"
                                                     :content-type "text/plain"
                                                     :bytes big-bytes})
                      reg-uuid (str (java.util.UUID/randomUUID))
                      _ (swap! blobs assoc reg-uuid big-bytes)
                      _ ((:register-remote! att) app store {:uuid reg-uuid
                                                            :path "evidence/preexisting-zero-sz.txt"
                                                            :content-type "text/plain"
                                                            :sha256 (sha256-hex big-bytes)})
                      h-cap ((:attach! app) {:target :settings/get
                                             :transform (fn [orig]
                                                          (fn [ctx] (assoc (orig ctx) :attachments/max-bytes 256)))})]
                  (try
                    (let [del ((:delete-file! att) app store {:uuid (:uuid doc)})
                          del2 ((:delete-file! att) app store {:uuid reg-uuid})]
                      (is (true? (:deleted del)))
                      (is (nil? (get @blobs (:uuid doc))))
                      (is (true? (:deleted del2)))
                      (is (nil? (get @blobs reg-uuid))))
                    (finally ((:detach! app) h-cap)))))

              (testing "P0-1: HTTP 502 after applied DELETE is classified ambiguous, retains backup, and restores on rollback"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc ((:upload! att) app store {:path "evidence/ambig-502-del.txt"
                                                     :content-type "text/plain"
                                                     :bytes (.getBytes "Survive 502 delete" StandardCharsets/UTF_8)})
                      uuid (:uuid doc)]
                  (swap! opts assoc :delete-502-after-apply? true)
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"HTTP 502"
                        (sql store true
                             (fn [_]
                               ((:delete-file! att) app store {:uuid uuid})))))
                  (is (= "Survive 502 delete" (String. ^bytes (get @blobs uuid) StandardCharsets/UTF_8))
                      "Ambiguous 502 DELETE must keep rollback armed and restore blob")))

              (testing "P0-2: resolve-file rehash followed by delete and outer rollback restores remote blob"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc ((:upload! att) app store {:path "evidence/rehash-del-rb.txt"
                                                     :content-type "text/plain"
                                                     :bytes (.getBytes "Original remote v1" StandardCharsets/UTF_8)})
                      uuid (:uuid doc)
                      disk-file (io/file ws-dir "evidence/rehash-del-rb.txt")]
                  ;; Locally edit file so resolve-file performs a metadata rehash update inside outer tx.
                  (spit disk-file "Locally modified v2" :encoding "UTF-8")
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"rehash-del-boom"
                        (sql store true
                             (fn [_]
                               ((:resolve-file att) app store {:uuid uuid})
                               ((:delete-file! att) app store {:uuid uuid})
                               (throw (ex-info "rehash-del-boom" {}))))))
                  (is (= "Original remote v1" (String. ^bytes (get @blobs uuid) StandardCharsets/UTF_8))
                      "Delete rollback after resolve-file refresh must match pre-refresh ancestor row and restore blob")))

              (testing "P0-3: delete rollback restores missing remote blob even if same UUID updated_at advanced during handoff"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc ((:upload! att) app store {:path "evidence/handoff-meta.txt"
                                                     :content-type "text/plain"
                                                     :bytes (.getBytes "Handoff bytes" StandardCharsets/UTF_8)})
                      uuid (:uuid doc)]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"handoff-boom"
                        (sql store true
                             (fn [{:keys [after-rollback!]}]
                               ((:delete-file! att) app store {:uuid uuid})
                               ;; LIFO: this hook runs BEFORE delete's restore-remote! hook after root rollback,
                               ;; simulating another process advancing updated_at without replacing the missing blob.
                               (after-rollback!
                                 (fn []
                                   (sql store true
                                        (fn [{:keys [execute!]}]
                                          (execute! "UPDATE workspace_files SET updated_at = '2099-01-01T00:00:00Z' WHERE uuid = ?"
                                                    uuid)))))
                               (throw (ex-info "handoff-boom" {}))))))
                  (is (= "Handoff bytes" (String. ^bytes (get @blobs uuid) StandardCharsets/UTF_8))
                      "Same-UUID metadata advancement with missing remote blob must still restore backup")))

              (testing "P0-4: warm overwrite/delete/sync reject same-length corrupt GET backup"
                (let [doc ((:upload! att) app store {:path "evidence/warm-corrupt.txt"
                                                     :content-type "text/plain"
                                                     :bytes (.getBytes "Authentic warm bytes!" StandardCharsets/UTF_8)})
                      uuid (:uuid doc)
                      sql ((:entrypoint-value app) :threads/sql)]
                  (swap! opts assoc :corrupt-same-len-get? true)
                  (try
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SHA-256"
                          ((:upload! att) app store {:path "evidence/warm-corrupt.txt"
                                                     :overwrite? true
                                                     :content-type "text/plain"
                                                     :bytes (.getBytes "Attempted overwrite" StandardCharsets/UTF_8)}))
                        "Warm overwrite must reject same-length corrupt remote backup")
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SHA-256"
                          (sql store true
                               (fn [_]
                                 ((:delete-file! att) app store {:uuid uuid}))))
                        "Warm delete must reject same-length corrupt remote backup")
                    ;; Also verify sync-file! rejects same-length corrupt GET even after local edit +
                    ;; resolve-file rehash AND in-memory cache eviction (using durable remote_sha256).
                    (swap! opts assoc :corrupt-same-len-get? false)
                    (spit (io/file ws-dir "evidence/warm-corrupt.txt") "Locally edited before sync" :encoding "UTF-8")
                    ((:resolve-file att) app store {:uuid uuid})
                    (when-let [st-var (find-var 'cordis.llm.runtime-state/attachments-rollback-state)]
                      (swap! @st-var assoc :remote-sha256-by-uuid {}))
                    (swap! opts assoc :corrupt-same-len-get? true)
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SHA-256"
                          ((:sync-file! att) app store {:uuid uuid}))
                        "Sync after restart/cache-eviction must verify durable remote_sha256 and reject same-length corrupt GET")
                    (finally
                      (swap! opts assoc :corrupt-same-len-get? false)))))

              (testing "P0-1: failed reconciliation deduplicates recovery receipt instead of 1->2->4->8 growth"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc ((:upload! att) app store {:path "evidence/dedup-rec.txt"
                                                     :content-type "text/plain"
                                                     :bytes (.getBytes "Dedup bytes" StandardCharsets/UTF_8)})
                      uuid (:uuid doc)
                      fail-writer? (atom false)
                      h-sql ((:attach! app) {:target :threads/sql
                                             :transform (fn [orig]
                                                          (fn [s write? f]
                                                            (if (and write? @fail-writer?)
                                                              (throw (ex-info "transient-recovery-writer-err" {}))
                                                              (orig s write? f))))})]
                  (try
                    (when-let [st-var (find-var 'cordis.llm.runtime-state/attachments-rollback-state)]
                      (swap! @st-var dissoc :failed-recoveries))
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"dedup-rb-boom"
                          (sql store true
                               (fn [{:keys [after-rollback!]}]
                                 ((:delete-file! att) app store {:uuid uuid})
                                 ;; LIFO: runs right before delete rollback hook, forcing writer error.
                                 (after-rollback! #(reset! fail-writer? true))
                                 (throw (ex-info "dedup-rb-boom" {}))))))
                    (is (= 1 (count ((:pending-recoveries att)))))
                    (dotimes [_ 3]
                      ((:reconcile-recoveries! att)))
                    (is (= 1 (count ((:pending-recoveries att))))
                        "Repeated failed reconciliations must deduplicate to 1 receipt, not 1->2->4->8")
                    (reset! fail-writer? false)
                    (let [rec-res ((:reconcile-recoveries! att))]
                      (is (= 1 (:reconciled rec-res)))
                      (is (= 0 (:remaining rec-res)))
                      (is (= "Dedup bytes" (String. ^bytes (get @blobs uuid) StandardCharsets/UTF_8))))
                    (finally
                      (reset! fail-writer? false)
                      ((:detach! app) h-sql)))))

              (testing "P0-3: overwrite rollback restores A even if reader rehashes still-published disk B during handoff"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc-a ((:upload! att) app store {:path "evidence/handoff-rehash-b.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Overwrite A-orig" StandardCharsets/UTF_8)})
                      uuid-a (:uuid doc-a)
                      disk-file (io/file ws-dir "evidence/handoff-rehash-b.txt")]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ow-handoff-boom"
                        (sql store true
                             (fn [{:keys [after-rollback!]}]
                               ((:upload! att) app store {:path "evidence/handoff-rehash-b.txt"
                                                          :overwrite? true
                                                          :content-type "text/plain"
                                                          :bytes (.getBytes "Overwrite B-new!" StandardCharsets/UTF_8)})
                               ;; LIFO: simulate another reader rehashing still-published disk B into SQLite A
                               ;; during the root-rollback handoff window before overwrite rollback acquires writer.
                               (after-rollback! #((:resolve-file att) app store {:uuid uuid-a}))
                               (throw (ex-info "ow-handoff-boom" {}))))))
                  (is (= "Overwrite A-orig" (slurp disk-file :encoding "UTF-8"))
                      "Overwrite rollback must restore A on disk even after handoff rehash of B")
                  (is (= "Overwrite A-orig" (String. ^bytes (get @blobs uuid-a) StandardCharsets/UTF_8))
                      "Overwrite rollback must restore A in remote storage even after handoff rehash of B")
                  (is (= (:sha256 doc-a) (:sha256 ((:resolve-file att) app store {:uuid uuid-a})))
                      "Overwrite rollback must restore A in SQLite even after handoff rehash of B")))

              (testing "P0-5 committed savepoint: second delete-file! inside savepoint stays idempotent and preserves restored A on commit"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc-a ((:upload! att) app store {:path "evidence/sp-double-commit.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Version A-keep" StandardCharsets/UTF_8)})
                      uuid-a (:uuid doc-a)
                      disk-file (io/file ws-dir "evidence/sp-double-commit.txt")]
                  (sql store true
                       (fn [_]
                         ((:with-import-tx! att) app store
                          (fn []
                            (let [doc-b ((:upload! att) app store {:path "evidence/sp-double-commit.txt"
                                                                   :overwrite? true
                                                                   :content-type "text/plain"
                                                                   :bytes (.getBytes "Version B-drop" StandardCharsets/UTF_8)})]
                              (sql store true
                                   (fn [_]
                                     (let [d1 ((:delete-file! att) app store {:uuid (:uuid doc-b)})
                                           d2 ((:delete-file! att) app store {:uuid (:uuid doc-b)})]
                                       (is (false? (:deleted d1)))
                                       (is (true? (:restored d1)))
                                       (is (false? (:deleted d2))
                                           "Second delete inside savepoint must NOT destroy restored A")
                                       (is (true? (:already-restored d2)))))))))))
                  (is (= "Version A-keep" (slurp disk-file :encoding "UTF-8")))
                  (is (= "Version A-keep" (String. ^bytes (get @blobs uuid-a) StandardCharsets/UTF_8)))
                  (is (= (:sha256 doc-a) (:sha256 ((:resolve-file att) app store {:uuid uuid-a}))))))

              (testing "P0-5: repeated delete-file! inside rolled-back savepoint preserves B then root rollback restores A"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc-a ((:upload! att) app store {:path "evidence/sp-double-del.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Version A-double" StandardCharsets/UTF_8)})
                      uuid-a (:uuid doc-a)
                      disk-file (io/file ws-dir "evidence/sp-double-del.txt")]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"outer-double-boom"
                        (sql store true
                             (fn [_]
                               ((:with-import-tx! att) app store
                                (fn []
                                  (let [doc-b ((:upload! att) app store {:path "evidence/sp-double-del.txt"
                                                                         :overwrite? true
                                                                         :content-type "text/plain"
                                                                         :bytes (.getBytes "Version B-double" StandardCharsets/UTF_8)})]
                                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"inner-double-boom"
                                          (sql store true
                                               (fn [_]
                                                 ;; First delete restores A inside savepoint; second must NOT clobber
                                                 ;; receipt R's backups as superseded.
                                                 ((:delete-file! att) app store {:uuid (:uuid doc-b)})
                                                 ((:delete-file! att) app store {:uuid (:uuid doc-b)})
                                                 (throw (ex-info "inner-double-boom" {}))))))
                                    ;; After savepoint rollback, B must be intact on SQL, disk, and remote.
                                    (is (= "Version B-double" (slurp disk-file :encoding "UTF-8")))
                                    (is (= "Version B-double" (String. ^bytes (get @blobs uuid-a) StandardCharsets/UTF_8)))
                                    (is (= (:sha256 doc-b) (:sha256 ((:resolve-file att) app store {:uuid uuid-a})))))
                                  (throw (ex-info "outer-double-boom" {}))))))))
                  ;; After outer root rollback, A must be intact on SQL, disk, and remote!
                  (is (= "Version A-double" (slurp disk-file :encoding "UTF-8"))
                      "Outer rollback after savepoint rollback must restore A on local disk")
                  (is (= "Version A-double" (String. ^bytes (get @blobs uuid-a) StandardCharsets/UTF_8))
                      "Outer rollback after savepoint rollback must restore A in remote storage")
                  (is (= (:sha256 doc-a) (:sha256 ((:resolve-file att) app store {:uuid uuid-a})))
                      "Outer rollback after savepoint rollback must restore A in SQLite")))

              (testing "P0-1: distinct overwrite receipts for same UUID/path keep separate keys and legacy vector migrates"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc ((:upload! att) app store {:path "evidence/two-receipts.txt"
                                                     :content-type "text/plain"
                                                     :bytes (.getBytes "Base V0" StandardCharsets/UTF_8)})
                      uuid (:uuid doc)
                      fail-writes (atom 0)
                      h-sql ((:attach! app) {:target :threads/sql
                                             :transform (fn [orig]
                                                          (fn [s write? f]
                                                            (if (and write?
                                                                     (pos? (long (first (swap-vals! fail-writes #(max 0 (dec %)))))))
                                                              (throw (ex-info "transient-two-rec-err" {}))
                                                              (orig s write? f))))})]
                  (try
                    (when-let [st-var (find-var 'cordis.llm.runtime-state/attachments-rollback-state)]
                      (swap! @st-var dissoc :failed-recoveries))
                    ;; Trigger two distinct overwrite rollback failures on the same UUID & path inside one tx.
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"two-rec-boom"
                          (sql store true
                               (fn [{:keys [after-rollback!]}]
                                 ((:upload! att) app store {:path "evidence/two-receipts.txt"
                                                            :overwrite? true
                                                            :content-type "text/plain"
                                                            :bytes (.getBytes "Body V1" StandardCharsets/UTF_8)})
                                 ((:upload! att) app store {:path "evidence/two-receipts.txt"
                                                            :overwrite? true
                                                            :content-type "text/plain"
                                                            :bytes (.getBytes "Body V2" StandardCharsets/UTF_8)})
                                 (after-rollback! #(reset! fail-writes 10))
                                 (throw (ex-info "two-rec-boom" {}))))))
                    (is (= 2 (count ((:pending-recoveries att))))
                        "Two distinct overwrite receipts for same UUID/path must NOT collide in recovery registry")
                    ;; Pass 1: fail ONLY the first recovery write (C->B) while allowing SQL for later entries;
                    ;; B->A MUST be deferred (not retired as :superseded discarding A's backup!).
                    (reset! fail-writes 1)
                    (let [p1 ((:reconcile-recoveries! att))]
                      (is (= 0 (:reconciled p1))
                          "When C->B fails again, B->A must NOT be retired as :superseded")
                      (is (= 2 (:remaining p1))))
                    ;; Pass 2: both C->B and B->A succeed cleanly in order, restoring Base V0 across disk/remote/SQL!
                    (reset! fail-writes 0)
                    (let [rec-res ((:reconcile-recoveries! att))]
                      (is (= 2 (:reconciled rec-res)))
                      (is (= 0 (:remaining rec-res)))
                      (is (= "Base V0" (slurp (io/file ws-dir "evidence/two-receipts.txt") :encoding "UTF-8")))
                      (is (= "Base V0" (String. ^bytes (get @blobs uuid) StandardCharsets/UTF_8)))
                      (is (= (:sha256 doc) (:sha256 ((:resolve-file att) app store {:uuid uuid})))))
                    ;; Legacy sequential vector in state cell (pre-reload format) must still migrate & reconcile.
                    (when-let [st-var (find-var 'cordis.llm.runtime-state/attachments-rollback-state)]
                      (let [ran (atom 0)]
                        (swap! @st-var assoc :failed-recoveries
                               [{:id "legacy-1" :op :restore-upload-state :uuid uuid
                                 :rel-lower "evidence/two-receipts.txt" :backup-paths ["/tmp/legacy-bak"]
                                 :retry! (fn [] (swap! ran inc) true)}])
                        (is (= 1 (count ((:pending-recoveries att))))
                            "Legacy vector recovery registry must be migrated, not treated as empty")
                        (let [r ((:reconcile-recoveries! att))]
                          (is (= 1 (:reconciled r)))
                          (is (= 1 @ran)))))
                    (finally
                      (reset! fail-writes 0)
                      ((:detach! app) h-sql)))))

              (testing "P0-1: competing committed D supersedes both stacked receipts C->B and B->A without deadlock"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc ((:upload! att) app store {:path "evidence/two-rec-superseded.txt"
                                                     :content-type "text/plain"
                                                     :bytes (.getBytes "Base A0" StandardCharsets/UTF_8)})
                      fail-writes (atom 0)
                      h-sql ((:attach! app) {:target :threads/sql
                                             :transform (fn [orig]
                                                          (fn [s write? f]
                                                            (if (and write?
                                                                     (pos? (long (first (swap-vals! fail-writes #(max 0 (dec %)))))))
                                                              (throw (ex-info "transient-sup-err" {}))
                                                              (orig s write? f))))})]
                  (try
                    (when-let [st-var (find-var 'cordis.llm.runtime-state/attachments-rollback-state)]
                      (swap! @st-var dissoc :failed-recoveries))
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"sup-two-boom"
                          (sql store true
                               (fn [{:keys [after-rollback!]}]
                                 ((:upload! att) app store {:path "evidence/two-rec-superseded.txt"
                                                            :overwrite? true
                                                            :content-type "text/plain"
                                                            :bytes (.getBytes "Body B1" StandardCharsets/UTF_8)})
                                 ((:upload! att) app store {:path "evidence/two-rec-superseded.txt"
                                                            :overwrite? true
                                                            :content-type "text/plain"
                                                            :bytes (.getBytes "Body C2" StandardCharsets/UTF_8)})
                                 (after-rollback! #(reset! fail-writes 10))
                                 (throw (ex-info "sup-two-boom" {}))))))
                    (is (= 2 (count ((:pending-recoveries att)))))
                    ;; Competing writer commits D (new UUID & bytes) superseding both C->B and B->A!
                    (reset! fail-writes 0)
                    (let [d-bytes (.getBytes "Competing D3" StandardCharsets/UTF_8)
                          d-uuid (str (java.util.UUID/randomUUID))
                          d-sha (cordis.fs/sha256-hex d-bytes)]
                      (swap! blobs assoc d-uuid d-bytes)
                      (spit (io/file ws-dir "evidence/two-rec-superseded.txt") "Competing D3" :encoding "UTF-8")
                      ((:register-remote! att) app store
                       {:uuid d-uuid :path "evidence/two-rec-superseded.txt"
                        :content-type "text/plain" :byte-size (alength d-bytes) :sha256 d-sha})
                      ;; Single reconciliation pass must retire BOTH C->B and B->A cleanly without sticking!
                      (let [rec-res ((:reconcile-recoveries! att))]
                        (is (= 2 (:reconciled rec-res))
                            "Both superseded stacked receipts must retire cleanly instead of deferring on each other")
                        (is (= 0 (:remaining rec-res)))
                        (is (= "Competing D3" (slurp (io/file ws-dir "evidence/two-rec-superseded.txt") :encoding "UTF-8")))
                        (is (= d-uuid (:uuid ((:resolve-file att) app store {:path "evidence/two-rec-superseded.txt"}))))))
                    (finally
                      (reset! fail-writes 0)
                      ((:detach! app) h-sql)))))

              (testing "P0-3: separately committed register-remote! of B on same UUID/inode is NOT clobbered by rollback of A"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc-a ((:upload! att) app store {:path "evidence/p03-reg-b.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "P03 Orig A" StandardCharsets/UTF_8)})
                      uuid-a (:uuid doc-a)
                      b-bytes (.getBytes "P03 Reg  B" StandardCharsets/UTF_8)
                      b-sha (cordis.fs/sha256-hex b-bytes)
                      disk-file (io/file ws-dir "evidence/p03-reg-b.txt")]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"p03-reg-boom"
                        (sql store true
                             (fn [{:keys [after-rollback!]}]
                               ((:upload! att) app store {:path "evidence/p03-reg-b.txt"
                                                          :overwrite? true
                                                          :content-type "text/plain"
                                                          :bytes b-bytes})
                               ;; LIFO: simulate a competing register-remote! committing B (same UUID & inode)
                               ;; with remote_sha256 = B before overwrite rollback acquires SQLite writer.
                               (after-rollback!
                                 (fn []
                                   ((:register-remote! att) app store
                                    {:uuid uuid-a :path "evidence/p03-reg-b.txt"
                                     :content-type "text/plain" :byte-size (alength b-bytes)
                                     :sha256 b-sha})))
                               (throw (ex-info "p03-reg-boom" {}))))))
                  (is (= "P03 Reg  B" (slurp disk-file :encoding "UTF-8"))
                      "Separately committed register-remote! of B must survive rollback of A")
                  (is (= "P03 Reg  B" (String. ^bytes (get @blobs uuid-a) StandardCharsets/UTF_8)))
                  (is (= b-sha (:sha256 ((:resolve-file att) app store {:uuid uuid-a}))))))

              (testing "P0-3: reader rehash when remote ALREADY held B before upload still restores unsynced local A"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      b-bytes (.getBytes "Already Remote B!" StandardCharsets/UTF_8)
                      doc-b ((:upload! att) app store {:path "evidence/p03-remote-already-b.txt"
                                                       :content-type "text/plain"
                                                       :bytes b-bytes})
                      uuid-f (:uuid doc-b)
                      disk-file (io/file ws-dir "evidence/p03-remote-already-b.txt")]
                  ;; Locally edit to unsynced A and rehash SQLite so row is (sha256=A, remote_sha256=B).
                  (spit disk-file "Unsynced Local A!" :encoding "UTF-8")
                  (let [doc-a ((:resolve-file att) app store {:uuid uuid-f})]
                    (is (not= (:sha256 doc-b) (:sha256 doc-a)))
                    ;; Overwrite publishes B inside rolled-back tx; concurrent reader rehashes disk B
                    ;; leaving remote_sha256 unchanged at B.
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"p03-already-b-boom"
                          (sql store true
                               (fn [{:keys [after-rollback!]}]
                                 ((:upload! att) app store {:path "evidence/p03-remote-already-b.txt"
                                                            :overwrite? true
                                                            :content-type "text/plain"
                                                            :bytes b-bytes})
                                 (after-rollback! #((:resolve-file att) app store {:uuid uuid-f}))
                                 (throw (ex-info "p03-already-b-boom" {}))))))
                    (is (= "Unsynced Local A!" (slurp disk-file :encoding "UTF-8"))
                        "Rollback must restore unsynced local A even when remote already held B before upload")
                    (is (= (:sha256 doc-a) (:sha256 ((:resolve-file att) app store {:uuid uuid-f}))))
                    (is (= "Already Remote B!" (String. ^bytes (get @blobs uuid-f) StandardCharsets/UTF_8))))))

              (testing "P0-3: competing empty->B register-remote! on digestless row with remote bytes B is NOT overwritten by rollback"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      b-bytes (.getBytes "Digestless Rem B!" StandardCharsets/UTF_8)
                      b-sha (cordis.fs/sha256-hex b-bytes)
                      doc-b ((:upload! att) app store {:path "evidence/p03-digestless-b.txt"
                                                       :content-type "text/plain"
                                                       :bytes b-bytes})
                      uuid-f (:uuid doc-b)]
                  ;; Clear both sha256 and remote_sha256 to simulate a digestless row while remote already holds B.
                  (sql store true
                       (fn [{:keys [execute!]}]
                         (execute! "UPDATE workspace_files SET sha256 = '', remote_sha256 = '' WHERE uuid = ?" uuid-f)))
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"p03-digestless-boom"
                        (sql store true
                             (fn [{:keys [after-rollback!]}]
                               ((:upload! att) app store {:path "evidence/p03-digestless-b.txt"
                                                          :overwrite? true
                                                          :content-type "text/plain"
                                                          :bytes b-bytes})
                               (after-rollback!
                                 (fn []
                                   ((:register-remote! att) app store
                                    {:uuid uuid-f :path "evidence/p03-digestless-b.txt"
                                     :content-type "text/plain" :byte-size (alength b-bytes) :sha256 b-sha})))
                               (throw (ex-info "p03-digestless-boom" {}))))))
                  (let [row (sql store false
                                 (fn [{:keys [query]}]
                                   (first (query "SELECT sha256, remote_sha256 FROM workspace_files WHERE uuid = ?" uuid-f))))]
                    (is (= b-sha (:sha256 row))
                        "Competing empty->B registration must be treated as :superseded, not overwritten back to empty")
                    (is (= b-sha (:remote_sha256 row))))))

              (testing "P0-3: prior local A + durable remote B + competing same-UUID register-remote! of B (new original_path) returns :superseded"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      b-bytes (.getBytes "Competing SameRem B!" StandardCharsets/UTF_8)
                      b-sha (cordis.fs/sha256-hex b-bytes)
                      doc-b ((:upload! att) app store {:path "evidence/p03-same-rem-b-reg.txt"
                                                       :content-type "text/plain"
                                                       :bytes b-bytes})
                      uuid-f (:uuid doc-b)
                      disk-file (io/file ws-dir "evidence/p03-same-rem-b-reg.txt")]
                  ;; Locally edit to unsynced A and rehash SQLite so row is (sha256=A, remote_sha256=B).
                  (spit disk-file "Unsynced Local A!!!" :encoding "UTF-8")
                  (let [doc-a ((:resolve-file att) app store {:uuid uuid-f})]
                    (is (not= b-sha (:sha256 doc-a)))
                    ;; Overwrite publishes B inside rolled-back tx; competing register-remote! commits B
                    ;; (leaving remote_sha256=B unchanged!) with a NEW original_path!
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"p03-samerem-reg-boom"
                          (sql store true
                               (fn [{:keys [after-rollback!]}]
                                 ((:upload! att) app store {:path "evidence/p03-same-rem-b-reg.txt"
                                                            :overwrite? true
                                                            :content-type "text/plain"
                                                            :bytes b-bytes})
                                 (after-rollback!
                                   (fn []
                                     ((:register-remote! att) app store
                                      {:uuid uuid-f :path "evidence/p03-same-rem-b-reg.txt"
                                       :original-path "incoming/competing-b.txt"
                                       :content-type "text/plain" :byte-size (alength b-bytes) :sha256 b-sha})))
                                 (throw (ex-info "p03-samerem-reg-boom" {}))))))
                    (let [row (sql store false
                                   (fn [{:keys [query]}]
                                     (first (query "SELECT sha256, remote_sha256, original_path FROM workspace_files WHERE uuid = ?" uuid-f))))]
                      (is (= "Competing SameRem B!" (slurp disk-file :encoding "UTF-8"))
                          "Competing register-remote! of B with unchanged remote_sha256 must survive rollback via write_gen")
                      (is (= b-sha (:sha256 row)))
                      (is (= b-sha (:remote_sha256 row)))
                      (is (= "incoming/competing-b.txt" (:original_path row))
                          "Competing register-remote!'s original_path must NOT be clobbered back to A"))))

              (testing "P0-3 stacked A->B->C rollback: competing C registration survives while reader rehash of C restores A"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      ;; Case (a): stacked A->B->C rolled back to A, competing register-remote! of C advances A's write_gen
                      ;; (matching B's discarded write_gen!) — must return :superseded and keep C + its original_path!
                      doc-a1 ((:upload! att) app store {:path "evidence/p03-stack-comp.txt"
                                                        :content-type "text/plain"
                                                        :bytes (.getBytes "Stack Comp A" StandardCharsets/UTF_8)})
                      uuid-1 (:uuid doc-a1)
                      c1-bytes (.getBytes "Stack Comp C" StandardCharsets/UTF_8)
                      c1-sha (cordis.fs/sha256-hex c1-bytes)
                      disk-1 (io/file ws-dir "evidence/p03-stack-comp.txt")]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"p03-stack-comp-boom"
                        (sql store true
                             (fn [{:keys [after-rollback!]}]
                               ((:upload! att) app store {:path "evidence/p03-stack-comp.txt"
                                                          :overwrite? true
                                                          :content-type "text/plain"
                                                          :bytes (.getBytes "Stack Comp B" StandardCharsets/UTF_8)})
                               ((:upload! att) app store {:path "evidence/p03-stack-comp.txt"
                                                          :overwrite? true
                                                          :content-type "text/plain"
                                                          :bytes c1-bytes})
                               (after-rollback!
                                 (fn []
                                   ((:register-remote! att) app store
                                    {:uuid uuid-1 :path "evidence/p03-stack-comp.txt"
                                     :original-path "incoming/stacked-c.txt"
                                     :content-type "text/plain" :byte-size (alength c1-bytes) :sha256 c1-sha})))
                               (throw (ex-info "p03-stack-comp-boom" {}))))))
                  (let [row (sql store false
                                 (fn [{:keys [query]}]
                                   (first (query "SELECT sha256, original_path FROM workspace_files WHERE uuid = ?" uuid-1))))]
                    (is (= "Stack Comp C" (slurp disk-1 :encoding "UTF-8"))
                        "Stacked A->B->C rollback must NOT overwrite competing registration of C with intermediate B")
                    (is (= c1-sha (:sha256 row)))
                    (is (= "incoming/stacked-c.txt" (:original_path row)))))

                ;; Case (b): stacked A->B->C rolled back to A, concurrent reader rehashes still-published disk C
                ;; (leaving write_gen at A's root gen) — BOTH receipts must restore all the way back to A!
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc-a2 ((:upload! att) app store {:path "evidence/p03-stack-rehash.txt"
                                                        :content-type "text/plain"
                                                        :bytes (.getBytes "Stack Rehash A" StandardCharsets/UTF_8)})
                      uuid-2 (:uuid doc-a2)
                      disk-2 (io/file ws-dir "evidence/p03-stack-rehash.txt")]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"p03-stack-rehash-boom"
                        (sql store true
                             (fn [{:keys [after-rollback!]}]
                               ((:upload! att) app store {:path "evidence/p03-stack-rehash.txt"
                                                          :overwrite? true
                                                          :content-type "text/plain"
                                                          :bytes (.getBytes "Stack Rehash B" StandardCharsets/UTF_8)})
                               ((:upload! att) app store {:path "evidence/p03-stack-rehash.txt"
                                                          :overwrite? true
                                                          :content-type "text/plain"
                                                          :bytes (.getBytes "Stack Rehash C" StandardCharsets/UTF_8)})
                               (after-rollback! #((:resolve-file att) app store {:uuid uuid-2}))
                               (throw (ex-info "p03-stack-rehash-boom" {}))))))
                  (is (= "Stack Rehash A" (slurp disk-2 :encoding "UTF-8"))
                      "Stacked A->B->C rollback after reader rehash of C must restore all the way back to A")
                  (is (= "Stack Rehash A" (String. ^bytes (get @blobs uuid-2) StandardCharsets/UTF_8)))
                  (is (= (:sha256 doc-a2) (:sha256 ((:resolve-file att) app store {:uuid uuid-2}))))))

              (testing "P0-3 import-scope rollback (restore-sql? true): overwrite(gen 2) rollback must NOT erase later register-remote!(gen 3)"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc-a ((:upload! att) app store {:path "evidence/p03-import-gen.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Import Gen A" StandardCharsets/UTF_8)})
                      uuid-f (:uuid doc-a)
                      b-bytes (.getBytes "Import Gen B" StandardCharsets/UTF_8)
                      b-sha (cordis.fs/sha256-hex b-bytes)
                      disk-f (io/file ws-dir "evidence/p03-import-gen.txt")]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"import-gen-boom"
                        ((:with-import-tx! att) app store
                         (fn []
                           ;; Overwrite A(gen 1) -> B(gen 2) inside import scope (not inside outer SQL tx).
                           ((:upload! att) app store {:path "evidence/p03-import-gen.txt"
                                                      :overwrite? true
                                                      :content-type "text/plain"
                                                      :bytes b-bytes})
                           ;; Later competing same-UUID, same-SHA registration advances write_gen 2 -> 3 with new original_path.
                           ((:register-remote! att) app store
                            {:uuid uuid-f :path "evidence/p03-import-gen.txt"
                             :original-path "incoming/gen3-winner.txt"
                             :content-type "text/plain" :byte-size (alength b-bytes) :sha256 b-sha})
                           (throw (ex-info "import-gen-boom" {}))))))
                  (let [row (sql store false
                                 (fn [{:keys [query]}]
                                   (first (query "SELECT sha256, original_path, write_gen FROM workspace_files WHERE uuid = ?" uuid-f))))]
                    (is (= "Import Gen B" (slurp disk-f :encoding "UTF-8"))
                        "Import-scope rollback of gen 2 must treat competing gen 3 registration as :superseded")
                    (is (= b-sha (:sha256 row)))
                    (is (= "incoming/gen3-winner.txt" (:original_path row))
                        "Import-scope rollback of gen 2 must NOT erase gen 3 registration's original_path"))))

              (testing "P0-3 nested savepoint A->B->C rollback + reader rehash restores B and lets outer tx commit B"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc-a ((:upload! att) app store {:path "evidence/p03-nested-sp-rehash.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Nested SP A!" StandardCharsets/UTF_8)})
                      uuid-f (:uuid doc-a)
                      b-bytes (.getBytes "Nested SP B!" StandardCharsets/UTF_8)
                      b-sha (cordis.fs/sha256-hex b-bytes)
                      disk-f (io/file ws-dir "evidence/p03-nested-sp-rehash.txt")]
                  (sql store true
                       (fn [_]
                         ;; Outer overwrite A(gen 1) -> B(gen 2).
                         ((:upload! att) app store {:path "evidence/p03-nested-sp-rehash.txt"
                                                    :overwrite? true
                                                    :content-type "text/plain"
                                                    :bytes b-bytes})
                         ;; Inner savepoint overwrites B(gen 2) -> C(gen 3), then rolls back with a reader
                         ;; rehash of C (leaving write_gen=2, matching savepoint baseline B!).
                         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"nested-sp-rehash-boom"
                               (sql store true
                                    (fn [{:keys [after-rollback!]}]
                                      ((:upload! att) app store {:path "evidence/p03-nested-sp-rehash.txt"
                                                                 :overwrite? true
                                                                 :content-type "text/plain"
                                                                 :bytes (.getBytes "Nested SP C!" StandardCharsets/UTF_8)})
                                      (after-rollback! #((:resolve-file att) app store {:uuid uuid-f}))
                                      (throw (ex-info "nested-sp-rehash-boom" {}))))))))
                  ;; Outer tx committed B — disk, remote, and SQLite must all be B (NOT C)!
                  (is (= "Nested SP B!" (slurp disk-f :encoding "UTF-8"))
                      "Nested savepoint rollback after reader rehash must restore B, not leave C")
                  (is (= "Nested SP B!" (String. ^bytes (get @blobs uuid-f) StandardCharsets/UTF_8)))
                  (is (= b-sha (:sha256 ((:resolve-file att) app store {:uuid uuid-f}))))))

              (testing "P0-3 create-receipt import rollback (restore-sql? true): gen-1 create must NOT delete competing gen-2 registration"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      c-bytes (.getBytes "Create Gen1 Body" StandardCharsets/UTF_8)
                      c-sha (cordis.fs/sha256-hex c-bytes)
                      created-uuid (atom nil)
                      disk-f (io/file ws-dir "evidence/p03-create-gen.txt")]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"create-gen-boom"
                        ((:with-import-tx! att) app store
                         (fn []
                           (let [doc ((:upload! att) app store {:path "evidence/p03-create-gen.txt"
                                                                :content-type "text/plain"
                                                                :bytes c-bytes})]
                             (reset! created-uuid (:uuid doc))
                             ;; Competing same-UUID/same-SHA registration advances write_gen 1 -> 2.
                             ((:register-remote! att) app store
                              {:uuid (:uuid doc) :path "evidence/p03-create-gen.txt"
                               :original-path "incoming/create-gen2.txt"
                               :content-type "text/plain" :byte-size (alength c-bytes) :sha256 c-sha})
                             (throw (ex-info "create-gen-boom" {})))))))
                  (let [row (sql store false
                                 (fn [{:keys [query]}]
                                   (first (query "SELECT sha256, original_path, write_gen FROM workspace_files WHERE uuid = ?" @created-uuid))))]
                    (is (= "Create Gen1 Body" (slurp disk-f :encoding "UTF-8"))
                        "Create receipt gen-1 import rollback must treat competing gen-2 registration as :superseded")
                    (is (= c-sha (:sha256 row)))
                    (is (= "incoming/create-gen2.txt" (:original_path row)))
                    (is (= 2 (:write_gen row))))))

              (testing "P0-3 sibling savepoints: sp1(C release) -> sp2(D rollback + rehash) restores C, not superseded by sp1's B"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc-a ((:upload! att) app store {:path "evidence/p03-sibling-sp.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Sibling A" StandardCharsets/UTF_8)})
                      uuid-f (:uuid doc-a)
                      c-bytes (.getBytes "Sibling C" StandardCharsets/UTF_8)
                      c-sha (cordis.fs/sha256-hex c-bytes)
                      disk-f (io/file ws-dir "evidence/p03-sibling-sp.txt")]
                  (sql store true
                       (fn [_]
                         ;; Root writes B(gen 2).
                         ((:upload! att) app store {:path "evidence/p03-sibling-sp.txt"
                                                    :overwrite? true
                                                    :content-type "text/plain"
                                                    :bytes (.getBytes "Sibling B" StandardCharsets/UTF_8)})
                         ;; Sibling savepoint 1 (depth 2) writes C(gen 3) and RELEASES.
                         (sql store true
                              (fn [_]
                                ((:upload! att) app store {:path "evidence/p03-sibling-sp.txt"
                                                           :overwrite? true
                                                           :content-type "text/plain"
                                                           :bytes c-bytes})))
                         ;; Sibling savepoint 2 (depth 2) writes D(gen 4) and ROLLS BACK with a reader rehash of D
                         ;; (leaving write_gen = 3 matching C, NOT sibling 1's baseline B gen 2!).
                         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"sibling-sp2-boom"
                               (sql store true
                                    (fn [{:keys [after-rollback!]}]
                                      ((:upload! att) app store {:path "evidence/p03-sibling-sp.txt"
                                                                 :overwrite? true
                                                                 :content-type "text/plain"
                                                                 :bytes (.getBytes "Sibling D" StandardCharsets/UTF_8)})
                                      (after-rollback! #((:resolve-file att) app store {:uuid uuid-f}))
                                      (throw (ex-info "sibling-sp2-boom" {}))))))))
                  (is (= "Sibling C" (slurp disk-f :encoding "UTF-8"))
                      "Sibling savepoint 2 rollback after reader rehash must restore C, not let root commit D")
                  (is (= "Sibling C" (String. ^bytes (get @blobs uuid-f) StandardCharsets/UTF_8)))
                  (is (= c-sha (:sha256 ((:resolve-file att) app store {:uuid uuid-f}))))))

              (testing "P0-3 nested retry baseline: failed nested B->C remote PUT retried after outer commit restores B"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc-a ((:upload! att) app store {:path "evidence/p03-nested-retry.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Nested Retry A" StandardCharsets/UTF_8)})
                      uuid-f (:uuid doc-a)
                      b-bytes (.getBytes "Nested Retry B" StandardCharsets/UTF_8)
                      b-sha (cordis.fs/sha256-hex b-bytes)
                      disk-f (io/file ws-dir "evidence/p03-nested-retry.txt")]
                  (try
                    (when-let [st-var (find-var 'cordis.llm.runtime-state/attachments-rollback-state)]
                      (swap! @st-var dissoc :failed-recoveries))
                    (sql store true
                         (fn [_]
                           ;; Outer writes B(gen 2).
                           ((:upload! att) app store {:path "evidence/p03-nested-retry.txt"
                                                      :overwrite? true
                                                      :content-type "text/plain"
                                                      :bytes b-bytes})
                           ;; Inner writes C(gen 3), then rolls back while remote PUT fails transiently.
                           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"nested-put-fail-boom"
                                 (sql store true
                                      (fn [{:keys [after-rollback!]}]
                                        ((:upload! att) app store {:path "evidence/p03-nested-retry.txt"
                                                                   :overwrite? true
                                                                   :content-type "text/plain"
                                                                   :bytes (.getBytes "Nested Retry C" StandardCharsets/UTF_8)})
                                        (after-rollback! #(swap! opts assoc :stale-epoch? true))
                                        (throw (ex-info "nested-put-fail-boom" {}))))))
                           ;; Outer tx commits B(gen 2)!
                           ))
                    ;; Rehash C into SQLite after outer commit (leaving write_gen=2 matching pinned B!)
                    ;; then re-enable remote PUT and reconcile — must restore B, NOT retire against A(gen 1)!
                    (swap! opts assoc :stale-epoch? false)
                    ((:resolve-file att) app store {:uuid uuid-f})
                    (let [rec ((:reconcile-recoveries! att))]
                      (is (= 1 (:reconciled rec)))
                      (is (= 0 (:remaining rec))))
                    (is (= "Nested Retry B" (slurp disk-f :encoding "UTF-8"))
                        "Queued nested savepoint retry after outer commit must restore pinned baseline B, not retire")
                    (is (= "Nested Retry B" (String. ^bytes (get @blobs uuid-f) StandardCharsets/UTF_8)))
                    (is (= b-sha (:sha256 ((:resolve-file att) app store {:uuid uuid-f}))))
                    (finally
                      (swap! opts assoc :stale-epoch? false)))))

              (testing "P0-3 register-remote! -> upload! C in same root tx -> root rollback + rehash restores A(gen 1)"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      a-bytes (.getBytes "RegThenUp A1" StandardCharsets/UTF_8)
                      a-sha (cordis.fs/sha256-hex a-bytes)
                      doc-a ((:upload! att) app store {:path "evidence/p03-reg-then-up.txt"
                                                       :content-type "text/plain"
                                                       :bytes a-bytes})
                      uuid-f (:uuid doc-a)
                      disk-f (io/file ws-dir "evidence/p03-reg-then-up.txt")]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"reg-then-up-boom"
                        (sql store true
                             (fn [{:keys [after-rollback!]}]
                               ;; register-remote! advances A(gen 1 -> gen 2) inside root tx (must push :tx-path!).
                               ((:register-remote! att) app store
                                {:uuid uuid-f :path "evidence/p03-reg-then-up.txt"
                                 :original-path "incoming/temp-reg.txt"
                                 :content-type "text/plain" :byte-size (alength a-bytes) :sha256 a-sha})
                               ;; upload! overwrites to C(gen 3) in same root tx.
                               ((:upload! att) app store {:path "evidence/p03-reg-then-up.txt"
                                                          :overwrite? true
                                                          :content-type "text/plain"
                                                          :bytes (.getBytes "RegThenUp C3" StandardCharsets/UTF_8)})
                               ;; Reader rehashes C at rolled-back root gen 1!
                               (after-rollback! #((:resolve-file att) app store {:uuid uuid-f}))
                               (throw (ex-info "reg-then-up-boom" {}))))))
                  (is (= "RegThenUp A1" (slurp disk-f :encoding "UTF-8"))
                      "register-remote! must push :tx-path so root rollback + rehash selects A(gen 1) and restores A")
                  (is (= "RegThenUp A1" (String. ^bytes (get @blobs uuid-f) StandardCharsets/UTF_8)))
                  (is (= a-sha (:sha256 ((:resolve-file att) app store {:uuid uuid-f}))))))

              (testing "P0-3 ancestor rollback overrides nested failed retry pin (B->C fail -> root rollback to A + rehash -> reconcile restores A)"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      a-bytes (.getBytes "AncOverride A" StandardCharsets/UTF_8)
                      a-sha (cordis.fs/sha256-hex a-bytes)
                      doc-a ((:upload! att) app store {:path "evidence/p03-anc-override.txt"
                                                       :content-type "text/plain"
                                                       :bytes a-bytes})
                      uuid-f (:uuid doc-a)
                      disk-f (io/file ws-dir "evidence/p03-anc-override.txt")]
                  (try
                    (when-let [st-var (find-var 'cordis.llm.runtime-state/attachments-rollback-state)]
                      (swap! @st-var dissoc :failed-recoveries))
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"outer-also-rolls-back"
                          (sql store true
                               (fn [_]
                                 ;; Root writes B(gen 2).
                                 ((:upload! att) app store {:path "evidence/p03-anc-override.txt"
                                                            :overwrite? true
                                                            :content-type "text/plain"
                                                            :bytes (.getBytes "AncOverride B" StandardCharsets/UTF_8)})
                                 ;; Nested writes C(gen 3), fails remote restore (pins B(gen 2)).
                                 (is (thrown-with-msg? clojure.lang.ExceptionInfo #"inner-put-fail"
                                       (sql store true
                                            (fn [{:keys [after-rollback!]}]
                                              ((:upload! att) app store {:path "evidence/p03-anc-override.txt"
                                                                         :overwrite? true
                                                                         :content-type "text/plain"
                                                                         :bytes (.getBytes "AncOverride C" StandardCharsets/UTF_8)})
                                              (after-rollback! #(swap! opts assoc :stale-epoch? true))
                                              (throw (ex-info "inner-put-fail" {}))))))
                                 ;; Root ALSO rolls back to A(gen 1) — must override nested retry's pin to A(gen 1)!
                                 (throw (ex-info "outer-also-rolls-back" {}))))))
                    ;; Reader rehashes C at rolled-back root gen 1, then remote recovers and reconcile runs.
                    (swap! opts assoc :stale-epoch? false)
                    ((:resolve-file att) app store {:uuid uuid-f})
                    (let [rec ((:reconcile-recoveries! att))]
                      (is (= 2 (:reconciled rec)))
                      (is (= 0 (:remaining rec))))
                    (is (= "AncOverride A" (slurp disk-f :encoding "UTF-8"))
                        "Ancestor rollback must override descendant retry pin so reconcile restores all the way to A")
                    (is (= "AncOverride A" (String. ^bytes (get @blobs uuid-f) StandardCharsets/UTF_8)))
                    (is (= a-sha (:sha256 ((:resolve-file att) app store {:uuid uuid-f}))))
                    (finally
                      (swap! opts assoc :stale-epoch? false)))))

              (testing "P0-3 released child register-remote! (gen 1->2) -> sibling failed C restore -> root rollback + rehash -> reconcile restores A(gen 1)"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      a-bytes (.getBytes "RelChildReg A" StandardCharsets/UTF_8)
                      a-sha (cordis.fs/sha256-hex a-bytes)
                      doc-a ((:upload! att) app store {:path "evidence/p03-rel-child-sib.txt"
                                                       :content-type "text/plain"
                                                       :bytes a-bytes})
                      uuid-f (:uuid doc-a)
                      disk-f (io/file ws-dir "evidence/p03-rel-child-sib.txt")]
                  (try
                    (when-let [st-var (find-var 'cordis.llm.runtime-state/attachments-rollback-state)]
                      (swap! @st-var dissoc :failed-recoveries))
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"root-rb-after-sibs"
                          (sql store true
                               (fn [_]
                                 ;; Child savepoint 1 runs register-remote! (gen 1 -> gen 2) and RELEASES to root.
                                 (sql store true
                                      (fn [_]
                                        ((:register-remote! att) app store
                                         {:uuid uuid-f :path "evidence/p03-rel-child-sib.txt"
                                          :original-path "incoming/sp1-reg.txt"
                                          :content-type "text/plain" :byte-size (alength a-bytes) :sha256 a-sha})))
                                 ;; Sibling savepoint 2 uploads C (gen 3), fails remote restore (pins gen 2).
                                 (is (thrown-with-msg? clojure.lang.ExceptionInfo #"sp2-c-fail"
                                       (sql store true
                                            (fn [{:keys [after-rollback!]}]
                                              ((:upload! att) app store {:path "evidence/p03-rel-child-sib.txt"
                                                                         :overwrite? true
                                                                         :content-type "text/plain"
                                                                         :bytes (.getBytes "RelChildReg C" StandardCharsets/UTF_8)})
                                              (after-rollback! #(swap! opts assoc :stale-epoch? true))
                                              (throw (ex-info "sp2-c-fail" {}))))))
                                 ;; Root rolls back to A(gen 1) — promoted sp1 hook must pass live root-id to override sp2's pin!
                                 (throw (ex-info "root-rb-after-sibs" {}))))))
                    (swap! opts assoc :stale-epoch? false)
                    ((:resolve-file att) app store {:uuid uuid-f})
                    (let [rec ((:reconcile-recoveries! att))]
                      (is (= 1 (:reconciled rec)))
                      (is (= 0 (:remaining rec))))
                    (is (= "RelChildReg A" (slurp disk-f :encoding "UTF-8"))
                        "Promoted child rollback hook must pass live root-id to override sibling pin and restore A(gen 1)")
                    (is (= "RelChildReg A" (String. ^bytes (get @blobs uuid-f) StandardCharsets/UTF_8)))
                    (is (= a-sha (:sha256 ((:resolve-file att) app store {:uuid uuid-f}))))
                    (finally
                      (swap! opts assoc :stale-epoch? false))))))

              (testing "P0-4: same-UUID digestless register-remote! after same-length local edit preserves durable remote_sha256"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc-a ((:upload! att) app store {:path "evidence/p04-retry.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Remote AAAA!" StandardCharsets/UTF_8)})
                      uuid-a (:uuid doc-a)
                      disk-file (io/file ws-dir "evidence/p04-retry.txt")]
                  ;; Locally edit with same byte length (12 bytes) and rehash SQLite sha256 to local B.
                  (spit disk-file "Local  BBBB!" :encoding "UTF-8")
                  (let [rehashed ((:resolve-file att) app store {:uuid uuid-a})]
                    (is (not= (:sha256 doc-a) (:sha256 rehashed))))
                  ;; Same-UUID digestless register-remote! retry must NOT overwrite remote_sha256 with local B.
                  ((:register-remote! att) app store
                   {:uuid uuid-a :path "evidence/p04-retry.txt"
                    :content-type "text/plain" :byte-size 12})
                  (let [row (sql store false
                                 (fn [{:keys [query]}]
                                   (first (query "SELECT sha256, remote_sha256 FROM workspace_files WHERE uuid = ?" uuid-a))))]
                    (is (= (:sha256 doc-a) (:remote_sha256 row))
                        "Digestless retry must keep remote_sha256 = authentic remote A, not local B"))
                  ;; Clear in-memory cache and sync local disk B back to remote — must succeed against authentic remote A!
                  (when-let [st-var (find-var 'cordis.llm.runtime-state/attachments-rollback-state)]
                    (swap! @st-var assoc :remote-sha256-by-uuid {}))
                  (let [synced ((:sync-file! att) app store {:uuid uuid-a})]
                    (is (= uuid-a (:uuid synced)))
                    (is (= "Local  BBBB!" (String. ^bytes (get @blobs uuid-a) StandardCharsets/UTF_8))))))

              (testing "P0-5: stacked overwrites A->B->C inside savepoint stay idempotent even with string UUID"
                (let [sql ((:entrypoint-value app) :threads/sql)
                      doc-a ((:upload! att) app store {:path "evidence/p05-stacked.txt"
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Stacked A" StandardCharsets/UTF_8)})
                      uuid-a (:uuid doc-a)
                      disk-file (io/file ws-dir "evidence/p05-stacked.txt")]
                  (sql store true
                       (fn [_]
                         ((:with-import-tx! att) app store
                          (fn []
                            ((:upload! att) app store {:path "evidence/p05-stacked.txt"
                                                       :overwrite? true
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Stacked B" StandardCharsets/UTF_8)})
                            ((:upload! att) app store {:path "evidence/p05-stacked.txt"
                                                       :overwrite? true
                                                       :content-type "text/plain"
                                                       :bytes (.getBytes "Stacked C" StandardCharsets/UTF_8)})
                            (sql store true
                                 (fn [_]
                                   ;; Pass plain string UUID (not {:uuid ...} map) for both deletes.
                                   (let [d1 ((:delete-file! att) app store uuid-a)
                                         d2 ((:delete-file! att) app store uuid-a)]
                                     (is (false? (:deleted d1)))
                                     (is (true? (:restored d1)))
                                     (is (false? (:deleted d2))
                                         "String-UUID second delete inside savepoint must NOT skip to older receipt or SQL DELETE")
                                     (is (false? (:restored d2)))
                                     (is (true? (:already-restored d2))))))))))
                  (is (= "Stacked B" (slurp disk-file :encoding "UTF-8"))
                      "Stacked overwrite A->B->C with idempotent double delete must settle on B, not A or deleted")
                  (is (= "Stacked B" (String. ^bytes (get @blobs uuid-a) StandardCharsets/UTF_8)))))
              (finally
                ((:close! app))))))))))
