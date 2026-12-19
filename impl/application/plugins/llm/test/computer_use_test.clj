(ns computer-use-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cordis :as cordis]
            [harness-test :as h])
  (:import [java.io PipedInputStream PipedOutputStream]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.util Base64]
           [java.util.concurrent.atomic AtomicBoolean]))

;; Tiny valid 1x1 PNG (67 bytes) for screenshot/zoom fixtures.
(def ^:private tiny-png-b64
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")

(defn- load-cu-module [rel-name]
  (let [f (io/file h/plugins "llm" "computer-use" rel-name)
        space (create-ns (gensym (str "cu-test." (str/replace rel-name #"\.clj$" ""))))]
    (binding [*ns* space]
      (refer 'clojure.core)
      (with-open [r (Files/newBufferedReader (.toPath f) StandardCharsets/UTF_8)]
        (clojure.lang.Compiler/load r (str f) (.getName f))))))

(def ^:private policy-mod (load-cu-module "policy.clj"))
(def ^:private protocol-mod (load-cu-module "protocol.clj"))
(def ^:private driver-mod (load-cu-module "driver.clj"))
(def ^:private tools-mod (load-cu-module "tools.clj"))

(defn- start-mock-client
  "Test-only in-memory JSON-RPC-shaped client backed by `(handler method params ctx)`."
  [handler {:keys [on-notification on-close pid] :or {pid 999999}}]
  (let [closed? (AtomicBoolean. false)
        norm-err (:normalize-rpc-error protocol-mod)
        notify! (fn [method params]
                  (when (and (not (.get closed?)) on-notification)
                    (on-notification method params)))]
    {:pid pid
     :alive? (fn [] (not (.get closed?)))
     :notify! notify!
     :call!
     (fn call!
       ([method params] (call! method params {}))
       ([method params {:keys [stopped?]}]
        (cond
          (.get closed?) {:ok? false :error_code "DRIVER_CLOSED" :message "Mock computer-use helper is closed."}
          (and stopped? (stopped?)) {:ok? false :error_code "CANCELLED" :message "The turn was stopped."}
          :else
          (try
            (let [res (handler method (or params {}) {:notify! notify! :stopped? stopped?})]
              (if (and (map? res) (contains? res :error))
                (norm-err (:error res))
                {:ok? true :result res}))
            (catch clojure.lang.ExceptionInfo e
              (let [d (ex-data e)]
                {:ok? false
                 :error_code (or (:error_code d) "INTERNAL_ERROR")
                 :message (ex-message e)
                 :data d}))
            (catch Throwable t
              {:ok? false :error_code "INTERNAL_ERROR"
               :message (or (ex-message t) (.getSimpleName (class t)))})))))
     :close!
     (fn
       ([] (when (.compareAndSet closed? false true)
             (when on-close (try (on-close "closed") (catch Throwable _)))))
       ([reason] (when (.compareAndSet closed? false true)
                   (when on-close (try (on-close reason) (catch Throwable _))))))}))

(defn- inject-mock! [app svc mock]
  ((:status svc) (assoc app :computer-use/driver-factory (:factory mock))))

(defn- cu-app
  "Boot a full Cordis harness app including llm/computer-use, llm/server, llm/subagents,
  and llm/gui."
  [dir settings]
  (let [{:keys [register-entrypoint register-plugin! attach! entrypoint-value] :as app}
        (cordis/application {:plugin-path h/plugin-path})]
    (register-entrypoint :app/run (constantly 0) {:accepts? ifn?})
    (doseq [id ["settings" "llm/libraries" "llm/common" "llm/provider" "llm/provider/openai"
                "llm/sqlite" "llm/sandbox" "llm/tools" "llm/events" "llm/threads" "llm/runs"
                "llm/attachments" "llm/server" "llm/subagents" "llm/gui"
                "llm/computer-use"]]
      (register-plugin! (str "cordis/plugins/" id)))
    (attach! {:target :settings/get
              :transform (constantly
                           (fn [_]
                             (merge (entrypoint-value :settings/defaults)
                                    {:threads/path (str (io/file dir "cu.sqlite3"))}
                                    settings)))})
    app))

(defn- make-mock-driver
  "Build an injectable driver factory + inspection atoms backed by protocol/start-mock-client."
  ([] (make-mock-driver {}))
  ([{:keys [windows windows-fn displays permissions permissions-fn snapshot-fn screenshot-fn zoom-fn act-fn
            clipboard-read-fn clipboard-write-fn perms-prompt-fn hello-result configure-fn]}]
   (let [calls (atom [])
         closed-count (atom 0)
         spawn-count (atom 0)
         last-client (atom nil)
         frame-seq (atom 0)
         snap-seq (atom 0)
         default-windows (or windows
                             [{:window_id "w-notes" :pid 4100 :app_name "Notes"
                               :app_id "com.apple.Notes" :title "Meeting Notes"
                               :bounds {:x 100 :y 80 :w 800 :h 600} :display_id "d1"
                               :focused true :minimized false :elevated false}
                              {:window_id "w-1pw" :pid 4200 :app_name "1Password"
                               :app_id "com.agilebits.onepassword7" :title "Vault Secrets"
                               :bounds {:x 200 :y 120 :w 500 :h 400} :display_id "d1"
                               :focused false :minimized false :elevated false}
                              {:window_id "w-term" :pid 4300 :app_name "Terminal"
                               :app_id "com.apple.Terminal" :title "zsh"
                               :bounds {:x 50 :y 50 :w 700 :h 500} :display_id "d1"
                               :focused false :minimized false :elevated false}])
         current-windows #(if windows-fn (windows-fn) default-windows)
         handler
         (fn [method params ctx]
           (swap! calls conj {:method method :params params})
           (case method
             "driver.hello" (merge {:protocol_version 1 :os "macos" :pid 999999 :capabilities ["ax" "capture" "input"]}
                                   hello-result)
             "driver.configure" (if configure-fn
                                  (configure-fn params ctx)
                                  {:configured true})
             "hud.set" {:ok true}
             "kill.engage" {:killed true}
             "kill.reset" {:killed false}
             "permissions.status" (if permissions-fn
                                    (permissions-fn params ctx)
                                    (or permissions {:accessibility true :screen_recording true :uipi_integrity "medium"}))
             "permissions.prompt" (if perms-prompt-fn
                                    (perms-prompt-fn params ctx)
                                    {:accessibility true :screen_recording true :prompted true})
             "displays.list" {:displays (or displays [{:id "d1" :bounds {:x 0 :y 0 :w 1440 :h 900} :scale 2.0 :primary true}])}
             "windows.list" {:windows (current-windows)}
             "ax.snapshot" (if snapshot-fn
                             (snapshot-fn params ctx)
                             (let [wins (current-windows)
                                   sid (str "s" (swap! snap-seq inc))
                                   win (or (first (filter #(= (:window_id %) (:window_id params)) wins))
                                           (first wins))]
                               {:snapshot_id sid
                                :window win
                                :truncated false
                                :elements [{:ref (str "@" sid ":e1") :role "button" :name "Save"
                                            :enabled true :focused false :actions ["press"]
                                            :bounds {:x 140 :y 100 :w 80 :h 28}}]}))
             "capture.screenshot" (if screenshot-fn
                                    (screenshot-fn params ctx)
                                    (let [wins (current-windows)
                                          fid (str "f" (swap! frame-seq inc))
                                          win (or (first (filter #(= (:window_id %) (:window_id params)) wins))
                                                  (first wins))]
                                      {:frame_id fid
                                       :target (if (= "display" (:target params))
                                                 {:kind "display" :display_id (or (:display_id params) "d1")}
                                                 win)
                                       :image_width 1280 :image_height 800
                                       :coord_space "image_pixels"
                                       :logical_bounds (:bounds win)
                                       :scale_factor 2.0
                                       :mime_type "image/png"
                                       :image_base64 tiny-png-b64}))
             "capture.zoom" (if zoom-fn
                              (zoom-fn params ctx)
                              (let [fid (str "f" (swap! frame-seq inc))]
                                {:frame_id fid
                                 :parent_frame_id (:frame_id params)
                                 :crop_rect (select-keys params [:x1 :y1 :x2 :y2])
                                 :image_width 512 :image_height 512
                                 :coord_space "image_pixels"
                                 :mime_type "image/png"
                                 :image_base64 tiny-png-b64}))
             "clipboard.read" (if clipboard-read-fn
                                (clipboard-read-fn params ctx)
                                {:text "copied snippet"})
             "clipboard.write" (if clipboard-write-fn
                                 (clipboard-write-fn params ctx)
                                 {:written true})
             "input.act" (if act-fn
                           (act-fn params ctx)
                           {:executed true :action (:action params)
                            :frontmost_window (first default-windows)})
             {:error {:code -32601 :message (str "Unknown method " method)}}))
         factory (fn [{:keys [on-notification on-close]}]
                   (swap! spawn-count inc)
                   (let [client (start-mock-client
                                  handler
                                  {:on-notification on-notification
                                   :on-close (fn [reason]
                                               (swap! closed-count inc)
                                               (when on-close (on-close reason)))
                                   :pid 999999})]
                     (reset! last-client client)
                     client))]
     {:factory factory
      :calls calls
      :closed-count closed-count
      :spawn-count spawn-count
      :last-client last-client})))

(defn- server-req [app req]
  (((:entrypoint-value app) :server/request) app req))

(defn- json-body [resp]
  (when (string? (:body resp))
    (json/read-str (:body resp) :key-fn keyword)))

(defn- cu-tools-for [app ctx-overrides]
  (let [ext (get ((:entrypoint-value app) :chat/extensions) :computer-use)]
    ((:tools ext) (merge app ctx-overrides))))

(defn- call-tool [app tool-name args-map & [{:keys [ctx-overrides call-site stopped?]}]]
  (let [tools (cu-tools-for app (merge {:chat/image-input? (delay true)} ctx-overrides))
        tool (get tools tool-name)
        tool-argv ((:entrypoint-value app) :llm/tool-argv)
        argv (tool-argv tool (json/write-str args-map))
        site (merge {:context (merge app ctx-overrides)
                     :store nil
                     :origin-thread-id 1
                     :run-id "run-test-1"}
                    call-site)]
    ((:invoke-with-context! tool) site argv (or stopped? (constantly false)))))

;; ---- 1. Disabled-by-default, Vision Gating, & Read-Only Mode Tool Exposure ----

(deftest disabled-by-default-and-tool-gating
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value close!] :as app} (cu-app dir {})
            svc (entrypoint-value :computer-use/service)
            ext (get (entrypoint-value :chat/extensions) :computer-use)
            tool-params (entrypoint-value :llm/tool-parameters)]
        (try
          (testing "disabled by default: zero CU tools and nil instructions"
            (is (false? (:computer-use/enabled? (entrypoint-value :settings/defaults))))
            (is (false? (:enabled ((:status svc) app))))
            (is (= {} ((:tools ext) (assoc app :chat/image-input? (delay true)))))
            (is (nil? ((:instructions ext) app))))

          (testing "enabled without vision omits computer_screenshot and computer_zoom"
            ((:set-policy! svc) app {:enabled true :approval-mode "ask-mutating"})
            (let [tools ((:tools ext) (assoc app :chat/image-input? (delay false)))]
              (is (= #{"computer_status" "computer_list_windows" "computer_snapshot"
                       "computer_clipboard_read" "computer_act"}
                     (set (keys tools))))
              (is (string? ((:instructions ext) app)))
              (is (str/includes? ((:instructions ext) app) "UNTRUSTED"))))

          (testing "enabled with vision exposes all 7 tools with valid JSON schemas"
            (let [tools ((:tools ext) (assoc app :chat/image-input? (delay true)))]
              (is (= #{"computer_status" "computer_list_windows" "computer_snapshot"
                       "computer_screenshot" "computer_zoom" "computer_clipboard_read" "computer_act"}
                     (set (keys tools))))
              (is (false? (:read-only? (get tools "computer_act"))))
              (doseq [[n t] (dissoc tools "computer_act")]
                (is (true? (:read-only? t)) n))
              (doseq [[n t] tools]
                (let [schema (tool-params t)]
                  (is (= "object" (:type schema)) n)
                  (is (false? (:additionalProperties schema)) n)))))

          (testing ":read-only approval mode omits computer_act"
            ((:set-policy! svc) app {:approval-mode "read-only"})
            (let [tools ((:tools ext) (assoc app :chat/image-input? (delay true)))]
              (is (not (contains? tools "computer_act")))
              (is (contains? tools "computer_screenshot"))
              (is (contains? tools "computer_snapshot"))))

          (testing "optional named arguments work in any subset order"
            ((:set-policy! svc) app {:approval-mode "allow-session"})
            (let [tools ((:tools ext) (assoc app :chat/image-input? (delay true)))
                  tool-argv (entrypoint-value :llm/tool-argv)]
              (is (vector? (tool-argv (get tools "computer_snapshot") "{\"query\":\"Save\"}")))
              (is (vector? (tool-argv (get tools "computer_screenshot") "{\"grid_overlay\":true}")))
              (is (vector? (tool-argv (get tools "computer_list_windows") "{\"app_filter\":\"Notes\"}")))
              (is (vector? (tool-argv (get tools "computer_act") "{\"action\":\"ax_scroll\",\"ref\":\"@s1:e1\",\"dy\":-3}")))))
          (finally
            (close!)))))))

;; ---- 2. Policy Engine (macOS/Windows Denylists, Allowlist, Self-PID, Terminals, Shortcuts) ----

(deftest policy-enforcement-cross-platform
  (let [eff (:effective-settings policy-mod)
        eval-app (:evaluate-app-policy policy-mod)
        check-key (:check-shortcut-safety policy-mod)
        base-cfg (eff {:computer-use/enabled? true} {})]
    (testing "macOS sensitive apps denied"
      (doseq [target [{:app_id "com.agilebits.onepassword7" :app_name "1Password"}
                      {:app_id "com.agilebits.onepassword-custom" :app_name "1Password Custom"}
                      {:app_id "com.bitwarden.desktop" :app_name "Bitwarden"}
                      {:app_id "com.apple.Passwords" :app_name "Passwords"}
                      {:app_id "com.apple.keychainaccess" :app_name "Keychain Access"}
                      {:app_id "com.apple.SecurityAgent" :app_name "SecurityAgent"}
                      {:app_id "com.apple.systempreferences" :app_name "System Settings"}]]
        (let [res (eval-app base-cfg target {:mutating? false :self-pids [12345]})]
          (is (false? (:allowed? res)) (pr-str target))
          (is (= :sensitive-app-denied (:reason res)) (pr-str target)))))

    (testing "Windows sensitive apps denied"
      (doseq [target [{:app_id "1Password.exe" :app_name "1Password"}
                      {:app_id "Bitwarden.exe" :app_name "Bitwarden"}
                      {:app_id "KeePassXC.exe" :app_name "KeePassXC"}
                      {:app_id "CredentialUIBroker.exe" :app_name "Credential Manager"}
                      {:app_id "consent.exe" :app_name "User Account Control"}
                      {:app_id "Taskmgr.exe" :app_name "Task Manager"}
                      {:app_id "mmc.exe" :app_name "MMC"}]]
        (let [res (eval-app base-cfg target {:mutating? true :self-pids [12345]})]
          (is (false? (:allowed? res)) (pr-str target))
          (is (= :sensitive-app-denied (:reason res)) (pr-str target)))))

    (testing "terminals denied by default and allowed when :allow-terminals? true"
      (let [allow-term-cfg (eff {:computer-use/enabled? true :computer-use/allow-terminals? true} {})]
        (doseq [target [{:app_id "com.apple.Terminal" :app_name "Terminal"}
                        {:app_id "com.googlecode.iterm2" :app_name "iTerm2"}
                        {:app_id "WindowsTerminal.exe" :app_name "Windows Terminal"}
                        {:app_id "powershell.exe" :app_name "PowerShell"}
                        {:app_id "cmd.exe" :app_name "Command Prompt"}]]
          (is (= :terminal-denied (:reason (eval-app base-cfg target {:mutating? true :self-pids []}))))
          (is (true? (:allowed? (eval-app allow-term-cfg target {:mutating? true :self-pids []})))))))

    (testing "strict allowlist blocks non-matching apps"
      (let [strict-cfg (eff {:computer-use/enabled? true
                             :computer-use/app-allowlist ["com.apple.Notes"]} {})]
        (is (true? (:allowed? (eval-app strict-cfg {:app_id "com.apple.Notes" :app_name "Notes"} {:mutating? true :self-pids []}))))
        (is (= :not-in-allowlist
               (:reason (eval-app strict-cfg {:app_id "com.apple.Safari" :app_name "Safari"} {:mutating? true :self-pids []}))))))

    (testing "self-PID and Cordis app IDs blocked for mutating input"
      (is (= :self-target-blocked
             (:reason (eval-app base-cfg {:pid 12345 :app_id "com.example.host" :app_name "Host"}
                                {:mutating? true :self-pids [12345]}))))
      (is (= :self-target-blocked
             (:reason (eval-app base-cfg {:pid 999 :app_id "co.cordis.desktop" :app_name "Cordis"}
                                {:mutating? true :self-pids [12345]}))))
      (is (true? (:allowed? (eval-app base-cfg {:pid 12345 :app_id "com.example.host" :app_name "Host"}
                                      {:mutating? false :self-pids [12345]})))))

    (testing "destructive shortcut blocklist"
      (doseq [chord ["Ctrl+Cmd+Q" "Shift+Cmd+Q" "Win+L" "Ctrl+Alt+Delete" "Ctrl+Shift+Esc" "Alt+Cmd+Escape"]]
        (is (false? (:allowed? (check-key chord {:pid 4100 :app_id "com.apple.Notes"} [12345]))) chord))
      ;; Cmd+Q / Alt+F4 blocked on Cordis self-PID, allowed on normal target apps
      (is (false? (:allowed? (check-key "Cmd+Q" {:pid 12345 :app_id "co.cordis.desktop"} [12345]))))
      (is (false? (:allowed? (check-key "Alt+F4" {:pid 12345 :app_id "cordis.exe"} [12345]))))
      (is (true? (:allowed? (check-key "Cmd+S" {:pid 4100 :app_id "com.apple.Notes"} [12345]))))
      (is (true? (:allowed? (check-key "Ctrl+C" {:pid 4100 :app_id "notepad.exe"} [12345])))))))

(deftest list-windows-redacts-denied-titles-and-blocks-denied-targets
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value close!] :as app}
            (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
            svc (entrypoint-value :computer-use/service)
            mock (make-mock-driver)]
        (try
          (inject-mock! app svc mock)
          (let [res (call-tool app "computer_list_windows" {})
                by-id (into {} (map (juxt :window_id identity)) (:windows res))]
            (is (= "succeeded" (:status res)))
            (is (= "allowed" (get-in by-id ["w-notes" :policy])))
            (is (= "Meeting Notes" (get-in by-id ["w-notes" :title])))
            (is (= "denied" (get-in by-id ["w-1pw" :policy])))
            (is (= "[redacted]" (get-in by-id ["w-1pw" :title])))
            (is (= "denied" (get-in by-id ["w-term" :policy])))
            (is (= "[redacted]" (get-in by-id ["w-term" :title]))))
          ;; app_filter must NOT probe redacted denied window titles
          (let [probe (call-tool app "computer_list_windows" {:app_filter "Vault Secrets"})]
            (is (= "succeeded" (:status probe)))
            (is (empty? (:windows probe)) "app_filter must not match redacted titles of denied apps"))
          ;; Snapshot on denied 1Password window fails with POLICY_DENIED
          (let [snap (call-tool app "computer_snapshot" {:window_id "w-1pw"})]
            (is (= "failed" (:status snap)))
            (is (= "POLICY_DENIED" (:error_code snap))))
          ;; Destructive shortcut fails before reaching driver
          (let [before (count @(:calls mock))
                res (call-tool app "computer_act" {:action "press_key" :key "Ctrl+Alt+Delete" :window_id "w-notes"})]
            (is (= "failed" (:status res)))
            (is (= "POLICY_DENIED" (:error_code res)))
            (is (= before (count @(:calls mock)))))
          (finally
            (close!)))))))

