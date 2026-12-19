;; In-process deterministic core utility tools extending :chat/extensions (:core-utilities):
;; date_difference, hash_file, read_text_file, search_text, and edit.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis :as cordis]
         '[cordis.fs :as fs]
         '[cordis.workspace :as workspace])
(import '[java.io ByteArrayOutputStream File IOException InputStream]
        '[java.nio ByteBuffer CharBuffer]
        '[java.nio.channels FileChannel]
        '[java.nio.charset CharsetDecoder CodingErrorAction StandardCharsets]
        '[java.nio.file Files LinkOption OpenOption Path StandardOpenOption]
        '[java.nio.file.attribute FileAttribute PosixFilePermissions]
        '[java.security MessageDigest]
        '[java.time LocalDate]
        '[java.time.format DateTimeParseException]
        '[java.time.temporal ChronoUnit]
        '[java.util HexFormat Locale])

(def ^:private host-config (cordis/current-host-config))
(def ^:private host-workspace-root (when (map? host-config) (:workspace/root host-config)))
(def ^:private lookup (cordis/current-lookup))
(def ^:private lock-stripes 256)
(def ^:private ^"[Ljava.lang.Object;" fallback-lock-stripes
  (let [v (intern (create-ns 'cordis.llm.runtime-state) 'attachments-path-locks)]
    (alter-var-root v (fn [cur]
                        (if (or (nil? cur) (instance? clojure.lang.Var$Unbound cur))
                          (object-array (repeatedly lock-stripes #(Object.)))
                          cur)))
    @v))

(def ^:private ^"[Ljava.nio.file.LinkOption;" no-links-arr
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
(def ^:private ^"[Ljava.nio.file.LinkOption;" follow-links-arr
  (make-array LinkOption 0))
(def ^:private ^"[Ljava.nio.file.OpenOption;" posix-read-opts-arr
  (into-array OpenOption [StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS]))
(def ^:private ^"[Ljava.nio.file.OpenOption;" win-read-opts-arr
  (into-array OpenOption [StandardOpenOption/READ]))
(def ^:private ^"[Ljava.nio.file.OpenOption;" write-trunc-opts-arr
  (into-array OpenOption [StandardOpenOption/WRITE StandardOpenOption/TRUNCATE_EXISTING]))

(def ^:private max-read-limit 28000)
(def ^:private min-read-limit 4)
(def ^:private scan-bytes (* 1024 1024))
(def ^:private context-bytes 64)
(def ^:private max-matches 12)
(def ^:private max-edit-bytes (* 16 1024 1024))

(defn- write-json [value]
  ((lookup :json/write) value))

(defn- optional-service [context k]
  (or (when-let [ep (when (map? context) (:entrypoint-value context))]
        (try (ep k)
             (catch clojure.lang.ExceptionInfo e
               (when-not (or (= k (:name (ex-data e)))
                             (= :forbidden (:reason (ex-data e))))
                 (throw e)))))
      (try (lookup k)
           (catch clojure.lang.ExceptionInfo e
             (when-not (= k (:name (ex-data e)))
               (throw e))))))

(defn- ok-result [^String stdout]
  {:status "succeeded" :stdout stdout :stderr "" :stdout_truncated false :stderr_truncated false})

(defn- fail-result [^String message]
  {:status "failed" :stdout ""
   :stderr (if (str/ends-with? message "\n") message (str message "\n"))
   :stdout_truncated false :stderr_truncated false})

(defn- assert-non-surrogate-path! [context path]
  (when (fs/windows-os?)
    (let [helpers (optional-service context :sandbox/helpers)
          check (when (map? helpers) (:assert-non-surrogate-path! helpers))]
      (if (ifn? check)
        (check path)
        (throw (ex-info (str "Windows reparse-point check is unavailable for path: " path)
                        {:tool-status "launch_error"
                         :reason :reparse-check-unavailable
                         :path (str path)}))))))

;; ---- Workspace & document resolution ----

(defn- doc-rel-path [doc]
  (when-let [raw (or (:rel-path doc) (:path doc) (:name doc))]
    (when (string? raw)
      (try
        (workspace/normalize-rel-path raw)
        (catch clojure.lang.ExceptionInfo _ nil)))))

(defn- match-in-memory-doc [docs ref]
  (when (and (map? docs) (string? ref) (not (str/blank? ref)))
    (or (get docs ref)
        (when (workspace/valid-rel-path? ref)
          (let [target-lower (workspace/rel-path-lower ref)]
            (some (fn [d]
                    (when-let [p (doc-rel-path d)]
                      (when (= target-lower (workspace/rel-path-lower p))
                        d)))
                  (vals docs)))))))

(defn- resolve-workspace-root ^Path [context]
  (if-let [shared-ws (optional-service context :attachments/workspace-root)]
    (let [p (shared-ws context)]
      (if (instance? Path p) p (.toPath ^File (io/file p))))
    (let [raw (or (workspace/active-workspace-root host-workspace-root context)
                  (let [get-settings (optional-service context :settings/get)
                        settings (when (ifn? get-settings) (get-settings context))
                        store-path (:threads/path settings)]
                    (workspace/resolve-workspace-path {} (cond-> {} store-path (assoc :store-path store-path)))))
          ^Path cand (.normalize (.toAbsolutePath (.toPath (.getAbsoluteFile ^File (io/file raw)))))
          ^Path parent (.getParent cand)
          ^Path fname (.getFileName cand)]
      (let [fl follow-links-arr
            nl no-links-arr]
        (if (and parent fname
                 (Files/exists parent fl)
                 (Files/isDirectory parent fl)
                 (Files/exists cand nl)
                 (Files/isDirectory cand nl)
                 (not (Files/isSymbolicLink cand))
                 (not (workspace/system-dir? raw))
                 (not (workspace/system-dir? cand)))
          (let [^Path real-parent (.toRealPath parent fl)
                ^Path leaf (.resolve real-parent fname)]
            (assert-non-surrogate-path! context leaf)
            (if (fs/windows-os?) leaf (.toRealPath leaf nl)))
          (.toPath ^File (io/file (workspace/ensure-workspace-root!
                                    raw
                                    {:assert-non-surrogate! #(assert-non-surrogate-path! context %)}))))))))

(defn- resolve-target-direct
  "Resolve `ref` directly against attachments/workspace without invoking `:documents/bind-*`.
  Never invokes `:threads/store` when `read-only?` is true or `:llm.core-utilities/store-resolved?`
  is set on `context` (preserving canonical SQLite writer -> path stripe lock order)."
  ^Path [context ref {:keys [compute-hash? read-only?] :or {compute-hash? false read-only? false}}]
  (let [store (if (or read-only? (::store-resolved? context) (contains? context :chat/store))
                (:chat/store context)
                (when-let [store-fn (optional-service context :threads/store)]
                  (store-fn context)))
        attachments (optional-service context :harness/attachments)
        doc (or (when (and attachments store (:resolve-file attachments))
                  (try
                    ((:resolve-file attachments) context store ref
                     {:compute-hash? (boolean compute-hash?) :read-only? (boolean read-only?)})
                    (catch clojure.lang.ExceptionInfo e
                      (if (#{:not-found :bad-request} (:reason (ex-data e)))
                        nil
                        (throw e)))))
                (match-in-memory-doc (:chat/documents context) ref)
                (when-let [tf (:chat/tool-files context)]
                  (match-in-memory-doc @tf ref))
                (when (workspace/valid-rel-path? ref)
                  {:path (workspace/normalize-rel-path ref)}))
        rel (or (when doc (doc-rel-path doc))
                (throw (ex-info "Expected the UUID or workspace-relative path of a file in the workspace"
                                {:tool-status "invalid_arguments"})))
        ^Path ws-root (resolve-workspace-root context)]
    (try
      (workspace/resolve-contained-path!
        ws-root rel
        {:assert-non-surrogate! #(assert-non-surrogate-path! context %)
         :must-exist? true})
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)
              r (:reason d)]
          (if (or (= "launch_error" (:tool-status d))
                  (#{:reparse-point :reparse-check-unavailable} r))
            (throw e)
            (throw (ex-info (if (= :forbidden r)
                              (str "The stored attachment is unavailable: " (ex-message e))
                              "The stored attachment is unavailable")
                            {:tool-status "failed" :reason r} e))))))))

(defn- resolve-target-path
  (^Path [context ref edit?] (resolve-target-path context ref edit? false))
  (^Path [context ref edit? read-only?]
   (when-not (and (string? ref) (not (str/blank? ref)))
     (throw (ex-info "Expected the UUID or workspace-relative path of a file in the workspace"
                     {:tool-status "invalid_arguments"})))
   (let [bind-key (if edit? :documents/bind-edit :documents/bind-reader)
         ^Path target
         (if-let [bind-fn (when-not read-only? (optional-service context bind-key))]
           (let [bound (bind-fn context [ref])
                 doc-path (get-in bound [:env "CORDIS_DOCUMENT_PATH"])]
             (when-not (and (string? doc-path) (not (str/blank? doc-path)))
               (throw (ex-info "The stored attachment is unavailable" {:tool-status "failed"})))
             (.toPath ^File (io/file doc-path)))
           (resolve-target-direct context ref {:compute-hash? false :read-only? read-only?}))]
     (assert-non-surrogate-path! context target)
     (when-not (workspace/regular-workspace-file? target)
       (throw (ex-info "The stored attachment is unavailable" {:tool-status "failed" :reason :forbidden})))
     target)))

(defn- read-open-opts ^"[Ljava.nio.file.OpenOption;" []
  (if (fs/windows-os?) win-read-opts-arr posix-read-opts-arr))

;; ---- Tool 1: date_difference ----

(defn- parse-iso-date ^LocalDate [^String value]
  (when (and (string? value) (re-matches #"\d{4}-\d{2}-\d{2}" value))
    (try
      (let [parsed (LocalDate/parse value)]
        (when (= (.toString parsed) value)
          parsed))
      (catch DateTimeParseException _ nil))))

(def ^:private weekday-names
  ["Monday" "Tuesday" "Wednesday" "Thursday" "Friday" "Saturday" "Sunday"])

(defn- weekday-name ^String [^LocalDate d]
  (nth weekday-names (dec (.getValue (.getDayOfWeek d)))))

(defn- invoke-date-difference [{:keys [start_date end_date]} _stopped?]
  (let [start (parse-iso-date start_date)]
    (if-not start
      (fail-result "Supply start_date as a valid calendar date in YYYY-MM-DD format.")
      (let [end (parse-iso-date end_date)]
        (if-not end
          (fail-result "Supply end_date as a valid calendar date in YYYY-MM-DD format.")
          (let [elapsed (.between ChronoUnit/DAYS start end)
                inclusive (+ (Math/abs elapsed) 1)]
            (ok-result
              (write-json {:start_date (.toString start)
                           :start_weekday (weekday-name start)
                           :end_date (.toString end)
                           :end_weekday (weekday-name end)
                           :elapsed_calendar_days elapsed
                           :inclusive_calendar_days inclusive}))))))))

;; ---- Tool 2: hash_file ----

(defn- hex-digest ^String [^bytes bs]
  (.formatHex (HexFormat/of) bs))

(defn- invoke-hash-file [context {:keys [uuid]} _stopped?]
  (let [^Path target (resolve-target-path context uuid false)]
    (try
      (let [^MessageDigest md (MessageDigest/getInstance "SHA-256")
            file-size (try (Files/size target) (catch IOException _ 65536))
            buf (byte-array (int (min (* 64 1024) (max 1024 file-size))))]
        (with-open [^InputStream in (Files/newInputStream target (read-open-opts))]
          (loop [total (long 0)]
            (let [n (.read in buf)]
              (if (neg? n)
                (ok-result (write-json {:uuid uuid :sha256 (hex-digest (.digest md)) :bytes total}))
                (do
                  (.update md buf 0 n)
                  (recur (+ total (long n)))))))))
      (catch IOException _
        (fail-result "Could not read the stored attachment.")))))

;; ---- Tool 3: read_text_file ----

(defn- read-channel-bytes ^long [^FileChannel ch ^bytes buf ^long max-len]
  (let [max-i (int max-len)
        bb (ByteBuffer/wrap buf 0 max-i)]
    (loop [total (int 0)]
      (if (< total max-i)
        (let [n (.read ch bb)]
          (if (neg? n)
            (long total)
            (recur (unchecked-add-int total n))))
        (long total)))))

(defn- decode-utf8-incremental
  "Decode `len` bytes from `buf` starting at `start` using strict UTF-8.
  When `final?` is false, leaves any incomplete trailing UTF-8 character
  unconsumed and returns `{:text s :consumed n}`. Returns `nil` on malformed UTF-8."
  [^bytes buf ^long start ^long len final?]
  (let [start-i (int start)
        len-i (int len)
        ^CharsetDecoder dec (-> StandardCharsets/UTF_8
                                .newDecoder
                                (.onMalformedInput CodingErrorAction/REPORT)
                                (.onUnmappableCharacter CodingErrorAction/REPORT))
        in-buf (ByteBuffer/wrap buf start-i len-i)
        out-buf (CharBuffer/allocate (max 1 len-i))
        cr (.decode dec in-buf out-buf (boolean final?))]
    (if (.isError cr)
      nil
      (let [cr2 (if final? (.flush dec out-buf) nil)]
        (if (and cr2 (.isError cr2))
          nil
          (do
            (.flip out-buf)
            {:text (.toString out-buf)
             :consumed (- (.position in-buf) start-i)}))))))

(defn- invoke-read-text-file [context {:keys [uuid offset limit]} _stopped?]
  (let [off (if (nil? offset) 0 offset)
        lim (if (nil? limit) max-read-limit limit)]
    (cond
      (or (not (integer? off)) (neg? off)
          (not (integer? lim)) (< lim min-read-limit) (> lim max-read-limit))
      (fail-result "Usage: UUID [nonnegative byte offset [byte limit from 4 to 28000]]")

      (> off Long/MAX_VALUE)
      (fail-result "Could not read UTF-8 text at this byte offset.")

      :else
      (let [^Path target (resolve-target-path context uuid false)
            off-l (long off)
            lim-i (int lim)]
        (try
          (with-open [^FileChannel ch (FileChannel/open target (read-open-opts))]
            (let [file-size (.size ch)
                  _ (.position ch off-l)
                  buf (byte-array (inc lim-i))
                  n (int (read-channel-bytes ch buf (inc lim-i)))]
              (if (and (pos? off-l) (zero? n))
                (fail-result (str "Byte offset " off-l " is outside this " file-size "-byte attachment."))
                (let [has-more? (> n lim-i)
                      chunk-len (min n lim-i)
                      decoded (decode-utf8-incremental buf 0 chunk-len (not has-more?))]
                  (if-not decoded
                    (fail-result
                      (if (zero? off-l)
                        "Could not decode file as UTF-8 text (it may use another encoding such as UTF-16/Windows-1252 or be a binary format). Call convert_file with target_format \"txt\" or use a specialized reader tool."
                        "Could not read UTF-8 text at this byte offset."))
                    (let [^String raw-text (:text decoded)
                          ^String text (if (and (zero? off-l) (str/starts-with? raw-text "\uFEFF"))
                                         (subs raw-text 1)
                                         raw-text)]
                      (if (str/includes? text "\u0000")
                        (fail-result "The document contains binary data (or UTF-16 encoding). Call convert_file with target_format \"txt\" or use a specialized reader tool.")
                        (ok-result
                          (if has-more?
                            (str text "\n[Continue with byte offset " (+ off-l (long (:consumed decoded))) "]\n")
                            text)))))))))
          (catch IOException _
            (fail-result "Could not read UTF-8 text at this byte offset."))
          (catch IllegalArgumentException _
            (fail-result "Could not read UTF-8 text at this byte offset.")))))))

;; ---- Tool 4: search_text ----

(defn- valid-utf8-bytes?
  "Bounded-memory strict UTF-8 validator using a strict CharsetDecoder and small reusable CharBuffer.
  When `final?` is false, allows an incomplete valid multi-byte sequence at the tail."
  [^bytes buf ^long start ^long len final?]
  (let [^CharsetDecoder decoder (-> (.newDecoder StandardCharsets/UTF_8)
                                    (.onMalformedInput CodingErrorAction/REPORT)
                                    (.onUnmappableCharacter CodingErrorAction/REPORT))
        bb (ByteBuffer/wrap buf (int start) (int len))
        cb (CharBuffer/allocate 4096)]
    (loop []
      (.clear cb)
      (let [res (.decode decoder bb cb (boolean final?))]
        (cond
          (.isError res) false
          (.isOverflow res) (recur)
          final? (do (.clear cb) (not (.isError (.flush decoder cb))))
          :else true)))))

(defn- contains-nul-byte? [^bytes data ^long n]
  (let [n-i (int n)]
    (loop [i (int 0)]
      (cond
        (>= i n-i) false
        (zero? (aget data i)) true
        :else (recur (unchecked-inc-int i))))))

(defn- index-of-bytes ^long [^bytes haystack ^long hay-len ^bytes needle ^long from]
  (let [nlen (alength needle)
        limit (- (int hay-len) nlen)
        from-i (int from)]
    (if (or (<= nlen 0) (> from-i limit))
      -1
      (let [first-b (aget needle 0)]
        (loop [i from-i]
          (if (> i limit)
            -1
            (if (== (aget haystack i) first-b)
              (let [matched? (loop [j (int 1)]
                               (cond
                                 (>= j nlen) true
                                 (== (aget haystack (unchecked-add-int i j)) (aget needle j))
                                 (recur (unchecked-inc-int j))
                                 :else false))]
                (if matched?
                  (long i)
                  (recur (unchecked-inc-int i))))
              (recur (unchecked-inc-int i)))))))))

(defn- invoke-search-text [context {:keys [uuid query offset]} _stopped?]
  (let [^String q-str (or query "")
        ^bytes qbytes (.getBytes q-str StandardCharsets/UTF_8)
        qlen (alength qbytes)
        off (if (nil? offset) 0 offset)]
    (cond
      (or (< qlen 1) (> qlen 256))
      (fail-result "Choose a query between 1 and 256 UTF-8 bytes.")

      (or (not (integer? off)) (neg? off) (> off Long/MAX_VALUE) (> (count (str off)) 19))
      (fail-result "Choose a nonnegative decimal byte offset.")

      :else
      (let [^Path target (resolve-target-path context uuid false)
            off-l (long off)]
        (try
          (with-open [^FileChannel ch (FileChannel/open target (read-open-opts))]
            (let [size (.size ch)]
              (if (> off-l size)
                (fail-result "The byte offset is past the end of the attachment.")
                (let [_ (.position ch off-l)
                      read-cap (int (min (+ scan-bytes qlen context-bytes)
                                         (max 1 (- size off-l))))
                      buf (byte-array read-cap)
                      n (int (read-channel-bytes ch buf read-cap))
                      final? (== (+ off-l (long n)) size)]
                  (cond
                    (not (valid-utf8-bytes? buf 0 n final?))
                    (fail-result "Expected UTF-8 text starting at a character boundary. Use the returned next_offset to continue.")

                    (contains-nul-byte? buf n)
                    (fail-result "Expected UTF-8 text. For PDFs and Word files use their document readers.")

                    :else
                    (let [end (loop [e (int (min scan-bytes n))]
                                (if (and (< e n) (== (bit-and (int (aget buf e)) 0xC0) 0x80))
                                  (recur (unchecked-dec-int e))
                                  e))]
                      (loop [start (int 0)
                             matches (transient [])]
                        (let [hit (int (index-of-bytes buf n qbytes start))]
                          (cond
                            (or (neg? hit) (>= hit end))
                            (let [next-off (when (< (+ off-l (long end)) size)
                                             (+ off-l (long end)))]
                              (ok-result (write-json {:matches (persistent! matches)
                                                      :next_offset next-off
                                                      :size_bytes size})))

                            (== (count matches) max-matches)
                            (ok-result (write-json {:matches (persistent! matches)
                                                    :next_offset (+ off-l (long hit))
                                                    :size_bytes size}))

                            :else
                            (let [left (loop [l (int (max 0 (- hit context-bytes)))]
                                         (if (== (bit-and (int (aget buf l)) 0xC0) 0x80)
                                           (recur (unchecked-inc-int l))
                                           l))
                                  right (int (min n (+ hit qlen context-bytes)))
                                  excerpt (:text (decode-utf8-incremental buf left (- right left) false))]
                              (recur (unchecked-inc-int hit)
                                     (conj! matches {:match_offset (+ off-l (long hit))
                                                     :read_offset (+ off-l (long left))
                                                     :excerpt (or excerpt "")}))))))))))))
          (catch IOException _
            (fail-result "Could not open the attachment.")))))))

;; ---- Tool 5: edit ----

(defn- pdf-header? [^bytes data ^long n]
  (and (>= n 5)
       (== (aget data 0) (byte 0x25)) ;; %
       (== (aget data 1) (byte 0x50)) ;; P
       (== (aget data 2) (byte 0x44)) ;; D
       (== (aget data 3) (byte 0x46)) ;; F
       (== (aget data 4) (byte 0x2D)))) ;; -

(defn- literal-replace-all ^String [^String text ^String old-s ^String new-s]
  (let [olen (.length old-s)
        sb (StringBuilder. (.length text))]
    (loop [pos (int 0)]
      (let [idx (.indexOf text old-s pos)]
        (if (neg? idx)
          (do
            (.append sb text pos (.length text))
            (.toString sb))
          (do
            (.append sb text pos idx)
            (.append sb new-s)
            (recur (unchecked-add-int idx olen))))))))

(defn- count-non-overlapping ^long [^String text ^String old-s]
  (let [olen (.length old-s)]
    (loop [pos (int 0) cnt (long 0)]
      (let [idx (.indexOf text old-s pos)]
        (if (neg? idx)
          cnt
          (recur (unchecked-add-int idx olen) (inc cnt)))))))

(defn- replace-first-literal ^String [^String text ^String old-s ^String new-s ^long idx]
  (let [i (int idx)]
    (str (subs text 0 i) new-s (subs text (+ i (.length old-s))))))

(defn- path-lock-key ^String [^Path target]
  (let [s (.toString (.normalize (.toAbsolutePath target)))]
    (if (fs/windows-os?) (.toLowerCase s Locale/ROOT) s)))

(defn- with-path-lock [context ^Path target f]
  (if-let [shared-lock (:with-file-lock (optional-service context :harness/attachments))]
    (shared-lock context target f)
    (let [lock-key (path-lock-key target)
          idx (Math/floorMod (.hashCode lock-key) (int lock-stripes))]
      (locking (aget fallback-lock-stripes idx)
        (f)))))

(defn- write-atomic-preserving-mode! [^Path target ^bytes out-bytes]
  (let [^Path parent (.getParent target)
        views (.supportedFileAttributeViews (.getFileSystem parent))
        posix? (contains? views "posix")
        existing-perms (when posix?
                         (try (Files/getPosixFilePermissions target no-links-arr)
                              (catch Exception _ nil)))
        create-attrs (if posix?
                       (into-array FileAttribute
                                   [(PosixFilePermissions/asFileAttribute
                                      (or existing-perms
                                          (PosixFilePermissions/fromString "rw-------")))])
                       ;; Preserve native NTFS inheritance (owner + active AppContainer ACEs) on Windows.
                       (workspace/child-private-mode-attrs parent "rw-------"))
        ^Path tmp (Files/createTempFile parent ".tmp-edit-" ".tmp" create-attrs)]
    (try
      (with-open [^FileChannel out (FileChannel/open tmp write-trunc-opts-arr)]
        (let [bb (ByteBuffer/wrap out-bytes)]
          (while (.hasRemaining bb)
            (.write out bb)))
        (.force out true))
      (when (and posix? existing-perms)
        (try (Files/setPosixFilePermissions tmp existing-perms) (catch Exception _ nil)))
      (when-not (workspace/regular-workspace-file? target)
        (throw (ex-info "The stored attachment is unavailable" {:tool-status "failed" :reason :forbidden})))
      (fs/move-with-retry! tmp target)
      (catch Throwable t
        (try (Files/deleteIfExists tmp) (catch Exception _ nil))
        (throw t)))))

(defn- read-bounded-edit-bytes
  "Read up to `max-bytes + 1` bytes from `ch` in 64 KiB chunks so small edits
  do not unconditionally allocate a 16 MiB buffer."
  [^FileChannel ch ^long file-size ^long max-bytes]
  (let [limit (inc max-bytes)
        init-cap (int (min 65536 (max 1024 (inc (max 0 file-size)))))
        out (ByteArrayOutputStream. init-cap)
        chunk-len (int (min 65536 limit))
        chunk (byte-array chunk-len)
        bb (ByteBuffer/wrap chunk)]
    (loop [total (long 0)]
      (if (>= total limit)
        {:bytes (.toByteArray out) :len total}
        (do
          (.clear bb)
          (.limit bb (int (min chunk-len (- limit total))))
          (let [n (.read ch bb)]
            (if (neg? n)
              {:bytes (.toByteArray out) :len total}
              (do
                (.write out chunk 0 n)
                (recur (+ total (long n)))))))))))

(defn- apply-text-edit
  "Pure validation & text replacement over bounded file bytes.
  Returns `{:bytes out-bytes :count cnt}` or `{:fail message}`."
  [^bytes buf n-long ^String old-text ^String new-text replace-all?]
  (let [n (int n-long)]
    (cond
      (> n max-edit-bytes)
      {:fail "The file exceeds the 16 MiB edit limit."}

      (or (contains-nul-byte? buf n) (pdf-header? buf n))
      {:fail "Expected a UTF-8 text file."}

      :else
      (if-let [decoded (decode-utf8-incremental buf 0 n true)]
        (let [^String text (:text decoded)
              first-idx (.indexOf text old-text)]
          (cond
            (neg? first-idx)
            {:fail "Old text was not found. Read the file again for its current contents."}

            (and (not replace-all?)
                 (>= (.indexOf text old-text (unchecked-inc-int first-idx)) 0))
            {:fail "Old text occurs more than once. Include more context or set replace_all to true."}

            :else
            (let [cnt (if replace-all? (count-non-overlapping text old-text) 1)
                  old-len (alength (.getBytes old-text StandardCharsets/UTF_8))
                  new-len (alength (.getBytes new-text StandardCharsets/UTF_8))
                  projected (+ (long n) (* (long cnt) (long (- new-len old-len))))]
              (if (> projected max-edit-bytes)
                {:fail "The file would exceed the 16 MiB edit limit."}
                (let [^String updated (if replace-all?
                                        (literal-replace-all text old-text new-text)
                                        (replace-first-literal text old-text new-text first-idx))]
                  {:bytes (.getBytes updated StandardCharsets/UTF_8)
                   :count cnt})))))
        {:fail "Expected a UTF-8 text file."}))))

(defn- resolve-ep-status [resolver ep-name]
  (try
    {:status :present :val (resolver ep-name)}
    (catch clojure.lang.ExceptionInfo e
      (let [d (ex-data e)]
        (if (and (= ep-name (:name d)) (nil? (:reason d)))
          {:status :absent}
          {:status :unavailable :err (ex-message e)})))
    (catch Throwable t
      (if (instance? Error t) (throw t) {:status :unavailable :err (ex-message t)}))))

(defn- host-ep-status [ep-name]
  (resolve-ep-status lookup ep-name))

(defn- standalone-ep-status [context ep-name]
  (let [host-res (host-ep-status ep-name)]
    (if (not= :absent (:status host-res))
      host-res
      (if-let [ev (:entrypoint-value context)]
        (resolve-ep-status ev ep-name)
        host-res))))

(defn- standalone-requires-quarantine? [context store]
  (let [check-root-ingest (fn [r]
                            (let [^Path rp (if (instance? Path r) r (.toPath ^File (io/file (str r))))]
                              (Files/exists (.resolve rp "_ingest") no-links-arr)))
        ep-root (standalone-ep-status context :workspace/root)
        ep-att-ws (standalone-ep-status context :attachments/workspace-root)
        ingest-present?
        (try
          (if (or (= :unavailable (:status ep-root))
                  (= :unavailable (:status ep-att-ws)))
            true
            (let [att-ws-fn (when (= :present (:status ep-att-ws)) (:val ep-att-ws))
                  host-att-root (when (ifn? att-ws-fn) (att-ws-fn (dissoc context :workspace/root)))
                  resolved (resolve-workspace-root context)
                  roots (distinct (keep identity
                                        [host-workspace-root
                                         (when (= :present (:status ep-root)) (:val ep-root))
                                         host-att-root
                                         resolved
                                         (:workspace/root context)]))]
              (boolean (some check-root-ingest roots))))
          (catch Throwable t
            (if (instance? Error t) (throw t) true)))
        detector-restricted? (boolean
                               (when (and (not ingest-present?) store)
                                 (let [{:keys [status val]} (standalone-ep-status context :workspace/quarantine-detectors)]
                                   (case status
                                     :absent false
                                     :unavailable true
                                     :present
                                     (try
                                       (boolean
                                         (some (fn [[_ detector]]
                                                 (when (ifn? detector)
                                                   (detector context store)))
                                               val))
                                       (catch Throwable t (if (instance? Error t) (throw t) true)))))))]
    (or ingest-present? detector-restricted?)))

(defn- check-locked-not-quarantined!
  "Read-only, fail-closed quarantine recheck suitable for execution inside a path stripe."
  [context store target-ref]
  (let [opts {:error-data {:tool-status "failed" :reason :forbidden :error "quarantined"}
              :default-message "This file is quarantined or locked and cannot be accessed."}
        shared-ep (host-ep-status :llm/check-not-quarantined!)]
    (case (:status shared-ep)
      :present
      ((:val shared-ep) context store target-ref opts)

      :unavailable
      (throw (ex-info (or (:err shared-ep) "Quarantine status could not be verified; access blocked.") (:error-data opts)))

      :absent
      ;; Standalone fallback when llm/common is not composed.
      (let [{:keys [status val err]} (standalone-ep-status context :workspace/quarantine-check)]
        (case status
          :absent
          (when (standalone-requires-quarantine? context store)
            (throw (ex-info "Quarantine authority is unavailable for restricted workspace; access blocked." (:error-data opts))))

          :unavailable
          (throw (ex-info (or err "Quarantine status could not be verified; access blocked.") (:error-data opts)))

          :present
          (do
            (when (nil? store)
              (throw (ex-info "Quarantine status could not be verified; access blocked." (:error-data opts))))
            (let [q (try (val context store target-ref)
                         (catch Throwable t
                           (if (instance? Error t) (throw t) {:quarantined true})))]
              (when-not (or (nil? q) (and (map? q)
                                          (not (:quarantined q)) (not (:blocked? q))
                                          (not (:locked q)) (not (:unknown q))
                                          (not (contains? q :error))
                                          (or (false? (:quarantined q)) (false? (:blocked? q)))))
                (throw (ex-info (or (when (map? q) (not-empty (:reason q))) (:default-message opts))
                                (:error-data opts)))))))))))

(defn- file-identity-attrs
  "Read stable non-following OS file identity attributes for `path` without requiring
  the optional `:harness/attachments` plugin."
  [^Path path]
  (when path
    (let [^Path abs (.toAbsolutePath path)
          ^Path dir (.getParent abs)]
      (when (and dir (Files/isDirectory dir no-links-arr))
        (try
          (Files/readAttributes abs
            (if (contains? (.supportedFileAttributeViews (.getFileSystem abs)) "unix")
              "unix:isRegularFile,size,dev,ino,lastModifiedTime"
              "basic:isRegularFile,size,fileKey,lastModifiedTime")
            no-links-arr)
          (catch IOException _ nil))))))

(defn- doc-identity-matches? [a b]
  (and (some? a) (some? b)
       (= (boolean (:unindexed? a)) (boolean (:unindexed? b)))
       (= (:path a) (:path b))
       (if (:unindexed? a)
         true
         (and (= (:uuid a) (:uuid b))
              (= (or (:sha256 a) "") (or (:sha256 b) ""))
              (= (:updated-at a) (:updated-at b))))))

(defn- resolve-store-unlocked
  "Resolve the SQLite store BEFORE acquiring any path stripe lock. Propagates lookup
  failures immediately rather than swallowing them into a locked retry."
  [context]
  (if (contains? context :chat/store)
    (:chat/store context)
    (when-let [sf (optional-service context :threads/store)]
      (sf context))))

(defn- lookup-doc-readonly [context store ref]
  (when-let [attachments (optional-service context :harness/attachments)]
    (when-let [rf (:resolve-file attachments)]
      (when store
        (try
          (rf context store ref {:compute-hash? false :read-only? true})
          (catch clojure.lang.ExceptionInfo e
            (if (#{:not-found :bad-request} (:reason (ex-data e)))
              nil
              (throw e))))))))

(defn- bind-edit-candidate
  "Authorize and resolve an edit target outside the path stripe, capturing both pre-bind
  and post-bind document/disk identity so a same-path replacement during `:documents/bind-edit`
  is detected and retried before taking the lock. For custom binders mapping opaque refs that
  direct resolution cannot locate pre-bind, discovers the path first and requires a second
  bind pass with a pre-bind OS identity sample before locking."
  [ctx-with-store store uuid ^Path known-path]
  (when-not (and (string? uuid) (not (str/blank? uuid)))
    (throw (ex-info "Expected the UUID or workspace-relative path of a file in the workspace"
                    {:tool-status "invalid_arguments"})))
  (let [pre-doc (lookup-doc-readonly ctx-with-store store uuid)
        ^Path pre-path (or (when-let [p (some-> pre-doc :abs-path)] (.toPath ^File (io/file p)))
                           ;; For path-only custom binders with no attachment row, sample disk path
                           ;; BEFORE invoking :documents/bind-edit so a swap during binding is detected.
                           (try (resolve-target-direct ctx-with-store uuid {:compute-hash? false :read-only? true})
                                (catch Throwable _ nil))
                           known-path)
        pre-disk-id (when pre-path (file-identity-attrs pre-path))
        bind-fn (optional-service ctx-with-store :documents/bind-edit)
        bound (when bind-fn (bind-fn ctx-with-store [uuid]))
        ^Path candidate (if bind-fn
                          (let [doc-path (get-in bound [:env "CORDIS_DOCUMENT_PATH"])]
                            (when-not (and (string? doc-path) (not (str/blank? doc-path)))
                              (throw (ex-info "The stored attachment is unavailable" {:tool-status "failed"})))
                            (let [^Path p (.toPath ^File (io/file doc-path))]
                              (assert-non-surrogate-path! ctx-with-store p)
                              (when-not (workspace/regular-workspace-file? p)
                                (throw (ex-info "The stored attachment is unavailable" {:tool-status "failed" :reason :forbidden})))
                              p))
                          (resolve-target-path ctx-with-store uuid true true))
        post-doc (lookup-doc-readonly ctx-with-store store uuid)
        post-disk-id (file-identity-attrs candidate)
        binder-doc (or (when (map? bound) (or (:doc bound) (:document bound)))
                       (when (and (map? bound) (or (:uuid bound) (:sha256 bound) (:updated-at bound)))
                         (select-keys bound [:uuid :sha256 :updated-at :path])))
        binder-disk-id (when (map? bound) (:file-identity bound))
        same-pre-path? (and pre-path
                            (= (.normalize (.toAbsolutePath pre-path))
                               (.normalize (.toAbsolutePath candidate))))
        unverified-pre-bind? (and (some? bind-fn)
                                  (nil? binder-disk-id)
                                  (not (and same-pre-path? (some? pre-disk-id))))
        changed-during-bind?
        (or unverified-pre-bind?
            (and pre-doc (not (doc-identity-matches? pre-doc post-doc)))
            (and same-pre-path? pre-disk-id (not= pre-disk-id post-disk-id))
            (and binder-disk-id (not= binder-disk-id post-disk-id))
            (and binder-doc post-doc
                 (or (and (:uuid binder-doc) (not (:unindexed? post-doc)) (not= (:uuid binder-doc) (:uuid post-doc)))
                     (and (:sha256 binder-doc) (not= (:sha256 binder-doc) (:sha256 post-doc)))
                     (and (:updated-at binder-doc) (not= (:updated-at binder-doc) (:updated-at post-doc))))))]
    (if changed-during-bind?
      {::relock true :next-path candidate}
      {:candidate candidate
       :auth-doc (or binder-doc pre-doc post-doc)
       :auth-disk-id (or binder-disk-id (when same-pre-path? pre-disk-id) post-disk-id)})))

(defn- path->workspace-rel
  "If `target` is inside the active workspace root, return its normalized workspace-relative
  path string; otherwise nil."
  [context ^Path target]
  (when target
    (try
      (let [^Path root (.normalize (.toAbsolutePath (resolve-workspace-root context)))
            ^Path abs (.normalize (.toAbsolutePath target))]
        (when (.startsWith abs root)
          (let [rel (str/replace (str (.relativize root abs)) "\\" "/")]
            (when (and (not (str/blank? rel)) (workspace/valid-rel-path? rel))
              (workspace/normalize-rel-path rel)))))
      (catch Throwable _ nil))))

(defn- revalidate-locked-edit-target
  "Re-validate `uuid` under the path stripe WITHOUT calling `:documents/bind-edit` or
  `:threads/store` or acquiring any SQLite write lock (preserving canonical SQLite writer
  -> path stripe order). Verifies path, document UUID/generation identity, OS file identity
  (including for custom binders without attachment rows and unindexed disk files), and
  read-only quarantine policy (keyed to both the resolved file and any opaque alias)."
  [context store uuid ^Path locked-target auth-doc auth-disk-id]
  (let [attachments (optional-service context :harness/attachments)
        has-att? (and store attachments (:resolve-file attachments))
        locked-doc (when has-att? (lookup-doc-readonly context store uuid))
        bind-present? (some? (optional-service context :documents/bind-edit))
        ^Path target (if (and bind-present? (nil? auth-doc) (nil? locked-doc))
                       locked-target
                       (resolve-target-path context uuid true true))
        locked-disk-id (file-identity-attrs target)]
    (cond
      (not= (.normalize (.toAbsolutePath target))
            (.normalize (.toAbsolutePath locked-target)))
      ::relock

      ;; Always verify OS file identity did not swap between authorization and lock acquisition
      ;; (protects standard attachments, unindexed disk files, and custom binders alike).
      (or (nil? locked-disk-id)
          (and auth-disk-id (not= auth-disk-id locked-disk-id)))
      ::relock

      ;; Verify document UUID/generation identity matches what was authorized before locking.
      ;; For unindexed disk files (not yet in workspace_files), skip ephemeral random UUID check
      ;; since path + OS file identity above already pin the exact file.
      (and auth-doc
           (or (nil? locked-doc)
               (not= (boolean (:unindexed? auth-doc)) (boolean (:unindexed? locked-doc)))
               (and (:path auth-doc) (not= (:path auth-doc) (:path locked-doc)))
               (and (not (:unindexed? auth-doc))
                    (or (and (:uuid auth-doc) (not= (:uuid auth-doc) (:uuid locked-doc)))
                        (and (contains? auth-doc :sha256)
                             (not= (or (:sha256 auth-doc) "") (or (:sha256 locked-doc) "")))
                        (and (contains? auth-doc :updated-at)
                             (not= (:updated-at auth-doc) (:updated-at locked-doc)))))))
      ::relock

      :else
      (let [resolved-rel (when (and (nil? locked-doc) (nil? auth-doc))
                           (path->workspace-rel context target))
            resolved-doc (when (and has-att? resolved-rel)
                           (lookup-doc-readonly context store {:path resolved-rel}))
            guard-target (or locked-doc auth-doc resolved-doc
                             (when resolved-rel {:path resolved-rel :abs-path (str target)})
                             {:abs-path (str target)})
            sync-ref (cond
                       (and locked-doc (not (:unindexed? locked-doc)) (:uuid locked-doc)) (:uuid locked-doc)
                       (and auth-doc (not (:unindexed? auth-doc)) (:uuid auth-doc)) (:uuid auth-doc)
                       (and resolved-doc (not (:unindexed? resolved-doc)) (:uuid resolved-doc)) (:uuid resolved-doc)
                       resolved-rel {:path resolved-rel}
                       (or locked-doc auth-doc) uuid
                       :else nil)]
        (check-locked-not-quarantined! context store guard-target)
        (when (and (nil? locked-doc) (nil? auth-doc) (string? uuid))
          (check-locked-not-quarantined! context store uuid))
        {:target target :sync-ref sync-ref}))))

(defn- invoke-edit [context {:keys [uuid old_text new_text replace_all]} _stopped?]
  (if (or (not (string? old_text)) (empty? old_text)
          (not (string? new_text)) (= old_text new_text))
    (fail-result "Supply nonempty old text and a different replacement.")
    (let [store (resolve-store-unlocked context)
          ;; Explicitly mark store resolved (even when nil) so locked revalidation never invokes :threads/store.
          ctx-with-store (assoc context :chat/store store ::store-resolved? true)
          attachments (optional-service ctx-with-store :harness/attachments)
          edit-locked!
          (fn [^Path locked-target auth-doc auth-disk-id]
            (let [reval (revalidate-locked-edit-target ctx-with-store store uuid locked-target auth-doc auth-disk-id)]
              (if (= ::relock reval)
                ::relock
                (let [^Path target (:target reval)
                      sync-ref (:sync-ref reval)]
                  (assert-non-surrogate-path! ctx-with-store target)
                  (when-not (workspace/regular-workspace-file? target)
                    (throw (ex-info "The stored attachment is unavailable" {:tool-status "failed" :reason :forbidden})))
                  (try
                    (let [file-size (Files/size target)]
                      (if (> file-size max-edit-bytes)
                        (fail-result "The file exceeds the 16 MiB edit limit.")
                        (let [{^bytes buf :bytes n-long :len}
                              (with-open [^FileChannel ch (FileChannel/open target (read-open-opts))]
                                (read-bounded-edit-bytes ch file-size max-edit-bytes))
                              {:keys [fail count] ^bytes out-bytes :bytes}
                              (apply-text-edit buf n-long old_text new_text replace_all)]
                          (if fail
                            (fail-result fail)
                            (do
                              (write-atomic-preserving-mode! target out-bytes)
                              {::edited-result (ok-result (str "Replaced " count " occurrence"
                                                               (when (not= count 1) "s") ".\n"))
                               ::sync-ref sync-ref})))))
                    (catch IOException _
                      (fail-result "Could not read or save the workspace file.")))))))]
      (loop [attempt (long 0)
             known-path nil]
        (let [bound-cand (bind-edit-candidate ctx-with-store store uuid known-path)
              relock-cand? (boolean (and (map? bound-cand) (::relock bound-cand)))
              res (if relock-cand?
                    ::relock
                    (let [{:keys [candidate auth-doc auth-disk-id]} bound-cand]
                      (with-path-lock ctx-with-store candidate #(edit-locked! candidate auth-doc auth-disk-id))))]
          (cond
            (and (= ::relock res) (< attempt 4))
            (recur (inc attempt) (if relock-cand? (:next-path bound-cand) (:candidate bound-cand)))

            (= ::relock res)
            (fail-result "The workspace file moved concurrently; try again.")

            (and (map? res) (contains? res ::edited-result))
            (do
              ;; Sync outside the path stripe lock so sync-file! acquires SQLite writer -> dest-lock
              ;; in the single canonical lock order.
              (when (and store attachments (:sync-file! attachments) (some? (::sync-ref res)))
                ((:sync-file! attachments) ctx-with-store store (::sync-ref res)))
              (::edited-result res))

            :else
            res))))))

;; ---- Tool catalog ----

(defn- tools [context]
  {"date_difference"
   {:description "Compare two calendar dates for a timeline. `elapsed_calendar_days` is end date minus start date and can be negative. `inclusive_calendar_days` counts both endpoints regardless of order, so two identical dates span one inclusive day. The result includes the weekday of each date. Counts include weekends and holidays."
    :read-only? true
    :typed-args? true
    :arguments [{:name "start_date" :type :string :description "Starting calendar date in YYYY-MM-DD format."}
                {:name "end_date" :type :string :description "Ending calendar date in YYYY-MM-DD format."}]
    :invoke! invoke-date-difference}

   "hash_file"
   {:description "Compute the SHA-256 digest and byte size of an attachment's current stored copy. Use this to compare files byte for byte or record a checksum before and after an edit. Returns JSON with uuid, sha256 and bytes."
    :read-only? true
    :typed-args? true
    :arguments [{:name "uuid" :type :string :description "UUID or workspace-relative path of a file in the workspace."}]
    :invoke! (fn [args stopped?] (invoke-hash-file context args stopped?))}

   "read_text_file"
   {:description "Read a UTF-8 text attachment, including Markdown, CSV, or JSON. Start at byte 0. Follow the returned byte offset to continue without splitting a character. Omit the limit for a full chunk.\n\nWhen citing this attachment, include `[[text:UUID|exact short quote]]` after the supported claim. Copy 8 to 280 characters from the returned text, on one line without a closing square bracket."
    :read-only? true
    :typed-args? true
    :arguments [{:name "uuid" :type :string :description "UUID or workspace-relative path of the text file."}
                {:name "offset" :type :integer :optional true :default 0 :minimum 0
                 :description "Byte offset at a UTF-8 character boundary. Use the returned offset to continue."}
                {:name "limit" :type :integer :optional true :default 28000 :minimum 4 :maximum 28000
                 :description "Maximum bytes to read. Use a smaller value for a short excerpt."}]
    :invoke! (fn [args stopped?] (invoke-read-text-file context args stopped?))}

   "search_text"
   {:description "Find a literal, case-sensitive phrase in a UTF-8 attachment such as a log, transcript, or CSV. Each call scans up to 1 MiB and returns up to 12 matches with excerpts and byte offsets. Cite a match directly with `[[text:UUID|exact short quote]]` using 8 to 280 characters from one excerpt on one line without a closing square bracket. For more surrounding text use `read_text_file` at the match's `read_offset`. To search further, pass `next_offset` as `offset` with the same query, including after an empty page. A null `next_offset` marks the end."
    :read-only? true
    :typed-args? true
    :arguments [{:name "uuid" :type :string :description "UUID or workspace-relative path of a UTF-8 text file."}
                {:name "query" :type :string :description "Exact, case-sensitive text to find (1 to 256 UTF-8 bytes)."}
                {:name "offset" :type :integer :minimum 0 :optional true :default 0
                 :description "Byte offset at which to begin. Use next_offset from a previous search to continue."}]
    :invoke! (fn [args stopped?] (invoke-search-text context args stopped?))}

   "edit"
   {:description "Replace exact text in a UTF-8 attachment owned by this thread and report the number of replacements. Use read_text_file first to copy the current text, including whitespace and line endings. Include enough surrounding text for a unique match, or set replace_all to true. To edit an inherited or case file, attach a working copy to this thread."
    :read-only? false
    :typed-args? true
    :arguments [{:name "uuid" :type :string :description "UUID or workspace-relative path of the text file to edit."}
                {:name "old_text" :type :string :description "Exact nonempty text, including whitespace, to replace."}
                {:name "new_text" :type :string :description "Replacement text. Use an empty string to delete the match."}
                {:name "replace_all" :type :boolean :optional true :default false
                 :description "Replace all non-overlapping matches. By default the match must be unique."}]
    :invoke! (fn [args stopped?] (invoke-edit context args stopped?))}})

{:requires #{:json/write}
 :target :chat/extensions
 :resources {:llm.core-utilities/locks
             {:adapter :state-cell
              :overlap :overlap-allowed
              :config {:init-fn (fn [] fallback-lock-stripes)}}}
 :extends {:chat/extensions {:assoc-unique [:core-utilities {:tools tools}]}}}
