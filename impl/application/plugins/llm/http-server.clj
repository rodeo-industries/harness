;; Concrete authenticated loopback HTTP/1.1 + SSE server over JDK jdk.httpserver.
;; Enforces strict localhost-only network security by default:
;;   - literal 127.0.0.1 bind (refuses non-local without explicit opt-in + auth)
;;   - per-request loopback peer check
;;   - exact Host header check (DNS-rebinding defense)
;;   - strict Origin & Sec-Fetch-Site rejection (no permissive CORS)
;;   - constant-time 256-bit Bearer authentication passed in immutable Ring request map
;;   - single-use #ticket -> POST /auth/pair -> in-memory Bearer token for browser clients
;;   - Virtual Threads executor, byte-bounded SSE subscriber queues, chunked upload caps
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.fs :as fs])
(import '[com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
        '[java.io ByteArrayOutputStream File InputStream OutputStream FilterInputStream IOException]
        '[java.net InetAddress InetSocketAddress URI]
        '[java.nio ByteBuffer]
        '[java.nio.charset StandardCharsets]
        '[java.nio.channels Channels FileChannel SeekableByteChannel]
        '[java.nio.file Files LinkOption OpenOption Path SecureDirectoryStream StandardOpenOption]
        '[java.nio.file.attribute BasicFileAttributes]
        '[java.security MessageDigest SecureRandom]
        '[java.time Instant]
        '[java.util Base64 UUID]
        '[java.util.concurrent Executors ExecutorService LinkedBlockingQueue Semaphore ThreadFactory ThreadPoolExecutor TimeUnit]
        '[java.util.concurrent.atomic AtomicBoolean AtomicLong AtomicReference]
        '[java.util.zip GZIPOutputStream])

(def ^:private lookup (cordis/current-lookup))
(defn- write-json [v] ((lookup :json/write) v))
(defn- optional-entrypoint [ctx k] ((lookup :llm/optional-entrypoint) ctx k))

(def ^:private plugin-dir (.getParentFile (io/file *file*)))
(def ^:private default-web-root
  (let [source (io/file plugin-dir "native/web")]
    (.getCanonicalFile (if (.isDirectory source) source (io/file plugin-dir "../../web")))))
(def ^:private ^"[Ljava.nio.file.LinkOption;" no-links (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
(def ^:private ^"[Ljava.nio.file.LinkOption;" follow-links-arr (make-array LinkOption 0))
(def ^:private ascii-ext-token? #"^[A-Za-z0-9._-]+$")
(def ^:private ^SecureRandom secure-random (SecureRandom.))
(def ^:private default-max-upload-bytes (* 100 1024 1024))
(def ^:private default-max-video-upload-bytes (* 4 1024 1024 1024))
(def ^:private default-sse-max-events 256)
(def ^:private default-sse-max-bytes (* 1024 1024))
(def ^:private default-max-sse-streams 64)
(def ^:private default-max-concurrent-requests 128)
(def ^:private default-pair-max-failures 10)
(def ^:private default-pair-window-ms 60000)
(def ^:private min-non-local-token-length 32)

(defn- configure-httpserver-defaults!
  "Set conservative JDK HttpServer timeout and connection-cap system properties when unset.
  JDK sun.net.httpserver.ServerConfig reads these once at class initialization, so they take
  effect when configured before the first HttpServer/create call in the JVM.
  sun.net.httpserver.maxRspTime is intentionally left unset because ServerImpl applies it to
  the full duration of chunked responses, which would tear down long-lived SSE event streams."
  []
  (doseq [[k v] [["sun.net.httpserver.maxReqTime" "300"]
                 ["sun.net.httpserver.idleInterval" "30"]
                 ["sun.net.httpserver.nodelay" "true"]
                 ["jdk.httpserver.maxConnections" "256"]]]
    (when (nil? (System/getProperty k))
      (System/setProperty k v))))

(configure-httpserver-defaults!)

(defn- upload-request-filename [context headers qs]
  (let [opt (lookup :llm/optional-entrypoint)
        helpers (try (opt context :server/helpers) (catch Exception _ nil))
        parsed-qs (when-let [parse-qs (:parse-query-string helpers)]
                    (try (parse-qs qs) (catch Exception _ nil)))]
    (or (not-empty (get headers "x-workspace-path"))
        (not-empty (get parsed-qs "path"))
        (not-empty (get headers "x-filename"))
        (not-empty (get parsed-qs "filename")))))

(defn- effective-upload-cap
  [context method path headers qs upload-cap video-upload-cap explicit-upload-cap? explicit-video-cap?]
  (if (and (= :post method) (= "/v1/workspace/files" path))
    (let [filename (upload-request-filename context headers qs)
          ctype (get headers "content-type")
          att (try ((lookup :llm/optional-entrypoint) context :harness/attachments) (catch Exception _ nil))
          video? (boolean (when-let [vfn (:video-attachment? att)]
                            (try (vfn filename ctype) (catch Exception _ false))))]
      (cond
        (and video? (or explicit-video-cap? explicit-upload-cap?)) video-upload-cap
        (and (not video?) explicit-upload-cap?) upload-cap
        :else
        (or (when-let [max-fn (:max-upload-bytes att)]
              (try (long (max-fn context filename ctype)) (catch Exception _ nil)))
            (if video? video-upload-cap upload-cap))))
    upload-cap))

(defn- random-token []
  (let [bs (byte-array 32)]
    (.nextBytes secure-random bs)
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs)))

(defn- constant-time-equals? [^String a ^String b]
  (boolean
    (and (string? a) (string? b)
         (MessageDigest/isEqual (.getBytes a StandardCharsets/UTF_8)
                                (.getBytes b StandardCharsets/UTF_8)))))

(defn- make-bounded-fallback-executor []
  (let [counter (AtomicLong. 0)
        factory (reify ThreadFactory
                  (newThread [_ r]
                    (doto (Thread. r (str "cordis-http-" (.incrementAndGet counter)))
                      (.setDaemon true))))
        pool (ThreadPoolExecutor. 192 192 60 TimeUnit/SECONDS
                                  (LinkedBlockingQueue.)
                                  factory)]
    (.allowCoreThreadTimeOut pool true)
    pool))

(defn- make-executor []
  (try
    ;; Use Virtual Threads on Java 21+ via reflection so code compiles cleanly on older JDKs too.
    (let [m (.getMethod Executors "newVirtualThreadPerTaskExecutor" (make-array Class 0))]
      (.invoke m nil (object-array 0)))
    (catch Throwable _
      (make-bounded-fallback-executor))))

(defn- bounded-input-stream [^InputStream in ^long max-bytes]
  (let [read-count (AtomicLong. 0)
        account! (fn [^long delta]
                   (when (pos? delta)
                     (when (> (.addAndGet read-count delta) max-bytes)
                       (throw (ex-info (str "Request body exceeds " max-bytes " bytes")
                                       {:reason :payload-too-large :max-bytes max-bytes})))))]
    (proxy [FilterInputStream] [in]
      (read
        ([]
         (let [b (.read in)]
           (when (not= -1 b) (account! 1))
           b))
        ([^bytes buf]
         (let [n (.read in buf 0 (alength buf))]
           (account! n)
           n))
        ([^bytes buf off len]
         (let [n (.read in buf (int off) (int len))]
           (account! n)
           n))))))

;; ---- Unmodifiable Security Policy ----

(defn- parse-host-header [host]
  (when (and (string? host) (not (str/blank? host)) (not (re-find #"[\s/\\]" host)))
    (str/lower-case (str/trim host))))

(defn- loopback-bind-host? [host]
  (contains? #{"127.0.0.1" "localhost" "::1" "[::1]"} (str/lower-case (or host ""))))

(defn- allowed-hosts-for [bind-authority port allow-non-local? extra-hosts]
  (let [hosts (set (map #(str % ":" port) ["127.0.0.1" "localhost" "[::1]"]))
        hosts (if allow-non-local? (into hosts (map str/lower-case (cons bind-authority extra-hosts))) hosts)]
    (if (= port 80)
      (into hosts (keep #(when (str/ends-with? % ":80") (subs % 0 (- (count %) 3)))) hosts)
      hosts)))

(defn- allowed-origins-for [hosts]
  (into #{} (map #(str "http://" %)) hosts))

(defn- static-route? [method path]
  (and (contains? #{:get :head} method)
       (or (= "/" path)
           (= "/index.html" path)
           (= "/favicon.ico" path)
           (str/starts-with? path "/app/")
           (str/starts-with? path "/ext/")
           (str/starts-with? path "/v1/presentation/assets/")
           (str/starts-with? path "/vendor/")
           (= "/browser-client.js" path)
           (= "/chat.js" path)
           (= "/chat.css" path)
           (= "/video-viewer.html" path)
           (= "/video-viewer.js" path)
           (= "/video-viewer.css" path))))

(defn- check-network-security!
  "Enforce strict localhost peer, exact Host, strict Origin, and Sec-Fetch-Site checks.
  Returns nil when allowed, or {:status 403 :message ...} when rejected."
  [{:keys [allow-non-local? allowed-hosts allowed-origins]} ^HttpExchange exchange path headers]
  (let [remote-addr (.getAddress (.getRemoteAddress exchange))
        method (some-> (.getRequestMethod exchange) str/lower-case keyword)
        host (parse-host-header (get headers "host"))
        origin (some-> (get headers "origin") str/trim not-empty)
        sec-fetch-site (some-> (get headers "sec-fetch-site") str/trim str/lower-case not-empty)]
    (cond
      (and (not allow-non-local?) (not (.isLoopbackAddress remote-addr)))
      {:status 403 :message "Non-loopback peer connections are forbidden"}

      (or (nil? host) (not (contains? allowed-hosts host)))
      {:status 403 :message "Rejected untrusted Host header"}

      (and origin (not (contains? allowed-origins (str/lower-case origin))))
      {:status 403 :message "Cross-origin requests are forbidden"}

      (and sec-fetch-site
           (not (static-route? method path))
           (not (contains? #{"same-origin" "none"} sec-fetch-site)))
      {:status 403 :message "Cross-site fetch requests are forbidden"}

      :else nil)))

(defn- extract-bearer [headers]
  (when-let [auth (get headers "authorization")]
    (let [trimmed (str/trim auth)]
      (when (and (> (count trimmed) 7)
                 (= "bearer " (str/lower-case (subs trimmed 0 7))))
        (str/trim (subs trimmed 7))))))

(defn- token-live? [{:keys [expires-at-ms]} now-ms]
  (or (nil? expires-at-ms) (> (long expires-at-ms) now-ms)))

(defn- token-digest ^String [^String tok]
  (fs/sha256-hex tok))

(defn- authenticate-request
  "Authenticate Bearer token via constant-time master check or O(1) SHA-256 digest lookup
  against active sessions; returns immutable :auth map."
  [{:keys [master-token session-tokens]} headers]
  (if-let [^String candidate (extract-bearer headers)]
    (cond
      (constant-time-equals? candidate master-token)
      {:scope :admin :principal "master"}

      :else
      (let [now-ms (System/currentTimeMillis)
            digest (token-digest candidate)
            {:keys [scope principal expires-at-ms] :as entry} (get @session-tokens digest)]
        (if (and entry
                 (constant-time-equals? digest (:digest entry))
                 (token-live? entry now-ms))
          (cond-> {:scope scope :principal principal}
            expires-at-ms (assoc :expires-at-ms expires-at-ms))
          {:scope :public :principal nil :invalid-token? true})))
    {:scope :public :principal nil}))

;; ---- Browser static asset serving & strict CSP ----

;; `frame-ancestors 'self'` blocks all cross-origin clickjacking while still
;; allowing same-origin subframes (including `blob:` PDF previews, which inherit
;; the creator document's CSP in WebKit/CSP3, and `/video-viewer.html`).
(def ^:private browser-csp
  (str "default-src 'none'; "
       "script-src 'self'; "
       "worker-src 'self'; "
       "style-src 'self' data:; "
       "img-src 'self' data: blob:; "
       "media-src 'self' blob:; "
       "font-src 'self' data:; "
       "connect-src 'self'; frame-src blob: 'self'; object-src 'none'; "
       "base-uri 'none'; "
       "form-action 'none'; "
       "frame-ancestors 'self'"))

(def ^:private static-mime
  {"html" "text/html; charset=utf-8"
   "js" "text/javascript; charset=utf-8"
   "mjs" "text/javascript; charset=utf-8"
   "css" "text/css; charset=utf-8"
   "svg" "image/svg+xml"
   "png" "image/png"
   "jpg" "image/jpeg"
   "jpeg" "image/jpeg"
   "gif" "image/gif"
   "webp" "image/webp"
   "ico" "image/x-icon"
   "woff2" "font/woff2"
   "woff" "font/woff"
   "ttf" "font/ttf"
   "wasm" "application/wasm"
   "map" "application/json; charset=utf-8"
   "txt" "text/plain; charset=utf-8"
   "json" "application/json; charset=utf-8"})

(def ^:private allowed-ext-asset-types
  #{"js" "css" "woff2" "woff" "ttf" "jpg" "jpeg" "png" "gif" "svg" "webp" "ico"})

(defn- file-ext [s]
  (some-> (re-find #"\.([^.]+)$" (str s)) second str/lower-case))

(defn- valid-ext-token? [s]
  (and (string? s)
       (not= s ".")
       (not= s "..")
       (not (str/starts-with? s "."))
       (boolean (re-matches ascii-ext-token? s))))

(defn- valid-ext-relpath? [s]
  (when (and (string? s)
             (not (str/blank? s))
             (not (str/includes? s "\\"))
             (not (str/includes? s "%"))
             (not (str/includes? s "\u0000")))
    (let [parts (str/split s #"/" -1)]
      (and (<= 1 (count parts) 4)
           (every? valid-ext-token? parts)))))

(defn- sha256-hex ^String [^bytes bs num-bytes]
  (let [full (fs/sha256-hex bs)]
    (subs full 0 (min (* 2 (int num-bytes)) (.length full)))))

(defn- presentation-css-hash [css]
  ((:presentation-css-hash (lookup :server/helpers)) css))

(defn- etag-matches? [header-val rep-etag]
  ((:etag-matches? (lookup :server/helpers)) header-val rep-etag))

(defn- accepts-gzip? [headers]
  ((:accepts-gzip? (lookup :server/helpers)) headers))

(defn- compressible-content-type? [ctype]
  (when (string? ctype)
    (let [lower (str/lower-case ctype)]
      (or (str/starts-with? lower "text/")
          (str/starts-with? lower "application/json")
          (str/starts-with? lower "image/svg+xml")
          (str/starts-with? lower "application/wasm")))))

(defn- gzip-bytes ^bytes [^bytes bs]
  (let [baos (ByteArrayOutputStream.)]
    (with-open [gz (GZIPOutputStream. baos)]
      (.write gz bs))
    (.toByteArray baos)))

(defn- maybe-gzip-response [method req-headers resp]
  (let [body (:body resp)
        headers (:headers resp)]
    (if (and (= 200 (:status resp))
             (not= :head method)
             (or (bytes? body) (string? body))
             (accepts-gzip? req-headers)
             (not (get headers "content-encoding"))
             (compressible-content-type? (get headers "content-type")))
      (let [^bytes raw (if (bytes? body)
                         body
                         (.getBytes ^String body StandardCharsets/UTF_8))]
        (if (< (alength raw) 1024)
          resp
          (let [gz (gzip-bytes raw)
                etag (get headers "etag")
                new-headers (cond-> (assoc headers
                                           "content-encoding" "gzip"
                                           "vary" "Accept-Encoding")
                              true (dissoc "content-length")
                              etag (assoc "etag" (str/replace etag #"\"$" "-gz\"")))]
            (assoc resp :headers new-headers :body gz))))
      resp)))

(defn- compile-web-extensions [context]
  (let [raw (or (optional-entrypoint context :web/extensions-frozen)
                (:web/extensions-frozen context)
                (optional-entrypoint context :web/extensions)
                {})
        ordered (when (map? raw)
                  (sort-by (fn [[k v]] [(or (:order v) 0) (str k)]) raw))]
    (reduce
      (fn [acc [_ {:keys [id root scripts styles assets]}]]
        (if (and (valid-ext-token? id)
                 (string? root) (not (str/blank? root)) (not (str/includes? root "\u0000"))
                 (not (contains? (:by-id acc) id)))
          (let [root-file (io/file root)]
            (if (.isDirectory root-file)
              (let [^Path root-p (.toRealPath (.toPath root-file) (make-array LinkOption 0))
                    clean-styles (vec (filter #(and (valid-ext-relpath? %) (= "css" (file-ext %))) (or styles [])))
                    clean-scripts (vec (filter #(and (valid-ext-relpath? %) (= "js" (file-ext %))) (or scripts [])))
                    clean-assets (vec (filter #(and (valid-ext-relpath? %)
                                                    (contains? allowed-ext-asset-types (file-ext %)))
                                              (or assets [])))
                    entry {:id id
                           :root-path root-p
                           :styles clean-styles
                           :scripts clean-scripts
                           :assets clean-assets
                           :allowed-files (into #{} (concat clean-styles clean-scripts clean-assets))}]
                (-> acc
                    (assoc-in [:by-id id] entry)
                    (update :ordered conj entry)))
              acc))
          acc))
      {:by-id {} :ordered []}
      ordered)))

(defn- inject-web-extensions [^String html {:keys [ordered]} presentation-css-url]
  (let [style-tags (for [{:keys [id styles]} ordered
                         f styles]
                     (str "  <link rel=\"stylesheet\" href=\"/ext/" id "/" f "\">"))
        pres-tag (when-not (str/blank? presentation-css-url)
                   [(str "  <link id=\"presentation-style\" rel=\"stylesheet\" href=\"" presentation-css-url "\">")])
        script-tags (for [{:keys [id scripts]} ordered
                          f scripts]
                      (str "  <script defer src=\"/ext/" id "/" f "\"></script>"))
        tags (str/join "\n" (concat style-tags pres-tag script-tags))]
    (if (str/blank? tags)
      html
      (if (re-find #"(?i)</head>" html)
        (str/replace-first html #"(?i)</head>" (str tags "\n</head>"))
        (str html "\n" tags)))))

(defn- static-headers [ctype]
  {"content-type" ctype
   "content-security-policy" browser-csp
   "permissions-policy" "microphone=(self), camera=(), geolocation=()"
   "cache-control" "no-store"
   "x-content-type-options" "nosniff"
   "x-frame-options" "DENY"
   "referrer-policy" "same-origin"})

(defn- static-response
  "Unified representation-aware static response builder owning ETag, Vary, gzip, HEAD, and 304
  consistently across both cacheable assets and non-cacheable HTML."
  [req-headers method base-headers ^bytes raw {:keys [cacheable? etag gz]}]
  (let [compressible? (and (>= (alength raw) 1024)
                           (compressible-content-type? (get base-headers "content-type")))
        use-gz? (and compressible? (accepts-gzip? req-headers))
        rep-etag (when cacheable?
                   (let [raw-etag (or etag (str "\"" (sha256-hex raw 16) "\""))]
                     (if use-gz? (str/replace raw-etag #"\"$" "-gz\"") raw-etag)))]
    (if (and cacheable? (etag-matches? (get req-headers "if-none-match") rep-etag))
      {:status 304
       :headers (cond-> {"cache-control" "no-cache" "etag" rep-etag}
                  compressible? (assoc "vary" "Accept-Encoding"))
       :body nil}
      (let [^bytes payload (if use-gz? (or gz (gzip-bytes raw)) raw)
            headers (cond-> base-headers
                      cacheable? (assoc "cache-control" "no-cache" "etag" rep-etag)
                      compressible? (assoc "vary" "Accept-Encoding")
                      use-gz? (assoc "content-encoding" "gzip")
                      (= :head method) (assoc "content-length" (str (alength payload))))]
        {:status 200
         :headers headers
         :body (when-not (= :head method) payload)}))))

(declare open-file-channel)

(defn- asset-not-found [method message]
  {:status 404
   :headers {"content-type" "application/json; charset=utf-8"
             "cache-control" "no-store"}
   :body (when-not (= :head method)
           (write-json {:error {:message message :reason "not-found"}}))})

(def ^:private max-static-cache-entries 256)
(def ^:private max-static-cache-bytes (* 16 1024 1024))
(def ^:private max-static-cache-entry-bytes (* 2 1024 1024))

(defn- static-file-stamp [^Path target]
  (let [unix? (contains? (.supportedFileAttributeViews (.getFileSystem target)) "unix")]
    (try
      (let [attrs (Files/readAttributes target
                    (if unix?
                      "unix:isRegularFile,dev,ino,size,lastModifiedTime,ctime"
                      "basic:isRegularFile,fileKey,size,lastModifiedTime,creationTime")
                    no-links)]
        (when (get attrs "isRegularFile")
          {:unix? unix? :attrs attrs :size (long (get attrs "size"))}))
      (catch IOException _ nil))))

(defn- static-entry-bytes ^long [{^bytes raw :raw ^bytes gz :gz}]
  (+ (long (alength raw)) (if gz (long (alength gz)) 0)))

(defn- cached-static-entry [static-cache ^Path target ^Path root-p ctype]
  (when-let [{:keys [unix? attrs]} (static-file-stamp target)]
    (let [cache-key (.toString target)
          cached (when (and static-cache unix?) (get-in @static-cache [:entries cache-key]))]
      (if (and cached (= attrs (:stamp cached)))
        cached
        (when-let [^bytes bs (try
                               (with-open [^SeekableByteChannel channel (open-file-channel (.toFile target) root-p)
                                           in (Channels/newInputStream channel)]
                                 (.readAllBytes in))
                               (catch IOException _ nil))]
          (let [compressible? (and (>= (alength bs) 1024)
                                   (compressible-content-type? ctype))
                ^bytes gz (when (and static-cache unix? compressible?
                                     (<= (alength bs) max-static-cache-entry-bytes))
                            (gzip-bytes bs))
                entry (cond-> {:stamp attrs
                               :raw bs
                               :etag (str "\"" (sha256-hex bs 16) "\"")}
                        gz (assoc :gz gz))
                entry-sz (static-entry-bytes entry)]
            (when (and static-cache unix? (<= entry-sz max-static-cache-entry-bytes))
              (swap! static-cache
                     (fn [{:keys [entries bytes] :or {entries {} bytes 0}}]
                       (let [prev-sz (if-let [old (get entries cache-key)] (static-entry-bytes old) 0)
                             next-bytes (+ (- (long bytes) prev-sz) entry-sz)
                             reset? (or (> next-bytes max-static-cache-bytes)
                                        (and (>= (count entries) max-static-cache-entries)
                                             (not (contains? entries cache-key))))]
                         (if reset?
                           {:entries {cache-key entry} :bytes entry-sz}
                           {:entries (assoc entries cache-key entry) :bytes next-bytes})))))
            entry))))))

(defn- serve-rooted-asset [^Path root-p allowed-files rel-path req-headers method not-found static-cache]
  (if-not (and root-p (contains? allowed-files rel-path))
    not-found
    (let [^Path target (.normalize (.resolve root-p ^String rel-path))]
      (if (and (.startsWith target root-p)
               (Files/isRegularFile target no-links)
               (.startsWith (.toRealPath target follow-links-arr) root-p))
        (let [ext (file-ext rel-path)
              ctype (get static-mime ext "application/octet-stream")]
          (if-let [entry (cached-static-entry static-cache target root-p ctype)]
            (static-response req-headers method (static-headers ctype) (:raw entry)
                             {:cacheable? true :etag (:etag entry) :gz (:gz entry)})
            not-found))
        not-found))))

(defn- serve-extension-asset [ext-manifest raw-path req-headers method static-cache]
  (let [not-found (asset-not-found method "Extension asset not found")]
    (if (or (not (str/starts-with? raw-path "/ext/"))
            (str/includes? raw-path "%")
            (str/includes? raw-path "\\")
            (str/includes? raw-path "\u0000"))
      not-found
      (let [parts (str/split (subs raw-path 5) #"/" -1)]
        (if-not (and (<= 2 (count parts) 5)
                     (valid-ext-token? (first parts))
                     (every? valid-ext-token? (rest parts)))
          not-found
          (let [ext-id (first parts)
                rel-path (str/join "/" (rest parts))
                {:keys [root-path allowed-files]} (get-in ext-manifest [:by-id ext-id])]
            (serve-rooted-asset root-path allowed-files rel-path req-headers method not-found static-cache)))))))

(defn- serve-presentation-asset [context raw-path req-headers method static-cache pres-cache]
  (let [prefix "/v1/presentation/assets/"
        not-found (asset-not-found method "Presentation asset not found")]
    (if (or (not (str/starts-with? raw-path prefix))
            (str/includes? raw-path "%")
            (str/includes? raw-path "\\")
            (str/includes? raw-path "\u0000"))
      not-found
      (let [rel-path (subs raw-path (count prefix))
            pres (optional-entrypoint context :desktop/presentation)
            root (:asset-root pres)
            assets (:assets pres)]
        (if-not (and (valid-ext-relpath? rel-path)
                     (string? root) (not (str/blank? root)) (not (str/includes? root "\u0000"))
                     (sequential? assets))
          not-found
          (let [root-file (io/file root)]
            (if-not (.isDirectory root-file)
              not-found
              ;; Always resolve real root path so symlink target updates are never pinned.
              (let [^Path root-p (.toRealPath (.toPath root-file) follow-links-arr)
                    cached (when pres-cache @pres-cache)
                    allowed-files (if (and cached (= assets (:assets cached)))
                                    (:allowed-files cached)
                                    (let [allowed (into #{}
                                                        (filter #(and (valid-ext-relpath? %)
                                                                      (contains? allowed-ext-asset-types (file-ext %))))
                                                        assets)]
                                      (when pres-cache
                                        (reset! pres-cache {:assets assets :allowed-files allowed}))
                                      allowed))]
                (serve-rooted-asset root-p allowed-files rel-path req-headers method not-found static-cache)))))))))

(defn- resolve-static-file [^File web-root rel-path]
  (let [clean (if (or (= "" rel-path) (= "/" rel-path)) "index.html"
                  (str/replace rel-path #"^/+" ""))]
    (when (and (not (str/blank? clean))
               (not (str/includes? clean ".."))
               (not (str/includes? clean "\\"))
               (not (str/includes? clean "%"))
               (not (str/includes? clean "\u0000")))
      (let [^Path root-p (.toPath (.getCanonicalFile web-root))
            ^Path target (.normalize (.resolve root-p clean))]
        (when (and (.startsWith target root-p)
                   (Files/isRegularFile target no-links)
                   (.startsWith (.toRealPath target follow-links-arr) root-p))
          (.toFile target))))))

(defn- serve-static [web-root rel-path ext-manifest context req-headers method static-cache]
  (if-let [^File f (resolve-static-file web-root rel-path)]
    (let [name (.getName f)
          ext (file-ext name)
          html? (= "html" ext)
          viewer? (= name "video-viewer.html")
          ctype (get static-mime ext "application/octet-stream")
          ^Path root (.toPath (.getCanonicalFile ^File web-root))
          headers (if viewer?
                    (assoc (static-headers ctype)
                           "x-frame-options" "SAMEORIGIN"
                           "referrer-policy" "no-referrer")
                    (static-headers ctype))]
      (if html?
        (let [pres-css-url (when-not viewer?
                             (let [pres (when-let [pres-fn (optional-entrypoint context :llm/public-presentation)]
                                          (try (pres-fn context) (catch Exception _ nil)))]
                               (str "/v1/presentation.css?v=" (presentation-css-hash (:css pres)))))
              ^bytes body (with-open [^SeekableByteChannel channel (open-file-channel (.getAbsoluteFile f) root)
                                      in (Channels/newInputStream channel)]
                            (let [html (cond-> (slurp in :encoding "UTF-8")
                                         (not viewer?) (inject-web-extensions ext-manifest pres-css-url))]
                              (.getBytes ^String html StandardCharsets/UTF_8)))]
          (static-response req-headers method headers body {:cacheable? false}))
        (if-let [entry (cached-static-entry static-cache (.toPath (.getAbsoluteFile f)) root ctype)]
          (static-response req-headers method headers (:raw entry)
                           {:cacheable? true :etag (:etag entry) :gz (:gz entry)})
          (asset-not-found method "Asset not found"))))
    (if (= "/favicon.ico" rel-path)
      {:status 204
       :headers {"cache-control" "no-cache"}
       :body nil}
      {:status 404
       :headers {"content-type" "application/json; charset=utf-8"
                 "cache-control" "no-store"}
       :body (when-not (= :head method)
               (write-json {:error {:message "Asset not found" :reason "not-found"}}))})))

;; ---- SSE Streaming with byte-bounded non-blocking subscriber queue ----

(defn- sse-event-name [type]
  (let [s (cond
            (string? type) type
            (keyword? type) (if-let [ns-s (namespace type)]
                              (str ns-s "/" (name type))
                              (name type))
            :else nil)]
    (if (and s (not (str/blank? s)) (not (re-find #"[\r\n\x00]" s)))
      s
      "message")))

(defn- format-sse-event [{:keys [seq type] :as ev}]
  (let [ev-name (sse-event-name type)
        json-str (if (= "stream.evicted" ev-name)
                   (write-json (if (map? (:payload ev)) (:payload ev) (dissoc ev :type)))
                   (write-json ev))]
    (str (when seq (str "id: " seq "\n"))
         "event: " ev-name "\n"
         "data: " json-str "\n\n")))

(defn- encode-sse-frame ^bytes [^AtomicReference frame-cache ev]
  (if-let [cached (when frame-cache (.get frame-cache))]
    (if (identical? ev (first cached))
      (second cached)
      (let [^bytes bs (.getBytes ^String (format-sse-event ev) StandardCharsets/UTF_8)]
        (.set frame-cache [ev bs])
        bs))
    (let [^bytes bs (.getBytes ^String (format-sse-event ev) StandardCharsets/UTF_8)]
      (when frame-cache (.set frame-cache [ev bs]))
      bs)))

(defn- write-sse-response! [^HttpExchange exchange headers stream-body {:keys [heartbeat-ms max-events max-bytes expires-at-ms frame-cache]}]
  (let [resp-headers (.getResponseHeaders exchange)
        hb-ms (long (or heartbeat-ms 15000))
        cap-events (int (or max-events default-sse-max-events))
        cap-bytes (long (or max-bytes default-sse-max-bytes))
        queue (LinkedBlockingQueue. cap-events)
        queued-bytes (AtomicLong. 0)
        evicted? (AtomicBoolean. false)
        terminal-close? (AtomicBoolean. false)
        closed? (AtomicBoolean. false)]
    (doseq [[k v] headers] (.set resp-headers ^String k ^String v))
    (.set resp-headers "X-Content-Type-Options" "nosniff")
    (.set resp-headers "X-Frame-Options" "DENY")
    (.set resp-headers "Referrer-Policy" "same-origin")
    (.sendResponseHeaders exchange 200 0)
    (with-open [^OutputStream out (.getResponseBody exchange)]
      (let [wait-ms (fn [] (if expires-at-ms (min hb-ms (- expires-at-ms (System/currentTimeMillis))) hb-ms))
            current-ev (volatile! nil)
            current-bytes (volatile! nil)
            write-event! (fn [ev]
                           (when-not (pos? (wait-ms)) (throw (IOException. "Browser session expired")))
                           (let [ev-name (sse-event-name (:type ev))
                                 ^bytes bs (if (identical? ev @current-ev)
                                             @current-bytes
                                             (.getBytes ^String (format-sse-event ev) StandardCharsets/UTF_8))]
                             (.write out bs)
                             (.flush out)
                             (when (or (= "stream.evicted" ev-name) (= "bus-closed" ev-name))
                               (.set terminal-close? true))))
            {:keys [replay! dispatch!]} (if-let [reader (:reader stream-body)] (reader write-event!)
                                             {:replay! (constantly nil) :dispatch! write-event!})
            enqueue! (fn [ev]
                       (when-not (or (.get closed?) (.get evicted?) (.get terminal-close?))
                         (let [^bytes bs (encode-sse-frame frame-cache ev)
                               size (alength bs)]
                           (when (or (> (.addAndGet queued-bytes size) cap-bytes)
                                     (not (.offer queue [ev bs])))
                             (.set evicted? true)
                             (.clear queue)
                             (.offer queue :evicted)))))
            unsub! ((or (:subscribe! stream-body) (:open! stream-body)) enqueue!)]
        (try
          ;; Flush initial comment frame after subscription is registered so clients
          ;; unblocking on `: connected` never miss subsequent live events.
          (.write out (.getBytes ": connected\n\n" StandardCharsets/UTF_8))
          (.flush out)
          ;; Historical rows stream directly from this writer. Only live notifications
          ;; occupy the bounded queue while the reader catches up.
          (replay!)
          (loop []
            (cond
              (.get terminal-close?) nil
              (not (pos? (wait-ms))) nil
              (.get evicted?)
              (try
                (.write out (.getBytes "event: stream.evicted\ndata: {\"reason\":\"slow-consumer\"}\n\n"
                                       StandardCharsets/UTF_8))
                (.flush out)
                (catch IOException _))

              :else
              (let [item (.poll queue (wait-ms) TimeUnit/MILLISECONDS)]
                (cond
                  (vector? item) (let [[ev ^bytes bs] item]
                                   (.addAndGet queued-bytes (- (long (alength bs))))
                                   (vreset! current-ev ev)
                                   (vreset! current-bytes bs)
                                   (try
                                     (dispatch! ev)
                                     (finally
                                       (vreset! current-ev nil)
                                       (vreset! current-bytes nil))))
                  (nil? item) (do (replay!) ; durable commits from other server processes
                                  (when-not (.get terminal-close?)
                                    (.write out (.getBytes ": ping\n\n" StandardCharsets/UTF_8))
                                    (.flush out))))
                (recur))))
          (catch IOException _)
          (catch InterruptedException _)
          (finally
            (.set closed? true)
            (try (unsub!) (catch Exception _))))))))

;; ---- Exchange -> Ring adapter ----

(defn- exchange-headers [^HttpExchange exchange]
  (into {}
        (map (fn [[k vs]]
               [(str/lower-case k) (str/join ", " vs)]))
        (.getRequestHeaders exchange)))

(def ^:private read-options #{StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS})

(defn- open-relative-channel [^SecureDirectoryStream dir parts]
  (let [[^Path part & more] parts]
    (if more
      (with-open [child (.newDirectoryStream dir part no-links)]
        (open-relative-channel child more))
      (.newByteChannel dir part read-options (make-array java.nio.file.attribute.FileAttribute 0)))))

(defn- open-file-channel [^File file ^Path root]
  (let [path (.normalize (.toAbsolutePath (.toPath file)))]
    (if-not root
      (Files/newByteChannel path read-options (make-array java.nio.file.attribute.FileAttribute 0))
      (let [root (.normalize (.toAbsolutePath root))]
        (when-not (and (.startsWith path root) (Files/isDirectory root no-links))
          (throw (IOException. "Invalid attachment directory")))
        (with-open [dir (Files/newDirectoryStream root)]
          (if (instance? SecureDirectoryStream dir)
            (open-relative-channel dir (seq (.relativize root path)))
            ;; Windows does not implement SecureDirectoryStream. Reject redirected
            ;; ancestors and open the leaf with NOFOLLOW_LINKS on the native handle.
            (let [real-root (.toRealPath root (make-array LinkOption 0))
                  expected (.resolve real-root (.relativize root path))]
              (when-not (= expected (.toRealPath path (make-array LinkOption 0)))
                (throw (IOException. "Invalid attachment path")))
              (Files/newByteChannel path read-options (make-array java.nio.file.attribute.FileAttribute 0)))))))))

(defn- write-file! [^HttpExchange exchange status file root start length expected-size stream-current? range?]
  (with-open [^SeekableByteChannel channel (try (open-file-channel file root)
                                               (catch IOException e
                                                 (if stream-current?
                                                   (throw (ex-info "Attachment unavailable" {:reason :not-found} e))
                                                   (throw e))))]
    (let [actual-size (.size channel)]
      (when (and (or range? stream-current?) (some? expected-size) (not= (long expected-size) actual-size))
        (if stream-current?
          (throw (ex-info "Attachment changed during open" {:reason :not-found}))
          (throw (IOException. "Declared file size does not match open file"))))
      (when (and stream-current? (not (stream-current?)))
        (throw (ex-info "Attachment changed during open" {:reason :not-found})))
      (let [start (long (or start 0))
            send-len (long (if range? length actual-size))]
        (when (or (neg? start)
                  (if range? (not (pos? send-len)) (neg? send-len))
                  (> (+ start send-len) actual-size))
          (if stream-current?
            (throw (ex-info "Attachment changed during open" {:reason :not-found}))
            (throw (IOException. "Requested range exceeds file size"))))
        (.set (.getResponseHeaders exchange) "Content-Length" (str send-len))
        (.position channel start)
        (.sendResponseHeaders exchange (int status) (if (zero? send-len) -1 send-len))
        (when (pos? send-len)
          (with-open [^OutputStream out (.getResponseBody exchange)]
            (let [buf (ByteBuffer/allocate 65536)]
              (loop [left send-len]
                (when (pos? left)
                  (.clear buf)
                  (.limit buf (int (min left (.capacity buf))))
                  (let [n (.read channel buf)]
                    (when (neg? n) (throw (IOException. "Attachment ended during transfer")))
                    (.write out (.array buf) 0 n)
                    (recur (- left n))))))))))))

(defn- json-resp
  ([status data] (json-resp status {} data))
  ([status extra-headers data]
   {:status status
    :headers (merge {"content-type" "application/json; charset=utf-8"
                     "cache-control" "no-store"}
                    extra-headers)
    :body (write-json data)}))

(defn- try-acquire-slot! [^AtomicLong counter ^long limit]
  (loop []
    (let [cur (.get counter)]
      (cond
        (>= cur limit) false
        (.compareAndSet counter cur (inc cur)) true
        :else (recur)))))

(defn- write-ring-response! [^HttpExchange exchange {:keys [status headers body stream-root stream-current?]} sse-opts]
  (let [resp-headers (.getResponseHeaders exchange)]
    (if (and (map? body) (:cordis.server/event-stream body))
      (let [^AtomicLong active (:streams sse-opts)
            max-streams (long (or (:max-streams sse-opts) default-max-sse-streams))]
        (if (try-acquire-slot! active max-streams)
          (do
            (when-let [on-start (:on-sse-start sse-opts)] (on-start))
            (try (write-sse-response! exchange headers body sse-opts)
                 (finally
                   (.decrementAndGet active)
                   (when-let [on-close (:on-sse-close sse-opts)] (on-close)))))
          (write-ring-response! exchange
                                (json-resp 503 {:error {:message "Too many concurrent event streams"
                                                        :reason "unavailable"}})
                                sse-opts)))
      (do
        (doseq [[k v] headers]
          (when (and k v) (.set resp-headers ^String k ^String (str v))))
        (.set resp-headers "X-Content-Type-Options" "nosniff")
        (.set resp-headers "X-Frame-Options" (get headers "x-frame-options" "DENY"))
        (.set resp-headers "Referrer-Policy" (get headers "referrer-policy" "same-origin"))
        (cond
          (nil? body)
          (.sendResponseHeaders exchange (int status) -1)

          (string? body)
          (let [bs (.getBytes ^String body StandardCharsets/UTF_8)]
            (.sendResponseHeaders exchange (int status) (alength bs))
            (with-open [out (.getResponseBody exchange)]
              (.write out bs)))

          (bytes? body)
          (do
            (.sendResponseHeaders exchange (int status) (alength ^bytes body))
            (with-open [out (.getResponseBody exchange)]
              (.write out ^bytes body)))

          (and (map? body) (:cordis.server/file-range body))
          (let [{:keys [file start end size]} (:cordis.server/file-range body)]
            (when-not (and (integer? start) (integer? end) (>= (long start) 0) (>= (long end) (long start)))
              (throw (IOException. "Invalid byte range")))
            (write-file! exchange status file stream-root start (inc (- (long end) (long start))) size stream-current? true))

          (instance? File body)
          (let [declared (some-> (get headers "content-length") parse-long)]
            (write-file! exchange status body stream-root 0 declared declared stream-current? false))

          (instance? InputStream body)
          (do
            (.sendResponseHeaders exchange (int status) 0)
            (with-open [^InputStream in body
                        out (.getResponseBody exchange)]
              (io/copy in out)))

          :else
          (let [bs (.getBytes ^String (str body) StandardCharsets/UTF_8)]
            (.sendResponseHeaders exchange (int status) (alength bs))
            (with-open [out (.getResponseBody exchange)]
              (.write out bs))))))))

;; ---- Pairing & lease endpoints handled by HTTP layer ----

(defn- without-expired [entries now-ms]
  (into {} (filter (fn [[_ entry]] (token-live? entry now-ms))) entries))

(defn- issue-desktop-session! [server-state]
  (let [tok (random-token)
        digest (token-digest tok)
        principal (str "desktop:" (UUID/randomUUID))
        session {:digest digest :scope :client :principal principal :expires-at-ms nil}]
    (swap! (:session-tokens server-state) #(assoc (without-expired % (System/currentTimeMillis)) digest session))
    {:token tok
     :scope "client"
     :principal principal
     :expires-at nil}))

(defn- issue-ticket! [server-state {:keys [scope ttl-seconds] :or {scope :client ttl-seconds 60}}]
  (let [ticket (random-token)
        digest (token-digest ticket)
        expires-ms (+ (System/currentTimeMillis) (* 1000 (long ttl-seconds)))]
    (swap! (:tickets server-state) #(assoc (without-expired % (System/currentTimeMillis))
                                           digest {:digest digest :scope scope :expires-at-ms expires-ms}))
    {:ticket ticket
     :scope (name scope)
     :expires-at (str (Instant/ofEpochMilli expires-ms))}))

(defn- redeem-ticket! [{:keys [tickets session-tokens session-ttl-ms]} ticket]
  (when (and (string? ticket) (not (str/blank? ticket)))
    (let [digest (token-digest ticket)
          now-ms (System/currentTimeMillis)
          ;; Read the winning removal's previous value. A retried CAS cannot redeem it twice.
          [prior _] (swap-vals! tickets dissoc digest)
          {:keys [scope expires-at-ms] :as entry} (get prior digest)]
      (when (and entry (constant-time-equals? digest (:digest entry)) scope (> expires-at-ms now-ms))
        (let [tok (random-token)
              tok-digest (token-digest tok)
              ttl-ms (or session-ttl-ms (* 12 60 60 1000))
              expires-ms (+ now-ms ttl-ms)
              session {:digest tok-digest :scope scope :principal (str "browser:" (UUID/randomUUID)) :expires-at-ms expires-ms}]
          (swap! session-tokens #(assoc (without-expired % now-ms) tok-digest session))
          {:token tok
           :scope (name scope)
           :expires-at (str (Instant/ofEpochMilli expires-ms))})))))

(defn- touch-activity! [server-state]
  (.set ^AtomicLong (:last-activity-ms server-state) (System/currentTimeMillis)))

(defn- peer-key [^HttpExchange exchange]
  (or (some-> (.getRemoteAddress exchange) .getAddress .getHostAddress) "unknown"))

(defn- pair-rate-limited-retry-after
  "Return Retry-After seconds (>= 1) if peer reached max failed pairing attempts in window, else nil."
  [failures-atom peer now-ms max-failures window-ms]
  (let [m @failures-atom
        cutoff (- now-ms (long window-ms))
        bucket (if (contains? m peer)
                 (get m peer)
                 (when (>= (count m) 1024)
                   (:overflow m)))
        recent (filterv #(> % cutoff) bucket)]
    (when (>= (count recent) (long max-failures))
      (let [oldest (first recent)
            wait-ms (max 1000 (- (+ (long oldest) (long window-ms)) now-ms))]
        (long (Math/ceil (/ (double wait-ms) 1000.0)))))))

(defn- record-pair-failure!
  ([failures-atom peer now-ms window-ms]
   (record-pair-failure! failures-atom peer now-ms window-ms default-pair-max-failures))
  ([failures-atom peer now-ms window-ms max-failures]
   (let [cutoff (- now-ms (long window-ms))
         cap (max 1 (long max-failures))]
     (swap! failures-atom
            (fn [m]
              (let [pruned (if (>= (count m) 1024)
                             (into {} (keep (fn [[k ts]]
                                              (let [kept (filterv #(> % cutoff) ts)]
                                                (when (seq kept) [k kept]))))
                                   m)
                             m)
                    k (if (and (>= (count pruned) 1024) (not (contains? pruned peer)))
                        :overflow
                        peer)
                    kept (filterv #(> % cutoff) (get pruned k))
                    updated (conj kept now-ms)
                    bounded (if (> (count updated) cap)
                              (subvec updated (- (count updated) cap))
                              updated)]
                (assoc pruned k bounded)))))))

;; ---- Server lifecycle ----

(defn- start-server!
  "Start a concrete loopback HTTP/1.1 + SSE server backed by :server/handler.
  Options:
    :host (default \"127.0.0.1\")
    :port (default 0 for ephemeral port)
    :allow-non-local? (default false; requires explicit :token of at least 32 characters)
    :allowed-hosts (optional extra allowed Host headers when :allow-non-local? true)
    :token (optional master Bearer token; auto-generated 256-bit token if omitted/blank)
    :store (optional pre-opened SQLite store)
    :web-root (optional directory for browser client assets)
    :max-upload-bytes (default 50 MiB)
    :heartbeat-ms (default 15000)
    :session-ttl-ms (default 12 hours for paired browsers)
    :sse-max-events (default 256)
    :sse-max-bytes (default 1 MiB)
    :max-sse-streams (default 64)
    :max-concurrent-requests (default 128)
    :pair-max-failures (default 10 per window)
    :pair-window-ms (default 60000)
    :hot-reload? (optional boolean; defaults to CORDIS_HOT_RELOAD=1)"
  [context {:keys [host port allow-non-local? allowed-hosts token store web-root
                   media-grants max-upload-bytes max-video-upload-bytes heartbeat-ms
                   sse-max-events sse-max-bytes session-ttl-ms
                   max-sse-streams max-concurrent-requests
                   pair-max-failures pair-window-ms hot-reload?]
            :or {host "127.0.0.1" port 0 allow-non-local? false}}]
  (when (and (not allow-non-local?) (not (loopback-bind-host? host)))
    (throw (ex-info (str "Refusing to bind non-localhost address " host
                         " without explicit :allow-non-local? opt-in")
                    {:reason :forbidden :host host})))
  (when (and (some? token) (not (string? token)))
    (throw (ex-info "Authentication token must be a string" {:reason :bad-request})))
  (let [trimmed-token (not-empty (some-> token str/trim))]
    (when (and allow-non-local?
               (or (nil? trimmed-token) (< (count trimmed-token) min-non-local-token-length)))
      (throw (ex-info (str "Non-local binding requires an explicit authentication token of at least "
                           min-non-local-token-length " characters")
                      {:reason :forbidden})))
    (configure-httpserver-defaults!)
    (let [master-token (or trimmed-token (random-token))
          bind-addr (InetSocketAddress. (InetAddress/getByName host) (int port))
          ^HttpServer http (HttpServer/create bind-addr 128)
          executor-ref (volatile! nil)
          watcher-ref (volatile! nil)]
      (try
        (let [actual-port (.getPort (.getAddress http))
              bind-uri (URI. "http" nil host actual-port nil nil nil)
              url (str bind-uri)
              hosts (allowed-hosts-for (.getRawAuthority bind-uri) actual-port allow-non-local? allowed-hosts)
              origins (allowed-origins-for hosts)
              sec-cfg {:allow-non-local? (boolean allow-non-local?)
                       :allowed-hosts hosts
                       :allowed-origins origins}
              web-dir (io/file (or web-root (not-empty (System/getenv "CORDIS_WEB_ROOT")) default-web-root))
              ext-manifest (compile-web-extensions context)
              explicit-upload-cap? (some? max-upload-bytes)
              explicit-video-cap? (some? max-video-upload-bytes)
              upload-cap (long (or max-upload-bytes default-max-upload-bytes))
              video-upload-cap (long (or max-video-upload-bytes max-upload-bytes default-max-video-upload-bytes))
              grants (or media-grants (atom {}))
              static-cache (atom {:entries {} :bytes 0})
              pres-cache (atom nil)
              pair-limit (long (or pair-max-failures default-pair-max-failures))
              pair-window (long (or pair-window-ms default-pair-window-ms))
              sse-opts {:streams (AtomicLong. 0)
                        :frame-cache (AtomicReference. nil)
                        :max-streams (long (or max-sse-streams default-max-sse-streams))
                        :heartbeat-ms (or heartbeat-ms 15000)
                        :max-events (or sse-max-events default-sse-max-events)
                        :max-bytes (or sse-max-bytes default-sse-max-bytes)}
              server-state {:master-token master-token
                            :session-ttl-ms (or session-ttl-ms (* 12 60 60 1000))
                            :tickets (atom {})
                            :session-tokens (atom {})
                            :pair-failures (atom {})
                            :draining? (AtomicBoolean. false)
                            :inflight-sem (Semaphore. (int (or max-concurrent-requests default-max-concurrent-requests)))
                            :last-activity-ms (AtomicLong. (System/currentTimeMillis))}
              ^ExecutorService executor (vreset! executor-ref (make-executor))
              stop-watcher! (vreset! watcher-ref
                                     (when-not (false? hot-reload?)
                                       (when-let [start-watcher! (optional-entrypoint context :llm/start-hot-reload-watcher!)]
                                         (start-watcher! context {:store store
                                                                  :thread-name "Cordis server plugin watcher"}))))
              handle-exchange
              (fn [^HttpExchange exchange]
                (let [^Semaphore sem (:inflight-sem server-state)]
                  (if-not (.tryAcquire sem)
                    (try
                      (write-ring-response! exchange
                                            (json-resp 503 {:error {:message "Server is busy; too many concurrent requests"
                                                                    :reason "unavailable"}})
                                            sse-opts)
                      (catch Throwable _)
                      (finally (try (.close exchange) (catch Exception _))))
                    (let [released? (AtomicBoolean. false)
                          release-inflight! (fn []
                                              (when (.compareAndSet released? false true)
                                                (.release sem)))]
                      (try
                        (let [^URI req-uri (.getRequestURI exchange)
                              path (or (.getRawPath req-uri) "/")
                              qs (.getRawQuery req-uri)
                              method (keyword (str/lower-case (.getRequestMethod exchange)))
                              headers (exchange-headers exchange)]
                          (if-let [{:keys [status message]} (check-network-security! sec-cfg exchange path headers)]
                            (write-ring-response! exchange
                                                  (json-resp status {:error {:message message :reason "forbidden"}})
                                                  sse-opts)
                            (let [auth (authenticate-request server-state headers)
                                  cl (some-> (get headers "content-length") parse-long)
                                  req-upload-cap (effective-upload-cap context method path headers qs
                                                                       upload-cap video-upload-cap
                                                                       explicit-upload-cap? explicit-video-cap?)]
                              (cond
                                (and cl (> cl req-upload-cap))
                                (write-ring-response! exchange
                                                      (json-resp 413 {:error {:message "Payload too large"
                                                                              :reason "payload-too-large"}})
                                                      sse-opts)

                                ;; Startup-frozen web extension assets (GET/HEAD /ext/:id/:relpath)
                                (and (contains? #{:get :head} method) (str/starts-with? path "/ext/"))
                                (write-ring-response! exchange
                                                      (serve-extension-asset ext-manifest path headers method static-cache)
                                                      sse-opts)

                                ;; Presentation static assets (GET/HEAD /v1/presentation/assets/:relpath)
                                (and (contains? #{:get :head} method) (str/starts-with? path "/v1/presentation/assets/"))
                                (write-ring-response! exchange
                                                      (serve-presentation-asset context path headers method static-cache pres-cache)
                                                      sse-opts)

                                ;; Browser static assets (GET/HEAD / or /app/* or /vendor/* or /favicon.ico)
                                (static-route? method path)
                                (let [rel (if (str/starts-with? path "/app/") (subs path 5) path)]
                                  (write-ring-response! exchange
                                                        (serve-static web-dir rel ext-manifest context headers method static-cache)
                                                        sse-opts))

                                ;; All API & /auth/* requests -> unified Ring-shaped :server/handler
                                :else
                                (let [handler (lookup :server/handler)
                                      peer (peer-key exchange)
                                      auth-ops {:url url
                                                :pair-rate-limited #(pair-rate-limited-retry-after
                                                                      (:pair-failures server-state) peer
                                                                      (System/currentTimeMillis) pair-limit pair-window)
                                                :record-pair-failure! #(record-pair-failure!
                                                                         (:pair-failures server-state) peer
                                                                         (System/currentTimeMillis) pair-window pair-limit)
                                                :redeem-ticket! #(redeem-ticket! server-state %)
                                                :issue-ticket! #(issue-ticket! server-state %)
                                                :issue-desktop-session! #(issue-desktop-session! server-state)
                                                :touch-activity! #(touch-activity! server-state)}
                                      req {:request-method method
                                           :uri path
                                           :query-string qs
                                           :headers headers
                                           :body (bounded-input-stream (.getRequestBody exchange) req-upload-cap)
                                           :auth auth
                                           :media-grants grants
                                           :server/auth-ops auth-ops
                                           :context (assoc context :server/draining? #(.get ^AtomicBoolean (:draining? server-state)))
                                           :store store}
                                      resp (handler req)
                                      event-stream? (and (map? (:body resp)) (:cordis.server/event-stream (:body resp)))]
                                  (when (and (not event-stream?)
                                             (#{:client :admin} (:scope auth))
                                             (not (#{401 403} (:status resp))))
                                    (touch-activity! server-state))
                                  (write-ring-response! exchange
                                                        (if event-stream? resp (maybe-gzip-response method headers resp))
                                                        (assoc sse-opts
                                                               :expires-at-ms (:expires-at-ms auth)
                                                               :on-sse-start (when event-stream?
                                                                               (fn []
                                                                                 (release-inflight!)
                                                                                 (touch-activity! server-state)))
                                                               :on-sse-close (when event-stream?
                                                                               (fn []
                                                                                 (touch-activity! server-state))))))))))
                        (catch Throwable e
                          (when (instance? VirtualMachineError e) (throw e))
                          (let [[status reason] (case (:reason (ex-data e))
                                                  :bad-request [400 "bad-request"]
                                                  :payload-too-large [413 "payload-too-large"]
                                                  :not-found [404 "not-found"]
                                                  [500 "internal-error"])
                                msg (or (ex-message e) (.getSimpleName (class e)))]
                            (when (= 500 status)
                              (binding [*out* *err*]
                                (println "HTTP server 500 error:" msg)))
                            (try
                              (when (= -1 (.getResponseCode exchange))
                                (.clear (.getResponseHeaders exchange))
                                (write-ring-response! exchange
                                                      (json-resp status {:error {:message msg :reason reason}})
                                                      sse-opts))
                              (catch Throwable _))))
                        (finally
                          (release-inflight!)
                          (try (.close exchange) (catch Exception _))))))))]
          (.createContext http "/" (reify HttpHandler
                                     (handle [_ exchange] (handle-exchange exchange))))
          (.setExecutor http executor)
          (.start http)
          {:url url
           :host host
           :port actual-port
           :token master-token
           :issue-desktop-session! (fn [] (issue-desktop-session! server-state))
           :issue-ticket! (fn
                            ([] (issue-ticket! server-state {}))
                            ([opts] (issue-ticket! server-state opts)))
           :browser-url! (fn []
                           (let [{:keys [ticket]} (issue-ticket! server-state {:scope :client :ttl-seconds 60})]
                             (str url "/#ticket=" ticket)))
           :active-streams (fn [] (.get ^AtomicLong (:streams sse-opts)))
           :last-activity-ms (fn [] (.get ^AtomicLong (:last-activity-ms server-state)))
           :draining? (fn [] (.get ^AtomicBoolean (:draining? server-state)))
           :mark-draining! (fn [] (.set ^AtomicBoolean (:draining? server-state) true) true)
           :stop! (let [stop! (fn [delay-secs]
                                (when stop-watcher! (try (stop-watcher!) (catch Exception _)))
                                (.stop http (int delay-secs))
                                (.shutdownNow executor)
                                true)]
                    (fn
                      ([] (stop! 0))
                      ([delay-secs] (stop! delay-secs))))})
        (catch Throwable t
          (when-let [sw @watcher-ref] (try (sw) (catch Exception _)))
          (try (.stop http 0) (catch Exception _))
          (when-let [^ExecutorService ex @executor-ref] (try (.shutdownNow ex) (catch Exception _)))
          (throw t))))))

{:requires #{:json/write :llm/optional-entrypoint :server/handler :server/helpers}
 :provides {:http-server/start! start-server!}
 :options {:http-server/start! {:accepts? ifn?}}}
