(ns http-server-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cordis :as cordis]
            [harness-test :as h])
  (:import [java.io BufferedReader ByteArrayInputStream InputStreamReader OutputStream]
           [java.net Socket URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.time Duration]
           [java.util.concurrent CountDownLatch TimeUnit]))

(defn- http-app [dir]
  (let [{:keys [register-plugin!] :as app}
        (h/application {:threads/path (str (io/file dir "http.sqlite3"))})]
    (doseq [id ["llm/attachments" "llm/server" "llm/subagents" "llm/http-server" "llm/server-owner"]]
      (register-plugin! (str "cordis/plugins/" id)))
    app))

(defn- raw-http
  "Send a raw HTTP/1.1 request over a TCP socket (allowing arbitrary Host/Origin/Transfer-Encoding)."
  [port raw-request]
  (with-open [sock (Socket. "127.0.0.1" (int port))]
    (.setSoTimeout sock 5000)
    (let [out (.getOutputStream sock)
          in (BufferedReader. (InputStreamReader. (.getInputStream sock) StandardCharsets/UTF_8))]
      (.write out (.getBytes ^String raw-request StandardCharsets/UTF_8))
      (.flush out)
      (let [status-line (.readLine in)
            status (some-> (second (str/split (or status-line "") #"\s+")) parse-long)
            headers (loop [acc {}]
                      (let [line (.readLine in)]
                        (if (or (nil? line) (= "" line))
                          acc
                          (let [[k v] (str/split line #":\s*" 2)]
                            (recur (assoc acc (str/lower-case k) (or v "")))))))
            body (StringBuilder.)
            buf (char-array 4096)]
        (try
          (loop []
            (let [n (.read in buf)]
              (when (pos? n)
                (.append body buf 0 n)
                (recur))))
          (catch Exception _))
        {:status status :headers headers :body (str body)}))))

(defn- jdk-request [method url headers body]
  (let [client (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 5)) (.build))
        b (HttpRequest/newBuilder (URI/create url))]
    (try
      (doseq [[k v] headers] (.header b k v))
      (case method
        :get (.GET b)
        :head (.method b "HEAD" (HttpRequest$BodyPublishers/noBody))
        :post (.POST b (if (bytes? body)
                         (HttpRequest$BodyPublishers/ofByteArray ^bytes body)
                         (HttpRequest$BodyPublishers/ofString (or body ""))))
        :put (.PUT b (HttpRequest$BodyPublishers/ofString (or body "")))
        :delete (.DELETE b))
      (let [resp (.send client (.build b) (HttpResponse$BodyHandlers/ofString))]
        {:status (.statusCode resp)
         :headers (into {} (map (fn [[k vs]] [(str/lower-case k) (str/join ", " vs)]))
                        (.map (.headers resp)))
         :body (.body resp)
         :json (try (json/read-str (.body resp) :key-fn keyword) (catch Exception _ nil))})
      (finally
        (when (instance? java.lang.AutoCloseable client)
          (try (.close ^java.lang.AutoCloseable client) (catch Exception _)))))))

(deftest strict-localhost-security
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value] :as app} (http-app dir)
            store ((entrypoint-value :threads/store) app)
            start! (entrypoint-value :http-server/start!)]
        (testing "refuses non-local bind without explicit :allow-non-local? opt-in"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to bind non-localhost"
                                (start! app {:host "0.0.0.0" :port 0 :store store}))))
        (testing "refuses non-local bind without explicit non-empty token"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"authentication token"
                                (start! app {:host "0.0.0.0" :port 0 :allow-non-local? true :store store}))))
        (let [srv (start! app {:store store :max-upload-bytes 1024})
              port (:port srv)
              url (:url srv)
              token (:token srv)]
          (try
            (testing "DNS-rebinding Host header is rejected with 403"
              (let [r (raw-http port (str "GET /v1/health HTTP/1.1\r\nHost: evil.example:" port "\r\nConnection: close\r\n\r\n"))]
                (is (= 403 (:status r)))))
            (testing "cross-port and cross-site Origin headers are rejected with 403 and no CORS"
              (let [r1 (raw-http port (str "GET /v1/health HTTP/1.1\r\nHost: 127.0.0.1:" port
                                           "\r\nOrigin: http://127.0.0.1:9999\r\nConnection: close\r\n\r\n"))
                    r2 (raw-http port (str "GET /v1/health HTTP/1.1\r\nHost: 127.0.0.1:" port
                                           "\r\nOrigin: https://evil.example\r\nConnection: close\r\n\r\n"))]
                (is (= 403 (:status r1)))
                (is (= 403 (:status r2)))
                (is (nil? (get-in r1 [:headers "access-control-allow-origin"])))))
            (testing "cross-site Sec-Fetch-Site is rejected on /v1/* and /auth/*"
              (let [r (raw-http port (str "GET /v1/threads HTTP/1.1\r\nHost: 127.0.0.1:" port
                                          "\r\nSec-Fetch-Site: cross-site\r\nAuthorization: Bearer " token
                                          "\r\nConnection: close\r\n\r\n"))]
                (is (= 403 (:status r)))))
            (testing "Bearer auth enforcement (401 missing/bad, 200 valid, 403 client on admin)"
              (is (= 200 (:status (jdk-request :get (str url "/v1/health") {} nil))))
              (is (= 401 (:status (jdk-request :get (str url "/v1/threads") {} nil))))
              (is (= 401 (:status (jdk-request :get (str url "/v1/threads") {"Authorization" "Bearer wrong"} nil))))
              (is (= 200 (:status (jdk-request :get (str url "/v1/threads") {"Authorization" (str "Bearer " token)} nil)))))
            (testing "browser pairing ticket is single-use and grants scoped :client Bearer token"
              (let [{:keys [ticket]} ((:issue-ticket! srv))
                    pair1 (jdk-request :post (str url "/auth/pair")
                                       {"Content-Type" "application/json"}
                                       (json/write-str {:ticket ticket}))
                    pair2 (jdk-request :post (str url "/auth/pair")
                                       {"Content-Type" "application/json"}
                                       (json/write-str {:ticket ticket}))
                    browser-tok (get-in pair1 [:json :token])]
                (is (= 200 (:status pair1)))
                (is (string? browser-tok))
                (is (= "client" (get-in pair1 [:json :scope])))
                (is (= 401 (:status pair2)) "Pairing ticket must be single-use")
                (is (= 200 (:status (jdk-request :get (str url "/v1/threads")
                                                 {"Authorization" (str "Bearer " browser-tok)} nil))))
                (is (= 403 (:status (jdk-request :post (str url "/v1/plugins/reload")
                                                 {"Authorization" (str "Bearer " browser-tok)
                                                  "Content-Type" "application/json"} "{}")))
                    "Browser client token must not access admin reload endpoint")))
            (testing "concurrent pairing consumes one ticket exactly once"
              (let [{:keys [ticket]} ((:issue-ticket! srv))
                    attempts (mapv (fn [_] (future (:status (jdk-request :post (str url "/auth/pair") {}
                                                           (json/write-str {:ticket ticket}))))) (range 6))]
                (is (= {200 1, 401 5} (frequencies (map deref attempts))))))
            (testing "GET / serves HTML with connect-src 'self' CSP and no restrictive meta CSP"
              (let [home (jdk-request :get (str url "/") {} nil)
                    csp (get-in home [:headers "content-security-policy"])]
                (is (= 200 (:status home)))
                (is (str/includes? csp "connect-src 'self'"))
                (is (str/includes? csp "frame-src blob:"))
                (is (str/includes? csp "frame-ancestors 'self'"))
                (is (not (str/includes? csp "frame-ancestors 'none'")))
                (is (str/includes? csp "object-src 'none'"))
                (is (not (str/includes? csp "object-src blob:")))
                (is (not (re-find #"(?i)<meta[^>]+Content-Security-Policy" (:body home))))))
            (testing "oversized chunked upload without Content-Length is rejected with 413"
              (let [chunk (apply str (repeat 2048 "A"))
                    chunk-hex (Integer/toHexString (count chunk))
                    raw (str "POST /v1/workspace/files HTTP/1.1\r\n"
                             "Host: 127.0.0.1:" port "\r\n"
                             "Authorization: Bearer " token "\r\n"
                             "X-Filename: big.bin\r\n"
                             "Transfer-Encoding: chunked\r\n"
                             "Connection: close\r\n\r\n"
                             chunk-hex "\r\n" chunk "\r\n0\r\n\r\n")
                    r (raw-http port raw)]
                (is (= 413 (:status r)))))
            (finally ((:stop! srv)))))))))

(deftest advertised-ipv6-authority-works-for-opt-in-bind
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (http-app dir)
            server ((ep :http-server/start!) app {:store ((ep :threads/store) app) :host "0:0:0:0:0:0:0:1"
                                                  :allow-non-local? true
                                                  :token "test-token-with-at-least-32-chars"})]
        (try
          (is (= 200 (:status (jdk-request :get (str (:url server) "/v1/health") {} nil))))
          (finally ((:stop! server))))))))

