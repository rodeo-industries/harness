(ns windows-compat-test
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cordis :as cordis]
            [cordis.fs :as fs]
            [cordis.plugin-files :as plugin-files]
            [cordis.windows-acl :as win-acl]
            [cordis.workspace :as workspace]
            [harness-test :as h])
  (:import [java.io ByteArrayInputStream File]
           [java.lang.foreign Arena MemoryLayout MemoryLayout$PathElement MemorySegment ValueLayout]
           [java.nio ByteOrder]
           [java.nio.charset StandardCharsets]
           [java.nio.file FileSystem FileSystems Files Path]
           [java.nio.file.attribute AclEntry AclEntryPermission AclEntryType UserPrincipal]
           [java.util EnumSet]
           [javax.xml.parsers DocumentBuilderFactory]))

(def ^:private repo-root (.getCanonicalFile (io/file h/plugins "../../..")))

(defn- load-private-probe [dir name source-file exports]
  (let [{:keys [register-plugin! entrypoint-value] :as app}
        (cordis/application {:plugin-path [dir h/plugins h/base-plugins]})
        src-file (let [cand (io/file h/plugins source-file)]
                   (if (.isFile cand) cand (io/file h/base-plugins source-file)))]
    (spit (io/file dir (str name ".clj"))
          (str (slurp src-file :encoding "UTF-8")
               "\n{:provides {:test/probe " exports "}}"))
    app))

(deftest plugin-path-splitting-handles-windows-and-posix-separators
  (testing "Windows semicolon-separated CORDIS_PLUGIN_PATH preserves drive-letter colons"
    (is (= ["C:\\Program Files\\Cordis\\resources\\plugins"
            "C:\\Users\\alice\\AppData\\Local\\Cordis\\plugins"
            "D:\\Custom\\plugins"]
           (plugin-files/split-plugin-path
             "C:\\Program Files\\Cordis\\resources\\plugins;C:\\Users\\alice\\AppData\\Local\\Cordis\\plugins;D:\\Custom\\plugins"
             ";")))
    (is (= ["C:\\a" ""] (plugin-files/split-plugin-path "C:\\a;" ";"))))
  (testing "POSIX colon-separated CORDIS_PLUGIN_PATH keeps trailing empties and handles nil"
    (is (= ["/opt/cordis/plugins" "/home/alice/.cordis/plugins"]
           (plugin-files/split-plugin-path "/opt/cordis/plugins:/home/alice/.cordis/plugins" ":")))
    (is (= [] (plugin-files/split-plugin-path nil ":")))))

(deftest default-http-port-hosts-and-origins
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value register-plugin!]} (load-private-probe dir "http-authorities" "llm/http-server.clj"
                                                               "{:hosts allowed-hosts-for :origins allowed-origins-for}")
            _ (register-plugin! "cordis/plugins/http-authorities")
            {:keys [hosts origins]} (entrypoint-value :test/probe)
            local (hosts "localhost:80" 80 false ["ignored.example:80"])]
        (is (= #{"localhost" "localhost:80" "127.0.0.1" "127.0.0.1:80" "[::1]" "[::1]:80"} local))
        (is (contains? (origins local) "http://[::1]"))
        (is (not (contains? (hosts "localhost:8088" 8088 false []) "localhost")))))))

(deftest windows-and-posix-runtime-binary-resolution
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [register-plugin! entrypoint-value]} (cordis/application {:plugin-path h/plugin-path})
            _ (register-plugin! "cordis/plugins/runtimes/command")
            resolve-bin (entrypoint-value :runtime/resolve-bin)
            default-root (entrypoint-value :runtime/default-root)]
        (testing "Windows flat layouts (python-3.15/python.exe, node-24/node.exe) and bin/ layouts"
          (let [py-exe (io/file dir "python-3.15" "python.exe")
                node-exe (io/file dir "node-24" "node.exe")
                node-bin-exe (io/file dir "node-alt" "bin" "node.exe")
                cmd-bin (io/file dir "tool-cmd" "runner.cmd")]
            (doseq [^File f [py-exe node-exe node-bin-exe cmd-bin]]
              (io/make-parents f)
              (spit f "stub"))
            (is (= (.getAbsolutePath py-exe)
                   (resolve-bin "python-3.15" "python" {:root dir :windows? true})))
            (is (= (.getAbsolutePath node-exe)
                   (resolve-bin "node-24" "node" {:root dir :windows? true})))
            (is (= (.getAbsolutePath node-bin-exe)
                   (resolve-bin "node-alt" "node" {:root dir :windows? true})))
            (is (= (.getAbsolutePath cmd-bin)
                   (resolve-bin "tool-cmd" "runner" {:root dir :windows? true})))))
        (testing "POSIX layout (bin/<name>) requires executable bit"
          (let [posix-node (io/file dir "node-24" "bin" "node")]
            (io/make-parents posix-node)
            (spit posix-node "#!/bin/sh\n")
            (.setExecutable posix-node true)
            (is (= (.getAbsolutePath posix-node)
                   (resolve-bin "node-24" "node" {:root dir :windows? false})))))
        (testing "Windows default runtime root uses LOCALAPPDATA\\Cordis\\runtimes"
          (let [local-dir (.getAbsolutePath (io/file dir "LocalAppData"))
                win-root (default-root {:os-name "Windows 11"
                                        :local-appdata local-dir
                                        :user-home (str dir)})
                mac-root (default-root {:os-name "Mac OS X"
                                        :user-home (str dir)})]
            (is (= (io/file local-dir "Cordis" "runtimes") win-root))
            (is (= (io/file dir ".local/share" "cordis/runtimes") mac-root))))))))

