(ns desktop-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.process :as process]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [harness-test :as h]
            [tool-test :as tools])
  (:import [com.sun.net.httpserver HttpExchange]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.security MessageDigest]))

(defn- await-pane! [dir marker]
  (loop [attempt 0]
    (when-not (.exists (io/file dir marker))
      (when (= 250 attempt) (throw (ex-info (str "The pane did not signal " marker) {})))
      (Thread/sleep 40)
      (recur (inc attempt)))))

(defn- field-note! [^HttpExchange exchange dir]
  (.set (.getResponseHeaders exchange) "Content-Type" "text/event-stream")
  (.sendResponseHeaders exchange 200 0)
  (let [out (.getResponseBody exchange)
        send! (fn [s] (.write out (.getBytes ^String s StandardCharsets/UTF_8)) (.flush out))]
    (send! (h/sse-chunk {:content "## Field note\n\nIt records a specific observation"} nil))
    (await-pane! dir "delta-seen")
    (send! (str (h/sse-chunk {:content (str " clearly and in context.\n\n"
                                            "- Include the **what, where, and when**.\n"
                                            "- Use concrete language.\n\n"
                                            "![A field sketch](https://example.invalid/sketch.png)\n\n"
                                            "[Agency handbook](https://example.org/handbook) · "
                                            "[Contact](mailto:someone@example.org) · [Local](./index.html)")
                               :annotations [{:type "url_citation" :url_citation {:title "Field guide" :url "https://example.org/guide"}}
                                             {:type "url_citation" :url_citation {:title "Duplicate" :url "https://example.org/guide"}}
                                             {:type "url_citation" :url_citation {:title "Local" :url "file:///forbidden"}}]} "stop")
                "data: [DONE]\n\n"))))

(defn- prepare-tools! [^HttpExchange exchange dir]
  (.set (.getResponseHeaders exchange) "Content-Type" "text/event-stream")
  (.sendResponseHeaders exchange 200 0)
  (let [out (.getResponseBody exchange)
        first-fragment {:index 0 :id "a" :type "function" :function {:name "look" :arguments "{\"argv\":"}}]
    (.write out (.getBytes (h/sse-chunk {:tool_calls [first-fragment]} nil) StandardCharsets/UTF_8))
    (.flush out)
    (await-pane! dir "tool-preparing-seen")
    (let [rest [{:index 0 :function {:name "up" :arguments "[]}"}}
                (assoc (tools/tool-call "b" "pause" []) :index 1)]]
      (.write out (.getBytes (h/sse-chunk {:tool_calls rest} "tool_calls") StandardCharsets/UTF_8)))))