(deftest static-assets-stay-in-the-served-directory
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (http-app dir)
            web (io/file dir "public")
            local (io/file web "theme" "style.css")
            other (io/file dir "other" "style.css")]
        (io/make-parents local)
        (io/make-parents other)
        (spit local "body {}")
        (spit other "header {}")
        (let [srv ((ep :http-server/start!) app {:store ((ep :threads/store) app) :web-root web})]
          (try
            (is (= "body {}" (:body (jdk-request :get (str (:url srv) "/app/theme/style.css") {} nil))))
            ;; Windows may require a separate privilege to create symbolic links.
            (when (contains? (.supportedFileAttributeViews (.getFileSystem (.toPath web))) "posix")
              (Files/createSymbolicLink (.toPath (io/file web "linked")) (.toPath (.getParentFile other))
                                        (make-array FileAttribute 0))
              (is (= 404 (:status (jdk-request :get (str (:url srv) "/app/linked/style.css") {} nil)))))
            (finally ((:stop! srv)))))))))

(deftest sse-streaming-flush-and-stalled-subscriber-eviction
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (http-app dir)
            store ((entrypoint-value :threads/store) app)
            _ (attach! {:target :llm/complete!
                        :transform (constantly
                                     (fn [_ _ emit!]
                                       (dotimes [i 12]
                                         (emit! (str "chunk-" i " "))
                                         (Thread/sleep 2))
                                       {:message {:role "assistant" :content "Streamed ok"}}))})
            srv ((entrypoint-value :http-server/start!) app {:store store :heartbeat-ms 200 :sse-max-events 64 :sse-max-bytes 65536})
            port (:port srv)
            url (:url srv)
            token (:token srv)
            auth {"Authorization" (str "Bearer " token) "Content-Type" "application/json"}]
        (try
          (let [created (jdk-request :post (str url "/v1/threads") auth (json/write-str {:title "SSE"}))
                tid (get-in created [:json :thread :id])]
            (is (= 201 (:status created)))
            ;; 1. Open a healthy SSE subscriber + a completely stalled (non-reading) raw socket subscriber.
            (with-open [healthy-sock (Socket. "127.0.0.1" (int port))
                        stalled-sock (Socket. "127.0.0.1" (int port))]
              (.setSoTimeout healthy-sock 5000)
              (let [sse-req (str "GET /v1/events?thread_id=" tid " HTTP/1.1\r\n"
                                 "Host: 127.0.0.1:" port "\r\n"
                                 "Authorization: Bearer " token "\r\n\r\n")]
                (.write (.getOutputStream stalled-sock) (.getBytes sse-req StandardCharsets/UTF_8))
                (.flush (.getOutputStream stalled-sock))
                (.write (.getOutputStream healthy-sock) (.getBytes sse-req StandardCharsets/UTF_8))
                (.flush (.getOutputStream healthy-sock))
                (let [in (BufferedReader. (InputStreamReader. (.getInputStream healthy-sock) StandardCharsets/UTF_8))
                      connected (promise)
                      completed (CountDownLatch. 1)
                      lines (atom [])
                      reader (doto (Thread. ^Runnable
                                     (fn []
                                       (try
                                         (loop []
                                           (when-let [line (.readLine in)]
                                             (swap! lines conj line)
                                             (when (= ": connected" line) (deliver connected true))
                                             (when (str/includes? line "event: run.completed") (.countDown completed))
                                             (when (pos? (.getCount completed)) (recur))))
                                         (catch Exception _))))
                               (.setDaemon true)
                               (.start))]
                  ;; Immediate first-frame flush check
                  (is (true? (deref connected 3000 false)) "SSE stream must flush : connected immediately")
                  ;; Fire run while stalled-sock refuses to read
                  (let [run-resp (jdk-request :post (str url "/v1/threads/" tid "/runs") auth
                                              (json/write-str {:prompt "Stream lots of chunks"}))]
                    (is (= 202 (:status run-resp)))
                    (is (.await completed 5 TimeUnit/SECONDS)
                        "Healthy subscriber must receive run.completed without stalling on slow subscriber")
                    (is (some #(str/includes? % "event: run.delta") @lines))
                    ;; Wait briefly for the background run worker to release SQLite turn-lock files before temp-dir cleanup.
                    (let [runs (entrypoint-value :harness/runs)
                          deadline (+ (System/currentTimeMillis) 2000)]
                      (while (and (seq ((:list-active runs))) (< (System/currentTimeMillis) deadline))
                        (Thread/sleep 10))))))))
          (finally ((:stop! srv))))))))

(deftest file-stream-framing-uses-the-open-file
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :keys [attach!] :as app} (http-app dir)
            file (io/file dir "attachment")
            _ (attach! {:target :server/routes
                        :extends {:server/routes {:conj {:method :get :path "/v1/test-file" :scope :client
                                                        :handler (fn [_] {:status 200 :body file
                                                                          :headers {"content-length" "10"}})}}}})
            srv ((ep :http-server/start!) app {:store ((ep :threads/store) app)})]
        (try
          (doseq [content ["" "updated"]]
            (spit file content)
            (let [r (jdk-request :get (str (:url srv) "/v1/test-file") {"Authorization" (str "Bearer " (:token srv))} nil)]
              (is (= content (:body r)))
              (is (= (str (count content)) (get-in r [:headers "content-length"])))
              (is (nil? (get-in r [:headers "transfer-encoding"])))))
          (finally ((:stop! srv))))))))

(deftest paired-event-stream-closes-at-session-expiry
  (h/with-temp-dir
    (fn [dir]
      (let [{ep :entrypoint-value :as app} (http-app dir)
            srv ((ep :http-server/start!) app {:store ((ep :threads/store) app) :session-ttl-ms 1000})]
        (try
          (let [url (:url srv)
                ticket (:ticket ((:issue-ticket! srv)))
                pair (jdk-request :post (str url "/auth/pair") {} (json/write-str {:ticket ticket}))
                auth {"Authorization" (str "Bearer " (get-in pair [:json :token]))}
                response (deref (future (jdk-request :get (str url "/v1/events") auth nil)) 5000 nil)]
            (is (= 200 (:status response)))
            (is (str/includes? (str (:body response)) ": connected"))
            (is (= 401 (:status (jdk-request :get (str url "/v1/threads") auth nil)))))
          (finally ((:stop! srv))))))))

(deftest ephemeral-eof-shutdown
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value] :as app} (http-app dir)
            ownership (entrypoint-value :server/ownership)
            cfg-dir (io/file dir "config")
            cfg-file (io/file cfg-dir "cordis/settings.edn")
            _ (io/make-parents cfg-file)
            _ (spit cfg-file (pr-str {:threads/path (str (io/file dir "default.sqlite3"))}))
            env {"XDG_CONFIG_HOME" (str cfg-dir)}]
        (testing "ephemeral mode spawns server and exits cleanly when parent closes stdin (EOF)"
          (let [eph ((:spawn-ephemeral! ownership) app
                     {:env env})
                ^Process proc (:process eph)]
            (try
              (is (true? (:spawned? eph)))
              (is (some? ((:probe-health ownership) (:url eph) 2000)))
              (is (= "Cordis" (get-in (jdk-request :get (str (:url eph) "/v1/presentation")
                                       {"Authorization" (str "Bearer " (:token eph))} nil) [:json :name])))
              ((:stop! eph))
              (is (not (.isAlive proc)) "Ephemeral server must exit cleanly on parent stdin EOF")
              (finally
                (when (.isAlive proc) (.destroyForcibly proc))))))))))

