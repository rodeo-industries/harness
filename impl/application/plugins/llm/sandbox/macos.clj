;; macOS Seatbelt (/usr/bin/sandbox-exec) sandbox backend.
;; Evaluated in a fresh anonymous namespace (no ns declaration); returns a backend map.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis.workspace :as workspace])
(import '[java.io File IOException InputStream]
        '[java.nio.charset StandardCharsets]
        '[java.nio.file Files LinkOption OpenOption Path]
        '[java.security MessageDigest]
        '[java.util Locale]
        '[java.util.regex Pattern])

(def ^:private here ^File (.getParentFile (.getAbsoluteFile ^File (io/file *file*))))
(def ^:private common-mod
  (or (some-> (find-ns 'cordis.sandbox.loading) (ns-resolve '*common*) deref)
      (let [^File f (io/file here "common.clj")
            space (create-ns (gensym "cordis.sandbox.common"))]
        (try
          (binding [*ns* space *compile-files* false]
            (refer 'clojure.core)
            (with-open [r (Files/newBufferedReader (.toPath f) StandardCharsets/UTF_8)]
              (clojure.lang.Compiler/load r (str f) (.getName f))))
          (finally
            (remove-ns (ns-name space)))))))

(def ^:private sandbox-exec-path "/usr/bin/sandbox-exec")
(def ^:private default-posix-path "/usr/bin:/bin")
(def ^:private ^"[Ljava.nio.file.LinkOption;" follow-links (:follow-links common-mod))
(def ^:private ^"[Ljava.nio.file.LinkOption;" no-links (:no-links common-mod))
(def ^:private ^"[Ljava.nio.file.OpenOption;" no-open-options (:no-open-options common-mod))
(def ^:private check-no-nul! (:check-no-nul! common-mod))
(def ^:private check-non-blank-path! (:check-non-blank-path! common-mod))
(def ^:private to-path (:to-path common-mod))
(def ^:private canonicalize-path (:canonicalize-path common-mod))
(def ^:private sanitize-env (:sanitize-env common-mod))
(def ^:private read-pyvenv-cfg-bounded (:read-pyvenv-cfg-bounded common-mod))

(defn- macos? []
  (= :macos (workspace/platform)))

(defn- available? []
  (boolean
    (and (macos?)
         (let [^File f (io/file sandbox-exec-path)]
           (and (.isFile f) (.canExecute f))))))

(defn- canonical-parent-path
  "Canonicalize parent directory while preserving the final filename (useful for
  detecting venv symlinks like <venv>/bin/python before resolving the target)."
  ^String [p]
  (let [^Path abs (.toAbsolutePath ^Path (to-path p))
        ^Path parent (.getParent abs)
        ^Path fname (.getFileName abs)
        fname-str (when fname (str fname))]
    (if (and parent fname (not= "." fname-str) (not= ".." fname-str))
      (str (.resolve ^Path (to-path (canonicalize-path parent)) fname))
      (canonicalize-path abs))))

(defn- existing-dir? [^String p]
  (Files/isDirectory (to-path p) follow-links))

(defn- existing-regular-file? [^String p]
  (Files/isRegularFile (to-path p) follow-links))

(defn- paths-overlap? [^String a ^String b]
  ((:posix-paths-overlap? common-mod) a b true))

(defn- current-posix-uid [^String work-dir]
  (try
    (when work-dir
      (let [uid (Files/getAttribute (to-path work-dir) "unix:uid" no-links)]
        (when (integer? uid) (long uid))))
    (catch Exception _ nil)))

(defn- libreoffice-pipe-paths
  "Compute the exact /private/tmp/OSL_PIPE_* socket paths that LibreOffice creates
  for `-env:UserInstallation=file://<work-dir>/profile`.
  LibreOffice's desktop/source/app/officeipcthread.cxx computes MD5(UTF-16LE(uri))
  and formats each byte with unpadded lowercase hex (OUString::number(byte, 16)).
  Inside Seatbelt (where OpenDirectory UID lookup is blocked), LibreOffice omits
  the `<uid>_` segment; we allow both the no-UID and current-UID literal paths for
  this work-dir's profile only, never host/other-sandbox OSL_PIPE sockets."
  [^String work-dir]
  (when work-dir
    (let [raw-uri (.toASCIIString (.toUri (.toPath (io/file work-dir "profile"))))
          profile-uri (if (str/ends-with? raw-uri "/")
                        (subs raw-uri 0 (dec (count raw-uri)))
                        raw-uri)
          ^bytes digest (.digest (MessageDigest/getInstance "MD5")
                                 (.getBytes profile-uri StandardCharsets/UTF_16LE))
          sb (StringBuilder. 32)]
      (dotimes [i (alength digest)]
        (.append sb (Integer/toHexString (bit-and 0xFF (aget digest i)))))
      (let [hash-str (.toString sb)
            uid (current-posix-uid work-dir)]
        (cond-> [(str "/private/tmp/OSL_PIPE_SingleOfficeIPC_" hash-str)]
          (some? uid) (conj (str "/private/tmp/OSL_PIPE_" uid "_SingleOfficeIPC_" hash-str)))))))

(defn- partition-dirs [paths]
  (let [{dirs true files false} (group-by existing-dir? paths)]
    [(vec dirs) (vec files)]))

(defn- resolve-python-binary
  "Resolve macOS Framework Python binaries (<base_prefix>/Resources/Python.app/Contents/MacOS/Python)
  and symlinked binaries so EXEC_BIN matches the actual kernel executable image."
  [path]
  (let [real (canonicalize-path path)
        ^Path real-path (to-path real)]
    (if (str/ends-with? real "/Resources/Python.app/Contents/MacOS/Python")
      real
      (let [^Path p1 (.getParent real-path)
            ^Path p2 (when p1 (.getParent p1))
            ^Path p3 (when p2 (.getParent p2))
            candidates
            (keep (fn [^Path base]
                    (when base
                      (let [^Path fw (.resolve base "Resources/Python.app/Contents/MacOS/Python")]
                        (when (Files/isRegularFile fw follow-links)
                          (str (.toRealPath fw follow-links))))))
                  [p1 p2 p3])]
        (or (first candidates) real)))))

(defn- lexical-abs-path ^String [p]
  (.toString (.normalize (.toAbsolutePath ^Path (to-path p)))))

(defn- resolve-in-path [^String prog env]
  (when (and (string? prog) (not (str/blank? prog)) (not (str/includes? prog "\u0000")))
    (cond
      (str/starts-with? prog "/")
      (when (existing-regular-file? prog)
        {:lex (lexical-abs-path prog)
         :raw (canonical-parent-path prog)
         :real (canonicalize-path prog)})

      (str/includes? prog "/")
      nil

      :else
      (let [path-env (or (not-empty (get env "PATH"))
                         default-posix-path)]
        (some (fn [^String dir]
                ;; Skip blank or relative PATH entries so we never resolve against host JVM CWD.
                (when (str/starts-with? dir "/")
                  (let [^File f (io/file dir prog)]
                    (when (and (.isFile f) (.canExecute f))
                      {:lex (lexical-abs-path f)
                       :raw (canonical-parent-path f)
                       :real (canonicalize-path f)}))))
              (str/split path-env (re-pattern (Pattern/quote File/pathSeparator))))))))

(defn- resolve-command-executable-info
  "Resolve (first command) against :cwd (for relative paths containing '/') or
  against :env's PATH with POSIX /usr/bin:/bin fallback (for bare command names),
  returning {:lex original-lexical-abs :resolved runtime-exec-path}.
  Uses optional `lex-cwd` (pre-canonicalized caller cwd) so relative commands under
  a symlinked cwd retain their original lexical spelling for denied-root checks."
  ([^String cmd0 cwd env] (resolve-command-executable-info cmd0 cwd cwd env))
  ([^String cmd0 cwd lex-cwd env]
   (check-non-blank-path! cmd0 "command executable")
   (cond
     (str/starts-with? cmd0 "/")
     {:lex (lexical-abs-path cmd0) :resolved cmd0}

     (str/includes? cmd0 "/")
     (let [eff-lex-cwd (or lex-cwd cwd)
           ^File lex-target (if eff-lex-cwd (io/file eff-lex-cwd cmd0) (io/file cmd0))
           ^File target (if cwd (io/file cwd cmd0) (io/file cmd0))]
       {:lex (lexical-abs-path lex-target) :resolved (canonical-parent-path target)})

     :else
     (if-let [resolved (resolve-in-path cmd0 env)]
       {:lex (:lex resolved) :resolved (:raw resolved)}
       (throw (ex-info (str "Executable not found in PATH: " cmd0)
                       {:tool-status "launch_error" :command cmd0}))))))

(defn- resolve-command-executable ^String [^String cmd0 cwd env]
  (:resolved (resolve-command-executable-info cmd0 cwd env)))

(defn- read-shebang-line [^String file-path]
  (when (existing-regular-file? file-path)
    (try
      (let [buf (byte-array 512)
            n (with-open [^InputStream in (Files/newInputStream (to-path file-path) no-open-options)]
                (.read in buf))]
        (when (and (>= n 2) (= (aget buf 0) (byte 35)) (= (aget buf 1) (byte 33)))
          (let [s (String. buf (int 2) (int (- n 2)) StandardCharsets/UTF_8)
                i (.indexOf s "\n")
                r (.indexOf s "\r")
                nl (cond
                     (and (>= i 0) (>= r 0)) (min i r)
                     (>= i 0) i
                     (>= r 0) r
                     :else (.length s))]
            (str/trim (subs s 0 nl)))))
      (catch IOException _ nil))))

(defn- shebang-targets
  "Inspect a #! script and return {:interpreters [...] :raw-targets [...] :lex-targets [...]}."
  [^String real-file env]
  (when-let [line (read-shebang-line real-file)]
    (when-not (str/blank? line)
      (let [tokens (str/split line #"\s+")
            ^String interp (first tokens)]
        (when (and interp (str/starts-with? interp "/") (not (str/includes? interp "\u0000")))
          (let [lex-interp (lexical-abs-path interp)
                raw-interp (canonical-parent-path interp)
                real-interp (canonicalize-path interp)]
            (if (= "/usr/bin/env" real-interp)
              (let [prog (first (drop-while (fn [^String tok]
                                              (or (str/starts-with? tok "-")
                                                  (str/includes? tok "=")))
                                            (rest tokens)))
                    resolved (when prog (resolve-in-path prog env))]
                {:interpreters (vec (keep identity [real-interp (:real resolved)]))
                 :raw-targets (vec (keep identity [raw-interp (:raw resolved)]))
                 :lex-targets (vec (keep identity [lex-interp (:lex resolved)]))})
              {:interpreters [real-interp]
               :raw-targets [raw-interp]
               :lex-targets [lex-interp]})))))))

(defn- sh-variant-binary []
  (let [sel "/private/var/select/sh"]
    (cond
      (Files/exists (to-path sel) follow-links) (canonicalize-path sel)
      (existing-regular-file? "/bin/bash") (canonicalize-path "/bin/bash")
      :else nil)))

(defn- has-dotdot-segment? [^Path p]
  (boolean (some #(= ".." (str %)) (iterator-seq (.iterator p)))))

(defn- verified-python-home?
  "Verify that `home-real` hosts a verified Python runtime binary AND that `venv-bin-path`
  is a symlink tied directly to that runtime installation (never granting an unrelated dir
  to a non-symlink stub launcher)."
  [^Path home-real ^Path venv-bin-path denied-ws-root]
  (when (and venv-bin-path (Files/isSymbolicLink venv-bin-path))
    (let [runtime-prefix (fn [^String s]
                           (or (second (re-find #"^(.+/Python\.framework/Versions/[^/]+)/" s))
                               (second (re-find #"^(/(?:opt/homebrew|usr/local)/Cellar/[^/]+/[^/]+)/" s))))
          valid-bin? (fn [^String name]
                       (let [^Path cand (.resolve home-real name)]
                         (when (and (Files/isRegularFile cand follow-links)
                                    (Files/isExecutable cand))
                           (let [rc (canonicalize-path cand)]
                             (when (or (nil? denied-ws-root)
                                       (not (paths-overlap? rc denied-ws-root)))
                               rc)))))
          found-bin (some valid-bin? ["python3" "python"])]
      (when found-bin
        (let [target-real (canonicalize-path venv-bin-path)
              home-str (.toString home-real)
              hp (runtime-prefix found-bin)
              tp (runtime-prefix target-real)]
          (or (= target-real found-bin)
              (str/starts-with? target-real (str home-str "/"))
              (and hp tp (= hp tp))))))))

(defn- valid-untrusted-venv-home
  "Validate a pyvenv.cfg `home` value strictly as untrusted input: absolute, no NUL,
  no `..` segments, non-symlink existing directory, non-system, non-overlapping with
  `denied-ws-root` before and after canonicalization, AND backed by a verified Python runtime."
  [^String home-raw ^Path venv-bin-path denied-ws-root]
  (when (and (string? home-raw) (not (str/blank? home-raw))
             (not (str/includes? home-raw "\u0000"))
             (str/starts-with? home-raw "/"))
    (try
      (let [^Path hp (.toPath (io/file home-raw))]
        (when (and (.isAbsolute hp)
                   (not (has-dotdot-segment? hp))
                   (not (Files/isSymbolicLink hp))
                   (Files/isDirectory hp no-links))
          (let [real (canonicalize-path hp)]
            (when (and (not (workspace/system-dir? home-raw))
                       (not (workspace/system-dir? real))
                       (or (nil? denied-ws-root)
                           (and (not (paths-overlap? home-raw denied-ws-root))
                                (not (paths-overlap? real denied-ws-root))))
                       (verified-python-home? (to-path real) venv-bin-path denied-ws-root))
              real))))
      (catch Exception _ nil))))

(defn- add-real-runtime-prefix! [add! ^String real]
  (if-let [prefix (or (second (re-find #"^(.+/Python\.framework/Versions/[^/]+)/" real))
                      (second (re-find #"^(/(?:opt/homebrew|usr/local)/Cellar/[^/]+/[^/]+)/" real))
                      (second (re-find #"^(.+\.app)/Contents/MacOS/" real)))]
    (add! prefix)
    ;; Standalone runtime layout (<prefix>/bin/<exe>):
    ;; whole root ONLY for recognized pyvenv.cfg; otherwise grant ONLY <prefix>/lib.
    (let [^Path rp (to-path real)
          ^Path parent (.getParent rp)
          ^Path grand (when parent (.getParent parent))]
      (when (and parent grand (= "bin" (str (.getFileName parent))))
        (let [gstr (canonicalize-path grand)]
          (when-not (workspace/system-dir? gstr)
            (cond
              (Files/isRegularFile (.resolve grand "pyvenv.cfg") follow-links)
              (add! gstr)

              (Files/isDirectory (.resolve grand "lib") follow-links)
              (add! (canonicalize-path (.resolve grand "lib"))))))))))

(defn- infer-runtime-dirs
  "Infer minimal runtime directories (venv, validated pyvenv.cfg home, Python.framework
  version, Homebrew Cellar formula, .app bundle, or standalone <prefix>/lib for
  <prefix>/bin/<exe>) so runtime dylibs and stdlib load without exposing broad host trees."
  ([raw-paths real-paths] (infer-runtime-dirs raw-paths real-paths nil))
  ([raw-paths real-paths denied-ws-root]
   (let [out (volatile! (transient #{}))
         add! (fn [p]
                (when (and (string? p)
                           (not (workspace/system-dir? p))
                           (existing-dir? p))
                  (let [c (canonicalize-path p)]
                    (when (or (nil? denied-ws-root) (not (paths-overlap? c denied-ws-root)))
                      (vswap! out conj! c)))))]
     ;; 1. Virtualenv root + bounded, validated PEP-405 pyvenv.cfg `home`
     (doseq [raw raw-paths :when (string? raw)]
       (let [lex-raw (lexical-abs-path raw)
             ^Path rp (to-path lex-raw)
             ^Path parent (.getParent rp)
             ^Path grand (when parent (.getParent parent))
             lex-grand (when grand (.toString grand))]
         (when (and parent grand (= "bin" (str (.getFileName parent)))
                    (or (nil? denied-ws-root)
                        (and (not (paths-overlap? lex-raw denied-ws-root))
                             (not (paths-overlap? lex-grand denied-ws-root)))))
           (let [grand-real (canonicalize-path grand)]
             (when (or (nil? denied-ws-root) (not (paths-overlap? grand-real denied-ws-root)))
               (let [^Path cfg-path (.resolve ^Path (to-path grand-real) "pyvenv.cfg")]
                 (when (Files/isRegularFile cfg-path no-links)
                   (add! grand-real)
                   (when-let [cfg (read-pyvenv-cfg-bounded cfg-path)]
                     (when-let [home-real (valid-untrusted-venv-home (get cfg "home") rp denied-ws-root)]
                       (add! home-real)
                       (add-real-runtime-prefix! add! (str home-real "/python3")))))))))))
     ;; 2. Real binary runtime prefix detection
     (doseq [real real-paths :when (string? real)]
       (add-real-runtime-prefix! add! real))
     (persistent! @out))))

(defn- discover-outbound-ca-paths
  "Discover existing Homebrew/local OpenSSL CA certificate paths (never private keys)
  so HTTPS works cleanly inside Seatbelt without hardcoding raw paths."
  []
  (let [bases (filter #(.isDirectory ^File %) (map io/file ["/opt/homebrew/etc" "/usr/local/etc"]))
        openssl-dirs (for [^File base bases
                           ^File child (or (.listFiles base) [])
                           :when (and (.isDirectory child)
                                      (str/starts-with? (.getName child) "openssl"))]
                       child)
        dirs (concat (map #(io/file % "ca-certificates") bases)
                     (map #(io/file % "certs") openssl-dirs))
        files (for [^File d openssl-dirs
                    nm ["cert.pem" "openssl.cnf" "ct_log_list.cnf"]]
                (io/file d nm))]
    {:dirs  (vec (distinct (keep #(when (.isDirectory ^File %) (canonicalize-path %)) dirs)))
     :files (vec (distinct (keep #(when (.isFile ^File %) (canonicalize-path %)) files)))}))

(defn- sbpl-param-list [kind param-names]
  (map (fn [p] (str "  (" kind " (param \"" p "\"))")) param-names))

(defn- sbpl-block [header clauses]
  (str "(" header "\n" (str/join "\n" clauses) ")"))

(defn- resolve-helper-executables
  "Resolve caller-declared `:helper-executables` (requires `:allow-subprocesses? true`)
  into lexical/raw/real paths and runtime grant dirs, validating BOTH original lexical
  spelling and canonicalized paths against `denied-overlap?` BEFORE framework probing or
  pyvenv.cfg inspection."
  [helper-execs cwd lex-cwd env denied-overlap?]
  (let [items (take 16 (keep (fn [raw]
                               (try
                                 (let [{:keys [lex resolved]} (resolve-command-executable-info (str raw) cwd lex-cwd env)]
                                   (when-not (denied-overlap? lex)
                                     (let [raw-p (canonical-parent-path resolved)
                                           real-p (canonicalize-path resolved)]
                                       (when (and (existing-regular-file? real-p)
                                                  (not (denied-overlap? raw-p))
                                                  (not (denied-overlap? real-p)))
                                         (let [py-p (resolve-python-binary real-p)]
                                           (when-not (denied-overlap? py-p)
                                             {:raw lex :real real-p :py py-p}))))))
                                 (catch Exception _ nil)))
                             helper-execs))
        raws (mapv :raw items)
        reals (vec (distinct (mapcat (fn [{:keys [real py]}] [real py]) items)))]
    {:raw-paths raws :real-paths reals}))

(defn- resolve-exec-and-paths
  "Phase 1 of Seatbelt profile construction: resolve command, shebang, helper executables,
  runtime dirs, and enforce denied/read-only workspace boundaries."
  [normalized-spec]
  (let [command (:command normalized-spec)
        _ (when-not (and (sequential? command) (seq command) (every? string? command))
            (throw (ex-info "Expected non-empty :command vector of strings" {:command command})))
        _ (doseq [arg command] (check-no-nul! arg "command argument"))
        env (or (:env normalized-spec) {})
        cwd (:cwd normalized-spec)
        lex-cwd (or (:raw-cwd normalized-spec) cwd)
        sandbox (or (:sandbox normalized-spec) {})
        network (or (:network sandbox) :none)
        allow-subprocesses? (boolean (:allow-subprocesses? sandbox))
        allow-file-issue-extension? (boolean (:allow-file-issue-extension? sandbox))
        allow-libreoffice-ipc? (boolean (:allow-libreoffice-ipc? sandbox))
        allow-mach-services (vec (distinct (map #(check-no-nul! % "mach service")
                                                (or (:allow-mach-services sandbox) []))))
        allow-iokit-classes (vec (distinct (map #(check-no-nul! % "iokit class")
                                                (or (:allow-iokit-classes sandbox) []))))
        ws-access (get sandbox :workspace-access :read-write)
        denied-ws-raw (or (:denied-workspace-root sandbox)
                          (when (= :none ws-access) (:workspace-root normalized-spec)))
        denied-ws-root (some-> denied-ws-raw canonicalize-path)
        denied-ws-lex (some-> (or (:raw-denied-workspace-root sandbox) denied-ws-raw) lexical-abs-path)
        denied-overlap? (fn [p]
                          (and p
                               (or (and denied-ws-root (paths-overlap? p denied-ws-root))
                                   (and denied-ws-lex (paths-overlap? p denied-ws-lex)))))
        ro-ws-root (when (= :read-only ws-access)
                     (some-> (:workspace-root normalized-spec) canonicalize-path))
        work-dir-raw (or (:work-dir normalized-spec) (:work-dir sandbox))
        work-dir (when work-dir-raw (canonicalize-path work-dir-raw))
        _ (when (and denied-ws-root work-dir (denied-overlap? work-dir))
            (throw (ex-info (str "macOS Seatbelt :work-dir overlaps denied :workspace-root ("
                                 denied-ws-root ") under :workspace-access :none: " work-dir)
                            {:tool-status "launch_error" :reason :policy-violation
                             :denied-workspace-root denied-ws-root :path work-dir})))
        {lex-cmd0 :lex resolved-cmd0 :resolved} (resolve-command-executable-info (first command) cwd lex-cwd env)
        resolved-command (assoc (vec command) 0 resolved-cmd0)
        raw-cmd0 (canonical-parent-path resolved-cmd0)
        real-cmd0 (canonicalize-path resolved-cmd0)
        ;; Check lexical & resolved command paths BEFORE any framework probe or shebang read.
        _ (when denied-ws-root
            (doseq [p (distinct (keep identity [lex-cmd0 raw-cmd0 real-cmd0]))]
              (when (denied-overlap? p)
                (throw (ex-info (str "macOS Seatbelt required executable/interpreter overlaps denied :workspace-root ("
                                     denied-ws-root ") under :workspace-access :none: " p)
                                {:tool-status "launch_error" :reason :policy-violation
                                 :denied-workspace-root denied-ws-root :path p})))))
        exec-bin (resolve-python-binary real-cmd0)
        _ (when (and denied-ws-root (denied-overlap? exec-bin))
            (throw (ex-info (str "macOS Seatbelt required executable/interpreter overlaps denied :workspace-root ("
                                 denied-ws-root ") under :workspace-access :none: " exec-bin)
                            {:tool-status "launch_error" :reason :policy-violation
                             :denied-workspace-root denied-ws-root :path exec-bin})))
        shebang (shebang-targets real-cmd0 env)
        shebang-interps (or (:interpreters shebang) [])
        _ (when denied-ws-root
            (doseq [p (distinct (keep identity (concat (:lex-targets shebang) (:raw-targets shebang) shebang-interps)))]
              (when (denied-overlap? p)
                (throw (ex-info (str "macOS Seatbelt required executable/interpreter overlaps denied :workspace-root ("
                                     denied-ws-root ") under :workspace-access :none: " p)
                                {:tool-status "launch_error" :reason :policy-violation
                                 :denied-workspace-root denied-ws-root :path p})))))
        shebang-py-bins (mapv resolve-python-binary shebang-interps)
        initial-execs (vec (distinct (concat [exec-bin real-cmd0] shebang-interps shebang-py-bins)))
        uses-bin-sh? (boolean (or allow-subprocesses? (some #(= "/bin/sh" %) initial-execs)))
        sh-variant (when uses-bin-sh? (sh-variant-binary))
        all-exec-bins (vec (distinct (keep identity (conj initial-execs sh-variant))))
        exec-extras (vec (remove #(= % exec-bin) all-exec-bins))
        _ (when denied-ws-root
            (doseq [p all-exec-bins]
              (when (denied-overlap? p)
                (throw (ex-info (str "macOS Seatbelt required executable/interpreter overlaps denied :workspace-root ("
                                     denied-ws-root ") under :workspace-access :none: " p)
                                {:tool-status "launch_error" :reason :policy-violation
                                 :denied-workspace-root denied-ws-root :path p})))))
        strip-denied-ws (fn [paths]
                          (if denied-ws-root
                            (vec (remove denied-overlap? paths))
                            (vec paths)))
        helper-info (when (and allow-subprocesses? (seq (:helper-executables sandbox)))
                      (resolve-helper-executables (:helper-executables sandbox) cwd lex-cwd env denied-overlap?))
        inferred-dirs (strip-denied-ws
                        (infer-runtime-dirs (concat [lex-cmd0]
                                                    (:lex-targets shebang)
                                                    (:raw-paths helper-info))
                                            (concat all-exec-bins (:real-paths helper-info))
                                            denied-ws-root))
        exec-paths (strip-denied-ws
                     (distinct (concat (map canonicalize-path (remove nil? (:exec-paths sandbox)))
                                       (:real-paths helper-info)
                                       inferred-dirs)))
        read-paths (strip-denied-ws
                     (distinct (map canonicalize-path (remove nil? (:read-paths sandbox)))))
        read-literals (strip-denied-ws
                        (distinct (map canonicalize-path (remove nil? (:read-literals sandbox)))))
        write-paths (strip-denied-ws
                      (distinct (concat (when work-dir [work-dir])
                                        (map canonicalize-path (remove nil? (:write-paths sandbox))))))
        _ (when ro-ws-root
            (doseq [p write-paths]
              (when (paths-overlap? p ro-ws-root)
                (throw (ex-info (str "macOS Seatbelt write grant overlaps :workspace-root ("
                                     ro-ws-root ") under :workspace-access :read-only: " p)
                                {:tool-status "launch_error" :reason :policy-violation
                                 :workspace-root ro-ws-root :path p})))))
        [exec-dirs exec-files] (partition-dirs exec-paths)
        [read-dirs read-files] (partition-dirs read-paths)
        work-dir-is-dir? (boolean (and work-dir (existing-dir? work-dir)))
        other-writes (if work-dir-is-dir? (vec (remove #(= % work-dir) write-paths)) write-paths)
        [write-dirs write-files] (partition-dirs other-writes)
        all-exec-and-bin (concat all-exec-bins exec-paths)
        lo-pipe-paths (when (and allow-libreoffice-ipc? work-dir) (libreoffice-pipe-paths work-dir))
        _ (when (and denied-ws-root (some #(paths-overlap? % denied-ws-root) lo-pipe-paths))
            (throw (ex-info (str "macOS Seatbelt LibreOffice IPC pipe overlaps denied :workspace-root ("
                                 denied-ws-root ") under :workspace-access :none")
                            {:tool-status "launch_error" :reason :policy-violation
                             :denied-workspace-root denied-ws-root})))
        ca-paths (when (= :outbound network)
                   (let [{:keys [dirs files]} (discover-outbound-ca-paths)]
                     {:dirs (strip-denied-ws dirs) :files (strip-denied-ws files)}))]
    {:resolved-command            resolved-command
     :exec-bin                    exec-bin
     :exec-extras                 exec-extras
     :exec-dirs                   exec-dirs
     :exec-files                  exec-files
     :read-dirs                   read-dirs
     :read-files                  read-files
     :read-literals               read-literals
     :work-dir                    (when work-dir-is-dir? work-dir)
     :write-dirs                  write-dirs
     :write-files                 write-files
     :network                     network
     :allow-subprocesses?         allow-subprocesses?
     :uses-bin-sh?                uses-bin-sh?
     :allow-file-issue-extension? allow-file-issue-extension?
     :allow-mach-services         allow-mach-services
     :allow-iokit-classes         allow-iokit-classes
     :lo-pipe-paths               lo-pipe-paths
     :denied-ws-root              denied-ws-root
     :ca-paths                    ca-paths
     :arm-homebrew?               (boolean (some #(str/starts-with? ^String % "/opt/homebrew/") all-exec-and-bin))
     :intel-homebrew?             (boolean (some #(or (str/starts-with? ^String % "/usr/local/Cellar/")
                                                      (str/starts-with? ^String % "/usr/local/opt/"))
                                                 all-exec-and-bin))}))

(defn- bind-sbpl-params
  "Phase 2 (pure): allocate sorted 100% `-D KEY=VALUE` parameter bindings."
  [plan]
  (let [params (volatile! (sorted-map))
        bind! (fn [k v] (check-no-nul! v k) (vswap! params assoc k v) k)
        bind-indexed! (fn [prefix coll] (vec (map-indexed (fn [i v] (bind! (str prefix i) v)) coll)))]
    (bind! "EXEC_BIN" (:exec-bin plan))
    {:keys {:exec-extras   (bind-indexed! "EXEC_EXTRA_" (:exec-extras plan))
            :exec-dirs     (bind-indexed! "EXEC_DIR_" (:exec-dirs plan))
            :exec-files    (bind-indexed! "EXEC_FILE_" (:exec-files plan))
            :read-dirs     (bind-indexed! "READ_DIR_" (:read-dirs plan))
            :read-files    (bind-indexed! "READ_FILE_" (:read-files plan))
            :read-literals (bind-indexed! "RL" (:read-literals plan))
            :work-dir      (when-let [wd (:work-dir plan)] (bind! "WORK_DIR" wd))
            :write-dirs    (bind-indexed! "WRITE_DIR_" (:write-dirs plan))
            :write-files   (bind-indexed! "WRITE_FILE_" (:write-files plan))
            :mach          (bind-indexed! "MACH_" (:allow-mach-services plan))
            :iokit         (bind-indexed! "IOKIT_" (:allow-iokit-classes plan))
            :lo-pipes      (when (seq (:lo-pipe-paths plan)) (bind-indexed! "LO_PIPE_" (:lo-pipe-paths plan)))
            :denied-ws     (when-let [dw (:denied-ws-root plan)] (bind! "DENIED_WS_ROOT" dw))
            :ca-dirs       (when-let [ca (:ca-paths plan)] (bind-indexed! "SSL_CA_DIR_" (:dirs ca)))
            :ca-files      (when-let [ca (:ca-paths plan)] (bind-indexed! "SSL_CA_FILE_" (:files ca)))}
     :params @params}))

(defn- emit-sbpl-profile
  "Phase 3 (pure): assemble Seatbelt SBPL policy string preserving exact deny precedence."
  [{:keys [network allow-subprocesses? uses-bin-sh? allow-file-issue-extension?
           arm-homebrew? intel-homebrew?]}
   {:keys [exec-extras exec-dirs exec-files read-dirs read-files read-literals
           work-dir write-dirs write-files mach iokit lo-pipes denied-ws ca-dirs ca-files]}]
  (let [target-scope (if allow-subprocesses? "same-sandbox" "self")
        exec-literals (sbpl-param-list "literal" (into ["EXEC_BIN"] exec-extras))
        write-clauses (concat (when work-dir [(str "  (subpath (param \"" work-dir "\"))")])
                              (sbpl-param-list "subpath" write-dirs)
                              (sbpl-param-list "literal" write-files))
        lines
        (cond->
          ["(version 1)"
           "(deny default)"
           "(deny file-map-executable process-info* nvram*)"
           "(deny syscall-unix (syscall-number SYS_semget SYS_msgget SYS_shmget SYS_fsgetpath SYS_fsgetpath_ext SYS_setsid SYS_setpgid))"
           (str "(allow process-info* (target " target-scope "))")
           (str "(allow signal (target " target-scope "))")
           "(allow sysctl-read)"
           "(deny sysctl-read (sysctl-name-prefix \"kern.proc\") (sysctl-name-prefix \"net.\"))"
           "(allow file-read-metadata)"
           ;; System libraries + exec trees + executable binary literals
           (sbpl-block "allow file-read* file-map-executable"
                       (concat ["  (subpath \"/System/Library\")"
                                "  (subpath \"/usr/lib\")"
                                "  (subpath \"/System/Volumes/Preboot/Cryptexes/OS/System/Library\")"
                                "  (subpath \"/System/Volumes/Preboot/Cryptexes/OS/usr/lib\")"]
                               (when allow-subprocesses? ["  (subpath \"/bin\")" "  (subpath \"/usr/bin\")"])
                               (when arm-homebrew? ["  (regex #\"^/opt/homebrew/Cellar/[^/]+/[^/]+/lib(/|$)\")"])
                               (when intel-homebrew? ["  (regex #\"^/usr/local/Cellar/[^/]+/[^/]+/lib(/|$)\")"])
                               exec-literals
                               (sbpl-param-list "subpath" exec-dirs)
                               (sbpl-param-list "literal" exec-files)))
           ;; Base read-only system files + configured :read-paths
           (sbpl-block "allow file-read*"
                       (concat ["  (literal \"/\")"
                                "  (literal \"/dev/null\")"
                                "  (literal \"/dev/urandom\")"
                                "  (literal \"/dev/random\")"
                                "  (literal \"/dev/zero\")"
                                "  (literal \"/private/etc/localtime\")"
                                "  (subpath \"/usr/share/zoneinfo\")"
                                "  (subpath \"/usr/share/icu\")"]
                               (when uses-bin-sh? ["  (literal \"/private/var/select/sh\")"])
                               (sbpl-param-list "subpath" read-dirs)
                               (sbpl-param-list "literal" read-files)))]
          (seq read-literals)
          (conj (sbpl-block "allow file-read-data" (sbpl-param-list "literal" read-literals)))

          true
          (conj "(allow file-write-data (literal \"/dev/null\"))")

          (seq write-clauses)
          (conj (sbpl-block "allow file-read* file-write*" write-clauses))

          allow-subprocesses?
          (conj "(allow process-fork)"
                (sbpl-block "allow process-exec"
                            (concat exec-literals
                                    (sbpl-param-list "subpath" exec-dirs)
                                    (sbpl-param-list "literal" exec-files)
                                    ["  (subpath \"/bin\")" "  (subpath \"/usr/bin\")"])))

          (not allow-subprocesses?)
          (conj (sbpl-block "allow process-exec" exec-literals))

          ;; Outbound network (IPv4 only + localhost deny with `ip` to override ip4 + mDNSResponder + CA certs)
          (= :outbound network)
          (conj "(allow network-outbound (remote ip4 \"*:*\"))"
                "(deny network-outbound (remote ip \"localhost:*\"))"
                "(allow network-outbound (literal \"/private/var/run/mDNSResponder\"))"
                (sbpl-block "allow file-read*"
                            (concat ["  (literal \"/private/etc/resolv.conf\")"
                                     "  (literal \"/private/var/run/resolv.conf\")"
                                     "  (literal \"/private/etc/hosts\")"
                                     "  (literal \"/private/var/run/mDNSResponder\")"
                                     "  (subpath \"/System/Library/Security\")"
                                     "  (literal \"/private/etc/ssl/cert.pem\")"
                                     "  (subpath \"/private/etc/ssl/certs\")"
                                     "  (literal \"/private/etc/ssl/openssl.cnf\")"]
                                    (sbpl-param-list "subpath" ca-dirs)
                                    (sbpl-param-list "literal" ca-files)))
                (sbpl-block "allow mach-lookup"
                            ["  (global-name \"com.apple.SystemConfiguration.configd\")"
                             "  (global-name \"com.apple.trustd.agent\")"
                             "  (global-name \"com.apple.TrustEvaluationAgent\")"
                             "  (global-name \"com.apple.networkd\")"
                             "  (global-name \"com.apple.dnssd.service\")"
                             "  (global-name \"com.apple.mDNSResponder\")"]))

          (seq mach)
          (conj (sbpl-block "allow mach-lookup" (sbpl-param-list "global-name" mach)))

          (and allow-file-issue-extension? work-dir)
          (conj (str "(allow file-issue-extension\n"
                     "  (require-all\n"
                     "    (extension-class \"com.apple.app-sandbox.read\" \"com.apple.app-sandbox.read-write\")\n"
                     "    (subpath (param \"" work-dir "\"))))"))

          (seq lo-pipes)
          (conj "(allow file-write-data (literal \"/private/tmp\"))"
                (sbpl-block "allow file-read* file-write*" (sbpl-param-list "literal" lo-pipes))
                (sbpl-block "allow network-bind network-outbound network-inbound" (sbpl-param-list "literal" lo-pipes)))

          (seq iokit)
          (conj (sbpl-block "allow iokit-open" (sbpl-param-list "iokit-user-client-class" iokit)))

          ;; Emit denied workspace guard last so Seatbelt last-match-wins blocks all access.
          denied-ws
          (conj (str "(deny file-read* file-write* file-map-executable process-exec (subpath (param \"" denied-ws "\")))")
                (str "(deny file-read-metadata (subpath (param \"" denied-ws "\")))")))]
    (str/join "\n" lines)))

(defn- build-profile
  "Build a 100% -D parameterized macOS Seatbelt SBPL profile from normalized-spec.
  Returns {:profile sbpl-string :params sorted-param-map :exec-bin canonical-exec-bin
           :resolved-command command-vector}."
  [normalized-spec]
  (let [plan (resolve-exec-and-paths normalized-spec)
        {:keys [params] pkeys :keys} (bind-sbpl-params plan)]
    {:profile          (emit-sbpl-profile plan pkeys)
     :params           params
     :exec-bin         (:exec-bin plan)
     :resolved-command (:resolved-command plan)}))

(defn- build-command
  "Build the /usr/bin/sandbox-exec command vector for normalized-spec."
  [normalized-spec]
  (let [{:keys [profile params resolved-command]} (build-profile normalized-spec)
        d-args (mapcat (fn [[k v]] ["-D" (str k "=" v)]) params)]
    (into [sandbox-exec-path]
          (concat d-args ["-p" profile "--"] resolved-command))))

;; Resource limits contract on macOS Seatbelt:
;; - `:max-fsize` is enforced via hard+soft `RLIMIT_FSIZE` (`ulimit -H -S -f`).
;; - `:allow-subprocesses? false` is enforced in the Seatbelt kernel profile via `(deny process-fork)`.
;; - `:max-procs` is NOT applied via `ulimit -u` (`RLIMIT_NPROC`) because XNU enforces `RLIMIT_NPROC`
;;   per-UID across all user desktop processes (applying e.g. 16 would immediately break fork/exec).
;; - `:max-memory` is NOT applied via `RLIMIT_AS`/`RLIMIT_DATA` because macOS dyld/V8/JVM virtual
;;   address reservations exceed physical RSS and fail startup under hard address-space caps.
(defn- wrap-rlimit-fsize [sandbox-cmd max-fsize]
  (if (and (integer? max-fsize) (pos? max-fsize))
    ;; /bin/bash -p ignores BASH_ENV, SHELLOPTS, PS4, and BASH_FUNC_*%%, and
    ;; its `ulimit -f` always uses 1024-byte blocks on macOS. Lower BOTH hard
    ;; and soft limits and fail closed (exit 126) if ulimit fails.
    (let [blocks (max 1 (quot (long max-fsize) 1024))]
      (into ["/bin/bash" "-p" "-c"
             "h=$(ulimit -H -f) || exit 126; if [ \"$h\" = unlimited ] || [ \"$h\" -gt \"$1\" ] 2>/dev/null; then ulimit -H -S -f \"$1\" || exit 126; elif ! [ \"$h\" -le \"$1\" ] 2>/dev/null; then exit 126; fi; shift; exec \"$@\""
             "bash" (str blocks)]
            sandbox-cmd))
    sandbox-cmd))

(defn- prepare-spawn
  "Validate availability, sanitize env, build the Seatbelt + RLIMIT_FSIZE launch
  command, and return an updated spec ready for ProcessBuilder execution."
  [normalized-spec]
  (when-not (available?)
    (throw (ex-info "macOS Seatbelt sandbox (/usr/bin/sandbox-exec) is unavailable"
                    {:tool-status "launch_error" :platform :macos})))
  (let [env (sanitize-env (:env normalized-spec))
        sanitized-spec (assoc normalized-spec :env env)
        sandbox-cmd (build-command sanitized-spec)
        max-fsize (get-in sanitized-spec [:sandbox :limits :max-fsize])
        launch-cmd (wrap-rlimit-fsize sandbox-cmd max-fsize)]
    (assoc sanitized-spec :command launch-cmd)))

{:available?             available?
 :prepare-spawn          prepare-spawn
 :build-profile          build-profile
 :build-command          build-command
 :libreoffice-pipe-paths libreoffice-pipe-paths
 :resolve-python-binary  resolve-python-binary}
