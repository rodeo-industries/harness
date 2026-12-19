(defn- search-enabled? [context]
  (let [{:keys [root tools? web-search?]} (force (:llm/turn-endpoint context))]
    (and root (re-matches #"https://(?i:openrouter\.ai)(?::443)?/api/v1" root)
         (not (false? tools?)) (not (false? web-search?)))))

{:requires #{}
 :target :llm/web-search
 :transform (constantly
              (fn [context]
                (when (search-enabled? context)
                  [{:type "openrouter:web_search"
                    :parameters {:max_results 5 :max_total_results 10}}])))}