(defn- exercise-pane [dir app probe presentation]
  (let [shots (or (System/getenv "CORDIS_TEST_SCREENSHOTS") (str dir))
        requests (atom [])
        root (io/file dir "tools")]
    (tools/install-tool! root "lookup" "echo tool-output-for-model")
    (tools/install-tool! root "pause" "touch \"$CORDIS_WORKSPACE/started\"; exec sleep 90")
    (let [intro "Desktop attachment fixture\n"
          pad (apply str (repeat (- 28000 (count intro)) \space))]
      (spit (io/file dir "Field notes.txt") (str intro pad "End of the notes")))
    (io/copy (io/file h/plugins "../../../2608.25512v1.pdf")
             (io/file dir "second attachment with a deliberately long name.pdf"))
    (doseq [name ["sample.png" "sample.docx"]]
      (io/copy (io/file (io/resource (str "fixtures/documents/" name))) (io/file dir name)))
    (io/copy (io/file dir "sample.png") (io/file dir "case-evidence.png"))
    (spit (io/file dir "pane-theme.clj") "{:target :desktop/presentation :transform identity}")
    (spit (io/file dir "cordis-web-ext.clj")
          (str "(require '[cordis :as cordis])\n"
               "(let [lookup (cordis/current-lookup)]\n"
               "  (if (contains? (try (lookup :web/extensions) (catch Exception _ {})) :cordis-cases)\n"
               "    {:provides {}}\n"
               "    {:target :web/extensions\n"
               "     :extends {:web/extensions\n"
               "               {:assoc-unique [:cordis-cases {:id \"rodeo-cases\"\n"
               "                                             :root " (pr-str (.getCanonicalPath (io/file h/plugins "llm"))) "\n"
               "                                             :scripts [\"case-workspace.js\"]\n"
               "                                             :styles [\"case-workspace.css\"]}]}}}))"))
    (spit (io/file dir "pdf-fixture.clj")
          (pr-str '{:target :chat/tools
                    :transform (fn [tools]
                                 (fn [context]
                                   (-> (tools context)
                                       (assoc-in ["read_pdf_as_text" :invoke!]
                                                 (fn [_ _] {:status "succeeded" :stdout "Page 2 of 92\n\nContents\n"}))
                                       (assoc-in ["read_docx" :invoke!]
                                                 (fn [_ _] {:status "succeeded" :stdout "Word fixture table cell"})))))}))
    (h/with-server
      (fn [x]
        (let [{:keys [method body]} (h/request-data x)]
          (if (= method "GET")
            (h/respond-json! x 200 {:data [{:id "local-model"}]})
            (case (count (swap! requests conj body))
              1 (field-note! x dir)
              2 (h/respond! x 200 "text/event-stream" (h/sse-chunk {:content "Interrupted fragment"} nil))
              3 (h/respond-json! x 200 (h/chat-json "<em>Recovered</em>"))
              4 (prepare-tools! x dir)
              5 (h/respond-json! x 200 (h/chat-json "Resumed after Stop."))
              (let [user-msg (some #(when (= "user" (:role %)) (:content %)) (:messages body))
                    manifest (-> user-msg (str/split #"\n\nAttached documents \(UUID and name\)\n" 2) second)
                    attachments (into {} (map (juxt :name :uuid)) (json/read-str manifest :key-fn keyword))
                    note (attachments "Field notes.txt")
                    pdf (attachments "second attachment with a deliberately long name.pdf")]
                (if (= 6 (count @requests))
                  (h/respond-json! x 200 (tools/call-response [(tools/tool-call "missing" "unavailable_reader" [])
                                                                 (tools/tool-call "pdf" "read_pdf_as_text" [pdf "2"])
                                                                 (tools/tool-call "notes" "read_text_file" [note "28000"])
                                                                 (tools/tool-call "form" "legal-process" ["copy" "preservation-letter" "comcast"])]))
                  (do
                    (await-pane! dir "tool-file-deferred")
                    (h/respond-json! x 200 (h/chat-json (str "- The index starts here. **[[pdf:" pdf ":2|Contents]]**\n"
                                                            "- The notes end here. [[text:" note "|End of the notes]]"))))))))))
      (fn [base]
        (io/make-parents (h/config-file dir))
        (spit (h/config-file dir) (pr-str {:llm/base-url base :tools/executable-dir (str root)
                                           :llm/endpoints {base {:image-models []}}}))
        (let [runtime (io/file dir "runtimes")
              _ (when (= :custom presentation)
                  (let [node (io/file runtime "node-24/bin/node")]
                    (io/make-parents node)
                    (java.nio.file.Files/createSymbolicLink (.toPath node)
                      (.toPath (io/file (str/trim (process/exec "node" "-p" "process.execPath"))))
                      (make-array java.nio.file.attribute.FileAttribute 0))))
              env {"XDG_CONFIG_HOME" (str (io/file dir "config")) "XDG_DATA_HOME" (str (io/file dir "data"))
                   "CORDIS_WORKSPACE" (str (h/workspace-dir dir))
                   "CORDIS_RUNTIME_HOME" (str runtime) "CORDIS_PLUGIN_PATH" (str dir)}
              args [probe (str (io/file app "Contents/Resources")) (str dir) shots]
              opts {:env env :dir dir :err :stdout}
              proc (if (= :custom presentation)
                     (apply process/start opts (conj args h/launcher))
                     (apply process/start (assoc-in opts [:env "PATH"] "/usr/bin:/bin:/usr/sbin:/sbin") args))]
          (try
            (let [output (future (slurp (process/stdout proc)))
                  code (deref (process/exit-ref proc) 60000 :timeout)]
              (when (= code :timeout) (.destroyForcibly proc))
              (is (= 0 code) @output)
              (is (str/includes? @output "WebKit chat checks passed") @output))
            (finally (when (.isAlive proc) (.destroyForcibly proc)))))
        (let [[first-turn interrupted retried _ continued] @requests]
          (is (= (if (= :custom presentation) 7 5) (count @requests)))
          (let [text (some #(when (= "user" (:role %)) (:content %)) (:messages first-turn))
                prompt "What makes a good field note?\n\n```text\nWater levels were lower than last week.\n```\n[Notes](https://example.org/user)"]
            (if (= :custom presentation)
              (do (is (str/starts-with? text (str prompt "\n\nAttached documents")))
                  (is (re-find #"(?s)Field notes\.txt.*second attachment" text))
                  (is (java.util.Arrays/equals
                        (java.nio.file.Files/readAllBytes (.toPath (io/file dir "exported.docx")))
                        (java.nio.file.Files/readAllBytes
                          (.toPath (io/file h/plugins "llm/test/fixtures/documents/sample.docx"))))))
              (is (= prompt text))))
          (is (= ["user" "assistant" "user"] (into [] (comp (map :role) (remove #{"system"})) (:messages interrupted))))
          (is (= "interrupt me" (:content (last (:messages interrupted)))))
          (is (= retried interrupted))
          (is (= ["a" "b"] (mapv :tool_call_id (take-last 2 (:messages continued))))))
        (let [{:keys [status output]} (h/run-cordis dir h/ids [] "/open 4\n/quit\n" (constantly nil))]
          (is (= 0 status) output)
          (is (str/includes? output "Model local-model"))
          (is (str/includes? output "Field guide · https://example.org/guide"))
          (is (str/includes? output "2 assistant> <em>Recovered</em>")))))))

(defn- macos? []
  (= "Mac OS X" (System/getProperty "os.name")))

(deftest packaged-webkit-conversation
  ;; macOS AppKit / WKWebView / Swift PaneProbe integration test.
  (when (macos?)
    (h/with-temp-dir
      (fn [dir]
        (let [native (io/file h/plugins "llm/native")
              built (str/trim (process/exec (str (io/file native "script/build_and_run.sh")) "--build"))
              app (.getCanonicalFile (io/file dir "Local Apps/Cordis.app"))
              probe (str (io/file dir "PaneProbe"))]
          (io/make-parents app)
          (process/exec "/usr/bin/ditto" built (str app))
          (process/exec "xcrun" "swiftc" "-swift-version" "5" "-parse-as-library"
                        (str (io/file native "Sources/Channel.swift")) (str (io/file native "Sources/ChatPane.swift"))
                                                (str (io/file h/plugins "llm/test/PaneProbe.swift")) "-o" probe)
          (doseq [presentation [:cordis]]
            (testing (name presentation)
              (h/with-temp-dir #(exercise-pane % app probe presentation)))))))))

(deftest standalone-build-cache-tracks-the-runtime
  ;; macOS build_and_run.sh / rsync / zip / unzip build-cache verification.
  (when (macos?)
    (h/with-temp-dir
      (fn [dir]
        (let [root (.getCanonicalFile (io/file h/plugins "../../.."))
              checkout (io/file dir "checkout")
              builder (io/file checkout "impl/application/plugins/llm/native/script/build_and_run.sh")
              clojure (io/file dir "clojure")
              jar (io/file dir "provider.jar")
              jdk (System/getProperty "java.home")
              build! (fn [home]
                       (io/file (str/trim (process/exec {:env {"PATH" (str dir ":" (System/getenv "PATH"))
                                                              "BUILD_JDK" home "BUILD_JAR" (str jar)}}
                                                       (str builder) "--build"))))]
          (.mkdir checkout)
          (let [app-src (.getParentFile (io/file (io/resource "cordis.clj")))
                core-src (.getParentFile (.getParentFile (io/file (io/resource "cordis/core.clj"))))]
            (process/exec {:dir root} "/usr/bin/rsync" "-aR" "--exclude=.build" "--exclude=.cpcache" "--exclude=test"
                          "LICENSE" "impl/application/plugins/llm" (str checkout))
            (.mkdirs (io/file checkout "impl/core"))
            (.mkdirs (io/file checkout "impl/application"))
            (process/exec "/usr/bin/rsync" "-a" (str core-src) (str (io/file checkout "impl/core/")))
            (process/exec "/usr/bin/rsync" "-a" (str app-src) (str (io/file checkout "impl/application/")))
            (io/copy (io/file h/base-plugins "startup.clj") (io/file checkout "impl/application/plugins/startup.clj"))
            (io/copy (io/file h/base-plugins "settings.clj") (io/file checkout "impl/application/plugins/settings.clj")))
          (spit clojure "#!/bin/sh\nprintf '%s\\n' \"$BUILD_JDK\" \"$BUILD_JAR\"\n")
          (.setExecutable clojure true)
          (spit (io/file dir "first") "first version")
          (process/exec {:dir dir} "zip" "-q" (str jar) "first")
          (let [first-app (build! jdk)
                other-home (str jdk "/.")
                second-app (build! other-home)]
            (is (not= first-app second-app))
            (is (= other-home (str/trim (slurp (io/file second-app "Contents/Resources/build-jdk")))))
            (spit (io/file dir "second") "second version")
            (process/exec {:dir dir} "zip" "-q" (str jar) "second")
            (let [third-app (build! other-home)]
              (is (not= second-app third-app))
              (is (= "second version"
                     (process/exec "unzip" "-p" (str (io/file third-app "Contents/Resources/plugins/llm/lib/provider.jar"))
                                   "second"))))))))))

(deftest release-rejects-corrupt-download-before-caching
  ;; macOS rodeo/macos/package.sh curl/bash download verification.
  (when (macos?)
    (h/with-temp-dir
      (fn [dir]
        (let [script (io/file dir "impl/application/plugins/rodeo/macos/package.sh")
              commands (io/file dir "bin")
              curl (io/file commands "curl")
              uname (io/file commands "uname")]
          (io/make-parents script)
          (io/copy (io/file h/plugins "rodeo/macos/package.sh") script)
          (io/make-parents curl)
          (spit uname "#!/bin/sh\necho arm64\n")
          (spit curl "#!/bin/sh\nfor last do :; done\nprintf 'incomplete archive' > \"$last\"\n")
          (doseq [file [curl uname]] (.setExecutable file true))
          (let [proc (process/start {:dir dir :err :stdout
                                     :env {"PATH" (str commands ":/usr/bin:/bin")}}
                                    "/bin/bash" (str script) "0.0.1" "--test-app")
                output (slurp (process/stdout proc))]
            (is (not (zero? @(process/exit-ref proc))))
            (is (not (str/includes? output "Bundling Rodeo")) output)
            (is (empty? (.list (io/file dir "dist/.rodeo-build/downloads"))))))))))

(defn- sha256-hex [^java.io.File file]
  (let [digest (MessageDigest/getInstance "SHA-256")
        bytes (Files/readAllBytes (.toPath file))]
    (.update digest bytes)
    (apply str (map #(format "%02x" (bit-and 0xff %)) (.digest digest)))))

