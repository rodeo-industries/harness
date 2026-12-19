import AppKit
import AVFoundation
import Darwin
import UniformTypeIdentifiers
import WebKit

/// Security guard for externally saved attachments on macOS:
///   - Blocks automatic execution of dangerous/executable extensions, bundles, symlinks, and Mach-O/script payloads.
///   - Stamps `com.apple.quarantine` extended attributes on every saved attachment.
enum ExternalFileGuard {
    static let dangerousExtensions: Set<String> = [
        // macOS executables, scripts, installers, bundles, profiles, and internet/file shortcuts
        "app", "command", "sh", "zsh", "bash", "csh", "tcsh", "ksh", "fish", "tool",
        "scpt", "scptd", "applescript", "osascript",
        "pkg", "mpkg", "dmg", "iso", "img", "cdr", "sparseimage", "sparsebundle",
        "jar", "jnlp", "workflow", "action", "terminal",
        "inetloc", "webloc", "fileloc", "mobileconfig",
        "prefpane", "plugin", "qlgenerator", "saver", "service", "xpc",
        "dylib", "so", "bundle", "kext", "framework", "appex",
        // General scripting languages
        "py", "pyc", "pyo", "rb", "pl", "pm", "js", "mjs", "cjs", "ts", "php", "lua", "tcl", "awk", "sed",
        // Windows executables/scripts/shortcuts (defense-in-depth for cross-platform attachments)
        "exe", "com", "bat", "cmd", "ps1", "psm1", "psd1",
        "vbs", "vbe", "jse", "wsf", "wsh", "hta",
        "msi", "msp", "mst", "scr", "pif", "cpl", "msc",
        "lnk", "url", "reg", "inf", "scf",
        "appref-ms", "application", "gadget", "chm",
        "vhd", "vhdx", "dll", "ocx", "sys", "drv",
        "settingcontent-ms", "library-ms", "searchconnector-ms", "diagcab", "msix", "appx", "xbap", "xsl"
    ]

    static func isDangerousExtension(for url: URL) -> Bool {
        let name = url.lastPathComponent.trimmingCharacters(in: .whitespacesAndNewlines)
        if name.isEmpty || name.hasSuffix(".") {
            return true
        }
        let ext = url.pathExtension.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if ext.isEmpty {
            return true
        }
        return dangerousExtensions.contains(ext)
    }

    static func hasExecutableMagicBytes(at url: URL) -> Bool {
        url.withUnsafeFileSystemRepresentation { pathPtr -> Bool in
            guard let pathPtr else { return true }
            let fd = Darwin.open(pathPtr, O_RDONLY | O_NOFOLLOW)
            guard fd >= 0 else { return true }
            defer { Darwin.close(fd) }
            var header = [UInt8](repeating: 0, count: 4)
            let count = Darwin.read(fd, &header, header.count)
            guard count >= 2 else { return false }
            // Shebang script (#!)
            if header[0] == 0x23 && header[1] == 0x21 { return true }
            // PE/MZ executable
            if header[0] == 0x4D && header[1] == 0x5A { return true }
            guard count >= 4 else { return false }
            let magic = (UInt32(header[0]) << 24)
                | (UInt32(header[1]) << 16)
                | (UInt32(header[2]) << 8)
                | UInt32(header[3])
            switch magic {
            case 0xFEEDFACE, 0xCEFAEDFE, // Mach-O 32-bit
                 0xFEEDFACF, 0xCFFAEDFE, // Mach-O 64-bit
                 0xCAFEBABE, 0xBEBAFECA, // Mach-O universal / Java class
                 0xCAFEBABF, 0xBFBAFECA, // Mach-O universal 64-bit
                 0x7F454C46:             // ELF
                return true
            default:
                return false
            }
        }
    }

    static func isSafeToAutoOpen(_ url: URL) -> Bool {
        if isDangerousExtension(for: url) {
            return false
        }
        var st = stat()
        let statOk = url.withUnsafeFileSystemRepresentation { pathPtr -> Bool in
            guard let pathPtr else { return false }
            return Darwin.lstat(pathPtr, &st) == 0
        }
        guard statOk else { return false }
        // Reject symlinks, directories/bundles, FIFOs, sockets, and device nodes.
        guard (st.st_mode & S_IFMT) == S_IFREG else { return false }
        // Reject files with any POSIX execute permission bit.
        guard (st.st_mode & 0o111) == 0 else { return false }
        if let values = try? url.resourceValues(forKeys: [.isSymbolicLinkKey, .isDirectoryKey, .isPackageKey]) {
            if values.isSymbolicLink == true || values.isDirectory == true || values.isPackage == true {
                return false
            }
        }
        if hasExecutableMagicBytes(at: url) {
            return false
        }
        return true
    }

    static func stripExecutablePermissions(at url: URL) {
        url.withUnsafeFileSystemRepresentation { pathPtr in
            guard let pathPtr else { return }
            var st = stat()
            guard Darwin.lstat(pathPtr, &st) == 0, (st.st_mode & S_IFMT) == S_IFREG else { return }
            let cleaned = st.st_mode & ~mode_t(0o111)
            if cleaned != st.st_mode {
                _ = Darwin.chmod(pathPtr, cleaned)
            }
        }
    }