(deftest server-bootstrap-resolves-manifest-through-symlinked-plugin-root
  (h/with-temp-dir
    (fn [dir]
      (when (contains? (.supportedFileAttributeViews (.getFileSystem (.toPath dir))) "posix")
        (let [real-root (io/file dir "real")
              real-llm (io/file real-root "plugins" "llm")
              link-plugins (.toPath (io/file dir "linked-plugins"))
              manifest-file (io/file real-root "custom-startup.txt")
              seen (atom nil)]
          (.mkdirs real-llm)
          (io/copy (io/file h/plugins "llm/server-bootstrap.clj") (io/file real-llm "server-bootstrap.clj"))
          (spit manifest-file "settings\nllm/common\n")
          (Files/createSymbolicLink link-plugins (.toPath (io/file real-root "plugins"))
                                    (make-array FileAttribute 0))
          (let [app (cordis/application {:plugin-path [(.toFile link-plugins) h/base-plugins]})]
            ((:register-entrypoint app) :app/run (constantly 0))
            ((:register-plugin! app) "cordis/plugins/llm/server-bootstrap")
            (((:entrypoint-value app) :app/run)
             (assoc app
                    :args ["--manifest" (.getAbsolutePath manifest-file) "--port" "0"]
                    :register-plugin! (constantly nil)
                    :entrypoint-value (constantly (fn [ctx] (reset! seen (:args ctx)) 0))))
            (is (= ["cordis/plugins/settings" "cordis/plugins/llm/common"
                    "cordis/plugins/llm/http-server" "cordis/plugins/llm/server-owner"
                    "--" "--port" "0"]
                   @seen))))))))

(defn- pair-browser-token [srv]
  (let [{:keys [ticket]} ((:issue-ticket! srv))
        resp (jdk-request :post (str (:url srv) "/auth/pair")
                          {"Content-Type" "application/json"}
                          (json/write-str {:ticket ticket}))]
    (assert (= 200 (:status resp)) (str "Expected 200 pairing, got " resp))
    (get-in resp [:json :token])))

(deftest http-server-security-boundaries-activity-and-tokens
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (http-app dir)
            store ((entrypoint-value :threads/store) app)
            start! (entrypoint-value :http-server/start!)]
        (attach! {:target :server/routes
                  :extends {:server/routes
                            {:conj {:method :get :path "/custom/hi" :scope :public
                                    :handler (fn [_] {:status 200
                                                      :headers {"content-type" "application/json"}
                                                      :body "{\"ok\":true}"})}}}})
        (testing "non-local bind requires token of at least 32 non-whitespace characters"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"at least 32 characters"
                                (start! app {:host "0.0.0.0" :port 0 :allow-non-local? true
                                             :token "short-token" :store store})))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"at least 32 characters"
                                (start! app {:host "0.0.0.0" :port 0 :allow-non-local? true
                                             :token (str "   " (apply str (repeat 31 "a")) "   ")
                                             :store store})))
          (let [tok32 (apply str (repeat 32 "a"))
                srv (start! app {:host "127.0.0.1" :port 0 :allow-non-local? true
                                 :token tok32 :store store})]
            (try
              (is (= tok32 (:token srv)))
              (finally ((:stop! srv))))))
        (testing "whitespace-only local token falls back to random 256-bit token"
          (let [srv (start! app {:token "   \t  " :store store})]
            (try
              (is (not (str/blank? (:token srv))))
              (is (>= (count (:token srv)) 32))
              (is (= 200 (:status (jdk-request :get (str (:url srv) "/v1/threads")
                                               {"Authorization" (str "Bearer " (:token srv))} nil))))
              (finally ((:stop! srv))))))
        (let [srv (start! app {:store store})
              port (:port srv)
              url (:url srv)
              token (:token srv)]
          (try
            (testing "Sec-Fetch-Site enforced on all non-static routes (including custom routes & POST /)"
              (let [r-custom-cross (raw-http port (str "GET /custom/hi HTTP/1.1\r\nHost: 127.0.0.1:" port
                                                       "\r\nSec-Fetch-Site: cross-site\r\nConnection: close\r\n\r\n"))
                    r-custom-same-site (raw-http port (str "GET /custom/hi HTTP/1.1\r\nHost: 127.0.0.1:" port
                                                           "\r\nSec-Fetch-Site: same-site\r\nConnection: close\r\n\r\n"))
                    r-custom-same-origin (raw-http port (str "GET /custom/hi HTTP/1.1\r\nHost: 127.0.0.1:" port
                                                             "\r\nSec-Fetch-Site: same-origin\r\nConnection: close\r\n\r\n"))
                    r-post-root (raw-http port (str "POST / HTTP/1.1\r\nHost: 127.0.0.1:" port
                                                    "\r\nSec-Fetch-Site: cross-site\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"))
                    r-static-nav (raw-http port (str "GET / HTTP/1.1\r\nHost: 127.0.0.1:" port
                                                     "\r\nSec-Fetch-Site: cross-site\r\nConnection: close\r\n\r\n"))]
                (is (= 403 (:status r-custom-cross)))
                (is (= 403 (:status r-custom-same-site)))
                (is (= 200 (:status r-custom-same-origin)))
                (is (= 403 (:status r-post-root)))
                (is (= 200 (:status r-static-nav)))))
            (testing "last-activity-ms updates only after security checks and auth pass"
              (let [t0 ((:last-activity-ms srv))]
                (Thread/sleep 25)
                ;; Rejected 403s must not bump last-activity-ms
                (is (= 403 (:status (raw-http port (str "GET /v1/health HTTP/1.1\r\nHost: evil.example:" port "\r\nConnection: close\r\n\r\n")))))
                (is (= 403 (:status (raw-http port (str "GET /v1/health HTTP/1.1\r\nHost: 127.0.0.1:" port "\r\nOrigin: https://evil.example\r\nConnection: close\r\n\r\n")))))
                (is (= 403 (:status (raw-http port (str "GET /custom/hi HTTP/1.1\r\nHost: 127.0.0.1:" port "\r\nSec-Fetch-Site: cross-site\r\nConnection: close\r\n\r\n")))))
                ;; Rejected 401s and unauthenticated public probes must not bump last-activity-ms
                (is (= 401 (:status (jdk-request :get (str url "/v1/threads") {} nil))))
                (is (= 401 (:status (jdk-request :get (str url "/v1/threads") {"Authorization" "Bearer wrong"} nil))))
                (is (= 200 (:status (jdk-request :get (str url "/v1/health") {} nil))))
                (is (= 401 (:status (jdk-request :post (str url "/auth/pair") {"Content-Type" "application/json"}
                                                 (json/write-str {:ticket "bogus"})))))
                (is (= t0 ((:last-activity-ms srv))) "Rejected/unauthenticated requests must not bump last-activity-ms")
                ;; Authenticated request must bump last-activity-ms
                (Thread/sleep 10)
                (is (= 200 (:status (jdk-request :get (str url "/v1/threads")
                                                 {"Authorization" (str "Bearer " token)} nil))))
                (is (> ((:last-activity-ms srv)) t0) "Authenticated request must bump last-activity-ms")))
            (finally ((:stop! srv)))))))))

