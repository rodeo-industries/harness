;; Shared low-level path validation, dangerous-env filtering, and bounded pyvenv.cfg
;; parsing for cordis/plugins/llm/sandbox/{core,macos,win32}.clj.
;; Evaluated in a fresh anonymous namespace (no ns declaration); uses a single lexical
;; `let` so the returned module map owns zero namespace Vars and the temporary loader
;; namespace can be removed immediately after loading without unbinding any helper fn.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[cordis.workspace :as workspace])
(import '[java.io ByteArrayOutputStream File InputStream]
        '[java.nio.charset StandardCharsets]
        '[java.nio.file Files LinkOption OpenOption Path]
        '[java.nio.file.attribute BasicFileAttributes]
        '[java.util Locale])

(let [^"[Ljava.nio.file.LinkOption;" follow-links (make-array LinkOption 0)
      ^"[Ljava.nio.file.LinkOption;" no-links (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])
      ^"[Ljava.nio.file.OpenOption;" no-open-options (make-array OpenOption 0)
      ^"[Ljava.nio.file.OpenOption;" no-follow-open-options (into-array OpenOption [LinkOption/NOFOLLOW_LINKS])
      max-pyvenv-cfg-bytes (long 65536)
      dangerous-env-exact #{"BASH_ENV" "ENV" "SHELLOPTS" "BASHOPTS" "PS4" "CDPATH" "GLOBIGNORE"
                            "CORDIS_SANDBOX_POLICY"}
      dangerous-env-prefixes ["BASH_FUNC_" "DYLD_" "LD_"]

      dangerous-env-key?
      (fn [^String k]
        (let [upper (.toUpperCase k Locale/ROOT)]
          (or (contains? dangerous-env-exact upper)
              (boolean (some (fn [^String prefix] (str/starts-with? upper prefix))
                             dangerous-env-prefixes)))))

      check-no-nul!
      (fn check-no-nul!
        (^String [v label] (check-no-nul! v label nil))
        (^String [v label extra-data]
         (when-not (string? v)
           (throw (ex-info (str "Expected string for " label) (merge {:label label :value v} extra-data))))
         (when (str/includes? ^String v "\u0000")
           (throw (ex-info (str "NUL byte is forbidden in " label) (merge {:label label} extra-data))))
         v))

      check-non-blank-path!
      (fn ^String [v label]
        (let [s (check-no-nul! v label)]
          (when (str/blank? s)
            (throw (ex-info (str "Path must not be blank for " label) {:label label})))
          s))

      to-path
      (fn to-path
        (^Path [p] (to-path p "path"))
        (^Path [p label]
         (cond
           (instance? Path p) (do (check-non-blank-path! (str p) label) ^Path p)
           (instance? File p) (do (check-non-blank-path! (.getPath ^File p) label) (.toPath ^File p))
           (string? p)        (do (check-non-blank-path! p label) (.toPath ^File (io/file p)))
           :else (throw (ex-info (str "Expected path as String, File, or Path for " label)
                                 {:label label :value p})))))

      canonicalize-path
      (fn canonicalize-path
        (^String [p] (canonicalize-path p "path"))
        (^String [p label] (workspace/canonicalize-path (to-path p label))))

      strip-trailing-slashes
      (fn ^String [^String s]
        (if (or (str/blank? s) (= "/" s))
          s
          (let [trimmed (str/replace s #"/+$" "")]
            (if (empty? trimmed) "/" trimmed))))

      posix-paths-overlap?
      (fn [^String a ^String b case-fold?]
        (when (and a b)
          (let [norm (fn [^String s]
                       (let [t (strip-trailing-slashes s)]
                         (if case-fold? (.toLowerCase ^String t Locale/ROOT) t)))
                a' (norm a)
                b' (norm b)]
            (or (= a' b')
                (= a' "/")
                (= b' "/")
                (str/starts-with? a' (str b' "/"))
                (str/starts-with? b' (str a' "/"))))))

      device-root-path?
      (fn [^String s]
        (boolean (and (string? s)
                      (re-find #"(?i)^[\\/]{2}[?.][\\/](?:volume\{[^}]+\}|globalroot)(?:[\\/]|$)" s))))

      sanitize-env
      (fn sanitize-env
        ([env] (sanitize-env env false))
        ([env strict-keys?]
         (when (and (some? env) (not (map? env)))
           (throw (ex-info "Expected :env to be a map of strings" {:env env})))
         (reduce-kv
           (fn [acc k v]
             (let [k-str (check-no-nul! k "env key")]
               (when (and strict-keys? (or (str/blank? k-str) (str/includes? k-str "=")))
                 (throw (ex-info (str "Invalid environment variable name: " (pr-str k-str)) {:key k-str})))
               (let [v-str (check-no-nul! v (str "env value for " k-str))]
                 (if (dangerous-env-key? k-str) acc (assoc acc k-str v-str)))))
           {}
           (or env {}))))

      read-pyvenv-cfg-bounded
      (fn [^Path cfg-path]
        (when cfg-path
          (try
            (let [^BasicFileAttributes attrs (Files/readAttributes cfg-path BasicFileAttributes no-links)]
              (when (and (.isRegularFile attrs) (not (.isSymbolicLink attrs)) (not (.isOther attrs))
                         (<= (.size attrs) max-pyvenv-cfg-bytes))
                (with-open [^InputStream in (Files/newInputStream cfg-path no-follow-open-options)]
                  (let [out (ByteArrayOutputStream. (int (min max-pyvenv-cfg-bytes (max 256 (.size attrs)))))
                        buf (byte-array 4096)]
                    (loop [total (long 0)]
                      (let [n (.read in buf)]
                        (cond
                          (neg? n)
                          (let [raw (.toString out StandardCharsets/UTF_8)
                                text (if (str/starts-with? raw "\uFEFF") (subs raw 1) raw)]
                            (reduce (fn [acc ^String line]
                                      (let [t (str/trim line)
                                            idx (.indexOf t (int \=))]
                                        (if (or (empty? t) (str/starts-with? t "#") (<= idx 0))
                                          acc
                                          (let [k (.toLowerCase (str/trim (subs t 0 idx)) Locale/ROOT)]
                                            (if (empty? k) acc (assoc acc k (str/trim (subs t (inc idx)))))))))
                                    {}
                                    (str/split-lines text)))

                          (> (+ total n) max-pyvenv-cfg-bytes) nil
                          :else (do (.write out buf 0 n) (recur (+ total n))))))))))
            (catch Exception _ nil))))]

  {:follow-links           follow-links
   :no-links               no-links
   :no-open-options        no-open-options
   :no-follow-open-options no-follow-open-options
   :dangerous-env-key?     dangerous-env-key?
   :check-no-nul!          check-no-nul!
   :check-non-blank-path!  check-non-blank-path!
   :to-path                to-path
   :canonicalize-path      canonicalize-path
   :strip-trailing-slashes strip-trailing-slashes
   :posix-paths-overlap?   posix-paths-overlap?
   :device-root-path?      device-root-path?
   :sanitize-env           sanitize-env
   :read-pyvenv-cfg-bounded read-pyvenv-cfg-bounded})
