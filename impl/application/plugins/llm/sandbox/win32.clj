;; Windows AppContainer + Job Object sandbox backend delegating Win32 API calls
;; to the native helper `sandbox/windows/cordis-win-sandbox.exe` so Java
;; ProcessBuilder owns all pipes, timeouts, and process handles.
;; Evaluated in a fresh anonymous namespace (no ns declaration); returns a backend map.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis.fs :as fs]
         '[cordis.workspace :as workspace])
(import '[java.io File]
        '[java.lang ProcessBuilder ProcessBuilder$Redirect ProcessHandle]
        '[java.nio.charset StandardCharsets]
        '[java.nio.file Files LinkOption NoSuchFileException Path]
        '[java.nio.file.attribute BasicFileAttributes]
        '[java.security SecureRandom]
        '[java.util HexFormat Locale]
        '[java.util.concurrent TimeUnit]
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

(def ^:private ^"[Ljava.nio.file.LinkOption;" follow-links (:follow-links common-mod))
(def ^:private ^"[Ljava.nio.file.LinkOption;" no-links (:no-links common-mod))
(def ^:private device-root-path? (:device-root-path? common-mod))
(def ^:private read-pyvenv-cfg-bounded (:read-pyvenv-cfg-bounded common-mod))
(def ^:private max-win32-command-line-chars 32766)
(def ^:private python-exe-pattern #"(?i)^pythonw?(?:\d+(?:\.\d+)*)?\.exe$")
(def ^:private helper-env-allowlist
  #{"SYSTEMROOT" "WINDIR" "LOCALAPPDATA" "APPDATA" "USERPROFILE" "TEMP" "TMP" "COMSPEC" "PATHEXT"})
(def ^:private secure-random (SecureRandom.))

;; Per-JVM nonce AppContainer profile state:
;; - Normal sequential launches reuse 1 profile per network mode (:none / :outbound).
;; - Concurrent launches in the same JVM each check out a distinct nonce profile
;;   so ACL revocations and AppContainer SIDs never interfere.
;; - All created profiles are deleted via `--delete-profile` on `:close!`.
(def ^:private profile-state
  (atom {:free {}
         :in-use {}
         :all #{}
         :closed? false
         :swept? false}))

(defn- check-no-nul! ^String [label s]
  ((:check-no-nul! common-mod) s label {:tool-status "launch_error"}))

(defn- helper-exe
  "Locate cordis-win-sandbox.exe via CORDIS_WIN_SANDBOX_EXE override or sibling windows/ dir."
  ^File []
  (let [override (some-> (System/getenv "CORDIS_WIN_SANDBOX_EXE") str/trim not-empty)
        ^File cand (if override
                     (io/file override)
                     (io/file here "windows" "cordis-win-sandbox.exe"))]
    (when (.isFile cand) cand)))

(defn- available? []
  (boolean (and (fs/windows-os?) (some? (helper-exe)))))

(defn- random-nonce-hex ^String []
  (let [bs (byte-array 4)]
    (.nextBytes ^SecureRandom secure-random bs)
    (.formatHex (HexFormat/of) bs)))

(defn- network-tag ^String [network-mode]
  (case (or network-mode :none)
    :none "Off"
    :outbound "Net"
    (throw (ex-info (str "Unsupported sandbox :network mode: " (pr-str network-mode))
                    {:network network-mode :tool-status "launch_error"}))))

(defn- current-user-id ^String []
  (or (not-empty (System/getenv "USERNAME"))
      (not-empty (System/getProperty "user.name"))
      "default"))

(defn- profile-prefix ^String [user-id network-mode]
  (let [uid (check-no-nul! "user-id" (str (or user-id "default")))
        h (subs (fs/sha256-hex uid) 0 12)]
    (str "Cordis.Sandbox." (network-tag network-mode) "." h ".")))

(defn- profile-name
  "Build a per-JVM nonce AppContainer profile name (<= 64 chars):
  Cordis.Sandbox.(Off|Net).<12-hex-user>.<pid>.<8-hex-nonce>"
  (^String [user-id network-mode]
   (profile-name user-id network-mode (.pid (ProcessHandle/current)) (random-nonce-hex)))
  (^String [user-id network-mode pid nonce]
   (let [pname (str (profile-prefix user-id network-mode) pid "." (check-no-nul! "nonce" (str nonce)))]
     (when (> (count pname) 64)
       (throw (ex-info "AppContainer profile name exceeds 64-character Windows limit"
                       {:profile-name pname :tool-status "launch_error"})))
     pname)))

(defn- profile-bucket
  ([network-mode]
   (if (= :outbound network-mode) :outbound :none))
  ([network-mode workspace-access]
   (if (nil? workspace-access)
     (profile-bucket network-mode)
     [(profile-bucket network-mode) workspace-access])))

(defn- checkout-profile!
  "Check out an AppContainer profile from `state-atom`, returning an owning checkout
  map `{:profile ^String pname :token token}`. Settlement via `release-profile!` or
  `retire-profile!` requires this owning checkout map so a stale release can never
  clear a subsequent owner after profile reuse."
  ([state-atom user-id network-mode]
   (checkout-profile! state-atom user-id network-mode nil))
  ([state-atom user-id network-mode workspace-access]
   (let [net (if (= :outbound network-mode) :outbound :none)
         bucket (profile-bucket net workspace-access)
         fresh-candidate (profile-name user-id net)
         token (Object.)
         [old _]
         (swap-vals!
           state-atom
           (fn [st]
             (when (:closed? st)
               (throw (ex-info "Windows AppContainer sandbox backend is closed"
                               {:tool-status "launch_error" :reason :sandbox-closed})))
             (let [free-list (get-in st [:free bucket] [])
                   iu (or (:in-use st) {})]
               (if (seq free-list)
                 (let [picked (peek free-list)]
                   (-> st
                       (assoc-in [:free bucket] (pop free-list))
                       (assoc :in-use (assoc iu picked token))))
                 (-> st
                     (update :all (fnil conj #{}) fresh-candidate)
                     (assoc :in-use (assoc iu fresh-candidate token)))))))
         free-list (get-in old [:free bucket] [])
         picked (if (seq free-list) (peek free-list) fresh-candidate)]
     {:profile picked :token token})))

(defn- release-profile!
  "Release an AppContainer profile ONLY if the caller presents the current owning
  checkout map `{:profile :token}`. Bare profile names are ignored fail-closed."
  ([state-atom network-mode checkout]
   (release-profile! state-atom network-mode nil checkout))
  ([state-atom network-mode workspace-access checkout]
   (when (map? checkout)
     (let [pname (:profile checkout)
           expected-token (:token checkout)]
       (when (and (string? pname) (some? expected-token))
         (let [bucket (profile-bucket network-mode workspace-access)
               [old new]
               (swap-vals!
                 state-atom
                 (fn [st]
                   (let [iu (or (:in-use st) {})
                         cur-tok (get iu pname)]
                     (cond
                       (not (identical? cur-tok expected-token)) st

                       (not (contains? (:all st) pname))
                       (assoc st :in-use (dissoc iu pname))

                       (:closed? st)
                       (-> st
                           (assoc :in-use (dissoc iu pname))
                           (update :all disj pname))

                       :else
                       (-> st
                           (assoc :in-use (dissoc iu pname))
                           (update-in [:free bucket]
                                      (fn [v]
                                        (let [v (or v [])]
                                          (if (some #{pname} v) v (conj v pname))))))))))]
           (when (and (:closed? old)
                      (identical? (get (:in-use old) pname) expected-token)
                      (contains? (:all old) pname)
                      (not (contains? (:all new) pname)))
             :retired-on-close)))))))

(defn- retire-profile!
  "Permanently remove a profile from the reusable pool ONLY when the caller owns
  the active checkout map `{:profile :token}`."
  [state-atom checkout]
  (when (map? checkout)
    (let [pname (:profile checkout)
          expected-token (:token checkout)]
      (when (and (string? pname) (some? expected-token))
        (swap! state-atom
               (fn [st]
                 (let [iu (or (:in-use st) {})]
                   (if-not (identical? (get iu pname) expected-token)
                     st
                     (-> st
                         (update :all (fnil disj #{}) pname)
                         (assoc :in-use (dissoc iu pname))
                         (update :free (fn [free-map]
                                         (into {}
                                               (map (fn [[k v]]
                                                      [k (into [] (remove #(= % pname)) v)]))
                                               free-map)))))))))))
  nil)

;; ---- Win32 Command Line Quoting & Batch Script Guard ----

(defn- batch-script-path? [^String exe]
  (when (string? exe)
    (let [cleaned (-> exe str/trim (str/replace #"[\.\s]+$" "") (.toLowerCase Locale/ROOT))]
      (or (str/ends-with? cleaned ".bat")
          (str/ends-with? cleaned ".cmd")))))

(defn- reject-batch-script-launcher! [^String exe policy]
  (when (and (not= :disabled policy) (batch-script-path? exe))
    (throw (ex-info (str "Windows batch script launcher (.bat/.cmd) is not permitted under sandbox :enforce mode: " exe)
                    {:executable exe
                     :reason :unsupported-script-launcher
                     :tool-status "launch_error"}))))

(defn- needs-win32-quoting? [^String s]
  (or (empty? s)
      (loop [i (long 0), n (long (.length s))]
        (if (< i n)
          (let [c (.charAt s (int i))]
            (if (or (= c \space) (= c \tab) (= c \newline) (= c \return) (= c \u000B) (= c \"))
              true
              (recur (inc i) n)))
          false))))

(defn- quote-win32-arg ^String [^String arg]
  (check-no-nul! "command argument" arg)
  (if-not (needs-win32-quoting? arg)
    arg
    (let [sb (StringBuilder.)]
      (.append sb \")
      (loop [i (long 0), n (long (.length arg)), bs (long 0)]
        (if (< i n)
          (let [c (.charAt arg (int i))]
            (cond
              (= c \\) (recur (inc i) n (inc bs))
              (= c \") (do (dotimes [_ (inc (* 2 bs))] (.append sb \\))
                           (.append sb \")
                           (recur (inc i) n 0))
              :else (do (dotimes [_ bs] (.append sb \\))
                        (.append sb c)
                        (recur (inc i) n 0))))
          (do (dotimes [_ (* 2 bs)] (.append sb \\))
              (.append sb \")
              (.toString sb)))))))

(defn- format-command-line
  "Format argv using exact Windows CommandLineToArgvW quoting rules and enforce
  CreateProcessW's 32,766 UTF-16 code-unit limit."
  ^String [argv]
  (when-not (and (sequential? argv) (seq argv))
    (throw (ex-info "Expected non-empty command vector" {:argv argv :tool-status "launch_error"})))
  (let [cmdline (str/join " " (map quote-win32-arg argv))]
    (when (> (.length cmdline) max-win32-command-line-chars)
      (throw (ex-info (str "Windows command line length (" (.length cmdline)
                           ") exceeds maximum " max-win32-command-line-chars " UTF-16 code units")
                      {:length (.length cmdline)
                       :max-length max-win32-command-line-chars
                       :reason :command-line-too-long
                       :tool-status "launch_error"})))
    cmdline))

;; ---- Path Normalization & Broad-Root Validation ----

(defn- win32-device-prefixed-path? [^String s]
  (boolean (and (string? s) (re-find #"^[\\/]{2}[?.][\\/]" s))))

(defn- strip-trailing-sep ^String [^String s ^String sep]
  (cond
    (or (= s sep) (and (= (count s) 3) (= (nth s 1) \:) (= (str (nth s 2)) sep))) s
    (str/ends-with? s sep) (recur (subs s 0 (dec (count s))) sep)
    :else s))

(defn- raw-path-str [p]
  (cond
    (instance? File p) (.getPath ^File p)
    (instance? Path p) (.toString ^Path p)
    (string? p) p
    :else nil))

(defn- normalize-acl-path [p]
  (when (some? p)
    (let [raw (or (raw-path-str p) (str p))
          _ (check-no-nul! "ACL path" raw)]
      (when-not (str/blank? raw)
        (cond
          (fs/windows-os?)
          (strip-trailing-sep (workspace/canonicalize-path raw) "\\")

          (workspace/windows-style-path? raw)
          (strip-trailing-sep (str/replace raw "/" "\\") "\\")

          :else
          (let [^Path path (try (.toPath (io/file raw)) (catch Exception _ nil))]
            (strip-trailing-sep
              (if (and path (Files/exists path follow-links))
                (try (.toString (.toRealPath path follow-links)) (catch Exception _ raw))
                raw)
              "/")))))))

(defn- path-dedup-key ^String [^String p]
  (if (or (fs/windows-os?) (workspace/windows-style-path? p) (win32-device-prefixed-path? p))
    (.toLowerCase p Locale/ROOT)
    p))

(defn- normalize-lexical-segments
  "Resolve `.` and `..` path segments purely lexically on a forward-slash Windows/UNC
  path string WITHOUT touching the filesystem or following symlinks/junctions."
  ^String [^String fwd]
  (let [[prefix rest-str]
        (cond
          (re-find #"^[A-Za-z]:/" fwd)
          [(subs fwd 0 3) (subs fwd 3)]

          (re-find #"^//[^/]+/[^/]+(?:/|$)" fwd)
          (let [m (re-find #"^(//[^/]+/[^/]+)(?:/(.*))?$" fwd)]
            [(str (nth m 1) "/") (or (nth m 2) "")])

          (str/starts-with? fwd "/")
          ["/" (subs fwd 1)]

          :else
          ["" fwd])
        parts (reduce (fn [acc seg]
                        (cond
                          (or (empty? seg) (= "." seg)) acc
                          (= ".." seg) (if (seq acc) (pop acc) acc)
                          :else (conj acc seg)))
                      []
                      (str/split rest-str #"/+"))]
    (strip-trailing-sep (str prefix (str/join "/" parts)) "/")))

(defn- lexical-norm-path ^String [p]
  (when (some? p)
    (let [raw (or (raw-path-str p) (str p))]
      (when (and (not (str/blank? raw)) (not (str/includes? raw "\u0000")))
        (let [fwd (str/replace raw "\\" "/")]
          (if (workspace/windows-style-path? raw)
            (normalize-lexical-segments fwd)
            (try
              (strip-trailing-sep (.toString (.normalize (.toAbsolutePath (.toPath (io/file raw))))) "/")
              (catch Exception _ (normalize-lexical-segments fwd)))))))))

(defn- lexical-paths-overlap?
  "Pure lexical path containment/overlap check WITHOUT resolving symlinks or junctions."
  [a b]
  (when (and a b)
    ((:posix-paths-overlap? common-mod) (lexical-norm-path a) (lexical-norm-path b) true)))

(defn- win-paths-overlap? [a b]
  (when (and a b)
    (or (lexical-paths-overlap? a b)
        (let [ka (some-> (normalize-acl-path a) (str/replace "\\" "/"))
              kb (some-> (normalize-acl-path b) (str/replace "\\" "/"))]
          ((:posix-paths-overlap? common-mod) ka kb true)))))

(defn- path-depth ^long [^String p]
  (let [s (strip-trailing-sep (str/replace (or p "") "/" "\\") "\\")]
    (loop [i (long 0), n (long (.length s)), c (long 0)]
      (if (< i n)
        (recur (inc i) n (if (= (.charAt s (int i)) \\) (inc c) c))
        c))))

(defn- sort-paths-shallow-first [paths]
  (vec (sort-by (fn [^String p] [(path-depth p) (path-dedup-key p)]) paths)))

(defn- dedup-paths [paths]
  (reduce (fn [m p]
            (if-let [norm (normalize-acl-path p)]
              (let [k (path-dedup-key norm)]
                (if (contains? m k) m (assoc m k norm)))
              m))
          {}
          paths))

(defn- broad-root-dir?
  "True if `dir` is nil/blank, contains NUL, is a Win32 Volume/GlobalRoot device path,
  matches `cordis.workspace/system-dir?`, or is a top-level user Desktop/Documents/Downloads dir."
  [dir]
  (let [raw (raw-path-str dir)]
    (if (or (nil? raw) (str/blank? raw) (str/includes? ^String raw "\u0000"))
      true
      (or (device-root-path? raw)
          (workspace/system-dir? raw)
          (let [home (or (not-empty (System/getenv "USERPROFILE"))
                         (not-empty (System/getProperty "user.home")))]
            (boolean
              (when home
                (let [norm-fn (if (workspace/windows-style-path? raw)
                                workspace/normalize-windows-path
                                #(-> ^String % (str/replace #"/+$" "") (.toLowerCase Locale/ROOT)))
                      nr (norm-fn raw)]
                  (some #(= nr (norm-fn (str home File/separator %)))
                        ["Desktop" "Documents" "Downloads"])))))))))

(defn- validate-workspace-root! [ws]
  (when (some? ws)
    (let [raw (or (raw-path-str ws)
                  (throw (ex-info "Expected :workspace-root to be a path"
                                  {:tool-status "launch_error" :reason :invalid-workspace :workspace-root ws})))]
      (when (or (str/blank? raw) (str/includes? ^String raw "\u0000"))
        (throw (ex-info "Expected non-blank :workspace-root without NUL bytes"
                        {:tool-status "launch_error" :reason :invalid-workspace :workspace-root ws})))
      (let [norm (normalize-acl-path ws)]
        (when (or (broad-root-dir? raw) (and norm (broad-root-dir? norm)))
          (throw (ex-info (str "Refusing to grant AppContainer ACL on broad/system :workspace-root: " raw)
                          {:tool-status "launch_error" :reason :invalid-workspace :workspace-root raw})))
        norm))))

(defn- build-acl-plan-maps [normalized-spec]
  (let [ws-norm (validate-workspace-root! (:workspace-root normalized-spec))
        sandbox (or (:sandbox normalized-spec) {})
        rx-map (dedup-paths (:exec-paths sandbox))
        rw-map (dedup-paths (concat (:write-paths sandbox)
                                    (when-let [wd (:work-dir normalized-spec)] [wd])))
        r-map (into {} (remove (fn [[k _]] (or (contains? rx-map k) (contains? rw-map k))))
                    (dedup-paths (:read-paths sandbox)))
        dir-attr-map (into {} (remove (fn [[k _]] (or (contains? rx-map k) (contains? rw-map k) (contains? r-map k))))
                           (dedup-paths (:read-literals sandbox)))]
    (cond-> {:rx-map rx-map :rw-map rw-map :r-map r-map :dir-attr-map dir-attr-map}
      ws-norm (assoc :workspace-root ws-norm))))

(defn- build-acl-plan
  "Compute deduplicated ACL grant sets from normalized-spec:
  {:static-rx :ephemeral-r :ephemeral-rw :ephemeral-dir-attr} plus optional :workspace-root."
  [normalized-spec]
  (let [{:keys [rx-map rw-map r-map dir-attr-map workspace-root]} (build-acl-plan-maps normalized-spec)]
    (cond-> {:static-rx (set (vals rx-map))
             :ephemeral-r (set (vals r-map))
             :ephemeral-rw (set (vals rw-map))
             :ephemeral-dir-attr (set (vals dir-attr-map))}
      workspace-root (assoc :workspace-root workspace-root))))

;; ---- Flattened PEP-405 Windows Python venv (pyvenv.cfg) Resolver ----

(defn- non-reparse-attrs ^BasicFileAttributes [^Path p]
  (try
    (let [^BasicFileAttributes a (Files/readAttributes p BasicFileAttributes no-links)]
      (when (and (not (.isSymbolicLink a)) (not (.isOther a))) a))
    (catch Exception _ nil)))

(defn- non-reparse-dir? [^Path p]
  (boolean (when-let [a (non-reparse-attrs p)] (.isDirectory a))))

(defn- non-reparse-regular-file? [^Path p]
  (boolean (when-let [a (non-reparse-attrs p)] (.isRegularFile a))))

(defn- parse-pyvenv-cfg [^File cfg-file]
  (when cfg-file
    (read-pyvenv-cfg-bounded (.toPath cfg-file))))

(defn- canonical-parent-preserved ^String [^File f]
  (let [^Path abs (.normalize (.toAbsolutePath (.toPath f)))
        ^Path parent (.getParent abs)
        ^Path fname (.getFileName abs)]
    (if (and parent fname)
      (let [^Path rp (try (if (Files/exists parent follow-links) (.toRealPath parent follow-links) parent)
                          (catch Exception _ parent))]
        (.toString (.resolve rp fname)))
      (.toString abs))))

(defn- valid-venv-home ^Path [^String home-raw]
  (when (and home-raw (not (str/includes? home-raw "\u0000")) (not (win32-device-prefixed-path? home-raw)))
    (let [^Path hp (try (.toPath (io/file home-raw)) (catch Exception _ nil))]
      (when (and hp (.isAbsolute hp) (non-reparse-dir? hp) (not (broad-root-dir? home-raw)))
        (let [^Path rh (try (.toRealPath hp follow-links) (catch Exception _ nil))]
          (when (and rh (not (broad-root-dir? rh))) rh))))))

(defn- valid-venv-base-exe ^String [^Path real-home ^String orig-key ^String cand]
  (when (and cand (not (str/includes? cand "\u0000")) (not (win32-device-prefixed-path? cand)))
    (let [^File cf (io/file cand)
          cname (.toLowerCase (.getName cf) Locale/ROOT)]
      (when (re-matches python-exe-pattern cname)
        (let [^Path cp (try (.toPath cf) (catch Exception _ nil))]
          (when (and cp (.isAbsolute cp) (non-reparse-regular-file? cp))
            (let [^Path rb (try (.toRealPath cp follow-links) (catch Exception _ nil))]
              (when (and rb (.equals (.getParent rb) real-home)
                         (not= (path-dedup-key (.toString rb)) orig-key))
                (.toString rb)))))))))

(defn- resolve-windows-python-venv
  "Resolve PEP 405 pyvenv.cfg (../pyvenv.cfg or ./pyvenv.cfg) to the real base
  Python executable while failing closed on tampered/broad/reparse targets."
  [exe-path]
  (when (some? exe-path)
    (let [^File exe-file (if (instance? File exe-path) exe-path (io/file (str exe-path)))
          fname (.toLowerCase (.getName exe-file) Locale/ROOT)]
      (when (re-matches python-exe-pattern fname)
        (let [orig-abs (canonical-parent-preserved exe-file)
              orig-key (path-dedup-key orig-abs)
              ^File parent (.getParentFile (io/file orig-abs))
              ^File grandparent (when parent (.getParentFile parent))
              ^File cfg-file (some #(let [^File c (when % (io/file % "pyvenv.cfg"))]
                                      (when (and c (.isFile c)) c))
                                   [grandparent parent])
              cfg (parse-pyvenv-cfg cfg-file)
              ^Path real-home (some-> (get cfg "home") str/trim not-empty valid-venv-home)]
          (when real-home
            (let [pythonw? (str/starts-with? fname "pythonw")
                  exp-base (some-> (get cfg "base-executable") str/trim not-empty)
                  exp-exe (some-> (get cfg "executable") str/trim not-empty)
                  check-base #(valid-venv-base-exe real-home orig-key %)
                  exp-exe-same? (and exp-exe
                                     (or (= (path-dedup-key exp-exe) orig-key)
                                         (try (= (path-dedup-key (canonical-parent-preserved (io/file exp-exe))) orig-key)
                                              (catch Exception _ false))))
                  exp-exe-dist? (and exp-exe (not exp-exe-same?))
                  tampered? (or (and exp-base (nil? (check-base exp-base)))
                                (and exp-exe-dist? (nil? (check-base exp-exe))))]
              (when-not tampered?
                (let [home-pyw (.toString (.resolve real-home "pythonw.exe"))
                      home-py (.toString (.resolve real-home "python.exe"))
                      cands (if pythonw?
                              [(when (and exp-base (str/starts-with? (.toLowerCase (.getName (io/file exp-base)) Locale/ROOT) "pythonw"))
                                 exp-base)
                               home-pyw exp-base (when exp-exe-dist? exp-exe) home-py]
                              [exp-base (when exp-exe-dist? exp-exe) home-py])]
                  (when-let [resolved-base (some check-base (keep identity cands))]
                    {:venv-dir (.getPath (.getParentFile cfg-file))
                     :pyvenv-cfg (.getPath cfg-file)
                     :home (.toString real-home)
                     :base-executable resolved-base
                     :original-executable orig-abs}))))))))))

(declare strict-absolute-path?)

(defn- validated-exe-path
  "Validate a primary or helper executable path BEFORE consulting pyvenv.cfg or deriving
  parent dirs: must be absolute, non-device-prefixed, existing non-reparse regular file,
  and disjoint from `denied-ws` both lexically (without following symlinks) and canonically."
  [raw denied-ws]
  (let [exe (when (some? raw) (str raw))]
    (when (and exe
               (not (str/blank? exe))
               (not (str/includes? exe "\u0000"))
               (not (win32-device-prefixed-path? exe))
               (strict-absolute-path? exe)
               (or (nil? denied-ws) (not (lexical-paths-overlap? exe denied-ws))))
      (let [^Path p (try (.toPath (io/file exe)) (catch Exception _ nil))]
        (when (and p (non-reparse-regular-file? p))
          (let [^Path real (try (.toRealPath p follow-links) (catch Exception _ nil))
                real-str (when real (.toString real))]
            (when (and real-str
                       (or (nil? denied-ws)
                           (and (not (lexical-paths-overlap? real-str denied-ws))
                                (not (win-paths-overlap? real-str denied-ws)))))
              {:exe exe :real real-str :parent (some-> (.getParent real) .toString)})))))))

(defn- maybe-apply-venv-resolution
  "Resolve PEP-405 pyvenv.cfg against `exe-path` (validated existing non-reparse image) and add
  its base Python home to `:exec-paths`. Fails closed BEFORE reading pyvenv.cfg if `exe-path`
  itself overlaps a denied workspace root (`:workspace-access :none`), and fails closed if
  the resolved venv home/base overlaps the denied workspace root."
  ([normalized-spec]
   (maybe-apply-venv-resolution normalized-spec (first (:command normalized-spec))))
  ([normalized-spec exe-path]
   (let [denied-ws (or (get-in normalized-spec [:sandbox :denied-workspace-root])
                       (when (= :none (get-in normalized-spec [:sandbox :workspace-access]))
                         (:workspace-root normalized-spec)))
         exe-str (when (some? exe-path) (str exe-path))]
     (when (and denied-ws exe-str (win-paths-overlap? exe-str denied-ws))
       (throw (ex-info (str "Command executable overlaps denied :workspace-root ("
                            denied-ws ") under :workspace-access :none: " exe-str)
                       {:tool-status "launch_error"
                        :reason :policy-violation
                        :denied-workspace-root denied-ws
                        :command exe-str})))
     (let [validated (validated-exe-path exe-str denied-ws)]
       ;; If an existing primary executable failed validation (e.g. reparse point/symlink or device prefix),
       ;; fail closed rather than launching the unvalidated `initial-app`.
       (when (and (nil? validated) exe-str (not (str/blank? exe-str)))
         (let [^Path p (try (.toPath (io/file exe-str)) (catch Exception _ nil))]
           (when (or (win32-device-prefixed-path? exe-str)
                     (and p (Files/exists p no-links)))
             (throw (ex-info (str "Primary executable failed Windows sandbox image validation: " exe-str)
                             {:tool-status "launch_error"
                              :reason :policy-violation
                              :command exe-str})))))
       (if-let [{:keys [real]} validated]
         (if-let [{:keys [home base-executable original-executable]}
                  (resolve-windows-python-venv real)]
           (do
             (when (and denied-ws (or (win-paths-overlap? home denied-ws)
                                      (win-paths-overlap? base-executable denied-ws)))
               (throw (ex-info (str "Python virtual environment base runtime overlaps denied :workspace-root ("
                                    denied-ws ") under :workspace-access :none: " home)
                               {:tool-status "launch_error"
                                :reason :policy-violation
                                :denied-workspace-root denied-ws
                                :venv-home home})))
             (-> normalized-spec
                 (assoc :win32/application-name base-executable)
                 (update-in [:sandbox :exec-paths] #(conj (set %) home))
                 (update :env (fn [env]
                                (if (some #(= "__PYVENV_LAUNCHER__" (.toUpperCase ^String (str %) Locale/ROOT)) (keys env))
                                  env
                                  (assoc (or env {}) "__PYVENV_LAUNCHER__" original-executable))))))
           ;; Pin non-venv valid primary executable to its verified real path so launch
           ;; cannot reopen a junction-swapped pathname while preserving command-line args.
           (assoc normalized-spec :win32/application-name real))
         normalized-spec)))))

;; ---- Application Resolution & Helper Config Serialization ----

(defn- split-search-path [^String path-val]
  (when (and (string? path-val) (not (str/blank? path-val)))
    (let [sep (if (str/includes? path-val ";") ";" File/pathSeparator)]
      (->> (str/split path-val (re-pattern (Pattern/quote sep)))
           (map #(-> ^String % str/trim (str/replace #"^\"+|\"+$" "") str/trim))
           (remove str/blank?)))))

(defn- bare-command-name? [^String exe]
  (and (string? exe) (not (str/blank? exe))
       (not (str/includes? exe "/")) (not (str/includes? exe "\\")) (not (str/includes? exe ":"))))

(defn- strict-absolute-path?
  "True only for truly absolute POSIX/Windows paths (drive-rooted C:\\... or C:/... or UNC \\\\server\\share).
  Rejects Windows drive-relative spellings like \"C:foo.exe\"."
  [^String p]
  (when (and (string? p) (not (str/blank? p)))
    (or (.isAbsolute (io/file p))
        (boolean (re-matches #"^(?:[A-Za-z]:[\\/]|[\\/]{2}[^\\/]+).*" p)))))

(defn- drive-relative-windows-path? [^String p]
  (boolean (and (string? p) (re-find #"^[A-Za-z]:(?![\\/])" p))))

(defn- find-env-path-entry
  "Return [present? val] for case-insensitive PATH in `env-map`, using the EXACT same
  lexicographic key order as `sorted-dedup-env` so duplicate mixed-case PATH/Path keys
  pick the identical winning value as the serialized child environment."
  [env-map]
  (reduce (fn [acc [k v]]
            (if (and k (= "PATH" (.toUpperCase (name k) Locale/ROOT)))
              [true (when (string? v) v)]
              acc))
          [false nil]
          (sort-by (fn [[k _]] (str k)) (seq (or env-map {})))))

(defn- default-windows-system-path []
  (when (fs/windows-os?)
    (let [sysroot (or (not-empty (System/getenv "SystemRoot"))
                      (not-empty (System/getenv "WINDIR")))]
      (when sysroot
        [(str sysroot "\\System32") sysroot]))))

(defn- resolve-application-name ^String [spec]
  (let [explicit (:win32/application-name spec)
        ^String exe (first (:command spec))
        cwd (some-> (:cwd spec) str)]
    (cond
      (and (string? explicit) (not (str/blank? explicit))) explicit

      (and (string? exe) (drive-relative-windows-path? exe))
      nil

      (and (string? exe) (not (bare-command-name? exe)) (not (batch-script-path? exe)))
      (let [^File exe-file (io/file exe)
            abs? (strict-absolute-path? exe)]
        (cond
          (and abs? (.isFile exe-file))
          (.getAbsolutePath exe-file)

          (and (not abs?) cwd (.isFile (io/file cwd exe)))
          (.getAbsolutePath (io/file cwd exe))

          :else nil))

      (and (string? exe) (bare-command-name? exe) (not (batch-script-path? exe)))
      (let [[path-present? child-path] (find-env-path-entry (:env spec))
            dirs (distinct (if path-present?
                             (split-search-path child-path)
                             (default-windows-system-path)))
            cands (if (re-find #"\.[^.\s]+$" exe) [exe] [(str exe ".exe") (str exe ".com") exe])]
        (some (fn [^String d]
                (when (strict-absolute-path? d)
                  (some (fn [^String cn]
                          (let [^File f (io/file d cn)]
                            (when (and (.isFile f) (not (batch-script-path? cn)))
                              (.getAbsolutePath f))))
                        cands)))
              dirs))
      :else nil)))

(defn- escape-cfg-value ^String [^String s]
  (-> (check-no-nul! "config value" s)
      (str/replace "\\" "\\\\")
      (str/replace "\n" "\\n")
      (str/replace "\r" "\\r")))

(defn- sorted-dedup-env [env-map]
  (let [dedup (reduce (fn [acc [k v]]
                        (let [ks (check-no-nul! "env key" (str k))
                              vs (check-no-nul! "env value" (if (nil? v) "" (str v)))]
                          (when (or (empty? ks) (str/includes? ks "="))
                            (throw (ex-info (str "Invalid Windows environment variable name: " (pr-str ks))
                                            {:key ks :tool-status "launch_error"})))
                          (assoc acc (.toUpperCase ks Locale/ROOT) [ks vs])))
                      {}
                      (sort-by (fn [[k _]] (str k)) (seq (or env-map {}))))]
    (mapv second (sort-by first dedup))))

(defn- check-grants-disjoint! [paths ws-root ws-key msg-prefix]
  (when ws-root
    (doseq [p paths]
      (when (win-paths-overlap? p ws-root)
        (throw (ex-info (str msg-prefix " (" ws-root "): " p)
                        {:tool-status "launch_error"
                         :reason :policy-violation
                         ws-key ws-root
                         :path p}))))))

(defn- assert-final-grants-respect-workspace!
  "Verify no final derived ACL grant violates `:workspace-access` (`:none` or `:read-only`)."
  [normalized-spec {:keys [grant-rx grant-rwx grant-rw grant-r grant-dir-attr]}]
  (let [sandbox (or (:sandbox normalized-spec) {})
        ws-access (get sandbox :workspace-access :read-write)
        denied-ws (or (:denied-workspace-root sandbox)
                      (when (= :none ws-access) (:workspace-root normalized-spec)))
        ro-ws (when (= :read-only ws-access) (:workspace-root normalized-spec))]
    (check-grants-disjoint! (concat grant-rx grant-rwx grant-rw grant-r grant-dir-attr)
                            denied-ws :denied-workspace-root
                            "Derived Windows AppContainer grant overlaps denied :workspace-root under :workspace-access :none")
    (check-grants-disjoint! (concat grant-rwx grant-rw)
                            ro-ws :workspace-root
                            "Derived Windows AppContainer write grant overlaps :workspace-root under :workspace-access :read-only")))

(defn- helper-executable-exec-dirs
  "Resolve optional `:helper-executables` (when `:allow-subprocesses? true`) into validated
  non-broad, non-denied-workspace exec dirs ONLY (never changing primary app image or env).
  Each helper must exist and pass absolute + denied-workspace validation BEFORE reading pyvenv.cfg."
  [normalized-spec]
  (let [sandbox (or (:sandbox normalized-spec) {})
        helpers (when (:allow-subprocesses? sandbox) (take 16 (:helper-executables sandbox)))
        denied-ws (or (:denied-workspace-root sandbox)
                      (when (= :none (get sandbox :workspace-access :read-write))
                        (:workspace-root normalized-spec)))
        safe-dir (fn [d]
                   (when-let [norm (normalize-acl-path d)]
                     (when (and (not (broad-root-dir? norm))
                                (or (nil? denied-ws) (not (win-paths-overlap? norm denied-ws))))
                       norm)))]
    (when (seq helpers)
      (into []
            (mapcat (fn [raw]
                      (when-let [{:keys [real parent]} (validated-exe-path raw denied-ws)]
                        (let [venv (resolve-windows-python-venv real)]
                          (keep safe-dir [parent (:venv-dir venv) (:home venv)])))))
            helpers))))

(defn- build-run-config
  "Build pure launch config map for cordis-win-sandbox.exe --run."
  [normalized-spec ^String profile]
  (let [command (:command normalized-spec)
        _ (when-not (and (sequential? command) (seq command))
            (throw (ex-info "Expected non-empty command vector" {:command command :tool-status "launch_error"})))
        _ (reject-batch-script-launcher! (first command) (:policy normalized-spec))
        cmdline (format-command-line command)
        initial-app (resolve-application-name normalized-spec)
        _ (when initial-app (reject-batch-script-launcher! initial-app (:policy normalized-spec)))
        ;; Probe venv ONLY on the already-resolved absolute child image (never raw command[0] against JVM CWD).
        spec0 (if initial-app
                (maybe-apply-venv-resolution normalized-spec initial-app)
                normalized-spec)
        helper-dirs (helper-executable-exec-dirs spec0)
        spec (if (seq helper-dirs)
               (update-in spec0 [:sandbox :exec-paths] #(into (set %) helper-dirs))
               spec0)
        app (or (:win32/application-name spec) initial-app)
        _ (when app (reject-batch-script-launcher! app (:policy spec)))
        {:keys [rx-map rw-map r-map dir-attr-map workspace-root]} (build-acl-plan-maps spec)
        sandbox (or (:sandbox spec) {})
        network (or (:network sandbox) :none)
        _ (network-tag network)
        limits (or (:limits sandbox) {})
        grant-rx (sort-paths-shallow-first (keep (fn [[k v]] (when-not (contains? rw-map k) v)) rx-map))
        grant-rwx (sort-paths-shallow-first (keep (fn [[k v]] (when (contains? rx-map k) v)) rw-map))
        grant-rw (sort-paths-shallow-first (keep (fn [[k v]] (when-not (contains? rx-map k) v)) rw-map))
        grant-r (sort-paths-shallow-first (vals r-map))
        grant-dir-attr (sort-paths-shallow-first (vals dir-attr-map))
        grants {:grant-rx grant-rx
                :grant-rwx grant-rwx
                :grant-rw grant-rw
                :grant-r grant-r
                :grant-dir-attr grant-dir-attr}]
    (assert-final-grants-respect-workspace! spec grants)
    (merge {:profile profile
            :network network
            :allow-subprocesses? (boolean (:allow-subprocesses? sandbox))
            :max-procs (when (and (integer? (:max-procs limits)) (pos? (long (:max-procs limits)))) (long (:max-procs limits)))
            :max-memory (when (and (integer? (:max-memory limits)) (pos? (long (:max-memory limits)))) (long (:max-memory limits)))
            :cwd (some-> (:cwd spec) str)
            :app app
            :cmdline cmdline
            :work-dir (some-> (:work-dir spec) normalize-acl-path)
            :workspace-root workspace-root
            :env (sorted-dedup-env (:env spec))}
           grants)))

(defn- serialize-run-config ^String [cfg]
  (let [sb (StringBuilder.)
        emit! (fn [^String k ^String v]
                (when (some? v)
                  (.append sb k) (.append sb \=) (.append sb (escape-cfg-value v)) (.append sb \newline)))]
    (emit! "profile" (:profile cfg))
    (emit! "network" (if (= :outbound (:network cfg)) "outbound" "none"))
    (emit! "allow_subprocesses" (if (:allow-subprocesses? cfg) "1" "0"))
    (when-let [mp (:max-procs cfg)] (emit! "max_procs" (str mp)))
    (when-let [mm (:max-memory cfg)] (emit! "max_memory" (str mm)))
    (emit! "cwd" (:cwd cfg))
    (emit! "app" (:app cfg))
    (emit! "cmdline" (:cmdline cfg))
    (emit! "work_dir" (:work-dir cfg))
    (emit! "workspace_root" (:workspace-root cfg))
    (doseq [[k v] (:env cfg)] (emit! "env" (str k "=" v)))
    (doseq [p (:grant-rx cfg)] (emit! "grant_rx" p))
    (doseq [p (:grant-rwx cfg)] (emit! "grant_rwx" p))
    (doseq [p (:grant-rw cfg)] (emit! "grant_rw" p))
    (doseq [p (:grant-r cfg)] (emit! "grant_r" p))
    (doseq [p (:grant-dir-attr cfg)] (emit! "grant_dir_attr" p))
    (.toString sb)))

;; ---- Helper Subprocess Execution & Lifecycle ----

(defn- minimal-helper-env []
  (reduce-kv (fn [acc ^String k ^String v]
               (if (contains? helper-env-allowlist (.toUpperCase k Locale/ROOT))
                 (assoc acc k v)
                 acc))
             {}
             (System/getenv)))

(defn- run-helper-sync! [^File exe args ^long timeout-ms]
  (let [^File null-file (io/file (if (fs/windows-os?) "NUL" "/dev/null"))
        pb (ProcessBuilder. ^java.util.List (into [(.getPath exe)] args))
        ^java.util.Map env-map (.environment pb)]
    (.clear env-map)
    (.putAll env-map ^java.util.Map (minimal-helper-env))
    (.redirectInput pb (ProcessBuilder$Redirect/from null-file))
    (.redirectOutput pb ProcessBuilder$Redirect/DISCARD)
    (.redirectError pb ProcessBuilder$Redirect/DISCARD)
    (let [^Process proc (.start pb)]
      (try
        (if (.waitFor proc timeout-ms TimeUnit/MILLISECONDS)
          (.exitValue proc)
          (do (.destroyForcibly proc) -1))
        (catch InterruptedException _
          (.interrupt (Thread/currentThread))
          (.destroyForcibly proc)
          -1)))))

(defn- maybe-sweep-stale-once! [^File exe ^String user-id]
  (let [[old _] (swap-vals! profile-state assoc :swept? true)]
    (when-not (:swept? old)
      (doseq [net [:none :outbound]]
        (try (run-helper-sync! exe ["--sweep-stale" (profile-prefix user-id net)] 5000)
             (catch Throwable _ nil))))))

(defn- assert-non-surrogate-path!
  "On Windows, verify `path` is not a name-surrogate reparse point (symlink, NTFS
  junction, LX symlink, or APPEXECLINK) while allowing OneDrive Cloud / WOF.
  Fast-paths regular non-reparse files/dirs via NIO BasicFileAttributes with zero
  subprocess spawn; delegates reparse-point tag inspection to cordis-win-sandbox.exe."
  [path]
  (when (fs/windows-os?)
    (let [path-str (str path)
          ^File exe (or (helper-exe)
                        (throw (ex-info (str "Windows sandbox helper unavailable for reparse check: " path-str)
                                        {:tool-status "launch_error"
                                         :reason :reparse-check-unavailable
                                         :path path-str})))
          ^Path nio-path (try (.toPath (io/file path-str)) (catch Exception _ nil))
          fast-status (if nio-path
                        (try
                          (let [^BasicFileAttributes attrs (Files/readAttributes nio-path BasicFileAttributes no-links)]
                            (if (or (.isSymbolicLink attrs) (.isOther attrs)) :reparse :clean))
                          (catch NoSuchFileException _ :missing)
                          (catch Exception _ :check-helper))
                        :check-helper)]
      (when (or (= :reparse fast-status) (= :check-helper fast-status))
        (let [rc (try (run-helper-sync! exe ["--check-reparse" path-str] 5000)
                      (catch Throwable t
                        (throw (ex-info (str "Windows reparse-point check failed for " path-str)
                                        {:tool-status "launch_error" :reason :reparse-check-failed :path path-str}
                                        t))))]
          (cond
            (zero? rc) nil
            (= rc 3) (throw (ex-info (str "Path must not be a symbolic link or NTFS junction/reparse point: " path-str)
                                     {:tool-status "launch_error" :reason :reparse-point :path path-str}))
            :else (throw (ex-info (str "Windows reparse-point check failed for " path-str " (exit " rc ")")
                                  {:tool-status "launch_error" :reason :reparse-check-failed :path path-str :exit-code rc}))))))))

(defn- delete-profile-quietly! [^File exe ^String pname]
  (when (and exe pname)
    (try (run-helper-sync! exe ["--delete-profile" pname] 5000)
         (catch Throwable _ nil))))

(defn- prepare-spawn
  "Prepare a ProcessBuilder spec invoking cordis-win-sandbox.exe --run <cfg-file> --delete-config."
  ([normalized-spec]
   (prepare-spawn normalized-spec nil))
  ([normalized-spec {:keys [exe state skip-sweep?]}]
   (let [^File exe (or exe
                       (helper-exe)
                       (throw (ex-info "Windows AppContainer sandbox helper (cordis-win-sandbox.exe) is unavailable"
                                       {:tool-status "launch_error" :platform :windows})))
         st (or state profile-state)
         user-id (current-user-id)
         network (get-in normalized-spec [:sandbox :network] :none)
         workspace-access (get-in normalized-spec [:sandbox :workspace-access] :read-write)
         _ (when-not skip-sweep? (maybe-sweep-stale-once! exe user-id))
         checkout (checkout-profile! st user-id network workspace-access)
         profile (:profile checkout)
         release-or-delete! (fn []
                              (when (= :retired-on-close (release-profile! st network workspace-access checkout))
                                (delete-profile-quietly! exe profile)))
         retire-and-delete! (fn []
                              (retire-profile! st checkout)
                              (delete-profile-quietly! exe profile))]
     (try
       (let [cfg (build-run-config normalized-spec profile)
             _ (when (and (fs/windows-os?) (not= :disabled (:policy normalized-spec)) (nil? (:app cfg)))
                 (throw (ex-info (str "Executable could not be resolved for Windows sandboxed launch: "
                                      (first (:command normalized-spec)))
                                 {:tool-status "launch_error"
                                  :reason :executable-not-found
                                  :command (first (:command normalized-spec))})))
             ^Path cfg-path (Files/createTempFile "cordis-win-sb-" ".cfg" (make-array java.nio.file.attribute.FileAttribute 0))
             settled? (atom false)]
         (try
           (Files/writeString cfg-path (serialize-run-config cfg) StandardCharsets/UTF_8
                              (make-array java.nio.file.OpenOption 0))
           (catch Throwable t
             (try (Files/deleteIfExists cfg-path) (catch Throwable _ nil))
             (throw t)))
         (let [cfg-str (.toString cfg-path)]
           (assoc normalized-spec
                  :command [(.getPath exe) "--run" cfg-str "--delete-config"]
                  :cwd (some-> (:work-dir normalized-spec) str)
                  :env (minimal-helper-env)
                  :on-launch-abort (fn []
                                     (when (compare-and-set! settled? false true)
                                       (try (Files/deleteIfExists cfg-path) (catch Throwable _ nil))
                                       (release-or-delete!)))
                  :on-close (fn [was-alive?]
                              (when (compare-and-set! settled? false true)
                                (let [revoke-ok?
                                      (try
                                        (cond
                                          (Files/exists cfg-path no-links)
                                          (let [rc (run-helper-sync! exe ["--revoke-grants" cfg-str "--delete-config"] 5000)]
                                            (and (zero? rc)
                                                 (not (Files/exists cfg-path no-links))))
                                          was-alive? false
                                          :else true)
                                        (catch Throwable _ false))]
                                  (try (Files/deleteIfExists cfg-path) (catch Throwable _ nil))
                                  (if revoke-ok?
                                    (release-or-delete!)
                                    (retire-and-delete!))))))))
       (catch Throwable t
         (release-or-delete!)
         (throw t))))))

(defn- close!
  "Stop admitting new checkouts and delete all currently free per-JVM AppContainer
  profiles via native DeleteAppContainerProfile. Profiles still checked out to live
  processes are deleted when their process cleanup completes."
  []
  (let [[old _]
        (swap-vals!
          profile-state
          (fn [st]
            (let [iu (or (:in-use st) {})]
              {:free {}
               :in-use iu
               :all (into #{} (filter #(contains? iu %)) (:all st))
               :closed? true
               :swept? (:swept? st)})))
        iu-old (or (:in-use old) {})
        free-to-delete (remove #(contains? iu-old %) (:all old))]
    (when-let [^File exe (when (fs/windows-os?) (helper-exe))]
      (doseq [^String pname free-to-delete]
        (delete-profile-quietly! exe pname))))
  nil)

{:available?                  available?
 :prepare-spawn               prepare-spawn
 :assert-non-surrogate-path!  assert-non-surrogate-path!
 :close!                      close!
 :build-acl-plan              build-acl-plan
 :build-run-config            build-run-config
 :serialize-run-config        serialize-run-config
 :resolve-windows-python-venv resolve-windows-python-venv
 :format-command-line         format-command-line
 :profile-name                profile-name
 :profile-prefix              profile-prefix
 :checkout-profile!           checkout-profile!
 :release-profile!            release-profile!
 :retire-profile!             retire-profile!
 :run-helper-sync!            run-helper-sync!
 :minimal-helper-env          minimal-helper-env
 :broad-root-dir?             broad-root-dir?}