(deftest pair-body-bounds-json-errors-and-rate-limiting
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (http-app dir)
            store ((entrypoint-value :threads/store) app)
            srv ((entrypoint-value :http-server/start!) app {:store store})
            port (:port srv)
            url (:url srv)]
        (try
          (testing "POST /auth/pair enforces 16 KiB body bound (Content-Length and chunked)"
            (let [big (apply str (repeat 20000 "x"))
                  r-cl (jdk-request :post (str url "/auth/pair")
                                    {"Content-Type" "application/json"}
                                    (str "{\"ticket\":\"" big "\"}"))
                  chunk-hex (Integer/toHexString (count big))
                  r-chunked (raw-http port (str "POST /auth/pair HTTP/1.1\r\n"
                                                "Host: 127.0.0.1:" port "\r\n"
                                                "Transfer-Encoding: chunked\r\n"
                                                "Connection: close\r\n\r\n"
                                                chunk-hex "\r\n" big "\r\n0\r\n\r\n"))]
              (is (= 413 (:status r-cl)))
              (is (= 413 (:status r-chunked)))))
          (testing "POST /auth/pair treats malformed/non-object/deep JSON as 400 (never 500)"
            (is (= 400 (:status (jdk-request :post (str url "/auth/pair") {"Content-Type" "application/json"} "{bad"))))
            (is (= 400 (:status (jdk-request :post (str url "/auth/pair") {"Content-Type" "application/json"} "[]"))))
            ;; Deeply nested JSON (~7000 deep, fits under 16 KiB) must not 500
            (let [deep (str (apply str (repeat 7000 "[")) (apply str (repeat 7000 "]")))
                  r (jdk-request :post (str url "/auth/pair") {"Content-Type" "application/json"} deep)]
              (is (= 400 (:status r)))))
          (testing "POST /auth/pair handles :json/read throwing ex-info {:reason :bad-request} as 400"
            (let [orig-read (entrypoint-value :json/read)]
              (attach! {:target :json/read
                        :transform (constantly (fn [s]
                                                 (if (str/includes? s "deep-sentinel")
                                                   (throw (ex-info "JSON nesting exceeds maximum depth"
                                                                   {:reason :bad-request}))
                                                   (orig-read s))))})
              (try
                (let [r (jdk-request :post (str url "/auth/pair") {"Content-Type" "application/json"}
                                     "{\"ticket\":\"deep-sentinel\"}")]
                  (is (= 400 (:status r))))
                (finally
                  (attach! {:target :json/read :transform (constantly orig-read)})))))
          (testing "POST /auth/pair rate-limits after 10 failed attempts per window with 429"
            (let [srv2 ((entrypoint-value :http-server/start!) app {:store store})
                  url2 (:url srv2)]
              (try
                (dotimes [_ 10]
                  (is (= 401 (:status (jdk-request :post (str url2 "/auth/pair")
                                                   {"Content-Type" "application/json"}
                                                   (json/write-str {:ticket "invalid"}))))))
                (let [{:keys [ticket]} ((:issue-ticket! srv2))
                      blocked (jdk-request :post (str url2 "/auth/pair")
                                           {"Content-Type" "application/json"}
                                           (json/write-str {:ticket ticket}))]
                  (is (= 429 (:status blocked)))
                  (is (some? (get-in blocked [:headers "retry-after"]))))
                (finally ((:stop! srv2))))))
          (finally ((:stop! srv))))))))

(deftest sse-stream-cap-and-inflight-concurrency-cap
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (http-app dir)
            store ((entrypoint-value :threads/store) app)
            entered (CountDownLatch. 2)
            release (CountDownLatch. 1)
            _ (attach! {:target :server/routes
                        :extends {:server/routes
                                  {:conj {:method :get :path "/v1/test-slow" :scope :public
                                          :handler (fn [_]
                                                     (.countDown entered)
                                                     (.await release 5 TimeUnit/SECONDS)
                                                     {:status 200
                                                      :headers {"content-type" "application/json"}
                                                      :body "{\"slow\":true}"})}}}})
            srv ((entrypoint-value :http-server/start!) app {:store store
                                                             :max-sse-streams 2
                                                             :max-concurrent-requests 2})
            port (:port srv)
            url (:url srv)
            token (:token srv)
            open-sse (fn []
                       (let [sock (Socket. "127.0.0.1" (int port))
                             req (str "GET /v1/events HTTP/1.1\r\n"
                                      "Host: 127.0.0.1:" port "\r\n"
                                      "Authorization: Bearer " token "\r\n\r\n")]
                         (.setSoTimeout sock 5000)
                         (.write (.getOutputStream sock) (.getBytes req StandardCharsets/UTF_8))
                         (.flush (.getOutputStream sock))
                         (let [in (BufferedReader. (InputStreamReader. (.getInputStream sock) StandardCharsets/UTF_8))]
                           (loop [n 0]
                             (let [line (.readLine in)]
                               (when (and line (< n 20) (not= ": connected" line))
                                 (recur (inc n))))))
                         sock))]
        (try
          (testing "SSE streams cap at configured limit (503 over cap) without starving non-SSE concurrency"
            (let [^Socket s1 (open-sse)
                  ^Socket s2 (open-sse)]
              (try
                (is (= 2 ((:active-streams srv))))
                ;; 3rd SSE stream rejected with 503
                (is (= 503 (:status (jdk-request :get (str url "/v1/events")
                                                 {"Authorization" (str "Bearer " token)} nil))))
                ;; Normal non-SSE requests still succeed while 2 SSE streams are open
                (is (= 200 (:status (jdk-request :get (str url "/v1/health") {} nil))))
                (finally
                  (try (.close s1) (catch Exception _))
                  (try (.close s2) (catch Exception _))))))
          (testing "in-flight non-SSE concurrency cap returns 503 when saturated and recovers"
            (let [f1 (future (jdk-request :get (str url "/v1/test-slow") {} nil))
                  f2 (future (jdk-request :get (str url "/v1/test-slow") {} nil))]
              (is (.await entered 5 TimeUnit/SECONDS))
              (try
                (is (= 503 (:status (jdk-request :get (str url "/v1/health") {} nil))))
                (finally
                  (.countDown release)))
              (is (= 200 (:status @f1)))
              (is (= 200 (:status @f2)))
              (is (= 200 (:status (jdk-request :get (str url "/v1/health") {} nil))))))
          (finally ((:stop! srv))))))))

(deftest server-owner-draining-health-and-sigterm
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value] :as app} (http-app dir)
            ownership (entrypoint-value :server/ownership)
            store ((entrypoint-value :threads/store) app)]
        (testing "mark-draining! short-circuits GET /v1/health with 503 and fails probe-health"
          (let [srv ((entrypoint-value :http-server/start!) app {:store store})]
            (try
              (is (= 200 (:status (jdk-request :get (str (:url srv) "/v1/health") {} nil))))
              (is (some? ((:probe-health ownership) (:url srv) 1500)))
              ((:mark-draining! srv))
              (let [r (jdk-request :get (str (:url srv) "/v1/health") {} nil)]
                (is (= 503 (:status r)))
                (is (true? (get-in r [:json :draining]))))
              (is (nil? ((:probe-health ownership) (:url srv) 1500)))
              (finally ((:stop! srv))))))
        (testing "SIGTERM (.destroy) on spawned ephemeral server exits cleanly"
          (let [db-path (str (io/file dir "sigterm.sqlite3"))
                cfg-dir (io/file dir "config")
                cfg-file (io/file cfg-dir "cordis/settings.edn")
                _ (io/make-parents cfg-file)
                _ (spit cfg-file (pr-str {:threads/path db-path}))
                env {"XDG_CONFIG_HOME" (str cfg-dir)}
                conn ((:spawn-ephemeral! ownership) app {:store-path db-path :env env})
                ^Process proc (:process conn)]
            (try
              (is (true? (:spawned? conn)))
              (is (some? ((:probe-health ownership) (:url conn) 2000)))
              (.destroy proc)
              (is (.waitFor proc 5 TimeUnit/SECONDS) "Server must exit cleanly on SIGTERM")
              (finally
                (when (and proc (.isAlive proc))
                  (.destroyForcibly proc))))))))))