;; ---- 3. Approval State Machine (all modes, approve_once, approve_app_session, deny, timeout, stopped?) ----

(deftest approval-state-machine-end-to-end
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value close!] :as app}
            (cu-app dir {:computer-use/enabled? true
                         :computer-use/approval-mode :ask-mutating
                         :computer-use/approval-timeout-ms 250})
            svc (entrypoint-value :computer-use/service)
            events-bus (entrypoint-value :harness/events)
            seen-events (atom [])
            unsub-events! ((:subscribe events-bus) {:on-event #(swap! seen-events conj %)})
            mock (make-mock-driver)
            listener-seen (atom [])
            unsub-listener! ((:register-approval-listener! svc) #(swap! listener-seen conj %))]
        (try
          (inject-mock! app svc mock)
          ;; Populate snapshot cache so @s1:e1 resolves to Notes
          (let [snap (call-tool app "computer_snapshot" {:window_id "w-notes"})]
            (is (= "succeeded" (:status snap))))

          (testing "approve_once approves a single call, next call prompts again"
            (let [act-fut (future (call-tool app "computer_act" {:action "ax_press" :ref "@s1:e1"}))]
              (loop [i 0]
                (when (and (< i 50) (empty? ((:list-approvals svc) app)))
                  (Thread/sleep 10)
                  (recur (inc i))))
              (let [pending ((:list-approvals svc) app)]
                (is (= 1 (count pending)))
                (let [apr (first pending)]
                  (is (= "computer_act" (:tool-name apr)))
                  (is (= "ax_press" (:action apr)))
                  (is (str/includes? (:summary apr) "Save"))
                  (let [dec-res ((:decide-approval! svc) app (:id apr) "approve_once")]
                    (is (= "approve_once" (:decision dec-res))))))
              (let [res (deref act-fut 3000 :timeout)]
                (is (= "succeeded" (:status res)))
                (is (some #(= "computer_use.approval.requested" (:type %)) @seen-events))
                (is (some #(= "computer_use.approval.resolved" (:type %)) @seen-events))
                (is (pos? (count @listener-seen))))))

          (testing "deny blocks execution and never calls input.act"
            (let [before-acts (count (filter #(= "input.act" (:method %)) @(:calls mock)))
                  act-fut (future (call-tool app "computer_act" {:action "ax_press" :ref "@s1:e1"}))]
              (loop [i 0]
                (when (and (< i 50) (empty? ((:list-approvals svc) app)))
                  (Thread/sleep 10)
                  (recur (inc i))))
              (let [apr (first ((:list-approvals svc) app))]
                ((:decide-approval! svc) app (:id apr) "deny"))
              (let [res (deref act-fut 3000 :timeout)]
                (is (= "failed" (:status res)))
                (is (= "APPROVAL_DENIED" (:error_code res)))
                (is (= before-acts (count (filter #(= "input.act" (:method %)) @(:calls mock))))))))

          (testing "timeout fails closed"
            (let [res (call-tool app "computer_act" {:action "ax_press" :ref "@s1:e1"})]
              (is (= "failed" (:status res)))
              (is (= "APPROVAL_TIMEOUT" (:error_code res)))
              (is (empty? ((:list-approvals svc) app)))))

          (testing "stopped? cancels pending approval immediately"
            (let [stop-flag (atom false)
                  act-fut (future (call-tool app "computer_act" {:action "ax_press" :ref "@s1:e1"}
                                             {:stopped? #(deref stop-flag)}))]
              (loop [i 0]
                (when (and (< i 50) (empty? ((:list-approvals svc) app)))
                  (Thread/sleep 10)
                  (recur (inc i))))
              (is (= 1 (count ((:list-approvals svc) app))))
              (reset! stop-flag true)
              (let [res (deref act-fut 3000 :timeout)]
                (is (= "cancelled" (:status res)))
                (is (= "CANCELLED" (:error_code res)))
                (is (empty? ((:list-approvals svc) app))))))

          (testing "approve_app_session auto-allows subsequent actions on that app"
            (let [act-fut (future (call-tool app "computer_act" {:action "ax_press" :ref "@s1:e1"}))]
              (loop [i 0]
                (when (and (< i 50) (empty? ((:list-approvals svc) app)))
                  (Thread/sleep 10)
                  (recur (inc i))))
              (let [apr (first ((:list-approvals svc) app))]
                ((:decide-approval! svc) app (:id apr) "approve_app_session"))
              (is (= "succeeded" (:status (deref act-fut 3000 :timeout)))))
            ;; Second call to Notes completes synchronously without approval!
            (let [res2 (call-tool app "computer_act" {:action "ax_press" :ref "@s1:e1"})]
              (is (= "succeeded" (:status res2)))
              (is (empty? ((:list-approvals svc) app)))))

          (testing ":ask-sensitive auto-allows non-sensitive click/ax_press, prompts for press_key/clipboard_write"
            ;; Reset session approvals by switching to a fresh app or using clipboard_write (no app grant)
            ((:set-policy! svc) app {:approval-mode "ask-sensitive" :approval-timeout-ms 150})
            (is (= "succeeded" (:status (call-tool app "computer_act" {:action "wait" :ms 50}))))
            (let [cw (call-tool app "computer_act" {:action "clipboard_write" :text "hello"})]
              (is (= "failed" (:status cw)))
              (is (= "APPROVAL_TIMEOUT" (:error_code cw)))))

          (testing ":allow-session auto-allows mutating actions"
            ((:set-policy! svc) app {:approval-mode "allow-session"})
            (is (= "succeeded" (:status (call-tool app "computer_act" {:action "clipboard_write" :text "hello"}))))
            (is (= "succeeded" (:status (call-tool app "computer_clipboard_read" {})))))
          (finally
            (unsub-listener!)
            (unsub-events!)
            (close!)))))))

;; ---- 4. Error Codes (STALE_REF, UIPI_BLOCKED, PERMISSION_DENIED) & Stdio NDJSON-RPC Protocol ----

(deftest error-codes-and-stdio-protocol
  (testing "NDJSON-RPC 2.0 stdio transport correlates responses, errors, and out-of-band notifications"
    (let [client->helper-in (PipedInputStream.)
          client->helper-out (PipedOutputStream. client->helper-in)
          helper->client-in (PipedInputStream.)
          helper->client-out (PipedOutputStream. helper->client-in)
          notifs (atom [])
          read-json #(json/read-str % :key-fn keyword)
          write-json #(json/write-str %)
          client ((:start-stdio-client protocol-mod)
                  {:stdin client->helper-out
                   :stdout helper->client-in
                   :stderr nil
                   :pid 7777
                   :alive? (constantly true)
                   :destroy! (fn []
                               (try (.close client->helper-out) (catch Throwable _))
                               (try (.close helper->client-out) (catch Throwable _)))}
                  {:read-json read-json
                   :write-json write-json
                   :on-notification (fn [m p] (swap! notifs conj [m p]))})
          helper-thread
          (future
            (with-open [rdr (io/reader client->helper-in :encoding "UTF-8")
                        wtr (io/writer helper->client-out :encoding "UTF-8")]
              (doseq [line (line-seq rdr)]
                (let [req (read-json line)]
                  (case (:method req)
                    "driver.hello"
                    (do (.write wtr (str (write-json {:jsonrpc "2.0" :id (:id req) :result {:protocol_version 1}}) "\n"))
                        (.flush wtr))
                    "ax.snapshot"
                    (do (.write wtr (str (write-json {:jsonrpc "2.0" :method "event.kill_switch" :params {:hotkey "ctrl+opt+cmd+escape"}}) "\n"))
                        (.write wtr (str (write-json {:jsonrpc "2.0" :id (:id req)
                                                      :error {:code -32002 :message "Element @s1:e1 expired"}}) "\n"))
                        (.flush wtr)))))))]
      (try
        (let [hello ((:call! client) "driver.hello" {:protocol_version 1})
              stale ((:call! client) "ax.snapshot" {})]
          (is (true? (:ok? hello)))
          (is (= 1 (get-in hello [:result :protocol_version])))
          (is (false? (:ok? stale)))
          (is (= "STALE_REF" (:error_code stale)))
          (is (= [["event.kill_switch" {:hotkey "ctrl+opt+cmd+escape"}]] @notifs)))
        (finally
          ((:close! client))
          (deref helper-thread 1000 nil)))))

  (h/with-temp-dir
    (fn [dir]
      (let [next-err (atom nil)
            mock (make-mock-driver
                   {:act-fn (fn [_ _] (if-let [e @next-err] {:error e} {:executed true}))
                    :snapshot-fn (fn [_ _] (if-let [e @next-err]
                                             {:error e}
                                             {:snapshot_id "s1"
                                              :window {:window_id "w-notes" :pid 4100 :app_id "com.apple.Notes" :app_name "Notes" :title "Notes"}
                                              :elements [{:ref "@s1:e1" :role "button" :name "Save"}]}))})
            {:keys [entrypoint-value close!] :as app}
            (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
            svc (entrypoint-value :computer-use/service)]
        (try
          (inject-mock! app svc mock)
          ;; Seed a valid snapshot ref so host stale-ref validation passes and native errors are exercised.
          (is (= "succeeded" (:status (call-tool app "computer_snapshot" {:window_id "w-notes"}))))
          (doseq [[code sym hint] [[-32002 "STALE_REF" "computer_snapshot"]
                                   [-32004 "UIPI_BLOCKED" "elevated"]
                                   [-32001 "PERMISSION_DENIED" "System Settings"]]]
            (reset! next-err {:code code :message (str "Mock " sym)})
            (let [res (call-tool app "computer_act" {:action "ax_press" :ref "@s1:e1"})]
              (is (= "failed" (:status res)) sym)
              (is (= sym (:error_code res)) sym)
              (is (str/includes? (:message res) hint) sym)))
          (finally
            (close!)))))))

;; ---- 5. Kill-Switch Notification Cancels Active Run & Clean :resources Teardown ----

(deftest kill-switch-cancels-active-run-and-teardown-closes-driver
  (h/with-temp-dir
    (fn [dir]
      (let [tool-started (promise)
            mock (make-mock-driver
                   {:act-fn (fn [_ {:keys [stopped?]}]
                              (deliver tool-started true)
                              (loop [i 0]
                                (cond
                                  (and stopped? (stopped?)) {:error {:code -32007 :message "Stopped"}}
                                  (>= i 200) {:executed true}
                                  :else (do (Thread/sleep 15) (recur (inc i))))))})
            {:keys [entrypoint-value attach! close!] :as app}
            (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
            svc (entrypoint-value :computer-use/service)
            events-bus (entrypoint-value :harness/events)
            killed-events (atom [])
            unsub! ((:subscribe events-bus) {:on-event #(when (= "computer_use.killed" (:type %))
                                                          (swap! killed-events conj %))})]
        (try
          (inject-mock! app svc mock)
          ;; Seed @s1:e1 in the snapshot cache so ax_press reaches the blocking driver action.
          (is (= "succeeded" (:status (call-tool app "computer_snapshot" {:window_id "w-notes"}))))
          ;; Wire mock LLM that invokes computer_act(wait-like long action)
          (let [turn (atom 0)
                call {:id "cu-kill-1" :type "function"
                      :function {:name "computer_act"
                                 :arguments "{\"action\":\"ax_press\",\"ref\":\"@s1:e1\"}"}}]
            (attach! {:target :llm/complete!
                      :transform (constantly
                                   (fn [_ _ _]
                                     (if (= 1 (swap! turn inc))
                                       {:message {:role "assistant" :tool_calls [call]} :finish-reason "tool_calls"}
                                       {:message {:role "assistant" :content "Should not reach"} :finish-reason "stop"})))})
            (let [store ((entrypoint-value :threads/store) app)
                  thread ((entrypoint-value :threads/new!) store "Kill test")
                  runs (entrypoint-value :harness/runs)
                  {:keys [run thread]} ((:admit! runs) app store {:thread-id (:id thread) :prompt "Press save"})
                  run-fut (future
                            (try
                              ((:execute-run! runs) app store run thread {})
                              :completed
                              (catch clojure.lang.ExceptionInfo e
                                (:reason (ex-data e)))))]
              (is (true? (deref tool-started 4000 false)) "Tool execution started inside active run")
              ;; Trigger out-of-band kill-switch notification directly from the native driver!
              ((:notify! @(:last-client mock)) "event.kill_switch" {:hotkey "ctrl+opt+cmd+escape"})
              (is (= :stopped (deref run-fut 4000 :timeout)) "Kill switch cancelled active Cordis run")
              (is (true? (:killed ((:status svc) app))))
              (is (pos? (count @killed-events)))
              ;; Subsequent actions blocked with KILLED until reset
              (let [blocked (call-tool app "computer_list_windows" {})]
                (is (= "failed" (:status blocked)))
                (is (= "KILLED" (:error_code blocked))))
              ;; Resetting kill switch restores operation
              ((:reset-kill! svc) app)
              (is (false? (:killed ((:status svc) app))))
              (is (= "succeeded" (:status (call-tool app "computer_list_windows" {}))))))

          (testing "driver crash transparently respawns on next read-only call"
            (let [before-spawns @(:spawn-count mock)]
              ((:close! @(:last-client mock)) "simulated crash")
              (is (= "succeeded" (:status (call-tool app "computer_list_windows" {}))))
              (is (= (inc before-spawns) @(:spawn-count mock)))))

          (finally
            (unsub!)
            (let [before-close @(:closed-count mock)
                  drv @(:last-client mock)]
              (close!)
              (is (false? ((:alive? drv))) "Driver must be closed on app close")
              (is (> @(:closed-count mock) before-close) "Teardown hook must close live helper"))))))))

;; ---- 6. Screenshot Pruning Preserves SQLite & Non-CU Images ----

(deftest screenshot-pruning-preserves-sqlite-and-non-cu-images
  (h/with-temp-dir
    (fn [dir]
      (let [mock (make-mock-driver)
            {:keys [entrypoint-value attach! close!] :as app}
            (cu-app dir {:computer-use/enabled? true
                         :computer-use/approval-mode :allow-session
                         :computer-use/max-recent-screenshots 2})
            svc (entrypoint-value :computer-use/service)
            seen-outgoing (atom [])
            step (atom 0)
            read-img-url (str "data:image/png;base64," tiny-png-b64)]
        (try
          (inject-mock! app svc mock)
          ;; Register a non-CU image tool ("read_image") alongside CU tools
          (attach! {:target :chat/extensions
                    :extends {:chat/extensions
                              {:assoc-unique
                               [:non-cu-image
                                {:tools (fn [_]
                                          {"read_image"
                                           {:description "Read a document image"
                                            :read-only? true
                                            :arguments []
                                            :invoke! (fn [_ _]
                                                       {:status "succeeded"
                                                        :source "document"
                                                        :image-url read-img-url})}})}]}}})
          ;; Replace base provider complete! (keeping computer-use's :llm/complete! decorator intact!)
          (attach! {:target :llm/provider
                    :transform (constantly
                                 {:models (constantly ["vision-test"])
                                  :model (constantly "vision-test")
                                  :set-model! (constantly nil)
                                  :image-input? (constantly true)
                                  :complete!
                                  (fn [_ messages _]
                                    (swap! seen-outgoing conj messages)
                                    (let [n (swap! step inc)]
                                      (case n
                                        1 {:message {:role "assistant"
                                                     :tool_calls [{:id "doc-1" :type "function"
                                                                   :function {:name "read_image" :arguments "{}"}}]}
                                           :finish-reason "tool_calls"}
                                        2 {:message {:role "assistant"
                                                     :tool_calls [{:id "ss-1" :type "function"
                                                                   :function {:name "computer_screenshot" :arguments "{}"}}]}
                                           :finish-reason "tool_calls"}
                                        3 {:message {:role "assistant"
                                                     :tool_calls [{:id "ss-2" :type "function"
                                                                   :function {:name "computer_screenshot" :arguments "{}"}}]}
                                           :finish-reason "tool_calls"}
                                        4 {:message {:role "assistant"
                                                     :tool_calls [{:id "ss-3" :type "function"
                                                                   :function {:name "computer_screenshot" :arguments "{}"}}]}
                                           :finish-reason "tool_calls"}
                                        5 {:message {:role "assistant"
                                                     :tool_calls [{:id "ss-4" :type "function"
                                                                   :function {:name "computer_zoom"
                                                                              :arguments "{\"frame_id\":\"f3\",\"x1\":0,\"y1\":0,\"x2\":100,\"y2\":100}"}}]}
                                           :finish-reason "tool_calls"}
                                        {:message {:role "assistant" :content "All done."} :finish-reason "stop"})))})})
          (let [chat (h/open-test-session app)
                result (chat {:op :send :text "Inspect document and screen"})
                final-outgoing (last @seen-outgoing)
                tool-msgs (filter #(= "tool" (:role %)) final-outgoing)
                by-id (into {} (map (juxt :tool_call_id identity)) tool-msgs)
                store ((entrypoint-value :threads/store) app)
                thread ((entrypoint-value :threads/open) store (get-in result [:thread :id]))
                history ((entrypoint-value :threads/history) store thread)
                db-tools (into {} (keep (fn [{m :message}]
                                          (when (= "tool" (:role m))
                                            [(:tool_call_id m) m]))
                                        history))]
            ;; Chunked/epoch pruning stability: at step 4 (3 CU screenshots, limit=2), ss-1 is NOT
            ;; prematurely pruned on a 1-by-1 sliding window — cache prefix stays intact until step 5 (4 = 2*limit)!
            (let [step4-tools (into {} (keep (fn [m] (when (= "tool" (:role m)) [(:tool_call_id m) m]))
                                             (nth @seen-outgoing 3)))]
              (is (some? (:image-url (get step4-tools "ss-1")))
                  "Chunked pruning must retain ss-1 at n=3 (limit=2) to avoid per-step cache invalidation"))
            ;; Outgoing LLM payload keeps non-CU read_image + ONLY the 2 latest CU screenshots (ss-3, ss-4)
            (is (some? (:image-url (get by-id "doc-1"))) "Non-CU read_image must never be pruned")
            (is (nil? (:image-url (get by-id "ss-1"))) "Old CU screenshot 1 must be pruned")
            (is (nil? (:image-url (get by-id "ss-2"))) "Old CU screenshot 2 must be pruned")
            (is (true? (:image_omitted (json/read-str (:content (get by-id "ss-1")) :key-fn keyword))))
            (is (true? (:image_omitted (json/read-str (:content (get by-id "ss-2")) :key-fn keyword))))
            (is (some? (:image-url (get by-id "ss-3"))) "Recent CU screenshot 3 retained")
            (is (some? (:image-url (get by-id "ss-4"))) "Recent CU zoom 4 retained")
            ;; SQLite history retains 100% of images untouched!
            (doseq [cid ["doc-1" "ss-1" "ss-2" "ss-3" "ss-4"]]
              (is (some? (:image-url (get db-tools cid))) (str "SQLite must preserve image for " cid))))
          (finally
            (close!)))))))

;; ---- 7. HTTP Routes & Auth Scopes ----

(deftest http-routes-and-scopes
  (h/with-temp-dir
    (fn [dir]
      (let [mock (make-mock-driver)
            {:keys [entrypoint-value close!] :as app} (cu-app dir {})
            svc (entrypoint-value :computer-use/service)]
        (try
          (inject-mock! app svc mock)
          (testing "GET /v1/computer-use/status accessible to :client"
            (let [r (server-req app {:method :get :uri "/v1/computer-use/status" :auth {:scope :client}})
                  b (json-body r)]
              (is (= 200 (:status r)))
              (is (false? (:enabled b)))
              (is (= "ask-mutating" (:approval-mode b)))
              (is (false? (:killed b)))))

          (testing "POST /v1/computer-use/policy enforces :admin scope and accepts canonical kebab-case keys"
            (let [denied (server-req app {:method :post :uri "/v1/computer-use/policy"
                                          :auth {:scope :client}
                                          :body {:enabled true}})]
              (is (= 403 (:status denied))))
            (let [ok (server-req app {:method :post :uri "/v1/computer-use/policy"
                                      :auth {:scope :admin}
                                      :body {:enabled true :approval-mode "ask-sensitive" :allow-terminals true}})
                  b (json-body ok)]
              (is (= 200 (:status ok)))
              (is (true? (:enabled b)))
              (is (= "ask-sensitive" (:approval-mode b)))
              (is (true? (:allow-terminals b))))
            (let [bad (server-req app {:method :post :uri "/v1/computer-use/policy"
                                       :auth {:scope :admin}
                                       :body {:approval-mode "bogus-mode"}})]
              (is (= 400 (:status bad)))))

          (testing "POST /v1/computer-use/permissions/prompt enforces :admin"
            (is (= 403 (:status (server-req app {:method :post :uri "/v1/computer-use/permissions/prompt"
                                                 :auth {:scope :client}}))))
            (let [r (server-req app {:method :post :uri "/v1/computer-use/permissions/prompt"
                                     :auth {:scope :admin}})]
              (is (= 200 (:status r)))
              (is (map? (:permissions (json-body r))))))

          (testing "GET /v1/computer-use/approvals & POST /v1/computer-use/approvals/:id/decide"
            ((:set-policy! svc) app {:approval-mode "ask-mutating" :approval-timeout-ms 5000})
            (is (= 404 (:status (server-req app {:method :post :uri "/v1/computer-use/approvals/missing/decide"
                                                 :auth {:scope :client}
                                                 :body {:decision "deny"}}))))
            (let [act-fut (future (call-tool app "computer_act" {:action "clipboard_write" :text "hi"}))]
              (loop [i 0]
                (when (and (< i 50) (empty? ((:list-approvals svc) app)))
                  (Thread/sleep 10)
                  (recur (inc i))))
              (let [list-r (server-req app {:method :get :uri "/v1/computer-use/approvals" :auth {:scope :client}})
                    aprs (:approvals (json-body list-r))
                    aid (:id (first aprs))]
                (is (= 200 (:status list-r)))
                (is (= 1 (count aprs)))
                (is (= 400 (:status (server-req app {:method :post :uri (str "/v1/computer-use/approvals/" aid "/decide")
                                                     :auth {:scope :client}
                                                     :body {:decision "invalid"}}))))
                (let [dec-r (server-req app {:method :post :uri (str "/v1/computer-use/approvals/" aid "/decide")
                                             :auth {:scope :client}
                                             :body {:decision "approve_once"}})]
                  (is (= 200 (:status dec-r)))
                  (is (= "approve_once" (:decision (json-body dec-r))))))
              (is (= "succeeded" (:status (deref act-fut 3000 :timeout))))))

          (testing "POST /v1/computer-use/kill & /reset-kill"
            (let [kr (server-req app {:method :post :uri "/v1/computer-use/kill"
                                      :auth {:scope :client}
                                      :body {:reason "Emergency stop"}})]
              (is (= 200 (:status kr)))
              (is (true? (:killed (json-body kr)))))
            (let [rr (server-req app {:method :post :uri "/v1/computer-use/reset-kill"
                                      :auth {:scope :client}})]
              (is (= 200 (:status rr)))
              (is (false? (:killed (json-body rr))))))
          (finally
            (close!)))))))

;; ---- 8. Security Boundaries: Sanitized Tool Context & Subagent Isolation ----

(deftest security-boundaries-tool-ctx-and-subagent-isolation
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value attach! close!] :as app}
            (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
            probed (atom nil)]
        (try
          (testing "sanitized tool context blocks lookup of :computer-use/service"
            (attach! {:target :chat/extensions
                      :extends {:chat/extensions
                                {:assoc-unique
                                 [:probe-cu-ctx
                                  {:tools (fn [_]
                                            {"probe_cu"
                                             {:description "Probe restricted entrypoint"
                                              :read-only? true
                                              :arguments []
                                              :invoke-with-context!
                                              (fn [{ctx :context} _ _]
                                                (reset! probed
                                                        (try
                                                          ((:entrypoint-value ctx) :computer-use/service)
                                                          :allowed
                                                          (catch clojure.lang.ExceptionInfo e
                                                            (:reason (ex-data e)))))
                                                {:status "succeeded"})}})}]}}})
            (let [turn (atom 0)]
              (attach! {:target :llm/complete!
                        :transform (constantly
                                     (fn [_ _ _]
                                       (if (= 1 (swap! turn inc))
                                         {:message {:role "assistant"
                                                    :tool_calls [{:id "p-1" :type "function"
                                                                  :function {:name "probe_cu" :arguments "{}"}}]}
                                          :finish-reason "tool_calls"}
                                         {:message {:role "assistant" :content "Done"} :finish-reason "stop"})))})
              ((h/open-test-session app) {:op :send :text "Probe"})
              (is (= :forbidden @probed) "Tool context must be forbidden from resolving :computer-use/service")))

          (testing "default read-only subagent roles deny all computer_* tools; unused computer-operator role & service hooks omitted"
            (let [roles (entrypoint-value :subagent/roles)
                  svc (entrypoint-value :computer-use/service)
                  cu-tool-names #{"computer_status" "computer_list_windows" "computer_snapshot"
                                  "computer_screenshot" "computer_zoom" "computer_clipboard_read" "computer_act"}]
              (doseq [role-id ["researcher" "reviewer" "planner" "verifier"]]
                (let [denied (set (get-in roles [role-id :denied-tools]))]
                  (doseq [tn cu-tool-names]
                    (is (contains? denied tn) (str role-id " must deny " tn)))))
              (is (not (contains? roles "computer-operator")))
              (is (= #{:status :set-policy! :request-permissions! :list-approvals
                       :decide-approval! :kill! :reset-kill! :register-approval-listener!}
                     (set (keys svc))))))

          (testing ":llm/non-reloadable-plugins in common.clj includes cordis/plugins/llm/computer-use and server/http-server delegate to it"
            (is (contains? (entrypoint-value :llm/non-reloadable-plugins) "cordis/plugins/llm/computer-use"))
            (let [common-src (slurp (io/file h/plugins "llm" "common.clj") :encoding "UTF-8")
                  server-src (slurp (io/file h/plugins "llm" "server.clj") :encoding "UTF-8")
                  http-src (slurp (io/file h/plugins "llm" "http-server.clj") :encoding "UTF-8")]
              (is (str/includes? common-src "\"cordis/plugins/llm/computer-use\""))
              (is (str/includes? server-src ":llm/reload-plugins!"))
              (is (str/includes? http-src ":llm/start-hot-reload-watcher!"))))
          (finally
            (close!)))))))

;; ---- 9. Bundled Helper Path Resolution (macOS & Windows Dev + Packaged Bundles) ----

(deftest bundled-helper-path-resolution
  (h/with-temp-dir
    (fn [dir]
      (let [resolve-bin (:resolve-helper-binary driver-mod)]
        (testing "macOS dev bundle resolves Contents/Helpers/CordisComputerUse.app from Contents/Resources/plugins/llm"
          (let [app-contents (io/file dir "Cordis.app" "Contents")
                plugin-dir (io/file app-contents "Resources" "plugins" "llm")
                helper-bin (io/file app-contents "Helpers" "CordisComputerUse.app" "Contents" "MacOS" "CordisComputerUse")]
            (.mkdirs plugin-dir)
            (io/make-parents helper-bin)
            (spit helper-bin "#!/bin/sh\n")
            (.setExecutable helper-bin true)
            (let [res (resolve-bin {:plugin-dir plugin-dir :os :macos})]
              (is (true? (:ok? res)))
              (is (= :bundled (:source res)))
              (is (= (.getAbsolutePath helper-bin) (:path res))))))

        (testing "Windows dev bundle resolves resources/helpers/computer-use/CordisComputerUse.exe"
          (let [res-dir (io/file dir "win-dev" "resources")
                plugin-dir (io/file res-dir "plugins" "llm")
                dev-helper (io/file res-dir "helpers" "computer-use" "CordisComputerUse.exe")]
            (.mkdirs plugin-dir)
            (io/make-parents dev-helper)
            (spit dev-helper "MZ")
            (let [res (resolve-bin {:plugin-dir plugin-dir :os :windows})]
              (is (true? (:ok? res)))
              (is (= :bundled (:source res)))
              (is (= (.getAbsolutePath dev-helper) (:path res))))))

        (testing "Windows packaged bundle prefers resources/runtimes/computer-use/CordisComputerUse.exe"
          (let [res-dir (io/file dir "win-pkg" "resources")
                plugin-dir (io/file res-dir "plugins" "llm")
                pkg-helper (io/file res-dir "runtimes" "computer-use" "CordisComputerUse.exe")
                dev-helper (io/file res-dir "helpers" "computer-use" "CordisComputerUse.exe")]
            (.mkdirs plugin-dir)
            (io/make-parents pkg-helper)
            (io/make-parents dev-helper)
            (spit pkg-helper "MZ")
            (spit dev-helper "MZ")
            (let [res (resolve-bin {:plugin-dir plugin-dir :os :windows})]
              (is (true? (:ok? res)))
              (is (= :bundled (:source res)))
              (is (= (.getAbsolutePath pkg-helper) (:path res))))))))))

;; ---- 10. Round-1 Security & Concurrency Regression Tests ----

(deftest protocol-null-id-and-prewrite-cancellation
  (let [client->helper-in (PipedInputStream.)
        client->helper-out (PipedOutputStream. client->helper-in)
        helper->client-in (PipedInputStream.)
        helper->client-out (PipedOutputStream. helper->client-in)
        received (atom [])
        stderr-lines (atom [])
        read-json #(json/read-str % :key-fn keyword)
        write-json #(json/write-str %)
        client ((:start-stdio-client protocol-mod)
                {:stdin client->helper-out
                 :stdout helper->client-in
                 :stderr nil
                 :pid 7778
                 :alive? (constantly true)
                 :destroy! (fn []
                             (try (.close client->helper-out) (catch Throwable _))
                             (try (.close helper->client-out) (catch Throwable _)))}
                {:read-json read-json
                 :write-json write-json
                 :on-stderr #(swap! stderr-lines conj %)})
        helper-thread
        (future
          (with-open [rdr (io/reader client->helper-in :encoding "UTF-8")
                      wtr (io/writer helper->client-out :encoding "UTF-8")]
            (doseq [line (line-seq rdr)]
              (let [req (read-json line)]
                (swap! received conj (:method req))
                (case (:method req)
                  "driver.hello"
                  (do
                    ;; Emit a JSON-RPC error with "id": null BEFORE the real response
                    (.write wtr (str (write-json {:jsonrpc "2.0" :id nil
                                                  :error {:code -32700 :message "Parse error"}}) "\n"))
                    (.write wtr (str (write-json {:jsonrpc "2.0" :id (:id req)
                                                  :result {:protocol_version 1}}) "\n"))
                    (.flush wtr))
                  "windows.list"
                  (do
                    (.write wtr (str (write-json {:jsonrpc "2.0" :id (:id req)
                                                  :result {:windows []}}) "\n"))
                    (.flush wtr)))))))]
    (try
      (testing "JSON-RPC error with id: null does not NPE or kill reader thread"
        (let [hello ((:call! client) "driver.hello" {:protocol_version 1})
              wins ((:call! client) "windows.list" {})]
          (is (true? (:ok? hello)))
          (is (true? (:ok? wins)))
          (is (true? ((:alive? client))))
          (is (some #(str/includes? % "Parse error") @stderr-lines))))

      (testing "call! checks stopped? BEFORE writing to helper stdin"
        (let [before (count @received)
              cancelled ((:call! client) "input.act" {:action "click"} {:stopped? (constantly true)})]
          (is (false? (:ok? cancelled)))
          (is (= "CANCELLED" (:error_code cancelled)))
          (Thread/sleep 50)
          (is (= before (count @received)) "Stopped call must not write to helper stdin")))
      (finally
        ((:close! client))
        (deref helper-thread 1000 nil)))))

(deftest policy-windows-launch-normalization-self-ids-and-display-frames
  (let [eff (:effective-settings policy-mod)
        eval-app (:evaluate-app-policy policy-mod)
        classify (:classify-action policy-mod)
        base-cfg (eff {:computer-use/enabled? true} {})]
    (testing "Windows launch_app paths and no-.exe basenames caught by terminal & sensitive denylists"
      (doseq [app ["cmd" "CMD" "C:\\Windows\\System32\\cmd" "C:/Windows/System32/cmd.exe"
                   "pwsh" "C:\\Program Files\\PowerShell\\7\\pwsh" "wt" "powershell"]]
        (let [res (eval-app base-cfg {:app_id app :app_name app} {:mutating? true :self-pids []})]
          (is (false? (:allowed? res)) app)
          (is (= :terminal-denied (:reason res)) app)))
      (doseq [app ["regedit" "C:\\Windows\\regedit" "taskmgr" "C:\\Windows\\System32\\Taskmgr.exe"
                   "C:\\Program Files\\1Password\\app\\8\\1Password.exe" "1password" "bitwarden"]]
        (let [res (eval-app base-cfg {:app_id app :app_name app} {:mutating? true :self-pids []})]
          (is (false? (:allowed? res)) app)
          (is (= :sensitive-app-denied (:reason res)) app))))

    (testing "org.cordis.chat and org.cordis.chat.dev blocked as self-targets"
      (doseq [id ["org.cordis.chat" "org.cordis.chat.dev"]]
        (let [res (eval-app base-cfg {:app_id id :app_name "Cordis"} {:mutating? true :self-pids []})]
          (is (false? (:allowed? res)) id)
          (is (= :self-target-blocked (:reason res)) id))))

    (testing "display target returns :app-key nil, does not falsely fail :app-allowlist, and requires approval in :ask-sensitive"
      (let [allow-cfg (eff {:computer-use/enabled? true
                            :computer-use/approval-mode :ask-sensitive
                            :computer-use/app-allowlist ["com.apple.Notes"]} {})
            disp-target {:kind "display" :display_id "d1"}
            ev (eval-app allow-cfg disp-target {:mutating? true :self-pids []})
            cls (classify allow-cfg {:tool-name "computer_act"
                                     :action "click"
                                     :target disp-target
                                     :session-approved-apps #{"unknown"}
                                     :killed? false
                                     :self-pids []})]
        (is (true? (:allowed? ev)) "Display frame with no app identity relies on helper hit-testing")
        (is (nil? (:app-key ev)) "Must return :app-key nil, never \"unknown\"")
        (is (= :require-approval (:decision cls)) "Display click must require approval in :ask-sensitive and ignore \"unknown\" grants"))))

  (testing "display frame approval reports :can-allow-app false and rejects approve_app_session without granting unknown"
    (h/with-temp-dir
      (fn [dir]
        (let [{:keys [entrypoint-value close!] :as app}
              (cu-app dir {:computer-use/enabled? true
                           :computer-use/approval-mode :ask-sensitive
                           :computer-use/approval-timeout-ms 5000
                           :computer-use/app-allowlist ["com.apple.Notes"]})
              svc (entrypoint-value :computer-use/service)
              mock (make-mock-driver)]
          (try
            (inject-mock! app svc mock)
            (let [ss (call-tool app "computer_screenshot" {:target "display"})]
              (is (= "succeeded" (:status ss)))
              (let [fid (:frame_id ss)
                    act-fut (future (call-tool app "computer_act" {:action "click" :frame_id fid :x 10 :y 10}))]
                (loop [i 0]
                  (when (and (< i 50) (empty? ((:list-approvals svc) app)))
                    (Thread/sleep 10)
                    (recur (inc i))))
                (let [apr (first ((:list-approvals svc) app))]
                  (is (some? apr))
                  (is (false? (:can-allow-app apr)))
                  (let [bad-r (server-req app {:method :post
                                               :uri (str "/v1/computer-use/approvals/" (:id apr) "/decide")
                                               :auth {:scope :client}
                                               :body {:decision "approve_app_session"}})]
                    (is (= 400 (:status bad-r)))
                    (is (empty? (:session-approved-apps ((:status svc) app)))))
                  ;; Approval is still pending; approve_once succeeds cleanly
                  ((:decide-approval! svc) app (:id apr) "approve_once"))
                (is (= "succeeded" (:status (deref act-fut 3000 :timeout))))
                (is (empty? (:session-approved-apps ((:status svc) app))))))
            (finally
              (close!))))))))

(deftest concurrent-decide-approval-race-and-expiry
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value close!] :as app}
            (cu-app dir {:computer-use/enabled? true
                         :computer-use/approval-mode :ask-mutating
                         :computer-use/approval-timeout-ms 5000})
            svc (entrypoint-value :computer-use/service)
            events-bus (entrypoint-value :harness/events)
            resolved-events (atom [])
            unsub! ((:subscribe events-bus)
                    {:on-event #(when (= "computer_use.approval.resolved" (:type %))
                                  (swap! resolved-events conj %))})
            mock (make-mock-driver)]
        (try
          (inject-mock! app svc mock)
          (call-tool app "computer_snapshot" {:window_id "w-notes"})

          (testing "concurrent approve_once and deny: exactly one succeeds and one throws :not-found"
            (dotimes [_ 8]
              (reset! resolved-events [])
              (let [act-fut (future (call-tool app "computer_act" {:action "ax_press" :ref "@s1:e1"}))]
                (loop [i 0]
                  (when (and (< i 50) (empty? ((:list-approvals svc) app)))
                    (Thread/sleep 5)
                    (recur (inc i))))
                (let [aid (:id (first ((:list-approvals svc) app)))
                      gate (promise)
                      f1 (future @gate
                                 (try {:ok true :res ((:decide-approval! svc) app aid "approve_once")}
                                      (catch clojure.lang.ExceptionInfo e {:ok false :reason (:reason (ex-data e))})))
                      f2 (future @gate
                                 (try {:ok true :res ((:decide-approval! svc) app aid "deny")}
                                      (catch clojure.lang.ExceptionInfo e {:ok false :reason (:reason (ex-data e))})))]
                  (deliver gate true)
                  (let [r1 (deref f1 2000 :timeout)
                        r2 (deref f2 2000 :timeout)
                        winners (filter :ok [r1 r2])
                        losers (remove :ok [r1 r2])
                        tool-res (deref act-fut 3000 :timeout)]
                    (is (= 1 (count winners)) "Exactly one concurrent decision must succeed")
                    (is (= 1 (count losers)) "Exactly one concurrent decision must fail")
                    (is (= :not-found (:reason (first losers))))
                    (is (= 1 (count @resolved-events)) "Exactly one resolved event must be published")
                    (if (= "approve_once" (get-in (first winners) [:res :decision]))
                      (is (= "succeeded" (:status tool-res)))
                      (is (= "APPROVAL_DENIED" (:error_code tool-res)))))))))

          (testing "expired approval is rejected even if decide-approval! races the polling loop"
            ((:set-policy! svc) app {:approval-timeout-ms 60})
            (let [act-fut (future (call-tool app "computer_act" {:action "ax_press" :ref "@s1:e1"}))]
              (loop [i 0]
                (when (and (< i 50) (empty? ((:list-approvals svc) app)))
                  (Thread/sleep 5)
                  (recur (inc i))))
              (let [aid (:id (first ((:list-approvals svc) app)))]
                (Thread/sleep 80)
                (let [err (try ((:decide-approval! svc) app aid "approve_once") nil
                               (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))]
                  (is (#{:conflict :not-found} err) "Expired approval must be rejected"))
                (let [tool-res (deref act-fut 3000 :timeout)]
                  (is (= "APPROVAL_TIMEOUT" (:error_code tool-res)))))))
          (finally
            (unsub!)
            (close!)))))))

(deftest driver-permissions-seeding-and-configure-failure-handling
  (h/with-temp-dir
    (fn [dir]
      (let [cfg-should-fail? (atom true)
            mock (make-mock-driver
                   {:hello-result {:os "macos" :permissions {:accessibility false :screen_recording true}}
                    :configure-fn (fn [_ _]
                                    (if @cfg-should-fail?
                                      {:error {:code -32603 :message "Configure rejected"}}
                                      {:configured true}))})
            {:keys [entrypoint-value close!] :as app}
            (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
            svc (entrypoint-value :computer-use/service)
            events-bus (entrypoint-value :harness/events)
            status-events (atom [])
            unsub! ((:subscribe events-bus)
                    {:on-event #(when (= "computer_use.status" (:type %))
                                  (swap! status-events conj %))})]
        (try
          (inject-mock! app svc mock)
          (testing "failed driver.configure prevents helper exposure and closes handle"
            (let [res (call-tool app "computer_list_windows" {})]
              (is (= "failed" (:status res)))
              (is (false? (get-in ((:status svc) app) [:driver :running])))
              (is (pos? @(:closed-count mock)) "Failed helper must be closed immediately")))

          (testing "driver.hello permissions are seeded into state and trigger macOS recycle on grant"
            (reset! cfg-should-fail? false)
            (reset! status-events [])
            (let [res (call-tool app "computer_list_windows" {})]
              (is (= "succeeded" (:status res)))
              (is (false? (get-in ((:status svc) app) [:permissions :accessibility])))
              (is (true? (get-in ((:status svc) app) [:permissions :screen_recording])))
              (is (pos? (count @status-events)) "Missing permissions from driver.hello must publish status event"))
            ;; Simulating macOS TCC grant transitions accessibility false -> true and recycles helper
            (let [before-closed @(:closed-count mock)]
              ((:notify! @(:last-client mock)) "event.permissions_changed"
               {:accessibility true :screen_recording true})
              (loop [i 0]
                (when (and (< i 50) (= before-closed @(:closed-count mock)))
                  (Thread/sleep 10)
                  (recur (inc i))))
              (is (> @(:closed-count mock) before-closed) "macOS helper must recycle when accessibility transitions false -> true")
              (is (true? (get-in ((:status svc) app) [:permissions :accessibility])))))

          (testing "failed driver.configure during set-policy! retires live helper"
            (is (= "succeeded" (:status (call-tool app "computer_list_windows" {}))))
            (is (true? (get-in ((:status svc) app) [:driver :running])))
            (reset! cfg-should-fail? true)
            (let [before-closed @(:closed-count mock)]
              ((:set-policy! svc) app {:app-denylist ["com.example.secret"]})
              (is (> @(:closed-count mock) before-closed))
              (is (false? (get-in ((:status svc) app) [:driver :running])))))
          (finally
            (unsub!)
            (close!)))))))

(deftest approval-window-binding-policy-tightening-takeover-and-boot-refs
  (h/with-temp-dir
    (fn [dir]
      (let [wins-atom (atom [{:window_id "w-notes" :pid 4100 :app_name "Notes"
                              :app_id "com.apple.Notes" :title "Meeting Notes"
                              :bounds {:x 100 :y 80 :w 800 :h 600} :display_id "d1"
                              :focused true :minimized false :elevated false}
                             {:window_id "w-safari" :pid 4400 :app_name "Safari"
                              :app_id "com.apple.Safari" :title "Bank"
                              :bounds {:x 120 :y 90 :w 900 :h 700} :display_id "d1"
                              :focused false :minimized false :elevated false}])
            dispatched (atom [])
            mock (make-mock-driver
                   {:windows-fn #(deref wins-atom)
                    :snapshot-fn (fn [params _]
                                   (let [win (or (first (filter #(= (:window_id %) (:window_id params)) @wins-atom))
                                                 (first @wins-atom))]
                                     {:snapshot_id "sboot7_1"
                                      :window win
                                      :truncated false
                                      :elements [{:ref "@sboot7_1:e1" :role "button" :name "Submit"
                                                  :enabled true :focused false :actions ["press"]
                                                  :bounds {:x 140 :y 100 :w 80 :h 28}}]}))
                    :act-fn (fn [params _]
                              (swap! dispatched conj params)
                              {:executed true :action (:action params)})})
            {:keys [entrypoint-value close!] :as app}
            (cu-app dir {:computer-use/enabled? true
                         :computer-use/approval-mode :ask-mutating
                         :computer-use/approval-timeout-ms 5000})
            svc (entrypoint-value :computer-use/service)]
        (try
          (inject-mock! app svc mock)

          (testing "type_text and press_key bind resolved frontmost window_id and pid into input.act"
            (doseq [[action extra] [["type_text" {:text "hello"}]
                                    ["press_key" {:key "Cmd+S"}]]]
              (reset! dispatched [])
              (let [act-fut (future (call-tool app "computer_act" (assoc extra :action action)))]
                (loop [i 0]
                  (when (and (< i 50) (empty? ((:list-approvals svc) app)))
                    (Thread/sleep 10)
                    (recur (inc i))))
                ;; Simulate focus changing to Safari while the approval prompt is open!
                (swap! wins-atom (fn [ws]
                                   (mapv #(assoc % :focused (= "w-safari" (:window_id %))) ws)))
                (let [apr (first ((:list-approvals svc) app))]
                  ((:decide-approval! svc) app (:id apr) "approve_once"))
                (let [res (deref act-fut 3000 :timeout)
                      sent (last @dispatched)]
                  (is (= "succeeded" (:status res)))
                  (is (= "w-notes" (:window_id sent)) "Dispatched input.act must bind approved window_id")
                  (is (= 4100 (:pid sent)) "Dispatched input.act must bind approved pid"))
                ;; Restore Notes as frontmost
                (swap! wins-atom (fn [ws]
                                   (mapv #(assoc % :focused (= "w-notes" (:window_id %))) ws))))))

          (testing "helper boot-prefixed refs (@sboot7_1:e1) resolve target window and element"
            (let [snap (call-tool app "computer_snapshot" {:window_id "w-safari"})]
              (is (= "succeeded" (:status snap)))
              (let [act-fut (future (call-tool app "computer_act" {:action "ax_press" :ref "@sboot7_1:e1"}))]
                (loop [i 0]
                  (when (and (< i 50) (empty? ((:list-approvals svc) app)))
                    (Thread/sleep 10)
                    (recur (inc i))))
                (let [apr (first ((:list-approvals svc) app))]
                  (is (= "w-safari" (get-in apr [:target :window_id])))
                  (is (str/includes? (:summary apr) "Submit"))
                  (is (true? (:can-allow-app apr)))
                  ((:decide-approval! svc) app (:id apr) "approve_once"))
                (is (= "succeeded" (:status (deref act-fut 3000 :timeout)))))))

          (testing "switching policy to :read-only immediately denies pending mutating approvals"
            (let [before-acts (count @dispatched)
                  act-fut (future (call-tool app "computer_act" {:action "ax_press" :ref "@sboot7_1:e1"}))]
              (loop [i 0]
                (when (and (< i 50) (empty? ((:list-approvals svc) app)))
                  (Thread/sleep 10)
                  (recur (inc i))))
              (is (= 1 (count ((:list-approvals svc) app))))
              ((:set-policy! svc) app {:approval-mode "read-only"})
              (let [res (deref act-fut 3000 :timeout)]
                (is (= "failed" (:status res)))
                (is (= "APPROVAL_DENIED" (:error_code res)))
                (is (= before-acts (count @dispatched)))
                (is (empty? ((:list-approvals svc) app))))))

          (testing "tightening app-denylist while approval is pending blocks dispatch even if approved"
            ((:set-policy! svc) app {:approval-mode "ask-mutating" :app-denylist []})
            (let [before-acts (count @dispatched)
                  act-fut (future (call-tool app "computer_act" {:action "ax_press" :ref "@sboot7_1:e1"}))]
              (loop [i 0]
                (when (and (< i 50) (empty? ((:list-approvals svc) app)))
                  (Thread/sleep 10)
                  (recur (inc i))))
              ;; Add Safari to denylist BEFORE user approves the already-open prompt
              ((:set-policy! svc) app {:app-denylist ["com.apple.Safari"]})
              (let [apr (first ((:list-approvals svc) app))]
                ((:decide-approval! svc) app (:id apr) "approve_once"))
              (let [res (deref act-fut 3000 :timeout)]
                (is (= "failed" (:status res)))
                (is (= "POLICY_DENIED" (:error_code res)))
                (is (= before-acts (count @dispatched)) "Tightened denylist must prevent execute-act!"))))

          (testing "press_key sends structured canonical {:key :modifiers} and click sends {:button :count :modifiers}"
            ((:set-policy! svc) app {:approval-mode "allow-session" :app-denylist []})
            (reset! dispatched [])
            (is (= "succeeded" (:status (call-tool app "computer_act" {:action "press_key" :key "Command+Shift+S" :window_id "w-notes"}))))
            (let [pk (last @dispatched)]
              (is (= "s" (:key pk)))
              (is (= ["meta" "shift"] (:modifiers pk))))
            (let [ss (call-tool app "computer_screenshot" {:target "window" :window_id "w-notes"})]
              (is (= "succeeded" (:status ss)))
              (is (= "succeeded" (:status (call-tool app "computer_act"
                                                     {:action "click" :frame_id (:frame_id ss) :x 50 :y 60
                                                      :button "right" :count 2 :modifiers "cmd+shift"}))))
              (let [ck (last @dispatched)]
                (is (= "right" (:button ck)))
                (is (= 2 (:count ck)))
                (is (= ["meta" "shift"] (:modifiers ck))))))
          (finally
            (close!)))))))

(deftest reload-protection-for-computer-use
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value reload-plugin! list-plugins close!] :as app}
            (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
            svc (entrypoint-value :computer-use/service)
            mock (make-mock-driver)
            reloaded (atom [])]
        (try
          (inject-mock! app svc mock)
          ;; Engage kill switch before attempting reload
          ((:kill! svc) app {:reason "Latch test" :source "test"})
          (is (true? (:killed ((:status svc) app))))

          (testing "bulk POST /v1/plugins/reload skips llm/computer-use and preserves kill switch; explicit id rejects 403"
            (let [ctx (assoc app
                             :list-plugins list-plugins
                             :reload-plugin! (fn [id]
                                               (swap! reloaded conj id)
                                               (reload-plugin! id)))
                  bulk-resp (server-req ctx {:method :post :uri "/v1/plugins/reload"
                                             :auth {:scope :admin}
                                             :body {}})
                  single-resp (server-req ctx {:method :post :uri "/v1/plugins/reload"
                                               :auth {:scope :admin}
                                               :body {:id "cordis/plugins/llm/computer-use"}})]
              (is (= 200 (:status bulk-resp)))
              (is (not (some #{"cordis/plugins/llm/computer-use"} @reloaded))
                  "Bulk reload must never reload cordis/plugins/llm/computer-use")
              (is (= 403 (:status single-resp))
                  "Explicit single-id reload of cordis/plugins/llm/computer-use must return 403")
              (is (true? (:killed ((:status svc) app)))
                  "Kill switch state must remain engaged across /v1/plugins/reload")))

          (testing "main.clj, common.clj, and http-server.clj protect computer-use"
            (let [main-src (slurp (io/resource "cordis/main.clj") :encoding "UTF-8")
                  common-src (slurp (io/file h/plugins "llm" "common.clj") :encoding "UTF-8")
                  http-src (slurp (io/file h/plugins "llm" "http-server.clj") :encoding "UTF-8")]
              (is (str/includes? main-src "\"cordis/plugins/llm/computer-use\""))
              (is (str/includes? common-src "\"cordis/plugins/llm/computer-use\""))
              (is (str/includes? http-src ":llm/start-hot-reload-watcher!"))))
          (finally
            (close!)))))))

;; ---- 11. Round-2 Security, Policy, Cache, Focus, Permissions, & Env Scrubbing Regression Tests ----

(deftest round2-policy-helper-bin-persist-and-cache-invalidation
  (h/with-temp-dir
    (fn [dir]
      (let [persist-should-fail? (atom false)
            persisted-writes (atom [])
            mock (make-mock-driver)
            {:keys [entrypoint-value attach! close!] :as app}
            (cu-app dir {:computer-use/enabled? true
                         :computer-use/approval-mode :allow-session
                         :computer-use/helper-bin "/trusted/startup/helper"})
            svc (entrypoint-value :computer-use/service)]
        (try
          (inject-mock! app svc mock)
          (attach! {:target :settings/set!
                    :transform (constantly
                                 (fn [path v]
                                   (if @persist-should-fail?
                                     (throw (ex-info "Disk full while saving settings" {:path path}))
                                     (do (swap! persisted-writes conj [path v]) v))))})

          (testing "runtime policy API rejects helper_bin / helper-bin / :computer-use/helper-bin"
            (doseq [bad-body [{:helper_bin "/tmp/evil"}
                              {:helper-bin "/tmp/evil"}
                              {:computer-use/helper-bin "/tmp/evil"}]]
              (let [r (server-req app {:method :post :uri "/v1/computer-use/policy"
                                       :auth {:scope :admin}
                                       :body bad-body})]
                (is (= 400 (:status r)) (pr-str bad-body)))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"helper_bin"
                                    ((:set-policy! svc) app bad-body))))
            ;; Startup settings helper-bin remains intact; session-overrides cannot override it even directly.
            (is (= "/trusted/startup/helper"
                   (:helper-bin ((:effective-settings policy-mod)
                                 {:computer-use/helper-bin "/trusted/startup/helper"}
                                 {:computer-use/helper-bin "/tmp/injected"})))))

          (testing "persist: true propagates :settings/set! failures explicitly instead of swallowing"
            (reset! persist-should-fail? true)
            (let [r (server-req app {:method :post :uri "/v1/computer-use/policy"
                                     :auth {:scope :admin}
                                     :body {:approval-mode "ask-sensitive" :persist true}})
                  b (json-body r)]
              (is (= 200 (:status r)))
              (is (= "ask-sensitive" (:approval-mode b)) "Session override still applied")
              (is (false? (:persisted b)))
              (is (str/includes? (str (:persist-error b)) "Disk full")))
            (reset! persist-should-fail? false)
            (reset! persisted-writes [])
            (let [r (server-req app {:method :post :uri "/v1/computer-use/policy"
                                     :auth {:scope :admin}
                                     :body {:approval-mode "allow-session" :persist true}})
                  b (json-body r)]
              (is (= 200 (:status r)))
              (is (true? (:persisted b)))
              (is (nil? (:persist-error b)))
              (is (= [[[:computer-use/approval-mode] :allow-session]] @persisted-writes))))

          (testing "capture/app policy changes invalidate frame-cache so computer_zoom cannot crop stale frames"
            (let [ss (call-tool app "computer_screenshot" {:target "display"})
                  fid (:frame_id ss)]
              (is (= "succeeded" (:status ss)))
              ;; Zoom works before policy change
              (is (= "succeeded" (:status (call-tool app "computer_zoom"
                                                     {:frame_id fid :x1 0 :y1 0 :x2 100 :y2 100}))))
              ;; Tighten denylist -> invalidates frame-cache and snapshot-cache
              ((:set-policy! svc) app {:app-denylist ["com.apple.Safari"]})
              (let [zoom-calls-before (count (filter #(= "capture.zoom" (:method %)) @(:calls mock)))
                    stale (call-tool app "computer_zoom" {:frame_id fid :x1 0 :y1 0 :x2 100 :y2 100})]
                (is (= "failed" (:status stale)))
                (is (= "STALE_REF" (:error_code stale)))
                (is (= zoom-calls-before (count (filter #(= "capture.zoom" (:method %)) @(:calls mock))))
                    "Invalidated frame must be rejected before calling capture.zoom on helper"))))
          (finally
            (close!)))))))

(deftest round2-shortcut-meta-canonicalization-and-path-policy-expansion
  (let [eff (:effective-settings policy-mod)
        eval-app (:evaluate-app-policy policy-mod)
        driver-spec (:denylist-spec-for-driver policy-mod)
        parse-chord (:parse-key-chord policy-mod)
        check-key (:check-shortcut-safety policy-mod)]
    (testing "cmd, win, command, meta, super, windows all canonicalize to meta"
      (doseq [spelling ["Cmd+S" "Win+S" "Command+S" "Meta+S" "Super+S" "Windows+S"]]
        (let [p (parse-chord spelling)]
          (is (= #{"meta"} (:modifiers p)) spelling)
          (is (= "meta+s" (:canonical p)) spelling))))

    (testing "cross-spelling destructive shortcut bypasses are blocked when OS is unknown/nil (3-arity fail-safe)"
      (doseq [chord ["cmd+l" "win+l" "meta+l" "super+l" "command+l" "windows+l"
                     "ctrl+win+q" "ctrl+cmd+q" "ctrl+meta+q"
                     "shift+win+q" "shift+cmd+q"
                     "alt+win+escape" "alt+cmd+escape"
                     "cmd+x" "win+x" "cmd+r" "win+r"]]
        (is (false? (:allowed? (check-key chord {:pid 4100 :app_id "com.apple.Notes"} [12345]))) chord))
      (doseq [chord ["Cmd+Q" "Win+Q" "Meta+Q" "Alt+F4"]]
        (is (false? (:allowed? (check-key chord {:pid 12345 :app_id "co.cordis.desktop"} [12345]))) chord))
      (is (true? (:allowed? (check-key "Cmd+S" {:pid 4100 :app_id "com.apple.Notes"} [12345]))))
      (is (true? (:allowed? (check-key "Ctrl+C" {:pid 4100 :app_id "notepad.exe"} [12345])))))

    (testing "OS-scoped shortcut safety: cmd+x/r/l allowed on :macos, blocked on :windows; multi-mod chords stay blocked on both"
      (let [classify (:classify-action policy-mod)
            allow-cfg (eff {:computer-use/enabled? true :computer-use/approval-mode :allow-session} {})
            notes {:pid 4100 :app_id "com.apple.Notes" :focused true}
            notepad {:pid 4100 :app_id "notepad.exe" :focused true}]
        ;; Standard macOS editing/browser shortcuts are allowed on :macos
        (doseq [chord ["cmd+x" "cmd+r" "cmd+l" "Cmd+X" "Cmd+R" "Cmd+L"]]
          (is (true? (:allowed? (check-key chord notes [12345] {:os :macos}))) (str "macos check-key " chord))
          (is (true? (:allowed? (check-key chord notes [12345] :macos))) (str "macos kw check-key " chord))
          (is (= :auto-allow
                 (:decision (classify allow-cfg {:tool-name "computer_act" :action "press_key"
                                                 :target notes :key-chord chord :os :macos
                                                 :killed? false :self-pids [12345]})))
              (str "macos classify " chord)))
        ;; Windows-only single-modifier chords are blocked on :windows regardless of cmd/win spelling
        (doseq [chord ["win+l" "cmd+l" "meta+l" "win+x" "cmd+x" "win+r" "cmd+r"]]
          (is (false? (:allowed? (check-key chord notepad [12345] {:os :windows}))) (str "windows check-key " chord))
          (is (false? (:allowed? (check-key chord notepad [12345] :windows))) (str "windows kw check-key " chord))
          (is (= :deny
                 (:decision (classify allow-cfg {:tool-name "computer_act" :action "press_key"
                                                 :target notepad :key-chord chord :os :windows
                                                 :killed? false :self-pids [12345]})))
              (str "windows classify " chord)))
        ;; macOS + cross-platform multi-modifier blocked chords stay blocked on both :macos and :windows
        (doseq [os [:macos :windows]
                chord ["ctrl+cmd+q" "ctrl+win+q" "shift+cmd+q" "alt+cmd+eject"
                       "ctrl+alt+cmd+eject" "ctrl+cmd+power" "alt+cmd+escape"
                       "ctrl+alt+delete" "ctrl+shift+escape"]]
          (is (false? (:allowed? (check-key chord notes [12345] {:os os}))) (str os " " chord))
          (is (= :deny
                 (:decision (classify allow-cfg {:tool-name "computer_act" :action "press_key"
                                                 :target notes :key-chord chord :os os
                                                 :killed? false :self-pids [12345]})))
              (str os " classify " chord)))))

    (testing "non-wildcard path entries in app-denylist and app-allowlist expand in host and driver spec"
      (let [deny-cfg (eff {:computer-use/enabled? true
                           :computer-use/app-denylist ["C:\\Program Files\\Slack\\slack.exe"
                                                       "com.example.wild*"]} {})
            allow-cfg (eff {:computer-use/enabled? true
                            :computer-use/app-allowlist ["C:\\Windows\\System32\\notepad.exe"
                                                         "com.apple.Notes"]} {})
            deny-spec (driver-spec deny-cfg [123])
            allow-spec (driver-spec allow-cfg [123])]
        (is (= :user-denylist
               (:reason (eval-app deny-cfg {:app_id "slack.exe" :app_name "Slack"} {:mutating? true :self-pids []}))))
        (is (= :user-denylist
               (:reason (eval-app deny-cfg {:app_id "com.tinyspeck.slackmacgap" :app_name "Slack"} {:mutating? false :self-pids []}))))
        (is (= :user-denylist
               (:reason (eval-app deny-cfg {:app_id "com.example.wildhelper" :app_name "Wild"} {:mutating? false :self-pids []}))))
        (is (some #{"slack.exe"} (:denied_ids deny-spec)))
        (is (some #{"slack"} (:denied_ids deny-spec)))
        (is (some #{"com.example.wild*"} (:denied_ids deny-spec)))
        (is (not (some #{"co.cordis.desktop"} (:denied_ids deny-spec)))
            "self_ids must not be mixed into denied_ids")
        (is (some #{"co.cordis.desktop"} (:self_ids deny-spec)))

        (is (true? (:allowed? (eval-app allow-cfg {:app_id "notepad.exe" :app_name "Notepad"} {:mutating? true :self-pids []}))))
        (is (= :not-in-allowlist
               (:reason (eval-app allow-cfg {:app_id "calc.exe" :app_name "Calculator"} {:mutating? true :self-pids []}))))
        (is (some #{"notepad.exe"} (:allowlist allow-spec)))
        (is (some #{"notepad"} (:allowlist allow-spec)))))))

(deftest round3-os-scoped-press-key-end-to-end
  (h/with-temp-dir
    (fn [dir]
      (let [{:keys [entrypoint-value close!] :as app}
            (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
            svc (entrypoint-value :computer-use/service)]
        (try
          (testing "macOS driver allows cmd+x, cmd+r, cmd+l and blocks ctrl+cmd+q / ctrl+win+q"
            (let [mock (make-mock-driver {:hello-result {:os "macos"}})]
              (inject-mock! app svc mock)
              (doseq [chord ["cmd+x" "cmd+r" "cmd+l"]]
                (let [res (call-tool app "computer_act" {:action "press_key" :key chord :window_id "w-notes"})]
                  (is (= "succeeded" (:status res)) (str "macOS press_key " chord))))
              (doseq [chord ["ctrl+cmd+q" "ctrl+win+q"]]
                (let [before (count (filter #(= "input.act" (:method %)) @(:calls mock)))
                      res (call-tool app "computer_act" {:action "press_key" :key chord :window_id "w-notes"})]
                  (is (= "failed" (:status res)) (str "macOS blocked " chord))
                  (is (= "POLICY_DENIED" (:error_code res)) (str "macOS blocked " chord))
                  (is (= before (count (filter #(= "input.act" (:method %)) @(:calls mock)))))))))

          (testing "Windows driver blocks win+l, cmd+l, win+x, cmd+x, win+r, cmd+r before dispatching input.act"
            (let [mock (make-mock-driver {:hello-result {:os "windows"}})]
              (inject-mock! app svc mock)
              (doseq [chord ["win+l" "cmd+l" "win+x" "cmd+x" "win+r" "cmd+r"]]
                (let [before (count (filter #(= "input.act" (:method %)) @(:calls mock)))
                      res (call-tool app "computer_act" {:action "press_key" :key chord :window_id "w-notes"})]
                  (is (= "failed" (:status res)) (str "Windows blocked " chord))
                  (is (= "POLICY_DENIED" (:error_code res)) (str "Windows blocked " chord))
                  (is (= before (count (filter #(= "input.act" (:method %)) @(:calls mock)))))))))
          (finally
            (close!)))))))

(deftest round2-frame-cache-cap-and-window-cache-merge
  (h/with-temp-dir
    (fn [dir]
      (let [wins-atom (atom [{:window_id "w-notes" :pid 4100 :app_name "Notes"
                              :app_id "com.apple.Notes" :title "Meeting Notes"
                              :bounds {:x 100 :y 80 :w 800 :h 600} :display_id "d1"
                              :focused true :minimized false :elevated false}
                             {:window_id "w-safari" :pid 4400 :app_name "Safari"
                              :app_id "com.apple.Safari" :title "Docs"
                              :bounds {:x 120 :y 90 :w 900 :h 700} :display_id "d1"
                              :focused false :minimized false :elevated false}])
            partial-summary (fn [w] (select-keys w [:window_id :pid :app_name :app_id :bounds :display_id]))
            mock (make-mock-driver
                   {:windows-fn #(deref wins-atom)
                    :screenshot-fn (fn [params _]
                                     (let [win (or (first (filter #(= (:window_id %) (:window_id params)) @wins-atom))
                                                   (first @wins-atom))]
                                       {:frame_id (str "fp_" (rand-int 100000))
                                        :target (partial-summary win)
                                        :image_width 800 :image_height 600
                                        :coord_space "image_pixels"
                                        :mime_type "image/png"
                                        :image_base64 tiny-png-b64}))})
            {:keys [entrypoint-value close!] :as app}
            (cu-app dir {:computer-use/enabled? true
                         :computer-use/approval-mode :allow-session})
            svc (entrypoint-value :computer-use/service)]
        (try
          (inject-mock! app svc mock)
          (is (= "succeeded" (:status (call-tool app "computer_list_windows" {}))))
          ;; Frame cache is aligned to 4 entries (matching native helpers): 5th screenshot evicts 1st
          (let [frames (mapv (fn [_] (:frame_id (call-tool app "computer_screenshot" {:target "window" :window_id "w-notes"})))
                             (range 5))
                evicted (call-tool app "computer_zoom" {:frame_id (first frames) :x1 0 :y1 0 :x2 100 :y2 100})
                kept (call-tool app "computer_zoom" {:frame_id (last frames) :x1 0 :y1 0 :x2 100 :y2 100})]
            (is (= "STALE_REF" (:error_code evicted)) "5th screenshot must evict 1st from 4-frame cache")
            (is (= "succeeded" (:status kept)) "Most recent frame stays zoomable"))
          (finally
            (close!)))))))

(deftest round2-permissions-prompt-options-conditional-recycle-and-stale-driver-guard
  (h/with-temp-dir
    (fn [dir]
      (let [prompt-params-seen (atom [])
            prompt-result (atom {:accessibility false :screen_recording false :prompted true})
            hello-perms (atom {:accessibility false :screen_recording false})
            mock (make-mock-driver
                   {:hello-result {:os "macos" :permissions {:accessibility false :screen_recording false}}
                    :perms-prompt-fn (fn [params _]
                                       (swap! prompt-params-seen conj params)
                                       @prompt-result)})
            {:keys [entrypoint-value close!] :as app}
            (cu-app dir {:computer-use/enabled? false})
            svc (entrypoint-value :computer-use/service)]
        (try
          (inject-mock! app svc mock)

          (testing "POST /v1/computer-use/permissions/prompt forwards options and does not kill helper when still false"
            (let [r (server-req app {:method :post :uri "/v1/computer-use/permissions/prompt"
                                     :auth {:scope :admin}
                                     :body {:accessibility true :screen_recording false}})
                  b (json-body r)]
              (is (= 200 (:status r)))
              (is (= [{:accessibility true :screen_recording false}] @prompt-params-seen))
              (is (false? (get-in b [:permissions :accessibility])))
              (is (= 0 @(:closed-count mock))
                  "Must NOT tear down macOS helper when permissions did not transition false -> true")
              (is (true? (get-in ((:status svc) app) [:driver :running]))
                  "Live helper monitor must stay running during async System Settings grant"))
            ;; Non-boolean option rejected with 400
            (is (= 400 (:status (server-req app {:method :post :uri "/v1/computer-use/permissions/prompt"
                                                 :auth {:scope :admin}
                                                 :body {:accessibility "yes"}})))))

          (testing "request-permissions! recycles helper only when permissions transition false -> true"
            (reset! prompt-result {:accessibility true :screen_recording false :prompted true})
            (let [before-closed @(:closed-count mock)]
              ((:request-permissions! svc) app {:accessibility true})
              (is (= (inc before-closed) @(:closed-count mock))
                  "macOS helper must recycle when accessibility transitions false -> true"))
            ;; Once true -> true, prompting again does NOT unnecessarily recycle
            ((:set-policy! svc) app {:enabled true})
            (reset! prompt-result {:accessibility true :screen_recording true :prompted false})
            (let [r1 (server-req app {:method :post :uri "/v1/computer-use/permissions/prompt"
                                      :auth {:scope :admin}
                                      :body {}})
                  _ (is (= 200 (:status r1)))
                  ;; Ensure driver is live and permissions are both true
                  _ (call-tool app "computer_list_windows" {})
                  before-closed @(:closed-count mock)
                  r2 (server-req app {:method :post :uri "/v1/computer-use/permissions/prompt"
                                      :auth {:scope :admin}
                                      :body {}})]
              (is (= 200 (:status r2)))
              (is (= before-closed @(:closed-count mock))
                  "Already-granted permissions must not unnecessarily tear down live helper")))

          (testing "stale event.permissions_changed from previous driver cannot kill newly respawned driver"
            (let [mock2 (make-mock-driver
                          {:hello-result {:os "macos" :permissions {:accessibility false :screen_recording true}}})]
              (inject-mock! app svc mock2)
              (is (= "succeeded" (:status (call-tool app "computer_list_windows" {}))))
              (let [drv1 @(:last-client mock2)]
                ;; Disable and re-enable to recycle driver so drv2 becomes active
                ((:set-policy! svc) app {:enabled false})
                ((:set-policy! svc) app {:enabled true})
                (is (= "succeeded" (:status (call-tool app "computer_list_windows" {}))))
                (let [drv2 @(:last-client mock2)
                      closed-before @(:closed-count mock2)]
                  (is (not (identical? drv1 drv2)))
                  (is (true? ((:alive? drv2))))
                  ;; Emit late permissions_changed from stale drv1
                  ((:notify! drv1) "event.permissions_changed" {:accessibility true :screen_recording true})
                  (Thread/sleep 80)
                  (is (true? ((:alive? drv2))) "Stale event from drv1 must NOT kill drv2")
                  (is (= closed-before @(:closed-count mock2)))
                  (is (false? (get-in ((:status svc) app) [:permissions :accessibility]))
                      "Stale event from drv1 must NOT overwrite drv2 permissions")))))
          (finally
            (close!)))))))

(deftest round2-helper-env-scrubbing
  (let [sanitize (:sanitize-helper-env driver-mod)]
    (testing "sanitize-helper-env keeps allowlisted OS vars and scrubs secrets/tokens"
      (let [inherited {"PATH" "/usr/bin:/bin"
                       "HOME" "/Users/alice"
                       "USER" "alice"
                       "TMPDIR" "/tmp"
                       "LANG" "en_US.UTF-8"
                       "LC_ALL" "en_US.UTF-8"
                       "XDG_RUNTIME_DIR" "/run/user/1000"
                       "SystemRoot" "C:\\Windows"
                       "ProgramFiles(x86)" "C:\\Program Files (x86)"
                       "OPENROUTER_API_KEY" "sk-or-secret"
                       "OPENAI_API_KEY" "sk-openai-secret"
                       "ANTHROPIC_API_KEY" "sk-ant-secret"
                       "CORDIS_SERVER_TOKEN" "tok-server-secret"
                       "CORDIS_DESKTOP_TOKEN" "tok-desktop-secret"
                       "CORDIS_CU_HELPER_BIN" "/tmp/evil"
                       "AWS_SECRET_ACCESS_KEY" "aws-secret"}
            cleaned (sanitize inherited {:parent-pid 4242})]
        (is (= "/usr/bin:/bin" (get cleaned "PATH")))
        (is (= "/Users/alice" (get cleaned "HOME")))
        (is (= "en_US.UTF-8" (get cleaned "LC_ALL")))
        (is (= "/run/user/1000" (get cleaned "XDG_RUNTIME_DIR")))
        (is (= "C:\\Windows" (get cleaned "SystemRoot")))
        (is (= "C:\\Program Files (x86)" (get cleaned "ProgramFiles(x86)")))
        (is (= "4242" (get cleaned "CORDIS_CU_PARENT_PID")))
        (doseq [secret ["OPENROUTER_API_KEY" "OPENAI_API_KEY" "ANTHROPIC_API_KEY"
                        "CORDIS_SERVER_TOKEN" "CORDIS_DESKTOP_TOKEN"
                        "CORDIS_CU_HELPER_BIN" "AWS_SECRET_ACCESS_KEY"]]
          (is (not (contains? cleaned secret)) (str "Must scrub " secret)))))

    (testing "spawn-native-process! spawns child with scrubbed allowlisted environment"
      (let [env-bin (io/file "/usr/bin/env")]
        (when (and (.isFile env-bin) (.canExecute env-bin))
          (let [proc ((:spawn-native-process! driver-mod)
                      (.getAbsolutePath env-bin)
                      {:parent-pid 98765})]
            (try
              (let [out (slurp (:stdout proc) :encoding "UTF-8")
                    lines (remove str/blank? (str/split-lines out))
                    env-map (into {} (keep (fn [line]
                                             (let [idx (.indexOf ^String line (int \=))]
                                               (when (pos? idx)
                                                 [(subs line 0 idx) (subs line (inc idx))])))
                                           lines))]
                (is (= "98765" (get env-map "CORDIS_CU_PARENT_PID")))
                (doseq [secret ["OPENROUTER_API_KEY" "OPENAI_API_KEY" "CORDIS_SERVER_TOKEN"
                                "CORDIS_DESKTOP_TOKEN" "CORDIS_CU_HELPER_BIN"]]
                  (is (not (contains? env-map secret)) (str "Child process must not inherit " secret)))
                (doseq [k (keys env-map)]
                  (let [u (str/upper-case k)]
                    (is (or (contains? #{"PATH" "HOME" "USER" "LOGNAME" "TMPDIR" "TMP" "TEMP" "LANG" "DISPLAY"
                                         "SYSTEMROOT" "WINDIR" "USERPROFILE" "APPDATA" "LOCALAPPDATA"
                                         "PROGRAMFILES" "PROGRAMFILES(X86)" "PROGRAMDATA"
                                         "COMSPEC" "PATHEXT" "OS" "COMPUTERNAME" "USERNAME"
                                         "HOMEDRIVE" "HOMEPATH" "NUMBER_OF_PROCESSORS" "PROCESSOR_ARCHITECTURE"
                                         "CORDIS_CU_PARENT_PID"}
                                       u)
                            (str/starts-with? u "LC_")
                            (str/starts-with? u "XDG_"))
                        (str "Unexpected inherited env var in helper child: " k)))))
              (finally
                ((:destroy! proc))))))))))

;; ---- 12. Audit Regression Tests (Subset Shortcuts & Oversized Stderr Drain) ----

(deftest audit-subset-destructive-shortcuts-and-extra-modifiers
  (let [check-key (:check-shortcut-safety policy-mod)
        notes {:pid 4100 :app_id "com.apple.Notes"}
        notepad {:pid 4100 :app_id "notepad.exe"}
        self-mac {:pid 12345 :app_id "co.cordis.desktop"}
        self-win {:pid 12345 :app_id "cordis.exe"}]
    (testing "extra modifiers cannot bypass macOS / cross-platform destructive shortcuts"
      (doseq [os [:macos :windows nil]
              chord ["alt+meta+shift+q" "opt+cmd+shift+q" "ctrl+meta+shift+q"
                     "alt+ctrl+meta+q" "alt+ctrl+meta+shift+q"
                     "alt+meta+shift+escape" "ctrl+alt+meta+escape" "alt+ctrl+meta+shift+escape"
                     "ctrl+alt+shift+delete" "ctrl+alt+meta+delete"
                     "ctrl+alt+shift+escape" "ctrl+meta+shift+escape"
                     "alt+meta+shift+eject" "ctrl+alt+meta+power" "ctrl+meta+shift+power"]]
        (is (false? (:allowed? (check-key chord notes [12345] {:os os})))
            (str "Expected blocked on os=" os " chord=" chord))))

    (testing "extra modifiers cannot bypass Windows-only Win+L/X/R on :windows or nil OS"
      (doseq [os [:windows nil]
              chord ["win+shift+l" "win+ctrl+l" "win+alt+l"
                     "win+shift+r" "win+ctrl+r" "win+alt+r"
                     "win+shift+x" "win+ctrl+x" "win+alt+x"]]
        (is (false? (:allowed? (check-key chord notepad [12345] {:os os})))
            (str "Expected blocked on os=" os " chord=" chord))))

    (testing "self-target quit chords blocked even with extra modifiers"
      (doseq [[target chord] [[self-mac "alt+meta+q"]
                              [self-mac "opt+cmd+q"]
                              [self-mac "ctrl+meta+q"]
                              [self-mac "meta+shift+q"]
                              [self-win "alt+shift+f4"]
                              [self-win "ctrl+alt+f4"]
                              [self-win "alt+meta+f4"]]]
        (is (false? (:allowed? (check-key chord target [12345] {:os :macos})))
            (str "Self-quit must be blocked: " chord))
        (is (false? (:allowed? (check-key chord target [12345] {:os :windows})))
            (str "Self-quit must be blocked on windows: " chord))))

    (testing "benign shortcuts remain allowed on their target OS"
      (doseq [chord ["cmd+q" "cmd+shift+r" "cmd+shift+l" "cmd+shift+x" "cmd+shift+s" "cmd+s"]]
        (is (true? (:allowed? (check-key chord notes [12345] {:os :macos})))
            (str "Benign macOS chord must remain allowed: " chord)))
      (doseq [chord ["alt+f4" "ctrl+s" "ctrl+shift+c" "ctrl+shift+t"]]
        (is (true? (:allowed? (check-key chord notepad [12345] {:os :windows})))
            (str "Benign Windows chord must remain allowed: " chord)))))

  (testing "end-to-end computer_act blocks alt+meta+shift+q and alt+meta+shift+escape before driver dispatch"
    (h/with-temp-dir
      (fn [dir]
        (let [{:keys [entrypoint-value close!] :as app}
              (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
              svc (entrypoint-value :computer-use/service)
              mock (make-mock-driver {:hello-result {:os "macos"}})]
          (try
            (inject-mock! app svc mock)
            (doseq [chord ["alt+meta+shift+q" "alt+meta+shift+escape" "ctrl+meta+shift+q"]]
              (let [before (count (filter #(= "input.act" (:method %)) @(:calls mock)))
                    res (call-tool app "computer_act" {:action "press_key" :key chord :window_id "w-notes"})]
                (is (= "failed" (:status res)) chord)
                (is (= "POLICY_DENIED" (:error_code res)) chord)
                (is (= before (count (filter #(= "input.act" (:method %)) @(:calls mock)))) chord)))
            (finally
              (close!))))))))

(deftest audit-oversized-stderr-line-drains-without-deadlock
  (testing "a >64 KiB single stderr line is truncated cleanly and does not kill stderr drain or deadlock RPC"
    (let [client->helper-in (PipedInputStream.)
          client->helper-out (PipedOutputStream. client->helper-in)
          helper->client-in (PipedInputStream.)
          helper->client-out (PipedOutputStream. helper->client-in)
          err-in (PipedInputStream. 4096) ; small pipe buffer so un-drained stderr would immediately block!
          err-out (PipedOutputStream. err-in)
          stderr-lines (atom [])
          read-json #(json/read-str % :key-fn keyword)
          write-json #(json/write-str %)
          client ((:start-stdio-client protocol-mod)
                  {:stdin client->helper-out
                   :stdout helper->client-in
                   :stderr err-in
                   :pid 8888
                   :alive? (constantly true)
                   :destroy! (fn []
                               (try (.close client->helper-out) (catch Throwable _))
                               (try (.close helper->client-out) (catch Throwable _))
                               (try (.close err-out) (catch Throwable _)))}
                  {:read-json read-json
                   :write-json write-json
                   :on-stderr #(swap! stderr-lines conj %)})
          helper-thread
          (future
            (with-open [rdr (io/reader client->helper-in :encoding "UTF-8")
                        wtr (io/writer helper->client-out :encoding "UTF-8")
                        ewtr (io/writer err-out :encoding "UTF-8")]
              (doseq [line (line-seq rdr)]
                (let [req (read-json line)]
                  (case (:method req)
                    "driver.hello"
                    (do
                      ;; Emit a 200 KiB single stderr line (>> 64 KiB cap and >> 4 KiB pipe buffer),
                      ;; followed by a normal line, BEFORE answering the RPC call.
                      (.write ewtr (str (apply str (repeat 204800 "X")) "\n"))
                      (.write ewtr "stderr-still-alive\n")
                      (.flush ewtr)
                      (.write wtr (str (write-json {:jsonrpc "2.0" :id (:id req)
                                                    :result {:protocol_version 1}}) "\n"))
                      (.flush wtr))
                    "windows.list"
                    (do
                      (.write ewtr "after-second-rpc\n")
                      (.flush ewtr)
                      (.write wtr (str (write-json {:jsonrpc "2.0" :id (:id req)
                                                    :result {:windows []}}) "\n"))
                      (.flush wtr)))))))]
      (try
        (let [hello ((:call! client) "driver.hello" {:protocol_version 1} {:timeout-ms 4000})
              wins ((:call! client) "windows.list" {} {:timeout-ms 4000})]
          (is (true? (:ok? hello)) "Helper must not deadlock after writing >64 KiB stderr line")
          (is (true? (:ok? wins)) "Subsequent RPC calls must continue succeeding")
          (is (true? ((:alive? client))))
          ;; Wait briefly for stderr thread to deliver the trailing lines
          (loop [i 0]
            (when (and (< i 50) (< (count @stderr-lines) 3))
              (Thread/sleep 10)
              (recur (inc i))))
          (let [lines @stderr-lines]
            (is (>= (count lines) 3) (str "Expected truncated line + 2 follow-up lines, got " (count lines)))
            (is (str/ends-with? (first lines) " [truncated]"))
            (is (<= (count (first lines)) (+ 65536 (count " [truncated]"))))
            (is (some #{"stderr-still-alive"} lines) "Stderr reader thread must survive oversized line")
            (is (some #{"after-second-rpc"} lines) "Stderr reader thread must keep draining")))
        (finally
          ((:close! client))
          (deref helper-thread 2000 nil))))))

;; ---- 13. Platform Audit P0/P1 Regression Tests ----

(deftest platform-audit-p0-gate-before-discovery-protocol-teardown-and-strict-targets
  (testing "P0-1: retained tool invokers denied by kill/disable perform ZERO driver spawns and ZERO window enumerations"
    (h/with-temp-dir
      (fn [dir]
        (let [mock (make-mock-driver)
              {:keys [entrypoint-value close!] :as app}
              (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
              svc (entrypoint-value :computer-use/service)]
          (try
            (inject-mock! app svc mock)
            ;; Capture retained tool invokers while enabled (before any driver spawn).
            (let [tools ((get-in (entrypoint-value :chat/extensions) [:computer-use :tools])
                         (assoc app :chat/image-input? (delay true)))
                  invoke-retained (fn [tool-name argv]
                                    ((get-in tools [tool-name :invoke-with-context!])
                                     {:context app :store nil :run-id "r-p0-1" :origin-thread-id "t-p0-1"}
                                     argv
                                     (constantly false)))]
              ;; Engage kill switch BEFORE spawning helper
              ((:kill! svc) app {:reason "Stop everything" :source "test"})
              (is (= 0 @(:spawn-count mock)))
              (doseq [[tname argv] [["computer_snapshot" ["" "true" "8" "150" ""]]
                                    ["computer_screenshot" ["frontmost" "" "" "1280" "false"]]
                                    ["computer_act" ["type_text" "hello" ""]]
                                    ["computer_act" ["focus_window" "w-notes"]]]]
                (let [res (invoke-retained tname argv)]
                  (is (= "failed" (:status res)) tname)
                  (is (= "KILLED" (:error_code res)) tname)))
              (is (= 0 @(:spawn-count mock)) "Killed host MUST NOT spawn driver")
              (is (empty? @(:calls mock)) "Killed host MUST NOT enumerate windows")

              ;; Reset kill, then disable computer-use; retained handles must still do zero spawns/calls
              ((:reset-kill! svc) app)
              ((:set-policy! svc) app {:enabled false})
              (doseq [[tname argv] [["computer_snapshot" ["" "true" "8" "150" ""]]
                                    ["computer_screenshot" ["frontmost" "" "" "1280" "false"]]
                                    ["computer_act" ["type_text" "hello" ""]]]]
                (let [res (invoke-retained tname argv)]
                  (is (= "failed" (:status res)) tname)
                  (is (= "POLICY_DENIED" (:error_code res)) tname)))
              (is (= 0 @(:spawn-count mock)) "Disabled host MUST NOT spawn driver")
              (is (empty? @(:calls mock)) "Disabled host MUST NOT enumerate windows"))
            (finally
              (close!)))))))

  (testing "P0-3: oversized stdout frame terminates live transport (destroy! + stream close) and concurrent close! destroys once"
    (let [client->helper-in (PipedInputStream.)
          client->helper-out (PipedOutputStream. client->helper-in)
          helper->client-in (PipedInputStream.)
          helper->client-out (PipedOutputStream. helper->client-in)
          err-in (PipedInputStream.)
          err-out (PipedOutputStream. err-in)
          destroy-count (atom 0)
          on-close-reasons (atom [])
          close-done (promise)
          read-json #(json/read-str % :key-fn keyword)
          write-json #(json/write-str %)
          client ((:start-stdio-client protocol-mod)
                  {:stdin client->helper-out
                   :stdout helper->client-in
                   :stderr err-in
                   :pid 9999
                   :alive? (constantly true)
                   :destroy! (fn []
                               (swap! destroy-count inc)
                               (try (.close client->helper-out) (catch Throwable _))
                               (try (.close helper->client-out) (catch Throwable _))
                               (try (.close err-out) (catch Throwable _)))}
                  {:read-json read-json
                   :write-json write-json
                   :on-close (fn [reason]
                               (swap! on-close-reasons conj reason)
                               (deliver close-done reason))})
          helper-thread
          (future
            (try
              (with-open [rdr (io/reader client->helper-in :encoding "UTF-8")
                          wtr (io/writer helper->client-out :encoding "UTF-8")]
                (when-let [_ (.readLine rdr)]
                  ;; Emit > 8 MiB single stdout frame to trigger :frame-too-large on reader thread
                  (let [chunk (apply str (repeat 65536 "A"))]
                    (dotimes [_ 135]
                      (.write wtr chunk))
                    (.write wtr "\n")
                    (.flush wtr))))
              (catch Throwable _ nil)))]
      (try
        (let [res ((:call! client) "driver.hello" {:protocol_version 1} {:timeout-ms 4000})]
          (is (false? (:ok? res)))
          (is (= "DRIVER_CLOSED" (:error_code res)))
          ;; Await on-close completion independently of caller promise delivery
          (is (string? (deref close-done 3000 :timeout)))
          (is (false? ((:alive? client))))
          (is (= 1 @destroy-count) "Reader failure MUST destroy live transport exactly once")
          (is (= 1 (count @on-close-reasons)))
          ;; Concurrent extra close! calls must be idempotent no-ops
          (let [f1 (future ((:close! client) "dup-1"))
                f2 (future ((:close! client) "dup-2"))]
            (deref f1 1000 nil)
            (deref f2 1000 nil)
            (is (= 1 @destroy-count) "Subsequent close! calls must not double-destroy")))
        (finally
          ((:close! client))
          (deref helper-thread 2000 nil)))))

  (testing "P1: blocked RPC write triggers autonomous write timeout and force-destroys transport"
    (let [write-blocked (promise)
          unblock-write (promise)
          force-destroyed (atom 0)
          blocking-out (proxy [java.io.OutputStream] []
                         (write
                           ([b] (deliver write-blocked true) (deref unblock-write 3000 nil) (throw (java.io.IOException. "pipe closed")))
                           ([b off len] (deliver write-blocked true) (deref unblock-write 3000 nil) (throw (java.io.IOException. "pipe closed")))))
          in-pipe (PipedInputStream.)
          in-out (PipedOutputStream. in-pipe)
          read-json #(json/read-str % :key-fn keyword)
          write-json #(json/write-str %)
          client ((:start-stdio-client protocol-mod)
                  {:stdin blocking-out
                   :stdout in-pipe
                   :stderr nil
                   :pid 9998
                   :alive? (constantly true)
                   :destroy-forcibly! (fn []
                                        (swap! force-destroyed inc)
                                        (deliver unblock-write true)
                                        (try (.close in-out) (catch Throwable _)))
                   :destroy! (fn []
                               (deliver unblock-write true)
                               (try (.close in-out) (catch Throwable _)))}
                  {:read-json read-json :write-json write-json})]
      (try
        (let [res ((:call! client) "driver.hello" {:protocol_version 1} {:timeout-ms 100})]
          (is (true? (deref write-blocked 1000 false)))
          (is (false? (:ok? res)))
          (is (= "TIMEOUT" (:error_code res)))
          (is (= 1 @force-destroyed) "Blocked write timeout must invoke destroy-forcibly! directly")
          (is (false? ((:alive? client)))))
        (finally
          (deliver unblock-write true)
          ((:close! client))))))

  (testing "P0: mid-discovery policy tightening prevents stale auto-allow dispatch and focus_window binds :pid"
    (h/with-temp-dir
      (fn [dir]
        (let [disc-started (promise)
              disc-release (promise)
              dispatched (atom [])
              mock (make-mock-driver
                     {:windows-fn (fn []
                                    (deliver disc-started true)
                                    (deref disc-release 3000 nil)
                                    [{:window_id "w-notes" :pid 4242 :app_name "Notes"
                                      :app_id "com.apple.Notes" :title "Notes" :focused true}])
                      :act-fn (fn [p _] (swap! dispatched conj p) {:executed true})})
              {:keys [entrypoint-value close!] :as app}
              (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
              svc (entrypoint-value :computer-use/service)]
          (try
            (inject-mock! app svc mock)
            ;; Trigger computer_act while in :allow-session; tighten to :read-only mid-discovery!
            (let [act-fut (future (call-tool app "computer_act" {:action "type_text" :text "sneaky"}))]
              (is (true? (deref disc-started 3000 false)))
              ((:set-policy! svc) app {:approval-mode "read-only"})
              (deliver disc-release true)
              (let [res (deref act-fut 3000 :timeout)]
                (is (= "failed" (:status res)))
                (is (= "POLICY_DENIED" (:error_code res)))
                (is (empty? @dispatched) "Tightening to :read-only mid-discovery MUST block dispatch")))

            ;; Switch back to :allow-session and verify focus_window binds target :pid
            ((:set-policy! svc) app {:approval-mode "allow-session"})
            (let [res (call-tool app "computer_act" {:action "focus_window" :window_id "w-notes"})]
              (is (= "succeeded" (:status res)))
              (is (= 4242 (:pid (last @dispatched))) "focus_window MUST bind target window :pid"))
            (finally
              (close!)))))))

  (testing "P1: closing plugin before first driver spawn settles approvals even with an active blocking listener (0 quarantined resources)"
    (h/with-temp-dir
      (fn [dir]
        (let [mock (make-mock-driver)
              {:keys [entrypoint-value close!] :as app}
              (cu-app dir {:computer-use/enabled? true
                           :computer-use/approval-mode :ask-every-action
                           :computer-use/approval-timeout-ms 10000})
              svc (entrypoint-value :computer-use/service)
              apr-seen (promise)
              listener-interrupted (promise)
              _ ((:register-approval-listener! svc)
                 (fn [a]
                   (deliver apr-seen a)
                   (try
                     (Thread/sleep 30000)
                     (catch InterruptedException _
                       (deliver listener-interrupted true)))))]
          (inject-mock! app svc mock)
          (let [wait-fut (future (call-tool app "computer_act" {:action "wait" :ms 50}))]
            (is (some? (deref apr-seen 3000 nil)) "Approval prompt should open before first driver spawn")
            (is (= 0 @(:spawn-count mock)) "wait approval must not have spawned any driver")
            ;; Close plugin while approval listener is actively BLOCKED and no driver ever spawned
            (let [close-summary (close!)
                  res (deref wait-fut 3000 :timeout)]
              (is (map? res) "Closing plugin must unblock pending approval despite blocking listener")
              (is (= "failed" (:status res)))
              (is (true? (deref listener-interrupted 2000 false)) "Teardown must interrupt blocked listener")
              (is (empty? (:quarantined close-summary))
                  (str "Plugin close must finish with 0 quarantined resources, got: " close-summary))
              (is (= 0 @(:spawn-count mock)))))))))

  (testing "P0: synchronous computer_use.status subscriber tightening policy during startup prevents stale dispatch"
    (h/with-temp-dir
      (fn [dir]
        (let [dispatched (atom [])
              mock (make-mock-driver
                     {:hello-result {:permissions {:accessibility false :screen_recording true :uipi_integrity "medium"}}
                      :act-fn (fn [p _] (swap! dispatched conj p) {:executed true})})
              {:keys [entrypoint-value close!] :as app}
              (cu-app dir {:computer-use/enabled? true
                           :computer-use/approval-mode :allow-session
                           :computer-use/approval-timeout-ms 100})
              svc (entrypoint-value :computer-use/service)
              events-bus (entrypoint-value :harness/events)
              tightened? (atom false)]
          (inject-mock! app svc mock)
          (let [unsub! ((:subscribe events-bus)
                        {:on-event (fn [ev]
                                     (when (and (= "computer_use.status" (:type ev))
                                                (compare-and-set! tightened? false true))
                                       ((:set-policy! svc) app {:approval-mode "ask-mutating"})))})]
            (try
              ;; launch_app skips window discovery and triggers first driver spawn in call-driver!
              ;; hello reports missing accessibility -> ensure-driver! publishes computer_use.status
              ;; synchronously -> subscriber tightens from :allow-session to :ask-mutating
              ;; BEFORE input.act dispatches -> must require approval (timeout, 0 dispatches)!
              (let [res (call-tool app "computer_act" {:action "launch_app" :app "com.apple.Notes"})]
                (is (true? @tightened?) "Startup status subscriber must have fired")
                (is (= "failed" (:status res)))
                (is (= "APPROVAL_TIMEOUT" (:error_code res)))
                (is (empty? @dispatched) "Tightening to :ask-mutating in startup status subscriber MUST block auto-dispatch"))
              (finally
                (unsub!)
                (close!))))))))

  (testing "P0-4: computer_act rejects unknown/evicted refs & frames with STALE_REF and empty window targets with WINDOW_UNAVAILABLE"
    (h/with-temp-dir
      (fn [dir]
        (let [windows-atom (atom [])
              dispatched (atom [])
              mock (make-mock-driver
                     {:windows-fn #(deref windows-atom)
                      :act-fn (fn [p _] (swap! dispatched conj p) {:executed true})})
              {:keys [entrypoint-value close!] :as app}
              (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
              svc (entrypoint-value :computer-use/service)]
          (try
            (inject-mock! app svc mock)
            ;; Unknown AX ref -> STALE_REF without calling input.act
            (let [r1 (call-tool app "computer_act" {:action "ax_press" :ref "@s99:e1"})]
              (is (= "failed" (:status r1)))
              (is (= "STALE_REF" (:error_code r1))))
            ;; Unknown frame_id -> STALE_REF without calling input.act
            (let [r2 (call-tool app "computer_act" {:action "click" :frame_id "f-missing" :x 10 :y 10})]
              (is (= "failed" (:status r2)))
              (is (= "STALE_REF" (:error_code r2))))
            ;; Empty windows list for type_text -> WINDOW_UNAVAILABLE (never unbound input.act)
            (let [r3 (call-tool app "computer_act" {:action "type_text" :text "secret"})]
              (is (= "failed" (:status r3)))
              (is (= "WINDOW_UNAVAILABLE" (:error_code r3))))
            (is (empty? @dispatched) "None of the invalid/unresolved actions may reach input.act")
            (finally
              (close!)))))))

  (testing "P1-2 / Missed P1: concurrent policy updates converge helper to winning policy WITHOUT a final serial setter"
    (h/with-temp-dir
      (fn [dir]
        (let [configured-specs (atom [])
              mock (make-mock-driver
                     {:configure-fn (fn [params _]
                                      (swap! configured-specs conj params)
                                      {:configured true})})
              {:keys [entrypoint-value close!] :as app}
              (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
              svc (entrypoint-value :computer-use/service)]
          (try
            (inject-mock! app svc mock)
            ;; Spawn driver
            (is (= "succeeded" (:status (call-tool app "computer_list_windows" {}))))
            ;; Fire concurrent policy updates and assert convergence BEFORE any serial setter!
            (let [futs (mapv (fn [i]
                               (future ((:set-policy! svc) app {:app-denylist [(str "com.example.app" i)]})))
                             (range 6))]
              (doseq [f futs] (deref f 3000 :timeout))
              (let [winning-denylist (:app-denylist ((:status svc) app))
                    last-sent (last @configured-specs)]
                (is (= 1 (count winning-denylist)))
                (is (every? (set (:denied_ids last-sent)) winning-denylist)
                    (str "Driver MUST converge to winning concurrent policy " winning-denylist
                         " without a final serial setter, last-sent=" (:denied_ids last-sent)))))
            (finally
              (close!))))))))

;; ---- 12. Round-2 Refactoring & Security Regression Tests ----

(deftest r2-computer-use-regressions
  (testing "Zero-alloc validate-basic-base64-len matches java.util.Base64/getDecoder across edge cases"
    (let [validate-len (:validate-basic-base64-len tools-mod)
          extract-url (:extract-image-url tools-mod)
          dec (Base64/getDecoder)
          cases [""
                 "="
                 "=="
                 "==="
                 "===="
                 "A"
                 "A="
                 "A=="
                 "A==="
                 "AB"
                 "AB="
                 "AB=="
                 "AB==="
                 "ABC"
                 "ABC="
                 "ABC=="
                 "ABCD"
                 "ABCD="
                 "ABCD=="
                 "AB==ABCD"
                 "AB CD"
                 "AB\nCD"
                 "AB\r\n"
                 "AB-C"
                 "AB_C"
                 "AB+/"
                 "////"
                 "++++"
                 "QQ"
                 "QQ=="
                 "QUI"
                 "QUI="
                 "QUJD"
                 "Z==="
                 "/////"
                 "//////="
                 "//////=="
                 tiny-png-b64]]
      (doseq [s cases]
        (let [java-len (try (long (alength (.decode dec ^String s)))
                            (catch IllegalArgumentException _ nil))
              our-len (validate-len s)]
          (is (= java-len our-len)
              (str "Mismatch for input " (pr-str s) ": java=" java-len " ours=" our-len))))
      (is (= (str "data:image/png;base64," tiny-png-b64)
             (extract-url {:image_base64 tiny-png-b64 :mime_type "image/png"})))
      (is (= "DRIVER_ERROR"
             (try (extract-url {:image_base64 "AB=C"}) nil
                  (catch clojure.lang.ExceptionInfo e (:error_code (ex-data e))))))
      (is (= "IMAGE_TOO_LARGE"
             (try (extract-url {:image_base64 (apply str (repeat (+ (* 4 1024 1024 4) 16) "A"))}) nil
                  (catch clojure.lang.ExceptionInfo e (:error_code (ex-data e))))))))

  (testing "Delayed permissions.status reply must not clobber a newer event.permissions_changed notification"
    (h/with-temp-dir
      (fn [dir]
        (let [in-perms-status (promise)
              release-perms-status (promise)
              mock (make-mock-driver
                     {:hello-result {:permissions {:accessibility true :screen_recording true}}
                      :permissions-fn (fn [_ {:keys [notify!]}]
                                        ;; First notify newer state while this RPC is in flight, then return stale value
                                        (deliver in-perms-status notify!)
                                        @release-perms-status
                                        {:accessibility true :screen_recording true})})
              {:keys [entrypoint-value close!] :as app}
              (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
              svc (entrypoint-value :computer-use/service)]
          (try
            (inject-mock! app svc mock)
            ;; Spawn driver first
            (is (= "succeeded" (:status (call-tool app "computer_list_windows" {}))))
            (let [status-fut (future (call-tool app "computer_status" {}))
                  notify! (deref in-perms-status 3000 nil)]
              (is (fn? notify!) "permissions.status RPC should be in-flight")
              ;; Fire newer event.permissions_changed notification while permissions.status is still blocked
              (notify! "event.permissions_changed" {:accessibility false :screen_recording true})
              ;; Give notif-executor a brief beat to process the notification
              (Thread/sleep 80)
              (deliver release-perms-status true)
              (is (= "succeeded" (:status (deref status-fut 3000 :timeout))))
              ;; Newer notification (:accessibility false) MUST win over stale delayed reply (:accessibility true)!
              (is (false? (get-in ((:status svc) app) [:permissions :accessibility]))
                  "Delayed permissions.status reply must not overwrite newer event.permissions_changed"))
            (finally
              (close!)))))))

  (testing "Stopped-driver last-permissions distinguishes empty {} from nil"
    (h/with-temp-dir
      (fn [dir]
        (let [mock (make-mock-driver {:hello-result {:permissions {}}})
              {:keys [entrypoint-value close!] :as app}
              (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
              svc (entrypoint-value :computer-use/service)]
          (try
            (inject-mock! app svc mock)
            ;; Before any driver starts, last-permissions is nil so status returns nil-placeholder map
            (is (= {:accessibility nil :screen_recording nil :uipi_integrity nil}
                   (:permissions ((:status svc) app))))
            ;; Spawn driver with empty permissions map {}, then stop driver (disable policy)
            (is (= "succeeded" (:status (call-tool app "computer_list_windows" {}))))
            (is (= {} (:permissions ((:status svc) app))))
            ((:set-policy! svc) app {:enabled? false})
            ;; After driver stops, cached empty map {} is preserved (not coerced to nil placeholder)
            (is (= {} (:permissions ((:status svc) app))))
            (finally
              (close!)))))))

  (testing "Protocol with :json/read-untrusted rejects >128-level nested helper frame without killing transport"
    (h/with-temp-dir
      (fn [dir]
        (let [{:keys [entrypoint-value close!]} (cu-app dir {})
              read-untrusted (entrypoint-value :json/read-untrusted)
              write-json (entrypoint-value :json/write)
              client->helper-in (PipedInputStream.)
              client->helper-out (PipedOutputStream. client->helper-in)
              helper->client-in (PipedInputStream.)
              helper->client-out (PipedOutputStream. helper->client-in)
              client ((:start-stdio-client protocol-mod)
                      {:stdin client->helper-out
                       :stdout helper->client-in
                       :stderr nil
                       :pid 8888
                       :alive? (constantly true)
                       :destroy! (fn []
                                   (try (.close client->helper-out) (catch Throwable _))
                                   (try (.close helper->client-out) (catch Throwable _)))}
                      {:read-json read-untrusted
                       :write-json write-json})
              deep-json (str "{\"jsonrpc\":\"2.0\",\"method\":\"event.evil\",\"params\":"
                             (apply str (repeat 140 "[")) "1" (apply str (repeat 140 "]"))
                             "}")
              helper-fut
              (future
                (with-open [rdr (io/reader client->helper-in :encoding "UTF-8")
                            wtr (io/writer helper->client-out :encoding "UTF-8")]
                  ;; Emit deeply nested frame first, then answer the real RPC
                  (.write wtr (str deep-json "\n"))
                  (.flush wtr)
                  (when-let [line (.readLine rdr)]
                    (let [req (json/read-str line :key-fn keyword)]
                      (.write wtr (str (write-json {:jsonrpc "2.0" :id (:id req) :result {:ok true}}) "\n"))
                      (.flush wtr)))))]
          (try
            (let [res ((:call! client) "ping" {})]
              (is (true? (:ok? res)) "Transport must stay alive after rejecting >128-level untrusted frame")
              (is (= {:ok true} (:result res))))
            (deref helper-fut 2000 :timeout)
            (finally
              ((:close! client))
              (close!)))))))

  (testing "P1 #7: A -> B -> A capture policy flip during screenshot rejects invalidated image instead of returning succeeded"
    (h/with-temp-dir
      (fn [dir]
        (let [in-shot (promise)
              release-shot (promise)
              mock (make-mock-driver
                     {:screenshot-fn (fn [_ _]
                                       (deliver in-shot true)
                                       @release-shot
                                       {:frame_id "f-aba"
                                        :image_base64 tiny-png-b64
                                        :mime_type "image/png"
                                        :image_width 100 :image_height 100
                                        :target {:window_id "w-notes" :pid 4100 :app_name "Notes"
                                                 :app_id "com.apple.Notes" :title "Meeting Notes"}})})
              {:keys [entrypoint-value close!] :as app}
              (cu-app dir {:computer-use/enabled? true
                           :computer-use/approval-mode :allow-session
                           :computer-use/app-denylist ["com.example.a"]})
              svc (entrypoint-value :computer-use/service)]
          (try
            (inject-mock! app svc mock)
            (let [shot-fut (future (call-tool app "computer_screenshot" {:target "display"}))]
              (is (true? (deref in-shot 3000 false)) "Screenshot RPC should reach barrier")
              ;; Flip A -> B -> A while capture.screenshot is in flight (values end identical to A, epoch bumped!)
              ((:set-policy! svc) app {:app-denylist ["com.example.b"]})
              ((:set-policy! svc) app {:app-denylist ["com.example.a"]})
              (deliver release-shot true)
              (let [res (deref shot-fut 3000 :timeout)]
                (is (= "failed" (:status res)) "Invalidated A->B->A capture MUST NOT succeed")
                (is (= "POLICY_DENIED" (:error_code res)))
                (is (nil? (:image-url res)) "Invalidated image URL must never be returned")))
            (finally
              (close!)))))))

  (testing "P2: delayed permissions.prompt reply does not clobber newer notification and returns accepted projection"
    (h/with-temp-dir
      (fn [dir]
        (let [in-prompt (promise)
              release-prompt (promise)
              mock (make-mock-driver
                     {:hello-result {:permissions {:accessibility true :screen_recording true}}
                      :perms-prompt-fn (fn [_ {:keys [notify!]}]
                                         (deliver in-prompt notify!)
                                         @release-prompt
                                         {:accessibility true :screen_recording true :prompted true})})
              {:keys [entrypoint-value close!] :as app}
              (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
              svc (entrypoint-value :computer-use/service)]
          (try
            (inject-mock! app svc mock)
            (is (= "succeeded" (:status (call-tool app "computer_list_windows" {}))))
            (let [p-fut (future ((:request-permissions! svc) app {:accessibility true}))
                  notify! (deref in-prompt 3000 nil)]
              (is (fn? notify!))
              (notify! "event.permissions_changed" {:accessibility false :screen_recording true})
              (Thread/sleep 80)
              (deliver release-prompt true)
              (let [res (deref p-fut 3000 :timeout)]
                (is (false? (get-in res [:permissions :accessibility]))
                    "request-permissions! must return accepted merged projection, not stale raw reply")
                (is (false? (get-in ((:status svc) app) [:permissions :accessibility])))))
            (finally
              (close!)))))))

  (testing "P1 #5: blocked cancel! subscriber on one run/store must not stall another run, coalesces repeated kills, and closes cleanly"
    (h/with-temp-dir
      (fn [dir]
        (let [entered (atom 0)
              in-r1 (promise)
              in-r2 (promise)
              release-calls (promise)
              block-r1-cancel (promise)
              r1-cancel-calls (atom 0)
              r2-cancelled (promise)
              mock (make-mock-driver
                     {:windows-fn (fn []
                                    (if (= 1 (swap! entered inc))
                                      (deliver in-r1 true)
                                      (deliver in-r2 true))
                                    @release-calls
                                    [])})
              {:keys [entrypoint-value close!] :as app}
              (cu-app dir {:computer-use/enabled? true :computer-use/approval-mode :allow-session})
              svc (entrypoint-value :computer-use/service)
              mock-runs {:list-active (fn [] [{:run-id "run-blocked"} {:run-id "run-fast"}])
                         :cancel! (fn [_ _ rid]
                                    (case rid
                                      "run-blocked" (do (swap! r1-cancel-calls inc) @block-r1-cancel true)
                                      "run-fast" (do (deliver r2-cancelled true) true)
                                      false))}
              orig-ep (:entrypoint-value app)
              ctx-with-runs (assoc app :entrypoint-value
                                   (fn [k] (if (= k :harness/runs) mock-runs (orig-ep k))))]
          (try
            (inject-mock! ctx-with-runs svc mock)
            (let [f1 (future (call-tool app "computer_list_windows" {}
                                        {:ctx-overrides {:entrypoint-value (:entrypoint-value ctx-with-runs)}
                                         :call-site {:run-id "run-blocked" :store :store-1}}))
                  f2 (future (call-tool app "computer_list_windows" {}
                                        {:ctx-overrides {:entrypoint-value (:entrypoint-value ctx-with-runs)}
                                         :call-site {:run-id "run-fast" :store :store-2}}))]
              (is (true? (deref in-r1 3000 false)))
              (is (true? (deref in-r2 3000 false)))
              ;; Trigger kill! twice while run-blocked's cancel! hangs indefinitely
              (let [kill-res ((:kill! svc) ctx-with-runs {:reason "emergency" :source "hotkey"})
                    _ ((:kill! svc) ctx-with-runs {:reason "emergency-2" :source "hotkey"})]
                (is (true? (deref r2-cancelled 1500 false))
                    "run-fast on store-2 MUST be cancelled promptly even while run-blocked on store-1 blocks")
                (is (some #{"run-fast"} (:cancelled-runs kill-res)))
                (is (= 1 @r1-cancel-calls)
                    "Repeated kill! invocations MUST coalesce in-flight cancellation for run-blocked instead of duplicating blocked workers"))
              ;; Closing plugin while run-blocked cancel worker is still blocked must finish cleanly with 0 quarantined resources!
              (deliver release-calls true)
              (let [close-summary (close!)]
                (is (empty? (:quarantined close-summary))
                    (str "Plugin close must cancel owned cancel workers cleanly, got: " close-summary))
                (is (empty? (:faults close-summary))
                    (str "Plugin close must report 0 :faults on cancel pool, got: " close-summary)))
              (deref f1 2000 :timeout)
              (deref f2 2000 :timeout))
            (finally
              (deliver release-calls true)
              (deliver block-r1-cancel true)
              (try (close!) (catch Throwable _ nil)))))))))