(deftest java-env-resolves-windows-exe-and-posix-binary
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [register-plugin! entrypoint-value]} (cordis/application {:plugin-path h/plugin-path})
            _ (register-plugin! "cordis/plugins/java-env")
            java-fn (entrypoint-value :runtime/java)
            win-home (io/file dir "win-jdk")
            win-exe (io/file win-home "bin" "java.exe")
            posix-home (io/file dir "mac-jdk")]
        (io/make-parents win-exe)
        (spit win-exe "stub")
        (is (= (str win-exe) (first (java-fn (str win-home) "Windows 11"))))
        (is (= (str (io/file posix-home "bin" "java"))
               (first (java-fn (str posix-home) "Mac OS X"))))))))

(deftest settings-sqlite-and-server-owner-windows-paths
  (h/with-temp-dir
    (fn [dir]
      (let [appdata (.getAbsolutePath (io/file dir "Roaming"))
            local-appdata (.getAbsolutePath (io/file dir "Local"))
            custom (.getAbsolutePath (io/file dir "custom.edn"))]
        (testing "settings.clj resolves %APPDATA%\\Cordis\\settings.edn on Windows"
          (let [{:keys [register-plugin! entrypoint-value]}
                (load-private-probe dir "settings-probe" "settings.clj" "resolve-settings-path")]
            (register-plugin! "cordis/plugins/settings-probe")
            (let [resolve-fn (entrypoint-value :test/probe)]
              (is (= (.toPath (.getCanonicalFile (io/file appdata "Cordis" "settings.edn")))
                     (resolve-fn {:os-name "Windows 11" :appdata appdata :user-home (str dir)})))
              (is (= (.toPath (.getCanonicalFile (io/file custom)))
                     (resolve-fn {:os-name "Windows 11" :settings-file custom :appdata appdata :user-home (str dir)})))
              (is (= (.toPath (.getCanonicalFile (io/file dir ".config" "cordis" "settings.edn")))
                     (resolve-fn {:os-name "Mac OS X" :user-home (str dir)}))))))
        (testing "sqlite.clj resolves %LOCALAPPDATA%\\Cordis\\conversations.sqlite3 on Windows"
          (let [{:keys [register-entrypoint register-plugin! entrypoint-value]}
                (load-private-probe dir "sqlite-probe" "llm/sqlite.clj" "resolve-default-path")]
            (register-entrypoint :json/read identity)
            (register-entrypoint :json/write identity)
            (register-entrypoint :llm/jdbc-connect (constantly nil))
            (register-entrypoint :llm/check-tool-calls! (constantly nil))
            (register-plugin! "cordis/plugins/sqlite-probe")
            (let [resolve-fn (entrypoint-value :test/probe)]
              (is (= (str (io/file local-appdata "Cordis" "conversations.sqlite3"))
                     (resolve-fn {:os-name "Windows 11" :local-appdata local-appdata :user-home (str dir)})))
              (is (= (str (io/file dir ".local/share" "cordis/conversations.sqlite3"))
                     (resolve-fn {:os-name "Mac OS X" :user-home (str dir)}))))))))))

(deftest tools-windows-env-and-bin-resolution
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [register-entrypoint register-plugin! entrypoint-value]}
            (load-private-probe dir "tools-probe" "llm/tools.clj"
                                "{:tool-env tool-env :resolve-bin resolve-tool-bin :platform-matches? platform-matches?}")]
        (register-entrypoint :llm/optional-entrypoint (constantly nil))
        (register-entrypoint :llm/check-argument-specs! (constantly nil))
        (register-plugin! "cordis/plugins/tools-probe")
        (let [{:keys [tool-env resolve-bin platform-matches?]} (entrypoint-value :test/probe)
              env-out (tool-env {"Path" "C:\\Windows\\System32"
                                 "SystemRoot" "C:\\Windows"
                                 "LOCALAPPDATA" "C:\\Users\\a\\AppData\\Local"
                                 "lc_all" "C.UTF-8"
                                 "SECRET_KEY" "must-not-leak"}
                                true)]
          (is (= {"Path" "C:\\Windows\\System32"
                  "SystemRoot" "C:\\Windows"
                  "LOCALAPPDATA" "C:\\Users\\a\\AppData\\Local"
                  "lc_all" "C.UTF-8"}
                 env-out))
          (is (true? (platform-matches? :windows "Windows 11")))
          (is (false? (platform-matches? :windows "Mac OS X")))
          (is (true? (platform-matches? :macos "Mac OS X")))
          (is (false? (platform-matches? :macos "Windows 11")))
          (let [tdir (io/file dir "native-tool")
                exe (io/file tdir "bin.exe")
                script (io/file dir "py-tool" "bin")]
            (io/make-parents exe)
            (spit exe "stub")
            (io/make-parents script)
            (spit script "print('hi')")
            (is (= exe (resolve-bin tdir {} true)))
            (is (= script (resolve-bin (.getParentFile script) {:runtime :runtime/python} true)))))))))

(deftest windows-gui-launcher-resolves-executable
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [register-entrypoint register-plugin! entrypoint-value]}
            (load-private-probe dir "gui-win-probe" "llm/gui.clj"
                                "{:resolve-win resolve-windows-executable}")]
        (register-entrypoint :json/read identity)
        (register-entrypoint :json/write identity)
        (register-entrypoint :llm/non-reloadable-plugins #{})
        (register-entrypoint :llm/public-presentation (constantly {:name "Cordis"}))
        (register-entrypoint :llm/reload-plugins! (constantly {:reloaded [] :errors []}))
        (register-entrypoint :llm/start-hot-reload-watcher! (constantly nil))
        (register-plugin! "cordis/plugins/gui-win-probe")
        (let [{:keys [resolve-win]} (entrypoint-value :test/probe)
              fake-exe (io/file dir "Cordis.exe")]
          (spit fake-exe "MZ")
          (is (true? (fs/windows-os? "Windows 10")))
          (is (true? (fs/windows-os? "Windows 11")))
          (is (false? (fs/windows-os? "Mac OS X")))
          (is (= (.getAbsolutePath fake-exe)
                 (resolve-win {:entrypoint-value (constantly {:name "Cordis"
                                                              :windows-executable (.getAbsolutePath fake-exe)})}))))))))