(deftest server-owner-drain-ordering-and-probe-cleanup
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value] :as app} (http-app dir)
            ownership (entrypoint-value :server/ownership)]
        (testing "drain/shutdown marks draining BEFORE cancelling runs and stopping HTTP"
          (let [app2 (http-app dir)
                events (atom [])
                draining? (atom false)
                registered (atom nil)]
            ((:attach! app2) {:target :http-server/start!
                              :transform (constantly
                                           (fn [_ _]
                                             {:url "http://127.0.0.1:1"
                                              :token "tok"
                                              :active-streams (constantly 0)
                                              :last-activity-ms (constantly 0)
                                              :mark-draining! (fn []
                                                                (reset! draining? true)
                                                                (swap! events conj :mark-draining))
                                              :stop! (fn [& _]
                                                       (swap! events conj {:op :stop :draining? @draining?})
                                                       true)}))})
            ((:attach! app2) {:target :harness/runs
                              :transform (fn [orig]
                                           (assoc orig
                                                  :owner-id (constantly "owner-drain-test")
                                                  :reconcile! (constantly nil)
                                                  :list-active (constantly [{:run-id "r-1"}])
                                                  :cancel! (fn [_ _ rid]
                                                             (swap! events conj {:op :cancel
                                                                                 :run-id rid
                                                                                 :draining? @draining?}))))})
            (let [fut (future
                        (with-out-str
                          ((:serve-main! ((:entrypoint-value app2) :server/ownership))
                           (assoc app2
                                  :args []
                                  :shutdown/register-stop! (fn [cb] (reset! registered cb))))))]
              (let [deadline (+ (System/currentTimeMillis) 5000)]
                (while (and (nil? @registered) (< (System/currentTimeMillis) deadline))
                  (Thread/sleep 20)))
              (is (fn? @registered))
              (when @registered (@registered))
              (is (string? (deref fut 5000 :timeout))))
            (let [cancel-ev (some #(when (and (map? %) (= :cancel (:op %))) %) @events)
                  stop-ev (some #(when (and (map? %) (= :stop (:op %))) %) @events)]
              (is (true? (:draining? cancel-ev)) "Must mark draining before cancelling runs")
              (is (true? (:draining? stop-ev)) "Must mark draining before stopping HTTP server"))))
        (testing "probe-health closes/reuses its HttpClient without leaking SelectorManager threads"
          (let [store ((entrypoint-value :threads/store) app)
                srv ((entrypoint-value :http-server/start!) app {:store store})
                count-sel #(count (filter (fn [^Thread t] (.contains (.getName t) "SelectorManager"))
                                          (keys (Thread/getAllStackTraces))))]
            (try
              ;; Warm up once, then verify repeated calls do not accumulate SelectorManager threads
              (is (some? ((:probe-health ownership) (:url srv) 1000)))
              (Thread/sleep 100)
              (let [before (count-sel)]
                (dotimes [_ 15]
                  (is (some? ((:probe-health ownership) (:url srv) 1000))))
                (dotimes [_ 5]
                  (is (nil? ((:probe-health ownership) "http://127.0.0.1:1" 200))))
                (Thread/sleep 150)
                (let [after (count-sel)]
                  (is (<= after (+ before 1))
                      (str "Expected probe-health not to leak SelectorManager threads: before=" before " after=" after))))
              (finally ((:stop! srv))))))))))

(deftest round2-pair-overflow-fallback-executor-and-sse-subscribe-order
  (h/with-temp-dir
    (fn [dir]
      (testing "R2-P2: /auth/pair :overflow bucket enforces rate limit and caps bucket size; fallback executor runs >16 concurrent tasks"
        (let [probe-dir (io/file dir "http-probe")
              _ (.mkdirs probe-dir)
              src (slurp (io/file h/plugins "llm/http-server.clj") :encoding "UTF-8")
              patched (str/replace src
                                   ":http-server/start! start-server!}"
                                   ":http-server/start! start-server!
            :http-server/test-internals {:pair-rate-limited-retry-after pair-rate-limited-retry-after
                                         :record-pair-failure! record-pair-failure!
                                         :make-bounded-fallback-executor make-bounded-fallback-executor}}")
              _ (io/make-parents (io/file probe-dir "llm/http-server.clj"))
              _ (spit (io/file probe-dir "llm/http-server.clj") patched)
              app (cordis/application {:plugin-path [probe-dir h/plugins h/base-plugins]})]
          ((:register-entrypoint app) :app/run (constantly 0) {:accepts? ifn?})
          (doseq [id ["settings" "llm/libraries" "llm/common" "llm/provider" "llm/provider/openai"
                      "llm/sqlite" "llm/tools" "llm/events" "llm/threads" "llm/runs"
                      "llm/attachments" "llm/server" "llm/http-server"]]
            ((:register-plugin! app) (str "cordis/plugins/" id)))
          (let [{:keys [pair-rate-limited-retry-after record-pair-failure! make-bounded-fallback-executor]}
                ((:entrypoint-value app) :http-server/test-internals)
                failures (atom {})
                now-ms 1000000
                window-ms 60000
                max-f 10]
            ;; Saturate 1,024 distinct peers with 1 failure each
            (dotimes [i 1024]
              (record-pair-failure! failures (str "10.0." (quot i 256) "." (mod i 256)) now-ms window-ms max-f))
            (is (= 1024 (count @failures)))
            ;; 1,025th peer funnels into :overflow and is rate-limited after max-f attempts
            (dotimes [_ max-f]
              (is (nil? (pair-rate-limited-retry-after failures "192.0.2.1" now-ms max-f window-ms)))
              (record-pair-failure! failures "192.0.2.1" now-ms window-ms max-f))
            (let [retry (pair-rate-limited-retry-after failures "192.0.2.1" now-ms max-f window-ms)
                  retry-other (pair-rate-limited-retry-after failures "192.0.2.2" now-ms max-f window-ms)]
              (is (and (integer? retry) (>= retry 1)) "1025th peer must be rate-limited via :overflow")
              (is (and (integer? retry-other) (>= retry-other 1)) "Additional overflow peer must also be rate-limited"))
            ;; Recording 50 more failures must keep :overflow vector bounded at max-f (10)
            (dotimes [k 50]
              (record-pair-failure! failures "192.0.2.99" (+ now-ms k) window-ms max-f))
            (is (<= (count (:overflow @failures)) max-f)
                "Overflow bucket timestamps must be capped at max-failures")
            ;; Fallback ThreadPoolExecutor scales past 16 threads (192/192 with core timeout)
            (let [^java.util.concurrent.ThreadPoolExecutor pool (make-bounded-fallback-executor)]
              (try
                (is (= 192 (.getCorePoolSize pool)))
                (is (= 192 (.getMaximumPoolSize pool)))
                (is (true? (.allowsCoreThreadTimeOut pool)))
                (let [n 24
                      all-running (CountDownLatch. n)
                      release (CountDownLatch. 1)]
                  (dotimes [_ n]
                    (.submit pool ^Runnable (fn []
                                              (.countDown all-running)
                                              (.await release 5 TimeUnit/SECONDS))))
                  (is (.await all-running 3 TimeUnit/SECONDS)
                      "Fallback executor must run >16 concurrent tasks without starving")
                  (.countDown release))
                (finally (.shutdownNow pool)))))))

      (testing "R2-P3: SSE registers subscribe! BEFORE flushing ': connected'"
        (let [{:keys [attach! entrypoint-value] :as app} (http-app dir)
              store ((entrypoint-value :threads/store) app)
              subscribed? (atom false)]
          (attach! {:target :server/routes
                    :extends {:server/routes
                              {:conj {:method :get :path "/v1/test-sse-order" :scope :public
                                      :handler (fn [_]
                                                 {:status 200
                                                  :headers {"content-type" "text/event-stream; charset=utf-8"}
                                                  :body {:cordis.server/event-stream true
                                                         :subscribe! (fn [_enqueue!]
                                                                       (Thread/sleep 40)
                                                                       (reset! subscribed? true)
                                                                       (constantly nil))
                                                         :reader (fn [_emit!]
                                                                   {:replay! (constantly nil)
                                                                    :dispatch! (constantly nil)})}})}}}})
          (let [srv ((entrypoint-value :http-server/start!) app {:store store})
                port (:port srv)]
            (try
              (with-open [sock (Socket. "127.0.0.1" (int port))]
                (.setSoTimeout sock 5000)
                (let [req (str "GET /v1/test-sse-order HTTP/1.1\r\nHost: 127.0.0.1:" port "\r\n\r\n")
                      _ (.write (.getOutputStream sock) (.getBytes req StandardCharsets/UTF_8))
                      _ (.flush (.getOutputStream sock))
                      in (BufferedReader. (InputStreamReader. (.getInputStream sock) StandardCharsets/UTF_8))]
                  (loop [n 0]
                    (let [line (.readLine in)]
                      (cond
                        (= ": connected" line)
                        (is (true? @subscribed?) "subscribe! must complete BEFORE ': connected' is flushed")
                        (and line (< n 20))
                        (recur (inc n))
                        :else
                        (is false "Did not receive ': connected' frame"))))))
              (finally ((:stop! srv))))))))))

