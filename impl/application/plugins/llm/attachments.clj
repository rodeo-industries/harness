;; Global concrete workspace file manager: direct uploads with human-readable
;; relative paths, case-insensitive collision suffixing, lazy indexing of files
;; written directly on disk, symlink-free containment, and global content streaming.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.fs :as fs]
         '[cordis.workspace :as workspace])
(import '[java.io ByteArrayInputStream IOException InputStream OutputStream]
        '[java.net URI]
        '[java.net.http HttpClient HttpHeaders HttpRequest HttpRequest$BodyPublishers HttpResponse HttpResponse$BodyHandlers]
        '[java.nio.file CopyOption FileAlreadyExistsException
                        Files LinkOption NoSuchFileException OpenOption Path StandardCopyOption StandardOpenOption]
        '[java.security MessageDigest]
        '[java.sql SQLException]
        '[java.time Duration Instant]
        '[java.util Base64 HexFormat Locale UUID])

(def ^:private lookup (cordis/current-lookup))
(def ^:private host-config (cordis/current-host-config))
(def ^:private host-workspace-root (:workspace/root host-config))
(def ^:private lock-stripes 256)
(defn- shared-runtime-cell [sym init-fn]
  (let [v (intern (create-ns 'cordis.llm.runtime-state) sym)]
    (alter-var-root v (fn [cur]
                        (if (or (nil? cur) (instance? clojure.lang.Var$Unbound cur))
                          (init-fn)
                          cur)))
    @v))

(def ^:private ^"[Ljava.lang.Object;" path-lock-stripes
  (shared-runtime-cell 'attachments-path-locks (fn [] (object-array (repeatedly lock-stripes #(Object.))))))

(def ^:private ^ThreadLocal import-scope-tl
  (shared-runtime-cell 'attachments-import-scope #(ThreadLocal.)))

(def ^:private ^ThreadLocal active-path-baselines-tl
  (shared-runtime-cell 'attachments-path-baselines #(ThreadLocal.)))

(def ^:private rollback-alias-state
  (shared-runtime-cell 'attachments-rollback-state
                       #(atom {:aliases {} :pending-invalidations {} :materialized-gens {}})))

(def ^:private http-client-res (cordis/current-resource :llm.attachments/http-client))
(defn- optional-entrypoint [ctx k] ((lookup :llm/optional-entrypoint) ctx k))

(def ^:private ^"[Ljava.nio.file.LinkOption;" no-links-arr
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
(def ^:private ^"[Ljava.nio.file.CopyOption;" empty-copy-opts
  (make-array CopyOption 0))
(def ^:private ^"[Ljava.nio.file.OpenOption;" write-nofollow-opts
  (into-array OpenOption [StandardOpenOption/WRITE LinkOption/NOFOLLOW_LINKS]))
(def ^:private ^"[Ljava.nio.file.OpenOption;" read-nofollow-opts
  (into-array OpenOption [StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS]))
(def ^:private default-max-bytes (* 100 1024 1024))
(def ^:private default-max-video-bytes (* 4 1024 1024 1024))
(def ^:private default-max-recovery-bytes (* 64 1024 1024 1024))
(def ^:private max-recovery-ceiling (* 64 1024 1024 1024))
(def ^:private max-publish-retries 32)

(def ^:private video-extensions
  #{"mp4" "mov" "m4v" "webm" "mkv" "avi" "wmv" "mts" "m2ts"})

(def ^:private content-types
  {"pdf" "application/pdf"
   "docx" "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
   "doc" "application/msword"
   "rtf" "application/rtf"
   "odt" "application/vnd.oasis.opendocument.text"
   "xlsx" "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
   "xls" "application/vnd.ms-excel"
   "ods" "application/vnd.oasis.opendocument.spreadsheet"
   "pptx" "application/vnd.openxmlformats-officedocument.presentationml.presentation"
   "odp" "application/vnd.oasis.opendocument.presentation"
   "png" "image/png"
   "jpg" "image/jpeg"
   "jpeg" "image/jpeg"
   "jfif" "image/jpeg"
   "gif" "image/gif"
   "webp" "image/webp"
   "tif" "image/tiff"
   "tiff" "image/tiff"
   "bmp" "image/bmp"
   "heic" "image/heic"
   "heif" "image/heif"
   "avif" "image/avif"
   "svg" "image/svg+xml"
   "ico" "image/x-icon"
   "jp2" "image/jp2"
   "zip" "application/zip"
   "tar" "application/x-tar"
   "gz" "application/gzip"
   "tgz" "application/gzip"
   "bz2" "application/x-bzip2"
   "xz" "application/x-xz"
   "7z" "application/x-7z-compressed"
   "rar" "application/vnd.rar"
   "html" "text/html; charset=utf-8"
   "htm" "text/html; charset=utf-8"
   "mhtml" "multipart/related"
   "mht" "multipart/related"
   "eml" "message/rfc822"
   "msg" "application/vnd.ms-outlook"
   "mp4" "video/mp4"
   "mov" "video/quicktime"
   "m4v" "video/x-m4v"
   "webm" "video/webm"
   "mkv" "video/x-matroska"
   "avi" "video/x-msvideo"
   "wmv" "video/x-ms-wmv"
   "mts" "video/mp2t"
   "m2ts" "video/mp2t"
   "mp3" "audio/mpeg"
   "wav" "audio/wav"
   "m4a" "audio/mp4"
   "ogg" "audio/ogg"
   "flac" "audio/flac"
   "aac" "audio/aac"
   "txt" "text/plain; charset=utf-8"
   "md" "text/markdown; charset=utf-8"
   "markdown" "text/markdown; charset=utf-8"
   "log" "text/plain; charset=utf-8"
   "csv" "text/csv; charset=utf-8"
   "tsv" "text/tab-separated-values; charset=utf-8"
   "json" "application/json; charset=utf-8"
   "jsonl" "application/x-ndjson; charset=utf-8"
   "xml" "application/xml; charset=utf-8"
   "yaml" "text/yaml; charset=utf-8"
   "yml" "text/yaml; charset=utf-8"
   "edn" "application/edn; charset=utf-8"
   "srt" "text/plain; charset=utf-8"
   "vtt" "text/vtt; charset=utf-8"
   "sql" "text/plain; charset=utf-8"
   "ini" "text/plain; charset=utf-8"
   "cfg" "text/plain; charset=utf-8"
   "py" "text/x-python; charset=utf-8"
   "js" "text/javascript; charset=utf-8"
   "ts" "text/typescript; charset=utf-8"
   "css" "text/css; charset=utf-8"})

(defn- now-str [] (str (Instant/now)))

(defn- assert-non-surrogate-path!
  ([path] (assert-non-surrogate-path! nil path))
  ([context path]
   (when (fs/windows-os?)
     (let [helpers (or (when context (optional-entrypoint context :sandbox/helpers))
                       (try (lookup :sandbox/helpers) (catch Exception _ nil)))
           check (when (map? helpers) (:assert-non-surrogate-path! helpers))]
       (when-not (ifn? check)
         (throw (ex-info "Sandbox Windows reparse-point check unavailable"
                         {:reason :reparse-check-unavailable
                          :path (str path)})))
       (check (str path))))))

(defn- guess-content-type [filename provided]
  (if (and (string? provided)
           (not (str/blank? provided))
           (not (re-find #"[\r\n]" provided))
           (not= "application/octet-stream" (str/lower-case (str/trim provided))))
    (str/trim provided)
    (let [ext (some->> (re-find #"\.([^.]+)$" (or filename "")) second str/lower-case)
          inferred (get content-types ext)]
      (or inferred
          (when (and (string? provided) (not (str/blank? provided)) (not (re-find #"[\r\n]" provided)))
            (str/trim provided))
          "application/octet-stream"))))

(defn- video-attachment? [filename _content-type]
  (contains? video-extensions (some->> (re-find #"\.([^.]+)$" (or filename "")) second str/lower-case)))

(defn- max-upload-bytes
  ([context] (max-upload-bytes context nil nil))
  ([{ep :entrypoint-value :as context} filename content-type]
   (let [settings (try (when ep ((ep :settings/get) context)) (catch Exception _ {}))]
     (if (video-attachment? filename content-type)
       (long (or (:attachments/max-video-bytes settings) (:attachments/max-bytes settings) default-max-video-bytes))
       (long (or (:attachments/max-bytes settings) default-max-bytes))))))

(defn- max-recovery-backup-bytes
  "Dedicated bounded recovery backup ceiling, completely independent of lowered upload
  settings (`:attachments/max-bytes`) and untrusted caller-supplied metadata sizes."
  ^long [{ep :entrypoint-value :as context} _display-name _ctype]
  (let [settings (try (when ep ((ep :settings/get) context)) (catch Exception _ {}))
        configured (long (or (:attachments/max-recovery-bytes settings) default-max-recovery-bytes))
        floor (long default-max-video-bytes)]
    (Math/min (long max-recovery-ceiling)
              (Math/max floor configured))))

(defn- workspace-root
  "Return the concrete workspace root as a `java.nio.file.Path`.
  Precedence: host-config `:workspace/root` -> unmodifiable `:workspace/root` entrypoint
  -> `:workspace/root` on context -> store-adjacent concrete fallback (unit tests only).
  Mutable `:settings/get` cannot override launch `:workspace/root`."
  ^Path [context]
  (let [configured (workspace/active-workspace-root host-workspace-root context)
        raw (or configured
                (let [ep (:entrypoint-value context)
                      settings (try (when ep ((ep :settings/get) context)) (catch Exception _ {}))
                      store-path (or (:threads/path context) (:threads/path settings))]
                  (workspace/resolve-workspace-path {} {:store-path store-path})))
        ^Path p (.toPath (.getAbsoluteFile (io/file raw)))]
    (when (workspace/system-dir? p)
      (throw (ex-info (str "Refusing to use OS/system or home directory as workspace root: " p)
                      {:reason :invalid-workspace :path (str p)})))
    (when (Files/isSymbolicLink p)
      (throw (ex-info (str "Workspace root must not be a symbolic link: " p)
                      {:reason :invalid-workspace :path (str p)})))
    (if (Files/isDirectory p no-links-arr)
      (do
        (assert-non-surrogate-path! context p)
        (if (fs/windows-os?) p (.toRealPath p (make-array LinkOption 0))))
      (.toPath (io/file (workspace/ensure-workspace-root!
                          raw
                          {:assert-non-surrogate! #(assert-non-surrogate-path! context %)}))))))

(defn- hex-digest ^String [^bytes bs]
  (.formatHex (HexFormat/of) bs))

(defn- stream-to-file!
  ([^InputStream in ^Path dest ^long limit]
   (stream-to-file! in dest limit false))
  ([^InputStream in ^Path dest ^long limit compute-md5?]
   (let [^MessageDigest digest (MessageDigest/getInstance "SHA-256")
         ^MessageDigest md5 (when compute-md5? (MessageDigest/getInstance "MD5"))
         ^bytes buf (byte-array (* 256 1024))]
     (with-open [^OutputStream out (Files/newOutputStream dest write-nofollow-opts)]
       (loop [total (long 0)]
         (let [n (.read in buf)]
           (if (neg? n)
             (cond-> {:byte-size total :sha256 (hex-digest (.digest digest))}
               md5 (assoc :md5 (hex-digest (.digest md5))))
             (let [next-total (+ total n)]
               (when (> next-total limit)
                 (throw (ex-info (str "File exceeds maximum allowed size of " limit " bytes")
                                 {:reason :payload-too-large :max-bytes limit})))
               (.update digest buf 0 n)
               (when md5 (.update md5 buf 0 n))
               (.write out buf 0 n)
               (recur next-total)))))))))

(defn- hash-disk-file [^Path path]
  (let [digest (MessageDigest/getInstance "SHA-256")
        buf (byte-array (* 64 1024))]
    (with-open [in (Files/newInputStream path read-nofollow-opts)]
      (loop [total 0]
        (let [n (.read in buf)]
          (if (neg? n)
            {:byte-size total :sha256 (hex-digest (.digest digest))}
            (do
              (.update digest buf 0 n)
              (recur (+ total n)))))))))

(defn- ensure-parent-dirs!
  "Ensure intermediate parent directories for `rel-path` exist inside `root`,
  verifying no symlinks or reparse points and preserving existing Windows AppContainer ACEs."
  ^Path [context ^Path root ^String rel-path]
  (let [segs (butlast (str/split rel-path #"/"))]
    (reduce
      (fn [^Path cur ^String seg]
        (let [^Path nxt (.resolve cur seg)]
          (when (Files/isSymbolicLink nxt)
            (throw (ex-info "Symlink directory is forbidden inside workspace"
                            {:reason :forbidden :path rel-path})))
          (if (Files/exists nxt no-links-arr)
            (do
              (when-not (Files/isDirectory nxt no-links-arr)
                (throw (ex-info "Expected a directory segment inside workspace"
                                {:reason :conflict :path rel-path})))
              (assert-non-surrogate-path! context nxt)
              nxt)
            (do
              (try
                (Files/createDirectory nxt (workspace/child-private-mode-attrs nxt "rwx------"))
                (catch FileAlreadyExistsException _))
              (when-not (and (Files/isDirectory nxt no-links-arr) (not (Files/isSymbolicLink nxt)))
                (throw (ex-info "Workspace parent segment must be a regular directory"
                                {:reason :forbidden :path rel-path})))
              (assert-non-surrogate-path! context nxt)
              nxt))))
      root
      segs)))

(defn- dir-entry-names-lower [^Path dir]
  (if-not (Files/isDirectory dir no-links-arr)
    #{}
    (with-open [ds (Files/newDirectoryStream dir)]
      (reduce (fn [acc ^Path p]
                (conj acc (.toLowerCase (str (.getFileName p)) Locale/ROOT)))
              #{}
              ds))))

(defn- dir-prefix-of [^String rel-path]
  (let [parts (str/split rel-path #"/")]
    (when (> (count parts) 1)
      (str (str/join "/" (butlast parts)) "/"))))

(defn- sqlite-error-matches? [^Throwable e pred]
  (loop [cur e]
    (when cur
      (if (and (instance? SQLException cur) (pred ^SQLException cur))
        true
        (recur (.getCause cur))))))

(defn- sqlite-unique-violation? [^Throwable e]
  (sqlite-error-matches? e (fn [^SQLException ex]
                             (let [msg (str/lower-case (or (.getMessage ex) ""))]
                               (or (str/includes? msg "unique constraint")
                                   (str/includes? msg "constraint_unique")
                                   (= 19 (.getErrorCode ex)))))))

(defn- sqlite-fk-violation? [^Throwable e]
  (sqlite-error-matches? e (fn [^SQLException ex]
                             (let [msg (str/lower-case (or (.getMessage ex) ""))]
                               (or (str/includes? msg "foreign key constraint")
                                   (str/includes? msg "constraint_foreignkey"))))))

(defn- publish-non-overwrite!
  "Atomically publish `tmp-path` to `dest` without overwriting any existing file.
  Keeps `tmp-path` intact until post-commit cleanup so retry on DB race never loses bytes."
  [^Path tmp-path ^Path dest]
  (try
    (Files/createLink dest tmp-path)
    (when-not (and (Files/isRegularFile tmp-path no-links-arr) (Files/isRegularFile dest no-links-arr))
      (Files/deleteIfExists dest)
      (throw (ex-info "Published workspace file must be a regular file" {:reason :unavailable})))
    :linked
    (catch FileAlreadyExistsException e
      (throw e))
    (catch UnsupportedOperationException _
      (Files/copy tmp-path dest empty-copy-opts)
      :copied)
    (catch IOException _
      (if (Files/exists dest no-links-arr)
        (throw (FileAlreadyExistsException. (str dest)))
        (do
          (Files/copy tmp-path dest empty-copy-opts)
          :copied)))))

(defn- move-overwrite! [^Path tmp-path ^Path dest]
  (fs/move-with-retry! tmp-path dest))

(defn- updated-at-for-file ^String [^Path path]
  (let [now-inst (Instant/now)
        ^Instant mtime (try (.toInstant (Files/getLastModifiedTime path no-links-arr))
                            (catch Exception _ nil))]
    (str (if (and mtime (.isAfter mtime now-inst)) mtime now-inst))))

(defn- dest-lock [^Path root ^String rel-lower]
  (let [norm-root (str (.normalize (.toAbsolutePath root)))
        k (str norm-root "\0" rel-lower)
        idx (Math/floorMod (.hashCode k) (int lock-stripes))]
    (aget path-lock-stripes idx)))

(defn- read-file-attrs [^Path dir ^Path path ^String unix-attrs ^String basic-attrs]
  (when (Files/isDirectory dir no-links-arr)
    (try (Files/readAttributes path
           (if (contains? (.supportedFileAttributeViews (.getFileSystem path)) "unix")
             unix-attrs
             basic-attrs)
           no-links-arr)
         (catch IOException _ nil))))

(defn- stream-attributes [^Path dir ^Path path]
  (read-file-attrs dir path
                   "unix:isRegularFile,size,dev,ino,lastModifiedTime,ctime"
                   "basic:isRegularFile,size,fileKey,lastModifiedTime,creationTime"))

(defn- file-identity [^Path dir ^Path path]
  ;; Omit Unix ctime so unlinking a temporary hard link does not invalidate our own file identity.
  (read-file-attrs dir path
                   "unix:isRegularFile,size,dev,ino,lastModifiedTime"
                   "basic:isRegularFile,size,fileKey,lastModifiedTime"))

(defn- delete-quietly! [^Path p]
  (when p (try (Files/deleteIfExists p) (catch Exception _))))

(defn- delete-if-same-file! [^Path parent-dir ^Path dest expected-id]
  (when (and dest expected-id (= expected-id (file-identity parent-dir dest)))
    (delete-quietly! dest)))

(defn- path-state-key [^Path root rel-lower]
  [(.toString (.normalize (.toAbsolutePath root))) rel-lower])

(defn- bounded-assoc [m max-n k v]
  (let [m (if (and (>= (count m) max-n) (not (contains? m k)))
            (dissoc m (first (keys m)))
            m)]
    (assoc m k v)))

(defn- record-rollback-alias! [^Path root rel-lower restored-id prior-id]
  (let [k (path-state-key root rel-lower)]
    (swap! rollback-alias-state
           (fn [st]
             (if (and restored-id prior-id)
               (update st :aliases bounded-assoc 4096 k {:restored-id restored-id :prior-id prior-id})
               (update st :aliases dissoc k))))))

(defn- clear-rollback-alias! [^Path root rel-lower]
  (let [k (path-state-key root rel-lower)]
    (when (contains? (:aliases @rollback-alias-state) k)
      (swap! rollback-alias-state update :aliases dissoc k))))

(defn- get-rollback-alias [^Path root rel-lower]
  (get-in @rollback-alias-state [:aliases (path-state-key root rel-lower)]))

(defn- record-materialized-gen! [^Path root rel-lower disk-id gen]
  (let [k (path-state-key root rel-lower)]
    (swap! rollback-alias-state
           (fn [st]
             (if (and disk-id gen)
               (update st :materialized-gens bounded-assoc 4096 k (assoc gen :disk-id disk-id))
               (update st :materialized-gens dissoc k))))))

(defn- get-materialized-gen [^Path root rel-lower]
  (get-in @rollback-alias-state [:materialized-gens (path-state-key root rel-lower)]))

(defn- record-remote-sha256! [uuid sha256]
  (when (and (string? uuid) (not (str/blank? uuid))
             (string? sha256) (not (str/blank? sha256)))
    (swap! rollback-alias-state update :remote-sha256-by-uuid
           (fn [m] (bounded-assoc (or m {}) 4096 uuid (str/lower-case sha256))))))

(defn- record-remote-sha256-if-absent! [uuid sha256]
  (when (and (string? uuid) (not (str/blank? uuid))
             (string? sha256) (not (str/blank? sha256)))
    (swap! rollback-alias-state update :remote-sha256-by-uuid
           (fn [m]
             (if (contains? m uuid)
               m
               (bounded-assoc (or m {}) 4096 uuid (str/lower-case sha256)))))))

(defn- get-remote-sha256 [uuid]
  (when uuid (get-in @rollback-alias-state [:remote-sha256-by-uuid uuid])))

(defn- expected-remote-sha256 [uuid row]
  (or (when-let [rs (:remote_sha256 row)]
        (when-not (str/blank? (str rs)) (str rs)))
      (get-remote-sha256 uuid)
      (when-let [s (:sha256 row)]
        (when-not (str/blank? (str s)) (str s)))))

(defn- failed-recovery-store [st]
  (let [cur (:failed-recoveries st)]
    (cond
      (and (map? cur) (contains? cur :by-key)) cur
      (sequential? cur)
      (reduce (fn [{:keys [order by-key] :as acc} entry]
                (if-not (map? entry)
                  acc
                  (let [k (or (:dedup-key entry)
                              [(:op entry) (:uuid entry) (:rel-lower entry) (:backup-paths entry) (:id entry)])
                        rec (if (:dedup-key entry) entry (assoc entry :dedup-key k))]
                    (if (contains? by-key k)
                      {:order order :by-key (assoc by-key k rec)}
                      {:order (conj order k) :by-key (assoc by-key k rec)}))))
              {:order clojure.lang.PersistentQueue/EMPTY :by-key {}}
              (take-last 256 cur))
      :else {:order clojure.lang.PersistentQueue/EMPTY :by-key {}})))

(defn- record-failed-recovery! [entry]
  (let [dedup-key (or (:dedup-key entry)
                      [(:op entry) (:uuid entry) (:rel-lower entry) (:backup-paths entry)])
        ts (now-str)
        rec-id (atom nil)]
    (swap! rollback-alias-state
           (fn [st]
             (let [{:keys [order by-key]} (failed-recovery-store st)
                   q (if (instance? clojure.lang.PersistentQueue order)
                       order
                       (into clojure.lang.PersistentQueue/EMPTY order))]
               (if-let [existing (get by-key dedup-key)]
                 (let [id (:id existing)
                       updated (assoc (merge existing entry) :id id :dedup-key dedup-key :recorded-at ts)]
                   (reset! rec-id id)
                   (assoc st :failed-recoveries {:order q :by-key (assoc by-key dedup-key updated)}))
                 (let [id (str (UUID/randomUUID))
                       rec (assoc entry :id id :dedup-key dedup-key :recorded-at ts)
                       nxt-q (conj q dedup-key)
                       nxt-by-key (assoc by-key dedup-key rec)]
                   (reset! rec-id id)
                   (if (> (count nxt-q) 256)
                     (let [drop-k (peek nxt-q)]
                       (assoc st :failed-recoveries
                              {:order (pop nxt-q)
                               :by-key (dissoc nxt-by-key drop-k)}))
                     (assoc st :failed-recoveries {:order nxt-q :by-key nxt-by-key})))))))
    @rec-id))

(defn- pending-recoveries []
  (let [{:keys [order by-key]} (failed-recovery-store @rollback-alias-state)]
    (into []
          (keep (fn [k]
                  (when-let [entry (get by-key k)]
                    (dissoc entry :retry! :dedup-key :baseline-pin :tx-path))))
          order)))

(defn- override-descendant-recovery-pins! [target-uuid rel-lower rb-tx-id ancestor-baseline-row]
  (when (some? rb-tx-id)
    (let [{:keys [by-key]} (failed-recovery-store @rollback-alias-state)]
      (doseq [[_ entry] by-key]
        (when (and (:baseline-pin entry)
                   (some #(= % rb-tx-id) (:tx-path entry))
                   (or (and target-uuid (= target-uuid (:uuid entry)))
                       (and rel-lower (= rel-lower (:rel-lower entry)))))
          (reset! (:baseline-pin entry) {:has? true :row ancestor-baseline-row}))))))

(defn- recovery-target-keys [{:keys [uuid rel-lower]}]
  (cond-> []
    (some? uuid) (conj [:uuid uuid])
    (some? rel-lower) (conj [:rel rel-lower])))

(defn- has-earlier-pending-recovery? [self-dedup-key target-uuid rel-lower]
  (let [{:keys [order by-key]} (failed-recovery-store @rollback-alias-state)]
    (boolean
      (loop [ks (seq order)]
        (when-let [k (first ks)]
          (if (= k self-dedup-key)
            false
            (let [e (get by-key k)]
              (if (and e
                       (or (and target-uuid (= target-uuid (:uuid e)))
                           (and rel-lower (= rel-lower (:rel-lower e)))))
                true
                (recur (next ks))))))))))

(defn- reconcile-recoveries!
  "Retry any recorded failed attachment recovery entries in recorded order and drop those
  that succeed immediately so later entries for the same file see accurate queue precedence.
  When a recovery entry for a UUID/path fails, later queued entries for the same UUID/path
  are deferred on that pass so stacked rollbacks (e.g. C->B before B->A) never retire an
  older backup as :superseded out of order.
  Returns `{:reconciled n :remaining m}`."
  []
  (let [{:keys [order by-key]} (failed-recovery-store @rollback-alias-state)
        entries (into [] (keep #(get by-key %)) order)
        {:keys [succeeded-keys]}
        (reduce
          (fn [{:keys [blocked succeeded-keys] :as acc} {:keys [dedup-key retry!] :as entry}]
            (let [tkeys (recovery-target-keys entry)]
              (if (some #(contains? blocked %) tkeys)
                acc
                (let [ok? (if (ifn? retry!)
                            (try (boolean (retry!)) (catch Exception _ false))
                            false)]
                  (if ok?
                    (do
                      (swap! rollback-alias-state
                             (fn [st]
                               (let [{:keys [order by-key]} (failed-recovery-store st)]
                                 (assoc st :failed-recoveries
                                        {:order (into clojure.lang.PersistentQueue/EMPTY
                                                      (remove #(= dedup-key %))
                                                      order)
                                         :by-key (dissoc by-key dedup-key)}))))
                      (update acc :succeeded-keys conj dedup-key))
                    (update acc :blocked into tkeys))))))
          {:blocked #{} :succeeded-keys #{}}
          entries)]
    {:reconciled (count succeeded-keys)
     :remaining (count (:by-key (failed-recovery-store @rollback-alias-state)))}))

(defn- add-pending-invalidation! [^Path root rel-lower tok entry]
  (let [k (path-state-key root rel-lower)]
    (swap! rollback-alias-state assoc-in [:pending-invalidations k tok] entry)))

(defn- remove-pending-invalidation! [^Path root rel-lower tok]
  (let [k (path-state-key root rel-lower)]
    (swap! rollback-alias-state
           (fn [st]
             (let [m (dissoc (get-in st [:pending-invalidations k]) tok)]
               (if (seq m)
                 (assoc-in st [:pending-invalidations k] m)
                 (update st :pending-invalidations dissoc k)))))))

(defn- clear-pending-invalidations-for-gen! [^Path root rel-lower gen]
  (let [k (path-state-key root rel-lower)]
    (swap! rollback-alias-state
           (fn [st]
             (let [m (get-in st [:pending-invalidations k])]
               (if (seq m)
                 (let [kept (into {}
                                  (remove (fn [[_ {:keys [new-uuid new-sha256 new-updated-at]}]]
                                            (and (= new-uuid (:uuid gen))
                                                 (= (or new-sha256 "") (or (:sha256 gen) ""))
                                                 (= new-updated-at (:updated_at gen)))))
                                  m)]
                   (if (seq kept)
                     (assoc-in st [:pending-invalidations k] kept)
                     (update st :pending-invalidations dissoc k)))
                 st))))))

(defn- row-matches-gen? [cur expected]
  (if (nil? expected)
    (nil? cur)
    (boolean
      (and (some? cur)
           (= (:uuid expected) (:uuid cur))
           (= (or (:sha256 expected) "") (or (:sha256 cur) ""))
           (= (:updated_at expected) (:updated_at cur))
           (or (not (contains? expected :write_gen))
               (= (long (or (:write_gen expected) 0))
                  (long (or (:write_gen cur) 0))))))))

(defn- matching-pending-invalidation [^Path root rel-lower ^Path target row]
  (let [k (path-state-key root rel-lower)
        st @rollback-alias-state]
    (when-let [entries (seq (vals (get-in st [:pending-invalidations k])))]
      (when-let [cur-id (file-identity (.getParent target) target)]
        (let [mat-gen (get-in st [:materialized-gens k])]
          (some (fn [{:keys [disk-id new-uuid new-sha256 new-updated-at] :as entry}]
                  (when (and (= new-uuid (:uuid row))
                             (= (or new-sha256 "") (or (:sha256 row) ""))
                             (= new-updated-at (:updated_at row))
                             (or (and disk-id (= cur-id disk-id))
                                 (and (nil? disk-id)
                                      (or (nil? mat-gen)
                                          (not= cur-id (:disk-id mat-gen))
                                          (not (row-matches-gen? mat-gen row))))))
                    entry))
                entries))))))

(defn- find-fresh-row-gen [sql store rel-lower]
  (when (and sql store rel-lower)
    (sql store :fresh-read
         (fn [{:keys [query]}]
           (first (query "SELECT uuid, sha256, updated_at, write_gen
                            FROM workspace_files WHERE rel_path_lower = ?"
                         rel-lower))))))

(defn- owner-tx-path [tx-path]
  (when (and (vector? tx-path) (seq tx-path))
    (if (> (count tx-path) 1)
      (pop tx-path)
      tx-path)))

(defn- push-path-baseline!
  ([^Path root rel-lower existing-row] (push-path-baseline! root rel-lower existing-row 1 nil))
  ([^Path root rel-lower existing-row owner-depth] (push-path-baseline! root rel-lower existing-row owner-depth nil))
  ([^Path root rel-lower existing-row owner-depth tx-path]
   (let [k (path-state-key root rel-lower)
         cur (or (.get active-path-baselines-tl) {})
         entry {:depth (long (or owner-depth 1))
                :tx-path (when (seq tx-path) (vec tx-path))
                :row existing-row}
         nxt-stack (conj (or (get cur k) []) entry)]
     (.set active-path-baselines-tl (assoc cur k nxt-stack))
     {:accepted-rows (into #{} (map :row) nxt-stack)
      :root-row (:row (first nxt-stack))
      :baseline-stack nxt-stack})))

(defn- pop-path-baseline! [^Path root rel-lower]
  (let [k (path-state-key root rel-lower)]
    (when-let [cur (.get active-path-baselines-tl)]
      (when-let [stack (get cur k)]
        (let [nxt (if (> (count stack) 1)
                    (assoc cur k (pop stack))
                    (dissoc cur k))]
          (if (seq nxt)
            (.set active-path-baselines-tl nxt)
            (.remove active-path-baselines-tl)))))))

(defn- current-rolling-back-tx-id []
  (when-let [v (find-var 'cordis.llm.runtime-state/sqlite-rolling-back-tx-id)]
    (let [tl @v]
      (when (instance? ThreadLocal tl)
        (.get ^ThreadLocal tl)))))

(defn- push-scoped-baseline!
  ([^Path root rel-lower existing-row after-commit! after-rollback!]
   (push-scoped-baseline! root rel-lower existing-row after-commit! after-rollback! 1 nil))
  ([^Path root rel-lower existing-row after-commit! after-rollback! owner-depth]
   (push-scoped-baseline! root rel-lower existing-row after-commit! after-rollback! owner-depth nil))
  ([^Path root rel-lower existing-row after-commit! after-rollback! owner-depth tx-path]
   (let [tx-path-vec (when (seq tx-path) (vec tx-path))
         res (push-path-baseline! root rel-lower existing-row owner-depth tx-path-vec)]
     (when after-commit! (after-commit! #(pop-path-baseline! root rel-lower)))
     (when after-rollback!
       (after-rollback!
         (fn []
           (when-let [rb-id (or (current-rolling-back-tx-id) (peek tx-path-vec))]
             (override-descendant-recovery-pins! (:uuid existing-row) rel-lower rb-id existing-row))
           (pop-path-baseline! root rel-lower))))
     res)))

(defn- register-scope-receipt! [scope uuid receipt]
  (when scope
    (swap! scope (fn [s]
                   (-> s
                       (update :receipts conj receipt)
                       (update-in [:by-uuid uuid] (fnil conj []) receipt))))))

(def ^:private wf-cols
  "uuid, rel_path, rel_path_lower, name, content_type, size_bytes, sha256, md5, remote_sha256, write_gen, original_path, created_at, updated_at")

(defn- query-wf-by-uuid [query uuid]
  (when (and query uuid)
    (first (query (str "SELECT " wf-cols " FROM workspace_files WHERE uuid = ?") uuid))))

(defn- query-wf-by-rel [query rel-lower]
  (when (and query rel-lower)
    (first (query (str "SELECT " wf-cols " FROM workspace_files WHERE rel_path_lower = ?") rel-lower))))

(defn- insert-wf-row!
  ([execute! ignore? uuid rel-path rel-lower display-name ctype byte-size sha256 orig created-at updated-at]
   (insert-wf-row! execute! ignore? uuid rel-path rel-lower display-name ctype byte-size sha256 "" "" orig created-at updated-at))
  ([execute! ignore? uuid rel-path rel-lower display-name ctype byte-size sha256 remote-sha256 orig created-at updated-at]
   (insert-wf-row! execute! ignore? uuid rel-path rel-lower display-name ctype byte-size sha256 "" remote-sha256 orig created-at updated-at))
  ([execute! ignore? uuid rel-path rel-lower display-name ctype byte-size sha256 md5 remote-sha256 orig created-at updated-at]
   (execute! (str (if ignore? "INSERT OR IGNORE" "INSERT")
                  " INTO workspace_files (" wf-cols ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
             uuid rel-path rel-lower display-name ctype byte-size sha256 (or md5 "") (or remote-sha256 "") 1 orig created-at updated-at)))

(def ^:private ^"[Ljava.nio.file.CopyOption;" copy-attrs-opts
  (into-array CopyOption [StandardCopyOption/COPY_ATTRIBUTES]))

(defn- snapshot-local-file! [^Path src ^Path parent-dir ^String prefix]
  (let [^Path snap (.resolve parent-dir (str prefix (UUID/randomUUID)))]
    (try
      (Files/copy src snap copy-attrs-opts)
      (catch UnsupportedOperationException _
        (Files/copy src snap empty-copy-opts)))
    snap))

(defn- lock-stripe-rel-lower ^String [^Path root path-or-rel]
  (cond
    (instance? Path path-or-rel)
    (let [^Path p (.normalize (.toAbsolutePath ^Path path-or-rel))
          ^Path r (.normalize (.toAbsolutePath root))]
      (if (.startsWith p r)
        (workspace/rel-path-lower
          (str/join "/" (map str (iterator-seq (.iterator (.relativize r p))))))
        (.toLowerCase (.toString p) Locale/ROOT)))
    (string? path-or-rel)
    (if (workspace/valid-rel-path? path-or-rel)
      (workspace/rel-path-lower (workspace/normalize-rel-path path-or-rel))
      (.toLowerCase ^String path-or-rel Locale/ROOT))
    :else (str path-or-rel)))

(defn- file-lock-index
  "Return the global JVM stripe bucket index (0..lock-stripes-1) for `path-or-rel` so
  multi-file callers across independent stores can acquire stripes in strict ascending order."
  ^long [context path-or-rel]
  (let [^Path root (workspace-root context)
        rel-lower (lock-stripe-rel-lower root path-or-rel)
        norm-root (str (.normalize (.toAbsolutePath root)))
        k (str norm-root "\0" rel-lower)]
    (long (Math/floorMod (.hashCode k) (int lock-stripes)))))

(defn- with-file-lock
  "Serialize local/remote mutations on a workspace file across plugins using the
  shared attachments lock stripe table."
  [context path-or-rel f]
  (let [^Path root (workspace-root context)
        rel-lower (lock-stripe-rel-lower root path-or-rel)]
    (locking (dest-lock root rel-lower)
      (f))))

(defn- row->descriptor
  ([^Path root row] (row->descriptor root row nil nil))
  ([^Path root row ^Path disk-path] (row->descriptor root row disk-path nil))
  ([^Path root {:keys [uuid rel_path name content_type size_bytes sha256 md5 original_path created_at updated_at]}
    ^Path disk-path precomputed-size]
   (let [live-size (cond
                     (some? precomputed-size) (long precomputed-size)
                     (and disk-path (workspace/regular-workspace-file? disk-path)) (Files/size disk-path)
                     :else (long (or size_bytes 0)))]
     (cond-> {:uuid uuid
              :path rel_path
              :name name
              :content-type (or (not-empty content_type) (guess-content-type name nil))
              :byte-size live-size
              :sha256 (or sha256 "")
              :md5 (or md5 "")
              :created-at created_at
              :updated-at updated_at}
       original_path (assoc :original-path original_path)
       disk-path (assoc :file (.toFile disk-path) :abs-path (str disk-path))))))

(defn- sql-entrypoint [context]
  (or (when context (optional-entrypoint context :threads/sql))
      (lookup :threads/sql)))

(defn- enqueue-video-file! [context store {:keys [uuid name abs-path]}]
  (when (and store uuid name abs-path (video-attachment? name nil))
    (when-let [enqueue! (optional-entrypoint context :media/enqueue!)]
      (try (enqueue! context store {:uuid uuid :name name :path abs-path})
           (catch Exception e
             (binding [*out* *err*] (println "Media enqueue:" (ex-message e))))))))

;; ---- Optional Remote Blob Store (CORDIS_STORAGE_URL / :storage/url) ----

(def ^:private valid-blob-uuid-re #"^[A-Za-z0-9._-]+$")
(def ^:private remote-io-timeout (Duration/ofSeconds 300))

(defn- remote-storage-base
  "Return the normalized remote blob-store base URL when configured via context,
  host-config (`:storage/url`), or `CORDIS_STORAGE_URL`, or nil for local-only mode."
  [context]
  (when-let [raw (some-> (or (:storage/url context)
                             (:storage/url host-config)
                             (System/getenv "CORDIS_STORAGE_URL"))
                         str str/trim not-empty)]
    (let [clean (str/replace raw #"/+$" "")
          ^URI uri (try (URI/create clean) (catch IllegalArgumentException _ nil))
          scheme (some-> uri .getScheme str/lower-case)]
      (when-not (and uri (#{"http" "https"} scheme) (.getHost uri))
        (throw (ex-info (str "Invalid CORDIS_STORAGE_URL: " raw)
                        {:reason :invalid-storage-url})))
      clean)))

(defn- blob-uri ^URI [^String base ^String uuid]
  (when-not (and (string? uuid) (re-matches valid-blob-uuid-re uuid))
    (throw (ex-info "Invalid workspace blob UUID" {:reason :bad-request :uuid uuid})))
  (URI/create (str base "/files/" uuid)))

(defn- with-http-client [f]
  ((:with-resource http-client-res) f))

(defn- remote-send!
  ^HttpResponse [^HttpRequest req body-handler ^String verb ^String uuid]
  (try
    (with-http-client
      (fn [^HttpClient client]
        (.send client req body-handler)))
    (catch InterruptedException e
      (.interrupt (Thread/currentThread))
      (throw (ex-info (str "Interrupted " verb " file in remote storage")
                      {:reason :storage-unavailable :uuid uuid :ambiguous? true} e)))
    (catch Exception e
      (throw (ex-info (str "Failed " verb " file in remote storage: " (ex-message e))
                      {:reason :storage-unavailable :uuid uuid :ambiguous? true} e)))))

(def ^:private definite-reject-statuses
  "HTTP client-error status codes where the remote blob mutation definitely did not take effect.
  Excludes 408 (Request Timeout), 429 (Too Many Requests), and all 5xx gateway/server errors
  where an intermediary may have returned an error after the mutation succeeded."
  #{400 401 403 404 405 409 410 411 412 413 414 415 416 422})

(defn- remote-put-file!
  "Stream `disk-path` to `<base>/files/<uuid>` when remote storage is enabled.
  Fails closed on non-2xx or transport errors so callers never observe a durable
  upload that only landed on ephemeral disk."
  [context uuid ^Path disk-path content-type]
  (when-let [base (remote-storage-base context)]
    (let [req (-> (HttpRequest/newBuilder (blob-uri base uuid))
                  (.timeout remote-io-timeout)
                  (.header "Content-Type" (or (not-empty content-type) "application/octet-stream"))
                  (.PUT (HttpRequest$BodyPublishers/ofFile disk-path))
                  (.build))
          code (.statusCode (remote-send! req (HttpResponse$BodyHandlers/discarding) "uploading" uuid))]
      (when-not (<= 200 code 299)
        (let [definite? (contains? definite-reject-statuses code)]
          (throw (ex-info (str "Remote storage rejected file upload (HTTP " code ")")
                          {:reason :storage-unavailable :status code :uuid uuid
                           :definite-reject? definite? :ambiguous? (not definite?)})))))))

(defn- remote-delete-file!
  "Delete `<base>/files/<uuid>` from remote storage when enabled. Treats 404 as already absent."
  [context uuid]
  (when-let [base (and uuid (remote-storage-base context))]
    (let [req (-> (HttpRequest/newBuilder (blob-uri base uuid))
                  (.timeout remote-io-timeout)
                  (.DELETE)
                  (.build))
          code (.statusCode (remote-send! req (HttpResponse$BodyHandlers/discarding) "deleting" uuid))]
      (when-not (or (<= 200 code 299) (= 404 code))
        (let [definite? (contains? definite-reject-statuses code)]
          (throw (ex-info (str "Remote storage rejected file delete (HTTP " code ")")
                          {:reason :storage-unavailable :status code :uuid uuid
                           :definite-reject? definite? :ambiguous? (not definite?)})))))))

(defn- remote-blob-absent?
  "Return true if `<base>/files/<uuid>` is confirmed absent (HTTP 404), false if present (2xx).
  Throws on unexpected status or transport failure so callers do not mistakenly discard backups."
  [context uuid]
  (if-let [base (and uuid (remote-storage-base context))]
    (let [head-req (-> (HttpRequest/newBuilder (blob-uri base uuid))
                       (.timeout remote-io-timeout)
                       (.method "HEAD" (HttpRequest$BodyPublishers/noBody))
                       (.build))
          head-code (.statusCode (remote-send! head-req (HttpResponse$BodyHandlers/discarding) "probing" uuid))]
      (cond
        (= 404 head-code) true
        (<= 200 head-code 299) false
        (= 405 head-code)
        (let [get-req (-> (HttpRequest/newBuilder (blob-uri base uuid))
                          (.timeout remote-io-timeout)
                          (.GET)
                          (.build))
              ^HttpResponse resp (remote-send! get-req (HttpResponse$BodyHandlers/ofInputStream) "probing" uuid)
              code (.statusCode resp)]
          (with-open [^InputStream _ (.body resp)]
            (cond
              (= 404 code) true
              (<= 200 code 299) false
              :else (throw (ex-info (str "Remote storage probe failed (HTTP " code ")")
                                    {:reason :storage-unavailable :status code :uuid uuid})))))
        :else (throw (ex-info (str "Remote storage probe failed (HTTP " head-code ")")
                              {:reason :storage-unavailable :status head-code :uuid uuid}))))
    false))

(defn- decode-sha256-header [^String raw]
  (when-let [^String s (some-> raw str/trim not-empty)]
    (let [^String unquoted (if (and (>= (.length s) 2) (= \" (.charAt s 0)) (= \" (.charAt s (dec (.length s)))))
                             (.substring s 1 (dec (.length s)))
                             s)]
      (cond
        (re-matches #"(?i)[0-9a-f]{64}" unquoted) (str/lower-case unquoted)
        (re-matches #"[A-Za-z0-9+/]{43}=" unquoted)
        (try
          (let [^bytes bs (.decode (Base64/getDecoder) unquoted)]
            (when (= 32 (alength bs)) (hex-digest bs)))
          (catch Exception _ nil))
        :else nil))))

(defn- extract-remote-integrity [^HttpHeaders headers]
  (let [first-hdr (fn [^String k]
                    (let [opt (.firstValue headers k)]
                      (when (.isPresent opt) (.get opt))))
        sha-from-hdr (or (decode-sha256-header (first-hdr "x-content-sha256"))
                         (decode-sha256-header (first-hdr "x-checksum-sha256"))
                         (decode-sha256-header (first-hdr "x-amz-checksum-sha256"))
                         (when-let [d (or (first-hdr "digest") (first-hdr "repr-digest"))]
                           (or (some-> (re-find #"(?i)sha-?256=([A-Za-z0-9+/=]+)" d) second decode-sha256-header)
                               (some-> (re-find #"(?i)sha-?256=:([A-Za-z0-9+/=]+):" d) second decode-sha256-header))))
        etag-raw (some-> (first-hdr "etag") str/trim not-empty)
        etag-strong (when (and etag-raw (not (str/starts-with? etag-raw "W/")))
                      (if (and (>= (.length ^String etag-raw) 2)
                               (= \" (.charAt ^String etag-raw 0))
                               (= \" (.charAt ^String etag-raw (dec (.length ^String etag-raw)))))
                        (.substring ^String etag-raw 1 (dec (.length ^String etag-raw)))
                        etag-raw))
        etag-sha (when (and etag-strong (re-matches #"(?i)[0-9a-f]{64}" etag-strong))
                   (str/lower-case etag-strong))
        etag-md5 (when (and etag-strong (re-matches #"(?i)[0-9a-f]{32}" etag-strong))
                   (str/lower-case etag-strong))]
    {:sha256 (or sha-from-hdr etag-sha)
     :md5 etag-md5}))

(defn- remote-fetch-to-file!
  "Fetch `<base>/files/<uuid>` into a newly-created sibling temp file under `parent-dir`.
  Returns `{:state :present :path tmp-path :sha256 hex}` on 2xx, `{:state :absent :path nil}` on 404,
  or `{:state :none :path nil}` when remote storage is disabled. Verifies HTTP Content-Length
  (failing fast if authoritative remote size exceeds `limit`), independent remote integrity
  headers (`X-Content-SHA256`, `X-Checksum-SHA256`, `Digest`, strong `ETag`), and `expected-sha256`."
  [context ^String uuid ^Path parent-dir ^String prefix limit expected-sha256]
  (let [limit (long limit)]
    (if-let [base (remote-storage-base context)]
      (let [req (-> (HttpRequest/newBuilder (blob-uri base uuid))
                    (.timeout remote-io-timeout)
                    (.GET)
                    (.build))
            ^HttpResponse resp (remote-send! req (HttpResponse$BodyHandlers/ofInputStream) "hydrating" uuid)
            code (.statusCode resp)
            headers (.headers resp)
            cl-opt (.firstValueAsLong headers "content-length")]
        (with-open [^InputStream body (.body resp)]
          (cond
            (= 404 code) {:state :absent :path nil}

            (<= 200 code 299)
            (do
              (when (and (.isPresent cl-opt) (> (.getAsLong cl-opt) limit))
                (throw (ex-info (str "Remote workspace file exceeds maximum allowed size of " limit " bytes")
                                {:reason :payload-too-large :uuid uuid
                                 :remote-bytes (.getAsLong cl-opt) :max-bytes limit})))
              (let [{hdr-sha :sha256 hdr-md5 :md5} (extract-remote-integrity headers)
                    ^Path tmp-path (.resolve parent-dir (str prefix (UUID/randomUUID)))]
                (Files/createFile tmp-path (workspace/child-private-mode-attrs tmp-path "rw-------"))
                (try
                  (let [{actual-bytes :byte-size actual-sha :sha256 actual-md5 :md5}
                        (stream-to-file! body tmp-path limit (boolean hdr-md5))]
                    (when (and (.isPresent cl-opt) (not= (long actual-bytes) (.getAsLong cl-opt)))
                      (throw (ex-info "Hydrated workspace file was truncated relative to Content-Length"
                                      {:reason :integrity-error :uuid uuid
                                       :expected-bytes (.getAsLong cl-opt) :actual-bytes actual-bytes})))
                    (when (and (string? expected-sha256) (not (str/blank? expected-sha256))
                               (not= (str/lower-case expected-sha256) (str/lower-case actual-sha)))
                      (throw (ex-info "Hydrated workspace file failed SHA-256 verification"
                                      {:reason :integrity-error :uuid uuid
                                       :expected expected-sha256 :actual actual-sha})))
                    (when (and hdr-sha (not= hdr-sha (str/lower-case actual-sha)))
                      (throw (ex-info "Hydrated workspace file failed remote SHA-256 header verification"
                                      {:reason :integrity-error :uuid uuid
                                       :expected hdr-sha :actual actual-sha})))
                    (when (and hdr-md5 (not= hdr-md5 (str/lower-case (or actual-md5 ""))))
                      (throw (ex-info "Hydrated workspace file failed remote ETag MD5 verification"
                                      {:reason :integrity-error :uuid uuid
                                       :expected hdr-md5 :actual actual-md5})))
                    {:state :present :path tmp-path :sha256 actual-sha})
                  (catch Throwable t
                    (delete-quietly! tmp-path)
                    (throw t)))))

            :else
            (throw (ex-info (str "Remote storage failed hydrating file (HTTP " code ")")
                            {:reason :storage-unavailable :status code :uuid uuid})))))
      {:state :none :path nil})))

(defn- remote-hydrate-file!
  "Fetch `<base>/files/<uuid>` into `<root>/<rel_path>` when remote storage is enabled
  and a DB-tracked file is not currently materialized on ephemeral local disk.
  Revalidates the full DB row generation under `dest-lock` so stale rows cannot hydrate
  outdated bytes and uncommitted remote registrations never clobber or mis-serve local files.
  Returns `target` on success, or `nil` when absent in remote storage or superseded."
  [context sql store ^Path root {:keys [uuid rel_path name content_type sha256 updated_at]} assert-ns!]
  (when (remote-storage-base context)
    (let [rel-lower (workspace/rel-path-lower rel_path)
          expected-gen {:uuid uuid :sha256 sha256 :updated_at updated_at}]
      (locking (dest-lock root rel-lower)
        (let [live-row (if (and sql store)
                         (sql store :fresh-read
                              (fn [{:keys [query]}] (query-wf-by-rel query rel-lower)))
                         {:uuid uuid :rel_path rel_path :name name :content_type content_type
                          :sha256 sha256 :updated_at updated_at})]
          (when (and live-row (row-matches-gen? live-row expected-gen))
            (let [^Path existing (workspace/resolve-contained-path!
                                   root (:rel_path live-row)
                                   {:assert-non-surrogate! assert-ns! :must-exist? false})
                  has-local? (workspace/regular-workspace-file? existing)
                  stale-entry (when has-local?
                                (matching-pending-invalidation root rel-lower existing live-row))]
              (cond
                (and has-local? (nil? stale-entry))
                existing

                ;; Uncommitted register-remote! on this thread: do not overwrite local A before commit
                ;; and do not serve A as B.
                (and stale-entry
                     (not @(:committed? stale-entry))
                     (identical? (Thread/currentThread) (:writer-thread stale-entry)))
                nil

                :else
                (let [^Path parent-dir (ensure-parent-dirs! context root (:rel_path live-row))
                      limit (max-upload-bytes context
                                              (or (:name live-row) (workspace/display-name-of (:rel_path live-row)))
                                              (:content_type live-row))
                      fetched (remote-fetch-to-file!
                                context uuid parent-dir ".hydrate-" limit (:sha256 live-row))]
                  (when-let [^Path tmp-path (:path fetched)]
                    (try
                      (let [rechecked (if (and sql store)
                                        (find-fresh-row-gen sql store rel-lower)
                                        live-row)]
                        (if (row-matches-gen? rechecked expected-gen)
                          (let [^Path dest (workspace/resolve-contained-path!
                                             root (:rel_path live-row)
                                             {:assert-non-surrogate! assert-ns! :must-exist? false})]
                            (move-overwrite! tmp-path dest)
                            (clear-rollback-alias! root rel-lower)
                            (record-remote-sha256! uuid (:sha256 fetched))
                            (record-materialized-gen! root rel-lower (file-identity (.getParent dest) dest) expected-gen)
                            (clear-pending-invalidations-for-gen! root rel-lower expected-gen)
                            dest)
                          (do (delete-quietly! tmp-path) nil)))
                      (catch Throwable t
                        (delete-quietly! tmp-path)
                        (throw t)))))))))))))

(defn- cleanup-receipt-backup! [{:keys [bak-path remote-bak-path]}]
  (delete-quietly! bak-path)
  (delete-quietly! remote-bak-path))

(defn- restore-upload-state!
  "Restore remote blob, local disk, and (optionally) SQLite row for an upload receipt.
  Acquires SQLite writer before `dest-lock` (single canonical lock order — even on root
  rollback), checks both disk identity (including rollback lineage aliases) and pre/post-rollback
  DB generation (including nested savepoint ancestor rows and same-UUID metadata advancement),
  distinguishes :present vs :absent remote predecessors (failing visibly if an expected backup
  is missing), makes receipt consumption savepoint-aware via `pending-restore?`, and records
  retryable failed-recovery entries if rollback fails."
  [{:keys [context store sql root rel-lower dest parent-dir target-uuid existing-row
           root-baseline-row baseline-pin owner-tx-path baseline-stack accepted-rollback-rows
           had-local? prior-disk-id bak-path remote-bak-path remote-bak-sha256
           remote-prev-state current-disk-id published-sha256 published-updated-at
           published-write-gen remote-put? ctype restored? pending-restore?] :as receipt}
   restore-sql?]
  (if (or @restored? (and pending-restore? @pending-restore?))
    {:ok? true :status :already-restored}
    (let [existing-uuid (:uuid existing-row)
          self-dedup-key [:restore-upload-state
                          (or (:receipt-id receipt)
                              [target-uuid rel-lower (some-> bak-path str) (some-> remote-bak-path str)])
                          restore-sql?]
          resolved-baseline-ref (volatile! (when baseline-pin @baseline-pin))
          eff-remote-state (or remote-prev-state
                               (cond
                                 (not remote-put?) :none
                                 (some? remote-bak-path) :present
                                 :else :absent))
          run-locked!
          (fn [tx-query tx-execute! after-commit! after-rollback! tx-depth rb-tx-id]
            (locking (dest-lock root rel-lower)
              (if (or @restored? (and pending-restore? @pending-restore?))
                {:ok? true :status :already-restored}
                (let [rb-depth (long (or tx-depth 1))
                      has-tx-paths? (boolean (some #(seq (:tx-path %)) baseline-stack))
                      baseline-entry (when (seq baseline-stack)
                                       (if (and (some? rb-tx-id) has-tx-paths?)
                                         (some #(when (some (fn [tid] (= tid rb-tx-id)) (:tx-path %)) %)
                                               baseline-stack)
                                         (some #(when (>= (long (:depth %)) rb-depth) %) baseline-stack)))
                      pinned-state (when baseline-pin @baseline-pin)
                      baseline-row (cond
                                     (and (map? pinned-state) (:has? pinned-state)) (:row pinned-state)
                                     (some? baseline-entry) (:row baseline-entry)
                                     (seq baseline-stack) existing-row
                                     (contains? receipt :root-baseline-row) root-baseline-row
                                     :else existing-row)
                      _ (when (some? rb-tx-id)
                          (override-descendant-recovery-pins! target-uuid rel-lower rb-tx-id baseline-row))
                      _ (when-not @resolved-baseline-ref
                          (vreset! resolved-baseline-ref {:has? true :row baseline-row}))
                      baseline-uuid (:uuid baseline-row)
                      expected-disk-id @current-disk-id
                      disk-touched? (some? expected-disk-id)
                      disk-cur (when disk-touched? (file-identity parent-dir dest))
                      alias (when disk-touched? (get-rollback-alias root rel-lower))
                      disk-owned? (if-not disk-touched?
                                    true
                                    (and (some? disk-cur)
                                         (or (= expected-disk-id disk-cur)
                                             (and (= disk-cur (:restored-id alias))
                                                  (= expected-disk-id (:prior-id alias))))))
                      row-cur (when (and sql store)
                                (if tx-query
                                  (query-wf-by-rel tx-query rel-lower)
                                  (find-fresh-row-gen sql store rel-lower)))
                      pub-sha-lc (when-not (str/blank? (str published-sha256))
                                   (str/lower-case (str published-sha256)))
                      ;; Compare against the baseline row of the transaction/savepoint that actually
                      ;; rolled back (B on nested savepoint rollback, A on root rollback).
                      same-baseline-write-gen? (boolean
                                                 (and row-cur baseline-row
                                                      (= (long (or (:write_gen row-cur) 0))
                                                         (long (or (:write_gen baseline-row) 0)))))
                      pub-gen-matches? (and (some? published-write-gen)
                                            (some? row-cur)
                                            (= (long published-write-gen)
                                               (long (or (:write_gen row-cur) 0))))
                      ;; Read-only `resolve-file` rehashes never increment `write_gen`, whereas every
                      ;; mutating commit (`upload!`, `register-remote!`, `sync-file!`) strictly increments
                      ;; `write_gen` — cleanly distinguishing reader rehash from a competing same-UUID commit.
                      rehashed-b? (boolean
                                    (and (not restore-sql?)
                                         disk-owned?
                                         same-baseline-write-gen?
                                         baseline-uuid
                                         (= baseline-uuid (:uuid row-cur))
                                         pub-sha-lc
                                         (= pub-sha-lc (str/lower-case (str (:sha256 row-cur))))))
                      row-owned? (if (and sql store)
                                   (if restore-sql?
                                     (and pub-gen-matches?
                                          (or (row-matches-gen? row-cur {:uuid target-uuid
                                                                         :sha256 published-sha256
                                                                         :updated_at published-updated-at
                                                                         :write_gen published-write-gen})
                                              (boolean
                                                (and row-cur (= target-uuid (:uuid row-cur))
                                                     (not (str/blank? (str published-sha256)))
                                                     (= (str/lower-case (str published-sha256))
                                                        (str/lower-case (str (:sha256 row-cur))))))))
                                     (let [post-row (if (contains? receipt :post-rollback-row)
                                                      (:post-rollback-row receipt)
                                                      existing-row)
                                           candidates (conj (set accepted-rollback-rows) post-row)
                                           exact? (boolean (some #(row-matches-gen? row-cur %) candidates))]
                                       (or exact?
                                           ;; Distinguish a reader rehashing our still-published disk B during
                                           ;; the root-rollback handoff window from a competing replacement C.
                                           rehashed-b?
                                           ;; Distinguish read-only metadata advancement of baseline during handoff.
                                           (boolean
                                             (and same-baseline-write-gen? baseline-uuid (= baseline-uuid (:uuid row-cur))
                                                  (not (str/blank? (str (:sha256 baseline-row))))
                                                  (= (str/lower-case (str (:sha256 baseline-row)))
                                                     (str/lower-case (str (:sha256 row-cur)))))))))
                                   true)]
                  (if-not (and disk-owned? row-owned?)
                    (if (has-earlier-pending-recovery? self-dedup-key target-uuid rel-lower)
                      ;; An earlier rollback step in a stacked chain (e.g. C->B before B->A) is still
                      ;; pending recovery; defer instead of retiring this older backup as :superseded.
                      (throw (ex-info "Deferred attachment rollback behind pending recovery for same file"
                                      {:reason :deferred-recovery :uuid target-uuid :rel-lower rel-lower}))
                      ;; A competing writer already replaced this file/row; do not clobber it.
                      (do
                        (reset! restored? true)
                        (when pending-restore? (reset! pending-restore? false))
                        (cleanup-receipt-backup! receipt)
                        {:ok? true :status :superseded}))
                    (let [;; When restoring SQL inside an enclosing savepoint/transaction, snapshot current
                          ;; state B so rolling back that savepoint cleanly restores B to remote & disk.
                          savepoint-guard? (boolean (and restore-sql? after-rollback!))
                          sp-had-local? (boolean (and savepoint-guard? disk-touched? (workspace/regular-workspace-file? dest)))
                          sp-local-bak (when sp-had-local?
                                         (snapshot-local-file! dest parent-dir ".spbak-"))
                          sp-remote-info (when (and savepoint-guard? remote-put?)
                                           (try
                                             (remote-fetch-to-file!
                                               context target-uuid parent-dir ".sprbak-"
                                               (max-recovery-backup-bytes context (str (.getFileName ^Path dest)) ctype)
                                               (when (not (str/blank? (str published-sha256))) published-sha256))
                                             (catch Throwable t
                                               (delete-quietly! sp-local-bak)
                                               (throw t))))
                          ^Path sp-remote-bak (:path sp-remote-info)
                          sp-remote-state (:state sp-remote-info)
                          sp-remote-sha (:sha256 sp-remote-info)
                          sp-owned? (volatile! false)
                          sp-undo!
                          (fn sp-undo-fn []
                            (let [undo-locked!
                                  (fn [u-query]
                                    (locking (dest-lock root rel-lower)
                                      (let [cur-row (when u-query (query-wf-by-rel u-query rel-lower))
                                            back-at-b? (or (nil? u-query)
                                                           (and (some? published-write-gen)
                                                                (row-matches-gen? cur-row {:uuid target-uuid
                                                                                           :sha256 published-sha256
                                                                                           :updated_at published-updated-at
                                                                                           :write_gen published-write-gen})))]
                                        (if back-at-b?
                                          (do
                                            (when remote-put?
                                              (case sp-remote-state
                                                :present
                                                (do
                                                  (when-not (and sp-remote-bak (Files/exists sp-remote-bak no-links-arr))
                                                    (throw (ex-info "Savepoint remote backup missing during inverse restore"
                                                                    {:reason :storage-unavailable :uuid target-uuid})))
                                                  (remote-put-file! context target-uuid sp-remote-bak ctype)
                                                  (record-remote-sha256! target-uuid sp-remote-sha))
                                                :absent
                                                (remote-delete-file! context target-uuid)
                                                nil))
                                            (when disk-touched?
                                              (if sp-had-local?
                                                (do
                                                  (when-not (and sp-local-bak (Files/exists sp-local-bak no-links-arr))
                                                    (throw (ex-info "Savepoint local backup missing during inverse restore"
                                                                    {:reason :storage-unavailable :uuid target-uuid})))
                                                  (let [^Path rtmp (snapshot-local-file! sp-local-bak parent-dir ".sprestore-")]
                                                    (try
                                                      (move-overwrite! rtmp dest)
                                                      (catch Throwable t
                                                        (delete-quietly! rtmp)
                                                        (throw t))))
                                                  (let [b-id (file-identity parent-dir dest)]
                                                    (reset! current-disk-id b-id)
                                                    (record-rollback-alias! root rel-lower b-id expected-disk-id)))
                                                (do
                                                  (Files/deleteIfExists dest)
                                                  (clear-rollback-alias! root rel-lower)
                                                  (reset! current-disk-id nil))))
                                            (when pending-restore? (reset! pending-restore? false))
                                            (delete-quietly! sp-local-bak)
                                            (delete-quietly! sp-remote-bak))
                                          ;; Outer tx rolled back past B all the way to A (already restored).
                                          (do
                                            (reset! restored? true)
                                            (when pending-restore? (reset! pending-restore? false))
                                            (cleanup-receipt-backup! receipt)
                                            (delete-quietly! sp-local-bak)
                                            (delete-quietly! sp-remote-bak))))
                                      true))]
                              (try
                                (if (and sql store)
                                  (sql store true (fn [{:keys [query]}] (undo-locked! query)))
                                  (undo-locked! nil))
                                (catch Exception e
                                  (binding [*out* *err*]
                                    (println "Attachment savepoint inverse rollback error:" (ex-message e)))
                                  (record-failed-recovery!
                                    {:dedup-key [:savepoint-inverse-restore
                                                 (or (:receipt-id receipt) target-uuid)
                                                 rel-lower
                                                 (some-> sp-local-bak str)
                                                 (some-> sp-remote-bak str)]
                                     :op :savepoint-inverse-restore :uuid target-uuid :rel-lower rel-lower
                                     :error (ex-message e)
                                     :backup-paths (vec (keep #(when % (str %)) [sp-local-bak sp-remote-bak]))
                                     :retry! #(boolean (sp-undo-fn))})
                                  false))))]
                      (try
                        (when savepoint-guard?
                          (vreset! sp-owned? true)
                          (after-rollback! sp-undo!))
                        ;; Step 1: Remote restoration FIRST using the exact prior remote backup while
                        ;; local bak-path and dest are untouched.
                        (when remote-put?
                          (case eff-remote-state
                            :present
                            (do
                              (when-not (and existing-uuid remote-bak-path (Files/exists remote-bak-path no-links-arr))
                                (throw (ex-info "Remote backup file missing during attachment rollback"
                                                {:reason :storage-unavailable :uuid target-uuid})))
                              (remote-put-file! context existing-uuid remote-bak-path (or (:content_type existing-row) ctype))
                              (record-remote-sha256! existing-uuid (or remote-bak-sha256 (:sha256 existing-row))))
                            :absent
                            (remote-delete-file! context target-uuid)
                            nil))
                        ;; Step 2: Local disk restoration SECOND, preserving bak-path via copy until SQL commits.
                        (when disk-touched?
                          (if had-local?
                            (do
                              (when-not (and bak-path (Files/exists bak-path no-links-arr))
                                (throw (ex-info "Backup file missing during attachment rollback"
                                                {:reason :storage-unavailable :uuid target-uuid})))
                              (let [^Path restore-tmp (snapshot-local-file! bak-path parent-dir ".restore-")]
                                (try
                                  (move-overwrite! restore-tmp dest)
                                  (catch Throwable t
                                    (delete-quietly! restore-tmp)
                                    (throw t))))
                              (let [new-id (file-identity parent-dir dest)]
                                (reset! current-disk-id new-id)
                                (record-rollback-alias! root rel-lower new-id prior-disk-id)))
                            (do
                              (Files/deleteIfExists dest)
                              (clear-rollback-alias! root rel-lower)
                              (reset! current-disk-id nil))))
                        ;; Step 3: SQL restoration THIRD (verified affected row counts).
                        ;; Also restore SQL when a concurrent reader rehashed our still-published disk B
                        ;; during the root-rollback handoff window (`rehashed-b?`), restoring the actual
                        ;; outermost baseline row (`baseline-row`) on root rollback so stacked rollbacks
                        ;; settle cleanly back to the root baseline.
                        (when (and (or restore-sql? rehashed-b?) tx-execute!)
                          (let [restore-row (if restore-sql? existing-row baseline-row)
                                restore-uuid (:uuid restore-row)
                                expected-updated-at (or (:updated_at row-cur) published-updated-at "")
                                expected-write-gen (if restore-sql?
                                                     (long (or published-write-gen (:write_gen row-cur) 0))
                                                     (long (or (:write_gen restore-row) 0)))]
                            (if restore-row
                              (let [n (tx-execute! "UPDATE workspace_files
                                                       SET rel_path = ?, name = ?, content_type = ?,
                                                           size_bytes = ?, sha256 = ?, md5 = ?, remote_sha256 = ?,
                                                           write_gen = ?, original_path = ?, updated_at = ?
                                                     WHERE uuid = ? AND sha256 = ? AND updated_at = ? AND write_gen = ?"
                                                   (:rel_path restore-row) (:name restore-row) (:content_type restore-row)
                                                   (:size_bytes restore-row) (or (:sha256 restore-row) "")
                                                   (or (:md5 restore-row) "")
                                                   (or (:remote_sha256 restore-row) (when remote-put? (or remote-bak-sha256 (:sha256 restore-row))) "")
                                                   (long (or (:write_gen restore-row) 0))
                                                   (:original_path restore-row) (:updated_at restore-row)
                                                   restore-uuid (or published-sha256 "") expected-updated-at
                                                   expected-write-gen)]
                                (when-not (pos? n)
                                  (throw (ex-info "Attachment row changed during rollback restoration"
                                                  {:reason :conflict :uuid restore-uuid}))))
                              (do
                                (tx-execute! "DELETE FROM message_attachments WHERE file_uuid = ?" target-uuid)
                                (let [n (tx-execute! "DELETE FROM workspace_files
                                                       WHERE uuid = ? AND sha256 = ? AND updated_at = ? AND write_gen = ?"
                                                     target-uuid (or published-sha256 "") expected-updated-at expected-write-gen)]
                                  (when-not (pos? n)
                                    (throw (ex-info "Attachment row changed during rollback deletion"
                                                    {:reason :conflict :uuid target-uuid}))))))))
                        ;; Mark receipt pending-restore synchronously so repeated delete-file! inside the
                        ;; same savepoint does not re-select this receipt, and defer backup cleanup until commit.
                        (let [finalize! (fn []
                                          (reset! restored? true)
                                          (when pending-restore? (reset! pending-restore? false))
                                          (cleanup-receipt-backup! receipt)
                                          (delete-quietly! sp-local-bak)
                                          (delete-quietly! sp-remote-bak))]
                          (if after-commit!
                            (do
                              (when pending-restore? (reset! pending-restore? true))
                              (after-commit! finalize!))
                            (finalize!)))
                        {:ok? true :status :restored}
                        (finally
                          (when-not @sp-owned?
                            (delete-quietly! sp-local-bak)
                            (delete-quietly! sp-remote-bak))))))))))]
      (try
        (if (and sql store)
          (sql store true (fn [{:keys [query execute! after-commit! after-rollback! depth rolling-back-tx-id]}]
                            (run-locked! query execute! after-commit! after-rollback! depth rolling-back-tx-id)))
          (run-locked! nil nil nil nil 1 nil))
        (catch Exception e
          (binding [*out* *err*]
            (println "Attachment rollback error:" (ex-message e)))
          (let [pin (or baseline-pin
                        (when-let [{:keys [has? row]} @resolved-baseline-ref]
                          (when has? (atom {:has? true :row row}))))
                retry-receipt (if pin (assoc receipt :baseline-pin pin) receipt)]
            (record-failed-recovery!
              (cond-> {:dedup-key self-dedup-key
                       :op :restore-upload-state :uuid target-uuid :rel-lower rel-lower
                       :error (ex-message e)
                       :backup-paths (vec (keep #(when % (str %)) [bak-path remote-bak-path]))
                       :retry! #(boolean (:ok? (restore-upload-state! retry-receipt restore-sql?)))}
                pin (assoc :baseline-pin pin)
                (seq owner-tx-path) (assoc :tx-path owner-tx-path))))
          {:ok? false :status :failed :error e})))))

(defn- with-import-tx!
  "Execute `f` inside an import rollback scope on the current thread.
  Both overwrite and ordinary-create uploads register receipts; nested successful scopes
  transfer receipts to their parent, and outermost backup cleanup is deferred until both
  the scope AND any enclosing SQLite write transaction commit."
  [context store f]
  (let [prev (.get import-scope-tl)
        scope (atom {:receipts [] :by-uuid {}})
        after-commit! (when (and context store) (optional-entrypoint context :threads/after-commit!))]
    (.set import-scope-tl scope)
    (try
      (let [res (f)]
        (if prev
          (swap! prev (fn [p]
                        (let [s @scope]
                          (-> p
                              (update :receipts into (:receipts s))
                              (update :by-uuid #(merge-with into % (:by-uuid s)))))))
          (let [cleanup! #(doseq [r (:receipts @scope)]
                            (cleanup-receipt-backup! r))]
            (if after-commit!
              (after-commit! store cleanup!)
              (cleanup!))))
        res)
      (catch Throwable t
        (doseq [r (rseq (:receipts @scope))]
          (try
            (let [res (restore-upload-state! r true)]
              (when (and (not (:ok? res)) (:error res))
                (.addSuppressed t ^Throwable (:error res))))
            (catch Exception cleanup (.addSuppressed t cleanup))))
        (throw t))
      (finally
        (if prev
          (.set import-scope-tl prev)
          (.remove import-scope-tl))))))

(defn- make-upload-receipt [base {:keys [published-id] :as extra}]
  (merge {:receipt-id (str (UUID/randomUUID))
          :existing-row nil :had-local? false :prior-disk-id nil :replaced? false
          :bak-path nil :remote-bak-path nil :remote-bak-sha256 nil
          :current-disk-id (atom published-id)
          :restored? (atom false) :pending-restore? (atom false)}
         base
         extra))

(defn- schedule-video-enqueue! [after-commit! context store uuid display-name ^Path dest]
  (when (and after-commit! (video-attachment? display-name nil))
    (after-commit! #(enqueue-video-file! context store {:uuid uuid :name display-name :abs-path (str dest)}))))

(defn- upload!
  "Stream bytes directly into `<workspace>/<rel-path>` (with case-insensitive
  collision suffixing unless `:overwrite?` is true) and record metadata in
  `workspace_files`."
  [context store {:keys [name path rel-path content-type input-stream bytes max-bytes overwrite? original-path]}]
  (let [raw-rel (or (not-empty rel-path) (not-empty path) (not-empty name))]
    (when-not raw-rel
      (throw (ex-info "Expected a workspace file name or relative path" {:reason :bad-request})))
    (let [requested-rel (workspace/normalize-rel-path raw-rel)
          stream (cond
                   (instance? InputStream input-stream) input-stream
                   (bytes? bytes) (ByteArrayInputStream. ^bytes bytes)
                   :else (throw (ex-info "Expected file bytes or InputStream" {:reason :bad-request})))
          limit (long (or max-bytes (max-upload-bytes context (workspace/display-name-of requested-rel) content-type)))
          _ (when (and (bytes? bytes) (> (alength ^bytes bytes) limit))
              (throw (ex-info (str "File exceeds maximum allowed size of " limit " bytes")
                              {:reason :payload-too-large :max-bytes limit})))
          ^Path root (workspace-root context)
          ^Path parent-dir (ensure-parent-dirs! context root requested-rel)
          ^Path tmp-path (.resolve parent-dir (str ".tmp-" (UUID/randomUUID)))
          sql (when store (sql-entrypoint context))
          assert-ns! #(assert-non-surrogate-path! context %)
          receipt-ctx {:context context :store store :sql sql :root root :parent-dir parent-dir}]
      (Files/createFile tmp-path (workspace/child-private-mode-attrs tmp-path "rw-------"))
      (try
        (let [{:keys [byte-size sha256 md5]} (stream-to-file! stream tmp-path limit true)
              md5-hex (or md5 "")
              with-write-tx (fn [f]
                              (if sql
                                (sql store true f)
                                (f {:query nil :execute! nil :after-commit! nil :after-rollback! nil})))]
          (if overwrite?
            (let [final-rel requested-rel
                  final-lower (workspace/rel-path-lower final-rel)
                  display-name (workspace/display-name-of final-rel)
                  ctype (guess-content-type display-name content-type)]
              (loop [attempt 0]
                (when (>= attempt max-publish-retries)
                  (throw (ex-info "Too many concurrent collisions overwriting workspace file"
                                  {:reason :conflict :path final-rel})))
                (let [attempt-res
                      (try
                        (with-write-tx
                          (fn [{:keys [query after-commit! after-rollback! depth tx-path]}]
                            (locking (dest-lock root final-lower)
                              (let [^Path dest (workspace/resolve-contained-path!
                                                 root final-rel
                                                 {:assert-non-surrogate! assert-ns!})
                                    _ (when (Files/isDirectory dest no-links-arr)
                                        (throw (ex-info (str "Target workspace path is a directory: " final-rel)
                                                        {:reason :conflict :path final-rel})))
                                    existing-row (query-wf-by-rel query final-lower)
                                    existing-uuid (:uuid existing-row)
                                    target-uuid (or existing-uuid (str (UUID/randomUUID)))
                                    had-local? (workspace/regular-workspace-file? dest)
                                    prior-disk-id (when had-local? (file-identity parent-dir dest))
                                    ^Path bak-path (when had-local?
                                                     (snapshot-local-file! dest parent-dir ".bak-"))
                                    remote-bak-info
                                    (if (and existing-uuid (remote-storage-base context))
                                      (try
                                        (remote-fetch-to-file!
                                          context existing-uuid parent-dir ".rbak-"
                                          (max-recovery-backup-bytes context
                                                                     (or (:name existing-row) display-name)
                                                                     (:content_type existing-row))
                                          (expected-remote-sha256 existing-uuid existing-row))
                                        (catch Throwable t
                                          (delete-quietly! bak-path)
                                          (throw t)))
                                      {:state (if (remote-storage-base context) :absent :none) :path nil})
                                    ^Path remote-bak-path (:path remote-bak-info)
                                    remote-bak-sha256 (:sha256 remote-bak-info)
                                    remote-prev-state (:state remote-bak-info)
                                    replaced? (boolean (or existing-uuid had-local?))
                                    owner-path (owner-tx-path tx-path)
                                    {accepted-rollback-rows :accepted-rows
                                     root-baseline-row :root-row
                                     baseline-stack :baseline-stack}
                                    (push-scoped-baseline! root final-lower existing-row after-commit! after-rollback!
                                                           (max 1 (dec (long (or depth 1))))
                                                           owner-path)
                                    expected-pub-gen (if existing-uuid
                                                       (inc (long (or (:write_gen existing-row) 0)))
                                                       1)
                                    remote-put? (volatile! false)
                                    published-id (volatile! nil)
                                    published-ts (volatile! nil)
                                    backup-owned? (volatile! false)
                                    rollback-hooked? (volatile! false)
                                    make-receipt (fn []
                                                   (make-upload-receipt
                                                     receipt-ctx
                                                     {:rel-lower final-lower :dest dest :target-uuid target-uuid
                                                      :existing-row existing-row :root-baseline-row root-baseline-row
                                                      :owner-tx-path owner-path
                                                      :baseline-stack baseline-stack
                                                      :accepted-rollback-rows accepted-rollback-rows
                                                      :had-local? had-local? :prior-disk-id prior-disk-id :replaced? replaced?
                                                      :bak-path bak-path :remote-bak-path remote-bak-path
                                                      :remote-bak-sha256 remote-bak-sha256
                                                      :remote-prev-state remote-prev-state
                                                      :published-id @published-id :published-sha256 sha256
                                                      :published-updated-at @published-ts
                                                      :published-write-gen expected-pub-gen
                                                      :remote-put? @remote-put? :ctype ctype}))
                                    active-receipt (volatile! nil)]
                                (try
                                  (when (remote-storage-base context)
                                    ;; Transfer backup ownership and arm rollback BEFORE sending PUT so an
                                    ;; ambiguous lost HTTP reply cannot discard .rbak-/.bak- or skip recovery.
                                    (vreset! remote-put? true)
                                    (when after-rollback!
                                      (vreset! backup-owned? true)
                                      (vreset! rollback-hooked? true)
                                      (after-rollback! #(restore-upload-state! (or @active-receipt (make-receipt)) false)))
                                    (try
                                      (remote-put-file! context target-uuid tmp-path ctype)
                                      (record-remote-sha256! target-uuid sha256)
                                      (catch Throwable t
                                        (when (:definite-reject? (ex-data t))
                                          (vreset! remote-put? false))
                                        (throw t))))
                                  (let [disk-outcome (if had-local?
                                                       (do (move-overwrite! tmp-path dest) :ok)
                                                       (try
                                                         (publish-non-overwrite! tmp-path dest)
                                                         :ok
                                                         (catch FileAlreadyExistsException _
                                                           :retry)))]
                                    (if (= :retry disk-outcome)
                                      (let [res (restore-upload-state! (make-receipt) false)]
                                        (when-not (:ok? res)
                                          (vreset! backup-owned? true)
                                          (throw (or (:error res)
                                                     (ex-info "Failed to roll back remote upload before retry"
                                                              {:reason :storage-unavailable :uuid target-uuid}))))
                                        (vreset! remote-put? false)
                                        {:retry true})
                                      (do
                                        (vreset! published-id (file-identity parent-dir dest))
                                        (clear-rollback-alias! root final-lower)
                                        (let [ts (updated-at-for-file dest)
                                              _ (vreset! published-ts ts)
                                              orig (or original-path final-rel)
                                              receipt (make-receipt)
                                              _ (vreset! active-receipt receipt)
                                              scope (.get import-scope-tl)]
                                          (when (and after-rollback! (not @rollback-hooked?))
                                            (vreset! backup-owned? true)
                                            (vreset! rollback-hooked? true)
                                            (after-rollback! #(restore-upload-state! receipt false)))
                                          (let [{:keys [uuid created-at]}
                                                (if query
                                                  (let [r-sha (if @remote-put? sha256 "")
                                                        row (if existing-uuid
                                                              (or (first
                                                                    (query "UPDATE workspace_files
                                                                               SET rel_path = ?, name = ?, content_type = ?,
                                                                                   size_bytes = ?, sha256 = ?, md5 = ?, remote_sha256 = ?,
                                                                                   write_gen = coalesce(write_gen, 0) + 1,
                                                                                   original_path = coalesce(?, original_path),
                                                                                   updated_at = ?
                                                                             WHERE uuid = ? AND rel_path_lower = ?
                                                                             RETURNING uuid, created_at"
                                                                           final-rel display-name ctype byte-size sha256 md5-hex r-sha orig ts
                                                                           existing-uuid final-lower))
                                                                  (throw (ex-info "Workspace file changed concurrently during overwrite"
                                                                                  {:reason :conflict :path final-rel})))
                                                              (first
                                                                (query "INSERT INTO workspace_files
                                                                        (uuid, rel_path, rel_path_lower, name, content_type, size_bytes, sha256, md5, remote_sha256, write_gen, original_path, created_at, updated_at)
                                                                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?)
                                                                        RETURNING uuid, created_at"
                                                                       target-uuid final-rel final-lower display-name ctype byte-size sha256 md5-hex r-sha orig ts ts)))]
                                                    {:uuid (:uuid row) :created-at (:created_at row)})
                                                  {:uuid target-uuid :created-at ts})]
                                            (when (and after-commit! (not scope))
                                              (vreset! backup-owned? true)
                                              (after-commit! #(cleanup-receipt-backup! receipt)))
                                            (schedule-video-enqueue! after-commit! context store uuid display-name dest)
                                            (when scope
                                              (vreset! backup-owned? true)
                                              (register-scope-receipt! scope uuid receipt))
                                            {:doc {:uuid uuid :path final-rel :name display-name :content-type ctype
                                                   :byte-size byte-size :sha256 sha256 :md5 md5-hex :created-at created-at
                                                   :updated-at ts :original-path orig :replaced? replaced?}})))))
                                  (catch Throwable t
                                    (when-not @rollback-hooked?
                                      (let [res (restore-upload-state! (or @active-receipt (make-receipt)) false)]
                                        (when-not (:ok? res)
                                          (vreset! backup-owned? true)
                                          (when (:error res)
                                            (.addSuppressed t ^Throwable (:error res))))))
                                    (throw t))
                                  (finally
                                    (when (nil? sql)
                                      (pop-path-baseline! root final-lower))
                                    (when-not @backup-owned?
                                      (delete-quietly! bak-path)
                                      (delete-quietly! remote-bak-path))))))))
                        (catch Throwable db-err
                          (if (sqlite-unique-violation? db-err)
                            (throw (ex-info "Workspace file created concurrently under a different UUID"
                                            {:reason :conflict :path final-rel} db-err))
                            (throw db-err))))]
                  (if (:retry attempt-res)
                    (recur (inc attempt))
                    (:doc attempt-res)))))
            ;; Non-overwrite: disambiguate case-insensitively across live disk entries,
            ;; reclaiming stale DB rows whose disk files no longer exist (unless backed by remote storage).
            (let [remote? (some? (remote-storage-base context))
                  ^String dir-prefix (dir-prefix-of requested-rel)
                  dir-prefix-lower (when dir-prefix (.toLowerCase dir-prefix Locale/ROOT))]
              (loop [attempt 0
                     tried #{}]
                (when (>= attempt max-publish-retries)
                  (throw (ex-info "Too many concurrent collisions publishing workspace file"
                                  {:reason :conflict :path requested-rel})))
                (let [disk-lower (into #{}
                                       (map #(if dir-prefix-lower (str dir-prefix-lower %) %))
                                       (dir-entry-names-lower parent-dir))
                      taken? #(or (contains? tried %) (contains? disk-lower %))
                      cand-rel (workspace/disambiguate-rel-path requested-rel taken?)
                      cand-lower (workspace/rel-path-lower cand-rel)
                      display-name (workspace/display-name-of cand-rel)
                      ctype (guess-content-type display-name content-type)
                      attempt-res
                      (try
                        (with-write-tx
                          (fn [{:keys [query execute! after-commit! after-rollback! depth tx-path]}]
                            (locking (dest-lock root cand-lower)
                              (if (Files/exists (.resolve parent-dir display-name) no-links-arr)
                                {:retry true}
                                (let [stale-check
                                      (when-let [existing (query-wf-by-rel query cand-lower)]
                                        (let [^Path existing-path (try
                                                                    (workspace/resolve-contained-path!
                                                                      root (:rel_path existing)
                                                                      {:assert-non-surrogate! assert-ns! :must-exist? false})
                                                                    (catch Exception _ nil))]
                                          ;; Inside an active import scope, disambiguate instead of reclaiming/cascading an existing DB row.
                                          (if (or remote?
                                                  (some? (.get import-scope-tl))
                                                  (and existing-path (Files/exists existing-path no-links-arr)))
                                            {:live? true}
                                            {:stale-row existing})))]
                                  (if (:live? stale-check)
                                    {:retry true}
                                    (let [^Path dest (workspace/resolve-contained-path!
                                                       root cand-rel
                                                       {:assert-non-surrogate! assert-ns!})
                                          publish-res (try
                                                        {:ok (publish-non-overwrite! tmp-path dest)}
                                                        (catch FileAlreadyExistsException _
                                                          {:retry true}))]
                                      (if (:retry publish-res)
                                        {:retry true}
                                        (let [published-id (file-identity parent-dir dest)
                                              _ (clear-rollback-alias! root cand-lower)
                                              ts (updated-at-for-file dest)
                                              uuid (str (UUID/randomUUID))
                                              orig (or original-path cand-rel)
                                              stale-row (:stale-row stale-check)
                                              stale-uuid (:uuid stale-row)
                                              owner-path (owner-tx-path tx-path)
                                              {accepted-rollback-rows :accepted-rows
                                               root-baseline-row :root-row
                                               baseline-stack :baseline-stack}
                                              (push-scoped-baseline! root cand-lower stale-row after-commit! after-rollback!
                                                                     (max 1 (dec (long (or depth 1))))
                                                                     owner-path)
                                              remote-put-ref (volatile! remote?)
                                              make-create-receipt
                                              (fn []
                                                (make-upload-receipt
                                                  receipt-ctx
                                                  {:rel-lower cand-lower :dest dest :target-uuid uuid
                                                   :post-rollback-row stale-row
                                                   :root-baseline-row root-baseline-row
                                                   :owner-tx-path owner-path
                                                   :baseline-stack baseline-stack
                                                   :accepted-rollback-rows accepted-rollback-rows
                                                   :remote-prev-state (if @remote-put-ref :absent :none)
                                                   :published-id published-id :published-sha256 sha256
                                                   :published-updated-at ts :published-write-gen 1
                                                   :remote-put? @remote-put-ref :ctype ctype}))
                                              active-create-receipt (volatile! nil)
                                              _ (when after-rollback!
                                                  (after-rollback! #(restore-upload-state! (or @active-create-receipt (make-create-receipt)) false)))
                                              _ (try
                                                  (when remote?
                                                    (remote-put-file! context uuid dest ctype)
                                                    (record-remote-sha256! uuid sha256))
                                                  (catch Throwable e
                                                    (when (:definite-reject? (ex-data e))
                                                      (vreset! remote-put-ref false))
                                                    (when (nil? after-rollback!)
                                                      (pop-path-baseline! root cand-lower)
                                                      (delete-if-same-file! parent-dir dest published-id)
                                                      (when @remote-put-ref
                                                        (try
                                                          (remote-delete-file! context uuid)
                                                          (catch Exception del-err
                                                            (.addSuppressed e del-err)
                                                            (record-failed-recovery!
                                                              {:op :create-remote-cleanup :uuid uuid :rel-lower cand-lower
                                                               :error (ex-message del-err)
                                                               :retry! (fn []
                                                                         (remote-delete-file! context uuid)
                                                                         true)})))))
                                                    (throw e)))
                                              receipt (make-create-receipt)
                                              _ (vreset! active-create-receipt receipt)
                                              scope (.get import-scope-tl)]
                                          (when (nil? sql)
                                            (pop-path-baseline! root cand-lower))
                                          (when execute!
                                            (when stale-uuid
                                              (execute! "DELETE FROM workspace_files WHERE uuid = ?" stale-uuid))
                                            (insert-wf-row! execute! false uuid cand-rel cand-lower display-name ctype byte-size sha256 md5-hex (if @remote-put-ref sha256 "") orig ts ts))
                                          (if after-commit!
                                            (after-commit! #(delete-quietly! tmp-path))
                                            (delete-quietly! tmp-path))
                                          (schedule-video-enqueue! after-commit! context store uuid display-name dest)
                                          (register-scope-receipt! scope uuid receipt)
                                          {:doc {:uuid uuid :path cand-rel :name display-name :content-type ctype
                                                 :byte-size byte-size :sha256 sha256 :md5 md5-hex :created-at ts
                                                 :updated-at ts :original-path orig}})))))))))
                        (catch Throwable e
                          (if (sqlite-unique-violation? e)
                            {:retry true}
                            (throw e))))]
                  (if (:retry attempt-res)
                    (recur (inc attempt) (conj tried cand-lower))
                    (:doc attempt-res)))))))
        (catch Throwable e
          (try (Files/deleteIfExists tmp-path)
               (catch Exception cleanup-err (.addSuppressed e cleanup-err)))
          (throw e))
        (finally
          (delete-quietly! tmp-path))))))

(defn- canonical-disk-rel-path [^Path root ^Path target ^String fallback-rel]
  (try
    (if (fs/windows-os?)
      fallback-rel
      (let [^Path real-root (.toRealPath root no-links-arr)
            ^Path real-target (.toRealPath target no-links-arr)
            rel (str/join "/" (map str (iterator-seq (.iterator (.relativize real-root real-target)))))]
        (if (workspace/valid-rel-path? rel) rel fallback-rel)))
    (catch Exception _ fallback-rel)))

(defn- lazy-register-disk-file!
  "Lazily register an existing regular file on disk inside `workspace_files` and
  return its descriptor map."
  ([context store ^Path root ^String rel-path ^Path disk-path]
   (lazy-register-disk-file! context store root rel-path disk-path true))
  ([context store ^Path root ^String rel-path ^Path disk-path compute-hash?]
   (let [actual-rel (canonical-disk-rel-path root disk-path rel-path)
         actual-lower (workspace/rel-path-lower actual-rel)
         display-name (workspace/display-name-of actual-rel)
         ctype (guess-content-type display-name nil)
         {:keys [byte-size sha256]} (if compute-hash?
                                      (hash-disk-file disk-path)
                                      {:byte-size (Files/size disk-path) :sha256 ""})
         ts (updated-at-for-file disk-path)
         fresh-uuid (str (UUID/randomUUID))]
     (if store
       (let [sql (sql-entrypoint context)
             row (sql store true
                      (fn [{:keys [query execute!]}]
                        (insert-wf-row! execute! true fresh-uuid actual-rel actual-lower display-name ctype byte-size sha256 actual-rel ts ts)
                        (query-wf-by-rel query actual-lower)))]
         (row->descriptor root row disk-path))
       {:uuid fresh-uuid
        :unindexed? true
        :path actual-rel
        :name display-name
        :content-type ctype
        :byte-size byte-size
        :sha256 sha256
        :file (.toFile disk-path)
        :abs-path (str disk-path)
        :created-at ts
        :updated-at ts
        :original-path actual-rel}))))

(defn- parse-ref [ref-or-opts]
  (cond
    (string? ref-or-opts)
    (do
      (when (str/blank? ref-or-opts)
        (throw (ex-info "Expected a workspace file UUID or relative path" {:reason :bad-request})))
      {:any ref-or-opts})

    (map? ref-or-opts)
    (let [u (some-> (:uuid ref-or-opts) str str/trim not-empty)
          raw-p (cond
                  (some? (:rel-path ref-or-opts)) (str (:rel-path ref-or-opts))
                  (some? (:path ref-or-opts)) (str (:path ref-or-opts))
                  :else nil)
          p (when (and raw-p (not (str/blank? raw-p))) raw-p)]
      (when-not (or u p)
        (throw (ex-info "Expected :uuid or :path to resolve workspace file" {:reason :bad-request})))
      (cond-> {}
        u (assoc :uuid u)
        p (assoc :path p)))

    :else
    (throw (ex-info "Expected a workspace file UUID, relative path, or map" {:reason :bad-request}))))

(defn- lookup-file-ref-with
  "Locate a workspace file using an explicit `query` function (or nil for disk-only)."
  [query ^Path root assert-ns! {:keys [uuid path any]}]
  (let [find-by-path
        (fn [raw-path]
          (let [norm (workspace/normalize-rel-path raw-path)
                lower (workspace/rel-path-lower norm)]
            (if-let [row (query-wf-by-rel query lower)]
              {:row row}
              (let [^Path target (workspace/resolve-contained-path!
                                   root norm
                                   {:assert-non-surrogate! assert-ns! :must-exist? false})]
                (when (workspace/regular-workspace-file? target)
                  {:disk-rel norm :disk-path target})))))]
    (cond
      uuid (when-let [row (query-wf-by-uuid query uuid)] {:row row})
      path (find-by-path path)
      any (if-let [row (query-wf-by-uuid query any)]
            {:row row}
            (find-by-path any)))))

(defn- lookup-file-ref
  "Locate a workspace file by parsed ref (`:uuid`, `:path`, or `:any`).
  Returns `{:row db-row}`, `{:disk-rel norm :disk-path target}`, or `nil`."
  [sql store ^Path root assert-ns! parsed-ref]
  (let [read-query (when (and sql store)
                     (fn [q & params]
                       (sql store false (fn [{:keys [query]}] (apply query q params)))))]
    (lookup-file-ref-with read-query root assert-ns! parsed-ref)))

(defn- row-stale? [row live-size ^Instant mtime]
  (let [^Instant row-updated (try (when (string? (:updated_at row))
                                    (Instant/parse (:updated_at row)))
                                  (catch Exception _ nil))]
    (or (not= live-size (long (or (:size_bytes row) -1)))
        (str/blank? (str (:sha256 row)))
        (nil? row-updated)
        (and mtime (.isAfter mtime row-updated)))))

(defn- resolve-file
  "Resolve a workspace file globally by UUID, workspace-relative path, or `{:uuid :path}` map.
  Lazily indexes valid regular files already on disk in `<workspace>` and refreshes live byte-size.
  Pass `{:compute-hash? false}` on streaming/Range paths to avoid synchronous full-file SHA-256 hashing.
  Pass `{:read-only? true}` to avoid opening any SQLite write transaction (e.g. while holding a path stripe)."
  ([context store ref-or-opts] (resolve-file context store ref-or-opts {}))
  ([context store ref-or-opts {:keys [compute-hash? read-only?] :or {compute-hash? true read-only? false}}]
   (let [^Path root (workspace-root context)
         sql (when store (sql-entrypoint context))
         assert-ns! #(assert-non-surrogate-path! context %)
         verify-row (fn [row]
                      (when row
                        (let [rel-lower (workspace/rel-path-lower (:rel_path row))
                              ^Path initial-target (workspace/resolve-contained-path!
                                                     root (:rel_path row)
                                                     {:assert-non-surrogate! assert-ns! :must-exist? false})
                              ^Path target (if (and (workspace/regular-workspace-file? initial-target)
                                                    (nil? (matching-pending-invalidation root rel-lower initial-target row)))
                                             initial-target
                                             (remote-hydrate-file! context sql store root row assert-ns!))]
                          (when (and target (workspace/regular-workspace-file? target))
                            (when-let [live-size (try (Files/size target)
                                                      (catch NoSuchFileException _ nil))]
                              (let [^Instant mtime (try (.toInstant (Files/getLastModifiedTime target no-links-arr))
                                                        (catch Exception _ nil))
                                    stale? (row-stale? row live-size mtime)]
                                (if (and stale? compute-hash? (not read-only?))
                                  ;; Single-flight per-file rehash using canonical SQLite writer -> dest-lock order.
                                  (let [rehash!
                                        (fn [tx-query tx-execute! after-commit! after-rollback! depth tx-path]
                                          (locking (dest-lock root rel-lower)
                                            (let [cur-row (if tx-query
                                                            (query-wf-by-uuid tx-query (:uuid row))
                                                            row)]
                                              (when (and cur-row (workspace/regular-workspace-file? target))
                                                (when-let [cur-size (try (Files/size target)
                                                                         (catch NoSuchFileException _ nil))]
                                                  (let [cur-mtime (try (.toInstant (Files/getLastModifiedTime target no-links-arr))
                                                                       (catch Exception _ nil))]
                                                    (if (row-stale? cur-row cur-size cur-mtime)
                                                      (when-let [{:keys [byte-size sha256]}
                                                                 (try (hash-disk-file target)
                                                                      (catch NoSuchFileException _ nil))]
                                                        (let [eff-ts (updated-at-for-file target)]
                                                          ;; Preserve pre-rehash remote digest and predecessor baseline for nested rollbacks.
                                                          (record-remote-sha256-if-absent! (:uuid cur-row) (:sha256 cur-row))
                                                          (when (and tx-execute! (or after-commit! after-rollback!))
                                                            (push-scoped-baseline! root rel-lower cur-row after-commit! after-rollback!
                                                                                   (max 1 (dec (long (or depth 1))))
                                                                                   (owner-tx-path tx-path)))
                                                          (when tx-execute!
                                                            (tx-execute! "UPDATE workspace_files
                                                                             SET size_bytes = ?, sha256 = ?,
                                                                                 md5 = CASE WHEN sha256 = ? THEN md5 ELSE '' END,
                                                                                 remote_sha256 = CASE WHEN remote_sha256 = '' THEN sha256 ELSE remote_sha256 END,
                                                                                 updated_at = ?
                                                                           WHERE uuid = ?"
                                                                         byte-size sha256 sha256 eff-ts (:uuid cur-row)))
                                                          (row->descriptor root
                                                                           (assoc cur-row :size_bytes byte-size :sha256 sha256
                                                                                  :md5 (if (= sha256 (:sha256 cur-row)) (or (:md5 cur-row) "") "")
                                                                                  :updated_at eff-ts)
                                                                           target)))
                                                      (row->descriptor root cur-row target))))))))]
                                    (if (and sql store)
                                      (sql store true (fn [{:keys [query execute! after-commit! after-rollback! depth tx-path]}]
                                                        (rehash! query execute! after-commit! after-rollback! depth tx-path)))
                                      (rehash! nil nil nil nil 1 nil)))
                                  (row->descriptor root row target))))))))]
     (when-let [{:keys [row disk-rel disk-path]} (lookup-file-ref sql store root assert-ns! (parse-ref ref-or-opts))]
       (if row
         (verify-row row)
         (lazy-register-disk-file! context (when-not read-only? store) root disk-rel disk-path
                                   (and compute-hash? (not read-only?))))))))

(defn- normalize-prefix [raw]
  (when (and (some? raw) (not (str/blank? (str raw))))
    (let [s (str/trim (str raw))
          trailing-slash? (str/ends-with? s "/")
          core (if trailing-slash? (str/replace s #"/+$" "") s)]
      (when (str/blank? core)
        (throw (ex-info "Invalid workspace file prefix" {:reason :bad-request :prefix raw})))
      (let [norm (workspace/normalize-rel-path core)]
        (str (.toLowerCase norm Locale/ROOT) (when trailing-slash? "/"))))))

(defn- walk-workspace-files
  "Walk regular non-symlink files inside `root`, skipping hidden dotfiles (including
  `.cordis*`, `.edit*`, `.search-index*`, `.tmp-*`), symlinks, and Windows reparse points.
  When `norm-prefix` is non-nil, prunes unrelated subdirectories during traversal."
  ([context ^Path root] (walk-workspace-files context root nil))
  ([context ^Path root ^String norm-prefix]
   (let [out (java.util.ArrayList.)]
     (letfn [(walk-dir! [^Path dir rel-prefix]
               (with-open [ds (Files/newDirectoryStream dir)]
                 (doseq [^Path entry ds]
                   (let [fname (str (.getFileName entry))]
                     (when-not (or (str/blank? fname)
                                   (str/starts-with? fname ".")
                                   (Files/isSymbolicLink entry))
                       (let [surrogate-ok? (try
                                             (assert-non-surrogate-path! context entry)
                                             true
                                             (catch clojure.lang.ExceptionInfo e
                                               (if (= :reparse-check-unavailable (:reason (ex-data e)))
                                                 (throw e)
                                                 false))
                                             (catch Throwable _ false))]
                         (when surrogate-ok?
                           (let [rel (if rel-prefix (str rel-prefix "/" fname) fname)]
                             (cond
                               (Files/isDirectory entry no-links-arr)
                               (when (workspace/valid-rel-path? rel)
                                 (let [dir-prefix (str (workspace/rel-path-lower rel) "/")]
                                   (when (or (nil? norm-prefix)
                                             (str/starts-with? dir-prefix norm-prefix)
                                             (str/starts-with? norm-prefix dir-prefix))
                                     (walk-dir! entry rel))))

                               (workspace/regular-workspace-file? entry)
                               (when (workspace/valid-rel-path? rel)
                                 (let [rel-lower (workspace/rel-path-lower rel)]
                                   (when (or (nil? norm-prefix) (str/starts-with? rel-lower norm-prefix))
                                     (.add out {:rel-path rel
                                                :rel-lower rel-lower
                                                :path entry})))))))))))))]
       (when (and (Files/isDirectory root no-links-arr) (not (Files/isSymbolicLink root)))
         (walk-dir! root nil)))
     (vec (sort-by (juxt :rel-lower :rel-path) out)))))

(defn- prefix-upper-bound ^String [^String s]
  (when (and s (pos? (.length s)))
    (let [n (.length s)
          cp (.codePointBefore s n)
          prefix-len (- n (Character/charCount cp))]
      (when (< cp 0x10FFFF)
        (let [next-cp (if (= cp 0xD7FF) 0xE000 (inc cp))]
          (str (.substring s 0 prefix-len) (String. (Character/toChars next-cp))))))))

(defn- list-files
  "Walk `<workspace>`, lazily index untracked regular files on the returned page
  in `workspace_files`, omit files missing from disk, deduplicate case-insensitively,
  and return `{:files [...] :total n}` (plus `:next-offset`)."
  ([context store] (list-files context store {}))
  ([context store {:keys [prefix offset limit]}]
   (let [^Path root (workspace-root context)
         ^String norm-prefix (normalize-prefix prefix)
         off (long (max 0 (long (or offset 0))))
         lim (long (min 500 (max 1 (long (or limit 200)))))
         raw-disk-entries (walk-workspace-files context root norm-prefix)
         sql (when store (sql-entrypoint context))
         existing-by-lower (if sql
                             (sql store false
                                  (fn [{:keys [query]}]
                                    (into {} (map (juxt :rel_path_lower identity))
                                          (cond
                                            (nil? norm-prefix)
                                            (query (str "SELECT " wf-cols " FROM workspace_files"))

                                            (prefix-upper-bound norm-prefix)
                                            (query (str "SELECT " wf-cols " FROM workspace_files
                                                         WHERE rel_path_lower >= ? AND rel_path_lower < ?")
                                                   norm-prefix (prefix-upper-bound norm-prefix))

                                            :else
                                            (query (str "SELECT " wf-cols " FROM workspace_files
                                                         WHERE substr(rel_path_lower, 1, ?) = ?")
                                                   (.codePointCount norm-prefix 0 (.length norm-prefix))
                                                   norm-prefix)))))
                             {})
         disk-entries (let [grouped (group-by :rel-lower raw-disk-entries)]
                        (->> (sort (keys grouped))
                             (mapv (fn [rl]
                                     (let [cands (get grouped rl)
                                           db-rel (:rel_path (get existing-by-lower rl))]
                                       (or (when db-rel (some #(when (= db-rel (:rel-path %)) %) cands))
                                           (first (sort-by :rel-path cands))))))))
         disk-by-lower (into {} (map (juxt :rel-lower identity)) disk-entries)
         remote? (some? (remote-storage-base context))
         remote-only-rows (if remote?
                            (->> (vals existing-by-lower)
                                 (remove #(contains? disk-by-lower (:rel_path_lower %)))
                                 (sort-by (juxt :rel_path_lower :rel_path)))
                            [])
         combined (if (seq remote-only-rows)
                    (vec (sort-by (fn [item]
                                    (if (:remote-only? item)
                                      [(:rel_path_lower (:row item)) (:rel_path (:row item))]
                                      [(:rel-lower item) (:rel-path item)]))
                                  (concat disk-entries
                                          (map #(hash-map :remote-only? true :row %) remote-only-rows))))
                    disk-entries)
         total (count combined)
         page-items (vec (take lim (drop off combined)))
         page-missing (filterv #(and (not (:remote-only? %))
                                     (not (contains? existing-by-lower (:rel-lower %))))
                               page-items)
         sized-missing (into []
                             (keep (fn [{:keys [rel-path rel-lower path]}]
                                     (when-let [byte-size (try (Files/size path)
                                                               (catch NoSuchFileException _ nil))]
                                       (let [display-name (workspace/display-name-of rel-path)
                                             ctype (guess-content-type display-name nil)
                                             ts (updated-at-for-file path)]
                                         {:uuid (str (UUID/randomUUID))
                                          :rel_path rel-path
                                          :rel_path_lower rel-lower
                                          :name display-name
                                          :content_type ctype
                                          :size_bytes byte-size
                                          :sha256 ""
                                          :original_path rel-path
                                          :created_at ts
                                          :updated_at ts}))))
                             page-missing)
         all-by-lower
         (if (and (seq sized-missing) sql)
           (sql store true
                (fn [{:keys [query execute!]}]
                  (reduce
                    (fn [acc {:keys [uuid rel_path rel_path_lower name content_type size_bytes sha256 original_path created_at updated_at] :as row}]
                      (let [inserted (insert-wf-row! execute! true uuid rel_path rel_path_lower name content_type size_bytes sha256 original_path created_at updated_at)]
                        (if (pos? inserted)
                          (assoc acc rel_path_lower row)
                          (if-let [raced (query-wf-by-rel query rel_path_lower)]
                            (assoc acc rel_path_lower raced)
                            acc))))
                    existing-by-lower
                    sized-missing)))
           existing-by-lower)
         page (into []
                    (keep (fn [item]
                            (if (:remote-only? item)
                              (dissoc (row->descriptor root (:row item) nil nil) :file :abs-path :original-path)
                              (let [{:keys [rel-path rel-lower path]} item]
                                (when-let [sz (try (Files/size path) (catch NoSuchFileException _ nil))]
                                  (if-let [row (get all-by-lower rel-lower)]
                                    (dissoc (row->descriptor root row path sz)
                                            :file :abs-path :original-path)
                                    (let [display-name (workspace/display-name-of rel-path)
                                          ts (now-str)]
                                      {:uuid (str (UUID/randomUUID))
                                       :path rel-path
                                       :name display-name
                                       :content-type (guess-content-type display-name nil)
                                       :byte-size (long sz)
                                       :sha256 ""
                                       :created-at ts
                                       :updated-at ts})))))))
                    page-items)
         consumed (+ off (count page-items))
         next-offset (when (< consumed total) consumed)]
     (cond-> {:files page :total total}
       next-offset (assoc :next-offset next-offset)))))

(defn- stream-file-info [^Path path]
  (let [path (.toAbsolutePath path)
        dir (.getParent path)
        attrs (stream-attributes dir path)]
    (when (get attrs "isRegularFile")
      {:byte-size (get attrs "size")
       :stream-version attrs
       :stream-current? #(= attrs (stream-attributes dir path))})))

(defn- open-content
  "Resolve a workspace file globally (no thread/case scope required) and enforce
  symlink-free / non-surrogate containment under `<workspace>`."
  [context store ref-or-opts]
  (let [doc (or (resolve-file context store ref-or-opts {:compute-hash? false})
                (throw (ex-info "Workspace file not found" {:reason :not-found})))
        ^Path root (workspace-root context)
        sql (when store (sql-entrypoint context))
        rel-lower (workspace/rel-path-lower (:path doc))
        doc-uuid (:uuid doc)
        doc-gen {:uuid doc-uuid :sha256 (:sha256 doc) :updated_at (:updated-at doc)}
        ^Path target (workspace/resolve-contained-path!
                       root (:path doc)
                       {:assert-non-surrogate! #(assert-non-surrogate-path! context %)
                        :must-exist? true})
        base-info (or (stream-file-info target)
                      (throw (ex-info "Workspace file not found" {:reason :not-found})))
        row-matches? (fn []
                       (if (and sql store doc-uuid)
                         (let [cur (find-fresh-row-gen sql store rel-lower)]
                           (row-matches-gen? cur doc-gen))
                         true))
        _ (when-not (row-matches?)
            (throw (ex-info "Workspace file changed during open" {:reason :not-found})))
        base-current? (:stream-current? base-info)
        info (assoc base-info :stream-current? #(and (base-current?) (row-matches?)))]
    (assoc info
           :uuid doc-uuid
           :path (:path doc)
           :name (:name doc)
           :sha256 (:sha256 doc)
           :content-type (guess-content-type (:name doc) (:content-type doc))
           :stream-root root
           :file (.toFile target)
           :abs-path (str target))))

(defn- delete-file!
  "Delete a workspace file from disk (after containment check) and remove its
  `workspace_files` metadata row. Inside an active `with-import-tx!` rollback scope,
  deleting a replaced UUID restores the prior version instead of destroying it."
  [context store ref-or-opts]
  (let [parsed-ref (parse-ref ref-or-opts)
        scope (.get import-scope-tl)
        lookup-uuid (some-> (or (:uuid parsed-ref) (:any parsed-ref)) str str/trim not-empty)
        scope-receipts (when (and scope lookup-uuid)
                         (get-in @scope [:by-uuid lookup-uuid]))]
    (let [newest-replaced (some #(when (and (:replaced? %) (not @(:restored? %))) %)
                                (rseq (vec scope-receipts)))
          newest-pending? (boolean (and newest-replaced
                                        (:pending-restore? newest-replaced)
                                        @(:pending-restore? newest-replaced)))]
      (cond
        ;; Newest unfinalized receipt is already pending restore inside the active savepoint:
        ;; stay idempotent instead of skipping to an older stacked receipt or ordinary SQL DELETE.
        newest-pending?
        {:deleted false
         :restored false
         :already-restored true
         :uuid (:target-uuid newest-replaced)
         :path (or (:rel_path (:existing-row newest-replaced))
                   (str (.getFileName ^Path (:dest newest-replaced))))}

        newest-replaced
        (let [res (restore-upload-state! newest-replaced true)]
          (when-not (:ok? res)
            (throw (or (:error res)
                       (ex-info "Failed to restore overwritten workspace file"
                                {:reason :storage-unavailable :uuid (:target-uuid newest-replaced)}))))
          {:deleted false
           :restored (= :restored (:status res))
           :uuid (:target-uuid newest-replaced)
           :path (or (:rel_path (:existing-row newest-replaced))
                     (str (.getFileName ^Path (:dest newest-replaced))))})

        :else
        (let [^Path root (workspace-root context)
            sql (when store (sql-entrypoint context))
            assert-ns! #(assert-non-surrogate-path! context %)
            resolved (when-let [{:keys [row disk-rel]} (lookup-file-ref sql store root assert-ns! parsed-ref)]
                       (if row
                         {:uuid (:uuid row) :path (:rel_path row)}
                         {:uuid nil :path disk-rel}))]
        (when-not resolved
          (throw (ex-info "Workspace file not found" {:reason :not-found})))
        (let [initial-rel (:path resolved)
              target-lower (workspace/rel-path-lower initial-rel)
              initial-uuid (:uuid resolved)
              do-delete!
              (fn [tx-query tx-execute! after-commit! after-rollback! depth tx-path]
                (locking (dest-lock root target-lower)
                  (let [live-row (cond
                                   (and tx-query initial-uuid)
                                   (or (query-wf-by-uuid tx-query initial-uuid)
                                       (throw (ex-info "Workspace file not found" {:reason :not-found})))
                                   tx-query (query-wf-by-rel tx-query target-lower)
                                   :else nil)
                        target-uuid (or (:uuid live-row) initial-uuid)
                        target-rel (or (:rel_path live-row) initial-rel)
                        ^Path target (workspace/resolve-contained-path!
                                       root target-rel
                                       {:assert-non-surrogate! assert-ns! :must-exist? false})
                        _ (when (Files/isDirectory target no-links-arr)
                            (throw (ex-info "Cannot delete a directory via workspace file API"
                                            {:reason :bad-request :path target-rel})))
                        file-existed? (workspace/regular-workspace-file? target)
                        del-disk-id (when file-existed? (file-identity (.getParent target) target))
                        _ (when (and (nil? target-uuid) (not file-existed?))
                            (throw (ex-info "Workspace file not found" {:reason :not-found})))
                        remote? (and target-uuid (some? (remote-storage-base context)))
                        display-name (or (:name live-row) (workspace/display-name-of target-rel))
                        ctype (or (not-empty (:content_type live-row)) (guess-content-type display-name nil))
                        {accepted-rollback-rows :accepted-rows}
                        (push-scoped-baseline! root target-lower live-row after-commit! after-rollback!
                                               (max 1 (dec (long (or depth 1))))
                                               (owner-tx-path tx-path))
                        remote-bak-info (if (and remote? after-rollback!)
                                          (remote-fetch-to-file!
                                            context target-uuid root ".delbak-"
                                            (max-recovery-backup-bytes context display-name ctype)
                                            (expected-remote-sha256 target-uuid live-row))
                                          {:state :none :path nil})
                        ^Path remote-bak (:path remote-bak-info)
                        remote-bak-sha (:sha256 remote-bak-info)
                        remote-prev-state (:state remote-bak-info)
                        remote-attempted? (volatile! false)
                        remote-bak-owned? (volatile! false)]
                    (try
                      (when remote?
                        (when (and after-rollback! (= :present remote-prev-state))
                          ;; Transfer backup ownership and arm rollback BEFORE sending DELETE so an
                          ;; ambiguous lost reply cannot discard .delbak- or skip remote restoration.
                          (vreset! remote-bak-owned? true)
                          (let [candidates (conj (set accepted-rollback-rows) live-row)
                                restore-remote!
                                (fn restore-fn []
                                  (when @remote-attempted?
                                    (let [run-restore!
                                          (fn [tx-query]
                                            (locking (dest-lock root target-lower)
                                              (let [cur-row (when tx-query (query-wf-by-rel tx-query target-lower))
                                                    exact-match? (or (nil? live-row)
                                                                     (nil? tx-query)
                                                                     (boolean (some #(row-matches-gen? cur-row %) candidates)))
                                                    same-uuid-meta-advance?
                                                    (and (not exact-match?)
                                                         cur-row target-uuid (= target-uuid (:uuid cur-row))
                                                         (remote-blob-absent? context target-uuid))
                                                    should-restore? (or exact-match? same-uuid-meta-advance?)]
                                                (if-not should-restore?
                                                  (do (delete-quietly! remote-bak) true)
                                                  (do
                                                    (when-not (and remote-bak (Files/exists remote-bak no-links-arr))
                                                      (throw (ex-info "Remote backup missing during delete rollback"
                                                                      {:reason :storage-unavailable :uuid target-uuid})))
                                                    (remote-put-file! context target-uuid remote-bak ctype)
                                                    (record-remote-sha256! target-uuid (or remote-bak-sha (:sha256 live-row)))
                                                    (delete-quietly! remote-bak)
                                                    true)))))]
                                      (try
                                        (if (and sql store)
                                          (sql store true (fn [{:keys [query]}] (run-restore! query)))
                                          (run-restore! nil))
                                        (catch Exception e
                                          (binding [*out* *err*]
                                            (println "Attachment delete rollback error:" (ex-message e)))
                                          (record-failed-recovery!
                                            {:op :delete-remote-restore :uuid target-uuid :rel-lower target-lower
                                             :error (ex-message e)
                                             :backup-paths (vec (keep #(when % (str %)) [remote-bak]))
                                             :retry! #(boolean (restore-fn))})
                                          false)))))]
                            (after-rollback! restore-remote!)
                            (when after-commit!
                              (after-commit! #(delete-quietly! remote-bak)))))
                        (vreset! remote-attempted? true)
                        (try
                          (remote-delete-file! context target-uuid)
                          (catch Throwable t
                            (when (:definite-reject? (ex-data t))
                              (vreset! remote-attempted? false)
                              (vreset! remote-bak-owned? false))
                            (throw t))))
                      (when (and tx-execute! target-uuid)
                        (tx-execute! "DELETE FROM message_attachments WHERE file_uuid = ?" target-uuid)
                        (tx-execute! "DELETE FROM workspace_files WHERE uuid = ?" target-uuid))
                      (when file-existed?
                        (let [delete-local!
                              (fn []
                                (locking (dest-lock root target-lower)
                                  (when (or (nil? del-disk-id)
                                            (= del-disk-id (file-identity (.getParent target) target)))
                                    (Files/deleteIfExists target)
                                    (clear-rollback-alias! root target-lower))))]
                          (if after-commit!
                            (after-commit! delete-local!)
                            (delete-local!))))
                      (cond-> {:deleted true :path target-rel}
                        target-uuid (assoc :uuid target-uuid))
                      (finally
                        (when (nil? sql)
                          (pop-path-baseline! root target-lower))
                        (when-not @remote-bak-owned? (delete-quietly! remote-bak)))))))]
          (if (and sql store)
            (sql store true (fn [{:keys [query execute! after-commit! after-rollback! depth tx-path]}]
                              (do-delete! query execute! after-commit! after-rollback! depth tx-path)))
            (do-delete! nil nil nil nil 1 nil))))))))

(defn- sync-file!
  "Stage an immutable copy of a locally modified workspace file using the single canonical
  SQLite writer -> path stripe lock order, hash that exact snapshot once, push it to
  remote storage when configured (with rollback recovery on SQL failure), and update or
  register `workspace_files` from that exact snapshot."
  [context store ref-or-opts]
  (let [^Path root (workspace-root context)
        sql (when store (sql-entrypoint context))
        assert-ns! #(assert-non-surrogate-path! context %)
        parsed-ref (parse-ref ref-or-opts)
        remote? (some? (remote-storage-base context))]
    (when-let [{:keys [row disk-rel]} (lookup-file-ref sql store root assert-ns! parsed-ref)]
      (let [initial-rel (or (:rel_path row) disk-rel)
            rel-lower (workspace/rel-path-lower initial-rel)
            do-sync!
            (fn [tx-query tx-execute! after-commit! after-rollback! depth tx-path]
              (locking (dest-lock root rel-lower)
                (when-let [{:keys [row disk-rel disk-path]} (lookup-file-ref-with tx-query root assert-ns! parsed-ref)]
                  (let [^Path target (if row
                                       (workspace/resolve-contained-path!
                                         root (:rel_path row)
                                         {:assert-non-surrogate! assert-ns! :must-exist? false})
                                       disk-path)]
                    (when (and target (workspace/regular-workspace-file? target))
                      (let [^Path parent-dir (.getParent target)
                            ^Path snap (try (snapshot-local-file! target parent-dir ".sync-")
                                            (catch NoSuchFileException _ nil))]
                        (when snap
                          (let [prev-bak-ref (volatile! nil)
                                prev-state-ref (volatile! (if remote? :absent :none))
                                prev-bak-owned? (volatile! false)]
                            (try
                              (let [{:keys [byte-size sha256]} (hash-disk-file snap)
                                    eff-ts (updated-at-for-file target)
                                    actual-rel (if row (:rel_path row) (canonical-disk-rel-path root target disk-rel))
                                    actual-lower (workspace/rel-path-lower actual-rel)
                                    display-name (if row (:name row) (workspace/display-name-of actual-rel))
                                    ctype (if row
                                            (or (not-empty (:content_type row)) (guess-content-type display-name nil))
                                            (guess-content-type display-name nil))
                                    target-uuid (or (:uuid row) (str (UUID/randomUUID)))
                                    {accepted-rollback-rows :accepted-rows}
                                    (push-scoped-baseline! root actual-lower row after-commit! after-rollback!
                                                           (max 1 (dec (long (or depth 1))))
                                                           (owner-tx-path tx-path))
                                    sync-candidates (conj (set accepted-rollback-rows) row)
                                    prev-sha-ref (volatile! nil)
                                    remote-pushed? (volatile! false)
                                    rollback-hooked? (volatile! false)
                                    restore-remote!
                                    (fn restore-sync []
                                      (when @remote-pushed?
                                        (let [run-restore!
                                              (fn [tx-query]
                                                (locking (dest-lock root rel-lower)
                                                  (let [cur-row (when tx-query (query-wf-by-rel tx-query actual-lower))
                                                        still-pre-sync?
                                                        (or (nil? tx-query)
                                                            (boolean (some #(row-matches-gen? cur-row %) sync-candidates))
                                                            (boolean
                                                              (and cur-row row (= (:uuid row) (:uuid cur-row))
                                                                   (not (str/blank? (str (:sha256 row))))
                                                                   (= (str/lower-case (str (:sha256 row)))
                                                                      (str/lower-case (str (:sha256 cur-row)))))))]
                                                    (if-not still-pre-sync?
                                                      (do (delete-quietly! @prev-bak-ref) true)
                                                      (do
                                                        (case @prev-state-ref
                                                          :present
                                                          (do
                                                            (when-not (and @prev-bak-ref (Files/exists ^Path @prev-bak-ref no-links-arr))
                                                              (throw (ex-info "Remote sync backup missing during rollback"
                                                                              {:reason :storage-unavailable :uuid target-uuid})))
                                                            (remote-put-file! context target-uuid @prev-bak-ref ctype)
                                                            (record-remote-sha256! target-uuid (or @prev-sha-ref (:sha256 row))))
                                                          :absent
                                                          (remote-delete-file! context target-uuid)
                                                          nil)
                                                        (delete-quietly! @prev-bak-ref)
                                                        true)))))]
                                          (try
                                            (if (and sql store)
                                              (sql store true (fn [{:keys [query]}] (run-restore! query)))
                                              (run-restore! nil))
                                            (catch Exception e
                                              (binding [*out* *err*]
                                                (println "Attachment sync rollback error:" (ex-message e)))
                                              (record-failed-recovery!
                                                {:op :sync-remote-restore :uuid target-uuid :rel-lower actual-lower
                                                 :error (ex-message e)
                                                 :backup-paths (vec (keep #(when % (str %)) [@prev-bak-ref]))
                                                 :retry! #(boolean (restore-sync))})
                                              false)))))
                                    cleanup-prev-bak! #(delete-quietly! @prev-bak-ref)]
                                (try
                                  (when remote?
                                    (when row
                                      (let [expected-prev-sha
                                            (or (when-let [rs (:remote_sha256 row)]
                                                  (when-not (str/blank? (str rs)) (str rs)))
                                                (get-remote-sha256 target-uuid)
                                                (when-let [s (:sha256 row)]
                                                  (when-not (str/blank? (str s)) (str s))))
                                            {:keys [state path] fetched-sha :sha256}
                                            (remote-fetch-to-file!
                                              context target-uuid parent-dir ".syncbak-"
                                              (max-recovery-backup-bytes context display-name ctype)
                                              expected-prev-sha)]
                                        (vreset! prev-state-ref state)
                                        (vreset! prev-bak-ref path)
                                        (vreset! prev-sha-ref fetched-sha)))
                                    ;; Transfer ownership and arm rollback BEFORE PUT so ambiguous lost replies recover.
                                    (vreset! remote-pushed? true)
                                    (when after-rollback!
                                      (vreset! prev-bak-owned? true)
                                      (vreset! rollback-hooked? true)
                                      (after-rollback! restore-remote!))
                                    (when after-commit!
                                      (vreset! prev-bak-owned? true)
                                      (after-commit! cleanup-prev-bak!))
                                    (try
                                      (remote-put-file! context target-uuid snap ctype)
                                      (record-remote-sha256! target-uuid sha256)
                                      (catch Throwable t
                                        (when (:definite-reject? (ex-data t))
                                          (vreset! remote-pushed? false)
                                          (vreset! prev-bak-owned? false))
                                        (throw t))))
                                  (when (nil? sql)
                                    (pop-path-baseline! root actual-lower))
                                  (if row
                                    (do
                                      (when tx-execute!
                                        (tx-execute! "UPDATE workspace_files
                                                         SET size_bytes = ?, sha256 = ?,
                                                             md5 = CASE WHEN sha256 = ? THEN md5 ELSE '' END,
                                                             remote_sha256 = CASE WHEN ? THEN ? ELSE remote_sha256 END,
                                                             write_gen = coalesce(write_gen, 0) + 1,
                                                             updated_at = ?
                                                       WHERE uuid = ?"
                                                     byte-size sha256 sha256 (if remote? 1 0) (if remote? sha256 "") eff-ts target-uuid))
                                      (row->descriptor root
                                                       (assoc row :size_bytes byte-size :sha256 sha256
                                                              :md5 (if (= sha256 (:sha256 row)) (or (:md5 row) "") "")
                                                              :remote_sha256 (if remote? sha256 (or (:remote_sha256 row) ""))
                                                              :updated_at eff-ts)
                                                       target byte-size))
                                    (let [new-row {:uuid target-uuid
                                                   :rel_path actual-rel
                                                   :name display-name
                                                   :content_type ctype
                                                   :size_bytes byte-size
                                                   :sha256 sha256
                                                   :remote_sha256 (if remote? sha256 "")
                                                   :original_path actual-rel
                                                   :created_at eff-ts
                                                   :updated_at eff-ts}]
                                      (when tx-execute!
                                        (insert-wf-row! tx-execute! false target-uuid actual-rel actual-lower
                                                        display-name ctype byte-size sha256 (if remote? sha256 "") actual-rel eff-ts eff-ts))
                                      (row->descriptor root new-row target byte-size)))
                                  (catch Throwable t
                                    (when-not @rollback-hooked?
                                      (restore-remote!))
                                    (throw t))))
                              (finally
                                (delete-quietly! snap)
                                (when-not @prev-bak-owned?
                                  (delete-quietly! @prev-bak-ref))))))))))))]
        (if (and sql store)
          (sql store true (fn [{:keys [query execute! after-commit! after-rollback! depth tx-path]}]
                            (do-sync! query execute! after-commit! after-rollback! depth tx-path)))
          (do-sync! nil nil nil nil 1 nil))))))

(defn- register-remote!
  "Register metadata in `workspace_files` for a blob already uploaded directly to
  remote storage without pulling the payload through container RAM.
  Preserves identical same-UUID digestless retries, rejects ambiguous blank-digest or
  unconfigured-remote collisions with 409 :conflict, and defers stale local file
  deletion to :after-commit! while marking the stale disk identity pending so
  uncommitted writers never expose a vacant hydration window and committed reads
  never serve stale local bytes."
  [context store {:keys [uuid path rel-path name content-type byte-size sha256 original-path]}]
  (let [raw-rel (or (not-empty rel-path) (not-empty path) (not-empty name))]
    (when-not (and (string? uuid) (re-matches valid-blob-uuid-re uuid))
      (throw (ex-info "Expected a valid workspace file UUID" {:reason :bad-request})))
    (when-not raw-rel
      (throw (ex-info "Expected a workspace file name or relative path" {:reason :bad-request})))
    (let [sql (or (when store (sql-entrypoint context))
                  (throw (ex-info "SQL store is required to register remote workspace files"
                                  {:reason :unavailable})))
          ^Path root (workspace-root context)
          assert-ns! #(assert-non-surrogate-path! context %)
          norm-rel (workspace/normalize-rel-path raw-rel)
          rel-lower (workspace/rel-path-lower norm-rel)
          display-name (workspace/display-name-of norm-rel)
          ctype (guess-content-type display-name content-type)
          sz (long (max 0 (long (or byte-size 0))))
          digest (str (or sha256 ""))
          has-digest? (not (str/blank? digest))
          orig (or (not-empty original-path) norm-rel)
          ts (now-str)
          remote? (some? (remote-storage-base context))
          eff-digest
          (try
            (sql store true
                 (fn [{:keys [query execute! after-commit! after-rollback! depth tx-path]}]
                   (locking (dest-lock root rel-lower)
                     (let [prior-row (query-wf-by-rel query rel-lower)
                           ^Path local-path (try
                                              (workspace/resolve-contained-path!
                                                root norm-rel
                                                {:assert-non-surrogate! assert-ns! :must-exist? false})
                                              (catch Exception _ nil))
                           local-exists? (boolean (and local-path (workspace/regular-workspace-file? local-path)))
                           matches-local? (and local-exists?
                                               has-digest?
                                               (= sz (try (Files/size local-path) (catch Exception _ -1)))
                                               (= (str/lower-case digest)
                                                  (try (str/lower-case (:sha256 (hash-disk-file local-path)))
                                                       (catch Exception _ ""))))
                           same-uuid-digestless-retry? (and (not has-digest?)
                                                            prior-row
                                                            (= uuid (:uuid prior-row))
                                                            (or (not local-exists?)
                                                                (= sz (try (Files/size local-path) (catch Exception _ -1)))))
                           _ (when (and local-exists?
                                        (not matches-local?)
                                        (not same-uuid-digestless-retry?))
                               (cond
                                 (not has-digest?)
                                 (throw (ex-info "Cannot register remote file without SHA-256 digest over an existing local file with different or untracked identity"
                                                 {:reason :conflict :path norm-rel :uuid uuid}))

                                 (not remote?)
                                 (throw (ex-info "Cannot register mismatched remote file when remote storage is unconfigured"
                                                 {:reason :conflict :path norm-rel :uuid uuid}))))
                           stored-digest (if (and same-uuid-digestless-retry?
                                                  (not (str/blank? (str (:sha256 prior-row)))))
                                           (str (:sha256 prior-row))
                                           digest)
                           stored-remote-digest (if same-uuid-digestless-retry?
                                                  (or (not-empty (str (:remote_sha256 prior-row))) "")
                                                  digest)
                           should-track-invalidation? (and remote?
                                                           (not matches-local?)
                                                           (not same-uuid-digestless-retry?)
                                                           (some? local-path))
                           stale-disk-id (when (and should-track-invalidation? local-exists?)
                                           (file-identity (.getParent local-path) local-path))
                           inv-tok (when should-track-invalidation? (UUID/randomUUID))
                           inv-committed? (atom false)]
                       (push-scoped-baseline! root rel-lower prior-row after-commit! after-rollback!
                                              (max 1 (dec (long (or depth 1))))
                                              (owner-tx-path tx-path))
                       (when inv-tok
                         (add-pending-invalidation!
                           root rel-lower inv-tok
                           {:disk-id stale-disk-id
                            :new-uuid uuid
                            :new-sha256 stored-digest
                            :new-updated-at ts
                            :writer-thread (Thread/currentThread)
                            :committed? inv-committed?})
                         (when after-rollback!
                           (after-rollback! #(locking (dest-lock root rel-lower)
                                               (remove-pending-invalidation! root rel-lower inv-tok)))))
                       (execute! "INSERT INTO workspace_files
                                  (uuid, rel_path, rel_path_lower, name, content_type, size_bytes, sha256, remote_sha256, write_gen, original_path, created_at, updated_at)
                                  VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?)
                                  ON CONFLICT(rel_path_lower) DO UPDATE SET
                                    uuid = excluded.uuid,
                                    rel_path = excluded.rel_path,
                                    name = excluded.name,
                                    content_type = excluded.content_type,
                                    size_bytes = excluded.size_bytes,
                                    sha256 = CASE
                                               WHEN excluded.uuid = workspace_files.uuid AND excluded.sha256 = ''
                                               THEN workspace_files.sha256
                                               ELSE excluded.sha256
                                             END,
                                    md5 = CASE
                                            WHEN excluded.uuid = workspace_files.uuid
                                             AND (excluded.sha256 = '' OR excluded.sha256 = workspace_files.sha256)
                                            THEN workspace_files.md5
                                            ELSE ''
                                          END,
                                    remote_sha256 = CASE
                                                      WHEN excluded.uuid = workspace_files.uuid AND excluded.remote_sha256 = ''
                                                      THEN workspace_files.remote_sha256
                                                      ELSE excluded.remote_sha256
                                                    END,
                                    write_gen = coalesce(workspace_files.write_gen, 0) + 1,
                                    original_path = coalesce(excluded.original_path, workspace_files.original_path),
                                    updated_at = excluded.updated_at"
                                 uuid norm-rel rel-lower display-name ctype sz stored-digest stored-remote-digest orig ts ts)
                       (when inv-tok
                         (let [reg-gen {:uuid uuid :sha256 stored-digest :updated_at ts}
                               commit-invalidate!
                               (fn []
                                 (reset! inv-committed? true)
                                 (locking (dest-lock root rel-lower)
                                   (let [cur-id (file-identity (.getParent local-path) local-path)
                                         cur-row (find-fresh-row-gen sql store rel-lower)
                                         mat-gen (get-materialized-gen root rel-lower)
                                         should-delete? (and cur-id
                                                             (row-matches-gen? cur-row reg-gen)
                                                             (or (and stale-disk-id (= cur-id stale-disk-id))
                                                                 (and (nil? stale-disk-id)
                                                                      (or (nil? mat-gen)
                                                                          (not= cur-id (:disk-id mat-gen))
                                                                          (not (row-matches-gen? mat-gen reg-gen))))))]
                                     (if-not should-delete?
                                       (remove-pending-invalidation! root rel-lower inv-tok)
                                       (let [deleted? (try
                                                        (Files/deleteIfExists local-path)
                                                        (clear-rollback-alias! root rel-lower)
                                                        true
                                                        (catch Exception e
                                                          (binding [*out* *err*]
                                                            (println "Attachment post-commit invalidation unlink failed:"
                                                                     (ex-message e)))
                                                          false))]
                                         ;; Only clear invalidation token if unlink actually succeeded;
                                         ;; otherwise retain it so readers refuse to serve stale local bytes.
                                         (if deleted?
                                           (remove-pending-invalidation! root rel-lower inv-tok)
                                           (add-pending-invalidation!
                                             root rel-lower inv-tok
                                             {:disk-id cur-id
                                              :new-uuid uuid
                                              :new-sha256 stored-digest
                                              :new-updated-at ts
                                              :writer-thread (Thread/currentThread)
                                              :committed? inv-committed?})))))))]
                           (if after-commit!
                             (after-commit! commit-invalidate!)
                             (commit-invalidate!))))
                       (when (not (str/blank? stored-remote-digest))
                         (if after-commit!
                           (after-commit! #(record-remote-sha256! uuid stored-remote-digest))
                           (record-remote-sha256! uuid stored-remote-digest)))
                       stored-digest))))
            (catch Throwable e
              (if (sqlite-fk-violation? e)
                (throw (ex-info "Cannot replace referenced workspace file with a different UUID"
                                {:reason :conflict :path norm-rel :uuid uuid} e))
                (throw e))))]
      {:uuid uuid
       :path norm-rel
       :name display-name
       :content-type ctype
       :byte-size sz
       :sha256 eff-digest
       :created-at ts
       :updated-at ts
       :original-path orig})))

(defn- private-mode-attrs [^Path path mode]
  (fs/private-mode-attrs path mode))

{:requires #{:llm/optional-entrypoint :threads/sql}
 :resources {:llm.attachments/locks {:adapter :state-cell
                                     :config {:init-fn (fn [] path-lock-stripes)}}
             :llm.attachments/http-client {:adapter :http-client
                                           :config {:connect-timeout-ms 15000}}}
 :provides {:harness/attachments {:upload! upload!
                                  :resolve-file resolve-file
                                  :list-files list-files
                                  :open-content open-content
                                  :delete-file! delete-file!
                                  :sync-file! sync-file!
                                  :register-remote! register-remote!
                                  :workspace-root workspace-root
                                  :with-file-lock with-file-lock
                                  :file-lock-index file-lock-index
                                  :with-import-tx! with-import-tx!
                                  :stream-file-info stream-file-info
                                  :video-attachment? video-attachment?
                                  :max-upload-bytes max-upload-bytes
                                  :pending-recoveries pending-recoveries
                                  :reconcile-recoveries! reconcile-recoveries!}
            :attachments/workspace-root workspace-root
            :attachments/private-mode-attrs private-mode-attrs}
 :options {:harness/attachments {:accepts? map?}
           :attachments/workspace-root {:accepts? ifn?}
           :attachments/private-mode-attrs {:accepts? ifn?}}}
