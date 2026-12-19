;; Core OAuth 2.0 (RFC 8252 Native App + PKCE) integration runtime, provider registry,
;; token refresh manager, REST endpoints (/v1/integrations/*), and Connected Accounts UI extension.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis :as cordis])
(import '[com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
        '[java.io ByteArrayOutputStream File IOException InputStream]
        '[java.net InetAddress InetSocketAddress URI URLDecoder URLEncoder]
        '[java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers
                        HttpResponse HttpResponse$BodyHandlers HttpTimeoutException]
        '[java.nio ByteBuffer]
        '[java.nio.channels SeekableByteChannel]
        '[java.nio.charset StandardCharsets]
        '[java.nio.file Files LinkOption OpenOption Path SecureDirectoryStream StandardOpenOption]
        '[java.nio.file.attribute BasicFileAttributeView BasicFileAttributes FileAttribute]
        '[java.security MessageDigest SecureRandom]
        '[java.time Duration Instant]
        '[java.util Base64 HexFormat Locale UUID]
        '[java.util.concurrent ArrayBlockingQueue ConcurrentHashMap Executors ThreadFactory
                               ThreadPoolExecutor ThreadPoolExecutor$DiscardPolicy TimeUnit]
        '[java.util.concurrent.locks ReentrantLock])

(def ^:private ^java.io.File plugin-dir (.getParentFile (.getCanonicalFile (io/file *file*))))
(def ^:private lookup (cordis/current-lookup))
(def ^:private http-client-res (cordis/current-resource :integrations.core/http-client))
(def ^:private state-res (cordis/current-resource :integrations.core/state))
(def ^:private scheduler-res (cordis/current-resource :integrations.core/scheduler))

(def ^:private ^SecureRandom secure-random (SecureRandom.))
(def ^:private default-flow-ttl-ms (* 5 60 1000))
(def ^:private max-active-flows 8)
(def ^:private token-refresh-skew-ms (* 90 1000))
(def ^:private default-http-timeout-ms 30000)
(def ^:private default-max-json-bytes (* 4 1024 1024))
(def ^:private default-max-download-bytes (* 50 1024 1024))
(def ^:private secret-prefix "integrations/")

(defn- read-json [s] ((lookup :json/read-untrusted) s))
(defn- write-json [v] ((lookup :json/write) v))
(defn- optional-entrypoint [ctx k] ((lookup :llm/optional-entrypoint) ctx k))

;; ---- Helpers ----

(defn- now-ms [] (System/currentTimeMillis))
(defn- now-iso [] (str (Instant/now)))

(defn- random-b64url [^long num-bytes]
  (let [bs (byte-array num-bytes)]
    (.nextBytes secure-random bs)
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs)))

(defn- sha256-b64url [^String s]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s StandardCharsets/UTF_8))]
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) digest)))

(defn- constant-time-eq? [^String a ^String b]
  (boolean (and (string? a) (string? b)
                (MessageDigest/isEqual (.getBytes a StandardCharsets/UTF_8)
                                       (.getBytes b StandardCharsets/UTF_8)))))

(defn- url-encode ^String [v]
  (URLEncoder/encode (str v) StandardCharsets/UTF_8))

(defn- url-path-encode ^String [v]
  (str/replace (url-encode v) "+" "%20"))

(defn- form-encode ^String [params]
  (str/join "&"
            (keep (fn [[k v]]
                    (when (some? v)
                      (str (url-encode (if (keyword? k) (name k) (str k)))
                           "="
                           (url-encode v))))
                  params)))

(defn- query-string [params]
  (let [s (form-encode params)]
    (when (seq s) (str "?" s))))

(defn- parse-query-string [qs]
  (if (or (nil? qs) (str/blank? qs))
    {}
    (reduce (fn [acc pair]
              (let [[^String k ^String v] (str/split pair #"=" 2)
                    dk (try (URLDecoder/decode k "UTF-8") (catch Exception _ k))
                    dv (if v (try (URLDecoder/decode v "UTF-8") (catch Exception _ v)) "")]
                (assoc acc dk dv)))
            {}
            (remove str/blank? (str/split qs #"&")))))

(defn- escape-html ^String [^String s]
  (-> (or s "")
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")
      (str/replace "'" "&#39;")))

(defn- trim-to-nil [v]
  (when (string? v)
    (let [t (str/trim v)]
      (when (seq t) t))))

(defn- ok-json [data]
  {:status "succeeded"
   :stdout (write-json data)
   :stderr ""
   :stdout_truncated false
   :stderr_truncated false})

(defn- ok-imported [data safe-name ^bytes bs]
  (assoc (ok-json (assoc data :bytes (alength bs) :imported true))
         :attachment-paths [{:name safe-name :bytes bs}]
         :artifact? false))

(defn- api-error-message [provider-label status json text]
  (or (get-in json [:error :message])
      (when (string? (:error json)) (:error json))
      (when (and (string? text) (not (str/blank? text)))
        (subs text 0 (min 240 (count text))))
      (str provider-label " returned HTTP " status)))

(defn- decode-error-message [provider-label status ^bytes body]
  (let [txt (String. body StandardCharsets/UTF_8)
        parsed (try (read-json txt) (catch Exception _ nil))]
    (api-error-message provider-label status parsed txt)))

(defn- decode-base64-bounded
  "Validate base64 dialect (`:url` for Gmail accepting standard+URL alphabets, ASCII HTTP/MIME
  whitespace, and missing/partial padding up to final-group need; `:basic` for Graph stripping
  ASCII whitespace and enforcing Java basic decoder padding rules) and enforce `max-bytes`
  BEFORE allocating decoded byte[]."
  ^bytes [dialect ^String raw ^long max-bytes ^String limit-msg]
  (let [s (or raw "")
        n (long (.length s))
        url? (= :url dialect)]
    (loop [i (long 0), data-chars (long 0), pad-chars (long 0), seen-pad? false, dirty? false]
      (if (< i n)
        (let [c (.charAt s (int i))
              ci (int c)]
          (cond
            (or (== ci 32) (<= 9 ci 13))
            (recur (inc i) data-chars pad-chars seen-pad? true)

            (== ci 61)
            (recur (inc i) data-chars (inc pad-chars) true dirty?)

            seen-pad?
            (throw (IllegalArgumentException. "Unexpected character after base64 padding"))

            (or (<= 65 ci 90) (<= 97 ci 122) (<= 48 ci 57) (== ci 43) (== ci 47))
            (recur (inc i) (inc data-chars) pad-chars false (or dirty? (and url? (or (== ci 43) (== ci 47)))))

            (and url? (or (== ci 45) (== ci 95)))
            (recur (inc i) (inc data-chars) pad-chars false dirty?)

            :else (throw (IllegalArgumentException. (str "Illegal base64 character: " c)))))
        (let [rem4 (long (mod data-chars 4))]
          (when (== 1 rem4)
            (throw (IllegalArgumentException. "Last unit does not have enough valid bits")))
          (when (pos? pad-chars)
            (when (or (zero? rem4)
                      (if url?
                        (> pad-chars (- 4 rem4))
                        (not= 4 (+ rem4 pad-chars))))
              (throw (IllegalArgumentException. "Invalid base64 padding"))))
          (when (> (quot (* 6 data-chars) 8) max-bytes)
            (throw (ex-info (or limit-msg (str "Attachment exceeds " max-bytes " byte limit"))
                            {:tool-status "failed" :reason :payload-too-large})))
          (let [dec (if url? (Base64/getUrlDecoder) (Base64/getDecoder))]
            (if (and (not dirty?) (or (not url?) (zero? pad-chars)))
              (.decode dec s)
              (let [sb (StringBuilder. (int (+ data-chars (if url? 0 pad-chars))))]
                (dotimes [j (int n)]
                  (let [c (.charAt s j)
                        ci (int c)]
                    (when-not (or (== ci 32) (<= 9 ci 13) (and url? (== ci 61)))
                      (.append sb (if url? (case c \+ \- \/ \_ c) c)))))
                (.decode dec (.toString sb))))))))))

(defn- format-connected-accounts [accounts]
  (str/join ", "
            (map (fn [{:keys [email label default cloud]}]
                   (str (or email "account")
                        (when label (str " [" label "]"))
                        (when (and cloud (not= "commercial" cloud)) (str " (" cloud ")"))
                        (when default " (default)")))
                 accounts)))

(defn- make-answer-annotations
  "Build a `:chat/extensions` `:answer-annotations` function for an integration plugin."
  [tool-names {:keys [default-title message-title event-title file-title]}]
  (fn [results]
    (into []
          (mapcat (fn [{:keys [name outcome]}]
                    (when (and (contains? tool-names name) (= "succeeded" (:status outcome)))
                      (let [parsed (try (read-json (:stdout outcome)) (catch Exception _ nil))]
                        (when (map? parsed)
                          (keep (fn [{:keys [url title]}]
                                  (when (and (string? url) (str/starts-with? url "https://"))
                                    {:type "url_citation"
                                     :url_citation (cond-> {:url url} title (assoc :title title))}))
                                (concat
                                  (when (:url parsed) [{:url (:url parsed) :title (or (:subject parsed) (:name parsed) default-title)}])
                                  (map #(hash-map :url (:url %) :title (or (:subject %) message-title)) (:messages parsed))
                                  (map #(hash-map :url (:url %) :title (or (:summary %) event-title)) (:events parsed))
                                  (map #(hash-map :url (:url %) :title (or (:name %) file-title)) (:files parsed)))))))))
          results)))

(defn- clip-str ^String [^String s ^long max-len]
  (if (and s (> (.length s) max-len))
    (str (subs s 0 (int max-len)) "\n… [truncated]")
    (or s "")))

(defn- sanitize-filename ^String [raw fallback]
  (let [cleaned (some-> raw str/trim
                        (str/replace #"[/\\\u0000-\u001F\u007F]" "_")
                        (str/replace #"^\.+" ""))]
    (if (and cleaned (not (str/blank? cleaned)))
      (if (> (count cleaned) 180) (subs cleaned 0 180) cleaned)
      fallback)))

(defn- strip-html ^String [^String html]
  (-> (or html "")
      (str/replace #"(?is)<(script|style)[^>]*>.*?</\1>" " ")
      (str/replace #"(?i)<br\s*/?>" "\n")
      (str/replace #"(?i)</(p|div|li|tr|h[1-6])>" "\n")
      (str/replace #"(?s)<[^>]+>" " ")
      (str/replace "&nbsp;" " ")
      (str/replace "&amp;" "&")
      (str/replace "&lt;" "<")
      (str/replace "&gt;" ">")
      (str/replace "&quot;" "\"")
      (str/replace "&#39;" "'")
      (str/replace #"[ \t]+" " ")
      (str/replace #"\n{3,}" "\n\n")
      str/trim))

(def ^:private valid-tenant-specials #{"common" "organizations" "consumers"})
(def ^:private valid-tenant-uuid-re
  #"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
(def ^:private valid-tenant-dns-re
  #"^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$")

(defn- valid-tenant? [t]
  (and (string? t)
       (<= 1 (count t) 253)
       (boolean (or (contains? valid-tenant-specials (.toLowerCase ^String t Locale/ROOT))
                    (re-matches valid-tenant-uuid-re t)
                    (re-matches valid-tenant-dns-re t)))))

(defn- validate-tenant! [raw]
  (let [t (trim-to-nil raw)]
    (when-not (valid-tenant? t)
      (throw (ex-info (str "Invalid tenant: " (pr-str raw)
                           ". Expected \"common\", \"organizations\", \"consumers\", a UUID, or a DNS domain.")
                      {:reason :bad-request})))
    (let [lc (.toLowerCase ^String t Locale/ROOT)]
      (if (contains? valid-tenant-specials lc) lc t))))

(def ^:private posix-os?
  (not (str/includes? (str/lower-case (or (System/getProperty "os.name") "")) "win")))
(def ^:private ^"[Ljava.nio.file.LinkOption;" no-links (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
(def ^:private read-no-follow-opts #{StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS})
(def ^:private empty-file-attrs (make-array FileAttribute 0))
(def ^:private ^HexFormat hex-format (HexFormat/of))

(defn- with-relative-channel!
  "Walk relative path components through `SecureDirectoryStream` (FD-relative openat +
  O_NOFOLLOW), sample FD-relative leaf attributes BEFORE opening the channel, and invoke
  `(f ch pre-attrs read-attrs-fn)` while both the channel and its parent directory stream
  remain open so pre-open, post-open, and post-read identities match."
  [^SecureDirectoryStream dir parts f]
  (let [[^Path part & more] parts]
    (if more
      (with-open [child (.newDirectoryStream dir part no-links)]
        (with-relative-channel! child more f))
      (let [^BasicFileAttributeView view (.getFileAttributeView dir part BasicFileAttributeView no-links)
            read-attrs (fn ^BasicFileAttributes [] (.readAttributes view))
            ^BasicFileAttributes pre-attrs (read-attrs)]
        (with-open [^SeekableByteChannel ch (.newByteChannel dir part read-no-follow-opts empty-file-attrs)]
          (f ch pre-attrs read-attrs))))))

(defn- assert-no-symlink-ancestors! [^Path root ^Path rel]
  (loop [cur root
         parts (seq rel)]
    (when parts
      (let [next-p (.resolve cur ^Path (first parts))]
        (when (Files/isSymbolicLink next-p)
          (throw (IOException. "Symbolic link component forbidden in workspace attachment path")))
        (recur next-p (next parts))))))

(defn- assert-contained-realpath! [^Path root ^Path rel ^Path path]
  (assert-no-symlink-ancestors! root rel)
  (let [real-root (.toRealPath root (make-array LinkOption 0))
        expected (.resolve real-root rel)]
    (when-not (= expected (.toRealPath path (make-array LinkOption 0)))
      (throw (IOException. "Invalid workspace attachment path")))))

(defn- with-contained-channel!
  "Open a workspace attachment with no-follow semantics and invoke `(f ch pre-attrs read-attrs-fn)`."
  [^File file ^Path root f]
  (let [path (.normalize (.toAbsolutePath (.toPath file)))
        read-path-attrs (fn ^BasicFileAttributes [] (Files/readAttributes path BasicFileAttributes no-links))]
    (if-not root
      (let [^BasicFileAttributes pre-attrs (read-path-attrs)]
        (with-open [^SeekableByteChannel ch (Files/newByteChannel path read-no-follow-opts empty-file-attrs)]
          (f ch pre-attrs read-path-attrs)))
      (let [root (.normalize (.toAbsolutePath root))]
        (when-not (and (.startsWith path root) (Files/isDirectory root no-links))
          (throw (IOException. "Invalid workspace attachment directory")))
        (let [rel (.relativize root path)]
          (with-open [dir (Files/newDirectoryStream root)]
            (if (instance? SecureDirectoryStream dir)
              (with-relative-channel! dir (seq rel) f)
              ;; Windows fallback: verify non-symlink ancestors + realpath containment BEFORE
              ;; opening with NOFOLLOW_LINKS, then re-verify containment + pre/post attrs while open.
              (do
                (assert-contained-realpath! root rel path)
                (let [^BasicFileAttributes pre-attrs (read-path-attrs)]
                  (with-open [^SeekableByteChannel ch (Files/newByteChannel path read-no-follow-opts empty-file-attrs)]
                    (assert-contained-realpath! root rel path)
                    (f ch pre-attrs read-path-attrs)))))))))))

(defn- attrs-identity-match?
  "Verify two BasicFileAttributes samples represent the same regular non-symlink file.
  NEVER accepts two nil `fileKey`s on any platform."
  [^BasicFileAttributes a ^BasicFileAttributes b ^long expected-size]
  (let [ka (.fileKey a)
        kb (.fileKey b)]
    (and (.isRegularFile a)
         (.isRegularFile b)
         (not (.isSymbolicLink a))
         (not (.isSymbolicLink b))
         (not (.isOther a))
         (not (.isOther b))
         (= (.size a) expected-size)
         (= (.size b) expected-size)
         (some? ka)
         (= ka kb)
         (= (.creationTime a) (.creationTime b))
         (= (.lastModifiedTime a) (.lastModifiedTime b)))))

(defn- stream-version-matches-attrs? [opened ^Path path ^BasicFileAttributes attrs]
  (let [sv (:stream-version opened)]
    (if (instance? java.util.Map sv)
      (let [^java.util.Map m sv]
        (if (and (.containsKey m "dev") (.containsKey m "ino"))
          ;; Production Unix attachments.clj :stream-version carries unix:dev,ino,size,lastModifiedTime
          (let [exp-dev (.get m "dev")
                exp-ino (.get m "ino")
                exp-size (.get m "size")
                exp-mtime (.get m "lastModifiedTime")]
            (and (some? exp-dev)
                 (some? exp-ino)
                 (or (nil? exp-size) (= (long exp-size) (.size attrs)))
                 (or (nil? exp-mtime) (= exp-mtime (.lastModifiedTime attrs)))
                 (try
                   (let [^java.util.Map cur (Files/readAttributes path "unix:dev,ino" no-links)]
                     (and (= exp-dev (.get cur "dev"))
                          (= exp-ino (.get cur "ino"))))
                   (catch Exception _ false))))
          ;; Basic NIO :stream-version carries "fileKey"
          (let [expected-fk (.get m "fileKey")
                actual-fk (.fileKey attrs)]
            (and (some? expected-fk)
                 (some? actual-fk)
                 (= (str actual-fk) (str expected-fk))))))
      true)))

(defn- require-authoritative-size ^long [opened]
  (let [sz (:byte-size opened)]
    (when-not (and (integer? sz) (>= (long sz) 0))
      (throw (ex-info "Workspace attachment descriptor missing authoritative size"
                      {:tool-status "failed" :reason :not-found})))
    (long sz)))

(defn- require-authoritative-sha256 ^String [opened]
  (let [s (:sha256 opened)]
    (when-not (and (string? s) (== 64 (.length ^String s)) (re-matches #"^[0-9a-fA-F]{64}$" s))
      (throw (ex-info "Workspace attachment descriptor missing authoritative SHA-256 digest"
                      {:tool-status "failed" :reason :not-found})))
    (str/lower-case s)))

(defn- read-opened-bounded ^bytes [opened ^long max-bytes ^String err-msg]
  (let [^File f (:file opened)
        ^Path f-path (.normalize (.toAbsolutePath (.toPath f)))
        ^Path root (:stream-root opened)
        expected-size (require-authoritative-size opened)
        expected-sha (require-authoritative-sha256 opened)
        stream-current? (:stream-current? opened)]
    (when (> expected-size max-bytes)
      (throw (ex-info err-msg {:tool-status "failed" :reason :payload-too-large})))
    (try
      (with-contained-channel!
        f root
        (fn [^SeekableByteChannel ch ^BasicFileAttributes pre-attrs read-attrs]
          (let [actual-size (.size ch)
                ^BasicFileAttributes post-open-attrs (read-attrs)]
            (when (> actual-size max-bytes)
              (throw (ex-info err-msg {:tool-status "failed" :reason :payload-too-large})))
            (when-not (and (= expected-size actual-size)
                           (attrs-identity-match? pre-attrs post-open-attrs actual-size)
                           (stream-version-matches-attrs? opened f-path pre-attrs)
                           (or (nil? stream-current?) (stream-current?)))
              (throw (ex-info "Workspace attachment changed during open" {:tool-status "failed" :reason :not-found})))
            (let [out (ByteArrayOutputStream. (int (min actual-size (long 65536))))
                  buf (ByteBuffer/allocate 16384)
                  ^MessageDigest digest (MessageDigest/getInstance "SHA-256")]
              (loop [total (long 0)]
                (.clear buf)
                (let [n (.read ch buf)]
                  (if (neg? n)
                    (let [^BasicFileAttributes post-read-attrs (read-attrs)
                          actual-sha (.formatHex hex-format (.digest digest))]
                      (when-not (and (= total actual-size)
                                     (attrs-identity-match? pre-attrs post-read-attrs actual-size)
                                     (or (nil? stream-current?) (stream-current?)))
                        (throw (ex-info "Workspace attachment changed during read" {:tool-status "failed" :reason :not-found})))
                      (when-not (= expected-sha actual-sha)
                        (throw (ex-info "Workspace attachment changed during read"
                                        {:tool-status "failed" :reason :stale-sha256 :actual-sha actual-sha})))
                      (.toByteArray out))
                    (let [next-total (+ total n)
                          arr (.array buf)]
                      (when (> next-total max-bytes)
                        (throw (ex-info err-msg {:tool-status "failed" :reason :payload-too-large})))
                      (.update digest arr 0 n)
                      (.write out arr 0 n)
                      (recur next-total)))))))))
      (catch IOException e
        (throw (ex-info (str "Workspace attachment unavailable: " (ex-message e))
                        {:tool-status "failed" :reason :not-found} e))))))

(defn- refresh-workspace-attachment-digest! [context uuid max-bytes limit-msg]
  (let [store (or (:chat/store context)
                  (when-let [sf (optional-entrypoint context :threads/store)]
                    (try (sf context) (catch Exception _ nil))))
        attachments (optional-entrypoint context :harness/attachments)]
    (when (and attachments store (:resolve-file attachments) (:open-content attachments))
      ((:resolve-file attachments) context store {:uuid uuid} {:compute-hash? true})
      (let [reopened ((:open-content attachments) context store {:uuid uuid})]
        (when (and (map? reopened) max-bytes)
          (let [sz (require-authoritative-size reopened)]
            (when (> sz (long max-bytes))
              (let [raw-name (:name reopened)
                    msg (if (ifn? limit-msg) (limit-msg raw-name) (or limit-msg (str "Attachment " raw-name " exceeds size limit")))]
                (throw (ex-info msg {:tool-status "failed" :reason :payload-too-large}))))))
        reopened))))

(defn- open-workspace-attachment
  ([context uuid] (open-workspace-attachment context uuid {}))
  ([context uuid {:keys [max-bytes limit-msg skip-hash-refresh?]}]
   (let [store (or (:chat/store context)
                   (when-let [sf (optional-entrypoint context :threads/store)]
                     (try (sf context) (catch Exception _ nil))))
         attachments (optional-entrypoint context :harness/attachments)]
     (when-not (and attachments store (:open-content attachments))
       (throw (ex-info "Workspace attachment lookup is unavailable" {:tool-status "failed"})))
     (let [opened ((:open-content attachments) context store {:uuid uuid})]
       (when (and (map? opened) max-bytes)
         (let [sz (require-authoritative-size opened)]
           (when (> sz (long max-bytes))
             (let [raw-name (:name opened)
                   msg (if (ifn? limit-msg) (limit-msg raw-name) (or limit-msg (str "Attachment " raw-name " exceeds size limit")))]
               (throw (ex-info msg {:tool-status "failed" :reason :payload-too-large}))))))
       (if (and (not skip-hash-refresh?)
                (map? opened)
                (or (not (string? (:sha256 opened))) (str/blank? (:sha256 opened)))
                (:resolve-file attachments))
         ;; Size preflight already passed; refresh blank digest and re-verify size cap on reopened descriptor.
         (or (refresh-workspace-attachment-digest! context uuid max-bytes limit-msg) opened)
         opened)))))

(defn- check-workspace-attachments-size!
  "Pre-validate attachment count, per-file size, and cumulative size without loading bytes into memory."
  [context uuids {:keys [max-count max-file-bytes max-total-bytes file-limit-msg total-limit-msg]}]
  (let [ids (vec (or uuids []))]
    (when (and max-count (> (count ids) max-count))
      (throw (ex-info (str "Too many draft attachments (" (count ids) "); maximum is " max-count)
                      {:tool-status "invalid_arguments" :reason :bad-request})))
    (loop [[uid & more] ids
           total (long 0)]
      (when uid
        (let [opened (open-workspace-attachment context uid {:skip-hash-refresh? true})
              raw-name (:name opened)
              sz (require-authoritative-size opened)]
          (when (and max-file-bytes (> sz (long max-file-bytes)))
            (throw (ex-info (if (ifn? file-limit-msg) (file-limit-msg raw-name) (or file-limit-msg "Attachment exceeds file limit"))
                            {:tool-status "failed" :reason :payload-too-large})))
          (let [next-total (+ total sz)]
            (when (and max-total-bytes (> next-total (long max-total-bytes)))
              (throw (ex-info (if (ifn? total-limit-msg) (total-limit-msg raw-name) (or total-limit-msg "Attachments exceed total draft limit"))
                              {:tool-status "failed" :reason :payload-too-large})))
            (recur more next-total)))))))

(defn- read-workspace-attachment
  "Read a local workspace attachment by UUID using containment-preserving no-follow open
  and version verification with an explicit byte bound. If a legitimate workspace edit left
  a stale non-blank SHA-256 on the metadata row, performs ONE size-bounded digest refresh
  via `:resolve-file` and re-reads/verifies the refreshed generation. Returns {:name :mime :bytes :size}."
  [context uuid {:keys [max-bytes limit-msg mime-sanitizer]}]
  (let [opened (open-workspace-attachment context uuid {:max-bytes max-bytes :limit-msg limit-msg})
        raw-name (:name opened)
        msg (if (ifn? limit-msg) (limit-msg raw-name) (or limit-msg (str "Attachment " raw-name " exceeds size limit")))
        [final-opened ^bytes bs]
        (try
          [opened (read-opened-bounded opened (long max-bytes) msg)]
          (catch clojure.lang.ExceptionInfo e
            (if (= :stale-sha256 (:reason (ex-data e)))
              (if-let [refreshed (refresh-workspace-attachment-digest! context uuid max-bytes limit-msg)]
                (let [refreshed-name (:name refreshed)
                      refreshed-msg (if (ifn? limit-msg)
                                      (limit-msg refreshed-name)
                                      (or limit-msg (str "Attachment " refreshed-name " exceeds size limit")))]
                  (try
                    [refreshed (read-opened-bounded refreshed (long max-bytes) refreshed-msg)]
                    (catch clojure.lang.ExceptionInfo e2
                      (if (= :stale-sha256 (:reason (ex-data e2)))
                        (throw (ex-info "Workspace attachment changed during read"
                                        {:tool-status "failed" :reason :not-found} e2))
                        (throw e2)))))
                (throw (ex-info "Workspace attachment changed during read"
                                {:tool-status "failed" :reason :not-found} e)))
              (throw e))))
        final-name (:name final-opened)
        raw-mime (or (:content-type final-opened) (:mime-type final-opened))]
    {:name (sanitize-filename final-name "attachment")
     :mime (if mime-sanitizer
             (mime-sanitizer raw-mime)
             (or (trim-to-nil raw-mime) "application/octet-stream"))
     :bytes bs
     :size (alength bs)}))

(defn- secrets-opts [context]
  (cond-> {}
    (:secrets/file context) (assoc :file (:secrets/file context))
    (:secrets/master-key context) (assoc :master-key (:secrets/master-key context))))

(defn- settings-for [context]
  (try
    (or ((lookup :settings/get) (or context {})) {})
    (catch Exception _ {})))

(defn- publish-event! [context store ev]
  (when-let [events (or (when context (optional-entrypoint context :harness/events))
                        (try (lookup :harness/events) (catch Exception _ nil)))]
    (try
      ((:publish! events) context store (assoc ev :durable? false :scope "integration"))
      (catch Throwable _ nil))))

(defn- make-bounded-event-pool ^ThreadPoolExecutor []
  (let [tf (reify ThreadFactory
             (newThread [_ r]
               (doto (Thread. ^Runnable r "Cordis OAuth event")
                 (.setDaemon true))))
        pool (ThreadPoolExecutor.
               (int 2) (int 2) (long 30) TimeUnit/SECONDS
               (ArrayBlockingQueue. 32)
               tf
               (ThreadPoolExecutor$DiscardPolicy.))]
    (.allowCoreThreadTimeOut pool true)
    pool))

(defn- publish-event-async!
  "Dispatch integration event delivery onto the bounded, state-owned ThreadPoolExecutor
  (2 daemon workers, max 32 queued, drop-on-overflow) without holding any resource drain
  lease so a blocked subscriber never strands OAuth listeners, capacity slots, or teardown."
  [context store ev]
  (try
    ((:with-resource state-res)
     (fn [cell]
       (when-let [^ThreadPoolExecutor pool (:event-pool @cell)]
         (when-not (.isShutdown pool)
           (.execute pool ^Runnable #(publish-event! context store ev))))))
    (catch Throwable _ nil)))

;; ---- Bounded HTTP client helpers ----

(defn- read-bounded-stream ^bytes [^InputStream in ^long max-bytes stopped?]
  (with-open [src in]
    (let [out (ByteArrayOutputStream.)
          buf (byte-array 16384)]
      (loop [total (long 0)]
        (when (and stopped? (stopped?))
          (throw (ex-info "Request cancelled" {:reason :stopped})))
        (let [n (.read src buf)]
          (if (neg? n)
            (do
              (when (and stopped? (stopped?))
                (throw (ex-info "Request cancelled" {:reason :stopped})))
              (.toByteArray out))
            (let [next-total (+ total n)]
              (when (> next-total max-bytes)
                (throw (ex-info (str "Remote response exceeded maximum size of " max-bytes " bytes")
                                {:reason :payload-too-large :max-bytes max-bytes :tool-status "failed"})))
              (.write out buf 0 n)
              (recur next-total))))))))

(defn- build-http-request
  [{:keys [method url headers body timeout-ms]}]
  (let [m (str/upper-case (name (or method :get)))
        builder (-> (HttpRequest/newBuilder (URI/create url))
                    (.timeout (Duration/ofMillis (long (or timeout-ms default-http-timeout-ms)))))
        ^HttpRequest$BodyPublisher pub
        (cond
          (nil? body) (HttpRequest$BodyPublishers/noBody)
          (bytes? body) (HttpRequest$BodyPublishers/ofByteArray ^bytes body)
          (string? body) (HttpRequest$BodyPublishers/ofString ^String body StandardCharsets/UTF_8)
          :else (throw (ex-info "Unsupported HTTP request body type" {:reason :bad-request})))]
    (doseq [[k v] headers
            :when (and (string? k) (some? v))]
      (.header builder ^String k (str v)))
    (.method builder m pub)
    (.build builder)))

(defn- http-bytes!
  "Execute a bounded HTTP request via the Cordis-managed HttpClient.
  Returns {:status int :headers {lower-name val} :body bytes}."
  [{:keys [method url headers body timeout-ms max-bytes stopped?]
    :or {max-bytes default-max-download-bytes}}]
  (when (and stopped? (stopped?))
    (throw (ex-info "Request cancelled" {:reason :stopped})))
  (let [^HttpRequest req (build-http-request {:method method :url url :headers headers
                                              :body body :timeout-ms timeout-ms})]
    ((:with-resource http-client-res)
     (fn [^HttpClient client]
       (try
         (let [^HttpResponse resp (.send client req (HttpResponse$BodyHandlers/ofInputStream))
               status (.statusCode resp)
               resp-headers (into {}
                                  (map (fn [[k vs]] [(str/lower-case k) (str/join ", " vs)]))
                                  (.map (.headers resp)))
               cl (some-> (get resp-headers "content-length") str/trim parse-long)]
           (when (and cl (> cl max-bytes))
             (try (.close ^InputStream (.body resp)) (catch Exception _))
             (throw (ex-info (str "Remote response Content-Length (" cl ") exceeds limit (" max-bytes " bytes)")
                             {:reason :payload-too-large :status status :tool-status "failed"})))
           {:status status
            :headers resp-headers
            :body (read-bounded-stream ^InputStream (.body resp) (long max-bytes) stopped?)})
         (catch HttpTimeoutException e
           (throw (ex-info "Remote API request timed out" {:reason :unavailable :tool-status "failed"} e)))
         (catch InterruptedException e
           (.interrupt (Thread/currentThread))
           (throw (ex-info "Remote API request interrupted" {:reason :stopped} e)))
         (catch IOException e
           (throw (ex-info (str "Network error communicating with remote API: " (or (ex-message e) "I/O failure"))
                           {:reason :unavailable :tool-status "failed"} e))))))))

(defn- http-json!
  "Execute a bounded JSON HTTP request. Encodes map/vector :json-body automatically.
  Returns {:status int :headers map :json parsed-or-nil :text string}."
  [{:keys [headers json-body max-bytes] :or {max-bytes default-max-json-bytes} :as opts}]
  (let [eff-max-bytes (long (or max-bytes default-max-json-bytes))
        req-opts (cond-> (assoc opts :max-bytes eff-max-bytes)
                   (some? json-body)
                   (-> (assoc :body (write-json json-body))
                       (assoc :headers (merge {"Accept" "application/json"
                                               "Content-Type" "application/json; charset=utf-8"}
                                              headers)))
                   (nil? json-body)
                   (assoc :headers (merge {"Accept" "application/json"} headers)))
        {:keys [status headers body]} (http-bytes! req-opts)
        text (String. ^bytes body StandardCharsets/UTF_8)
        parsed (when-not (str/blank? text)
                 (try (read-json text) (catch Exception _ nil)))]
    {:status status :headers headers :json parsed :text text}))

;; ---- Provider Registry Validation ----

(defn- valid-provider-entry? [k v]
  (and (keyword? k)
       (map? v)
       (string? (:id v))
       (boolean (re-matches #"^[a-z0-9][a-z0-9_-]{0,31}$" (:id v)))
       (string? (:label v))
       (ifn? (:resolve-config v))
       (ifn? (:fetch-profile v))))

(defn- valid-providers-map? [m]
  (and (map? m)
       (not (instance? clojure.lang.Sorted m))
       (let [ids (map :id (vals m))]
         (= (count ids) (count (distinct ids))))))

(defn- providers-map []
  (or (try (lookup :integrations/providers) (catch Exception _ nil)) {}))

(defn- find-provider [provider-id-or-kw]
  (let [ps (providers-map)
        target-str (cond
                     (keyword? provider-id-or-kw) (name provider-id-or-kw)
                     (string? provider-id-or-kw) (str/lower-case (str/trim provider-id-or-kw))
                     :else nil)]
    (when target-str
      (or (when-let [p (get ps (keyword target-str))] [ (keyword target-str) p ])
          (some (fn [[k p]]
                  (when (= target-str (str/lower-case (:id p)))
                    [k p]))
                ps)))))

(defn- require-provider!
  ([provider-id-or-kw] (require-provider! provider-id-or-kw nil))
  ([provider-id-or-kw extra-data]
   (or (find-provider provider-id-or-kw)
       (throw (ex-info (str "Unknown integration provider: " provider-id-or-kw)
                       (merge {:reason :not-found} extra-data))))))

(defn- assert-account-active! [rec aid]
  (cond
    (not (map? rec))
    (throw (ex-info (str "Account " aid " was disconnected") {:reason :unauthorized :tool-status "failed"}))
    (false? (get rec "enabled"))
    (throw (ex-info (str "Account " aid " is disabled") {:reason :unauthorized :tool-status "failed"}))
    :else rec))

(defn- secret-key-for [provider-id account-id]
  (str secret-prefix provider-id "/" account-id))

(defn- check-persistence-aborted! [abort?]
  (when (and abort? (or (abort?) (.isInterrupted (Thread/currentThread))))
    (throw (ex-info "OAuth sign-in flow cancelled before account persistence."
                    {:reason :unavailable
                     :public-message "Sign-in was cancelled before saving the account."}))))

(defn- raw-accounts-for-provider
  ([context provider-id]
   (raw-accounts-for-provider context provider-id nil))
  ([context provider-id abort?]
   (let [store (lookup :secrets/store)
         opts (secrets-opts context)
         prefix (str secret-prefix provider-id "/")
         ks ((:list-keys store) opts)]
     (check-persistence-aborted! abort?)
     (->> ks
          (filter #(str/starts-with? % prefix))
          (keep (fn [k]
                  (check-persistence-aborted! abort?)
                  (let [v ((:get store) k opts)]
                    (check-persistence-aborted! abort?)
                    (when (map? v) v))))
          (sort-by (fn [a] [(if (get a "default") 0 1)
                            (str/lower-case (or (get a "email") (get a "account_id") ""))]))
          vec))))

(defn- sanitize-account [rec]
  {:id (get rec "account_id")
   :provider (get rec "provider")
   :email (get rec "email")
   :display_name (get rec "display_name")
   :label (get rec "label")
   :enabled (not (false? (get rec "enabled")))
   :default (boolean (get rec "default"))
   :scopes (vec (or (get rec "scopes") []))
   :cloud (get rec "cloud")
   :tenant (get rec "tenant")
   :connected_at (get rec "connected_at")
   :updated_at (get rec "updated_at")
   :expires_at_ms (get rec "expires_at_ms")
   :has_refresh_token (boolean (not-empty (get rec "refresh_token")))
   :needs_reauth (boolean (get rec "needs_reauth"))})

(defn- list-accounts [context provider-id-or-kw]
  (let [pid (if (keyword? provider-id-or-kw) (name provider-id-or-kw) (str provider-id-or-kw))]
    (mapv sanitize-account (raw-accounts-for-provider context pid))))

(defn- enabled-accounts [context provider-id-or-kw]
  (vec (filter :enabled (list-accounts context provider-id-or-kw))))

(defn- lock-for [table-key k]
  ((:with-resource state-res)
   (fn [cell]
     (let [^ConcurrentHashMap m (get @cell table-key)]
       (.computeIfAbsent m (str k) (reify java.util.function.Function
                                     (apply [_ _] (Object.))))))))

(defn- refresh-lock-for [provider-id account-id]
  (lock-for :refresh-locks (str provider-id "/" account-id)))

(defn- provider-store-lock-for ^ReentrantLock [provider-id]
  ((:with-resource state-res)
   (fn [cell]
     (let [^ConcurrentHashMap m (:store-locks @cell)]
       (.computeIfAbsent m (str provider-id)
                         (reify java.util.function.Function
                           (apply [_ _] (ReentrantLock.))))))))

(defn- with-store-lock
  "Run `f` while holding the provider's interruptible ReentrantLock. When `abort?`
  is provided (e.g. OAuth callback controller stopped), checks it before and after
  lock acquisition and converts interruption into an unavailable exception so
  `.shutdownNow()` aborts blocked persistence immediately without calling `:put!`."
  ([provider-id f] (with-store-lock provider-id nil f))
  ([provider-id abort? f]
   (let [^ReentrantLock lock (provider-store-lock-for provider-id)]
     (check-persistence-aborted! abort?)
     (try
       (.lockInterruptibly lock)
       (catch InterruptedException e
         (.interrupt (Thread/currentThread))
         (throw (ex-info "OAuth sign-in flow interrupted while waiting to save account."
                         {:reason :unavailable
                          :public-message "Sign-in was cancelled before saving the account."} e))))
     (try
       (check-persistence-aborted! abort?)
       (f)
       (finally
         (.unlock lock))))))

(defn- clear-other-defaults!
  ([store opts provider-id keep-aid all-accounts]
   (clear-other-defaults! store opts provider-id keep-aid all-accounts nil))
  ([store opts provider-id keep-aid all-accounts abort?]
   (doseq [other all-accounts
           :let [oid (get other "account_id")]
           :when (and (not= oid keep-aid) (get other "default"))]
     (check-persistence-aborted! abort?)
     ((:put! store) (secret-key-for provider-id oid) (assoc other "default" false) opts))))

(def ^:private valid-bearer-token-re #"^[A-Za-z0-9\-._~+/]+=*$")

(defn- valid-bearer-token?
  "Validate exact untrimmed RFC 6750 bearer-token syntax (no whitespace, CR/LF, or controls)."
  [tok]
  (and (string? tok)
       (<= 1 (.length ^String tok) 16384)
       (boolean (re-matches valid-bearer-token-re tok))))

(defn- store-account!
  "Persist or update an account record (including tokens) inside :secrets/store.
  Returns the sanitized public account map."
  ([context provider-id attrs]
   (store-account! context provider-id attrs nil))
  ([context provider-id {:keys [account-id email display-name label enabled default scopes
                                cloud tenant access-token refresh-token expires-at-ms
                                client-id client-secret token-url revoke-url needs-reauth]}
    {:keys [abort?]}]
   (when (and (some? access-token) (not (valid-bearer-token? access-token)))
     (throw (ex-info "Invalid OAuth access token syntax." {:reason :bad-request :tool-status "failed"})))
   (with-store-lock
     provider-id
     abort?
     (fn []
       (let [store (lookup :secrets/store)
             opts (secrets-opts context)
             aid (or (trim-to-nil account-id) (trim-to-nil email) (str (UUID/randomUUID)))
             existing-all (raw-accounts-for-provider context provider-id abort?)
             k (secret-key-for provider-id aid)
             _ (check-persistence-aborted! abort?)
             existing ((:get store) k opts)
             _ (check-persistence-aborted! abort?)
             now (now-iso)
             first-for-provider? (empty? (remove #(= aid (get % "account_id")) existing-all))
             eff-default (if (some? default) (boolean default) (or (boolean (get existing "default")) first-for-provider?))
             rec {"account_id" aid
                  "provider" provider-id
                  "email" (or email (get existing "email"))
                  "display_name" (or display-name (get existing "display_name"))
                  "label" (if (some? label) (trim-to-nil label) (get existing "label"))
                  "enabled" (if (some? enabled) (boolean enabled) (if (contains? existing "enabled") (boolean (get existing "enabled")) true))
                  "default" eff-default
                  "scopes" (vec (or scopes (get existing "scopes") []))
                  "cloud" (or cloud (get existing "cloud"))
                  "tenant" (or tenant (get existing "tenant"))
                  "access_token" (or access-token (get existing "access_token"))
                  "refresh_token" (or (trim-to-nil refresh-token) (get existing "refresh_token"))
                  "expires_at_ms" (or expires-at-ms (get existing "expires_at_ms"))
                  "client_id" (or client-id (get existing "client_id"))
                  "client_secret" (or client-secret (get existing "client_secret"))
                  "token_url" (or token-url (get existing "token_url"))
                  "revoke_url" (or revoke-url (get existing "revoke_url"))
                  "needs_reauth" (boolean (or needs-reauth false))
                  "connected_at" (or (get existing "connected_at") now)
                  "updated_at" now}]
         (when eff-default
           (clear-other-defaults! store opts provider-id aid existing-all abort?))
         (check-persistence-aborted! abort?)
         ((:put! store) k rec opts)
         (sanitize-account rec))))))

(defn- update-account-metadata! [context provider-id account-id {:keys [enabled label default] :as updates}]
  (with-store-lock
    provider-id
    (fn []
      (let [store (lookup :secrets/store)
            opts (secrets-opts context)
            k (secret-key-for provider-id account-id)
            existing ((:get store) k opts)]
        (when-not (map? existing)
          (throw (ex-info (str "Account not found: " account-id) {:reason :not-found})))
        (let [all (raw-accounts-for-provider context provider-id)
              updated (cond-> (assoc existing "updated_at" (now-iso))
                        (contains? updates :enabled) (assoc "enabled" (boolean enabled))
                        (contains? updates :label) (assoc "label" (trim-to-nil label))
                        (contains? updates :default) (assoc "default" (boolean default)))]
          (when (true? default)
            (clear-other-defaults! store opts provider-id account-id all))
          ((:put! store) k updated opts)
          (sanitize-account updated))))))

(defn- delete-account! [context provider-id account-id]
  (let [store (lookup :secrets/store)
        opts (secrets-opts context)
        k (secret-key-for provider-id account-id)
        existing (with-store-lock
                   provider-id
                   (fn []
                     (let [rec ((:get store) k opts)]
                       (when-not (map? rec)
                         (throw (ex-info (str "Account not found: " account-id) {:reason :not-found})))
                       ((:delete! store) k opts)
                       ;; Promote next remaining account to default if the deleted one was default.
                       (when (get rec "default")
                         (when-let [next-acc (first (raw-accounts-for-provider context provider-id))]
                           ((:put! store) (secret-key-for provider-id (get next-acc "account_id"))
                                          (assoc next-acc "default" true) opts)))
                       rec)))]
    ;; Best-effort remote revocation outside the store lock so slow network calls never block store mutations.
    (when-let [revoke-url (trim-to-nil (get existing "revoke_url"))]
      (when-let [tok (or (trim-to-nil (get existing "refresh_token"))
                         (trim-to-nil (get existing "access_token")))]
        (try
          (http-bytes! {:method :post
                        :url revoke-url
                        :headers {"Content-Type" "application/x-www-form-urlencoded"}
                        :body (form-encode {:token tok})
                        :timeout-ms 8000
                        :max-bytes 65536})
          (catch Exception _ nil))))
    {:deleted true :id account-id :provider provider-id}))

;; ---- Account resolution & single-flight token refresh ----

(defn- resolve-raw-account [context provider-id selector]
  (let [accounts (filterv #(not (false? (get % "enabled")))
                          (raw-accounts-for-provider context provider-id))
        sel (trim-to-nil selector)]
    (when (empty? accounts)
      (throw (ex-info (str "No enabled " provider-id " account is connected. Connect an account in Integrations first.")
                      {:reason :unavailable :tool-status "failed"})))
    (if-not sel
      (or (first (filter #(true? (get % "default")) accounts))
          (if (= 1 (count accounts))
            (first accounts)
            (throw (ex-info (str "Multiple " provider-id " accounts are connected ("
                                 (str/join ", " (map #(or (get % "email") (get % "account_id")) accounts))
                                 "). Pass the account parameter to choose one.")
                            {:reason :bad-request :tool-status "invalid_arguments"}))))
      (let [sel-lower (str/lower-case sel)
            matches (filterv (fn [a]
                               (or (= sel-lower (some-> (get a "account_id") str/lower-case))
                                   (= sel-lower (some-> (get a "email") str/lower-case))
                                   (= sel-lower (some-> (get a "label") str/lower-case))))
                             accounts)]
        (cond
          (= 1 (count matches)) (first matches)
          (empty? matches)
          (throw (ex-info (str "No enabled " provider-id " account matches " (pr-str sel)
                               ". Connected accounts: "
                               (str/join ", " (map #(or (get % "email") (get % "account_id")) accounts)))
                          {:reason :not-found :tool-status "invalid_arguments"}))
          :else
          (throw (ex-info (str "Ambiguous " provider-id " account selector " (pr-str sel)
                               ". Specify the full email address.")
                          {:reason :bad-request :tool-status "invalid_arguments"})))))))

(def ^:private allowlisted-oauth-errors
  #{"invalid_request" "invalid_client" "invalid_grant" "unauthorized_client"
    "unsupported_grant_type" "invalid_scope" "access_denied" "server_error"
    "temporarily_unavailable" "interaction_required" "login_required"
    "consent_required" "account_selection_required" "expired_token"})

(defn- sanitize-oauth-error-code [raw-err status]
  (let [lc (when (string? raw-err) (str/lower-case (str/trim raw-err)))]
    (cond
      (contains? allowlisted-oauth-errors lc) lc
      (<= 200 (long status) 299) "invalid_token_response"
      :else (str "http_" status))))

(defn- parse-token-response [resp provider-id]
  (let [{:keys [status json]} resp]
    (when-not (and (<= 200 status 299)
                   (map? json)
                   (valid-bearer-token? (:access_token json)))
      ;; Never reflect raw token endpoint response text or malformed tokens into exceptions, events, or HTML.
      (let [err-code (sanitize-oauth-error-code (:error json) status)
            pub-msg (str "Sign-in failed (" err-code "). Please retry from Cordis.")]
        (throw (ex-info (str provider-id " token request failed (" err-code ").")
                        {:reason :unauthorized
                         :oauth-error err-code
                         :status status
                         :public-message pub-msg
                         :tool-status "failed"}))))
    (let [expires-in (let [raw (:expires_in json)]
                       (cond
                         (integer? raw) (long raw)
                         (string? raw) (or (parse-long raw) 3600)
                         :else 3600))]
      {:access-token (:access_token json)
       :refresh-token (trim-to-nil (:refresh_token json))
       :expires-at-ms (+ (now-ms) (* 1000 (max 60 expires-in)))
       :scopes (when-let [sc (trim-to-nil (:scope json))]
                 (vec (remove str/blank? (str/split sc #"\s+"))))})))

(defn- token-fresh? [rec]
  (let [tok (get rec "access_token")
        exp (get rec "expires_at_ms")]
    (and (valid-bearer-token? tok) (number? exp) (> (long exp) (+ (now-ms) token-refresh-skew-ms)))))

(defn- mark-needs-reauth-if-active! [store opts provider-id aid]
  (with-store-lock
    provider-id
    (fn []
      (let [k (secret-key-for provider-id aid)
            current ((:get store) k opts)]
        (when (and (map? current) (not (false? (get current "enabled"))))
          ((:put! store) k (assoc current "needs_reauth" true "updated_at" (now-iso)) opts))))))

(defn- refresh-account-token! [context provider-id provider-def raw-rec]
  (let [aid (get raw-rec "account_id")
        store (lookup :secrets/store)
        opts (secrets-opts context)
        cfg ((:resolve-config provider-def)
             (settings-for context)
             (cond-> {}
               (get raw-rec "cloud") (assoc :cloud (get raw-rec "cloud"))
               (get raw-rec "tenant") (assoc :tenant (get raw-rec "tenant"))))
        refresh-tok (trim-to-nil (get raw-rec "refresh_token"))
        token-url (or (trim-to-nil (get raw-rec "token_url")) (:token-url cfg))
        client-id (or (trim-to-nil (get raw-rec "client_id")) (:client-id cfg))
        client-secret (or (trim-to-nil (get raw-rec "client_secret")) (:client-secret cfg))]
    (when-not (and refresh-tok token-url client-id)
      (mark-needs-reauth-if-active! store opts provider-id aid)
      (throw (ex-info (str "Account " (or (get raw-rec "email") aid)
                           " needs to be reconnected in Integrations (missing refresh token).")
                      {:reason :unauthorized :tool-status "failed"})))
    (try
      (let [form (cond-> {:grant_type "refresh_token"
                          :refresh_token refresh-tok
                          :client_id client-id}
                   client-secret (assoc :client_secret client-secret))
            resp (http-json! {:method :post
                              :url token-url
                              :headers {"Content-Type" "application/x-www-form-urlencoded"}
                              :body (form-encode form)
                              :timeout-ms 20000})
            {:keys [access-token refresh-token expires-at-ms scopes]} (parse-token-response resp provider-id)]
        (with-store-lock
          provider-id
          (fn []
            (let [k (secret-key-for provider-id aid)
                  current (assert-account-active! ((:get store) k opts) aid)]
              ;; If another flow reconnected this account with a different fresh token while we were refreshing,
              ;; keep the newer persisted token rather than clobbering it.
              (if (and (token-fresh? current)
                       (not= (trim-to-nil (get current "refresh_token")) refresh-tok))
                {:access-token (get current "access_token")
                 :account (sanitize-account current)
                 :config cfg}
                (let [updated (cond-> (assoc current
                                             "access_token" access-token
                                             "expires_at_ms" expires-at-ms
                                             "needs_reauth" false
                                             "updated_at" (now-iso))
                                refresh-token (assoc "refresh_token" refresh-token)
                                (seq scopes) (assoc "scopes" scopes))]
                  ((:put! store) k updated opts)
                  {:access-token access-token
                   :account (sanitize-account updated)
                   :config cfg}))))))
      (catch clojure.lang.ExceptionInfo e
        (when (#{"invalid_grant" "invalid_client" "unauthorized_client"} (:oauth-error (ex-data e)))
          (mark-needs-reauth-if-active! store opts provider-id aid))
        (throw e)))))

(defn- ensure-account-token!
  "Ensure a fresh access token for already-resolved raw account `raw` (or exact `aid`).
  Refreshes expired or stale tokens under a single-flight per-account lock using exact
  provider + account ID lookup (never fuzzy alias re-selection)."
  [context provider-def raw {:keys [force-refresh? stale-token]}]
  (let [provider-id (:id provider-def)
        aid (get raw "account_id")
        resolve-cfg (fn [rec]
                      ((:resolve-config provider-def)
                       (settings-for context)
                       (cond-> {}
                         (get rec "cloud") (assoc :cloud (get rec "cloud"))
                         (get rec "tenant") (assoc :tenant (get rec "tenant")))))]
    (if (and (not force-refresh?) (token-fresh? raw))
      {:access-token (get raw "access_token")
       :account (sanitize-account raw)
       :config (resolve-cfg raw)}
      (locking (refresh-lock-for provider-id aid)
        (let [latest (assert-account-active!
                       (with-store-lock
                         provider-id
                         #((:get (lookup :secrets/store)) (secret-key-for provider-id aid) (secrets-opts context)))
                       aid)]
          (if (and (token-fresh? latest)
                   (or (not force-refresh?)
                       (and stale-token (not= stale-token (get latest "access_token")))))
            {:access-token (get latest "access_token")
             :account (sanitize-account latest)
             :config (resolve-cfg latest)}
            (refresh-account-token! context provider-id provider-def latest)))))))

(defn- access-token-by-id!
  "Refresh or retrieve an access token by EXACT provider and stored `account-id`
  without fuzzy selector fallback, failing if that exact account was deleted or disabled."
  [context provider-kw exact-aid opts]
  (let [[_ provider-def] (require-provider! provider-kw {:tool-status "failed"})
        provider-id (:id provider-def)
        raw (assert-account-active!
              (with-store-lock
                provider-id
                #((:get (lookup :secrets/store)) (secret-key-for provider-id exact-aid) (secrets-opts context)))
              exact-aid)]
    (ensure-account-token! context provider-def raw opts)))

(defn- access-token!
  "Resolve an enabled account for `provider-kw` and optional `selector`, returning
  {:access-token str :account sanitized-map :config provider-config}. Automatically
  refreshes expired tokens under a single-flight per-account lock.
  Optional `opts`: {:force-refresh? bool :stale-token str}."
  ([context provider-kw selector]
   (access-token! context provider-kw selector nil))
  ([context provider-kw selector opts]
   (let [[_ provider-def] (require-provider! provider-kw {:tool-status "failed"})
         raw (resolve-raw-account context (:id provider-def) selector)]
     (ensure-account-token! context provider-def raw opts))))

(defn- make-pinned-401-runner
  "Single exact-account 401 refresh + retry engine shared by `open-session!` and
  `auth-request-with-retry!`. Pins the resolved account ID so a 401 refresh can never
  switch accounts under label/email collision."
  [context provider-kw auth1]
  (let [auth-ref (atom auth1)
        aid (get-in auth1 [:account :id])]
    {:auth-ref auth-ref
     :run! (fn [send-fn]
             (let [cur @auth-ref
                   tok1 (:access-token cur)
                   resp1 (send-fn tok1 cur)]
               (if (not= 401 (:status resp1))
                 resp1
                 (let [auth2 (access-token-by-id! context provider-kw aid
                                                  {:force-refresh? true :stale-token tok1})]
                   (reset! auth-ref auth2)
                   (send-fn (:access-token auth2) auth2)))))}))

(defn- with-bearer [req-opts tok]
  (when-not (valid-bearer-token? tok)
    (throw (ex-info "Stored OAuth access token is malformed; reconnect the account."
                    {:reason :unauthorized :tool-status "failed"})))
  (update req-opts :headers #(merge {"Authorization" (str "Bearer " tok)} %)))

(defn- open-session!
  "Resolve and pin an enabled account + provider config for `provider-kw` and optional
  `selector`, returning {:account :config :request-with-retry! :http-json! :http-bytes! :json!}.
  All request helpers reuse the pinned exact account ID and perform at most ONE forced
  refresh + retry on HTTP 401."
  [context provider-kw selector]
  (let [[_ provider-def] (require-provider! provider-kw {:tool-status "failed"})
        provider-label (or (:api-label provider-def) (:label provider-def) (name provider-kw))
        auth1 (access-token! context provider-kw selector)
        {:keys [run!]} (make-pinned-401-runner context provider-kw auth1)
        request-with-retry! (fn [send-fn] (run! (fn [tok _] (send-fn tok))))
        sess-http-json! (fn [req-opts]
                          (request-with-retry! #(http-json! (with-bearer req-opts %))))
        sess-http-bytes! (fn [req-opts]
                           (request-with-retry! #(http-bytes! (with-bearer req-opts %))))]
    {:context context
     :account (:account auth1)
     :config (:config auth1)
     :request-with-retry! request-with-retry!
     :http-json! sess-http-json!
     :http-bytes! sess-http-bytes!
     :json! (fn [method url {:keys [headers json-body stopped? max-bytes allow-empty?]}]
              (let [{:keys [status json text]}
                    (sess-http-json! (cond-> {:method method :url url
                                              :headers headers :json-body json-body
                                              :stopped? stopped?}
                                       max-bytes (assoc :max-bytes max-bytes)))]
                (when-not (<= 200 status 299)
                  (throw (ex-info (str provider-label " error (" status "): "
                                       (api-error-message provider-label status json text))
                                  {:status status :tool-status "failed"})))
                (if (and allow-empty? (str/blank? text))
                  nil
                  (do
                    (when-not (map? json)
                      (throw (ex-info (str provider-label " returned invalid or unsupported JSON response")
                                      {:status status :tool-status "failed"})))
                    json))))}))

(defn- auth-request-with-retry!
  "Execute `(request-fn access-token auth-info)` for an integration provider account.
  If the response map has `:status 401`, force-refreshes the EXACT pinned account ONCE
  and retries `(request-fn new-access-token auth-info2)`. Never retries more than once."
  [context provider-kw selector request-fn]
  (let [auth1 (access-token! context provider-kw selector)
        {:keys [run!]} (make-pinned-401-runner context provider-kw auth1)]
    (run! request-fn)))

(defn- auth-http-json! [context provider-kw selector req-opts]
  ((:http-json! (open-session! context provider-kw selector)) req-opts))

(defn- auth-http-bytes! [context provider-kw selector req-opts]
  ((:http-bytes! (open-session! context provider-kw selector)) req-opts))

;; ---- Ephemeral Loopback OAuth 2.0 + PKCE Flow ----

(defn- callback-html [ok? title detail]
  (let [light-status (if ok? "#2f7d4f" "#b3352c")
        light-halo   (if ok? "rgba(47,125,79,.2)" "rgba(179,53,44,.2)")
        dark-status  (if ok? "#7cc596" "#f08a80")
        dark-halo    (if ok? "rgba(124,197,150,.22)" "rgba(240,138,128,.22)")]
    (str "<!doctype html><html><head><meta charset=\"utf-8\">"
         "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
         "<title>" (escape-html title) "</title>"
         "<style>:root{color-scheme:light dark;--bg:#ffffff;--ink:#141413;--muted:#6e6e69;"
         "--paper-shadow:0 1px 2px rgba(20,20,19,.06),0 4px 16px rgba(20,20,19,.07);"
         "--status:" light-status ";--status-halo:" light-halo ";}"
         "@media(prefers-color-scheme:dark){:root{--bg:#131312;--ink:#f1f1ee;--muted:#9c9c96;"
         "--paper-shadow:0 0 0 1px rgba(255,255,255,.07),0 6px 18px rgba(0,0,0,.42);"
         "--status:" dark-status ";--status-halo:" dark-halo ";}}"
         "*{box-sizing:border-box;}"
         "body{margin:0;min-height:100vh;display:grid;place-items:center;padding:24px;"
         "background:var(--bg);color:var(--ink);"
         "font:14px/1.55 'Inter',system-ui,-apple-system,'Segoe UI',Helvetica,Arial,sans-serif;"
         "-webkit-font-smoothing:antialiased;}"
         ".card{width:min(460px,100%);background:var(--bg);border-radius:14px;"
         "padding:26px 28px;box-shadow:var(--paper-shadow);}"
         ".head{display:flex;align-items:center;gap:10px;margin:0 0 10px;}"
         ".dot{width:8px;height:8px;border-radius:50%;flex:none;"
         "background:var(--status);box-shadow:0 0 0 3px var(--status-halo);}"
         "h1{margin:0;font:500 22px/1.2 'Newsreader','Iowan Old Style',Georgia,serif;"
         "letter-spacing:-.012em;color:var(--status);}"
         "p{margin:0;color:var(--muted);}</style></head>"
         "<body><div class=\"card\"><div class=\"head\"><span class=\"dot\" aria-hidden=\"true\"></span>"
         "<h1>" (escape-html title) "</h1></div><p>" (escape-html detail) "</p></div></body></html>")))

(defn- send-html! [^HttpExchange ex ^long status ^String html]
  (let [bs (.getBytes html StandardCharsets/UTF_8)
        hdrs (.getResponseHeaders ex)]
    (.set hdrs "Content-Type" "text/html; charset=utf-8")
    (.set hdrs "Cache-Control" "no-store")
    (.set hdrs "Referrer-Policy" "no-referrer")
    (.set hdrs "X-Frame-Options" "DENY")
    (.set hdrs "X-Content-Type-Options" "nosniff")
    (.set hdrs "Content-Security-Policy" "default-src 'none'; style-src 'unsafe-inline'")
    (.sendResponseHeaders ex (int status) (alength bs))
    (with-open [out (.getResponseBody ex)]
      (.write out bs))))

(defn- flow-matches-provider? [entry expected-provider-id]
  (and entry (or (nil? expected-provider-id)
                 (= expected-provider-id (:provider entry)))))

(defn- safe-send-html! [^HttpExchange ex ^long status ^String html]
  (try
    (send-html! ex status html)
    (catch Throwable _
      (try (.close ex) (catch Throwable _ nil)))))

(defn- close-oauth-resources! [{:keys [timer http exec]}]
  (when-let [c (:cancel! timer)] (try (c false) (catch Throwable _ nil)))
  (when http (try (.stop ^HttpServer http 0) (catch Throwable _ nil)))
  ;; Use shutdownNow so stalled callback persistence threads are interrupted on hard-close/teardown
  ;; instead of accumulating unboundedly after slots are released.
  (when exec (try (.shutdownNow ^java.util.concurrent.ExecutorService exec) (catch Throwable _ nil))))

(defn- release-flow-capacity!
  "Free capacity slot (`:active-flow-ids`) immediately on terminal transition while keeping
  the controller registered in `:flows` until its HTTP server & executor finish closing."
  [flow-id expected-entry]
  (try
    ((:with-resource state-res)
     (fn [cell]
       (swap! cell (fn [s]
                     (if (identical? (get-in s [:flows flow-id]) expected-entry)
                       (update s :active-flow-ids disj flow-id)
                       s)))))
    (catch Throwable _ nil)))

(defn- begin-persisting-flow!
  "Atomically transfer `flow-id` from `:active-flow-ids` to `:persisting-flow-ids`
  so listener capacity is released while total outstanding persistence remains bounded
  until `store-account!` actually exits."
  [flow-id expected-entry]
  (try
    ((:with-resource state-res)
     (fn [cell]
       (let [[_ after]
             (swap-vals! cell
                         (fn [s]
                           (if (and (identical? (get-in s [:flows flow-id]) expected-entry)
                                    (< (count (:persisting-flow-ids s)) max-active-flows))
                             (-> s
                                 (update :active-flow-ids disj flow-id)
                                 (update :persisting-flow-ids conj flow-id))
                             s)))]
         (contains? (:persisting-flow-ids after) flow-id))))
    (catch Throwable _ false)))

(defn- end-persisting-flow!
  "Release `flow-id` from `:persisting-flow-ids` once account persistence has exited."
  [flow-id]
  (try
    ((:with-resource state-res)
     (fn [cell]
       (swap! cell update :persisting-flow-ids disj flow-id)))
    (catch Throwable _ nil)))

(defn- detach-flow-entry!
  "Atomically remove `flow-id` from both `:flows` and `:active-flow-ids` after close."
  [flow-id expected-entry]
  (try
    ((:with-resource state-res)
     (fn [cell]
       (swap! cell (fn [s]
                     (if (identical? (get-in s [:flows flow-id]) expected-entry)
                       (-> s
                           (update :flows dissoc flow-id)
                           (update :active-flow-ids disj flow-id))
                       s)))))
    (catch Throwable _ nil)))

(defn- make-oauth-controller
  "Lock-free single lifecycle owner for an ephemeral loopback OAuth flow.
  Phases: :starting -> :open -> :exchanging -> :committing -> (:committed | :failed | :cancelled | :timed-out).
  All transitions and resource detaches use atomic swap-vals! (never holding a lock across
  I/O or account persistence, so expiry/cleanup timers never block on slow work)."
  [flow-id provider-id]
  (let [state (atom {:phase :starting :stopped? false :http nil :exec nil :timer nil})
        detach-and-close! (fn []
                            (let [[old _] (swap-vals! state assoc :stopped? true :http nil :exec nil :timer nil)]
                              (close-oauth-resources! (select-keys old [:timer :http :exec]))))
        transition! (fn [allowed next-phase]
                      (let [[old new]
                            (swap-vals! state (fn [s]
                                                (if (contains? allowed (:phase s))
                                                  (assoc s :phase next-phase)
                                                  s)))]
                        (and (contains? allowed (:phase old))
                             (= next-phase (:phase new)))))
        ctrl-ref (atom nil)
        release-slot! (fn []
                        (when-let [e @ctrl-ref] (release-flow-capacity! flow-id e)))
        cleanup! (fn []
                   (detach-and-close!)
                   (when-let [e @ctrl-ref] (detach-flow-entry! flow-id e)))
        entry {:flow-id flow-id
               :provider provider-id
               :state state
               :attach! (fn [slot res]
                          (let [[old _] (swap-vals! state (fn [s] (if (:stopped? s) s (assoc s slot res))))]
                            (when (:stopped? old)
                              (close-oauth-resources! {slot res}))))
               :start-open! (fn [^HttpServer http]
                              (let [[old new]
                                    (swap-vals! state (fn [s]
                                                        (if (and (= :starting (:phase s)) (not (:stopped? s)))
                                                          (assoc s :phase :open)
                                                          s)))]
                                (when (and (= :starting (:phase old)) (= :open (:phase new)))
                                  (try
                                    (.start http)
                                    true
                                    (catch Throwable t
                                      (detach-and-close!)
                                      (throw t))))))
               :transition! transition!
               :release-slot! release-slot!
               :stop! detach-and-close!
               :cleanup! cleanup!
               :cancel! #(boolean (transition! #{:starting :open :exchanging} :cancelled))
               :on-event (fn [_]
                           (transition! #{:starting :open :exchanging} :cancelled)
                           (detach-and-close!))}]
    (reset! ctrl-ref entry)
    entry))

(defn- close-flow!
  "Cancel an in-progress OAuth flow (optionally scoped to `expected-provider-id`).
  Returns true iff the flow was cancelled before committing an account, nil otherwise."
  ([flow-id] (close-flow! flow-id nil))
  ([flow-id expected-provider-id]
   (let [entry ((:with-resource state-res)
                (fn [cell]
                  (let [e (when (not= flow-id ::event-pool) (get-in @cell [:flows flow-id]))]
                    (when (flow-matches-provider? e expected-provider-id) e))))]
     (when (and entry ((:cancel! entry)))
       ((:cleanup! entry))
       true))))

(defn- make-oauth-callback-handler
  [{:keys [context store provider-id provider-def cfg opts ctrl flow-id
           callback-path state-tok code-verifier redirect-uri scopes]}]
  (let [{:keys [state transition! release-slot! cleanup!]} ctrl
        schedule-cleanup!
        (fn [^long delay-ms]
          (let [run-clean! (fn [] (try (cleanup!) (catch Throwable _ nil)))]
            (try
              ((:schedule-once-leased! scheduler-res) delay-ms run-clean!)
              (catch Throwable _
                ;; Fallback only if scheduler is already closed during plugin shutdown.
                (run-clean!)))))
        arm-terminal-cleanup!
        (fn []
          ;; Release capacity slot immediately (keeping controller in :flows for teardown!)
          ;; and arm an independent 1500ms hard close deadline.
          (release-slot!)
          (schedule-cleanup! 1500))
        finish-error!
        (fn [^HttpExchange ex status msg]
          (let [won? (transition! #{:exchanging :committing} :failed)]
            (when won?
              (arm-terminal-cleanup!)
              (publish-event-async! context store
                                    {:type "integration.error"
                                     :payload {:provider provider-id :flow_id flow-id :message msg}}))
            (safe-send-html! ex status (callback-html false "Sign-in failed" msg))))]
    (fn [^HttpExchange ex]
      (try
        (let [method (str/upper-case (.getRequestMethod ex))
              uri (.getRequestURI ex)
              path (or (.getRawPath uri) "/")
              params (parse-query-string (.getRawQuery uri))]
          (cond
            (not= "GET" method)
            (safe-send-html! ex 405 (callback-html false "Method not allowed" "Expected GET callback."))

            (not= callback-path path)
            (safe-send-html! ex 404 (callback-html false "Not found" "Unknown callback path."))

            (not (constant-time-eq? state-tok (get params "state")))
            (safe-send-html! ex 400 (callback-html false "Invalid state" "OAuth state mismatch. Please retry from Cordis."))

            :else
            (let [[old-s new-s] (swap-vals! state (fn [s]
                                                    (if (= :open (:phase s))
                                                      (assoc s :phase :exchanging)
                                                      s)))
                  prev-phase (:phase old-s)]
              (if-not (and (= :open prev-phase) (= :exchanging (:phase new-s)))
                (if (#{:cancelled :timed-out} prev-phase)
                  (safe-send-html! ex 410 (callback-html false "Sign-in cancelled" "This sign-in flow was cancelled or expired. Please retry from Cordis."))
                  (safe-send-html! ex 200 (callback-html true "Already completed" "You may close this tab and return to Cordis.")))
                (try
                  (cond
                    (not-empty (get params "error"))
                    (let [err-code (sanitize-oauth-error-code (get params "error") 400)]
                      (finish-error! ex 400 (str "Authorization declined (" err-code ").")))

                    (str/blank? (get params "code"))
                    (finish-error! ex 400 "Authorization code missing from callback.")

                    :else
                    (try
                      (let [form (cond-> {:grant_type "authorization_code"
                                          :code (get params "code")
                                          :redirect_uri redirect-uri
                                          :client_id (:client-id cfg)
                                          :code_verifier code-verifier}
                                   (:client-secret cfg) (assoc :client_secret (:client-secret cfg)))
                            tok-resp (http-json! {:method :post :url (:token-url cfg)
                                                  :headers {"Content-Type" "application/x-www-form-urlencoded"}
                                                  :body (form-encode form) :timeout-ms 20000})
                            {:keys [access-token refresh-token expires-at-ms] granted-scopes :scopes}
                            (parse-token-response tok-resp provider-id)
                            profile ((:fetch-profile provider-def) http-json! access-token cfg)
                            committed-account
                            (when (transition! #{:exchanging} :committing)
                              ;; Transfer slot from :active-flow-ids -> :persisting-flow-ids BEFORE
                              ;; persistence and arm the 1500ms hard-close deadline so a stalled
                              ;; secrets write cannot retain the loopback listener OR accumulate
                              ;; unbounded callback threads across flows.
                              (when-not (begin-persisting-flow! flow-id ctrl)
                                (throw (ex-info "Too many OAuth account saves in progress."
                                                {:reason :unavailable
                                                 :public-message "Too many sign-ins are saving right now. Please retry shortly."})))
                              (try
                                (schedule-cleanup! 1500)
                                (let [acc (store-account!
                                            context provider-id
                                            {:account-id (:account-id profile)
                                             :email (:email profile)
                                             :display-name (:display-name profile)
                                             :label (:label opts)
                                             :scopes (or (seq granted-scopes) scopes)
                                             :cloud (:cloud cfg)
                                             :tenant (:tenant cfg)
                                             :access-token access-token
                                             :refresh-token refresh-token
                                             :expires-at-ms expires-at-ms
                                             :client-id (:client-id cfg)
                                             :client-secret (:client-secret cfg)
                                             :token-url (:token-url cfg)
                                             :revoke-url (:revoke-url cfg)}
                                            {:abort? #(boolean (:stopped? @state))})]
                                  (transition! #{:committing} :committed)
                                  acc)
                                (finally
                                  (end-persisting-flow! flow-id))))]
                        (if committed-account
                          (do
                            (publish-event-async! context store
                                                  {:type "integration.connected"
                                                   :payload {:provider provider-id :flow_id flow-id :account committed-account}})
                            (safe-send-html!
                              ex 200
                              (callback-html true
                                             (str "Connected to " (:label provider-def))
                                             (str "Signed in as " (or (:email committed-account) (:id committed-account))
                                                  ". You may close this browser tab and return to Cordis."))))
                          (safe-send-html!
                            ex 410
                            (callback-html false "Sign-in cancelled"
                                           "This sign-in flow was cancelled or expired before completion."))))
                      (catch Exception e
                        (finish-error! ex 502 (or (:public-message (ex-data e))
                                                  "Token exchange failed. Please retry from Cordis.")))))
                  (finally
                    (schedule-cleanup! 50)))))))
        (catch Throwable _
          (try (.close ex) (catch Exception _)))))))

(defn- start-oauth-flow! [context store provider-id-or-kw opts]
  (let [[_ provider-def] (require-provider! provider-id-or-kw)
        provider-id (:id provider-def)
        opts (if (and (map? opts) (some? (:tenant opts)))
               (assoc opts :tenant (validate-tenant! (:tenant opts)))
               (or opts {}))
        cfg ((:resolve-config provider-def) (settings-for context) opts)]
    (when-not (:configured? cfg)
      (throw (ex-info (or (:missing-config-hint cfg)
                          (str (:label provider-def) " OAuth client is not configured."))
                      {:reason :bad-request :provider provider-id})))
    (let [flow-id (str (UUID/randomUUID))
          ctrl (make-oauth-controller flow-id provider-id)
          reserved? ((:with-resource state-res)
                     (fn [cell]
                       (let [[_ after]
                             (swap-vals! cell
                                         (fn [s]
                                           (if (< (+ (count (:active-flow-ids s))
                                                     (count (:persisting-flow-ids s)))
                                                  max-active-flows)
                                             (-> s
                                                 (assoc-in [:flows flow-id] ctrl)
                                                 (update :active-flow-ids conj flow-id))
                                             s)))]
                         (identical? (get-in after [:flows flow-id]) ctrl))))]
      (when-not reserved?
        (throw (ex-info "Too many in-progress OAuth sign-in flows. Close or cancel an existing sign-in first."
                        {:reason :unavailable})))
      (try
        (let [state-tok (random-b64url 32)
              code-verifier (random-b64url 48)
              loopback-host (or (:loopback-host provider-def) "127.0.0.1")
              callback-path (or (:callback-path provider-def) "/callback")
              ^HttpServer http (HttpServer/create (InetSocketAddress. (InetAddress/getByName "127.0.0.1") 0) 4)
              _ ((:attach! ctrl) :http http)
              port (.getPort (.getAddress http))
              redirect-uri (str "http://" loopback-host ":" port callback-path)
              scopes (vec (or (seq (:scopes cfg)) (:default-scopes provider-def)))
              auth-url (str (:auth-url cfg)
                            (if (str/includes? (:auth-url cfg) "?") "&" "?")
                            (form-encode (merge {:client_id (:client-id cfg)
                                                 :redirect_uri redirect-uri
                                                 :response_type "code"
                                                 :scope (str/join " " scopes)
                                                 :state state-tok
                                                 :code_challenge (sha256-b64url code-verifier)
                                                 :code_challenge_method "S256"}
                                                (:extra-auth-params cfg))))
              executor (Executors/newSingleThreadExecutor
                         (reify ThreadFactory
                           (newThread [_ r]
                             (doto (Thread. ^Runnable r (str "cordis-oauth-callback-" flow-id))
                               (.setDaemon true)))))
              _ ((:attach! ctrl) :exec executor)
              handler (make-oauth-callback-handler
                        {:context context :store store :provider-id provider-id
                         :provider-def provider-def :cfg cfg :opts opts :ctrl ctrl
                         :flow-id flow-id :callback-path callback-path
                         :state-tok state-tok :code-verifier code-verifier
                         :redirect-uri redirect-uri :scopes scopes})
              _ (.createContext http "/" (reify HttpHandler (handle [_ ex] (handler ex))))
              _ (.setExecutor http executor)
              ttl-ms (long (or (:flow-ttl-ms opts) default-flow-ttl-ms))
              timer-task ((:schedule-once-leased! scheduler-res)
                          ttl-ms
                          (fn []
                            ;; ONLY the winner of :timed-out detaches resources and publishes error;
                            ;; losing timers must NEVER tear down a committed callback mid-response!
                            (when ((:transition! ctrl) #{:starting :open :exchanging} :timed-out)
                              ((:cleanup! ctrl))
                              (publish-event-async! context store
                                                    {:type "integration.error"
                                                     :payload {:provider provider-id
                                                               :flow_id flow-id
                                                               :message "Sign-in timed out."}}))))]
          ((:attach! ctrl) :timer timer-task)
          (when-not ((:start-open! ctrl) http)
            ((:cleanup! ctrl))
            (throw (ex-info "OAuth sign-in flow expired or was cancelled before startup completed."
                            {:reason :unavailable :flow-id flow-id :provider provider-id})))
          {:flow_id flow-id
           :provider provider-id
           :auth_url auth-url
           :redirect_uri redirect-uri
           :expires_in_seconds (quot ttl-ms 1000)})
        (catch Throwable t
          ((:cleanup! ctrl))
          (throw t))))))

;; ---- HTTP Route Handlers ----

(defn- list-integrations-view [context]
  (let [settings (settings-for context)
        ps (providers-map)]
    {:providers
     (mapv (fn [[_ p]]
             (let [cfg ((:resolve-config p) settings {})]
               {:id (:id p)
                :label (:label p)
                :description (or (:description p) "")
                :configured (boolean (:configured? cfg))
                :missing_config_hint (when-not (:configured? cfg) (:missing-config-hint cfg))
                :cloud (:cloud cfg)
                :tenant (:tenant cfg)
                :clouds (when-let [cs (:clouds p)] (vec cs))
                :accounts (list-accounts context (:id p))}))
           (sort-by (fn [[_ p]] (:id p)) ps))}))

(defn- integration-routes []
  (let [h (fn [k] (get (lookup :server/helpers) k))]
    [{:method :get :path "/v1/integrations" :scope :client
      :handler (fn [{:keys [context]}]
                 ((h :json-response) 200 (list-integrations-view context)))}
     {:method :post :path "/v1/integrations/:provider/connect" :scope :client
      :handler (fn [{:keys [context path-params auth] :as req}]
                 (let [body ((h :parse-json-body) req)
                       store (try ((h :resolve-store) req) (catch Exception _ nil))
                       admin? (= :admin (:scope auth))]
                   (when (and (not admin?)
                              (or (contains? body :client_id)
                                  (contains? body :client_secret)))
                     (throw (ex-info "Client-scoped requests cannot override OAuth client credentials"
                                     {:reason :forbidden})))
                   (let [opts (cond-> {}
                                (string? (:label body)) (assoc :label (:label body))
                                (string? (:cloud body)) (assoc :cloud (:cloud body))
                                (and (contains? body :tenant) (some? (:tenant body))) (assoc :tenant (:tenant body))
                                (and admin? (string? (:client_id body))) (assoc :client-id (:client_id body))
                                (and admin? (string? (:client_secret body))) (assoc :client-secret (:client_secret body)))]
                     ((h :json-response) 200 (start-oauth-flow! context store (:provider path-params) opts)))))}
     {:method :delete :path "/v1/integrations/:provider/flows/:flow_id" :scope :client
      :handler (fn [{:keys [path-params]}]
                 (let [[_ p] (require-provider! (:provider path-params))
                       closed? (boolean (close-flow! (:flow_id path-params) (:id p)))]
                   ((h :json-response) 200 {:cancelled closed? :flow_id (:flow_id path-params)})))}
     {:method :patch :path "/v1/integrations/:provider/accounts/:id" :scope :client
      :handler (fn [{:keys [context path-params] :as req}]
                 (let [[_ p] (require-provider! (:provider path-params))
                       body ((h :parse-json-body) req)
                       store (try ((h :resolve-store) req) (catch Exception _ nil))
                       _ (when (and (contains? body :enabled) (not (boolean? (:enabled body))))
                           (throw (ex-info "Expected a boolean for enabled" {:reason :bad-request})))
                       _ (when (and (contains? body :default) (not (boolean? (:default body))))
                           (throw (ex-info "Expected a boolean for default" {:reason :bad-request})))
                       _ (when (and (contains? body :label) (some? (:label body)) (not (string? (:label body))))
                           (throw (ex-info "Expected a string or null for label" {:reason :bad-request})))
                       updates (cond-> {}
                                 (contains? body :enabled) (assoc :enabled (:enabled body))
                                 (contains? body :label) (assoc :label (:label body))
                                 (contains? body :default) (assoc :default (:default body)))
                       acc (update-account-metadata! context (:id p) (:id path-params) updates)]
                   (publish-event! context store
                                   {:type "integration.updated"
                                    :payload {:provider (:id p) :account acc}})
                   ((h :json-response) 200 {:account acc})))}
     {:method :delete :path "/v1/integrations/:provider/accounts/:id" :scope :client
      :handler (fn [{:keys [context path-params] :as req}]
                 (let [[_ p] (require-provider! (:provider path-params))
                       store (try ((h :resolve-store) req) (catch Exception _ nil))
                       res (delete-account! context (:id p) (:id path-params))]
                   (publish-event! context store
                                   {:type "integration.disconnected"
                                    :payload {:provider (:id p) :id (:id path-params)}})
                   ((h :json-response) 200 res)))}]))

(def ^:private tokens-api
  {:list-accounts list-accounts
   :enabled-accounts enabled-accounts
   :access-token! access-token!
   :open-session! open-session!
   :validate-tenant! validate-tenant!
   :store-account! store-account!
   :update-account-metadata! update-account-metadata!
   :delete-account! delete-account!
   :start-oauth-flow! start-oauth-flow!
   :close-flow! close-flow!
   :http-json! http-json!
   :http-bytes! http-bytes!
   :auth-request-with-retry! auth-request-with-retry!
   :auth-http-json! auth-http-json!
   :auth-http-bytes! auth-http-bytes!
   :url-encode url-encode
   :url-path-encode url-path-encode
   :form-encode form-encode
   :query-string query-string
   :ok-json ok-json
   :ok-imported ok-imported
   :api-error-message api-error-message
   :decode-error-message decode-error-message
   :decode-base64-bounded decode-base64-bounded
   :format-connected-accounts format-connected-accounts
   :make-answer-annotations make-answer-annotations
   :clip-str clip-str
   :sanitize-filename sanitize-filename
   :strip-html strip-html
   :check-workspace-attachments-size! check-workspace-attachments-size!
   :read-workspace-attachment read-workspace-attachment})

{:requires #{:json/read-untrusted :json/write :settings/get :secrets/store :llm/optional-entrypoint}
 :resources {:integrations.core/http-client {:adapter :http-client
                                             :config {:connect-timeout-ms 15000
                                                      :follow-redirects :never}}
             :integrations.core/scheduler {:adapter :scheduler
                                           :config {:threads 1
                                                    :name-prefix "Cordis OAuth expiry"}}
             :integrations.core/state {:adapter :state-cell
                                       :overlap :overlap-allowed
                                       :config {:init-fn (fn []
                                                           (let [pool (make-bounded-event-pool)]
                                                             {:flows {::event-pool {:on-event (fn [_]
                                                                                                (try (.shutdownNow pool)
                                                                                                     (catch Throwable _ nil)))}}
                                                              :event-pool pool
                                                              :active-flow-ids #{}
                                                              :persisting-flow-ids #{}
                                                              :refresh-locks (ConcurrentHashMap.)
                                                              :store-locks (ConcurrentHashMap.)}))
                                                :close-event :close
                                                :close-notify-key :flows}}}
 :provides {:integrations/providers {}
            :integrations/tokens tokens-api}
 :options {:integrations/providers {:ownership :disjoint
                                    :entry-accepts? valid-provider-entry?
                                    :accepts? valid-providers-map?}
           :integrations/tokens {:accepts? map?}}
 :children [{:requires #{:server/routes :server/helpers}
             :extends {:server/routes {:conj (integration-routes)}}}
            {:requires #{:web/extensions}
             :extends {:web/extensions
                       {:assoc-unique [:cordis-integrations
                                       {:id "cordis-integrations"
                                        :order 15
                                        :root (.getCanonicalPath plugin-dir)
                                        :scripts ["integrations.js"]
                                        :styles ["integrations.css"]}]}}}]}