(deftest windows-bare-harness-dev-scripts-and-desktop-parity-invariants
  (testing "All Windows bare-harness assets exist and are non-empty"
    (let [expected-files ["bin/cordis.ps1"
                          "bin/cordis.cmd"
                          "bin/cordis-server.ps1"
                          "bin/cordis-server.cmd"
                          "bin/check.ps1"
                          "impl/application/plugins/llm/native/windows/build_and_run.ps1"]]
      (doseq [rel expected-files]
        (let [f (io/file repo-root rel)]
          (is (.isFile f) (str "Missing expected Windows asset: " rel))
          (is (pos? (.length f)) (str "Windows asset is empty: " rel)))))
    ;; Key structural invariants in Windows bare-harness scripts
    (let [cordis-ps1 (slurp (io/file repo-root "bin/cordis.ps1") :encoding "UTF-8")
          check-ps1 (slurp (io/file repo-root "bin/check.ps1") :encoding "UTF-8")
          bare-builder (slurp (io/file repo-root "impl/application/plugins/llm/native/windows/build_and_run.ps1") :encoding "UTF-8")]
      (is (str/includes? cordis-ps1 "[IO.Path]::PathSeparator"))
      (is (str/includes? cordis-ps1 "cordis.main"))
      (is (str/includes? check-ps1 "-SkipProofs"))
      (is (str/includes? check-ps1 "-M:plugin-test"))
      (is (str/includes? bare-builder "CordisAssemblyName=Cordis"))))

  (testing "MainForm.cs, CordisInstall.cs, Program.cs, and HttpChannel.cs Phase 2 parity invariants"
    (let [win-host-dir (io/file repo-root "impl/application/plugins/llm/native/windows")
          main-cs (slurp (io/file win-host-dir "MainForm.cs") :encoding "UTF-8")
          inst-cs (slurp (io/file win-host-dir "CordisInstall.cs") :encoding "UTF-8")
          prog-cs (slurp (io/file win-host-dir "Program.cs") :encoding "UTF-8")
          http-cs (slurp (io/file win-host-dir "HttpChannel.cs") :encoding "UTF-8")]
      ;; MainForm.cs
      (is (str/includes? main-cs "NavigateToString"))
      (is (str/includes? main-cs "cordis-action://retry"))
      (is (str/includes? main-cs "ShortcutKeyDisplayString"))
      (is (str/includes? main-cs "ContextMenuRequested"))
      (is (str/includes? main-cs "IsInPrivateModeEnabled = true"))
      (is (str/includes? main-cs "AreHostObjectsAllowed = false"))
      (is (str/includes? main-cs "DwmSetWindowAttribute"))
      ;; CordisInstall.cs
      (is (str/includes? inst-cs "plugin.StartsWith(\"cordis/plugins/\", StringComparison.Ordinal)"))
      ;; Program.cs
      (is (str/includes? prog-cs "new Mutex(initiallyOwned: true"))
      ;; HttpChannel.cs
      (is (str/includes? http-cs "backend-stderr.log")))))