    @discardableResult
    static func applyQuarantineAttribute(to url: URL, appName: String = "Cordis") -> Bool {
        let timestamp = String(Int64(Date().timeIntervalSince1970), radix: 16)
        let uuid = UUID().uuidString
        let value = "0083;\(timestamp);\(appName);\(uuid)"
        let bytes = Array(value.utf8)
        return url.withUnsafeFileSystemRepresentation { pathPtr -> Bool in
            guard let pathPtr else { return false }
            return bytes.withUnsafeBytes { rawBuf in
                guard let base = rawBuf.baseAddress else { return false }
                return setxattr(pathPtr, "com.apple.quarantine", base, rawBuf.count, 0, XATTR_NOFOLLOW) == 0
            }
        }
    }
}

final class FileDropWebView: WKWebView {
    var acceptsFiles = false
    var onFileDrag: ((Bool) -> Void)?
    var onFileDrop: (([URL]) -> Void)?
    private var fileDragActive = false

    private func showFileDrag(_ active: Bool) {
        guard active != fileDragActive else { return }
        fileDragActive = active
        onFileDrag?(active)
    }

    private func fileURLs(_ sender: NSDraggingInfo) -> [URL] {
        sender.draggingPasteboard.readObjects(forClasses: [NSURL.self],
            options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
    }

    override func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        fileURLs(sender).isEmpty ? super.draggingEntered(sender) : draggingUpdated(sender)
    }

    override func draggingUpdated(_ sender: NSDraggingInfo) -> NSDragOperation {
        guard !fileURLs(sender).isEmpty else { return super.draggingUpdated(sender) }
        let accepted = acceptsFiles && sender.draggingSourceOperationMask.contains(.copy)
        showFileDrag(accepted)
        return accepted ? .copy : []
    }

    override func draggingExited(_ sender: NSDraggingInfo?) {
        showFileDrag(false)
        super.draggingExited(sender)
    }

    override func prepareForDragOperation(_ sender: NSDraggingInfo) -> Bool {
        fileURLs(sender).isEmpty ? super.prepareForDragOperation(sender) : acceptsFiles
    }

    override func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        showFileDrag(false)
        let urls = fileURLs(sender)
        guard !urls.isEmpty else { return super.performDragOperation(sender) }
        guard acceptsFiles else { return false }
        onFileDrop?(urls)
        return true
    }
}

/// Native macOS WebView shell navigating directly to http://127.0.0.1:<port>/ with strict origin pinning
/// and exposing the shared native-bridge.js window.cordisNative bridge for browser-client.js.
final class ChatPane: NSObject, WKScriptMessageHandler, WKNavigationDelegate, WKUIDelegate, WKDownloadDelegate {
    static let systemPaperColor = NSColor(name: nil) { appearance in
        let isDark = appearance.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua
        return isDark
            ? NSColor(srgbRed: 0x13 / 255.0, green: 0x13 / 255.0, blue: 0x12 / 255.0, alpha: 1)
            : NSColor(srgbRed: 0xfa / 255.0, green: 0xf9 / 255.0, blue: 0xf6 / 255.0, alpha: 1)
    }

    private static var appDisplayName: String {
        if let name = Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String, !name.isEmpty {
            return name
        }
        if let name = Bundle.main.object(forInfoDictionaryKey: "CFBundleName") as? String, !name.isEmpty {
            return name
        }
        return "Cordis"
    }

    let webView: FileDropWebView
    private let connect: () throws -> ServerConnection
    private let chooseFiles: (NSWindow, @escaping ([URL]) -> Void) -> Void
    private let openWebSource: (URL) -> Void
    var openSavedFile: (URL) -> Bool = { NSWorkspace.shared.open($0) }
    var revealSavedFile: (URL) -> Void = { NSWorkspace.shared.activateFileViewerSelecting([$0]) }
    var chooseSaveDestination: (NSSavePanel, NSWindow, @escaping (URL?) -> Void) -> Void = { panel, window, done in
        panel.beginSheetModal(for: window) { done($0 == .OK ? panel.url : nil) }
    }
    var onRequestLogin: (() -> Void)?
    var onRequestCancelLogin: (() -> Void)?
    var onRequestImportKey: (() -> Void)?
    private var connection: ServerConnection?
    private var closed = false
    private var isStartingConnection = false
    private var connectGeneration = 0
    private var selectedFiles: [String: URL] = [:]
    private var pageGeneration = 0
    private var fileSelectionGeneration = 0

    enum LoginStage {
        case idle
        case waitingForBrowser
        case exchanging
        case signedIn(email: String?, tenantName: String?)
    }

    var isClosed: Bool { closed }
    var isConnected: Bool { connection != nil || isStartingConnection }

