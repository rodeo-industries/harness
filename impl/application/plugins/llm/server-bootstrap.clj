(require '[clojure.java.io :as io]
         '[clojure.string :as str])

(def ^:private llm-dir (.getParentFile (.getCanonicalFile (io/file *file*))))
(def ^:private server-plugins
  ["settings" "secrets" "llm/libraries" "llm/common" "llm/provider" "llm/provider/openai"
   "llm/sqlite" "llm/sandbox" "llm/tools" "llm/tool-outputs" "llm/core-utilities" "llm/events" "llm/threads" "llm/compaction" "llm/runs" "llm/attachments"
   "llm/server" "llm/subagents" "integrations/core" "integrations/google" "integrations/ms365" "llm/gui"])

(defn- parse-manifest-file [file]
  (into []
        (comp (map str/trim)
              (remove #(or (str/blank? %) (str/starts-with? % "#"))))
        (str/split-lines (slurp file :encoding "UTF-8"))))

(defn- parse-bootstrap-args [args]
  (loop [xs (seq args)
         manifest nil
         forwarded []]
    (if-not xs
      {:manifest manifest :forwarded forwarded}
      (let [[arg & more] xs]
        (case arg
          "--manifest" (do
                         (when (or (empty? more) (str/blank? (first more)))
                           (throw (ex-info "Expected a manifest file path after --manifest" {})))
                         (recur (next more) (first more) forwarded))
          (recur more manifest (conj forwarded arg)))))))

(defn- resolve-plugins [{:keys [manifest]}]
  (if manifest
    (let [f (io/file manifest)]
      (when-not (.isFile f)
        (throw (ex-info (str "Startup manifest not found: " manifest) {:manifest manifest})))
      (parse-manifest-file f))
    server-plugins))

(defn- qualify-plugin-id [id]
  (if (str/starts-with? id "cordis/plugins/")
    id
    (str "cordis/plugins/" id)))

{:target :app/run
 :transform
 (fn [_]
   (fn [{:keys [args register-plugin! entrypoint-value] :as context}]
     (let [{:keys [forwarded] :as opts} (parse-bootstrap-args args)
           plugins (resolve-plugins opts)
           ids (vec (distinct (map qualify-plugin-id (concat plugins ["llm/http-server" "llm/server-owner"]))))]
       (register-plugin! "cordis/plugins/startup")
       ((entrypoint-value :app/run) (assoc context :args (into (conj ids "--") forwarded))))))}
