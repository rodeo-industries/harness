;; Shared JSON codec and SQLite JDBC connector (loaded directly from the classpath).
(require '[clojure.data.json :as json])
(import '[java.sql Connection Driver]
        '[java.util Properties]
        '[org.sqlite JDBC])

(def ^:private max-json-depth 128)

(defn- check-json-depth!
  "Linear pre-parse nesting depth guard preventing StackOverflowError on deeply nested JSON."
  [text]
  (when (string? text)
    (let [^String s text
          n (.length s)]
      (loop [i (int 0) depth (int 0) in-str? false escaped? false]
        (when (< i n)
          (let [c (.charAt s i)]
            (if in-str?
              (cond
                escaped? (recur (unchecked-inc-int i) depth true false)
                (= c \\) (recur (unchecked-inc-int i) depth true true)
                (= c \") (recur (unchecked-inc-int i) depth false false)
                :else (recur (unchecked-inc-int i) depth true false))
              (cond
                (= c \") (recur (unchecked-inc-int i) depth true false)
                (or (= c \{) (= c \[))
                (let [next-depth (unchecked-inc-int depth)]
                  (when (> next-depth max-json-depth)
                    (throw (ex-info (str "JSON nesting depth exceeds maximum of " max-json-depth)
                                    {:reason :bad-request :max-depth max-json-depth})))
                  (recur (unchecked-inc-int i) next-depth false false))
                (or (= c \}) (= c \]))
                (recur (unchecked-inc-int i) (if (pos? depth) (unchecked-dec-int depth) (int 0)) false false)
                :else (recur (unchecked-inc-int i) depth false false))))))))
  text)

(defn- read-json [text]
  (json/read-str text :key-fn keyword))

(defn- read-json-untrusted [text]
  (check-json-depth! text)
  (json/read-str text :key-fn keyword))

(defn- read-json-raw [text & opts]
  (apply json/read-str text opts))

(defn- write-json [value]
  (json/write-str value))

(def ^:private ^Driver sqlite-driver (JDBC.))

(defn- jdbc-connect ^Connection [url timeout-ms]
  (.connect sqlite-driver url
            (doto (Properties.)
              (.setProperty "foreign_keys" "true")
              (.setProperty "busy_timeout" (str timeout-ms)))))

{:provides {:json/read read-json
            :json/read-untrusted read-json-untrusted
            :json/read-raw read-json-raw
            :json/write write-json
            :json/check-depth! check-json-depth!
            :llm/jdbc-connect jdbc-connect}
 :options {:json/read {:accepts? ifn?}
           :json/read-untrusted {:accepts? ifn?}
           :json/read-raw {:accepts? ifn?}
           :json/write {:accepts? ifn?}
           :json/check-depth! {:accepts? ifn?}
           :llm/jdbc-connect {:accepts? ifn?}}}