(deftest phase2-startup-libraries-runtimes-gui-and-ntfs-acl-parity
  (testing "startup.clj supports --plugins-file and --plugins-fd 0 (via System/in, no /dev/fd/)"
    (h/with-temp-dir
      (fn [dir]
        (let [{:keys [register-plugin! entrypoint-value]}
              (load-private-probe dir "startup-probe" "startup.clj"
                                  "{:plugin-list plugin-list :plugins-from-file plugins-from-file :plugins-from-fd plugins-from-fd}")
              _ (register-plugin! "cordis/plugins/startup-probe")
              {:keys [plugin-list plugins-from-fd]} (entrypoint-value :test/probe)
              pfile (io/file dir "plugins.txt")]
          (spit pfile "\ncordis/plugins/settings\n  cordis/plugins/llm/common  \n\n" :encoding "UTF-8")
          (is (= ["cordis/plugins/settings" "cordis/plugins/llm/common"]
                 (plugin-list ["--plugins-file" (.getAbsolutePath pfile)])))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--plugins-file"
                                (plugin-list ["--plugins-file" (.getAbsolutePath pfile) "--plugins-fd" "0"])))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--plugins-fd"
                                (plugin-list ["--plugins-fd" "0" "--plugins-file" (.getAbsolutePath pfile)])))
          ;; --plugins-fd 0 reads directly from System/in (cross-platform, no /dev/fd/0 dependency)
          (let [orig-in System/in]
            (try
              (System/setIn (ByteArrayInputStream.
                              (.getBytes "cordis/plugins/a\ncordis/plugins/b\n" StandardCharsets/UTF_8)))
              (is (= ["cordis/plugins/a" "cordis/plugins/b"] (plugins-from-fd "0")))
              (finally
                (System/setIn orig-in))))))))

  (testing "cordis.fs/find-on-path locates executables in PATH directories"
    (h/with-temp-dir
      (fn [dir]
        (let [exe-dir (io/file dir "win-exe")
              clj-exe (io/file exe-dir "clojure.exe")]
          (io/make-parents clj-exe)
          (spit clj-exe "stub")
          (is (= (.getAbsolutePath clj-exe)
                 (fs/find-on-path (.getAbsolutePath exe-dir) ["clojure.exe"])))
          (is (nil? (fs/find-on-path (.getAbsolutePath exe-dir) ["missing.exe"])))))))

  (testing "runtimes/command.clj prefers native .exe over .cmd/.bat and supports CORDIS_APP_NAME"
    (h/with-temp-dir
      (fn [dir]
        (let [{:keys [register-plugin! entrypoint-value]}
              (load-private-probe dir "rt-cmd-probe" "runtimes/command.clj"
                                  "{:default-roots default-runtime-roots :runtime-bin runtime-bin}")
              _ (register-plugin! "cordis/plugins/rt-cmd-probe")
              {:keys [default-roots runtime-bin]} (entrypoint-value :test/probe)
              local-dir (.getAbsolutePath (io/file dir "LocalAppData"))
              win-roots (default-roots {:os-name "Windows 11" :local-appdata local-dir :user-home (str dir)})
              rt-dir (io/file dir "rt-priority")
              cmd-shim (io/file rt-dir "node-24" "bin" "node.cmd")
              bat-shim (io/file rt-dir "node-24" "node.bat")
              native-exe (io/file rt-dir "node-24" "node.exe")
              bin-exe (io/file rt-dir "node-24" "bin" "node.exe")]
          (is (= [(io/file local-dir "Cordis" "runtimes")]
                 win-roots))
          (is (= [(io/file local-dir "Cordis" "runtimes")
                  (io/file local-dir "CustomApp" "runtimes")]
                 (default-roots {:os-name "Windows 11" :local-appdata local-dir :user-home (str dir) :app-name "CustomApp"})))
          (doseq [^File f [cmd-shim bat-shim]]
            (io/make-parents f)
            (spit f "shim"))
          (is (= (.getAbsolutePath cmd-shim)
                 (runtime-bin "node-24" "node" {:root rt-dir :windows? true})))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Missing"
                                (runtime-bin "node-24" "node" {:root rt-dir :windows? true :exe-only? true})))
          (spit native-exe "exe")
          (is (= (.getAbsolutePath native-exe)
                 (runtime-bin "node-24" "node" {:root rt-dir :windows? true}))
              "Native .exe must beat .cmd/.bat shims")
          (spit bin-exe "bin-exe")
          (is (= (.getAbsolutePath bin-exe)
                 (runtime-bin "node-24" "node" {:root rt-dir :windows? true}))
              "bin\\<name>.exe must beat flat <name>.exe")))))

  (testing "gui.clj selects presentation-appropriate Windows builder script"
    (h/with-temp-dir
      (fn [dir]
        (let [staged-gui (io/file dir "llm" "gui-builder-probe.clj")
              cordis-builder (io/file dir "llm" "native" "windows" "build_and_run.ps1")
              custom-builder (io/file dir "custom-builder.ps1")]
          (doseq [^File f [cordis-builder custom-builder]]
            (io/make-parents f)
            (spit f "# builder stub\n"))
          (io/make-parents staged-gui)
          (spit staged-gui
                (str (slurp (io/file h/plugins "llm/gui.clj") :encoding "UTF-8")
                     "\n{:provides {:test/probe {:windows-builder-script windows-builder-script}}}"))
          (let [{:keys [register-entrypoint register-plugin! entrypoint-value]}
                (cordis/application {:plugin-path [dir h/plugins h/base-plugins]})]
            (register-entrypoint :json/read identity)
            (register-entrypoint :json/write identity)
            (register-plugin! "cordis/plugins/llm/gui-builder-probe")
            (let [{:keys [windows-builder-script]} (entrypoint-value :test/probe)]
              (is (= (.getCanonicalPath cordis-builder)
                     (.getCanonicalPath (io/file (windows-builder-script {:name "Cordis"})))))
              (is (= (.getCanonicalPath cordis-builder)
                     (.getCanonicalPath (io/file (windows-builder-script {})))))
              (is (= (.getCanonicalPath custom-builder)
                     (.getCanonicalPath (io/file (windows-builder-script {:name "Cordis"
                                                                          :windows-bundle-builder (.getAbsolutePath custom-builder)})))))))))))

  (testing "attachments.clj and server-owner.clj NTFS privileged-principal & elevated-owner ACL logic"
    (let [mk-principal (fn [^String pname]
                         (reify UserPrincipal
                           (getName [_] pname)
                           (equals [this other]
                             (and (instance? UserPrincipal other)
                                  (= pname (.getName ^UserPrincipal other))))
                           (hashCode [_] (.hashCode pname))
                           (toString [_] pname)))
          mk-ace (fn [^AclEntryType t ^UserPrincipal p]
                   (.build (doto (AclEntry/newBuilder)
                             (.setType t)
                             (.setPrincipal p)
                             (.setPermissions (EnumSet/allOf AclEntryPermission)))))
          cur-user (mk-principal "DESKTOP\\alice")
          other-user (mk-principal "DESKTOP\\bob")
          admins (mk-principal "BUILTIN\\Administrators")
          admins-sid (mk-principal "S-1-5-32-544")
          system-p (mk-principal "NT AUTHORITY\\SYSTEM")
          system-sid (mk-principal "S-1-5-18")
          everyone (mk-principal "Everyone")
          users (mk-principal "BUILTIN\\Users")
          auth-users (mk-principal "NT AUTHORITY\\Authenticated Users")
          creator-owner (mk-principal "CREATOR OWNER")
          all-app-pkgs (mk-principal "ALL APPLICATION PACKAGES")]
      (h/with-temp-dir
        (fn [_dir]
          (let [win-acl-direct {:admin? win-acl/windows-admin-principal?
                                :priv? win-acl/windows-privileged-principal?
                                :owner-matches? win-acl/acl-owner-matches?}]
            (doseq [[label {:keys [admin? priv? owner-matches?]}]
                    [["cordis.windows-acl" win-acl-direct]]]
              (testing label
                ;; Privileged Windows principals allowed (SYSTEM / Administrators + SIDs)
                (doseq [p [system-p system-sid admins admins-sid (mk-principal "nt authority\\system")]]
                  (is (true? (priv? p)) (str label " must allow privileged principal " p)))
                ;; Non-privileged principals strictly rejected
                (doseq [p [everyone users auth-users creator-owner all-app-pkgs other-user cur-user]]
                  (is (false? (priv? p)) (str label " must reject non-privileged principal " p)))
                ;; Admin owner detection
                (is (true? (admin? admins)))
                (is (true? (admin? admins-sid)))
                (is (false? (admin? system-p)))
                (is (false? (admin? everyone)))
                ;; acl-owner-matches?: direct owner match
                (is (true? (owner-matches? cur-user cur-user [])))
                ;; Elevated BUILTIN\Administrators owner requires explicit ALLOW ACE for current user
                (is (true? (owner-matches? admins cur-user
                                           [(mk-ace AclEntryType/ALLOW system-p)
                                            (mk-ace AclEntryType/ALLOW admins)
                                            (mk-ace AclEntryType/ALLOW cur-user)])))
                (is (false? (owner-matches? admins cur-user
                                            [(mk-ace AclEntryType/ALLOW system-p)
                                             (mk-ace AclEntryType/ALLOW admins)])))
                (is (false? (owner-matches? admins cur-user
                                            [(mk-ace AclEntryType/DENY cur-user)
                                             (mk-ace AclEntryType/ALLOW admins)])))
                ;; Unrelated user owner is NEVER accepted even if current user has ALLOW ACE
                (is (false? (owner-matches? other-user cur-user
                                            [(mk-ace AclEntryType/ALLOW other-user)
                                             (mk-ace AclEntryType/ALLOW cur-user)])))
                ;; Localized Windows SID resolution via cached resolved-principal sets (e.g. German Windows)
                (let [de-admins (mk-principal "VORDEFINIERT\\Administratoren")
                      de-admins-lower (mk-principal "vordefiniert\\administratoren")
                      de-system (mk-principal "NT-AUTORITÄT\\SYSTEM")
                      de-system-lower (mk-principal "nt-autorität\\system")
                      resolved-admins #{"VORDEFINIERT\\Administratoren"}
                      resolved-privs #{"VORDEFINIERT\\Administratoren" "NT-AUTORITÄT\\SYSTEM"}]
                  (is (true? (admin? de-admins resolved-admins))
                      (str label " must accept localized Administrators from resolved SID set"))
                  (is (true? (admin? de-admins-lower resolved-admins))
                      (str label " must match localized Administrators case-insensitively"))
                  (is (true? (priv? de-admins resolved-privs))
                      (str label " must allow localized Administrators from resolved SID set"))
                  (is (true? (priv? de-system resolved-privs))
                      (str label " must allow localized SYSTEM from resolved SID set"))
                  (is (true? (priv? de-system-lower resolved-privs))
                      (str label " must match localized SYSTEM case-insensitively"))
                  (is (false? (priv? everyone resolved-privs)))
                  (is (false? (admin? de-system resolved-admins)))
                  (is (true? (owner-matches? de-admins cur-user
                                             [(mk-ace AclEntryType/ALLOW de-system)
                                              (mk-ace AclEntryType/ALLOW de-admins)
                                              (mk-ace AclEntryType/ALLOW cur-user)]
                                             resolved-admins)))
                  (is (false? (owner-matches? de-admins cur-user
                                              [(mk-ace AclEntryType/ALLOW de-system)
                                               (mk-ace AclEntryType/ALLOW de-admins)]
                                              resolved-admins)))
                  ;; Production 1-arity / 3-arity cached delay path matches localized Windows accounts
                  (with-redefs [win-acl/cached-admin-principals (delay #{"vordefiniert\\administratoren"})
                                win-acl/cached-privileged-principals (delay #{"vordefiniert\\administratoren" "nt-autorität\\system"})]
                    (is (true? (admin? de-admins)))
                    (is (true? (priv? de-admins)))
                    (is (true? (priv? de-system)))
                    (is (false? (priv? everyone)))
                    (is (true? (owner-matches? de-admins cur-user
                                               [(mk-ace AclEntryType/ALLOW de-system)
                                                (mk-ace AclEntryType/ALLOW de-admins)
                                                (mk-ace AclEntryType/ALLOW cur-user)])))))))
            (testing "Win32 FFM SID lookup protocol (ConvertStringSidToSidW + LookupAccountSidW + LocalFree) and zero lookupPrincipalByName(\"S-1-5-...\")"
              (let [dword-le (.withOrder ValueLayout/JAVA_INT_UNALIGNED ByteOrder/LITTLE_ENDIAN)
                    freed (atom [])
                    fake-sid-addr (long 0x12345678)
                    read-wstr (fn [^MemorySegment seg]
                                (let [bs (.toArray seg ValueLayout/JAVA_BYTE)
                                      s (String. bs StandardCharsets/UTF_16LE)
                                      nul (.indexOf s 0)]
                                  (if (>= nul 0) (.substring s 0 nul) s)))
                    write-wstr! (fn [^MemorySegment dst ^String s]
                                  (let [bs (.getBytes (str s "\u0000") StandardCharsets/UTF_16LE)]
                                    (MemorySegment/copy bs 0 dst ValueLayout/JAVA_BYTE 0 (alength bs))))
                    mk-fake-api
                    (fn [sid-table]
                      (let [sid-by-addr (atom {})]
                        {:capture-layout (MemoryLayout/structLayout
                                           (into-array MemoryLayout [(.withName dword-le "GetLastError")]))
                         :last-error-offset 0
                         :ConvertStringSidToSidW
                         (fn [^MemorySegment sid-wstr ^MemorySegment sid-out]
                           (let [sid (read-wstr sid-wstr)]
                             (if (contains? sid-table sid)
                               (do
                                 (swap! sid-by-addr assoc fake-sid-addr sid)
                                 (.set sid-out ValueLayout/ADDRESS 0 (MemorySegment/ofAddress fake-sid-addr))
                                 1)
                               0)))
                         :LookupAccountSidW
                         (fn [^MemorySegment state-seg _sys ^MemorySegment p-sid
                              ^MemorySegment name-buf ^MemorySegment cch-name
                              ^MemorySegment dom-buf ^MemorySegment cch-dom _sid-use]
                           (let [sid (get @sid-by-addr (.address p-sid))
                                 [dom acct] (get sid-table sid)]
                             (if-not acct
                               (do (.set state-seg dword-le 0 (int 1332)) 0)
                               (let [req-name (inc (count acct))
                                     req-dom (inc (count dom))
                                     avail-name (.get cch-name dword-le 0)
                                     avail-dom (.get cch-dom dword-le 0)]
                                 (if (or (= 0 (.address name-buf)) (< avail-name req-name) (< avail-dom req-dom))
                                   (do
                                     (.set cch-name dword-le 0 (int req-name))
                                     (.set cch-dom dword-le 0 (int req-dom))
                                     (.set state-seg dword-le 0 (int 122))
                                     0)
                                   (do
                                     (write-wstr! name-buf acct)
                                     (write-wstr! dom-buf dom)
                                     (.set cch-name dword-le 0 (int (count acct)))
                                     (.set cch-dom dword-le 0 (int (count dom)))
                                     1))))))
                         :LocalFree
                         (fn [^MemorySegment p-sid]
                           (swap! freed conj (.address p-sid))
                           MemorySegment/NULL)}))
                    api (mk-fake-api {"S-1-5-32-544" ["VORDEFINIERT" "Administratoren"]
                                      "S-1-5-18" ["NT-AUTORITÄT" "SYSTEM"]
                                      "S-1-5-99" ["" "StandaloneAccount"]
                                      "S-1-5-404" [nil nil]})]
                (is (= "VORDEFINIERT\\Administratoren"
                       (win-acl/resolve-sid-account-name-with-api api "S-1-5-32-544")))
                (is (= "NT-AUTORITÄT\\SYSTEM"
                       (win-acl/resolve-sid-account-name-with-api api "S-1-5-18")))
                (is (= "StandaloneAccount"
                       (win-acl/resolve-sid-account-name-with-api api "S-1-5-99")))
                (is (nil? (win-acl/resolve-sid-account-name-with-api api "S-1-5-404")))
                (is (nil? (win-acl/resolve-sid-account-name-with-api api "S-1-5-UNKNOWN")))
                ;; LocalFree MUST be called for every SID allocated by ConvertStringSidToSidW (including lookup failure)
                (is (= [fake-sid-addr fake-sid-addr fake-sid-addr fake-sid-addr] @freed))
                ;; Verify NO ACL helper file ever passes S-1-5-... to lookupPrincipalByName
                (doseq [[label src]
                        [["cordis/windows_acl.clj" (slurp (io/resource "cordis/windows_acl.clj") :encoding "UTF-8")]
                         ["cordis/fs.clj" (slurp (io/resource "cordis/fs.clj") :encoding "UTF-8")]
                         ["impl/application/plugins/llm/attachments.clj"
                          (slurp (io/file repo-root "impl/application/plugins/llm/attachments.clj") :encoding "UTF-8")]
                         ["impl/application/plugins/llm/server-owner.clj"
                          (slurp (io/file repo-root "impl/application/plugins/llm/server-owner.clj") :encoding "UTF-8")]]]
                  (is (not (str/includes? src "lookup-sid-principal"))
                      (str label " must not define or call lookup-sid-principal"))
                  (is (not (re-find #"lookupPrincipalByName[^\n]*S-1-5-" src))
                      (str label " must never call lookupPrincipalByName with a SID string")))
                ;; On real Windows hosts, verify live FFM SID resolution against default FileSystem provider
                (when (str/includes? (str/lower-case (or (System/getProperty "os.name") "")) "win")
                  (let [resolved-admins (win-acl/resolved-admin-principals)
                        resolved-privs (win-acl/resolved-privileged-principals)
                        svc (.getUserPrincipalLookupService (FileSystems/getDefault))]
                    (is (seq resolved-admins) "Windows FFM must resolve S-1-5-32-544")
                    (is (>= (count resolved-privs) 2) "Windows FFM must resolve S-1-5-18 and S-1-5-32-544")
                    (is (identical? resolved-admins (win-acl/resolved-admin-principals))
                        "Resolved admin principals must be cached in a delay")
                    (doseq [pname resolved-privs]
                      (let [p (.lookupPrincipalByName svc pname)]
                        (is (true? (win-acl/windows-privileged-principal? p)))))))))))))))

(defn- with-win32-sandbox-module [f]
  (let [win32-file (io/file h/plugins "llm" "sandbox" "win32.clj")
        space (create-ns (gensym "cordis.win-compat.win32"))]
    (try
      (let [mod (binding [*ns* space
                          *file* (.getAbsolutePath win32-file)]
                  (refer 'clojure.core)
                  (with-open [reader (Files/newBufferedReader (.toPath win32-file) StandardCharsets/UTF_8)]
                    (clojure.lang.Compiler/load reader (.getAbsolutePath win32-file) (.getName win32-file))))]
        (f mod))
      (finally
        (remove-ns (ns-name space))))))

(deftest windows-workspace-root-acl-planning-and-enforcement
  (with-win32-sandbox-module
    (fn [win32]
      (let [build-plan (:build-acl-plan win32)
            build-cfg (:build-run-config win32)
            serialize-cfg (:serialize-run-config win32)]
        (testing "build-acl-plan preserves concrete :workspace-root and deduplicates across RW / RO / none"
          (let [ws "C:\\Users\\Alice\\MyWorkspace"
                wd "C:\\Users\\Alice\\Temp\\work"
                plan-rw (build-plan {:work-dir wd
                                     :workspace-root ws
                                     :sandbox {:write-paths [ws]
                                               :read-paths ["c:/users/alice/myworkspace"]}})
                plan-ro (build-plan {:work-dir wd
                                     :workspace-root ws
                                     :sandbox {:read-paths [ws]}})
                plan-none (build-plan {:work-dir wd
                                       :sandbox {:read-paths []}})]
            (is (= ws (:workspace-root plan-rw)))
            (is (contains? (:ephemeral-rw plan-rw) ws))
            (is (not (contains? (:ephemeral-r plan-rw) ws)))
            (is (empty? (:ephemeral-r plan-rw)) "Workspace in :write-paths must deduplicate case-insensitively out of :ephemeral-r")

            (is (= ws (:workspace-root plan-ro)))
            (is (contains? (:ephemeral-r plan-ro) ws))
            (is (not (contains? (:ephemeral-rw plan-ro) ws)))

            (is (not (contains? plan-none :workspace-root)))))

        (testing "build-acl-plan and build-run-config reject broad/system :workspace-root via broad-root-dir?"
          (doseq [bad-ws ["C:\\"
                          "C:\\Windows"
                          "C:\\Windows\\System32"
                          "C:\\Users"
                          "C:\\Program Files"
                          "C:\\ProgramData"
                          "\\\\?\\C:\\Windows"
                          "\\\\?\\Volume{12345678-1234-1234-1234-1234567890ab}\\"
                          "/"
                          "/tmp"
                          (System/getProperty "user.home")
                          ""
                          "C:\\Users\\Alice\\bad\u0000ws"]]
            (let [ex (try (build-plan {:workspace-root bad-ws
                                       :sandbox {:write-paths [bad-ws]}})
                          nil
                          (catch clojure.lang.ExceptionInfo e e))]
              (is (some? ex) (str "build-acl-plan must reject broad/system :workspace-root " (pr-str bad-ws)))
              (is (= :invalid-workspace (:reason (ex-data ex))) (pr-str bad-ws))
              (is (= "launch_error" (:tool-status (ex-data ex))) (pr-str bad-ws))))
          (let [ex (try (build-cfg {:command ["C:\\Python\\python.exe"]
                                    :workspace-root "C:\\Windows"
                                    :sandbox {:write-paths ["C:\\Windows"]}}
                                   "Cordis.Sandbox.Off.0123456789ab.1.deadbeef")
                        nil
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex))
            (is (= :invalid-workspace (:reason (ex-data ex))))))

        (testing "build-run-config emits required workspace_root & work_dir and native launcher fails closed on missing/denied required grants"
          (let [ws "C:\\Users\\Alice\\MyWorkspace"
                wd "C:\\Users\\Alice\\Temp\\work"
                cfg-rw (build-cfg {:command ["C:\\Python\\python.exe" "-c" "print(1)"]
                                   :work-dir wd
                                   :workspace-root ws
                                   :sandbox {:write-paths ["c:/users/alice/myworkspace"]}}
                                  "Cordis.Sandbox.Off.0123456789ab.1.deadbeef")
                cfg-ro (build-cfg {:command ["C:\\Python\\python.exe" "-c" "print(1)"]
                                   :work-dir wd
                                   :workspace-root ws
                                   :sandbox {:read-paths [ws]}}
                                  "Cordis.Sandbox.Off.0123456789ab.1.deadbeef")
                txt-rw (serialize-cfg cfg-rw)
                txt-ro (serialize-cfg cfg-ro)
                c-src (slurp (io/file h/plugins "llm" "sandbox" "windows" "cordis-win-sandbox.c") :encoding "UTF-8")]
            (is (= ws (:workspace-root cfg-rw)))
            (is (= wd (:work-dir cfg-rw)))
            (is (str/includes? txt-rw "workspace_root=C:\\\\Users\\\\Alice\\\\MyWorkspace\n"))
            (is (str/includes? txt-rw "grant_rw=c:\\\\users\\\\alice\\\\myworkspace\n"))
            (is (str/includes? txt-ro "workspace_root=C:\\\\Users\\\\Alice\\\\MyWorkspace\n"))
            (is (str/includes? txt-ro "grant_r=C:\\\\Users\\\\Alice\\\\MyWorkspace\n"))
            (is (str/includes? c-src "path_eq_ci(p, cfg.work_dir) || path_eq_ci(p, cfg.workspace_root)"))
            (is (str/includes? c-src "if (ar == ACL_ERR || (req && ar == ACL_MISSING)) goto cleanup;"))
            (is (str/includes? c-src "ACCESS_RW_DIR_NO_DELETE"))
            (is (str/includes? c-src "FILE_TRAVERSE"))
            (is (str/includes? c-src "INH_IO_OI_CI"))))))))

(deftest windows-workspace-appcontainer-sids-child-attrs-and-protected-defaults
  (testing "cordis.workspace matches real 7-RID and 11-RID Windows AppContainer SIDs and rejects bogus RID counts"
    (let [pkg-sid? #'workspace/per-package-appcontainer-sid?
          mk-p (fn [s] (reify UserPrincipal (getName [_] s)))]
      (is (true? (pkg-sid? (mk-p "S-1-15-2-101-202-303-404-505-606-707"))))
      (is (true? (pkg-sid? (mk-p "APPLICATION PACKAGE AUTHORITY\\S-1-15-2-101-202-303-404-505-606-707"))))
      (is (true? (pkg-sid? (mk-p "S-1-15-2-1-2-3-4-5-6-7-8-9-10-11"))))
      (is (true? (pkg-sid? (mk-p "APPLICATION PACKAGE AUTHORITY\\S-1-15-2-1-2-3-4-5-6-7-8-9-10-11"))))
      (doseq [bad ["S-1-15-2-1"
                   "ALL APPLICATION PACKAGES"
                   "APPLICATION PACKAGE AUTHORITY\\ALL APPLICATION PACKAGES"
                   "S-1-15-2-1-2-3-4-5-6"
                   "S-1-15-2-1-2-3-4-5-6-7-8"
                   "S-1-15-2-1-2-3-4-5-6-7-8-9-10"
                   "S-1-15-2-1-2-3-4-5-6-7-8-9-10-11-12"]]
        (is (false? (pkg-sid? (mk-p bad))) (str "Expected rejection for " bad)))))

  (testing "workspace/child-private-mode-attrs omits acl:acl on Windows ACL views to preserve NTFS inheritance"
    (let [acl-fs (proxy [FileSystem] []
                   (supportedFileAttributeViews [] #{"basic" "acl"}))
          posix-fs (proxy [FileSystem] []
                     (supportedFileAttributeViews [] #{"basic" "posix"}))
          acl-path (reify Path (getFileSystem [_] acl-fs))
          posix-path (reify Path (getFileSystem [_] posix-fs))]
      (is (= 0 (alength (workspace/child-private-mode-attrs acl-path "rwx------"))))
      (is (= 0 (alength (workspace/child-private-mode-attrs acl-path "rw-------"))))
      (is (= 1 (alength (workspace/child-private-mode-attrs posix-path "rwx------"))))
      (is (= "posix:permissions" (.name (aget (workspace/child-private-mode-attrs posix-path "rw-------") 0))))))

  (testing "Windows default protected paths reject overlap with %LOCALAPPDATA%\\Cordis and %LOCALAPPDATA%\\Cordis\\servers"
    (let [prot (workspace/protected-paths-from-env
                 {"LOCALAPPDATA" "C:\\Users\\Alice\\AppData\\Local"
                  "APPDATA" "C:\\Users\\Alice\\AppData\\Roaming"}
                 {:os-name "Windows 11" :user-home "C:\\Users\\Alice"})]
      (is (nil? (workspace/check-no-protected-overlap!
                  "C:\\Users\\Alice\\AppData\\Local\\Cordis\\workspace"
                  prot)))
      (doseq [bad-ws ["C:\\Users\\Alice\\AppData\\Local\\Cordis"
                      "c:/users/alice/appdata/local/cordis/servers"
                      "C:\\Users\\Alice\\AppData\\Roaming\\Cordis"]]
        (let [ex (try (workspace/check-no-protected-overlap! bad-ws prot)
                      nil
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex) (str "Expected overlap rejection for Windows path " bad-ws))
          (is (= :invalid-workspace (:reason (ex-data ex))) bad-ws))))))

(deftest windows-sandbox-helper-c-revocation-and-registry-safety
  (let [c-file (io/file "impl/application/plugins/llm/sandbox/windows/cordis-win-sandbox.c")
        src (slurp c-file :encoding "UTF-8")
        cmd-run-idx (.indexOf src "static int cmd_run(")
        cmd-run-body (subs src cmd-run-idx (.indexOf src "int wmain(" cmd-run-idx))
        cleanup-idx (.indexOf cmd-run-body "cleanup:")
        pre-cleanup (subs cmd-run-body 0 cleanup-idx)
        post-cleanup (subs cmd-run-body cleanup-idx)
        cmd-revoke-idx (.indexOf src "static int cmd_revoke_grants(")
        cmd-revoke-body (subs src cmd-revoke-idx cmd-run-idx)
        sweep-idx (.indexOf src "static int cmd_sweep_stale(")
        sweep-body (subs src sweep-idx cmd-revoke-idx)]
    (testing "P0 #1: revoke_path_list returns revocation success status and cmd_run deletes cfg_path ONLY after revocation succeeds"
      (is (str/includes? src "static int revoke_path_list("))
      (is (str/includes? src "if (ar == ACL_ERR) all_ok = 0;"))
      (is (not (str/includes? pre-cleanup "DeleteFileW(cfg_path)"))
          "cmd_run MUST NOT delete cfg_path before cleanup/revocation")
      (is (str/includes? post-cleanup "int revoke_ok = revoke_path_list(&applied, ac_sid, allpkg, world);"))
      (is (str/includes? post-cleanup "if (delete_cfg && revoke_ok) DeleteFileW(cfg_path);")))
    (testing "P0 #1: cmd_revoke_grants fails closed on SID derivation or ACL revocation error and only deletes cfg on success"
      (is (str/includes? cmd-revoke-body "revoke_ok = revoke_path_list(&all, ac_sid, allpkg, world);"))
      (is (str/includes? cmd-revoke-body "if (delete_cfg && revoke_ok) DeleteFileW(cfg_path);"))
      (is (str/includes? cmd-revoke-body "return revoke_ok ? 0 : EXIT_LAUNCH_ERR;")))
    (testing "P2 #16: cmd_sweep_stale reserves NUL space and explicitly NUL-terminates REG_SZ Moniker buffer"
      (is (str/includes? sweep-body "msz = sizeof(mon) - sizeof(wchar_t)"))
      (is (str/includes? sweep-body "mon[msz / sizeof(wchar_t)] = L'\\0';"))
      (is (str/includes? sweep-body "(msz % sizeof(wchar_t)) == 0")))))
