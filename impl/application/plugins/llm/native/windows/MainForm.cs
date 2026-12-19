using System.Diagnostics;
using System.Net;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json.Nodes;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;
using Microsoft.Win32;

namespace CordisDesktop;

/// <summary>
/// Main Windows desktop host form navigating WebView2 directly to http://127.0.0.1:&lt;port&gt;/
/// with strict origin pinning and exposing the shared native-bridge.js window.cordisNative bridge
/// for browser-client.js.
/// </summary>
public sealed class MainForm : Form
{
    private const int DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1 = 19;
    private const int DWMWA_USE_IMMERSIVE_DARK_MODE = 20;
    private const int SW_RESTORE = 9;
    private const string RetryActionUri = "cordis-action://retry";
    private const string LoginActionUri = "cordis-action://login";
    private const string CancelLoginActionUri = "cordis-action://cancel-login";
    private const string ImportKeyActionUri = "cordis-action://import-key";
    private const string EmbeddedBridgeResourceName = "CordisDesktop.native-bridge.js";

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int attrValue, int attrSize);

    [DllImport("user32.dll")]
    private static extern bool SetForegroundWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

    [DllImport("user32.dll")]
    private static extern bool IsIconic(IntPtr hWnd);

    private enum LoginViewStage
    {
        Idle,
        WaitingForBrowser,
        Exchanging,
        SignedIn
    }

    private sealed class DarkMenuColorTable : ProfessionalColorTable
    {
        private static readonly Color Surface = Color.FromArgb(32, 32, 31);
        private static readonly Color Dropdown = Color.FromArgb(38, 38, 37);
        private static readonly Color Hover = Color.FromArgb(58, 58, 56);
        private static readonly Color Border = Color.FromArgb(68, 68, 65);

        public override Color MenuStripGradientBegin => Surface;
        public override Color MenuStripGradientEnd => Surface;
        public override Color ToolStripDropDownBackground => Dropdown;
        public override Color ImageMarginGradientBegin => Dropdown;
        public override Color ImageMarginGradientMiddle => Dropdown;
        public override Color ImageMarginGradientEnd => Dropdown;
        public override Color MenuItemSelected => Hover;
        public override Color MenuItemSelectedGradientBegin => Hover;
        public override Color MenuItemSelectedGradientEnd => Hover;
        public override Color MenuItemPressedGradientBegin => Hover;
        public override Color MenuItemPressedGradientEnd => Hover;
        public override Color MenuItemBorder => Border;
        public override Color MenuBorder => Border;
        public override Color SeparatorDark => Border;
        public override Color SeparatorLight => Dropdown;
    }

    private sealed class DarkMenuRenderer : ToolStripProfessionalRenderer
    {
        public DarkMenuRenderer() : base(new DarkMenuColorTable())
        {
            RoundedEdges = false;
        }

        protected override void OnRenderItemText(ToolStripItemTextRenderEventArgs e)
        {
            e.TextColor = e.Item.Enabled ? Color.FromArgb(241, 241, 238) : Color.FromArgb(140, 140, 134);
            base.OnRenderItemText(e);
        }
    }

    private static readonly HashSet<string> BlockedContextMenuItems = new(StringComparer.OrdinalIgnoreCase)
    {
        "reload",
        "back",
        "forward",
        "saveAs",
        "print",
        "createQrCode",
        "webCapture",
        "webSelect",
        "share",
        "viewSource",
        "openLinkInNewWindow",
        "saveLinkAs",
        "saveImageAs",
        "copyImageLocation",
        "copyLinkLocation",
        "openImageInNewWindow",
        "sendToDevices",
        "readAloud",
        "translate"
    };

    private readonly string _webViewUserDataDir;
    private readonly CordisInstall _install;
    private readonly Func<HttpChannel> _connect;
    private readonly bool _isRemoteServer;

    private readonly MenuStrip _menuStrip = new();
    private readonly WebView2 _webView = new();
    private SynchronizationContext? _uiSyncContext;

    private HttpChannel? _channel;
    private int _connectGeneration;
    private int _pageGeneration;
    private int _fileSelectionGeneration;
    private bool _pickingFiles;
    private bool _acceptsFiles;
    private bool _devToolsEnabled;
    private bool _startupErrorActive;
    private bool _isDarkMode;
    private readonly Dictionary<string, string> _selectedFiles = new();

    public MainForm(CordisInstall install, Func<HttpChannel> connect, bool isRemoteServer = false)
    {
        _install = install;
        _connect = connect;
        _isRemoteServer = isRemoteServer;
        _uiSyncContext = SynchronizationContext.Current;
        _webViewUserDataDir = Path.Combine(install.HomeDir, "webview2-data");

        Text = "Cordis";
        Width = ScalePx(1160);
        Height = ScalePx(760);
        MinimumSize = new Size(ScalePx(440), ScalePx(440));
        StartPosition = FormStartPosition.CenterScreen;
        KeyPreview = true;

        ApplyWindowIcon();
        BuildMenu();

        _webView.Dock = DockStyle.Fill;
        Controls.Add(_webView);
        Controls.Add(_menuStrip);
        MainMenuStrip = _menuStrip;

        DpiChanged += (_, _) => MinimumSize = new Size(ScalePx(440), ScalePx(440));

        if (OperatingSystem.IsWindows())
        {
            SystemEvents.UserPreferenceChanged += OnUserPreferenceChanged;
        }
        ApplySystemTheme();

        Load += async (_, _) => await InitializeWebViewAsync();
        FormClosing += (_, _) =>
        {
            CloseChannel();
        };
        FormClosed += (_, _) =>
        {
            if (OperatingSystem.IsWindows())
            {
                SystemEvents.UserPreferenceChanged -= OnUserPreferenceChanged;
            }
        };
    }

    private int ScalePx(int logicalPx)
    {
        var dpi = DeviceDpi > 0 ? DeviceDpi : 96;
        return (int)Math.Round(logicalPx * (dpi / 96f));
    }

    private string LoadPreloadBridgeScript()
    {
        var diskPath = Path.Combine(_install.ResourcesDir, "web", "native-bridge.js");
        if (File.Exists(diskPath))
        {
            return File.ReadAllText(diskPath, Encoding.UTF8);
        }

        using var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream(EmbeddedBridgeResourceName)
            ?? throw new InvalidOperationException("Missing shared native-bridge.js preload script.");
        using var reader = new StreamReader(stream, Encoding.UTF8);
        return reader.ReadToEnd();
    }

    private void ApplyWindowIcon()
    {
        try
        {
            var exePath = Application.ExecutablePath;
            if (!string.IsNullOrEmpty(exePath) && File.Exists(exePath))
            {
                var extracted = Icon.ExtractAssociatedIcon(exePath);
                if (extracted is not null)
                {
                    Icon = extracted;
                }
            }
        }
        catch { /* keep default icon */ }
    }

    public void ActivateFromSecondInstance()
    {
        PostToUi(() =>
        {
            if (IsDisposed) return;
            if (WindowState == FormWindowState.Minimized || (OperatingSystem.IsWindows() && IsIconic(Handle)))
            {
                if (OperatingSystem.IsWindows())
                {
                    ShowWindow(Handle, SW_RESTORE);
                }
                WindowState = FormWindowState.Normal;
            }
            Show();
            Activate();
            if (OperatingSystem.IsWindows())
            {
                SetForegroundWindow(Handle);
            }
        });
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        _uiSyncContext ??= SynchronizationContext.Current;
        ApplyWindowChromeDarkMode(_isDarkMode);
    }

    private void OnUserPreferenceChanged(object sender, UserPreferenceChangedEventArgs e)
    {
        if (e.Category == UserPreferenceCategory.General || e.Category == UserPreferenceCategory.Color)
        {
            PostToUi(ApplySystemTheme);
        }
    }

    private static bool DetectSystemDarkMode()
    {
        if (!OperatingSystem.IsWindows()) return false;
        try
        {
            var value = Registry.GetValue(
                @"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize",
                "AppsUseLightTheme",
                1);
            return value is int light && light == 0;
        }
        catch
        {
            return false;
        }
    }

    private void ApplySystemTheme()
    {
        _isDarkMode = DetectSystemDarkMode();
        ApplyWindowChromeDarkMode(_isDarkMode);

        BackColor = _isDarkMode ? Color.FromArgb(19, 19, 18) : SystemColors.Window;
        ForeColor = _isDarkMode ? Color.FromArgb(241, 241, 238) : SystemColors.WindowText;
        _webView.DefaultBackgroundColor = _isDarkMode ? Color.FromArgb(19, 19, 18) : Color.White;

        if (_isDarkMode)
        {
            _menuStrip.Renderer = new DarkMenuRenderer();
            _menuStrip.BackColor = Color.FromArgb(32, 32, 31);
            _menuStrip.ForeColor = Color.FromArgb(241, 241, 238);
        }
        else
        {
            _menuStrip.RenderMode = ToolStripRenderMode.System;
            _menuStrip.BackColor = SystemColors.MenuBar;
            _menuStrip.ForeColor = SystemColors.MenuText;
        }
    }

    private void ApplyWindowChromeDarkMode(bool isDark)
    {
        if (!OperatingSystem.IsWindows() || !IsHandleCreated) return;
        try
        {
            var useDark = isDark ? 1 : 0;
            if (DwmSetWindowAttribute(Handle, DWMWA_USE_IMMERSIVE_DARK_MODE, ref useDark, sizeof(int)) != 0)
            {
                DwmSetWindowAttribute(Handle, DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1, ref useDark, sizeof(int));
            }
        }
        catch { /* unsupported Windows build */ }
    }

    protected override bool ProcessCmdKey(ref Message msg, Keys keyData)
    {
        if (keyData == (Keys.Control | Keys.Shift | Keys.R))
        {
            if (_channel is not null)
            {
                PushToWebView(new JsonObject { ["push"] = "reloadPlugins" });
            }
            return true;
        }

        // Block browser reload / navigation accelerators so state is never wiped accidentally.
        if (keyData == Keys.F5
            || keyData == (Keys.Control | Keys.R)
            || keyData == (Keys.Alt | Keys.Left)
            || keyData == (Keys.Alt | Keys.Right))
        {
            return true;
        }

        if (_devToolsEnabled && (keyData == Keys.F12 || keyData == (Keys.Control | Keys.Shift | Keys.I)))
        {
            _webView.CoreWebView2?.OpenDevToolsWindow();
            return true;
        }

        return base.ProcessCmdKey(ref msg, keyData);
    }

    private void BuildMenu()
    {
        var fileMenu = new ToolStripMenuItem("&File");

        var reloadPluginsItem = new ToolStripMenuItem("&Reload Plugins")
        {
            ShortcutKeyDisplayString = "Ctrl+Shift+R",
            ShowShortcutKeys = true
        };
        reloadPluginsItem.Click += (_, _) =>
        {
            if (_channel is not null)
            {
                PushToWebView(new JsonObject { ["push"] = "reloadPlugins" });
            }
        };
        fileMenu.DropDownItems.Add(reloadPluginsItem);
        fileMenu.DropDownItems.Add(new ToolStripSeparator());

        var exitItem = new ToolStripMenuItem("E&xit")
        {
            ShortcutKeys = Keys.Alt | Keys.F4
        };
        exitItem.Click += (_, _) => Close();
        fileMenu.DropDownItems.Add(exitItem);

        // Use ShortcutKeyDisplayString (not ShortcutKeys) so MenuStrip never hijacks
        // Ctrl+C/V/X/A/Z/Y from WebView2 native clipboard handling.
        var editMenu = new ToolStripMenuItem("&Edit");
        AddEditItem(editMenu, "&Undo", "undo", "Ctrl+Z");
        AddEditItem(editMenu, "&Redo", "redo", "Ctrl+Y");
        editMenu.DropDownItems.Add(new ToolStripSeparator());
        AddEditItem(editMenu, "Cu&t", "cut", "Ctrl+X");
        AddEditItem(editMenu, "&Copy", "copy", "Ctrl+C");
        AddEditItem(editMenu, "&Paste", "paste", "Ctrl+V");
        editMenu.DropDownItems.Add(new ToolStripSeparator());
        AddEditItem(editMenu, "Select &All", "selectAll", "Ctrl+A");

        var helpMenu = new ToolStripMenuItem("&Help");
        var appName = "Cordis";
        var aboutItem = new ToolStripMenuItem($"&About {appName}");
        aboutItem.Click += (_, _) =>
        {
            var version = Assembly.GetExecutingAssembly().GetName().Version?.ToString(3) ?? "1.0.0";
            MessageBox.Show(
                this,
                $"{appName} Desktop\nVersion {version}",
                $"About {appName}",
                MessageBoxButtons.OK,
                MessageBoxIcon.Information);
        };
        helpMenu.DropDownItems.Add(aboutItem);

        _menuStrip.Items.Add(fileMenu);
        _menuStrip.Items.Add(editMenu);
        _menuStrip.Items.Add(helpMenu);
    }

    private void AddEditItem(ToolStripMenuItem parent, string label, string command, string shortcutDisplay)
    {
        var item = new ToolStripMenuItem(label)
        {
            ShortcutKeyDisplayString = shortcutDisplay,
            ShowShortcutKeys = true
        };
        item.Click += (_, _) => DispatchEditCommand(command);
        parent.DropDownItems.Add(item);
    }

    private void DispatchEditCommand(string command)
    {
        if (_webView.CoreWebView2 is null || IsDisposed || !IsHandleCreated) return;

        var keys = command switch
        {
            "undo" => "^z",
            "redo" => "^y",
            "cut" => "^x",
            "copy" => "^c",
            "paste" => "^v",
            "selectAll" => "^a",
            _ => null
        };
        if (keys is null) return;

        // Defer focus transfer and SendKeys out of the MenuStrip click handler so menu
        // teardown finishes before out-of-process WebView2 receives focus and keystrokes.
        PostToUi(() =>
        {
            if (IsDisposed || _webView.CoreWebView2 is null) return;
            _webView.Focus();
            try { SendKeys.SendWait(keys); } catch { /* ignore */ }
        });
    }

    private async Task InitializeWebViewAsync()
    {
        try
        {
            Directory.CreateDirectory(_webViewUserDataDir);
            var env = await CoreWebView2Environment.CreateAsync(null, _webViewUserDataDir);
            var controllerOptions = env.CreateCoreWebView2ControllerOptions();
            controllerOptions.IsInPrivateModeEnabled = true;
            await _webView.EnsureCoreWebView2Async(env, controllerOptions);

            var core = _webView.CoreWebView2;
            _devToolsEnabled = Environment.GetEnvironmentVariable("CORDIS_WEBVIEW_DEVTOOLS") == "1" || !_install.IsDistribution;
            core.Settings.AreDevToolsEnabled = _devToolsEnabled;
            core.Settings.AreDefaultContextMenusEnabled = true;
            core.Settings.AreBrowserAcceleratorKeysEnabled = false;
            core.Settings.AreHostObjectsAllowed = false;
            core.Settings.IsStatusBarEnabled = false;
            core.Settings.IsWebMessageEnabled = true;

            await core.AddScriptToExecuteOnDocumentCreatedAsync(LoadPreloadBridgeScript());

            core.WebMessageReceived += OnWebMessageReceived;
            core.NavigationStarting += OnNavigationStarting;
            core.FrameNavigationStarting += OnFrameNavigationStarting;
            core.NewWindowRequested += OnNewWindowRequested;
            core.ContextMenuRequested += OnContextMenuRequested;
            core.PermissionRequested += OnPermissionRequested;
            core.ProcessFailed += OnWebViewProcessFailed;

            _ = StartBackendConnectionAsync();
        }
        catch (Exception ex)
        {
            MessageBox.Show(
                this,
                $"Could not initialize Microsoft Edge WebView2 runtime.\n\n{ex.Message}",
                Text,
                MessageBoxButtons.OK,
                MessageBoxIcon.Error);
            Close();
        }
    }

    private void OnContextMenuRequested(object? sender, CoreWebView2ContextMenuRequestedEventArgs e)
    {
        var items = e.MenuItems;
        for (var i = items.Count - 1; i >= 0; i--)
        {
            var item = items[i];
            if (BlockedContextMenuItems.Contains(item.Name)
                || (!_devToolsEnabled && string.Equals(item.Name, "inspectElement", StringComparison.OrdinalIgnoreCase)))
            {
                items.RemoveAt(i);
            }
        }

        // Clean up leading, trailing, or consecutive separators left behind after filtering.
        for (var i = items.Count - 1; i >= 0; i--)
        {
            if (items[i].Kind != CoreWebView2ContextMenuItemKind.Separator) continue;
            var isEdge = i == 0 || i == items.Count - 1;
            var isAdjacent = i > 0 && items[i - 1].Kind == CoreWebView2ContextMenuItemKind.Separator;
            if (isEdge || isAdjacent)
            {
                items.RemoveAt(i);
            }
        }
    }

    private void OnWebViewProcessFailed(object? sender, CoreWebView2ProcessFailedEventArgs e)
    {
        _acceptsFiles = false;
        _pageGeneration++;
        _fileSelectionGeneration++;
        _selectedFiles.Clear();

        if (e.ProcessFailedKind == CoreWebView2ProcessFailedKind.BrowserProcessExited)
        {
            MessageBox.Show(
                this,
                "The embedded WebView2 browser process exited unexpectedly. Please reopen the app.",
                Text,
                MessageBoxButtons.OK,
                MessageBoxIcon.Error);
            Close();
            return;
        }

        try { _webView.CoreWebView2?.Reload(); } catch { /* ignore */ }
    }

    private void RenderStartupErrorPage(string message)
    {
        _startupErrorActive = true;
        var escapedTitle = WebUtility.HtmlEncode($"Could not start {Text}");
        var escapedMessage = WebUtility.HtmlEncode(message).Replace("\r\n", "\n").Replace("\n", "<br>");
        var keyHint = "";
        var html = $$"""
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
              <style>
                :root { color-scheme: light dark; font: 15px/1.5 "Segoe UI", system-ui, sans-serif; }
                body { margin: 0; padding: 36px 32px; background: #ffffff; color: #141413; }
                .card { max-width: 680px; }
                h2 { margin: 0 0 12px; font-size: 20px; color: #b3352c; }
                .detail { margin: 0 0 16px; padding: 12px 14px; border-radius: 8px; background: #fbe9e7; color: #6e1c16; white-space: pre-wrap; word-break: break-word; font-family: Consolas, monospace; font-size: 13px; }
                .hint { margin: 0 0 18px; color: #555552; }
                .btn { display: inline-block; padding: 8px 18px; border-radius: 8px; background: #141413; color: #ffffff; text-decoration: none; font-weight: 600; }
                .btn:hover { background: #2c2c29; }
                @media (prefers-color-scheme: dark) {
                  body { background: #131312; color: #f1f1ee; }
                  h2 { color: #f08a80; }
                  .detail { background: #331a18; color: #f7c0ba; }
                  .hint { color: #a8a8a2; }
                  .btn { background: #f1f1ee; color: #131312; }
                  .btn:hover { background: #ffffff; }
                }
              </style>
            </head>
            <body>
              <div class="card">
                <h2>{{escapedTitle}}</h2>
                <div class="detail">{{escapedMessage}}</div>
                {{keyHint}}
                <a class="btn" href="{{RetryActionUri}}">Retry</a>
              </div>
            </body>
            </html>
            """;
        _webView.CoreWebView2?.NavigateToString(html);
    }

    private void RenderLoginPage(
        LoginViewStage stage,
        string? error,
        string? signedInEmail = null,
        string? signedInTenant = null)
    {
        _startupErrorActive = true;
        var escapedApp = WebUtility.HtmlEncode(Text);
        var errorBlock = !string.IsNullOrWhiteSpace(error)
            ? $"<div class=\"err\">{WebUtility.HtmlEncode(error).Replace("\r\n", "\n").Replace("\n", "<br>")}</div>"
            : "";

        static string StepRow(string state, string title, string detail)
        {
            var marker = state switch
            {
                "done" => "<span class=\"step-icon step-done\" aria-hidden=\"true\">&#10003;</span>",
                "active" => "<span class=\"step-icon step-active\" aria-hidden=\"true\"><span class=\"spinner\"></span></span>",
                _ => "<span class=\"step-icon step-pending\" aria-hidden=\"true\"></span>"
            };
            return $"""
              <div class="step step-{state}">
                {marker}
                <div class="step-text">
                  <div class="step-title">{title}</div>
                  <div class="step-detail">{detail}</div>
                </div>
              </div>
              """;
        }

        string heading;
        string lead;
        string actionBlock;
        switch (stage)
        {
            case LoginViewStage.WaitingForBrowser:
                heading = "Continue in your browser";
                lead = "We opened the sign-in page in your default browser. Finish signing in there and you’ll be brought right back here.";
                actionBlock = $"""
                  <div class="steps">
                    {StepRow("active", "Confirm sign-in in your browser", $"Sign in with your account and authorize <strong>{escapedApp}</strong>.")}
                    {StepRow("pending", "Save device key", "Creates a revocable key protected with Windows DPAPI.")}
                    {StepRow("pending", $"Open {escapedApp}", "Starts your local workspace automatically.")}
                  </div>
                  <div class="actions">
                    <a class="btn" href="{LoginActionUri}">Reopen Browser</a>
                    <a class="btn btn-secondary" href="{CancelLoginActionUri}">Cancel</a>
                  </div>
                  """;
                break;
            case LoginViewStage.Exchanging:
                heading = "Completing sign-in…";
                lead = "Authorization received from your browser. Finishing setup now.";
                actionBlock = $"""
                  <div class="steps">
                    {StepRow("done", "Browser authorization received", "One-time sign-in code verified.")}
                    {StepRow("active", "Securing your device key", "Exchanging code and protecting your key…")}
                    {StepRow("pending", $"Open {escapedApp}", "Starts your local workspace automatically.")}
                  </div>
                  <div class="actions">
                    <a class="btn btn-secondary" href="{CancelLoginActionUri}">Cancel</a>
                  </div>
                  """;
                break;
            case LoginViewStage.SignedIn:
                heading = "You’re signed in";
                var identityDetail = !string.IsNullOrWhiteSpace(signedInEmail)
                    ? (!string.IsNullOrWhiteSpace(signedInTenant)
                        ? $"Signed in as <strong>{WebUtility.HtmlEncode(signedInEmail)}</strong> ({WebUtility.HtmlEncode(signedInTenant)})."
                        : $"Signed in as <strong>{WebUtility.HtmlEncode(signedInEmail)}</strong>.")
                    : "Device key saved securely.";
                lead = $"Starting your {escapedApp} workspace now…";
                actionBlock = $"""
                  <div class="steps">
                    {StepRow("done", "Browser authorization received", "One-time sign-in code verified.")}
                    {StepRow("done", "Account connected", identityDetail)}
                    {StepRow("active", $"Starting {escapedApp}…", "Launching local workspace and connecting to the inference gateway.")}
                  </div>
                  """;
                break;
            default:
                heading = $"Sign in to {escapedApp}";
                lead = "Sign in with your account in your browser to connect securely to the inference gateway.";
                actionBlock = $"""
                  <div class="actions">
                    <a class="btn" href="{LoginActionUri}">Sign in to {escapedApp}</a>
                  </div>
                  <p class="alt">Offline or managed key? <a href="{ImportKeyActionUri}">Import key file…</a></p>
                  """;
                break;
        }

        var html = $$"""
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
              <style>
                :root { color-scheme: light dark; }
                html, body { height: 100%; margin: 0; }
                body {
                  display: flex;
                  align-items: center;
                  justify-content: center;
                  padding: 32px;
                  box-sizing: border-box;
                  background: #faf9f6;
                  color: #1c1917;
                  font: 15px/1.55 "Segoe UI", system-ui, sans-serif;
                }
                .card {
                  max-width: 480px;
                  width: 100%;
                  background: #ffffff;
                  border: 1px solid #e4dfd7;
                  border-radius: 16px;
                  padding: 36px 34px;
                  box-shadow: 0 10px 34px rgba(0, 0, 0, 0.05);
                }
                .brand {
                  font: 600 12px/1 Georgia, "Times New Roman", serif;
                  letter-spacing: 0.14em;
                  text-transform: uppercase;
                  color: #6c5d52;
                  margin-bottom: 12px;
                }
                h1 {
                  margin: 0 0 10px;
                  font: 500 28px/1.2 Georgia, "Times New Roman", serif;
                }
                .lead { margin: 0 0 22px; color: #6c5d52; }
                .lead strong { color: #1c1917; font-weight: 600; }
                .err {
                  margin: 0 0 18px;
                  padding: 12px 14px;
                  border-radius: 9px;
                  background: #fbe9e7;
                  color: #6e1c16;
                  font-size: 13.5px;
                }
                .steps {
                  display: flex;
                  flex-direction: column;
                  gap: 14px;
                  margin: 0 0 24px;
                  padding: 16px;
                  border-radius: 12px;
                  background: #faf9f6;
                  border: 1px solid #ece7df;
                }
                .step {
                  display: flex;
                  align-items: flex-start;
                  gap: 12px;
                }
                .step-icon {
                  width: 22px;
                  height: 22px;
                  border-radius: 999px;
                  display: inline-flex;
                  align-items: center;
                  justify-content: center;
                  flex-shrink: 0;
                  margin-top: 1px;
                  font-size: 12px;
                  font-weight: 700;
                }
                .step-done { background: #e7f6ee; color: #1d6b42; }
                .step-active { background: transparent; }
                .step-pending {
                  border: 2px solid #d5cec4;
                  box-sizing: border-box;
                  width: 16px;
                  height: 16px;
                  margin: 4px 3px 0;
                }
                .step-title { font-size: 14px; font-weight: 600; color: #1c1917; line-height: 1.35; }
                .step-pending .step-title { color: #8c7d72; font-weight: 500; }
                .step-detail { font-size: 13px; color: #6c5d52; line-height: 1.45; margin-top: 2px; }
                .step-detail strong { color: #1c1917; font-weight: 600; }
                .step-pending .step-detail { color: #9c8f85; }
                .spinner {
                  width: 16px;
                  height: 16px;
                  border: 2px solid rgba(108, 93, 82, 0.25);
                  border-top-color: #1c1917;
                  border-radius: 50%;
                  animation: spin 0.9s linear infinite;
                  flex-shrink: 0;
                }
                @keyframes spin { to { transform: rotate(360deg); } }
                .actions { display: flex; gap: 10px; flex-wrap: wrap; }
                .btn {
                  display: inline-block;
                  padding: 11px 22px;
                  border-radius: 9px;
                  background: #1c1917;
                  color: #faf9f6;
                  text-decoration: none;
                  font-weight: 600;
                  font-size: 15px;
                }
                .btn:hover { background: #332e2a; }
                .btn-secondary {
                  background: transparent;
                  color: #1c1917;
                  border: 1px solid #d5cec4;
                }
                .btn-secondary:hover { background: #f3efe8; }
                .alt { margin: 22px 0 0; font-size: 13px; color: #6c5d52; }
                .alt a { color: inherit; }
                @media (prefers-color-scheme: dark) {
                  body { background: #131312; color: #f1f1ee; }
                  .card { background: #1c1b19; border-color: #2e2c28; }
                  .brand, .lead, .alt, .step-detail { color: #a8a49c; }
                  .lead strong, .step-title, .step-detail strong { color: #f1f1ee; }
                  .err { background: #331a18; color: #f7c0ba; }
                  .steps { background: #151413; border-color: #2a2824; }
                  .step-done { background: #162b20; color: #7cd4a1; }
                  .step-pending { border-color: #3d3a34; }
                  .step-pending .step-title { color: #7e7a72; }
                  .step-pending .step-detail { color: #6e6a63; }
                  .spinner { border-color: rgba(168, 164, 156, 0.25); border-top-color: #f1f1ee; }
                  .btn { background: #f1f1ee; color: #131312; }
                  .btn:hover { background: #ffffff; }
                  .btn-secondary { background: transparent; color: #f1f1ee; border-color: #3a3732; }
                  .btn-secondary:hover { background: #262522; }
                }
              </style>
            </head>
            <body>
              <div class="card">
                <div class="brand">{{escapedApp}}</div>
                <h1>{{heading}}</h1>
                <p class="lead">{{lead}}</p>
                {{errorBlock}}
                {{actionBlock}}
              </div>
            </body>
            </html>
            """;
        _webView.CoreWebView2?.NavigateToString(html);
    }

    private void RenderConnectingPage()
    {
        _startupErrorActive = true;
        var escapedTitle = WebUtility.HtmlEncode($"Starting {Text}…");
        var html = $$"""
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
              <style>
                :root { color-scheme: light dark; font: 15px/1.5 "Segoe UI", system-ui, sans-serif; }
                body { margin: 0; padding: 36px 32px; background: #ffffff; color: #6e6e69; }
                @media (prefers-color-scheme: dark) { body { background: #131312; color: #9c9c96; } }
              </style>
            </head>
            <body><p>{{escapedTitle}}</p></body>
            </html>
            """;
        _webView.CoreWebView2?.NavigateToString(html);
    }

    private async Task StartBackendConnectionAsync(string? signedInEmail = null, string? signedInTenant = null)
    {
        var gen = Interlocked.Increment(ref _connectGeneration);
        var previous = Interlocked.Exchange(ref _channel, null);
        if (previous is not null)
        {
            _ = Task.Run(() => { try { previous.Close(); } catch { /* ignore */ } });
        }

        if (!string.IsNullOrWhiteSpace(signedInEmail) || !string.IsNullOrWhiteSpace(signedInTenant))
        {
            RenderLoginPage(LoginViewStage.SignedIn, error: null, signedInEmail: signedInEmail, signedInTenant: signedInTenant);
        }
        else
        {
            RenderConnectingPage();
        }

        HttpChannel peer;
        try
        {
            peer = await Task.Run(_connect);
        }
        catch (Exception ex)
        {
            if (!IsDisposed && gen == Volatile.Read(ref _connectGeneration))
            {
                RenderStartupErrorPage(ex.GetBaseException().Message);
            }
            return;
        }

        if (IsDisposed || gen != Volatile.Read(ref _connectGeneration))
        {
            try { peer.Close(); } catch { /* ignore */ }
            return;
        }

        _channel = peer;
        _startupErrorActive = false;
        peer.MonitorProcessExit(msg =>
        {
            PostToUi(() =>
            {
                if (!ReferenceEquals(_channel, peer)) return;
                PushToWebView(new JsonObject { ["push"] = "disconnect", ["message"] = msg });
            });
        });
        _webView.CoreWebView2?.Navigate(peer.AppPageUrl);
    }

    private void OnNavigationStarting(object? sender, CoreWebView2NavigationStartingEventArgs e)
    {
        if (_channel is null && _startupErrorActive)
        {
            if (string.Equals(e.Uri, RetryActionUri, StringComparison.OrdinalIgnoreCase))
            {
                e.Cancel = true;
                _ = StartBackendConnectionAsync();
                return;
            }
            if (string.Equals(e.Uri, "about:blank", StringComparison.OrdinalIgnoreCase)
                || (e.Uri?.StartsWith("data:text/html", StringComparison.OrdinalIgnoreCase) ?? false))
            {
                return;
            }
            e.Cancel = true;
            return;
        }

        if (_channel is not null && _channel.IsAllowedAppPage(e.Uri))
        {
            // Bind opaque picker tokens and drop state to the active page session; reset on any navigation/reload.
            _acceptsFiles = false;
            _pageGeneration++;
            _fileSelectionGeneration++;
            _selectedFiles.Clear();
            return;
        }

        e.Cancel = true;
        if (e.IsUserInitiated)
        {
            TryOpenExternalWebUrl(e.Uri);
        }
    }

    private void OnFrameNavigationStarting(object? sender, CoreWebView2NavigationStartingEventArgs e)
    {
        if (!DesktopShellGuards.IsAllowedSubframeNavigation(e.Uri, _channel?.ServerUri))
        {
            e.Cancel = true;
        }
    }

    private void OnNewWindowRequested(object? sender, CoreWebView2NewWindowRequestedEventArgs e)
    {
        e.Handled = true;
        if (e.IsUserInitiated)
        {
            TryOpenExternalWebUrl(e.Uri);
        }
    }

    private void OnPermissionRequested(object? sender, CoreWebView2PermissionRequestedEventArgs e)
    {
        if (e.PermissionKind == CoreWebView2PermissionKind.Microphone
            && _channel is not null
            && _channel.IsAllowedAppPage(e.Uri))
        {
            e.State = CoreWebView2PermissionState.Allow;
            e.SavesInProfile = false;
            e.Handled = true;
            return;
        }
        e.State = CoreWebView2PermissionState.Deny;
        e.Handled = true;
    }

    private void TryOpenExternalWebUrl(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw) || !Uri.TryCreate(raw, UriKind.Absolute, out var uri))
        {
            return;
        }
        if ((uri.Scheme == Uri.UriSchemeHttp || uri.Scheme == Uri.UriSchemeHttps)
            && !string.IsNullOrEmpty(uri.Host)
            && (_channel is null || !_channel.IsSameOrigin(uri))
            && string.IsNullOrEmpty(uri.UserInfo))
        {
            try { Process.Start(new ProcessStartInfo(uri.AbsoluteUri) { UseShellExecute = true }); }
            catch { /* ignore */ }
        }
    }

    private void OnWebMessageReceived(object? sender, CoreWebView2WebMessageReceivedEventArgs e)
    {
        var peer = _channel;
        if (peer is null || !peer.IsAllowedAppPage(e.Source))
        {
            return;
        }

        JsonObject? request;
        try
        {
            request = JsonNode.Parse(e.WebMessageAsJson) as JsonObject;
        }
        catch
        {
            return;
        }

        if (request is null
            || request["id"] is not JsonValue idVal || !idVal.TryGetValue<int>(out var id)
            || request["method"] is not JsonValue methodVal || !methodVal.TryGetValue<string>(out var method))
        {
            return;
        }

        var args = request["args"] as JsonObject ?? new JsonObject();

        try
        {
            switch (method)
            {
                case "bootstrap":
                {
                    var result = new JsonObject
                    {
                        ["platform"] = "windows",
                        ["capabilities"] = new JsonObject
                        {
                            ["nativePicker"] = true,
                            ["nativeReload"] = peer.HasMasterToken,
                            ["nativeStaging"] = peer.IsLoopback,
                            ["nativeMicSettings"] = true,
                            ["nativeOpenExternal"] = true
                        }
                    };
                    if (!string.IsNullOrEmpty(peer.DesktopToken))
                    {
                        result["token"] = peer.DesktopToken;
                    }
                    DeliverBridge(new JsonObject { ["id"] = id, ["result"] = result });
                    return;
                }
                case "setDropEnabled":
                    _acceptsFiles = DesktopShellGuards.TryGetJsonBool(args, "enabled", false);
                    return;
                case "droppedFiles":
                    if (_acceptsFiles && e.AdditionalObjects is not null)
                    {
                        var paths = new List<string>();
                        foreach (var obj in e.AdditionalObjects)
                        {
                            if (obj is CoreWebView2File file && !string.IsNullOrEmpty(file.Path))
                            {
                                paths.Add(file.Path);
                            }
                        }
                        if (paths.Count > 0)
                        {
                            PushToWebView(new JsonObject
                            {
                                ["push"] = "addDroppedFiles",
                                ["files"] = RegisterFileChoices(paths)
                            });
                        }
                    }
                    return;
                case "pickFiles":
                    PickFiles(id);
                    return;
                case "releaseFiles":
                    foreach (var tok in DesktopShellGuards.TryGetJsonStringArray(args, "tokens"))
                    {
                        _selectedFiles.Remove(tok);
                    }
                    DeliverBridge(new JsonObject { ["id"] = id, ["result"] = true });
                    return;
                case "stageToken":
                    _ = HandleStageTokenAsync(peer, id, args);
                    return;
                case "cancelStage":
                    peer.CancelActiveStage();
                    return;
                case "setPresentation":
                {
                    var title = DesktopShellGuards.TryGetJsonString(args["presentation"] as JsonObject, "name");
                    if (!string.IsNullOrWhiteSpace(title))
                    {
                        Text = title;
                    }
                    return;
                }
                case "reloadPlugins":
                    _ = DispatchAsync(id, () => peer.ReloadPluginsAsync(DesktopShellGuards.TryGetJsonString(args, "id")));
                    return;
                case "cuPromptPermissions":
                    _ = DispatchAsync(id, () => peer.CuPromptPermissionsAsync(ExtractCuPermissionOptions(args)));
                    return;
                case "cuSetPolicy":
                {
                    var updates = (args["updates"] as JsonObject) ?? (args["payload"] as JsonObject) ?? args;
                    _ = DispatchAsync(id, () => peer.CuSetPolicyAsync(updates));
                    return;
                }
                case "openExternalFile":
                    _ = DispatchAsync(id, () => OpenExternalFileAsync(peer, args));
                    return;
                case "openExternal":
                {
                    var raw = DesktopShellGuards.TryGetJsonString(args, "url")?.Trim();
                    if (string.IsNullOrEmpty(raw) ||
                        !Uri.TryCreate(raw, UriKind.Absolute, out var uri) ||
                        !string.Equals(uri.Scheme, "https", StringComparison.OrdinalIgnoreCase) ||
                        string.IsNullOrEmpty(uri.Host) ||
                        !string.IsNullOrEmpty(uri.UserInfo))
                    {
                        DeliverBridge(new JsonObject
                        {
                            ["id"] = id,
                            ["error"] = new JsonObject { ["message"] = "Expected a valid https URL without embedded credentials." }
                        });
                        return;
                    }
                    try
                    {
                        Process.Start(new ProcessStartInfo(uri.AbsoluteUri) { UseShellExecute = true });
                        DeliverBridge(new JsonObject { ["id"] = id, ["result"] = true });
                    }
                    catch (Exception ex)
                    {
                        DeliverBridge(new JsonObject
                        {
                            ["id"] = id,
                            ["error"] = new JsonObject { ["message"] = $"Could not open external URL: {ex.Message}" }
                        });
                    }
                    return;
                }
                case "clearFiles":
                    _fileSelectionGeneration++;
                    _selectedFiles.Clear();
                    DeliverBridge(new JsonObject { ["id"] = id, ["result"] = true });
                    return;
                case "microphoneStatus":
                    DeliverBridge(new JsonObject { ["id"] = id, ["result"] = "unknown" });
                    return;
                case "openMicrophoneSettings":
                    try { Process.Start(new ProcessStartInfo("ms-settings:privacy-microphone") { UseShellExecute = true }); }
                    catch { /* ignore */ }
                    DeliverBridge(new JsonObject { ["id"] = id, ["result"] = true });
                    return;
                default:
                    DeliverBridge(new JsonObject
                    {
                        ["id"] = id,
                        ["error"] = new JsonObject { ["message"] = $"Unsupported native bridge method: {method}" }
                    });
                    return;
            }
        }
        catch (Exception ex)
        {
            if (id > 0)
            {
                DeliverBridge(new JsonObject
                {
                    ["id"] = id,
                    ["error"] = new JsonObject { ["message"] = $"Malformed native bridge request: {ex.Message}" }
                });
            }
        }
    }

    private async Task DispatchAsync(int id, Func<Task<JsonNode?>> work, int? expectedPageGen = null)
    {
        try
        {
            var res = await work();
            if (IsDisposed || (expectedPageGen.HasValue && _pageGeneration != expectedPageGen.Value)) return;
            DeliverBridge(new JsonObject
            {
                ["id"] = id,
                ["result"] = res?.DeepClone() ?? new JsonObject()
            });
        }
        catch (HttpChannel.ApiErrorException ex)
        {
            if (IsDisposed || (expectedPageGen.HasValue && _pageGeneration != expectedPageGen.Value)) return;
            DeliverBridge(new JsonObject { ["id"] = id, ["error"] = ex.Error.DeepClone() });
        }
        catch (Exception ex)
        {
            if (IsDisposed || (expectedPageGen.HasValue && _pageGeneration != expectedPageGen.Value)) return;
            DeliverBridge(new JsonObject
            {
                ["id"] = id,
                ["error"] = new JsonObject { ["message"] = ex.Message }
            });
        }
    }

    private async Task HandleStageTokenAsync(HttpChannel peer, int id, JsonObject args)
    {
        if (!peer.IsLoopback)
        {
            DeliverBridge(new JsonObject
            {
                ["id"] = id,
                ["error"] = new JsonObject { ["message"] = "Native file staging is disabled for non-loopback origins." }
            });
            return;
        }
        var token = DesktopShellGuards.TryGetJsonString(args, "token");
        if (string.IsNullOrEmpty(token) || !_selectedFiles.TryGetValue(token, out var filePath))
        {
            DeliverBridge(new JsonObject
            {
                ["id"] = id,
                ["error"] = new JsonObject { ["message"] = "Select the attachments again." }
            });
            return;
        }
        var index = DesktopShellGuards.TryGetJsonInt(args, "index", 1);
        var count = DesktopShellGuards.TryGetJsonInt(args, "count", 1);
        var pageGen = _pageGeneration;

        await DispatchAsync(id, async () =>
        {
            var stageId = await peer.StageLocalFileAsync(filePath, index, count, ev =>
            {
                PostToUi(() =>
                {
                    if (_pageGeneration == pageGen)
                    {
                        DeliverBridge(new JsonObject { ["id"] = id, ["event"] = ev });
                    }
                });
            });
            return new JsonObject { ["stage-id"] = stageId };
        }, expectedPageGen: pageGen);
    }

    private async Task<JsonNode?> OpenExternalFileAsync(HttpChannel peer, JsonObject args)
    {
        var contentUrl = DesktopShellGuards.TryGetJsonString(args, "contentUrl")
            ?? DesktopShellGuards.TryGetJsonString(args, "content-url");
        if (string.IsNullOrWhiteSpace(contentUrl))
        {
            throw new InvalidOperationException("Missing attachment download URL.");
        }
        var rawName = DesktopShellGuards.TryGetJsonString(args, "name");
        var filename = string.IsNullOrWhiteSpace(rawName) ? "attachment" : Path.GetFileName(rawName);
        var openAfterSave = DesktopShellGuards.TryGetJsonBool(args, "open", true);

        var downloaded = await peer.DownloadContentToTempAsync(contentUrl, filename);
        try
        {
            if (IsDisposed) return new JsonObject { ["saved"] = false, ["opened"] = false };

            var (defaultExt, filter) = DesktopShellGuards.BuildSafeSaveFileDialogFilter(filename);
            using var dialog = new SaveFileDialog
            {
                FileName = filename,
                OverwritePrompt = true,
                Filter = filter
            };
            if (!string.IsNullOrEmpty(defaultExt))
            {
                dialog.DefaultExt = defaultExt;
            }

            if (dialog.ShowDialog(this) != DialogResult.OK || string.IsNullOrWhiteSpace(dialog.FileName))
            {
                return new JsonObject { ["saved"] = false, ["opened"] = false };
            }

            File.Copy(downloaded, dialog.FileName, overwrite: true);
            DesktopShellGuards.TryWriteMarkOfTheWeb(dialog.FileName);

            var opened = false;
            if (openAfterSave)
            {
                if (DesktopShellGuards.IsDangerousExternalFileExtension(dialog.FileName))
                {
                    // Never ShellExecute potentially executable/script/shortcut files; reveal in Explorer instead.
                    try
                    {
                        var safeSelectArg = $"/select,\"{dialog.FileName.Replace("\"", string.Empty, StringComparison.Ordinal)}\"";
                        Process.Start(new ProcessStartInfo("explorer.exe", safeSelectArg) { UseShellExecute = false });
                    }
                    catch { /* best effort */ }
                    opened = false;
                }
                else
                {
                    Process.Start(new ProcessStartInfo(dialog.FileName) { UseShellExecute = true });
                    opened = true;
                }
            }
            return new JsonObject { ["saved"] = true, ["opened"] = opened };
        }
        finally
        {
            try { if (File.Exists(downloaded)) File.Delete(downloaded); } catch { /* best effort */ }
        }
    }

    private static JsonObject ExtractCuPermissionOptions(JsonObject args)
    {
        var body = new JsonObject();
        var source = args["options"] as JsonObject ?? args["payload"] as JsonObject ?? args;
        if (source["accessibility"] is JsonValue accVal && accVal.TryGetValue<bool>(out var acc))
        {
            body["accessibility"] = acc;
        }
        if (source["screen_recording"] is JsonValue srVal && srVal.TryGetValue<bool>(out var sr))
        {
            body["screen_recording"] = sr;
        }
        else if (source["screen-recording"] is JsonValue srDashVal && srDashVal.TryGetValue<bool>(out var srDash))
        {
            body["screen_recording"] = srDash;
        }
        return body;
    }

    private void PostToUi(Action action)
    {
        if (IsDisposed || !IsHandleCreated) return;
        try { BeginInvoke(action); }
        catch (ObjectDisposedException) { }
        catch (InvalidOperationException) { }
    }

    private void PickFiles(int id)
    {
        if (_pickingFiles)
        {
            DeliverBridge(new JsonObject { ["id"] = id, ["result"] = new JsonArray() });
            return;
        }

        var pageGen = _pageGeneration;
        var selGen = _fileSelectionGeneration;
        _pickingFiles = true;
        string[] paths;
        try
        {
            using var dialog = new OpenFileDialog
            {
                Multiselect = true,
                CheckFileExists = true,
                Title = "Attach files"
            };
            paths = dialog.ShowDialog(this) == DialogResult.OK ? dialog.FileNames : Array.Empty<string>();
        }
        finally
        {
            _pickingFiles = false;
        }

        if (IsDisposed || _pageGeneration != pageGen)
        {
            return;
        }
        if (_fileSelectionGeneration != selGen)
        {
            DeliverBridge(new JsonObject { ["id"] = id, ["result"] = new JsonArray() });
            return;
        }

        DeliverBridge(new JsonObject
        {
            ["id"] = id,
            ["result"] = RegisterFileChoices(paths)
        });
    }

    private JsonArray RegisterFileChoices(IEnumerable<string> paths)
    {
        var arr = new JsonArray();
        foreach (var path in paths)
        {
            var entry = new JsonObject { ["name"] = Path.GetFileName(path) };
            try
            {
                var info = new FileInfo(path);
                if (info.Exists && !info.Attributes.HasFlag(FileAttributes.Directory))
                {
                    var token = Guid.NewGuid().ToString();
                    _selectedFiles[token] = info.FullName;
                    entry["token"] = token;
                    entry["size"] = info.Length;
                }
            }
            catch { /* unreadable file stays without token */ }
            arr.Add(entry);
        }
        return arr;
    }

    private void DeliverBridge(JsonObject frame) => PushToWebView(frame);

    private void PushToWebView(JsonObject frame)
    {
        if (IsDisposed || _webView.CoreWebView2 is null) return;
        try { _webView.CoreWebView2.PostWebMessageAsJson(frame.ToJsonString()); }
        catch { /* ignore during teardown */ }
    }

    private async Task InvokeOnUiThreadAsync(Action action, TimeSpan timeout)
    {
        if (!IsDisposed && IsHandleCreated)
        {
            if (!InvokeRequired)
            {
                action();
                return;
            }

            var tcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            try
            {
                BeginInvoke(() =>
                {
                    try
                    {
                        action();
                    }
                    finally
                    {
                        tcs.TrySetResult(true);
                    }
                });
                await Task.WhenAny(tcs.Task, Task.Delay(timeout)).ConfigureAwait(false);
                return;
            }
            catch (ObjectDisposedException) { }
            catch (InvalidOperationException) { }
        }

        var sync = _uiSyncContext;
        if (sync is not null)
        {
            var tcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            sync.Post(_ =>
            {
                try
                {
                    action();
                }
                finally
                {
                    tcs.TrySetResult(true);
                }
            }, null);
            await Task.WhenAny(tcs.Task, Task.Delay(timeout)).ConfigureAwait(false);
            return;
        }

        if (!InvokeRequired)
        {
            action();
        }
    }

    internal async Task CloseForUpdateAsync()
    {
        await InvokeOnUiThreadAsync(() =>
        {
            Interlocked.Increment(ref _connectGeneration);
        }, TimeSpan.FromSeconds(2)).ConfigureAwait(false);

        Interlocked.Increment(ref _connectGeneration);

        // Shut down the local Cordis JVM/Node backend before installer runs so no files under
        // %LOCALAPPDATA%\Programs\Cordis are locked.
        var peer = Interlocked.Exchange(ref _channel, null);
        if (peer is not null)
        {
            await Task.Run(() =>
            {
                try { peer.Close(); } catch { /* ignore */ }
            }).ConfigureAwait(false);
        }

        await InvokeOnUiThreadAsync(() =>
        {
            _selectedFiles.Clear();
            if (!IsDisposed)
            {
                Close();
            }
            Application.Exit();
        }, TimeSpan.FromSeconds(5)).ConfigureAwait(false);
    }

    private void CloseChannel()
    {
        Interlocked.Increment(ref _connectGeneration);
        _pageGeneration++;
        _fileSelectionGeneration++;
        var peer = Interlocked.Exchange(ref _channel, null);
        peer?.Close();
        _selectedFiles.Clear();
    }
}
