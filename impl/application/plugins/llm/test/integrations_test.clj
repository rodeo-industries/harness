(ns integrations-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cordis :as cordis]
            [cordis.fs :as fs])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.io File RandomAccessFile]
           [java.net InetAddress InetSocketAddress URI URLDecoder]
           [java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files LinkOption]
           [java.nio.file.attribute PosixFilePermissions]
           [java.security MessageDigest SecureRandom]
           [java.util Base64]
           [java.util.concurrent CountDownLatch TimeUnit]))

(def ^:private plugins-dir
  (-> (io/resource "integrations_test.clj") io/file .getParentFile .getParentFile .getParentFile))

(def ^:private base-plugins-dir
  (io/file (.getParentFile (.getParentFile (io/file (io/resource "cordis.clj")))) "plugins"))

(def ^:private plugin-path [plugins-dir base-plugins-dir])

(defn- with-temp-dir [f]
  (let [dir (.toFile (Files/createTempDirectory "cordis-integrations-test-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try
      (f dir)
      (finally
        (fs/delete-tree-quietly! dir)))))

(defn- random-master-key []
  (let [bs (byte-array 32)]
    (.nextBytes (SecureRandom.) bs)
    (.encodeToString (Base64/getEncoder) bs)))

(defn- sha256-b64url [^String s]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s StandardCharsets/UTF_8))]
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) digest)))