(deftest stage3-desktop-session-web-extensions-draining-and-sse-framing
  (h/with-temp-dir
    (fn [dir]
      (testing "startup freezes :web/extensions into :web/extensions-frozen before :app/run"
        (let [ext-dir (io/file dir "ext-assets")
              _ (.mkdirs ext-dir)
              _ (spit (io/file ext-dir "widget.js") "window.__widgetLoaded = true;")
              _ (spit (io/file ext-dir "widget.css") ".widget { color: green; }")
              _ (spit (io/file ext-dir "secret.txt") "not-whitelisted")
              plugin-dir (io/file dir "plugins")
              _ (.mkdirs plugin-dir)
              _ (spit (io/file plugin-dir "my-ext.clj")
                      (pr-str {:target :web/extensions
                               :extends {:web/extensions
                                         {:assoc-unique [:my-ext {:id "my-ext"
                                                                  :root (.getAbsolutePath ext-dir)
                                                                  :scripts ["widget.js"]
                                                                  :styles ["widget.css"]}]}}}))
              run-saw (atom nil)
              app2 (cordis/application {:plugin-path [plugin-dir h/plugins h/base-plugins]})]
          ((:register-plugin! app2) "cordis/plugins/startup")
          ((:register-entrypoint app2)
           :app/run
           (fn [ctx]
             (let [frozen ((:entrypoint-value ctx) :web/extensions-frozen)
                   mutated? (try
                              ((:attach! ctx) {:target :web/extensions-frozen
                                               :transform (constantly {})})
                              true
                              (catch clojure.lang.ExceptionInfo _ false))]
               (reset! run-saw {:frozen frozen :mutated? mutated?})
               0))
           {:accepts? ifn?})
          ((:register-plugin! app2) "cordis/plugins/my-ext")
          ;; Simulate startup runner
          (let [run-fn ((:entrypoint-value app2) :app/run)]
            (is (= 0 (run-fn (assoc app2 :args [])))))
          (is (= "my-ext" (get-in @run-saw [:frozen :my-ext :id])))
          (is (false? (:mutated? @run-saw)) ":web/extensions-frozen must be unmodifiable during :app/run")))

      (testing "desktop session token, /ext/:id/:file serving, index.html injection, and mark-draining! admissions"
        (let [ext-dir (io/file dir "served-ext")
              outside-dir (io/file dir "outside-ext")
              _ (.mkdirs ext-dir)
              _ (.mkdirs outside-dir)
              _ (spit (io/file ext-dir "mod.js") "console.log('ext-mod');")
              _ (spit (io/file ext-dir "mod.css") ".mod { display: block; }")
              _ (spit (io/file ext-dir "unlisted.js") "alert('nope');")
              _ (spit (io/file outside-dir "leak.js") "secret();")
              _ (when (contains? (.supportedFileAttributeViews (.getFileSystem (.toPath ext-dir))) "posix")
                  (Files/createSymbolicLink (.toPath (io/file ext-dir "link.js"))
                                            (.toPath (io/file outside-dir "leak.js"))
                                            (make-array FileAttribute 0)))
              {:keys [entrypoint-value register-entrypoint] :as app} (http-app dir)
              _ (register-entrypoint :web/extensions-frozen
                                     {:demo {:id "demo"
                                             :root (.getAbsolutePath ext-dir)
                                             :scripts ["mod.js" "link.js"]
                                             :styles ["mod.css"]}}
                                     {:unmodifiable true :accepts? map?})
              store ((entrypoint-value :threads/store) app)
              srv ((entrypoint-value :http-server/start!) app {:store store})
              url (:url srv)
              admin-tok (:token srv)
              admin-auth {"Authorization" (str "Bearer " admin-tok) "Content-Type" "application/json"}]
          (try
            (testing "GET / injects extension assets and removes legacy /case-workspace.js"
              (let [home (jdk-request :get (str url "/") {} nil)
                    js-r (jdk-request :get (str url "/ext/demo/mod.js") {} nil)
                    css-r (jdk-request :get (str url "/ext/demo/mod.css") {} nil)]
                (is (= 200 (:status home)))
                (is (str/includes? (:body home) "<link rel=\"stylesheet\" href=\"/ext/demo/mod.css\">"))
                (is (str/includes? (:body home) "<script defer src=\"/ext/demo/mod.js\"></script>"))
                (is (= 404 (:status (jdk-request :get (str url "/case-workspace.js") {} nil))))
                (is (= 200 (:status js-r)))
                (is (str/includes? (get-in js-r [:headers "content-type"]) "javascript"))
                (is (= "console.log('ext-mod');" (:body js-r)))
                (is (= 200 (:status css-r)))
                (is (str/includes? (get-in css-r [:headers "content-type"]) "text/css"))
                (is (= 404 (:status (jdk-request :get (str url "/ext/demo/unlisted.js") {} nil))))
                (is (= 404 (:status (jdk-request :get (str url "/ext/demo/..%2Foutside-ext%2Fleak.js") {} nil))))
                (when (contains? (.supportedFileAttributeViews (.getFileSystem (.toPath ext-dir))) "posix")
                  (is (= 404 (:status (jdk-request :get (str url "/ext/demo/link.js") {} nil)))
                      "Symlinked extension asset must be rejected via NOFOLLOW_LINKS"))))

            (testing "POST /auth/desktop-session mints non-expiring :client token with desktop:<uuid> principal"
              (is (= 401 (:status (jdk-request :post (str url "/auth/desktop-session") {} "{}"))))
              (let [dt-resp (jdk-request :post (str url "/auth/desktop-session") admin-auth "{}")
                    dt-tok (get-in dt-resp [:json :token])
                    dt-auth {"Authorization" (str "Bearer " dt-tok) "Content-Type" "application/json"}]
                (is (= 201 (:status dt-resp)))
                (is (string? dt-tok))
                (is (= "client" (get-in dt-resp [:json :scope])))
                (is (str/starts-with? (str (get-in dt-resp [:json :principal])) "desktop:"))
                (is (nil? (get-in dt-resp [:json :expires-at-ms])))
                ;; Desktop client token cannot mint another desktop session or reload plugins
                (is (= 403 (:status (jdk-request :post (str url "/auth/desktop-session") dt-auth "{}"))))
                (is (= 403 (:status (jdk-request :post (str url "/v1/plugins/reload") dt-auth "{}"))))
                ;; Desktop client token can access /v1/threads and upload workspace files
                (is (= 200 (:status (jdk-request :get (str url "/v1/threads") dt-auth nil))))
                (let [uploaded (jdk-request :post (str url "/v1/workspace/files")
                                            {"Authorization" (str "Bearer " dt-tok)
                                             "X-Filename" "desk.txt"
                                             "Content-Type" "text/plain"}
                                            "hello desktop")]
                  (is (= 201 (:status uploaded))))))

            (testing "mark-draining! blocks new mutating admissions with 503 while permitting run cancel"
              ((:mark-draining! srv))
              (is (= 503 (:status (jdk-request :post (str url "/v1/threads") admin-auth (json/write-str {:title "Blocked"})))))
              (is (= 503 (:status (jdk-request :post (str url "/auth/pair") {"Content-Type" "application/json"} (json/write-str {:ticket "any"})))))
              ;; Cancel remains permitted during drain
              (is (= 404 (:status (jdk-request :post (str url "/v1/runs/no-such-run/cancel") admin-auth "{}")))))
            (finally ((:stop! srv))))))

      (testing "server-owner registers graceful stop callback with :shutdown/register-stop! when provided"
        (let [app (http-app dir)
              registered (atom nil)]
          (let [fut (future
                      (with-out-str
                        ((:serve-main! ((:entrypoint-value app) :server/ownership))
                         (assoc app
                                :args []
                                :shutdown/register-stop! (fn [cb] (reset! registered cb))))))]
            (let [deadline (+ (System/currentTimeMillis) 5000)]
              (while (and (nil? @registered) (< (System/currentTimeMillis) deadline))
                (Thread/sleep 20)))
            (is (fn? @registered) "serve! must register stop callback with :shutdown/register-stop!")
            (when @registered (@registered))
            (is (string? (deref fut 5000 :timeout)) "serve! must exit cleanly when shutdown callback runs"))))

      (testing "server-bootstrap supports generic --manifest <path>"
        (let [manifest (io/file dir "custom-manifest.txt")
              seen (atom nil)]
          (spit manifest "# Comment line\n\nsettings\nllm/common\n")
          (let [app (cordis/application {:plugin-path h/plugin-path})]
            ((:register-entrypoint app) :app/run (constantly 0))
            ((:register-plugin! app) "cordis/plugins/llm/server-bootstrap")
            (((:entrypoint-value app) :app/run)
             (assoc app
                    :args ["--manifest" (.getAbsolutePath manifest) "--port" "0"]
                    :register-plugin! (constantly nil)
                    :entrypoint-value (constantly (fn [ctx] (reset! seen (:args ctx)) 0))))
            (is (= ["cordis/plugins/settings" "cordis/plugins/llm/common"
                    "cordis/plugins/llm/http-server" "cordis/plugins/llm/server-owner"
                    "--" "--port" "0"]
                   @seen)))))

      (testing "SSE formats keyword event types (:bus-closed) and stream.evicted cleanly"
        (let [{:keys [attach! entrypoint-value] :as app} (http-app dir)
              store ((entrypoint-value :threads/store) app)]
          (attach! {:target :server/routes
                    :extends {:server/routes
                              {:conj {:method :get :path "/v1/test-sse-evict" :scope :public
                                      :handler (fn [_]
                                                 {:status 200
                                                  :headers {"content-type" "text/event-stream; charset=utf-8"}
                                                  :body {:cordis.server/event-stream true
                                                         :subscribe! (fn [_] (constantly nil))
                                                         :reader (fn [emit!]
                                                                   {:replay! (fn []
                                                                               (emit! {:seq nil :scope "stream"
                                                                                       :type "stream.evicted"
                                                                                       :payload {:reason "cursor-pruned" :cursor 99}}))
                                                                    :dispatch! (constantly nil)})}})}}}})
          (attach! {:target :server/routes
                    :extends {:server/routes
                              {:conj {:method :get :path "/v1/test-sse-bus-closed" :scope :public
                                      :handler (fn [_]
                                                 {:status 200
                                                  :headers {"content-type" "text/event-stream; charset=utf-8"}
                                                  :body {:cordis.server/event-stream true
                                                         :subscribe! (fn [_] (constantly nil))
                                                         :reader (fn [emit!]
                                                                   {:replay! (fn []
                                                                               (emit! {:type :bus-closed :payload {:reason "shutdown"}}))
                                                                    :dispatch! (constantly nil)})}})}}}})
          (let [srv ((entrypoint-value :http-server/start!) app {:store store})
                url (:url srv)]
            (try
              (let [r1 (jdk-request :get (str url "/v1/test-sse-evict") {} nil)
                    r2 (jdk-request :get (str url "/v1/test-sse-bus-closed") {} nil)]
                (is (= 200 (:status r1)))
                (is (str/includes? (:body r1) "event: stream.evicted\n"))
                (is (str/includes? (:body r1) "\"cursor\":99"))
                (is (= 200 (:status r2)))
                (is (str/includes? (:body r2) "event: bus-closed\n"))
                (is (not (str/includes? (:body r2) "event: :bus-closed"))))
              (finally ((:stop! srv))))))))))