    init(resources: URL? = Bundle.main.resourceURL,
         requireInitialLogin: Bool = false,
         chooseFiles: @escaping (NSWindow, @escaping ([URL]) -> Void) -> Void = ChatPane.openPanel,
         openWebSource: @escaping (URL) -> Void = { NSWorkspace.shared.open($0) },
         connect: @escaping () throws -> ServerConnection) {
        self.connect = connect
        self.chooseFiles = chooseFiles
        self.openWebSource = openWebSource
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        let bridgeSource = Self.loadPreloadBridgeScript(resources: resources)
        let preload = WKUserScript(source: bridgeSource, injectionTime: .atDocumentStart, forMainFrameOnly: true)
        config.userContentController.addUserScript(preload)
        webView = FileDropWebView(frame: .zero, configuration: config)
        super.init()
        if #available(macOS 13.3, *) {
            webView.isInspectable = true
        }
        webView.underPageBackgroundColor = Self.systemPaperColor
        config.userContentController.add(self, name: "cordisNative")
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.registerForDraggedTypes(webView.registeredDraggedTypes + [.fileURL])
        webView.onFileDrag = { [weak self] active in
            self?.webView.callAsyncJavaScript("window.chat?.fileDrag(active)", arguments: ["active": active],
                                              in: nil, in: .page, completionHandler: nil)
        }
        webView.onFileDrop = { [weak self] urls in
            guard let self else { return }
            let files = self.fileChoices(urls)
            self.webView.callAsyncJavaScript("window.chat?.addDroppedFiles(files)", arguments: ["files": files],
                                             in: nil, in: .page, completionHandler: nil)
        }
        if requireInitialLogin {
            renderLoginPage(stage: .idle, error: nil)
        } else {
            renderStartingPage()
            startConnection()
        }
    }

    private static func loadPreloadBridgeScript(resources: URL?) -> String {
        var candidates: [URL] = []
        if let resources {
            candidates.append(resources.appendingPathComponent("web/native-bridge.js"))
            candidates.append(resources.appendingPathComponent("native-bridge.js"))
        }
        if let bundleResources = Bundle.main.resourceURL {
            candidates.append(bundleResources.appendingPathComponent("web/native-bridge.js"))
        }
        for url in candidates {
            if let source = try? String(contentsOf: url, encoding: .utf8), !source.isEmpty {
                return source
            }
        }
        preconditionFailure("Missing shared web/native-bridge.js preload script.")
    }

    private static func escapeHTML(_ text: String) -> String {
        text.replacingOccurrences(of: "&", with: "&amp;")
            .replacingOccurrences(of: "<", with: "&lt;")
            .replacingOccurrences(of: ">", with: "&gt;")
            .replacingOccurrences(of: "\"", with: "&quot;")
            .replacingOccurrences(of: "'", with: "&#39;")
    }

    private func renderStartingPage() {
        let escapedTitle = Self.escapeHTML("Starting \(Self.appDisplayName)…")
        let html = """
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
              background: #faf9f6;
              color: #6c5d52;
              font: 17px/1.5 Georgia, "Times New Roman", serif;
            }
            .starting {
              display: inline-flex;
              align-items: center;
              gap: 12px;
            }
            .spinner {
              width: 16px;
              height: 16px;
              border: 2px solid rgba(108, 93, 82, 0.25);
              border-top-color: #6c5d52;
              border-radius: 50%;
              animation: spin 0.9s linear infinite;
            }
            @keyframes spin { to { transform: rotate(360deg); } }
            @media (prefers-color-scheme: dark) {
              body { background: #131312; color: #9c9c96; }
              .spinner {
                border-color: rgba(156, 156, 150, 0.25);
                border-top-color: #9c9c96;
              }
            }
          </style>
        </head>
        <body>
          <div class="starting"><span class="spinner" aria-hidden="true"></span><span>\(escapedTitle)</span></div>
        </body>
        </html>
        """
        webView.loadHTMLString(html, baseURL: nil)
    }

    func renderLoginPage(stage: LoginStage, error: String?) {
        let escapedApp = Self.escapeHTML(Self.appDisplayName)
        let errorBlock: String
        if let error, !error.isEmpty {
            let escapedErr = Self.escapeHTML(error).replacingOccurrences(of: "\n", with: "<br>")
            errorBlock = "<div class=\"err\">\(escapedErr)</div>"
        } else {
            errorBlock = ""
        }

        func stepRow(state: String, title: String, detail: String) -> String {
            let marker: String
            switch state {
            case "done":
                marker = "<span class=\"step-icon step-done\" aria-hidden=\"true\">&#10003;</span>"
            case "active":
                marker = "<span class=\"step-icon step-active\" aria-hidden=\"true\"><span class=\"spinner\"></span></span>"
            default:
                marker = "<span class=\"step-icon step-pending\" aria-hidden=\"true\"></span>"
            }
            return """
            <div class="step step-\(state)">
              \(marker)
              <div class="step-text">
                <div class="step-title">\(title)</div>
                <div class="step-detail">\(detail)</div>
              </div>
            </div>
            """
        }

        let heading: String
        let lead: String
        let actionBlock: String
        switch stage {
        case .idle:
            heading = "Sign in to \(escapedApp)"
            lead = "Sign in with your account in your browser to connect securely to the inference gateway."
            actionBlock = """
            <div class="actions">
              <a class="btn" href="cordis-action://login">Sign in to \(escapedApp)</a>
            </div>
            <p class="alt">Offline or managed key? <a href="cordis-action://import-key">Import key file…</a></p>
            """
        case .waitingForBrowser:
            heading = "Continue in your browser"
            lead = "We opened the sign-in page in your default browser. Finish signing in there and you’ll be brought right back here."
            actionBlock = """
            <div class="steps">
              \(stepRow(state: "active", title: "Confirm sign-in in your browser", detail: "Sign in with your account and authorize <strong>\(escapedApp)</strong>."))
              \(stepRow(state: "pending", title: "Save device key", detail: "Creates a revocable key stored in your Mac Keychain."))
              \(stepRow(state: "pending", title: "Open \(escapedApp)", detail: "Starts your local workspace automatically."))
            </div>
            <div class="actions">
              <a class="btn" href="cordis-action://login">Reopen Browser</a>
              <a class="btn btn-secondary" href="cordis-action://cancel-login">Cancel</a>
            </div>
            """
        case .exchanging:
            heading = "Completing sign-in…"
            lead = "Authorization received from your browser. Finishing setup now."
            actionBlock = """
            <div class="steps">
              \(stepRow(state: "done", title: "Browser authorization received", detail: "One-time sign-in code verified."))
              \(stepRow(state: "active", title: "Securing your device key", detail: "Exchanging code and saving key to Keychain…"))
              \(stepRow(state: "pending", title: "Open \(escapedApp)", detail: "Starts your local workspace automatically."))
            </div>
            <div class="actions">
              <a class="btn btn-secondary" href="cordis-action://cancel-login">Cancel</a>
            </div>
            """
        case .signedIn(let email, let tenantName):
            heading = "You’re signed in"
            let identityDetail: String
            if let email, !email.isEmpty {
                let escapedEmail = Self.escapeHTML(email)
                if let tenantName, !tenantName.isEmpty {
                    identityDetail = "Signed in as <strong>\(escapedEmail)</strong> (\(Self.escapeHTML(tenantName)))."
                } else {
                    identityDetail = "Signed in as <strong>\(escapedEmail)</strong>."
                }
            } else {
                identityDetail = "Device key saved securely in your Mac Keychain."
            }
            lead = "Starting your \(escapedApp) workspace now…"
            actionBlock = """
            <div class="steps">
              \(stepRow(state: "done", title: "Browser authorization received", detail: "One-time sign-in code verified."))
              \(stepRow(state: "done", title: "Account connected", detail: identityDetail))
              \(stepRow(state: "active", title: "Starting \(escapedApp)…", detail: "Launching local workspace and connecting to the inference gateway."))
            </div>
            """
        }

        let html = """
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
              font: 15px/1.55 -apple-system, BlinkMacSystemFont, system-ui, sans-serif;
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
            .lead {
              margin: 0 0 22px;
              color: #6c5d52;
            }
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
            .step-done {
              background: #e7f6ee;
              color: #1d6b42;
            }
            .step-active {
              background: transparent;
            }
            .step-pending {
              border: 2px solid #d5cec4;
              box-sizing: border-box;
              width: 16px;
              height: 16px;
              margin: 4px 3px 0;
            }
            .step-title {
              font-size: 14px;
              font-weight: 600;
              color: #1c1917;
              line-height: 1.35;
            }
            .step-pending .step-title { color: #8c7d72; font-weight: 500; }
            .step-detail {
              font-size: 13px;
              color: #6c5d52;
              line-height: 1.45;
              margin-top: 2px;
            }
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
            .alt {
              margin: 22px 0 0;
              font-size: 13px;
              color: #6c5d52;
            }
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
            <div class="brand">\(escapedApp)</div>
            <h1>\(heading)</h1>
            <p class="lead">\(lead)</p>
            \(errorBlock)
            \(actionBlock)
          </div>
        </body>
        </html>
        """
        webView.loadHTMLString(html, baseURL: nil)
    }

    private func renderStartupErrorPage(_ message: String) {
        let escapedTitle = Self.escapeHTML("Could not start \(Self.appDisplayName)")
        let escapedMessage = Self.escapeHTML(message)
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\n", with: "<br>")
        let keyHint = ""
        let html = """
        <!doctype html>
        <html lang="en">
        <head>
          <meta charset="utf-8">
          <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
          <style>
            :root { color-scheme: light dark; font: 15px/1.5 -apple-system, BlinkMacSystemFont, system-ui, sans-serif; }
            body { margin: 0; padding: 36px 32px; background: #faf9f6; color: #141413; }
            .card { max-width: 680px; }
            h2 { margin: 0 0 12px; font-size: 20px; color: #b3352c; }
            .detail { margin: 0 0 16px; padding: 12px 14px; border-radius: 8px; background: #fbe9e7; color: #6e1c16; white-space: pre-wrap; word-break: break-word; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 13px; }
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
            <h2>\(escapedTitle)</h2>
            <div class="detail">\(escapedMessage)</div>
            \(keyHint)
            <a class="btn" href="cordis-action://retry">Retry</a>
          </div>
        </body>
        </html>
        """
        webView.loadHTMLString(html, baseURL: nil)
    }

    private func startConnection() {
        guard !closed, !isStartingConnection else { return }
        isStartingConnection = true
        connectGeneration += 1
        let gen = connectGeneration
        let connector = self.connect
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            do {
                let conn = try connector()
                DispatchQueue.main.async {
                    guard let self, !self.closed, self.connectGeneration == gen else {
                        conn.close()
                        return
                    }
                    self.isStartingConnection = false
                    self.connection = conn
                    conn.monitorProcessExit { [weak self, weak activeConn = conn] message in
                        DispatchQueue.main.async {
                            guard let self, !self.closed, self.connection === activeConn else { return }
                            self.webView.callAsyncJavaScript("window.chat?.disconnect(message)",
                                                             arguments: ["message": message],
                                                             in: nil, in: .page, completionHandler: nil)
                        }
                    }
                    self.webView.load(URLRequest(url: conn.serverURL))
                }
            } catch {
                let message = error.localizedDescription
                DispatchQueue.main.async {
                    guard let self, !self.closed, self.connectGeneration == gen else { return }
                    self.isStartingConnection = false
                    self.renderStartupErrorPage(message)
                }
            }
        }
    }

    private func isAllowedAppPage(_ url: URL?) -> Bool {
        guard let conn = connection, let url, conn.isSameOrigin(url) else { return false }
        let path = url.path
        return path.isEmpty || path == "/" || path == "/index.html"
    }

    private func isSameOriginOrBlob(_ url: URL?) -> Bool {
        guard let url, let scheme = url.scheme?.lowercased() else { return false }
        if scheme == "blob" { return true }
        return connection?.isSameOrigin(url) == true
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        // Bind opaque picker tokens and drop state to the active page session; invalidate on any navigation/reload.
        self.webView.acceptsFiles = false
        pageGeneration += 1
        fileSelectionGeneration += 1
        selectedFiles.removeAll()
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        if action.shouldPerformDownload {
            if action.sourceFrame.isMainFrame,
               isAllowedAppPage(action.sourceFrame.request.url),
               isSameOriginOrBlob(action.request.url) {
                decisionHandler(.download)
            } else {
                decisionHandler(.cancel)
            }
            return
        }
        if connection == nil,
           action.navigationType == .linkActivated,
           action.sourceFrame.isMainFrame,
           action.targetFrame?.isMainFrame == true,
           action.sourceFrame.request.url?.absoluteString == "about:blank",
           let target = action.request.url?.absoluteString {
            if target == "cordis-action://retry" {
                decisionHandler(.cancel)
                renderStartingPage()
                startConnection()
                return
            }
            if target == "cordis-action://login" {
                decisionHandler(.cancel)
                onRequestLogin?()
                return
            }
            if target == "cordis-action://cancel-login" {
                decisionHandler(.cancel)
                onRequestCancelLogin?()
                return
            }
            if target == "cordis-action://import-key" {
                decisionHandler(.cancel)
                onRequestImportKey?()
                return
            }
        }
        if action.navigationType == .linkActivated,
           action.sourceFrame.isMainFrame,
           isAllowedAppPage(action.sourceFrame.request.url),
           let url = action.request.url,
           let scheme = url.scheme?.lowercased(),
           ["http", "https"].contains(scheme),
           url.host != nil, url.user == nil, url.password == nil,
           connection?.isSameOrigin(url) != true {
            decisionHandler(.cancel)
            openWebSource(url)
            return
        }
        if action.targetFrame?.isMainFrame == true, isAllowedAppPage(action.request.url) {
            decisionHandler(.allow)
            return
        }
        // Allow same-origin video-viewer.html or blob: URLs inside subframes (unified web preview drawer).
        if action.targetFrame?.isMainFrame == false,
           let url = action.request.url,
           let scheme = url.scheme?.lowercased(),
           scheme == "blob" || (connection?.isSameOrigin(url) == true && url.path == "/video-viewer.html") {
            decisionHandler(.allow)
            return
        }
        // Allow initial starting/startup-error HTML pages only while connection == nil.
        if connection == nil, action.targetFrame?.isMainFrame == true, action.request.url?.absoluteString == "about:blank" {
            decisionHandler(.allow)
            return
        }
        decisionHandler(.cancel)
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationResponse: WKNavigationResponse,
                 decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        let url = navigationResponse.response.url
        if !navigationResponse.canShowMIMEType {
            decisionHandler(isSameOriginOrBlob(url) ? .download : .cancel)
            return
        }
        if navigationResponse.isForMainFrame, isAllowedAppPage(url) {
            decisionHandler(.allow)
            return
        }
        if !navigationResponse.isForMainFrame,
           let url,
           let scheme = url.scheme?.lowercased(),
           scheme == "blob" || (connection?.isSameOrigin(url) == true && url.path == "/video-viewer.html") {
            decisionHandler(.allow)
            return
        }
        if connection == nil, navigationResponse.isForMainFrame, url?.absoluteString == "about:blank" {
            decisionHandler(.allow)
            return
        }
        decisionHandler(.cancel)
    }

    func webView(_ webView: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) {
        download.delegate = self
    }

    func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) {
        download.delegate = self
    }

    func download(_ download: WKDownload,
                  willPerformHTTPRedirection response: HTTPURLResponse,
                  newRequest request: URLRequest,
                  decisionHandler: @escaping (WKDownload.RedirectPolicy) -> Void) {
        decisionHandler(connection?.isSameOrigin(request.url) == true ? .allow : .cancel)
    }

    func download(_ download: WKDownload,
                  decideDestinationUsing response: URLResponse,
                  suggestedFilename: String,
                  completionHandler: @escaping (URL?) -> Void) {
        DispatchQueue.main.async { [weak self] in
            guard let self, !self.closed, let window = self.webView.window, window.attachedSheet == nil else {
                completionHandler(nil)
                return
            }
            let rawName = suggestedFilename.trimmingCharacters(in: .whitespacesAndNewlines)
            let candidate = rawName.isEmpty ? "download" : URL(fileURLWithPath: rawName).lastPathComponent
            let filename = (candidate.isEmpty || candidate == "." || candidate == "..") ? "download" : candidate
            self.presentSavePanel(filename: filename, in: window) { [weak self] destination in
                guard let self, !self.closed else {
                    completionHandler(nil)
                    return
                }
                completionHandler(destination)
            }
        }
    }

    func webView(_ webView: WKWebView,
                 runJavaScriptAlertPanelWithMessage message: String,
                 initiatedByFrame frame: WKFrameInfo,
                 completionHandler: @escaping () -> Void) {
        guard !closed,
              frame.isMainFrame,
              isAllowedAppPage(frame.request.url),
              let window = webView.window,
              window.attachedSheet == nil else {
            completionHandler()
            return
        }
        let alert = NSAlert()
        alert.messageText = Self.appDisplayName
        alert.informativeText = message
        alert.addButton(withTitle: "OK")
        alert.beginSheetModal(for: window) { _ in
            completionHandler()
        }
    }

    func webView(_ webView: WKWebView,
                 runJavaScriptConfirmPanelWithMessage message: String,
                 initiatedByFrame frame: WKFrameInfo,
                 completionHandler: @escaping (Bool) -> Void) {
        guard !closed,
              frame.isMainFrame,
              isAllowedAppPage(frame.request.url),
              let window = webView.window,
              window.attachedSheet == nil else {
            completionHandler(false)
            return
        }
        let alert = NSAlert()
        alert.messageText = Self.appDisplayName
        alert.informativeText = message
        alert.addButton(withTitle: "OK")
        alert.addButton(withTitle: "Cancel")
        alert.beginSheetModal(for: window) { response in
            completionHandler(response == .alertFirstButtonReturn)
        }
    }

    func webView(_ webView: WKWebView,
                 runJavaScriptTextInputPanelWithPrompt prompt: String,
                 defaultText: String?,
                 initiatedByFrame frame: WKFrameInfo,
                 completionHandler: @escaping (String?) -> Void) {
        guard !closed,
              frame.isMainFrame,
              isAllowedAppPage(frame.request.url),
              let window = webView.window,
              window.attachedSheet == nil else {
            completionHandler(nil)
            return
        }
        let alert = NSAlert()
        alert.messageText = Self.appDisplayName
        alert.informativeText = prompt
        let input = NSTextField(frame: NSRect(x: 0, y: 0, width: 280, height: 24))
        input.stringValue = defaultText ?? ""
        alert.accessoryView = input
        alert.addButton(withTitle: "OK")
        alert.addButton(withTitle: "Cancel")
        alert.window.initialFirstResponder = input
        alert.beginSheetModal(for: window) { response in
            completionHandler(response == .alertFirstButtonReturn ? input.stringValue : nil)
        }
    }

    func webView(_ webView: WKWebView,
                 requestMediaCapturePermissionFor origin: WKSecurityOrigin,
                 initiatedByFrame frame: WKFrameInfo,
                 type: WKMediaCaptureType,
                 decisionHandler: @escaping (WKPermissionDecision) -> Void) {
        guard type == .microphone,
              frame.isMainFrame,
              isAllowedAppPage(frame.request.url) else {
            decisionHandler(.deny)
            return
        }
        decisionHandler(.grant)
    }

    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        guard message.frameInfo.isMainFrame,
              isAllowedAppPage(message.frameInfo.request.url),
              let conn = connection,
              let body = message.body as? [String: Any],
              let id = body["id"] as? Int,
              let method = body["method"] as? String else { return }
        let args = body["args"] as? [String: Any] ?? [:]

        switch method {
        case "bootstrap":
            var result: [String: Any] = [
                "platform": "macos",
                "capabilities": [
                    "nativePicker": true,
                    "nativeReload": conn.hasMasterToken,
                    "nativeStaging": conn.isLoopback,
                    "nativeMicSettings": true,
                    "nativeOpenExternal": true
                ]
            ]
            if let tok = conn.clientToken {
                result["token"] = tok
            }
            deliver(["id": id, "result": result])

        case "setDropEnabled":
            webView.acceptsFiles = args["enabled"] as? Bool ?? false

        case "pickFiles":
            pickFiles(id)

        case "releaseFiles":
            for token in args["tokens"] as? [String] ?? [] {
                selectedFiles.removeValue(forKey: token)
            }
            deliver(["id": id, "result": true])

        case "stageToken":
            guard conn.isLoopback else {
                deliver(["id": id, "error": ["message": "Native file staging is disabled for non-loopback origins."]])
                return
            }
            guard let token = args["token"] as? String, let fileURL = selectedFiles[token] else {
                deliver(["id": id, "error": ["message": "Select the attachments again."]])
                return
            }
            let index = args["index"] as? Int ?? 1
            let count = args["count"] as? Int ?? 1
            let gen = pageGeneration
            dispatchAsync(id: id, expectedPageGen: gen) { [weak self] in
                let stageId = try await conn.stageFile(at: fileURL, index: index, count: count) { ev in
                    DispatchQueue.main.async {
                        guard let self, !self.closed, self.pageGeneration == gen else { return }
                        self.deliver(["id": id, "event": ev])
                    }
                }
                return ["stage-id": stageId]
            }

        case "cancelStage":
            conn.cancelActiveStage()

        case "setPresentation":
            let presentation = args["presentation"] as? [String: Any]
            if let title = presentation?["name"] as? String, !title.isEmpty {
                webView.window?.title = title
            }

        case "setTheme":
            applyNativeTheme(args["theme"] as? [String: Any] ?? args)

        case "reloadPlugins":
            let pluginId = args["id"] as? String
            dispatchAsync(id: id) { try await conn.reloadPlugins(id: pluginId) }

        case "cuPromptPermissions":
            let rawOptions = (args["options"] as? [String: Any]) ?? args
            var options: [String: Any] = [:]
            if let ax = rawOptions["accessibility"] as? Bool {
                options["accessibility"] = ax
            }
            if let sr = (rawOptions["screen_recording"] as? Bool) ?? (rawOptions["screen-recording"] as? Bool) {
                options["screen_recording"] = sr
            }
            dispatchAsync(id: id) { try await conn.cuPromptPermissions(options: options) }

        case "cuSetPolicy":
            let rawUpdates = (args["updates"] as? [String: Any]) ?? args
            dispatchAsync(id: id) { try await conn.cuSetPolicy(updates: rawUpdates) }

        case "openExternalFile":
            openExternalFile(conn: conn, id: id, args: args)

        case "openExternal":
            guard let raw = args["url"] as? String,
                  let url = URL(string: raw.trimmingCharacters(in: .whitespacesAndNewlines)),
                  url.scheme?.lowercased() == "https",
                  url.host != nil,
                  url.user == nil,
                  url.password == nil else {
                deliver(["id": id, "error": ["message": "Expected a valid https URL without embedded credentials."]])
                return
            }
            openWebSource(url)
            deliver(["id": id, "result": true])

        case "clearFiles":
            fileSelectionGeneration += 1
            selectedFiles.removeAll()
            deliver(["id": id, "result": true])

        case "microphoneStatus":
            let status = AVCaptureDevice.authorizationStatus(for: .audio)
            let label: String
            switch status {
            case .authorized: label = "authorized"
            case .denied: label = "denied"
            case .restricted: label = "restricted"
            case .notDetermined: label = "not-determined"
            @unknown default: label = "unknown"
            }
            deliver(["id": id, "result": label])

        case "openMicrophoneSettings":
            if let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Microphone") {
                NSWorkspace.shared.open(url)
            }
            deliver(["id": id, "result": true])

        default:
            deliver(["id": id, "error": ["message": "Unsupported native bridge method: \(method)"]])
        }
    }

    private func dispatchAsync(id: Int, expectedPageGen: Int? = nil, work: @escaping () async throws -> Any) {
        Task { [weak self] in
            do {
                let result = try await work()
                DispatchQueue.main.async {
                    guard let self, !self.closed else { return }
                    if let expectedPageGen, self.pageGeneration != expectedPageGen { return }
                    self.deliver(["id": id, "result": result])
                }
            } catch let err as ChatError {
                DispatchQueue.main.async {
                    guard let self, !self.closed else { return }
                    if let expectedPageGen, self.pageGeneration != expectedPageGen { return }
                    self.deliver(["id": id, "error": err.frameError])
                }
            } catch {
                DispatchQueue.main.async {
                    guard let self, !self.closed else { return }
                    if let expectedPageGen, self.pageGeneration != expectedPageGen { return }
                    self.deliver(["id": id, "error": ["message": error.localizedDescription]])
                }
            }
        }
    }

    private func openExternalFile(conn: ServerConnection, id: Int, args: [String: Any]) {
        guard let contentURL = (args["contentUrl"] as? String) ?? (args["content-url"] as? String),
              !contentURL.isEmpty else {
            deliver(["id": id, "error": ["message": "Missing attachment download URL."]])
            return
        }
        let rawName = (args["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let filename = (rawName?.isEmpty == false) ? URL(fileURLWithPath: rawName!).lastPathComponent : "attachment"
        let openAfterSave = (args["open"] as? Bool) ?? true
        let gen = pageGeneration

        Task { [weak self] in
            do {
                let tempPath = try await conn.downloadSource(contentURL: contentURL, filename: filename)
                let sourceURL = URL(fileURLWithPath: tempPath)
                await MainActor.run {
                    guard let self, !self.closed, self.pageGeneration == gen, let window = self.webView.window else {
                        try? FileManager.default.removeItem(at: sourceURL)
                        return
                    }
                    self.presentSavePanel(filename: filename, in: window) { [weak self] destination in
                        defer { try? FileManager.default.removeItem(at: sourceURL) }
                        guard let self, !self.closed, self.pageGeneration == gen else { return }
                        guard let destination else {
                            self.deliver(["id": id, "result": ["saved": false, "opened": false]])
                            return
                        }
                        do {
                            let files = FileManager.default
                            let stage = destination.deletingLastPathComponent()
                                .appendingPathComponent(".cordis-" + UUID().uuidString)
                            defer { try? files.removeItem(at: stage) }
                            try files.copyItem(at: sourceURL, to: stage)
                            ExternalFileGuard.stripExecutablePermissions(at: stage)
                            ExternalFileGuard.applyQuarantineAttribute(to: stage, appName: Self.appDisplayName)
                            if files.fileExists(atPath: destination.path) {
                                _ = try files.replaceItemAt(destination, withItemAt: stage)
                            } else {
                                try files.moveItem(at: stage, to: destination)
                            }
                            ExternalFileGuard.applyQuarantineAttribute(to: destination, appName: Self.appDisplayName)
                            var opened = false
                            if openAfterSave {
                                if ExternalFileGuard.isSafeToAutoOpen(destination) {
                                    opened = self.openSavedFile(destination)
                                } else {
                                    self.revealSavedFile(destination)
                                    opened = false
                                }
                            }
                            self.deliver(["id": id, "result": ["saved": true, "opened": opened]])
                        } catch {
                            self.deliver(["id": id, "error": ["message": error.localizedDescription]])
                        }
                    }
                }
            } catch let err as ChatError {
                DispatchQueue.main.async {
                    guard let self, !self.closed, self.pageGeneration == gen else { return }
                    self.deliver(["id": id, "error": err.frameError])
                }
            } catch {
                DispatchQueue.main.async {
                    guard let self, !self.closed, self.pageGeneration == gen else { return }
                    self.deliver(["id": id, "error": ["message": error.localizedDescription]])
                }
            }
        }
    }

    private func deliver(_ frame: [String: Any]) {
        guard !closed else { return }
        webView.callAsyncJavaScript("window.__cordisNativeDeliver?.(frame)", arguments: ["frame": frame],
                                    in: nil, in: .page, completionHandler: nil)
    }

    private func pickFiles(_ id: Int) {
        guard let window = webView.window, window.attachedSheet == nil else {
            deliver(["id": id, "result": []])
            return
        }
        let gen = pageGeneration
        let selGen = fileSelectionGeneration
        chooseFiles(window) { [weak self] urls in
            guard let self, !self.closed, self.pageGeneration == gen else { return }
            guard self.fileSelectionGeneration == selGen else {
                self.deliver(["id": id, "result": []])
                return
            }
            self.deliver(["id": id, "result": self.fileChoices(urls)])
        }
    }

    private func fileChoices(_ urls: [URL]) -> [[String: Any]] {
        urls.map { url in
            var file: [String: Any] = ["name": url.lastPathComponent]
            if let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey]),
               values.isRegularFile == true {
                let token = UUID().uuidString
                selectedFiles[token] = url
                file["token"] = token
                file["size"] = values.fileSize
            }
            return file
        }
    }

    private static func openPanel(_ window: NSWindow, completed: @escaping ([URL]) -> Void) {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = true
        panel.beginSheetModal(for: window) { response in
            completed(response == .OK ? panel.urls : [])
        }
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        self.webView.acceptsFiles = false
        pageGeneration += 1
        fileSelectionGeneration += 1
        selectedFiles.removeAll()
        webView.reload()
    }

    private func presentSavePanel(filename: String, in window: NSWindow, done: @escaping (URL?) -> Void) {
        let panel = NSSavePanel()
        panel.nameFieldStringValue = filename
        let ext = URL(fileURLWithPath: filename).pathExtension
        if !ext.isEmpty, let utType = UTType(filenameExtension: ext) {
            panel.allowedContentTypes = [utType]
        }
        chooseSaveDestination(panel, window, done)
    }

    func adjustZoom(by delta: CGFloat) {
        let next = ((webView.pageZoom + delta) * 10).rounded() / 10
        webView.pageZoom = min(2.0, max(0.5, next))
    }

    func resetZoom() {
        webView.pageZoom = 1.0
    }

    func checkGenerating(timeout: TimeInterval = 0.5, completion: @escaping (Bool) -> Void) {
        guard !closed, connection != nil else {
            completion(false)
            return
        }
        var finished = false
        let finish: (Bool) -> Void = { generating in
            guard !finished else { return }
            finished = true
            completion(generating)
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + timeout) {
            finish(false)
        }
        webView.evaluateJavaScript("Boolean(document.getElementById('stop')) && !document.getElementById('stop').hidden") { result, error in
            DispatchQueue.main.async {
                guard error == nil, let generating = result as? Bool else {
                    finish(false)
                    return
                }
                finish(generating)
            }
        }
    }

    private static func parseHexColor(_ raw: String?) -> NSColor? {
        guard let raw else { return nil }
        let s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard s.count == 7, s.hasPrefix("#"), let value = UInt32(s.dropFirst(), radix: 16) else { return nil }
        let r = CGFloat((value >> 16) & 0xFF) / 255.0
        let g = CGFloat((value >> 8) & 0xFF) / 255.0
        let b = CGFloat(value & 0xFF) / 255.0
        return NSColor(srgbRed: r, green: g, blue: b, alpha: 1.0)
    }

    private func applyNativeTheme(_ theme: [String: Any]) {
        let mode = (theme["theme"] as? String)?.lowercased() ?? "system"
        let resolved = (theme["resolved"] as? String)?.lowercased()
        let bgLight = Self.parseHexColor(theme["bgLight"] as? String)
        let bgDark = Self.parseHexColor(theme["bgDark"] as? String)
        if let window = webView.window {
            switch mode {
            case "dark":
                window.appearance = NSAppearance(named: .darkAqua)
            case "light":
                window.appearance = NSAppearance(named: .aqua)
            default:
                window.appearance = nil
            }
        }
        let color: NSColor
        if mode == "dark" || (mode == "system" && resolved == "dark") {
            color = bgDark ?? NSColor(srgbRed: 0x13 / 255.0, green: 0x13 / 255.0, blue: 0x12 / 255.0, alpha: 1)
        } else if mode == "light" || (mode == "system" && resolved == "light") {
            color = bgLight ?? NSColor(srgbRed: 0xfa / 255.0, green: 0xf9 / 255.0, blue: 0xf6 / 255.0, alpha: 1)
        } else {
            color = Self.systemPaperColor
        }
        webView.window?.backgroundColor = color
        webView.underPageBackgroundColor = color
    }

    func retryStartupIfFailed() {
        guard !closed, connection == nil, !isStartingConnection else { return }
        renderStartingPage()
        startConnection()
    }

    func restartConnection(signedInEmail: String? = nil, tenantName: String? = nil) {
        guard !closed else { return }
        isStartingConnection = false
        connectGeneration += 1
        pageGeneration += 1
        fileSelectionGeneration += 1
        selectedFiles.removeAll()
        let prev = connection
        connection = nil
        if let prev {
            DispatchQueue.global(qos: .utility).async { prev.close() }
        }
        if signedInEmail != nil || tenantName != nil {
            renderLoginPage(stage: .signedIn(email: signedInEmail, tenantName: tenantName), error: nil)
        } else {
            renderStartingPage()
        }
        startConnection()
    }

    func disconnectAndShowLogin(error: String? = nil) {
        guard !closed else { return }
        isStartingConnection = false
        connectGeneration += 1
        pageGeneration += 1
        fileSelectionGeneration += 1
        selectedFiles.removeAll()
        let prev = connection
        connection = nil
        if let prev {
            DispatchQueue.global(qos: .utility).async { prev.close() }
        }
        renderLoginPage(stage: .idle, error: error)
    }

    func reloadPlugins() {
        webView.callAsyncJavaScript("window.chat?.reloadPlugins()", arguments: [:],
                                    in: nil, in: .page, completionHandler: nil)
    }

    func close() {
        closed = true
        isStartingConnection = false
        connectGeneration += 1
        pageGeneration += 1
        fileSelectionGeneration += 1
        webView.configuration.userContentController.removeScriptMessageHandler(forName: "cordisNative")
        selectedFiles.removeAll()
        let conn = connection
        connection = nil
        conn?.close()
    }
}