(defn- parse-qs [qs]
  (if (str/blank? qs)
    {}
    (into {}
          (map (fn [p]
                 (let [[k v] (str/split p #"=" 2)]
                   [(URLDecoder/decode k "UTF-8")
                    (if v (URLDecoder/decode v "UTF-8") "")])))
          (remove str/blank? (str/split qs #"&")))))

(defn- start-mock-http!
  "Start a loopback mock HTTP server calling (handler {:method :path :query :headers :body})."
  [handler]
  (let [^HttpServer server (HttpServer/create (InetSocketAddress. (InetAddress/getByName "127.0.0.1") 0) 8)
        port (.getPort (.getAddress server))]
    (.createContext server "/"
      (reify HttpHandler
        (handle [_ ex]
          (let [^HttpExchange ex ex]
            (try
              (let [uri (.getRequestURI ex)
                    headers (into {} (map (fn [[k vs]] [(str/lower-case k) (str/join ", " vs)])) (.getRequestHeaders ex))
                    body (String. (.readAllBytes (.getRequestBody ex)) StandardCharsets/UTF_8)
                    req {:method (keyword (str/lower-case (.getRequestMethod ex)))
                         :path (.getRawPath uri)
                         :query (parse-qs (.getRawQuery uri))
                         :raw-query (.getRawQuery uri)
                         :headers headers
                         :body body}
                    {:keys [status headers body] :or {status 200 headers {} body ""}} (handler req)
                    ^bytes bs (cond
                                (bytes? body) body
                                (string? body) (.getBytes ^String body StandardCharsets/UTF_8)
                                :else (.getBytes (json/write-str body) StandardCharsets/UTF_8))
                    rh (.getResponseHeaders ex)]
                (doseq [[k v] (merge {"Content-Type" "application/json; charset=utf-8"} headers)]
                  (.set rh ^String k (str v)))
                (.sendResponseHeaders ex (int status) (alength bs))
                (with-open [out (.getResponseBody ex)]
                  (.write out bs)))
              (catch Throwable e
                (let [bs (.getBytes (str "Mock error: " (.getMessage e)) StandardCharsets/UTF_8)]
                  (.sendResponseHeaders ex 500 (alength bs))
                  (with-open [out (.getResponseBody ex)] (.write out bs))))))
          nil)))
    (.start server)
    {:url (str "http://127.0.0.1:" port)
     :port port
     :stop! #(.stop server 0)}))

(defn- make-test-app [dir settings-map]
  (let [ws (io/file dir "workspace")
        _ (.mkdirs ws)
        app (cordis/application {:plugin-path plugin-path
                                 :host-config {:workspace/root (.getCanonicalPath ws)}})
        {:keys [register-plugin! register-entrypoint]} app]
    (register-entrypoint :settings/defaults settings-map)
    (register-entrypoint :settings/get (fn [_] settings-map))
    (register-entrypoint :settings/set! (fn [_ v] v))
    (doseq [id ["cordis/plugins/secrets"
                "cordis/plugins/llm/libraries"
                "cordis/plugins/llm/common"
                "cordis/plugins/llm/sqlite"
                "cordis/plugins/llm/events"
                "cordis/plugins/llm/threads"
                "cordis/plugins/llm/runs"
                "cordis/plugins/llm/attachments"
                "cordis/plugins/llm/server"
                "cordis/plugins/integrations/core"
                "cordis/plugins/integrations/google"
                "cordis/plugins/integrations/ms365"]]
      (register-plugin! id))
    app))

(deftest secrets-store-encryption-and-permissions-test
  (with-temp-dir
    (fn [dir]
      (let [app (cordis/application {:plugin-path plugin-path})
            _ ((:register-plugin! app) "cordis/plugins/secrets")
            store ((:entrypoint-value app) :secrets/store)
            secrets-file (io/file dir "vault" "secrets.enc")
            key1 (random-master-key)
            key2 (random-master-key)
            opts {:file (str secrets-file) :master-key key1}]
        (try
          (testing "put, get, list, update, delete with AES-256-GCM encryption at rest"
            (is (= [] ((:list-keys store) opts)))
            ((:put! store) "integrations/google/alice" {"access_token" "secret-tok-123" "email" "alice@example.com"} opts)
            (is (.exists secrets-file))
            (let [raw-on-disk (slurp secrets-file)]
              (is (not (str/includes? raw-on-disk "secret-tok-123")))
              (is (not (str/includes? raw-on-disk "alice@example.com")))
              (is (str/includes? raw-on-disk "AES-256-GCM")))
            (is (= {"access_token" "secret-tok-123" "email" "alice@example.com"}
                   ((:get store) "integrations/google/alice" opts)))
            (is (= ["integrations/google/alice"] ((:list-keys store) opts)))
            ((:update! store) "integrations/google/alice" #(assoc % "refresh_token" "rot-456") opts)
            (is (= "rot-456" (get ((:get store) "integrations/google/alice" opts) "refresh_token")))
            (is (true? ((:delete! store) "integrations/google/alice" opts)))
            (is (nil? ((:get store) "integrations/google/alice" opts))))

          (testing "wrong master key or tampered ciphertext fails decryption cleanly"
            ((:put! store) "k" {"v" 1} opts)
            (is (= :decrypt-failed
                   (try ((:get store) "k" {:file (str secrets-file) :master-key key2})
                        nil
                        (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
            (let [tampered (str/replace-first (slurp secrets-file) "\"ct\":\"" "\"ct\":\"AA")]
              (spit secrets-file tampered)
              (is (#{:decrypt-failed :corrupt-secrets}
                   (try ((:get store) "k" opts)
                        nil
                        (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))))

          (testing "fallback keyfile creates 0600 keyfile on POSIX and round-trips"
            (let [fb-file (io/file dir "fallback" "secrets.enc")
                  fb-opts {:file (str fb-file)}]
              ((:put! store) "alpha" {"ok" true} fb-opts)
              (is (= {"ok" true} ((:get store) "alpha" fb-opts)))
              (let [kp (.toPath (io/file dir "fallback" "secrets.enc.key"))]
                (is (Files/exists kp (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))
                (when (.contains (.supportedFileAttributeViews (.getFileSystem kp)) "posix")
                  (is (= "rw-------"
                         (PosixFilePermissions/toString
                           (Files/getPosixFilePermissions kp (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))))))))
          (finally
            ((:close! app))))))))

(deftest common-array-argument-spec-test
  (let [app (cordis/application {:plugin-path plugin-path})
        _ (doseq [id ["cordis/plugins/llm/libraries" "cordis/plugins/llm/common"]]
            ((:register-plugin! app) id))
        ep (:entrypoint-value app)
        check! (ep :llm/check-argument-specs!)
        params (ep :llm/tool-parameters)
        tool-args (ep :llm/tool-args)]
    (try
      (let [specs [{:name "to" :type :array :items :string :description "Recipients"}
                   {:name "ids" :type :array :items :integer :optional true :description "IDs"}]]
        (check! specs)
        (let [schema (params {:arguments specs})]
          (is (= {:type "array" :items {:type "string"} :description "Recipients"}
                 (get-in schema [:properties "to"])))
          (is (= {:type "array" :items {:type "integer"} :description "IDs"}
                 (get-in schema [:properties "ids"]))))
        (is (= {:to ["a@example.com" "b@example.com"] :ids [1 2]}
               (tool-args {:arguments specs} "{\"to\":[\"a@example.com\",\"b@example.com\"],\"ids\":[1,2]}")))
        (is (= "invalid_arguments"
               (try (tool-args {:arguments specs} "{\"to\":[123]}")
                    nil
                    (catch clojure.lang.ExceptionInfo e (:tool-status (ex-data e)))))))
      (finally
        ((:close! app))))))

(deftest oauth-pkce-loopback-refresh-and-lifecycle-test
  (with-temp-dir
    (fn [dir]
      (let [token-calls (atom [])
            revoked (atom [])
            mock (start-mock-http!
                   (fn [{:keys [method path body headers]}]
                     (case [method path]
                       [:post "/oauth/token"]
                       (let [form (parse-qs body)]
                         (swap! token-calls conj form)
                         (case (get form "grant_type")
                           "authorization_code"
                           {:status 200
                            :body {:access_token "goog-access-1"
                                   :refresh_token "goog-refresh-1"
                                   :expires_in 3600
                                   :scope "openid email profile https://www.googleapis.com/auth/gmail.readonly"}}
                           "refresh_token"
                           {:status 200
                            :body {:access_token "goog-access-2"
                                   :refresh_token "goog-refresh-2"
                                   :expires_in 3600}}))

                       [:get "/userinfo"]
                       (if (= "Bearer goog-access-1" (get headers "authorization"))
                         {:status 200
                          :body {:sub "google-sub-42" :email "alice@example.com" :name "Alice Investigator"}}
                         {:status 401 :body {:error "unauthorized"}})

                       [:post "/oauth/revoke"]
                       (do (swap! revoked conj (parse-qs body))
                           {:status 200 :body {:revoked true}})

                       {:status 404 :body {:error "not-found"}})))
            settings {:threads/path (str (io/file dir "conv.sqlite3"))
                      :integrations/google {:client-id "test-google-cid"
                                            :client-secret "test-google-secret"
                                            :auth-url (str (:url mock) "/oauth/auth")
                                            :token-url (str (:url mock) "/oauth/token")
                                            :revoke-url (str (:url mock) "/oauth/revoke")
                                            :userinfo-url (str (:url mock) "/userinfo")}}
            app (make-test-app dir settings)
            ep (:entrypoint-value app)
            req! (ep :server/request)
            tokens (ep :integrations/tokens)
            ctx (assoc app
                       :secrets/file (str (io/file dir "secrets.enc"))
                       :secrets/master-key (random-master-key))]
        (try
          ;; Start OAuth PKCE flow via REST route.
          (let [start-resp (req! ctx {:method :post :uri "/v1/integrations/google/connect"
                                      :body {:label "work"}})
                {:keys [flow_id auth_url redirect_uri]} (:json start-resp)
                auth-uri (URI/create auth_url)
                qs (parse-qs (.getRawQuery auth-uri))
                http (HttpClient/newHttpClient)]
            (is (= 200 (:status start-resp)))
            (is (string? flow_id))
            (is (= "test-google-cid" (get qs "client_id")))
            (is (= "S256" (get qs "code_challenge_method")))
            (is (str/starts-with? redirect_uri "http://127.0.0.1:"))

            ;; Mismatched state is rejected with 400.
            (let [bad-resp (.send http
                                  (.build (HttpRequest/newBuilder
                                            (URI/create (str redirect_uri "?code=abc&state=wrong"))))
                                  (HttpResponse$BodyHandlers/ofString))]
              (is (= 400 (.statusCode bad-resp))))

            ;; Valid callback exchanges code + PKCE verifier, fetches profile, stores encrypted tokens.
            (let [ok-resp (.send http
                                 (.build (HttpRequest/newBuilder
                                           (URI/create (str redirect_uri "?code=auth-code-99&state=" (get qs "state")))))
                                 (HttpResponse$BodyHandlers/ofString))]
              (is (= 200 (.statusCode ok-resp)))
              (is (str/includes? (.body ok-resp) "alice@example.com")))

            ;; Verify PKCE verifier hashes to the advertised code_challenge.
            (let [exch (first @token-calls)]
              (is (= "auth-code-99" (get exch "code")))
              (is (= (get qs "code_challenge") (sha256-b64url (get exch "code_verifier")))))

            ;; GET /v1/integrations returns sanitized account (zero secret leakage).
            (let [list-resp (req! ctx {:method :get :uri "/v1/integrations"})
                  google-p (first (filter #(= "google" (:id %)) (:providers (:json list-resp))))
                  acc (first (:accounts google-p))]
              (is (= 200 (:status list-resp)))
              (is (= "alice@example.com" (:email acc)))
              (is (= "work" (:label acc)))
              (is (true? (:enabled acc)))
              (is (true? (:default acc)))
              (is (nil? (:access_token acc)))
              (is (nil? (:refresh_token acc))))

            ;; Force expiry and verify automatic refresh + rotated refresh_token persistence.
            ((:store-account! tokens) ctx "google" {:account-id "google-sub-42"
                                                    :expires-at-ms (- (System/currentTimeMillis) 1000)})
            (let [res ((:access-token! tokens) ctx :google "work")]
              (is (= "goog-access-2" (:access-token res)))
              (is (= "alice@example.com" (get-in res [:account :email]))))
            (is (= 2 (count @token-calls)))
            (is (= "goog-refresh-1" (get (second @token-calls) "refresh_token")))

            ;; Disable account -> tools disappear; re-enable -> tools return.
            (let [patch-resp (req! ctx {:method :patch :uri "/v1/integrations/google/accounts/google-sub-42"
                                        :body {:enabled false}})]
              (is (= 200 (:status patch-resp)))
              (is (false? (get-in (:json patch-resp) [:account :enabled])))
              (is (empty? ((get-in (ep :chat/extensions) [:google-suite :tools]) ctx))))

            ;; Disconnect -> triggers best-effort revocation and removes account.
            (let [del-resp (req! ctx {:method :delete :uri "/v1/integrations/google/accounts/google-sub-42"})]
              (is (= 200 (:status del-resp)))
              (is (= 1 (count @revoked)))
              (is (= "goog-refresh-2" (get (first @revoked) "token")))
              (is (empty? ((:list-accounts tokens) ctx :google)))))
          (finally
            ((:close! app))
            ((:stop! mock))))))))

(deftest google-suite-tools-and-workspace-import-test
  (with-temp-dir
    (fn [dir]
      (let [draft-bodies (atom [])
            mock (start-mock-http!
                   (fn [{:keys [method path query body]}]
                     (cond
                       (and (= method :get) (= path "/gmail/users/me/messages"))
                       {:body {:messages [{:id "m1" :threadId "t1"}] :resultSizeEstimate 1}}

                       (and (= method :get) (= path "/gmail/users/me/messages/m1"))
                       {:body {:id "m1" :threadId "t1" :snippet "Case update"
                               :labelIds ["INBOX"]
                               :payload {:headers [{:name "From" :value "bob@example.com"}
                                                   {:name "To" :value "alice@example.com"}
                                                   {:name "Subject" :value "Warrant update"}
                                                   {:name "Date" :value "Tue, 1 Dec 2026 10:00:00 +0000"}]
                                         :parts [{:mimeType "text/html"
                                                  :body {:data (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                                                                (.getBytes "<p>Hello <b>Alice</b></p>" StandardCharsets/UTF_8))}}
                                                 {:mimeType "application/pdf"
                                                  :filename "return.pdf"
                                                  :body {:attachmentId "att-1" :size 11}}]}}}

                       (and (= method :get) (= path "/gmail/users/me/messages/m1/attachments/att-1"))
                       {:body {:size 11
                               :data (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                                      (.getBytes "%PDF-1.4 hi" StandardCharsets/UTF_8))}}

                       (and (= method :post) (= path "/gmail/users/me/drafts"))
                       (do (swap! draft-bodies conj (json/read-str body :key-fn keyword))
                           {:body {:id "draft-7" :message {:id "dm-7" :threadId "t1"}}})

                       (and (= method :get) (= path "/cal/calendars/primary/events"))
                       {:body {:timeZone "America/New_York"
                               :items [{:id "ev1" :summary "Status Hearing"
                                        :start {:dateTime "2026-12-02T15:00:00Z"}
                                        :end {:dateTime "2026-12-02T16:00:00Z"}
                                        :htmlLink "https://calendar.google.com/event?eid=ev1"}]}}

                       (and (= method :get) (= path "/drive/files"))
                       {:body {:files [{:id "doc1" :name "Case Notes"
                                        :mimeType "application/vnd.google-apps.document"
                                        :webViewLink "https://docs.google.com/document/d/doc1/edit"}]}}

                       (and (= method :get) (= path "/drive/files/doc1"))
                       {:body {:id "doc1" :name "Case Notes"
                               :mimeType "application/vnd.google-apps.document"
                               :webViewLink "https://docs.google.com/document/d/doc1/edit"}}

                       (and (= method :get) (= path "/drive/files/doc1/export"))
                       (if (= "text/plain" (get query "mimeType"))
                         {:headers {"Content-Type" "text/plain; charset=utf-8"}
                          :body "Line one of Google Doc.\nLine two."}
                         {:headers {"Content-Type" "application/vnd.openxmlformats-officedocument.wordprocessingml.document"}
                          :body (.getBytes "PK-mock-docx" StandardCharsets/UTF_8)})

                       :else {:status 404 :body {:error {:message (str "Unhandled " method " " path)}}})))
            settings {:threads/path (str (io/file dir "conv.sqlite3"))
                      :integrations/google {:client-id "cid"
                                            :gmail-api-base (str (:url mock) "/gmail")
                                            :calendar-api-base (str (:url mock) "/cal")
                                            :drive-api-base (str (:url mock) "/drive")}}
            app (make-test-app dir settings)
            ep (:entrypoint-value app)
            tokens (ep :integrations/tokens)
            ctx (assoc app
                       :secrets/file (str (io/file dir "secrets.enc"))
                       :secrets/master-key (random-master-key))]
        (try
          ;; No connected account -> zero tools advertised, nil instructions.
          (is (empty? ((get-in (ep :chat/extensions) [:google-suite :tools]) ctx)))
          (is (nil? ((get-in (ep :chat/extensions) [:google-suite :instructions]) ctx)))

          ((:store-account! tokens) ctx "google" {:account-id "g1" :email "alice@example.com"
                                                  :access-token "tok" :expires-at-ms (+ (System/currentTimeMillis) 600000)})
          (let [tools ((get-in (ep :chat/extensions) [:google-suite :tools]) ctx)
                run-t (fn [tname args]
                        ((get-in tools [tname :invoke!]) args (constantly false)))]
            (is (= 8 (count tools)))
            (is (true? (get-in tools ["google_gmail_search" :read-only?])))
            (is (false? (get-in tools ["google_gmail_create_draft" :read-only?])))
            (is (str/includes? ((get-in (ep :chat/extensions) [:google-suite :instructions]) ctx) "alice@example.com"))

            (let [res (json/read-str (:stdout (run-t "google_gmail_search" {:query "warrant"})) :key-fn keyword)]
              (is (= "Warrant update" (get-in res [:messages 0 :subject]))))

            (let [res (json/read-str (:stdout (run-t "google_gmail_read" {:message_id "m1"})) :key-fn keyword)]
              (is (= "Hello Alice" (:body res)))
              (is (= "return.pdf" (get-in res [:attachments 0 :filename]))))

            (let [res (run-t "google_gmail_download_attachment" {:message_id "m1" :attachment_id "att-1" :filename "return.pdf"})]
              (is (= "succeeded" (:status res)))
              (is (= "return.pdf" (get-in res [:attachment-paths 0 :name])))
              (is (= "%PDF-1.4 hi" (String. ^bytes (get-in res [:attachment-paths 0 :bytes]) StandardCharsets/UTF_8))))

            (let [res (json/read-str (:stdout (run-t "google_gmail_create_draft"
                                                     {:to ["bob@example.com" "carol@example.com"]
                                                      :subject "Re: Warrant update"
                                                      :body "Please review."
                                                      :thread_id "t1"}))
                                     :key-fn keyword)]
              (is (= "draft-7" (:draft_id res)))
              (is (false? (:sent res)))
              (is (= "t1" (get-in (first @draft-bodies) [:message :threadId]))))

            (let [res (json/read-str (:stdout (run-t "google_calendar_list_events" {})) :key-fn keyword)]
              (is (= "Status Hearing" (get-in res [:events 0 :summary]))))

            (let [res (json/read-str (:stdout (run-t "google_drive_search" {:query "Case"})) :key-fn keyword)]
              (is (= "doc1" (get-in res [:files 0 :id]))))

            (let [res (json/read-str (:stdout (run-t "google_drive_read_doc" {:file_id "doc1" :limit 200})) :key-fn keyword)]
              (is (str/includes? (:content res) "Line one of Google Doc.")))

            (let [res (run-t "google_drive_download" {:file_id "doc1" :export_format "docx"})]
              (is (= "succeeded" (:status res)))
              (is (= "Case Notes.docx" (get-in res [:attachment-paths 0 :name])))
              (is (= "PK-mock-docx" (String. ^bytes (get-in res [:attachment-paths 0 :bytes]) StandardCharsets/UTF_8)))))
          (finally
            ((:close! app))
            ((:stop! mock))))))))

(deftest ms365-suite-tools-clouds-and-safe-redirect-test
  (with-temp-dir
    (fn [dir]
      (let [storage-auth-header (atom ::not-called)
            draft-posts (atom [])
            server-port (atom nil)
            srv (start-mock-http!
                  (fn [{:keys [method path headers body]}]
                    (cond
                      (and (= method :get) (= path "/v1.0/me/messages"))
                      {:body {:value [{:id "om1" :conversationId "c1" :subject "Project Update"
                                       :from {:emailAddress {:name "Legal" :address "legal@contoso.com"}}
                                       :toRecipients [{:emailAddress {:address "alice@agency.gov"}}]
                                       :receivedDateTime "2026-12-01T12:00:00Z"
                                       :bodyPreview "Attached please find..."
                                       :hasAttachments true :isDraft false
                                       :webLink "https://outlook.office.com/mail/id/om1"}]}}

                      (and (= method :get) (= path "/v1.0/me/messages/om1"))
                      {:body {:id "om1" :conversationId "c1" :subject "Project Update"
                              :from {:emailAddress {:address "legal@contoso.com"}}
                              :body {:contentType "html" :content "<div>Attached <b>records</b></div>"}
                              :hasAttachments true :isDraft false
                              :webLink "https://outlook.office.com/mail/id/om1"}}

                      (and (= method :get) (= path "/v1.0/me/messages/om1/attachments"))
                      {:body {:value [{:id "oa1" :name "records.csv" :contentType "text/csv" :size 8 :isInline false}]}}

                      (and (= method :get) (= path "/v1.0/me/messages/om1/attachments/oa1"))
                      {:body {:id "oa1" :name "records.csv" :contentType "text/csv"
                              :contentBytes (.encodeToString (Base64/getEncoder) (.getBytes "a,b\n1,2\n" StandardCharsets/UTF_8))}}

                      (and (= method :post) (= path "/v1.0/me/messages"))
                      (do (swap! draft-posts conj (json/read-str body :key-fn keyword))
                          {:body {:id "odraft-1" :subject "Follow-up" :webLink "https://outlook.office.com/mail/drafts/odraft-1"}})

                      (and (= method :get) (= path "/v1.0/me/calendarView"))
                      {:body {:value [{:id "oev1" :subject "Briefing"
                                       :start {:dateTime "2026-12-03T14:00:00" :timeZone "UTC"}
                                       :end {:dateTime "2026-12-03T15:00:00" :timeZone "UTC"}
                                       :webLink "https://outlook.office.com/calendar/item/oev1"}]}}

                      (and (= method :post) (= path "/v1.0/search/query"))
                      {:body {:value [{:hitsContainers
                                       [{:hits [{:summary "Matched report"
                                                 :resource {:id "item-9" :name "Evidence.pdf" :size 16
                                                            :lastModifiedDateTime "2026-12-01T08:00:00Z"
                                                            :webUrl "https://contoso.sharepoint.com/Evidence.pdf"
                                                            :parentReference {:driveId "drv-sp-1"}}}]}]}]}}

                      (and (= method :get) (= path "/v1.0/drives/drv-sp-1/items/item-9"))
                      {:body {:id "item-9" :name "Evidence.pdf" :size 16
                              :file {:mimeType "application/pdf"}
                              :webUrl "https://contoso.sharepoint.com/Evidence.pdf"
                              :parentReference {:driveId "drv-sp-1"}}}

                      (and (= method :get) (= path "/v1.0/drives/drv-sp-1/items/item-9/content"))
                      {:status 302
                       :headers {"Location" (str "http://127.0.0.1:" @server-port "/presigned/Evidence.pdf")}
                       :body ""}

                      (and (= method :get) (= path "/presigned/Evidence.pdf"))
                      (do (reset! storage-auth-header (get headers "authorization"))
                          {:headers {"Content-Type" "application/pdf"}
                           :body (.getBytes "%PDF-1.4 sharept" StandardCharsets/UTF_8)})

                      :else {:status 404 :body {:error {:message (str "Unhandled " method " " path)}}})))
            _ (reset! server-port (:port srv))
            settings {:threads/path (str (io/file dir "conv.sqlite3"))
                      :integrations/ms365 {:client-id "ms-cid"
                                           :cloud :gcc-high
                                           :tenant "agency.onmicrosoft.com"
                                           :graph-api-base (str (:url srv) "/v1.0")}}
            app (make-test-app dir settings)
            ep (:entrypoint-value app)
            tokens (ep :integrations/tokens)
            ms-provider (get (ep :integrations/providers) :ms365)
            ctx (assoc app
                       :secrets/file (str (io/file dir "secrets.enc"))
                       :secrets/master-key (random-master-key))]
        (try
          (testing "GCC High and DoD cloud presets resolve to .us endpoints"
            (let [gcc-high ((:resolve-config ms-provider) {:integrations/ms365 {:client-id "c" :cloud :gcc-high :tenant "contoso.onmicrosoft.com"}} {})
                  dod ((:resolve-config ms-provider) {:integrations/ms365 {:client-id "c" :cloud "dod"}} {})]
              (is (= "https://login.microsoftonline.us/contoso.onmicrosoft.com/oauth2/v2.0/authorize" (:auth-url gcc-high)))
              (is (= "https://graph.microsoft.us/v1.0" (:graph-api-base gcc-high)))
              (is (= "https://dod-graph.microsoft.us/v1.0" (:graph-api-base dod)))))

          ((:store-account! tokens) ctx "ms365" {:account-id "ms1" :email "alice@agency.gov" :cloud "gcc-high"
                                                 :tenant "agency.onmicrosoft.com"
                                                 :access-token "ms-secret-bearer"
                                                 :expires-at-ms (+ (System/currentTimeMillis) 600000)})

          (let [tools ((get-in (ep :chat/extensions) [:ms365-suite :tools]) ctx)
                run-t (fn [tname args]
                        ((get-in tools [tname :invoke!]) args (constantly false)))]
            (is (= 7 (count tools)))
            (is (true? (get-in tools ["ms365_mail_search" :read-only?])))
            (is (false? (get-in tools ["ms365_mail_create_draft" :read-only?])))

            (let [res (json/read-str (:stdout (run-t "ms365_mail_search" {:query "project"})) :key-fn keyword)]
              (is (= "Project Update" (get-in res [:messages 0 :subject]))))

            (let [res (json/read-str (:stdout (run-t "ms365_mail_read" {:message_id "om1"})) :key-fn keyword)]
              (is (= "Attached records" (:body res)))
              (is (= "records.csv" (get-in res [:attachments 0 :filename]))))

            (let [res (run-t "ms365_mail_download_attachment" {:message_id "om1" :attachment_id "oa1"})]
              (is (= "succeeded" (:status res)))
              (is (= "records.csv" (get-in res [:attachment-paths 0 :name]))))

            (let [res (json/read-str (:stdout (run-t "ms365_mail_create_draft"
                                                     {:to ["legal@contoso.com"]
                                                      :subject "Follow-up"
                                                      :body "Thanks."}))
                                     :key-fn keyword)]
              (is (= "odraft-1" (:draft_id res)))
              (is (false? (:sent res)))
              (is (= 1 (count @draft-posts))))

            (let [res (json/read-str (:stdout (run-t "ms365_calendar_list_events" {})) :key-fn keyword)]
              (is (= "Briefing" (get-in res [:events 0 :summary]))))

            (let [res (json/read-str (:stdout (run-t "ms365_files_search" {:query "Evidence"})) :key-fn keyword)]
              (is (= "drv-sp-1" (get-in res [:files 0 :drive_id])))
              (is (= "item-9" (get-in res [:files 0 :item_id]))))

            ;; Verify 302 pre-signed download succeeds AND strips Authorization header on redirect hop!
            (let [res (run-t "ms365_files_download" {:drive_id "drv-sp-1" :item_id "item-9"})]
              (is (= "succeeded" (:status res)))
              (is (= "Evidence.pdf" (get-in res [:attachment-paths 0 :name])))
              (is (= "%PDF-1.4 sharept" (String. ^bytes (get-in res [:attachment-paths 0 :bytes]) StandardCharsets/UTF_8)))
              (is (nil? @storage-auth-header) "Bearer token must NEVER be forwarded on 302 storage redirect")))
          (finally
            ((:close! app))
            ((:stop! srv))))))))

(deftest integration-plugins-reload-and-zero-reflection-test
  (with-temp-dir
    (fn [dir]
      (let [ws (io/file dir "workspace")
            _ (.mkdirs ws)
            app (cordis/application {:plugin-path plugin-path
                                     :host-config {:workspace/root (.getCanonicalPath ws)}})
            {:keys [register-plugin! register-entrypoint reload-plugin! entrypoint-value]} app
            settings {:threads/path (str (io/file dir "conv.sqlite3"))}
            sw (java.io.StringWriter.)]
        (try
          (register-entrypoint :settings/defaults settings)
          (register-entrypoint :settings/get (fn [_] settings))
          (register-entrypoint :settings/set! (fn [_ v] v))
          (doseq [id ["cordis/plugins/llm/libraries"
                      "cordis/plugins/llm/common"
                      "cordis/plugins/llm/sqlite"
                      "cordis/plugins/llm/events"
                      "cordis/plugins/llm/threads"
                      "cordis/plugins/llm/runs"
                      "cordis/plugins/llm/attachments"
                      "cordis/plugins/llm/server"]]
            (register-plugin! id))
          (binding [*warn-on-reflection* true
                    *err* sw]
            (doseq [id ["cordis/plugins/secrets"
                        "cordis/plugins/integrations/core"
                        "cordis/plugins/integrations/google"
                        "cordis/plugins/integrations/ms365"]]
              (register-plugin! id)))
          (is (= "" (str sw)) (str "Unexpected reflection warnings:\n" sw))
          (doseq [id ["cordis/plugins/secrets"
                      "cordis/plugins/integrations/core"
                      "cordis/plugins/integrations/google"
                      "cordis/plugins/integrations/ms365"]]
            (reload-plugin! id))
          (is (= #{:google :ms365} (set (keys (entrypoint-value :integrations/providers)))))
          (finally
            ((:close! app))))))))

;; ---- Adversarial Security & Reliability Regression Tests (#7, #8, #9, #10, #20) ----

(deftest ms365-tenant-validation-and-client-connect-cred-override-test
  (with-temp-dir
    (fn [dir]
      (let [settings {:threads/path (str (io/file dir "conv.sqlite3"))
                      :integrations/google {:client-id "global-google-cid"
                                            :client-secret "global-google-secret"}
                      :integrations/ms365 {:client-id "global-ms-cid"
                                           :tenant "common"}}
            app (make-test-app dir settings)
            ep (:entrypoint-value app)
            req! (ep :server/request)
            tokens (ep :integrations/tokens)
            ms-provider (get (ep :integrations/providers) :ms365)
            ctx (assoc app
                       :secrets/file (str (io/file dir "secrets.enc"))
                       :secrets/master-key (random-master-key))]
        (try
          (testing "MS365 resolve-config rejects adversarial tenant injection strings"
            (doseq [bad ["evil.com/foo"
                         "common?x=1"
                         "common#frag"
                         "../other"
                         "user@evil.com"
                         "common\r\nHost: evil"
                         "a..b"
                         "-bad.com"
                         "bad-.com"
                         "singlelabel"
                         ""
                         "   "
                         "common/../../oauth2"]]
              (is (= :bad-request
                     (try
                       ((:resolve-config ms-provider)
                        {:integrations/ms365 {:client-id "c"}}
                        {:tenant bad})
                       :unexpected-success
                       (catch clojure.lang.ExceptionInfo e
                         (:reason (ex-data e)))))
                  (str "Expected rejection for tenant override: " (pr-str bad)))
              (is (= :bad-request
                     (try
                       ((:resolve-config ms-provider)
                        {:integrations/ms365 {:client-id "c" :tenant bad}}
                        {})
                       :unexpected-success
                       (catch clojure.lang.ExceptionInfo e
                         (:reason (ex-data e)))))
                  (str "Expected rejection for settings tenant: " (pr-str bad)))))

          (testing "MS365 resolve-config accepts special tenants, UUIDs, and DNS domains"
            (doseq [[raw expected] [["common" "common"]
                                    ["COMMON" "common"]
                                    ["organizations" "organizations"]
                                    ["consumers" "consumers"]
                                    ["12345678-1234-1234-1234-123456789abc" "12345678-1234-1234-1234-123456789abc"]
                                    ["contoso.onmicrosoft.com" "contoso.onmicrosoft.com"]
                                    ["agency.gov" "agency.gov"]]]
              (let [cfg ((:resolve-config ms-provider)
                         {:integrations/ms365 {:client-id "c"}}
                         {:tenant raw})]
                (is (= expected (:tenant cfg)))
                (is (= (str "https://login.microsoftonline.com/" expected "/oauth2/v2.0/authorize")
                       (:auth-url cfg)))
                (is (= (str "https://login.microsoftonline.com/" expected "/oauth2/v2.0/token")
                       (:token-url cfg))))))

          (testing "POST /v1/integrations/ms365/connect rejects invalid tenant with 400"
            (doseq [bad ["evil.com/foo" "common?x=1" "common#frag" "../other" ""]]
              (let [resp (req! ctx {:method :post
                                    :uri "/v1/integrations/ms365/connect"
                                    :auth {:scope :client}
                                    :body {:tenant bad}})]
                (is (= 400 (:status resp)) (str "Expected 400 for tenant " (pr-str bad))))))

          (testing "Client-scoped /connect cannot override or overwrite stored client_id/client_secret"
            ;; Seed an existing account with trusted credentials.
            ((:store-account! tokens) ctx "google" {:account-id "g-cred-test"
                                                    :email "alice@example.com"
                                                    :access-token "tok"
                                                    :client-id "global-google-cid"
                                                    :client-secret "global-google-secret"
                                                    :expires-at-ms (+ (System/currentTimeMillis) 600000)})
            (doseq [bad-body [{:client_id "attacker-cid" :client_secret "attacker-secret"}
                              {:client_id "attacker-cid"}
                              {:client_secret "attacker-secret"}
                              {:label "work" :client_id "attacker-cid"}]]
              (let [resp (req! ctx {:method :post
                                    :uri "/v1/integrations/google/connect"
                                    :auth {:scope :client}
                                    :body bad-body})]
                (is (= 403 (:status resp)) (str "Expected 403 for client override: " (pr-str bad-body)))))

            ;; Verify stored credentials were NOT modified.
            (let [store (ep :secrets/store)
                  raw ((:get store) "integrations/google/g-cred-test"
                       {:file (:secrets/file ctx) :master-key (:secrets/master-key ctx)})]
              (is (= "global-google-cid" (get raw "client_id")))
              (is (= "global-google-secret" (get raw "client_secret"))))

            ;; Legitimate client-scoped connect (without client_id/client_secret) succeeds with global config.
            (let [ok-resp (req! ctx {:method :post
                                     :uri "/v1/integrations/google/connect"
                                     :auth {:scope :client}
                                     :body {:label "work"}})
                  {:keys [flow_id auth_url]} (:json ok-resp)
                  qs (parse-qs (.getRawQuery (URI/create auth_url)))]
              (try
                (is (= 200 (:status ok-resp)))
                (is (= "global-google-cid" (get qs "client_id")))
                (finally
                  (when flow_id ((:close-flow! tokens) flow_id)))))

            ;; Admin-scoped connect may still pass client_id override.
            (let [adm-resp (req! ctx {:method :post
                                      :uri "/v1/integrations/google/connect"
                                      :auth {:scope :admin}
                                      :body {:client_id "admin-override-cid"}})
                  {:keys [flow_id auth_url]} (:json adm-resp)
                  qs (parse-qs (.getRawQuery (URI/create auth_url)))]
              (try
                (is (= 200 (:status adm-resp)))
                (is (= "admin-override-cid" (get qs "client_id")))
                (finally
                  (when flow_id ((:close-flow! tokens) flow_id))))))
          (finally
            ((:close! app))))))))

(deftest query-string-escape-injection-test
  (with-temp-dir
    (fn [dir]
      (let [captured-drive-q (atom [])
            captured-ms-search (atom [])
            mock (start-mock-http!
                   (fn [{:keys [method path query]}]
                     (cond
                       (and (= method :get) (= path "/drive/files"))
                       (do (swap! captured-drive-q conj (get query "q"))
                           {:body {:files []}})

                       (and (= method :get) (= path "/v1.0/me/messages"))
                       (do (swap! captured-ms-search conj (get query "$search"))
                           {:body {:value []}})

                       :else {:status 404 :body {:error "not-found"}})))
            settings {:threads/path (str (io/file dir "conv.sqlite3"))
                      :integrations/google {:client-id "cid"
                                            :drive-api-base (str (:url mock) "/drive")}
                      :integrations/ms365 {:client-id "ms-cid"
                                           :graph-api-base (str (:url mock) "/v1.0")}}
            app (make-test-app dir settings)
            ep (:entrypoint-value app)
            tokens (ep :integrations/tokens)
            ctx (assoc app
                       :secrets/file (str (io/file dir "secrets.enc"))
                       :secrets/master-key (random-master-key))]
        (try
          ((:store-account! tokens) ctx "google" {:account-id "g1" :email "a@example.com"
                                                  :access-token "gtok" :expires-at-ms (+ (System/currentTimeMillis) 600000)})
          ((:store-account! tokens) ctx "ms365" {:account-id "m1" :email "a@contoso.com"
                                                 :access-token "mtok" :expires-at-ms (+ (System/currentTimeMillis) 600000)})
          (let [g-tools ((get-in (ep :chat/extensions) [:google-suite :tools]) ctx)
                m-tools ((get-in (ep :chat/extensions) [:ms365-suite :tools]) ctx)
                run-g (fn [args] ((get-in g-tools ["google_drive_search" :invoke!]) args (constantly false)))
                run-m (fn [args] ((get-in m-tools ["ms365_mail_search" :invoke!]) args (constantly false)))]
            (testing "Google Drive q escapes backslashes BEFORE single quotes"
              (run-g {:query "foo\\' OR 1=1"})
              (run-g {:query "a\\b'c"})
              (run-g {:query "trailing\\"})
              (run-g {:query "ok" :mime_type "application/pdf\\' or trashed = true"})
              (run-g {:query "line1\r\nline2"})
              (let [[q1 q2 q3 q4 q5] @captured-drive-q]
                (is (= "trashed = false and (name contains 'foo\\\\\\' OR 1=1' or fullText contains 'foo\\\\\\' OR 1=1')" q1))
                (is (= "trashed = false and (name contains 'a\\\\b\\'c' or fullText contains 'a\\\\b\\'c')" q2))
                (is (= "trashed = false and (name contains 'trailing\\\\' or fullText contains 'trailing\\\\')" q3))
                (is (str/includes? q4 "mimeType = 'application/pdf\\\\\\' or trashed = true'"))
                (is (= "trashed = false and (name contains 'line1 line2' or fullText contains 'line1 line2')" q5))))

            (testing "MS365 Graph $search escapes backslashes BEFORE double quotes and strips control chars"
              (run-m {:query "foo\\\" OR bar"})
              (run-m {:query "a\\b\"c"})
              (run-m {:query "trailing\\"})
              (run-m {:query "hello\r\nworld"})
              (let [[s1 s2 s3 s4] @captured-ms-search]
                (is (= "\"foo\\\\\\\" OR bar\"" s1))
                (is (= "\"a\\\\b\\\"c\"" s2))
                (is (= "\"trailing\\\\\"" s3))
                (is (= "\"hello world\"" s4)))))
          (finally
            ((:close! app))
            ((:stop! mock))))))))

(deftest token-refresh-vs-delete-disable-and-metadata-race-test
  (with-temp-dir
    (fn [dir]
      (let [in-refresh-latch (atom nil)
            release-refresh-latch (atom nil)
            token-resp-fn (atom (fn [] {:status 200
                                        :body {:access_token "refreshed-tok"
                                               :refresh_token "refreshed-rtok"
                                               :expires_in 3600}}))
            mock (start-mock-http!
                   (fn [{:keys [method path]}]
                     (if (and (= method :post) (= path "/oauth/token"))
                       (do
                         (when-let [^CountDownLatch l @in-refresh-latch] (.countDown l))
                         (when-let [^CountDownLatch l @release-refresh-latch]
                           (.await l 5 TimeUnit/SECONDS))
                         (@token-resp-fn))
                       {:status 404 :body {:error "not-found"}})))
            settings {:threads/path (str (io/file dir "conv.sqlite3"))
                      :integrations/google {:client-id "cid"
                                            :client-secret "csec"
                                            :token-url (str (:url mock) "/oauth/token")}}
            app (make-test-app dir settings)
            ep (:entrypoint-value app)
            tokens (ep :integrations/tokens)
            ctx (assoc app
                       :secrets/file (str (io/file dir "secrets.enc"))
                       :secrets/master-key (random-master-key))]
        (try
          (testing "delete-account! during in-flight refresh NEVER resurrects deleted account"
            (reset! in-refresh-latch (CountDownLatch. 1))
            (reset! release-refresh-latch (CountDownLatch. 1))
            ((:store-account! tokens) ctx "google" {:account-id "race-del"
                                                    :email "del@example.com"
                                                    :access-token "expired-tok"
                                                    :refresh-token "rt-1"
                                                    :expires-at-ms (- (System/currentTimeMillis) 5000)})
            (let [fut (future
                        (try
                          ((:access-token! tokens) ctx :google "race-del")
                          :unexpected-success
                          (catch clojure.lang.ExceptionInfo e
                            {:error (:reason (ex-data e)) :msg (ex-message e)})))]
              (is (.await ^CountDownLatch @in-refresh-latch 5 TimeUnit/SECONDS))
              ;; Delete account while refresh HTTP is paused in flight.
              (let [del-res ((:delete-account! tokens) ctx "google" "race-del")]
                (is (true? (:deleted del-res))))
              (.countDown ^CountDownLatch @release-refresh-latch)
              (let [res @fut]
                (is (= :unauthorized (:error res))))
              ;; Deleted account MUST remain deleted.
              (is (empty? ((:list-accounts tokens) ctx :google)))))

          (testing "update-account-metadata! {:enabled false} during in-flight refresh NEVER resurrects disabled account"
            (reset! in-refresh-latch (CountDownLatch. 1))
            (reset! release-refresh-latch (CountDownLatch. 1))
            ((:store-account! tokens) ctx "google" {:account-id "race-dis"
                                                    :email "dis@example.com"
                                                    :access-token "expired-tok"
                                                    :refresh-token "rt-2"
                                                    :expires-at-ms (- (System/currentTimeMillis) 5000)})
            (let [fut (future
                        (try
                          ((:access-token! tokens) ctx :google "race-dis")
                          :unexpected-success
                          (catch clojure.lang.ExceptionInfo e
                            {:error (:reason (ex-data e)) :msg (ex-message e)})))]
              (is (.await ^CountDownLatch @in-refresh-latch 5 TimeUnit/SECONDS))
              ;; Disable account while refresh HTTP is paused in flight.
              (let [upd ((:update-account-metadata! tokens) ctx "google" "race-dis" {:enabled false})]
                (is (false? (:enabled upd))))
              (.countDown ^CountDownLatch @release-refresh-latch)
              (let [res @fut]
                (is (= :unauthorized (:error res))))
              ;; Account MUST remain disabled and NOT have refreshed token written back.
              (let [accs ((:list-accounts tokens) ctx :google)
                    raw ((:get (ep :secrets/store)) "integrations/google/race-dis"
                         {:file (:secrets/file ctx) :master-key (:secrets/master-key ctx)})]
                (is (= 1 (count accs)))
                (is (false? (:enabled (first accs))))
                (is (= "expired-tok" (get raw "access_token")))))
            ((:delete-account! tokens) ctx "google" "race-dis"))

          (testing "invalid_grant refresh failure after delete-account! does NOT resurrect account with needs_reauth"
            (reset! in-refresh-latch (CountDownLatch. 1))
            (reset! release-refresh-latch (CountDownLatch. 1))
            (reset! token-resp-fn (fn [] {:status 400 :body {:error "invalid_grant" :error_description "Revoked"}}))
            ((:store-account! tokens) ctx "google" {:account-id "race-err"
                                                    :email "err@example.com"
                                                    :access-token "expired-tok"
                                                    :refresh-token "rt-3"
                                                    :expires-at-ms (- (System/currentTimeMillis) 5000)})
            (let [fut (future
                        (try
                          ((:access-token! tokens) ctx :google "race-err")
                          :unexpected-success
                          (catch clojure.lang.ExceptionInfo e
                            (:oauth-error (ex-data e)))))]
              (is (.await ^CountDownLatch @in-refresh-latch 5 TimeUnit/SECONDS))
              ((:delete-account! tokens) ctx "google" "race-err")
              (.countDown ^CountDownLatch @release-refresh-latch)
              (is (= "invalid_grant" @fut))
              (is (empty? ((:list-accounts tokens) ctx :google)))))

          (testing "concurrent label metadata update during refresh is preserved (no lost update)"
            (reset! in-refresh-latch (CountDownLatch. 1))
            (reset! release-refresh-latch (CountDownLatch. 1))
            (reset! token-resp-fn (fn [] {:status 200
                                          :body {:access_token "fresh-tok-label"
                                                 :refresh_token "fresh-rt-label"
                                                 :expires_in 3600}}))
            ((:store-account! tokens) ctx "google" {:account-id "race-lbl"
                                                    :email "lbl@example.com"
                                                    :label "old-label"
                                                    :access-token "expired-tok"
                                                    :refresh-token "rt-4"
                                                    :expires-at-ms (- (System/currentTimeMillis) 5000)})
            (let [fut (future ((:access-token! tokens) ctx :google "race-lbl"))]
              (is (.await ^CountDownLatch @in-refresh-latch 5 TimeUnit/SECONDS))
              ((:update-account-metadata! tokens) ctx "google" "race-lbl" {:label "renamed-during-refresh"})
              (.countDown ^CountDownLatch @release-refresh-latch)
              (let [res @fut]
                (is (= "fresh-tok-label" (:access-token res)))
                (is (= "renamed-during-refresh" (get-in res [:account :label]))))
              (is (= "renamed-during-refresh" (:label (first ((:list-accounts tokens) ctx :google)))))))
          (finally
            ((:close! app))
            ((:stop! mock))))))))

(deftest attachment-large-download-and-oom-size-guard-test
  (with-temp-dir
    (fn [dir]
      (let [;; 3.6 MiB binary -> ~4.8 MiB base64 JSON (> 4 MiB default-max-json-bytes!)
            payload-size (* 3600 1024)
            big-bytes (byte-array payload-size (byte 65))
            big-b64url (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) big-bytes)
            big-b64std (.encodeToString (Base64/getEncoder) big-bytes)
            sparse-file (io/file dir "huge-sparse.bin")
            _ (with-open [raf (RandomAccessFile. sparse-file "rw")]
                (.setLength raf (* 512 1024 1024))) ;; 512 MiB sparse file (0 disk blocks)
            mock (start-mock-http!
                   (fn [{:keys [method path]}]
                     (cond
                       (and (= method :get) (= path "/gmail/users/me/messages/m1/attachments/big-att"))
                       {:body {:size payload-size :data big-b64url}}

                       (and (= method :get) (= path "/v1.0/me/messages/om1/attachments/big-att"))
                       {:body {:id "big-att" :name "big.bin" :contentType "application/octet-stream"
                               :contentBytes big-b64std}}

                       :else {:status 404 :body {:error "not-found"}})))
            settings {:threads/path (str (io/file dir "conv.sqlite3"))
                      :integrations/google {:client-id "cid"
                                            :gmail-api-base (str (:url mock) "/gmail")}
                      :integrations/ms365 {:client-id "ms-cid"
                                           :graph-api-base (str (:url mock) "/v1.0")}}
            app (make-test-app dir settings)
            ep (:entrypoint-value app)
            tokens (ep :integrations/tokens)
            ;; Inject mock :harness/attachments pointing at our 512 MiB sparse file
            orig-opt (ep :llm/optional-entrypoint)
            ctx (assoc app
                       :chat/store ::mock-store
                       :secrets/file (str (io/file dir "secrets.enc"))
                       :secrets/master-key (random-master-key))]
        ;; Register a test harness attachment opener via context? Wait: google/ms365 use lookup :llm/optional-entrypoint!
        ;; Let's check: optional-entrypoint checks (:entrypoint-value ctx) — so we can wrap :entrypoint-value in ctx!
        (let [ctx-with-sparse
              (assoc ctx
                     :entrypoint-value
                     (fn [k]
                       (if (= k :harness/attachments)
                         {:open-content (fn [_ _ {:keys [uuid]}]
                                          (when (= uuid "sparse-512m")
                                            {:file sparse-file
                                             :name "huge-sparse.bin"
                                             :byte-size (.length sparse-file)
                                             :sha256 (apply str (repeat 64 "0"))
                                             :mime-type "application/octet-stream"}))}
                         (orig-opt ctx k))))]
          (try
            ((:store-account! tokens) ctx "google" {:account-id "g1" :email "a@example.com"
                                                    :access-token "gtok" :expires-at-ms (+ (System/currentTimeMillis) 600000)})
            ((:store-account! tokens) ctx "ms365" {:account-id "m1" :email "a@contoso.com"
                                                   :access-token "mtok" :expires-at-ms (+ (System/currentTimeMillis) 600000)})
            (let [g-tools ((get-in (ep :chat/extensions) [:google-suite :tools]) ctx-with-sparse)
                  m-tools ((get-in (ep :chat/extensions) [:ms365-suite :tools]) ctx-with-sparse)]
              (testing "Gmail attachment download > 4 MiB JSON payload succeeds"
                (let [res ((get-in g-tools ["google_gmail_download_attachment" :invoke!])
                           {:message_id "m1" :attachment_id "big-att" :filename "big.bin"}
                           (constantly false))]
                  (is (= "succeeded" (:status res)))
                  (is (= payload-size (alength ^bytes (get-in res [:attachment-paths 0 :bytes]))))))

              (testing "MS365 Outlook attachment download > 4 MiB JSON payload succeeds"
                (let [res ((get-in m-tools ["ms365_mail_download_attachment" :invoke!])
                           {:message_id "om1" :attachment_id "big-att" :filename "big.bin"}
                           (constantly false))]
                  (is (= "succeeded" (:status res)))
                  (is (= payload-size (alength ^bytes (get-in res [:attachment-paths 0 :bytes]))))))

              (testing "Google draft attachment rejects 512 MiB sparse file immediately via Files/size without OOM"
                (let [ex (try
                           ((get-in g-tools ["google_gmail_create_draft" :invoke!])
                            {:to ["b@example.com"] :subject "Hi" :body "See attached"
                             :attachment_uuids ["sparse-512m"]}
                            (constantly false))
                           nil
                           (catch clojure.lang.ExceptionInfo e e))]
                  (is (some? ex))
                  (is (str/includes? (ex-message ex) "exceeds 20 MiB draft limit"))))

              (testing "MS365 draft attachment rejects 512 MiB sparse file immediately via Files/size without OOM"
                (let [ex (try
                           ((get-in m-tools ["ms365_mail_create_draft" :invoke!])
                            {:to ["b@contoso.com"] :subject "Hi" :body "See attached"
                             :attachment_uuids ["sparse-512m"]}
                            (constantly false))
                           nil
                           (catch clojure.lang.ExceptionInfo e e))]
                  (is (some? ex))
                  (is (str/includes? (ex-message ex) "exceeds Microsoft Graph 3 MiB inline draft attachment limit")))))
            (finally
              ((:close! app))
              ((:stop! mock)))))))))

(deftest reliability-and-hygiene-p2-20-test
  (with-temp-dir
    (fn [dir]
      (let [draft-raws (atom [])
            refresh-count (atom 0)
            api-calls (atom [])
            always-401? (atom false)
            small-att (io/file dir "small.pdf")
            _ (spit small-att "%PDF-1.4 test")
            mock (start-mock-http!
                   (fn [{:keys [method path headers body]}]
                     (cond
                       (and (= method :post) (= path "/oauth/token"))
                       (let [n (swap! refresh-count inc)]
                         {:status 200
                          :body {:access_token (str "refreshed-tok-" n)
                                 :refresh_token (str "rt-" n)
                                 :expires_in 3600}})

                       (and (= method :post) (= path "/gmail/users/me/drafts"))
                       (do (swap! draft-raws conj (get-in (json/read-str body :key-fn keyword) [:message :raw]))
                           {:body {:id "d1" :message {:id "dm1" :threadId "t1"}}})

                       ;; Gmail search returning 3 IDs where m-missing 404s
                       (and (= method :get) (= path "/gmail/users/me/messages"))
                       (do (swap! api-calls conj {:path path :auth (get headers "authorization")})
                           (cond
                             @always-401?
                             {:status 401 :body {:error {:message "Always unauthorized"}}}

                             (= "Bearer stale-tok" (get headers "authorization"))
                             {:status 401 :body {:error {:message "Token revoked"}}}

                             :else
                             {:body {:messages [{:id "m-ok-1"} {:id "m-missing"} {:id "m-ok-2"}]
                                     :resultSizeEstimate 3}}))

                       (and (= method :get) (= path "/gmail/users/me/messages/m-ok-1"))
                       {:body {:id "m-ok-1" :threadId "t1" :snippet "First"
                               :payload {:headers [{:name "Subject" :value "First email"}]}}}

                       (and (= method :get) (= path "/gmail/users/me/messages/m-missing"))
                       {:status 404 :body {:error {:message "Requested entity was not found."}}}

                       (and (= method :get) (= path "/gmail/users/me/messages/m-ok-2"))
                       {:body {:id "m-ok-2" :threadId "t2" :snippet "Second"
                               :payload {:headers [{:name "Subject" :value "Second email"}]}}}

                       (and (= method :get) (= path "/v1.0/me/messages"))
                       (do (swap! api-calls conj {:path path :auth (get headers "authorization")})
                           (if (= "Bearer ms-stale" (get headers "authorization"))
                             {:status 401 :body {:error {:message "InvalidAuthenticationToken"}}}
                             {:body {:value [{:id "om1" :subject "Recovered Outlook"}]}}))

                       (and (= method :get) (= path "/oauth/userinfo"))
                       {:body {:sub "sub-daemon" :email "daemon@example.com" :name "Daemon User"}}

                       :else {:status 404 :body {:error "not-found"}})))
            settings {:threads/path (str (io/file dir "conv.sqlite3"))
                      :integrations/google {:client-id "cid"
                                            :client-secret "csec"
                                            :auth-url (str (:url mock) "/oauth/auth")
                                            :token-url (str (:url mock) "/oauth/token")
                                            :userinfo-url (str (:url mock) "/oauth/userinfo")
                                            :gmail-api-base (str (:url mock) "/gmail")}
                      :integrations/ms365 {:client-id "ms-cid"
                                           :token-url (str (:url mock) "/oauth/token")
                                           :graph-api-base (str (:url mock) "/v1.0")}}
            app (make-test-app dir settings)
            ep (:entrypoint-value app)
            tokens (ep :integrations/tokens)
            orig-opt (ep :llm/optional-entrypoint)
            ctx (assoc app
                       :chat/store ::mock-store
                       :secrets/file (str (io/file dir "secrets.enc"))
                       :secrets/master-key (random-master-key)
                       :entrypoint-value
                       (fn [k]
                         (if (= k :harness/attachments)
                           {:open-content (fn [_ _ {:keys [uuid]}]
                                            (let [sha (.formatHex (java.util.HexFormat/of)
                                                                  (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                                                           (java.nio.file.Files/readAllBytes (.toPath small-att))))]
                                              (case uuid
                                                "evil-mime"
                                                {:file small-att
                                                 :name "report\"\r\nX-Injected: yes.pdf"
                                                 :byte-size (.length small-att)
                                                 :sha256 sha
                                                 :mime-type "application/pdf\r\nBcc: attacker@evil.com"}
                                                "valid-mime"
                                                {:file small-att
                                                 :name "clean.pdf"
                                                 :byte-size (.length small-att)
                                                 :sha256 sha
                                                 :mime-type "application/pdf; charset=binary"}
                                                nil)))}
                           (orig-opt app k))))]
        (try
          ((:store-account! tokens) ctx "google" {:account-id "g-20"
                                                  :email "alice@example.com"
                                                  :access-token "stale-tok"
                                                  :refresh-token "rt-init"
                                                  :expires-at-ms (+ (System/currentTimeMillis) 600000)})
          ((:store-account! tokens) ctx "ms365" {:account-id "m-20"
                                                 :email "alice@contoso.com"
                                                 :access-token "ms-stale"
                                                 :refresh-token "ms-rt-init"
                                                 :expires-at-ms (+ (System/currentTimeMillis) 600000)})

          (let [g-tools ((get-in (ep :chat/extensions) [:google-suite :tools]) ctx)
                m-tools ((get-in (ep :chat/extensions) [:ms365-suite :tools]) ctx)]

            (testing "401 triggers single forced token refresh + retry AND Gmail search skips 404 message resiliently"
              (let [res (json/read-str
                          (:stdout ((get-in g-tools ["google_gmail_search" :invoke!]) {:query "test"} (constantly false)))
                          :key-fn keyword)]
                (is (= 1 @refresh-count) "Exactly one forced refresh on 401")
                (is (= ["m-ok-1" "m-ok-2"] (mapv :id (:messages res))))
                (is (= ["m-missing"] (mapv :id (:skipped_messages res))))))

            (testing "MS365 401 triggers single forced token refresh + retry"
              (reset! refresh-count 0)
              (let [res (json/read-str
                          (:stdout ((get-in m-tools ["ms365_mail_search" :invoke!]) {} (constantly false)))
                          :key-fn keyword)]
                (is (= 1 @refresh-count))
                (is (= "Recovered Outlook" (get-in res [:messages 0 :subject])))))

            (testing "Persistent 401 retries at most ONCE (no infinite loop)"
              (reset! refresh-count 0)
              (reset! api-calls [])
              (reset! always-401? true)
              (try
                (let [resp ((:auth-http-json! tokens) ctx :google "g-20"
                            {:method :get :url (str (:url mock) "/gmail/users/me/messages")})]
                  (is (= 401 (:status resp)))
                  (is (= 1 @refresh-count) "Core auth-http-json! must refresh only once")
                  (is (= 2 (count @api-calls)) "Core auth-http-json! must attempt only twice"))
                (reset! refresh-count 0)
                (reset! api-calls [])
                (let [ex (try
                           ((get-in g-tools ["google_gmail_search" :invoke!]) {} (constantly false))
                           nil
                           (catch clojure.lang.ExceptionInfo e e))]
                  (is (= 401 (:status (ex-data ex))))
                  (is (= 1 @refresh-count) "Google tool must refresh only once on persistent 401")
                  (is (= 2 (count @api-calls)) "Google tool must attempt only twice on persistent 401"))
                (finally
                  (reset! always-401? false))))

            (testing "Gmail draft MIME Content-Type CRLF injection is sanitized to application/octet-stream"
              (reset! draft-raws [])
              ((get-in g-tools ["google_gmail_create_draft" :invoke!])
               {:to ["bob@example.com"] :subject "MIME test" :body "Body"
                :attachment_uuids ["evil-mime" "valid-mime"]}
               (constantly false))
              (let [raw-b64 (first @draft-raws)
                    decoded (String. (.decode (Base64/getUrlDecoder) ^String raw-b64) StandardCharsets/UTF_8)]
                (is (str/includes? decoded "Content-Type: application/octet-stream;"))
                (is (str/includes? decoded "Content-Type: application/pdf;"))
                (is (not (str/includes? decoded "Bcc: attacker@evil.com")))
                (is (not (re-find #"(?m)^Bcc:" decoded)))
                (is (not (re-find #"(?m)^X-Injected:" decoded)))))

            (testing "OAuth callback server uses daemon thread, registers flow before start, and responds without self-interrupting"
              (let [flow ((:start-oauth-flow! tokens) ctx nil :google {:label "daemon-check"})
                    {:keys [flow_id auth_url redirect_uri]} flow
                    qs (parse-qs (.getRawQuery (URI/create auth_url)))
                    http (HttpClient/newHttpClient)]
                (try
                  ;; Hit with bad state first to force the callback executor thread to spawn while flow stays alive.
                  (let [bad-resp (.send http
                                        (.build (HttpRequest/newBuilder
                                                  (URI/create (str redirect_uri "?code=abc&state=wrong"))))
                                        (HttpResponse$BodyHandlers/ofString))]
                    (is (= 400 (.statusCode bad-resp))))
                  ;; Verify callback executor thread is a daemon thread.
                  (let [cb-thread (first (filter #(= (.getName ^Thread %) (str "cordis-oauth-callback-" flow_id))
                                                 (keys (Thread/getAllStackTraces))))]
                    (is (some? cb-thread) "Expected named callback executor thread")
                    (when cb-thread
                      (is (.isDaemon ^Thread cb-thread) "OAuth callback executor thread must be daemon")))
                  ;; Now send valid callback -> HTTP 200 cleanly without self-interrupting, then auto-closes flow.
                  (let [ok-resp (.send http
                                       (.build (HttpRequest/newBuilder
                                                 (URI/create (str redirect_uri "?code=ok-code&state=" (get qs "state")))))
                                       (HttpResponse$BodyHandlers/ofString))]
                    (is (= 200 (.statusCode ok-resp)))
                    (is (str/includes? (.body ok-resp) "daemon@example.com")))
                  ;; Wait briefly for deferred close-flow! (50ms) and verify flow is already closed.
                  (Thread/sleep 200)
                  (is (nil? ((:close-flow! tokens) flow_id)))
                  (finally
                    ((:close-flow! tokens) flow_id)))))

            (testing "integrations.js aligns FLOW_TIMEOUT_MS to 5 min and checks payload.flow_id"
              (let [js (slurp (io/file plugins-dir "integrations" "integrations.js"))]
                (is (str/includes? js "const FLOW_TIMEOUT_MS = 5 * 60 * 1000;"))
                (is (str/includes? js "payload.flow_id !== activeFlowId")))))
          (finally
            ((:close! app))
            ((:stop! mock))))))))

(deftest platform-audit-integrations-regressions
  (with-temp-dir
    (fn [dir]
      (let [exchange-gate (promise)
            exchange-started (promise)
            raw-paths (atom [])
            att-uploads (atom 0)
            draft-raws (atom [])
            mock (start-mock-http!
                   (fn [{:keys [method path query raw-path body]}]
                     (swap! raw-paths conj (or raw-path path))
                     (cond
                       (and (= method :post) (= path "/oauth/token"))
                       (do
                         (deliver exchange-started true)
                         (deref exchange-gate 3000 nil)
                         {:body {:access_token "tok-race" :refresh_token "rt-race" :expires_in 3600}})

                       (and (= method :get) (= path "/userinfo"))
                       {:body {:sub "sub-race" :email "race@example.com" :name "Race User"}}

                       ;; Multi-message Gmail thread + malformed base64 part
                       (and (= method :get) (= path "/gmail/users/me/threads/t-big"))
                       {:body {:id "t-big"
                               :messages (mapv (fn [i]
                                                 {:id (str "m-" i)
                                                  :threadId "t-big"
                                                  :payload {:headers [{:name "Subject" :value (str "Msg " i)}]
                                                            :parts [{:mimeType "text/plain"
                                                                     :body {:data (if (= i 0)
                                                                                    "!!!not-valid-base64!!!"
                                                                                    (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                                                                                     (.getBytes ^String (apply str (repeat 400 (char (+ 65 (mod i 26))))) StandardCharsets/UTF_8)))}}]}})
                                               (range 10))}}

                       ;; Thread with 600-char body + empty body (tests water-filling redistribution)
                       (and (= method :get) (= path "/gmail/users/me/threads/t-uneven"))
                       {:body {:id "t-uneven"
                               :messages [{:id "m-full" :threadId "t-uneven"
                                           :payload {:mimeType "text/plain"
                                                     :headers [{:name "Subject" :value "Full"}]
                                                     :body {:data (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                                                                   (.getBytes ^String (apply str (repeat 600 "X")) StandardCharsets/UTF_8))}}}
                                          {:id "m-empty" :threadId "t-uneven"
                                           :payload {:mimeType "text/plain"
                                                     :headers [{:name "Subject" :value "Empty"}]
                                                     :body {:data ""}}}]}}

                       ;; Gmail draft capture
                       (and (= method :post) (= path "/gmail/users/me/drafts"))
                       (do
                         (swap! draft-raws conj (get-in (json/read-str body :key-fn keyword) [:message :raw]))
                         {:body {:id "d-utf8" :message {:id "m-utf8" :threadId "t-utf8"}}})

                       ;; Drive folder metadata
                       (and (= method :get) (= path "/drive/files/folder-1"))
                       {:body {:id "folder-1" :name "Case Folder" :mimeType "application/vnd.google-apps.folder"}}

                       ;; MS365 /search/query returns 400 -> fallback to /me/drive/root/search
                       (and (= method :post) (= path "/v1.0/search/query"))
                       {:status 400 :body {:error {:message "MSA unsupported"}}}

                       (and (= method :get) (str/starts-with? path "/v1.0/me/drive/root/search("))
                       {:body {:value []}}

                       ;; MS365 draft creation succeeds, 2nd attachment upload fails
                       (and (= method :post) (= path "/v1.0/me/messages"))
                       {:body {:id "ms-draft-partial-1" :subject "Partial" :webLink "https://outlook.office.com/mail/d1"}}

                       (and (= method :post) (= path "/v1.0/me/messages/ms-draft-partial-1/attachments"))
                       (if (= 1 (swap! att-uploads inc))
                         {:body {:id "att-ok-1"}}
                         {:status 503 :body {:error {:message "Transient Graph failure"}}})

                       :else {:status 404 :body {:error {:message "not-found"}}})))
            att1 (io/file dir "a1.txt")
            att2 (io/file dir "a2.txt")
            _ (spit att1 "alpha")
            _ (spit att2 "beta")
            settings {:threads/path (str (io/file dir "conv.sqlite3"))
                      :integrations/google {:client-id "g-cid"
                                            :auth-url (str (:url mock) "/oauth/auth")
                                            :token-url (str (:url mock) "/oauth/token")
                                            :userinfo-url (str (:url mock) "/userinfo")
                                            :gmail-api-base (str (:url mock) "/gmail")
                                            :drive-api-base (str (:url mock) "/drive")}
                      :integrations/ms365 {:client-id "m-cid"
                                           :graph-api-base (str (:url mock) "/v1.0")}}
            app (make-test-app dir settings)
            ep (:entrypoint-value app)
            req! (ep :server/request)
            tokens (ep :integrations/tokens)
            orig-opt (ep :llm/optional-entrypoint)
            ctx (assoc app
                       :chat/store ::mock-store
                       :secrets/file (str (io/file dir "secrets.enc"))
                       :secrets/master-key (random-master-key)
                       :entrypoint-value
                       (fn [k]
                         (if (= k :harness/attachments)
                           {:open-content (fn [_ _ {:keys [uuid]}]
                                            (let [sha-of (fn [^java.io.File f]
                                                           (.formatHex (java.util.HexFormat/of)
                                                                       (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                                                                (java.nio.file.Files/readAllBytes (.toPath f)))))]
                                              (case uuid
                                                "u-a1" {:file att1 :name "a1.txt" :content-type "text/csv"
                                                        :byte-size (.length att1)
                                                        :sha256 (sha-of att1)
                                                        :stream-root (.toPath ^java.io.File dir)
                                                        :stream-current? (constantly true)}
                                                "u-a2" {:file att2 :name "a2.txt" :content-type "text/plain"
                                                        :byte-size (.length att2)
                                                        :sha256 (sha-of att2)
                                                        :stream-root (.toPath ^java.io.File dir)
                                                        :stream-current? (constantly true)}
                                                "u-stale" {:file att1 :name "a1.txt" :content-type "text/plain"
                                                           :byte-size (.length att1)
                                                           :sha256 (sha-of att1)
                                                           :stream-root (.toPath ^java.io.File dir)
                                                           :stream-current? (constantly false)}
                                                nil)))}
                           (orig-opt app k))))]
        (try
          (testing "P0-2 & Missed P1 #2: cancel-vs-commit prevents credential storage; provider mismatch rejected on DELETE"
            (let [flow ((:start-oauth-flow! tokens) ctx nil :google {:label "cancel-race"})
                  {:keys [flow_id auth_url redirect_uri]} flow
                  qs (parse-qs (.getRawQuery (URI/create auth_url)))
                  http (HttpClient/newHttpClient)
                  cb-fut (future
                           (try
                             (.send http
                                    (.build (HttpRequest/newBuilder
                                              (URI/create (str redirect_uri "?code=c1&state=" (get qs "state")))))
                                    (HttpResponse$BodyHandlers/ofString))
                             (catch Exception e e)))]
              (is (true? (deref exchange-started 3000 false)))
              ;; Mismatched provider on DELETE cannot cancel Google's flow
              (let [wrong-p (req! ctx {:method :delete
                                       :uri (str "/v1/integrations/ms365/flows/" flow_id)})]
                (is (= 200 (:status wrong-p)))
                (is (false? (get-in wrong-p [:json :cancelled]))))
              ;; Unknown provider returns 404
              (is (= 404 (:status (req! ctx {:method :delete
                                             :uri (str "/v1/integrations/nope/flows/" flow_id)}))))
              ;; Cancel via matching provider while token exchange is in flight
              (let [cancel-resp (req! ctx {:method :delete
                                           :uri (str "/v1/integrations/google/flows/" flow_id)})]
                (is (= 200 (:status cancel-resp)))
                (is (true? (get-in cancel-resp [:json :cancelled]))))
              ;; Release blocked token exchange -> callback must NOT commit credentials!
              (deliver exchange-gate true)
              (deref cb-fut 3000 nil)
              (is (empty? ((:list-accounts tokens) ctx :google))
                  "Cancelled OAuth flow MUST NOT store credentials after cancellation")))

          (testing "P0-2: capacity limit (8 active flows) rejects 9th and cleans up after cancel"
            (let [flows (mapv (fn [i] ((:start-oauth-flow! tokens) ctx nil :google {:label (str "cap-" i)}))
                              (range 8))]
              (try
                (is (= :unavailable
                       (try
                         ((:start-oauth-flow! tokens) ctx nil :google {:label "cap-9"})
                         :unexpected
                         (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
                ((:close-flow! tokens) (:flow_id (first flows)))
                (let [f9 ((:start-oauth-flow! tokens) ctx nil :google {:label "cap-9-ok"})]
                  (is (string? (:flow_id f9)))
                  ((:close-flow! tokens) (:flow_id f9)))
                (finally
                  (doseq [f flows] ((:close-flow! tokens) (:flow_id f)))))))

          (testing "P1: Google connect rejects malformed :tenant with 400"
            (let [bad-t (req! ctx {:method :post :uri "/v1/integrations/google/connect"
                                   :body {:tenant "evil/.."}})]
              (is (= 400 (:status bad-t)))))

          (testing "P0: OAuth TTL expiry cleanly frees capacity slot without leaking a live server"
            (try
              (let [f ((:start-oauth-flow! tokens) ctx nil :google {:label "short-ttl" :flow-ttl-ms 25})]
                (Thread/sleep 150)
                (is (nil? ((:close-flow! tokens) (:flow_id f)))
                    "Expired flow must already be reaped by TTL timer"))
              (catch clojure.lang.ExceptionInfo e
                ;; Acceptable if 25ms TTL already fired before HTTP start completed!
                (is (= :unavailable (:reason (ex-data e)))))))

          (testing "P1: shared attachment reader honors :content-type and rejects stale :stream-current?"
            (let [att ((:read-workspace-attachment tokens) ctx "u-a1" {:max-bytes 1024})]
              (is (= "text/csv" (:mime att)) "Must read :content-type from real attachments/open-content descriptor"))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"changed during open"
                                  ((:read-workspace-attachment tokens) ctx "u-stale" {:max-bytes 1024}))))

          ;; Seed accounts for provider tool, 401 pinning & PATCH checks
          ((:store-account! tokens) ctx "google" {:account-id "g-reg" :email "g@example.com"
                                                  :access-token "gtok" :expires-at-ms (+ (System/currentTimeMillis) 600000)})
          ((:store-account! tokens) ctx "ms365" {:account-id "m-reg" :email "m@contoso.com"
                                                 :access-token "mtok" :expires-at-ms (+ (System/currentTimeMillis) 600000)})

          (testing "P1: pinned 401 refresh uses exact account ID and never switches to another account with a colliding label"
            ((:store-account! tokens) ctx "google" {:account-id "g-other" :email "other@example.com"
                                                    :label "g-reg" :access-token "other-tok"
                                                    :expires-at-ms (+ (System/currentTimeMillis) 600000)})
            (let [session ((:open-session! tokens) ctx :google "g@example.com")]
              ;; Disable g-reg; g-other has label="g-reg" which would become the sole fuzzy match!
              ((:update-account-metadata! tokens) ctx "google" "g-reg" {:enabled false})
              (try
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"disabled"
                                      ((:request-with-retry! session) (fn [_] {:status 401})))
                    "401 refresh MUST fail for disabled pinned account instead of switching to g-other")
                (finally
                  ((:delete-account! tokens) ctx "google" "g-other")
                  ((:update-account-metadata! tokens) ctx "google" "g-reg" {:enabled true})))))

          (testing "P2-3: PATCH /accounts/:id rejects non-boolean enabled/default and non-string label with 400"
            (is (= 400 (:status (req! ctx {:method :patch :uri "/v1/integrations/google/accounts/g-reg"
                                           :body {:enabled "false"}}))))
            (is (= 400 (:status (req! ctx {:method :patch :uri "/v1/integrations/google/accounts/g-reg"
                                           :body {:label 123}})))))

          (let [g-tools ((get-in (ep :chat/extensions) [:google-suite :tools]) ctx)
                m-tools ((get-in (ep :chat/extensions) [:ms365-suite :tools]) ctx)]
            (testing "P1-8: url-path-encode encodes spaces as %20 (not +) in URL paths and OData OneDrive fallback"
              (is (= "quarterly%20report%20%2B%20Q4" ((:url-path-encode tokens) "quarterly report + Q4")))
              (reset! raw-paths [])
              ((get-in m-tools ["ms365_files_search" :invoke!]) {:query "quarterly report"} (constantly false))
              (is (some #(and (str/includes? % "quarterly%20report")
                              (not (str/includes? % "quarterly+report")))
                        @raw-paths)
                  (str "Expected %20 encoding in OData search path, got: " @raw-paths)))

            (testing "P1-9 & P2: Gmail thread read enforces EXACT cap and redistributes unused budget from empty messages"
              (let [res (json/read-str
                          (:stdout ((get-in g-tools ["google_gmail_read" :invoke!])
                                    {:thread_id "t-big" :max_chars 600}
                                    (constantly false)))
                          :key-fn keyword)
                    msgs (:messages res)
                    total-body-chars (reduce + (map #(count (:body %)) msgs))
                    uneven (json/read-str
                             (:stdout ((get-in g-tools ["google_gmail_read" :invoke!])
                                       {:thread_id "t-uneven" :max_chars 600}
                                       (constantly false)))
                             :key-fn keyword)]
                (is (= 10 (count msgs)))
                (is (= 1 (:decode_warnings (first msgs))))
                (is (<= total-body-chars 600)
                    (str "Thread read total body chars must be <= 600 cap, got " total-body-chars))
                (is (= 600 (count (:body (first (:messages uneven)))))
                    "600-char msg + empty msg at max_chars=600 must preserve all 600 chars")))

            (testing "P1/P2: Gmail RFC 2047 subject folds encoded words strictly <= 75 chars on valid codepoint boundaries"
              (reset! draft-raws [])
              (let [subj (apply str (repeat 24 "é"))
                    res ((get-in g-tools ["google_gmail_create_draft" :invoke!])
                         {:to ["bob@example.com"] :subject subj :body "hello"}
                         (constantly false))
                    raw-b64 (last @draft-raws)
                    raw-mime (String. (.decode (Base64/getUrlDecoder) ^String raw-b64) StandardCharsets/UTF_8)
                    words (re-seq #"=\?UTF-8\?B\?[A-Za-z0-9+/=]+\?=" raw-mime)]
                (is (= "succeeded" (:status res)))
                (is (>= (count words) 2) "24 non-ASCII chars must fold into >= 2 RFC 2047 encoded words")
                (is (every? #(<= (count %) 75) words)
                    (str "Every RFC 2047 encoded word must be <= 75 chars, got lengths: " (mapv count words)))
                (let [decoded (apply str (map (fn [w]
                                                (let [b64 (subs w 10 (- (count w) 2))]
                                                  (String. (.decode (Base64/getDecoder) b64) StandardCharsets/UTF_8)))
                                              words))]
                  (is (= subj decoded) "Decoded folded RFC 2047 words must round-trip exact UTF-8 subject"))))

            (testing "P1-9: Google Drive download cleanly rejects folders without calling /export"
              (let [res ((get-in g-tools ["google_drive_download" :invoke!])
                         {:file_id "folder-1"}
                         (constantly false))]
                (is (= "failed" (:status res)))
                (is (str/includes? (:stderr res) "cannot be downloaded or exported"))))

            (testing "Missed P1 #3: MS365 create_draft returns structured partial outcome and propagates :stopped on cancellation"
              (let [raw-res ((get-in m-tools ["ms365_mail_create_draft" :invoke!])
                             {:to ["bob@contoso.com"] :subject "Partial" :body "Hi"
                              :attachment_uuids ["u-a1" "u-a2"]}
                             (constantly false))
                    checked (if-let [threads (orig-opt app :harness/threads)]
                              ((:checked-outcome threads) raw-res)
                              raw-res)
                    parsed (json/read-str (:stdout checked) :key-fn keyword)]
                (is (= "failed" (:status checked)))
                (is (= "ms-draft-partial-1" (:draft_id checked)))
                (is (= 1 (:attachments_added checked)))
                (is (= "ms-draft-partial-1" (:draft_id parsed)))
                (is (= 1 (:attachments_added parsed)))
                (is (= "partial_draft_created" (:status parsed)))
                (is (false? (:sent parsed)))
                (is (str/includes? (:stderr checked) "ms-draft-partial-1")))
              ;; When stopped? flips true concurrent with a recoverable attachment failure,
              ;; MS365 must throw a harness-recognized :stopped exception (nil :tool-status).
              (reset! att-uploads 0)
              (let [stop-flag (atom false)
                    ex (try
                         ((get-in m-tools ["ms365_mail_create_draft" :invoke!])
                          {:to ["bob@contoso.com"] :subject "StopRace" :body "Hi"
                           :attachment_uuids ["u-a1" "u-a2"]}
                          (fn []
                            (when (>= @att-uploads 2) (reset! stop-flag true))
                            @stop-flag))
                         nil
                         (catch clojure.lang.ExceptionInfo e e))]
                (is (some? ex) "Concurrent stop + recoverable Graph error must propagate stop exception")
                (is (= :stopped (:reason (ex-data ex))))
                (is (nil? (:tool-status (ex-data ex)))))))
          (finally
            ((:close! app))
            ((:stop! mock))))))))

(deftest r2-integrations-security-and-lifecycle-regressions
  (with-temp-dir
    (fn [dir]
      (let [nested-part (fn [depth leaf-text]
                          (let [b64 (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                                     (.getBytes ^String leaf-text StandardCharsets/UTF_8))]
                            (loop [d (long depth)
                                   node {:mimeType "text/plain" :body {:data b64}}]
                              (if (zero? d)
                                node
                                (recur (dec d) {:mimeType "multipart/mixed" :parts [node]})))))
            deep-json (str (apply str (repeat 140 "[")) "1" (apply str (repeat 140 "]")))
            mock (start-mock-http!
                   (fn [{:keys [path]}]
                     (cond
                       (= path "/deep-json")
                       {:status 200 :headers {"Content-Type" "application/json"} :body deep-json}

                       (= path "/stream-big")
                       {:status 200 :headers {"Content-Type" "application/octet-stream"}
                        :body (apply str (repeat 65536 "x"))}

                       (= path "/gmail/users/me/messages/m-d32")
                       {:body {:id "m-d32" :threadId "t32"
                               :payload (nested-part 32 "ok-at-32")}}

                       (= path "/gmail/users/me/messages/m-d33")
                       {:body {:id "m-d33" :threadId "t33"
                               :payload (nested-part 33 "pruned-at-33")}}

                       (= path "/gmail/users/me/drafts")
                       {:status 200
                        :headers {"Content-Type" "application/json"}
                        :body (str (apply str (repeat 140 "[")) "1" (apply str (repeat 140 "]")))}

                       :else {:status 404 :body {:error "not-found"}})))
            settings {:threads/path (str (io/file dir "conv.sqlite3"))
                      :integrations/google {:client-id "g-cid"
                                            :gmail-api-base (str (:url mock) "/gmail")}}
            app (make-test-app dir settings)
            ep (:entrypoint-value app)
            tokens (ep :integrations/tokens)
            ctx (assoc app
                       :secrets/file (str (io/file dir "secrets.enc"))
                       :secrets/master-key (random-master-key))]
        (try
          ((:store-account! tokens) ctx "google" {:account-id "g1" :email "g@example.com"
                                                  :access-token "gtok" :expires-at-ms (+ (System/currentTimeMillis) 600000)})
          (testing "dead :read-file-bounded export is removed"
            (is (not (contains? tokens :read-file-bounded))))

          (testing "remote JSON depth > 128 is rejected safely without StackOverflowError"
            (let [res ((:http-json! tokens) {:method :get :url (str (:url mock) "/deep-json")})]
              (is (= 200 (:status res)))
              (is (nil? (:json res)) "Over-depth remote JSON must fail depth check cleanly"))
            ;; Required provider JSON (Gmail draft creation) MUST fail instead of succeeding with nil draft_id!
            (let [g-tools ((get-in (ep :chat/extensions) [:google-suite :tools]) ctx)]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"invalid or unsupported JSON"
                                    ((get-in g-tools ["google_gmail_create_draft" :invoke!])
                                     {:to ["bob@example.com"] :subject "Hi" :body "test"} (constantly false)))
                  "Over-depth 2xx JSON on required endpoint must throw instead of succeeding with nil draft_id")))

          (testing "Gmail MIME depth 32 is accepted while depth 33 is pruned with :decode_warnings"
            (let [g-tools ((get-in (ep :chat/extensions) [:google-suite :tools]) ctx)
                  r32 (json/read-str (:stdout ((get-in g-tools ["google_gmail_read" :invoke!])
                                               {:message_id "m-d32"} (constantly false)))
                                     :key-fn keyword)
                  r33 (json/read-str (:stdout ((get-in g-tools ["google_gmail_read" :invoke!])
                                               {:message_id "m-d33"} (constantly false)))
                                     :key-fn keyword)]
              (is (= "ok-at-32" (:body r32)))
              (is (nil? (:decode_warnings r32)))
              (is (= 1 (:decode_warnings r33)))
              (is (not= "pruned-at-33" (:body r33)))))

          (testing "decode-base64-bounded preserves :url and :basic dialects, ASCII \\s compat, rejects excess padding and non-ASCII space, and enforces size cap"
            (let [dec-fn (:decode-base64-bounded tokens)]
              ;; :url accepts URL alphabet, standard alphabet, ASCII \s whitespace (incl. \v/\f), missing & partial padding
              (is (= "hello?" (String. ^bytes (dec-fn :url "aGVsbG8_" 100 "too big") StandardCharsets/UTF_8)))
              (is (= "hello?" (String. ^bytes (dec-fn :url "aGVs bG8/\n" 100 "too big") StandardCharsets/UTF_8)))
              (is (= "a" (String. ^bytes (dec-fn :url "YQ=" 100 "too big") StandardCharsets/UTF_8)))
              (is (= "a" (String. ^bytes (dec-fn :url "YQ\u000B\f==" 100 "too big") StandardCharsets/UTF_8)))
              ;; :url rejects excess padding and non-ASCII whitespace (\u00A0)
              (is (thrown? IllegalArgumentException (dec-fn :url "YQ====" 100 "too big")))
              (is (thrown? IllegalArgumentException (dec-fn :url "YQ===" 100 "too big")))
              (is (thrown? IllegalArgumentException (dec-fn :url "QUJD=" 100 "too big")))
              (is (thrown? IllegalArgumentException (dec-fn :url "YQ\u00A0==" 100 "too big")))
              ;; :basic accepts ASCII \s whitespace & unpadded endings, rejects partial/excess padding & \u00A0
              (is (= "a" (String. ^bytes (dec-fn :basic "YQ" 100 "too big") StandardCharsets/UTF_8)))
              (is (= "hello?" (String. ^bytes (dec-fn :basic "aGVs\nbG8/" 100 "too big") StandardCharsets/UTF_8)))
              (is (= "a" (String. ^bytes (dec-fn :basic "YQ\u000B\f==" 100 "too big") StandardCharsets/UTF_8)))
              (is (thrown? IllegalArgumentException (dec-fn :basic "YQ=" 100 "too big")))
              (is (thrown? IllegalArgumentException (dec-fn :basic "YQ====" 100 "too big")))
              (is (thrown? IllegalArgumentException (dec-fn :basic "QUJD=" 100 "too big")))
              (is (thrown? IllegalArgumentException (dec-fn :basic "YQ\u00A0==" 100 "too big")))
              ;; Size cap enforced before decoding
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"too big"
                                    (dec-fn :url "aGVsbG8=" 4 "too big")))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"too big"
                                    (dec-fn :basic "aGVsbG8=" 4 "too big")))))

          (testing "Attachment read rejects same-size replacement, Java Map nil/mismatched fileKey, missing size, and missing sha256"
            (let [att-file (io/file dir "same-size.txt")
                  _ (spit att-file "AAAA1111")
                  orig-sha (let [md (java.security.MessageDigest/getInstance "SHA-256")]
                             (.formatHex (java.util.HexFormat/of)
                                         (.digest md (.getBytes "AAAA1111" StandardCharsets/UTF_8))))
                  bad-jmap (doto (java.util.HashMap.) (.put "fileKey" "stale-inode-key"))
                  nil-jmap (doto (java.util.HashMap.) (.put "fileKey" nil))
                  orig-opt (ep :llm/optional-entrypoint)
                  ctx-att (assoc ctx
                                 :chat/store ::mock-store
                                 :entrypoint-value
                                 (fn [k]
                                   (if (= k :harness/attachments)
                                     {:open-content
                                      (fn [_ _ {:keys [uuid]}]
                                        (case uuid
                                          "same-size-swapped"
                                          (do
                                            ;; Replace with different bytes of the EXACT same length (8 bytes)
                                            (spit att-file "BBBB2222")
                                            {:file att-file :name "same-size.txt" :content-type "text/plain"
                                             :byte-size 8 :sha256 orig-sha
                                             :stream-root (.toPath ^java.io.File dir)
                                             :stream-current? (constantly true)})
                                          "bad-file-key-jmap"
                                          {:file att-file :name "same-size.txt" :content-type "text/plain"
                                           :byte-size 8 :sha256 orig-sha
                                           :stream-version bad-jmap
                                           :stream-root (.toPath ^java.io.File dir)
                                           :stream-current? (constantly true)}
                                          "nil-file-key-jmap"
                                          {:file att-file :name "same-size.txt" :content-type "text/plain"
                                           :byte-size 8 :sha256 orig-sha
                                           :stream-version nil-jmap
                                           :stream-root (.toPath ^java.io.File dir)
                                           :stream-current? (constantly true)}
                                          "missing-size"
                                          {:file att-file :name "same-size.txt" :content-type "text/plain"
                                           :sha256 orig-sha
                                           :stream-root (.toPath ^java.io.File dir)
                                           :stream-current? (constantly true)}
                                          "missing-sha"
                                          {:file att-file :name "same-size.txt" :content-type "text/plain"
                                           :byte-size 8
                                           :stream-root (.toPath ^java.io.File dir)
                                           :stream-current? (constantly true)}))}
                                     (orig-opt ctx k))))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"changed during read"
                                    ((:read-workspace-attachment tokens) ctx-att "same-size-swapped" {:max-bytes 1024}))
                  "Same-size replacement MUST be rejected by SHA-256 verification on opened channel")
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"changed during open"
                                    ((:read-workspace-attachment tokens) ctx-att "bad-file-key-jmap" {:max-bytes 1024}))
                  "Java Map mismatched fileKey MUST be rejected")
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"changed during open"
                                    ((:read-workspace-attachment tokens) ctx-att "nil-file-key-jmap" {:max-bytes 1024}))
                  "Java Map nil fileKey MUST be rejected")
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"authoritative size"
                                    ((:read-workspace-attachment tokens) ctx-att "missing-size" {:max-bytes 1024}))
                  "Missing authoritative descriptor size MUST fail closed")
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"authoritative SHA-256"
                                    ((:read-workspace-attachment tokens) ctx-att "missing-sha" {:max-bytes 1024}))
                  "Missing authoritative SHA-256 digest MUST fail closed")
              ;; Production Unix dev/ino :stream-version succeeds for unchanged file and fails on changed ino
              (let [unix-file (io/file dir "prod-unix.txt")
                    _ (spit unix-file "HELLO-UNIX")
                    unix-sha (.formatHex (java.util.HexFormat/of)
                                         (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                                  (.getBytes "HELLO-UNIX" StandardCharsets/UTF_8)))
                    prod-sv (try (java.nio.file.Files/readAttributes
                                   (.toPath unix-file)
                                   "unix:isRegularFile,size,dev,ino,lastModifiedTime,ctime"
                                   (into-array java.nio.file.LinkOption [java.nio.file.LinkOption/NOFOLLOW_LINKS]))
                                 (catch Exception _ nil))]
                (when prod-sv
                  (let [bad-sv (doto (java.util.HashMap. ^java.util.Map prod-sv) (.put "ino" (long -999999)))
                        ctx-unix (assoc ctx
                                        :chat/store ::mock-store
                                        :entrypoint-value
                                        (fn [k]
                                          (if (= k :harness/attachments)
                                            {:open-content
                                             (fn [_ _ {:keys [uuid]}]
                                               (case uuid
                                                 "prod-ok"
                                                 {:file unix-file :name "prod-unix.txt" :content-type "text/plain"
                                                  :byte-size 10 :sha256 unix-sha
                                                  :stream-version prod-sv
                                                  :stream-root (.toPath ^java.io.File dir)
                                                  :stream-current? (constantly true)}
                                                 "prod-bad-ino"
                                                 {:file unix-file :name "prod-unix.txt" :content-type "text/plain"
                                                  :byte-size 10 :sha256 unix-sha
                                                  :stream-version bad-sv
                                                  :stream-root (.toPath ^java.io.File dir)
                                                  :stream-current? (constantly true)}))}
                                            (orig-opt ctx k))))
                        ok-res ((:read-workspace-attachment tokens) ctx-unix "prod-ok" {:max-bytes 1024})]
                    (is (= "HELLO-UNIX" (String. ^bytes (:bytes ok-res) StandardCharsets/UTF_8))
                        "Unchanged file with production Unix dev/ino :stream-version MUST succeed")
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"changed during open"
                                          ((:read-workspace-attachment tokens) ctx-unix "prod-bad-ino" {:max-bytes 1024}))
                        "Changed Unix inode in :stream-version MUST fail closed")
                    ;; Legitimate edit leaving a stale non-blank SHA-256 refreshes ONCE via :resolve-file and succeeds!
                    (let [refreshed? (atom false)
                          stale-sha (apply str (repeat 64 "a"))
                          ctx-refresh (assoc ctx
                                             :chat/store ::mock-store
                                             :entrypoint-value
                                             (fn [k]
                                               (if (= k :harness/attachments)
                                                 {:resolve-file (fn [_ _ _ _] (reset! refreshed? true) {:sha256 unix-sha})
                                                  :open-content
                                                  (fn [_ _ _]
                                                    {:file unix-file :name "prod-unix.txt" :content-type "text/plain"
                                                     :byte-size 10 :sha256 (if @refreshed? unix-sha stale-sha)
                                                     :stream-version prod-sv
                                                     :stream-root (.toPath ^java.io.File dir)
                                                     :stream-current? (constantly true)})}
                                                 (orig-opt ctx k))))
                          ref-res ((:read-workspace-attachment tokens) ctx-refresh "stale-edit" {:max-bytes 1024})]
                      (is (true? @refreshed?) "Stale non-blank SHA-256 must trigger :resolve-file refresh")
                      (is (= "HELLO-UNIX" (String. ^bytes (:bytes ref-res) StandardCharsets/UTF_8)))))))
              ;; store-account! rejects space-wrapped / malformed bearer tokens
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid OAuth access token"
                                    ((:store-account! tokens) ctx "google" {:account-id "bad-space"
                                                                            :email "bad@example.com"
                                                                            :access-token " tok-with-spaces "
                                                                            :expires-at-ms (+ (System/currentTimeMillis) 600000)})))))

          (testing "http-bytes! checks stopped? during streaming body reads"
            (let [calls (atom 0)
                  ex (try
                       ((:http-bytes! tokens) {:method :get :url (str (:url mock) "/stream-big")
                                               :stopped? (fn [] (> (swap! calls inc) 2))})
                       nil
                       (catch clojure.lang.ExceptionInfo e e))]
              (is (some? ex))
              (is (= :stopped (:reason (ex-data ex))))))
          (finally
            ((:close! app))
            ((:stop! mock)))))))

  (testing "OAuth token error never leaks response secrets AND blocked event subscriber never strands listener/capacity"
      (with-temp-dir
        (fn [dir]
          (let [token-mode (atom :secret-leak)
                mock (start-mock-http!
                       (fn [{:keys [path]}]
                         (cond
                           (= path "/token")
                           (case @token-mode
                             :secret-leak
                             {:status 400
                              :headers {"Content-Type" "application/json"}
                              :body "{\"access_token\":\"SECRET_SENTINEL_XYZ_999\",\"error\":\"evil_SECRET_SENTINEL_XYZ_999\",\"error_description\":\"leak SECRET_SENTINEL_XYZ_999\"}"}
                             :malformed-2xx-token
                             {:status 200
                              :body {:access_token "bad\r\nSECRET_HEADER_999" :expires_in 3600 :scope "email"}}
                             {:body {:access_token "tok-ok" :expires_in 3600 :scope "email"}})
                           (= path "/userinfo")
                           {:body {:sub "sub-block" :email "ok@example.com" :name "OK User"}}
                           :else {:status 404 :body {:error "not-found"}})))
                settings {:threads/path (str (io/file dir "oauth-sec.sqlite3"))
                          :integrations/google {:client-id "g-cid"
                                                :auth-url (str (:url mock) "/auth")
                                                :token-url (str (:url mock) "/token")
                                                :userinfo-url (str (:url mock) "/userinfo")}}
                app (make-test-app dir settings)
                ep (:entrypoint-value app)
                tokens (ep :integrations/tokens)
                events-bus (ep :harness/events)
                seen-errors (atom [])
                sub-entered (promise)
                block-gate (promise)
                block-subs? (atom false)
                unsub! ((:subscribe events-bus)
                        {:on-event (fn [ev]
                                     (when (= "integration.error" (:type ev))
                                       (swap! seen-errors conj ev))
                                     (when (and @block-subs? (= "integration.connected" (:type ev)))
                                       (deliver sub-entered true)
                                       @block-gate))})
                ctx (assoc app
                           :secrets/file (str (io/file dir "secrets.enc"))
                           :secrets/master-key (random-master-key))
                http (HttpClient/newHttpClient)]
            (try
              ;; 1. Rejected token response containing sentinel secret MUST NOT leak into HTML or integration.error
              (let [{:keys [auth_url redirect_uri]} ((:start-oauth-flow! tokens) ctx nil :google {:label "leak-test"})
                    state-param (get (parse-qs (.getRawQuery (URI/create auth_url))) "state")
                    resp (.send http
                                (.build (HttpRequest/newBuilder
                                          (URI/create (str redirect_uri "?code=bad-code&state=" state-param))))
                                (HttpResponse$BodyHandlers/ofString))]
                (is (= 502 (.statusCode resp)))
                (is (not (str/includes? (.body resp) "SECRET_SENTINEL_XYZ_999"))
                    "Browser callback HTML must never contain raw token endpoint response text")
                (Thread/sleep 100)
                (is (seq @seen-errors) "integration.error event should be published")
                (is (not (some #(str/includes? (pr-str %) "SECRET_SENTINEL_XYZ_999") @seen-errors))
                    "integration.error event must never contain raw token endpoint response text"))

              ;; 1b. Malformed 2xx access_token (with CR/LF) MUST be rejected before Authorization header use/persistence without leaking token
              (reset! token-mode :malformed-2xx-token)
              (let [{:keys [auth_url redirect_uri]} ((:start-oauth-flow! tokens) ctx nil :google {:label "bad-tok"})
                    state-param (get (parse-qs (.getRawQuery (URI/create auth_url))) "state")
                    resp (.send http
                                (.build (HttpRequest/newBuilder
                                          (URI/create (str redirect_uri "?code=bad-tok-code&state=" state-param))))
                                (HttpResponse$BodyHandlers/ofString))]
                (is (= 502 (.statusCode resp)))
                (is (not (str/includes? (.body resp) "SECRET_HEADER_999"))
                    "Malformed 2xx access_token must never leak into callback HTML")
                (Thread/sleep 80)
                (is (not (some #(str/includes? (pr-str %) "SECRET_HEADER_999") @seen-errors))
                    "Malformed 2xx access_token must never leak into integration.error"))

              ;; 2. Blocked event subscriber must NOT strand listener port or exhaust 8-flow capacity
              (reset! token-mode :ok)
              (reset! block-subs? true)
              (let [ports (atom [])]
                (dotimes [i 9]
                  (let [{:keys [auth_url redirect_uri]} ((:start-oauth-flow! tokens) ctx nil :google {:label (str "cap-" i)})
                        uri (URI/create redirect_uri)
                        state-param (get (parse-qs (.getRawQuery (URI/create auth_url))) "state")
                        resp (.send http
                                    (.build (HttpRequest/newBuilder
                                              (URI/create (str redirect_uri "?code=ok-code&state=" state-param))))
                                    (HttpResponse$BodyHandlers/ofString))]
                    (swap! ports conj (.getPort uri))
                    (is (= 200 (.statusCode resp)) (str "Flow " i " must complete 200 despite blocked subscriber"))))
                ;; Verify listener ports are actually released (give 50ms cleanup a moment)
                (Thread/sleep 200)
                (let [first-port (first @ports)]
                  (is (thrown? java.net.ConnectException
                               (.send http
                                      (.build (HttpRequest/newBuilder
                                                (URI/create (str "http://127.0.0.1:" first-port "/callback"))))
                                      (HttpResponse$BodyHandlers/ofString)))
                      "First OAuth callback port must be released even while subscriber is still blocked"))
                ;; Confirm subscriber actually entered and is actively blocked before closing app!
                (is (true? (deref sub-entered 3000 false))
                    "Subscriber must be actively blocked inside event delivery before close!")
                ;; Closing the app WHILE subscriber is STILL blocked must finish cleanly with 0 quarantined / 0 faults!
                (let [close-summary ((:close! app))]
                  (is (empty? (:quarantined close-summary))
                      (str "OAuth event pool must NOT quarantine on close with blocked subscriber: " close-summary))
                  (is (empty? (:faults close-summary))
                      (str "OAuth event pool must NOT report :faults on close: " close-summary))))
              (finally
                (deliver block-gate true)
                (unsub!)
                (try ((:close! app)) (catch Throwable _ nil))
                ((:stop! mock)))))))

      (testing "OAuth persistence interrupts blocked provider lock on cleanup (never writes late) and bounds stalled writes until exit"
        (with-temp-dir
          (fn [dir]
            (let [userinfo-sub (atom "blocked-cb")
                  mock (start-mock-http!
                         (fn [{:keys [path]}]
                           (cond
                             (= path "/token")
                             {:body {:access_token "tok-ok" :expires_in 3600 :scope "email"}}
                             (= path "/userinfo")
                             {:body {:sub @userinfo-sub :email (str @userinfo-sub "@example.com") :name "User"}}
                             :else {:status 404 :body {:error "not-found"}})))
                  db (atom {})
                  puts (atom [])
                  holder-entered (promise)
                  holder-release (promise)
                  read-block-active? (atom false)
                  read-entered (promise)
                  read-release (promise)
                  stall-entered (promise)
                  stall-release (promise)
                  stub-secrets {:list-keys (fn [_]
                                             (when @read-block-active?
                                               (deliver read-entered true)
                                               ;; Simulate non-interruptible monitor read inside secrets.clj
                                               (loop []
                                                 (let [done? (try
                                                               (true? (deref read-release 10000 false))
                                                               (catch InterruptedException _ :retry))]
                                                   (when (= done? :retry) (recur)))))
                                             (keys @db))
                                :get (fn [k _] (get @db k))
                                :delete! (fn [k _] (swap! db dissoc k))
                                :put! (fn [k v _]
                                        (swap! puts conj k)
                                        (when (= k "integrations/google/lock-holder")
                                          (deliver holder-entered true)
                                          @holder-release)
                                        (when (= k "integrations/google/stall-put")
                                          (deliver stall-entered true)
                                          ;; Simulate an uninterruptible stalled persistence write
                                          (loop []
                                            (let [done? (try
                                                          (true? (deref stall-release 10000 false))
                                                          (catch InterruptedException _ :retry))]
                                              (when (= done? :retry) (recur)))))
                                        (swap! db assoc k v))}
                  settings {:threads/path (str (io/file dir "oauth-persist.sqlite3"))
                            :integrations/google {:client-id "g-cid"
                                                  :auth-url (str (:url mock) "/auth")
                                                  :token-url (str (:url mock) "/token")
                                                  :userinfo-url (str (:url mock) "/userinfo")}}
                  ws (io/file dir "workspace")
                  _ (.mkdirs ws)
                  app (cordis/application {:plugin-path plugin-path
                                           :host-config {:workspace/root (.getCanonicalPath ws)}})
                  {:keys [register-plugin! register-entrypoint]} app
                  _ (do
                      (register-entrypoint :settings/defaults settings)
                      (register-entrypoint :settings/get (fn [_] settings))
                      (register-entrypoint :settings/set! (fn [_ v] v))
                      (register-entrypoint :secrets/store stub-secrets)
                      (doseq [id ["cordis/plugins/llm/libraries"
                                  "cordis/plugins/llm/common"
                                  "cordis/plugins/llm/sqlite"
                                  "cordis/plugins/llm/events"
                                  "cordis/plugins/llm/threads"
                                  "cordis/plugins/llm/runs"
                                  "cordis/plugins/llm/attachments"
                                  "cordis/plugins/llm/server"
                                  "cordis/plugins/integrations/core"
                                  "cordis/plugins/integrations/google"]]
                        (register-plugin! id)))
                  tokens ((:entrypoint-value app) :integrations/tokens)
                  http (HttpClient/newHttpClient)]
              (try
                ;; A. Hold provider ReentrantLock across 1500ms cleanup; callback must abort cleanly and NEVER call :put!
                (let [holder-fut (future
                                   ((:store-account! tokens) app "google"
                                    {:account-id "lock-holder"
                                     :email "holder@example.com"
                                     :access-token "tok-holder"
                                     :expires-at-ms (+ (System/currentTimeMillis) 600000)}))
                      _ (is (true? (deref holder-entered 3000 false))
                            "Holder must acquire provider lock before OAuth callback runs")
                      {:keys [auth_url redirect_uri]} ((:start-oauth-flow! tokens) app nil :google {:label "lock-blocked"})
                      state-param (get (parse-qs (.getRawQuery (URI/create auth_url))) "state")
                      cb-fut (future
                               (try
                                 (.send http
                                        (.build (HttpRequest/newBuilder
                                                  (URI/create (str redirect_uri "?code=ok&state=" state-param))))
                                        (HttpResponse$BodyHandlers/ofString))
                                 (catch Exception e e)))]
                  ;; Wait past 1500ms hard-close cleanup; HTTP client call must terminate instead of hanging.
                  (is (not= :timeout (deref cb-fut 5000 :timeout))
                      "Blocked OAuth callback must be aborted by 1500ms cleanup")
                  (Thread/sleep 100)
                  ;; Release the provider lock and verify the aborted callback NEVER calls :put!
                  (deliver holder-release true)
                  (is (not= :timeout (deref holder-fut 3000 :timeout)))
                  (Thread/sleep 200)
                  (is (not (some #(= % "integrations/google/blocked-cb") @puts))
                      (str "Interrupted OAuth callback must NEVER call :put! after provider lock release, puts=" @puts)))

                ;; B. Uninterruptible stalled :put! keeps capacity bounded after 1500ms listener close until exit.
                (reset! userinfo-sub "stall-put")
                (let [{:keys [auth_url redirect_uri]} ((:start-oauth-flow! tokens) app nil :google {:label "stall-1"})
                      port (.getPort (URI/create redirect_uri))
                      state-param (get (parse-qs (.getRawQuery (URI/create auth_url))) "state")
                      cb-fut (future
                               (try
                                 (.send http
                                        (.build (HttpRequest/newBuilder
                                                  (URI/create (str redirect_uri "?code=ok&state=" state-param))))
                                        (HttpResponse$BodyHandlers/ofString))
                                 (catch Exception e e)))]
                  (is (true? (deref stall-entered 3000 false))
                      "Stalled persistence flow must enter :put!")
                  ;; Wait past 1500ms cleanup so its loopback listener closes while :put! is still stalled.
                  (is (not= :timeout (deref cb-fut 5000 :timeout)))
                  (Thread/sleep 150)
                  (is (thrown? java.net.ConnectException
                               (.send http
                                      (.build (HttpRequest/newBuilder
                                                (URI/create (str "http://127.0.0.1:" port "/callback"))))
                                      (HttpResponse$BodyHandlers/ofString)))
                      "Stalled flow's loopback port must still close at 1500ms")
                  ;; Only 7 additional flows can start (1 persisting + 7 active = 8 max); the 8th active must fail closed!
                  (let [extra-flows (mapv (fn [i]
                                            ((:start-oauth-flow! tokens) app nil :google {:label (str "fill-" i)}))
                                          (range 7))]
                    (is (= 7 (count extra-flows)))
                    (let [overflow-ex (try
                                        ((:start-oauth-flow! tokens) app nil :google {:label "overflow"})
                                        nil
                                        (catch clojure.lang.ExceptionInfo e e))]
                      (is (some? overflow-ex)
                          "Stalled persistence must continue counting against flow capacity until :put! exits")
                      (is (= :unavailable (:reason (ex-data overflow-ex)))))
                    ;; Release the stalled write; once it exits, its persistence slot must be freed.
                    (deliver stall-release true)
                    (Thread/sleep 200)
                    (let [recovered ((:start-oauth-flow! tokens) app nil :google {:label "recovered"})]
                      (is (string? (:flow_id recovered))
                          "Capacity must recover once stalled persistence exits")
                      ((:close-flow! tokens) (:flow_id recovered)))
                    (doseq [{:keys [flow_id]} extra-flows]
                      ((:close-flow! tokens) flow_id))))
                ;; C. Non-interruptible secrets read (:list-keys/:get) held across 1500ms cleanup
                ;; must abort cleanly once the read unblocks and perform ZERO subsequent :put! calls.
                (reset! userinfo-sub "blocked-read")
                (reset! read-block-active? true)
                (let [puts-before (count @puts)
                      {:keys [auth_url redirect_uri]} ((:start-oauth-flow! tokens) app nil :google {:label "read-blocked"})
                      state-param (get (parse-qs (.getRawQuery (URI/create auth_url))) "state")
                      cb-fut (future
                               (try
                                 (.send http
                                        (.build (HttpRequest/newBuilder
                                                  (URI/create (str redirect_uri "?code=ok&state=" state-param))))
                                        (HttpResponse$BodyHandlers/ofString))
                                 (catch Exception e e)))]
                  (is (true? (deref read-entered 3000 false))
                      "Callback must enter secrets :list-keys read before cleanup")
                  ;; Wait past 1500ms hard-close cleanup while :list-keys is still blocked.
                  (is (not= :timeout (deref cb-fut 5000 :timeout))
                      "Blocked-read OAuth callback listener must close at 1500ms")
                  (Thread/sleep 100)
                  (reset! read-block-active? false)
                  (deliver read-release true)
                  (Thread/sleep 200)
                  (is (= puts-before (count @puts))
                      (str "Callback resuming from blocked read after cleanup must make ZERO :put! calls, new puts="
                           (subvec @puts puts-before))))

                (let [close-summary ((:close! app))]
                  (is (empty? (:quarantined close-summary))
                      (str "OAuth persistence app close must have 0 quarantined: " close-summary))
                  (is (empty? (:faults close-summary))
                      (str "OAuth persistence app close must have 0 faults: " close-summary)))
                (finally
                  (deliver holder-release true)
                  (deliver read-release true)
                  (deliver stall-release true)
                  (try ((:close! app)) (catch Throwable _ nil))
                  ((:stop! mock))))))))))