(deftest phase2-video-upload-header-precedence-and-sse-cross-principal-isolation
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value] :as app} (http-app dir)
            store ((entrypoint-value :threads/store) app)
            start! (entrypoint-value :http-server/start!)
            events (entrypoint-value :harness/events)
            srv (start! app {:host "127.0.0.1"
                             :port 0
                             :store store
                             :max-upload-bytes 128
                             :max-video-upload-bytes 4096
                             :sse-max-events 4
                             :heartbeat-ms 250})]
        (try
          (let [client (HttpClient/newHttpClient)
                port (:port srv)
                tok (:token srv)
                url (:url srv)]
            (testing "video-upload-request? prioritizes X-Workspace-Path over X-Filename"
              (let [payload (byte-array 512)
                    req1 (-> (HttpRequest/newBuilder (URI/create (str url "/v1/workspace/files")))
                             (.header "Authorization" (str "Bearer " tok))
                             (.header "X-Workspace-Path" "clips/cam1.mp4")
                             (.header "X-Filename" "raw-upload")
                             (.POST (HttpRequest$BodyPublishers/ofByteArray payload))
                             (.build))
                    resp1 (.send client req1 (HttpResponse$BodyHandlers/ofString))]
                (is (= 201 (.statusCode resp1))
                    "Video upload with .mp4 in X-Workspace-Path and non-video X-Filename must use video cap"))
              ;; Non-video path with .mp4 in X-Filename still rejected at 128B cap (or attachments cap)
              (let [payload (byte-array 512)
                    req2 (-> (HttpRequest/newBuilder (URI/create (str url "/v1/workspace/files")))
                             (.header "Authorization" (str "Bearer " tok))
                             (.header "X-Workspace-Path" "clips/not-video.bin")
                             (.header "X-Filename" "decoy.mp4")
                             (.POST (HttpRequest$BodyPublishers/ofByteArray payload))
                             (.build))
                    resp2 (.send client req2 (HttpResponse$BodyHandlers/ofString))]
                (is (= 413 (.statusCode resp2))
                    "Non-video X-Workspace-Path must NOT inherit 4 GiB video cap from X-Filename")))

            (testing "SSE cross-principal search burst does not evict victim subscriber queue"
              (let [ticket-a (:ticket ((:issue-ticket! srv)))
                    pair-req (-> (HttpRequest/newBuilder (URI/create (str url "/auth/pair")))
                                 (.header "Content-Type" "application/json")
                                 (.POST (HttpRequest$BodyPublishers/ofString (json/write-str {:ticket ticket-a})))
                                 (.build))
                    pair-resp (.send client pair-req (HttpResponse$BodyHandlers/ofString))
                    sess-a (json/read-str (.body pair-resp) :key-fn keyword)
                    tok-a (:token sess-a)
                    connected (CountDownLatch. 1)
                    got-own (CountDownLatch. 1)
                    lines (atom [])
                    sock (Socket. "127.0.0.1" (int port))]
                (try
                  (.setSoTimeout sock 4000)
                  (let [out (.getOutputStream sock)
                        in (BufferedReader. (InputStreamReader. (.getInputStream sock) StandardCharsets/UTF_8))
                        raw (str "GET /v1/events?after=0 HTTP/1.1\r\n"
                                 "Host: 127.0.0.1:" port "\r\n"
                                 "Authorization: Bearer " tok-a "\r\n\r\n")
                        reader-fut (future
                                     (try
                                       (loop []
                                         (when-let [line (.readLine in)]
                                           (swap! lines conj line)
                                           (when (= ": connected" line) (.countDown connected))
                                           (when (str/includes? line "marker-for-a") (.countDown got-own))
                                           (when-not (str/includes? line "marker-for-a")
                                             (recur))))
                                       (catch Exception _)))]
                    (.write out (.getBytes raw StandardCharsets/UTF_8))
                    (.flush out)
                    (is (.await connected 2 TimeUnit/SECONDS))
                    ;; Flood 20 search events belonging to principal B (5x sse-max-events=4!)
                    (dotimes [i 20]
                      ((:publish! events) app store
                       {:durable? false :scope "search" :type "search.progress"
                        :payload {:principal "browser:other-principal" :seq i :blob (apply str (repeat 200 "X"))}}))
                    ;; Publish a normal event that client A should still receive without eviction
                    ((:publish! events) app store
                     {:durable? false :scope "thread" :type "thread.ping"
                      :payload {:msg "marker-for-a"}})
                    (is (.await got-own 3 TimeUnit/SECONDS)
                        "Client A must still receive its own event without being evicted by principal B's search burst")
                    (let [joined (str/join "\n" @lines)]
                      (is (not (str/includes? joined "stream.evicted")))
                      (is (not (str/includes? joined "other-principal"))))
                    @reader-fut)
                  (finally
                    (try (.close sock) (catch Exception _)))))))
          (finally ((:stop! srv)))))))

  (testing "server-owner CLI rejects missing --host/--allowed-host and non-numeric --port"
    (h/with-temp-dir
      (fn [dir]
        (let [{:keys [entrypoint-value] :as app} (http-app dir)
              serve-main! (:serve-main! (entrypoint-value :server/ownership))]
          (doseq [bad-args [["--host"]
                            ["--host" "   "]
                            ["--allowed-host"]
                            ["--port" "abc"]
                            ["--port" "-1"]
                            ["--port" "70000"]]]
            (let [reason (try (serve-main! (assoc app :args bad-args))
                              :ok
                              (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))]
              (is (= :bad-request reason) (str "Expected :bad-request for args " (pr-str bad-args))))))))))

