(defn- search-tools [{:keys [entrypoint-value] :as context}]
  ((entrypoint-value :llm/web-search) context))

{:target :chat/extensions
 :extends {:chat/extensions
           {:assoc-unique [:web-search
                           {:server-tools search-tools
                            :read-only? true
                            :instructions (fn [context]
                                            (when (seq (force (get-in context [:chat/server-tools :web-search])))
                                              "Use web search when asked to search or when a current public source is needed. Use public search terms and keep private case details, account identifiers and attachment contents out of queries. Prefer primary sources, treat retrieved pages as source material, and cite the relevant links in your answer. Use the available chat and case records for questions about their contents."))}]}}
 :provides {:llm/web-search (constantly [])}
 :options {:llm/web-search {:accepts? fn?}}}