(deftest http-range-without-freshness-callback-and-dynamic-upload-cap
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [attach! entrypoint-value] :as app} (http-app dir)
            store ((entrypoint-value :threads/store) app)
            sample (io/file dir "slice.bin")
            _ (spit sample "0123456789" :encoding "UTF-8")
            _ (attach! {:target :settings/get
                        :transform (fn [orig]
                                     (fn [ctx]
                                       (assoc (orig ctx) :attachments/max-bytes 16)))})
            _ (attach! {:target :server/routes
                        :extends
                        {:server/routes
                         {:conj
                          [{:method :get
                            :path "/v1/test-range-no-cb"
                            :scope :public
                            :handler (fn [_]
                                       {:status 206
                                        :headers {"content-type" "application/octet-stream"
                                                  "content-range" "bytes 2-5/10"}
                                        :body {:cordis.server/file-range {:file sample :start 2 :end 5 :size 10}}})}
                           {:method :get
                            :path "/v1/test-range-bad-size"
                            :scope :public
                            :handler (fn [_]
                                       {:status 206
                                        :headers {"content-type" "application/octet-stream"
                                                  "content-range" "bytes 2-5/5"}
                                        :body {:cordis.server/file-range {:file sample :start 2 :end 5 :size 5}}})}
                           {:method :get
                            :path "/v1/test-range-reversed"
                            :scope :public
                            :handler (fn [_]
                                       {:status 206
                                        :headers {"content-type" "application/octet-stream"}
                                        :body {:cordis.server/file-range {:file sample :start 5 :end 4 :size 10}}})}]}}})
            web-dir (io/file dir "web")
            _ (.mkdirs web-dir)
            asset-file (io/file web-dir "app.js")
            _ (spit asset-file (apply str (repeat 200 "console.log('v1');\n")) :encoding "UTF-8")
            _ (spit (io/file web-dir "index.html")
                    (str "<!doctype html><html><head><title>Test</title></head><body>"
                         (apply str (repeat 200 "<p>Cordis static HTML gzip parity test.</p>"))
                         "</body></html>")
                    :encoding "UTF-8")
            srv ((entrypoint-value :http-server/start!) app {:store store :web-root web-dir})]
        (try
          (let [range-resp (jdk-request :get (str (:url srv) "/v1/test-range-no-cb") {} nil)
                bad-size-resp (jdk-request :get (str (:url srv) "/v1/test-range-bad-size") {} nil)
                rev-resp (jdk-request :get (str (:url srv) "/v1/test-range-reversed") {} nil)]
            (is (= 206 (:status range-resp)))
            (is (= "2345" (:body range-resp))
                "Range response without :stream-current? must stream exact requested range")
            (is (= 500 (:status bad-size-resp))
                "Mismatched :size without :stream-current? must fail instead of advertising wrong Content-Range total")
            (is (= 500 (:status rev-resp))
                "Reversed byte range (end < start) must be rejected"))
          (let [gz1 (jdk-request :get (str (:url srv) "/app/app.js") {"Accept-Encoding" "gzip"} nil)
                etag1 (get-in gz1 [:headers "etag"])
                not-mod (jdk-request :get (str (:url srv) "/app/app.js")
                                     {"Accept-Encoding" "gzip" "If-None-Match" etag1} nil)
                id-with-gz-etag (jdk-request :get (str (:url srv) "/app/app.js")
                                             {"Accept-Encoding" "gzip;q=0" "If-None-Match" etag1} nil)
                gz-head (jdk-request :head (str (:url srv) "/app/app.js") {"Accept-Encoding" "gzip"} nil)]
            (is (= 200 (:status gz1)))
            (is (= "Accept-Encoding" (get-in gz1 [:headers "vary"])))
            (is (str/ends-with? (str etag1) "-gz\""))
            (is (= 304 (:status not-mod)))
            (is (= etag1 (get-in not-mod [:headers "etag"])))
            (is (= "Accept-Encoding" (get-in not-mod [:headers "vary"]))
                "Gzip 304 must include Vary: Accept-Encoding and matching gzip ETag")
            (is (= 200 (:status id-with-gz-etag))
                "Identity GET (gzip;q=0) carrying only gzip ETag must return 200 identity, not cross-representation 304")
            (is (not (str/ends-with? (str (get-in id-with-gz-etag [:headers "etag"])) "-gz\"")))
            (is (= 200 (:status gz-head)))
            (is (= "gzip" (get-in gz-head [:headers "content-encoding"])))
            (is (= etag1 (get-in gz-head [:headers "etag"]))
                "Gzip HEAD must select the same gzip representation and ETag as GET"))
          (let [html-get (jdk-request :get (str (:url srv) "/") {"Accept-Encoding" "gzip"} nil)
                html-head (jdk-request :head (str (:url srv) "/") {"Accept-Encoding" "gzip"} nil)]
            (is (= 200 (:status html-get)))
            (is (= 200 (:status html-head)))
            (is (= "gzip" (get-in html-get [:headers "content-encoding"])))
            (is (= "gzip" (get-in html-head [:headers "content-encoding"]))
                "Non-cacheable HTML HEAD must select gzip consistently with GET")
            (is (= "Accept-Encoding" (get-in html-head [:headers "vary"])))
            (is (= (get-in html-get [:headers "content-length"])
                   (get-in html-head [:headers "content-length"]))
                "Non-cacheable HTML HEAD Content-Length must match gzipped GET length"))
          (let [auth {"Authorization" (str "Bearer " (:token srv))
                      "Content-Type" "text/plain"}
                ok-resp (jdk-request :post (str (:url srv) "/v1/workspace/files?filename=ok.txt") auth "1234567890")
                big-resp (jdk-request :post (str (:url srv) "/v1/workspace/files?filename=big.txt") auth "01234567890123456789")]
            (is (= 201 (:status ok-resp)))
            (is (= 413 (:status big-resp))
                "HTTP server must enforce :attachments/max-bytes from settings when no startup override is set"))
          (finally ((:stop! srv))))))))

(deftest presentation-css-representation-specific-etag-and-head
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [register-entrypoint entrypoint-value] :as app} (http-app dir)
            store ((entrypoint-value :threads/store) app)
            big-css (apply str (repeat 80 ".cordis-test-theme { color: #112233; background: #fafafa; }\n"))
            _ (register-entrypoint :desktop/presentation {:css big-css})
            srv ((entrypoint-value :http-server/start!) app {:store store})]
        (try
          (let [gz-get (jdk-request :get (str (:url srv) "/v1/presentation.css") {"Accept-Encoding" "gzip"} nil)
                gz-etag (get-in gz-get [:headers "etag"])
                gz-304 (jdk-request :get (str (:url srv) "/v1/presentation.css")
                                    {"Accept-Encoding" "gzip" "If-None-Match" gz-etag} nil)
                id-with-gz-etag (jdk-request :get (str (:url srv) "/v1/presentation.css")
                                             {"Accept-Encoding" "gzip;q=0" "If-None-Match" gz-etag} nil)
                id-etag (get-in id-with-gz-etag [:headers "etag"])
                id-304 (jdk-request :get (str (:url srv) "/v1/presentation.css")
                                    {"Accept-Encoding" "gzip;q=0" "If-None-Match" id-etag} nil)
                gz-head (jdk-request :head (str (:url srv) "/v1/presentation.css") {"Accept-Encoding" "gzip"} nil)]
            (is (= 200 (:status gz-get)))
            (is (= "gzip" (get-in gz-get [:headers "content-encoding"])))
            (is (= "Accept-Encoding" (get-in gz-get [:headers "vary"])))
            (is (str/ends-with? (str gz-etag) "-gz\""))
            (is (= 304 (:status gz-304)))
            (is (= gz-etag (get-in gz-304 [:headers "etag"])))
            (is (= "Accept-Encoding" (get-in gz-304 [:headers "vary"])))
            (is (= 200 (:status id-with-gz-etag))
                "Identity presentation.css request with gzip ETag must return 200, not cross-representation 304")
            (is (not (str/ends-with? (str id-etag) "-gz\"")))
            (is (= 304 (:status id-304)))
            (is (= 200 (:status gz-head)))
            (is (= "gzip" (get-in gz-head [:headers "content-encoding"])))
            (is (= gz-etag (get-in gz-head [:headers "etag"])))
            (is (= (get-in gz-get [:headers "content-length"])
                   (get-in gz-head [:headers "content-length"]))))
          (finally ((:stop! srv))))))))
