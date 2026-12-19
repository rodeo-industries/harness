import Foundation
import Darwin

struct ChatError: LocalizedError {
    let message: String
    let fields: [String: Any]
    init(_ message: String, fields: [String: Any] = [:]) {
        self.message = message
        self.fields = fields
    }
    var errorDescription: String? { message }
    var frameError: [String: Any] {
        var result = fields
        result["message"] = message
        return result
    }
}

// Reject all HTTP redirects so Bearer tokens and upload bodies can never leak cross-origin.
private final class NoRedirectDelegate: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

private final class UploadTaskDelegate: NSObject, URLSessionTaskDelegate {
    private let filename: String
    private let index: Int
    private let count: Int
    private let fileSize: Int64
    private let onProgress: ([String: Any]) -> Void
    private let lock = NSLock()
    private var lastEmitNanos: UInt64 = 0
    private var lastBytes: Int64 = 0
    private let throttleNanos: UInt64 = 100_000_000

    init(filename: String, index: Int, count: Int, fileSize: Int, onProgress: @escaping ([String: Any]) -> Void) {
        self.filename = filename
        self.index = index
        self.count = count
        self.fileSize = Int64(fileSize)
        self.onProgress = onProgress
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    didSendBodyData bytesSent: Int64,
                    totalBytesSent: Int64,
                    totalBytesExpectedToSend: Int64) {
        let total = fileSize > 0 ? fileSize : (totalBytesExpectedToSend > 0 ? totalBytesExpectedToSend : 0)
        let sent = total > 0 ? min(totalBytesSent, total) : totalBytesSent
        let now = DispatchTime.now().uptimeNanoseconds
        let shouldEmit = lock.withLock { () -> Bool in
            guard sent > lastBytes else { return false }
            if now - lastEmitNanos < throttleNanos && (total <= 0 || sent < total) {
                return false
            }
            lastEmitNanos = now
            lastBytes = sent
            return true
        }
        guard shouldEmit else { return }
        onProgress([
            "type": "upload",
            "name": filename,
            "index": index,
            "count": count,
            "bytes": sent,
            "size": total
        ])
    }
}

/// Manages the loopback HTTP/1.1 + SSE Cordis server connection for the native macOS shell.
/// Security invariants:
///   - Keeps masterToken (:scope :admin) strictly native (never exposed to WebView JS)
///   - Passes only a non-expiring :client desktopToken (principal "desktop:<uuid>") to WebView JS
///   - Streams file uploads from disk to /v1/workspace/files with the desktopToken
///   - Rejects all HTTP redirects and cookies
final class ServerConnection: @unchecked Sendable {
    let serverURL: URL
    let baseURL: String
    let isLoopback: Bool
    private let serverScheme: String
    private let serverHost: String
    private let serverPort: Int
    private let masterToken: String?
    private let desktopToken: String?
    private let process: Process?
    private let stdinHandle: FileHandle?
    private let apiSession: URLSession
    private let uploadSession: URLSession
    private let tempDir: URL
    private let lock = NSLock()
    private var activeStageTasks: [UUID: URLSessionTask] = [:]
    private var closed = false

    var hasMasterToken: Bool { masterToken != nil }
    var clientToken: String? { desktopToken }

    init(serverURL: URL, masterToken: String?, desktopToken: String?,
         process: Process? = nil, stdinHandle: FileHandle? = nil) throws {
        guard let scheme = serverURL.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              let host = serverURL.host?.lowercased(), !host.isEmpty else {
            throw ChatError("Invalid Cordis server URL: \(serverURL.absoluteString)")
        }
        let port = serverURL.port ?? (scheme == "https" ? 443 : 80)
        self.serverURL = serverURL
        self.baseURL = serverURL.absoluteString.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        self.serverScheme = scheme
        self.serverHost = host
        self.serverPort = port
        self.isLoopback = Self.isLoopbackHost(host)
        self.masterToken = (masterToken?.isEmpty == false) ? masterToken : nil
        self.desktopToken = (desktopToken?.isEmpty == false) ? desktopToken : nil
        self.process = process
        self.stdinHandle = stdinHandle

        let apiCfg = URLSessionConfiguration.ephemeral
        apiCfg.timeoutIntervalForRequest = 30
        apiCfg.httpCookieStorage = nil
        apiCfg.httpShouldSetCookies = false
        self.apiSession = URLSession(configuration: apiCfg, delegate: NoRedirectDelegate(), delegateQueue: nil)

        let upCfg = URLSessionConfiguration.ephemeral
        upCfg.timeoutIntervalForRequest = 300
        upCfg.timeoutIntervalForResource = 300
        upCfg.httpCookieStorage = nil
        upCfg.httpShouldSetCookies = false
        self.uploadSession = URLSession(configuration: upCfg, delegate: NoRedirectDelegate(), delegateQueue: nil)

        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("cordis-http-previews-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true,
                                                attributes: [.posixPermissions: 0o700])
        self.tempDir = dir
    }

    static func isLoopbackHost(_ host: String) -> Bool {
        let lower = host.lowercased()
        return lower == "127.0.0.1" || lower == "localhost" || lower == "::1" || lower == "[::1]"
    }

    func isSameOrigin(_ url: URL?) -> Bool {
        guard let url,
              let scheme = url.scheme?.lowercased(),
              let host = url.host?.lowercased(),
              url.user == nil, url.password == nil else {
            return false
        }
        let port = url.port ?? (scheme == "https" ? 443 : 80)
        return scheme == serverScheme && host == serverHost && port == serverPort
    }

    static func parseServerArgument() -> String? {
        let args = CommandLine.arguments
        if let idx = args.firstIndex(of: "--server"), idx + 1 < args.count {
            return args[idx + 1]
        }
        if let env = ProcessInfo.processInfo.environment["CORDIS_SERVER_URL"], !env.isEmpty {
            return env
        }
        return nil
    }

    static func parseStartupManifest(_ text: String) -> [String] {
        text.split(whereSeparator: \.isNewline)
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty && !$0.hasPrefix("#") }
    }

    private static func mintDesktopSession(baseURL: String, masterToken: String) -> (desktopToken: String?, isMasterValid: Bool) {
        guard let url = URL(string: baseURL.trimmingCharacters(in: CharacterSet(charactersIn: "/")) + "/auth/desktop-session") else {
            return (nil, true)
        }
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 10
        cfg.httpCookieStorage = nil
        cfg.httpShouldSetCookies = false
        let sess = URLSession(configuration: cfg, delegate: NoRedirectDelegate(), delegateQueue: nil)
        defer { sess.invalidateAndCancel() }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("Bearer \(masterToken)", forHTTPHeaderField: "Authorization")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = Data("{}".utf8)
        let sem = DispatchSemaphore(value: 0)
        var minted: String?
        var masterOk = true
        sess.dataTask(with: req) { data, resp, _ in
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            if (200...299).contains(code), let data,
               let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
               let tok = obj["token"] as? String, !tok.isEmpty {
                minted = tok
            } else if code == 403 {
                // Never expose masterToken to WebView JS on 403 (could be Host/Origin or non-admin rejection).
                masterOk = false
            }
            sem.signal()
        }.resume()
        _ = sem.wait(timeout: .now() + 10)
        return (minted, masterOk)
    }

    static func connectRemote(serverURL rawURL: String, masterToken: String?, desktopToken: String?) throws -> ServerConnection {
        guard let url = URL(string: rawURL) else {
            throw ChatError("Invalid server URL: \(rawURL)")
        }
        var effectiveMaster = (masterToken?.isEmpty == false) ? masterToken : nil
        var effectiveDesktop = (desktopToken?.isEmpty == false) ? desktopToken : nil
        if effectiveDesktop == nil, let m = effectiveMaster {
            let result = mintDesktopSession(baseURL: rawURL, masterToken: m)
            effectiveDesktop = result.desktopToken
            if !result.isMasterValid {
                effectiveMaster = nil
            }
        }
        return try ServerConnection(serverURL: url, masterToken: effectiveMaster, desktopToken: effectiveDesktop)
    }

    static func parseWorkspaceArgument() -> String? {
        let args = CommandLine.arguments
        if let idx = args.firstIndex(of: "--workspace"), idx + 1 < args.count {
            let ws = args[idx + 1].trimmingCharacters(in: .whitespacesAndNewlines)
            return ws.isEmpty ? nil : ws
        }
        for arg in args where arg.hasPrefix("--workspace=") {
            let ws = String(arg.dropFirst("--workspace=".count)).trimmingCharacters(in: .whitespacesAndNewlines)
            if !ws.isEmpty { return ws }
        }
        return nil
    }

    static func spawnLocalServer(resources: URL) throws -> ServerConnection {
        var env = ProcessInfo.processInfo.environment
        if let ws = parseWorkspaceArgument() {
            env["CORDIS_WORKSPACE"] = ws
        }
        env["CORDIS_DESKTOP_PID"] = String(ProcessInfo.processInfo.processIdentifier)
        if let launcher = Bundle.main.object(forInfoDictionaryKey: "CordisDevelopmentLauncher") as? String {
            let child = Process()
            child.executableURL = URL(fileURLWithPath: launcher)
            child.arguments = ["--owner-eof"]
            if let tools = Bundle.main.object(forInfoDictionaryKey: "CordisDevelopmentTools") as? String {
                env["PATH"] = tools + ":" + (env["PATH"] ?? "/usr/bin:/bin")
            }
            let embeddedKey = resources.appendingPathComponent("OpenRouter.key")
            if FileManager.default.fileExists(atPath: embeddedKey.path) {
                env["OPENROUTER_API_KEY"] = try String(contentsOf: embeddedKey, encoding: .utf8)
                    .trimmingCharacters(in: .whitespacesAndNewlines)
            }
            child.environment = env
            return try spawnLocalServer(process: child)
        }

        let builtWith = try? String(contentsOf: resources.appendingPathComponent("build-jdk"),
                                    encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines)
        let bundledJava = resources.appendingPathComponent("runtimes/java/bin/java")
        var java = [env["JAVA_HOME"], builtWith].compactMap { $0 }.map { $0 + "/bin/java" }
            .first(where: FileManager.default.isExecutableFile(atPath:)) ?? "/usr/bin/java"
        var jvmOptions: [String] = ["--enable-native-access=ALL-UNNAMED"]
        let plugins = resources.appendingPathComponent("plugins")
        var pluginPaths = [plugins.path]
        var startup = [
            "settings", "secrets", "llm/libraries", "llm/common", "llm/provider", "llm/provider/openai",
            "llm/sqlite", "llm/sandbox", "llm/tools", "llm/core-utilities", "llm/events", "llm/threads", "llm/runs",
            "llm/attachments", "llm/server", "llm/subagents", "llm/computer-use",
            "integrations/core", "integrations/google", "integrations/ms365",
            "llm/gui", "llm/http-server", "llm/server-owner"
        ]
        if FileManager.default.isExecutableFile(atPath: bundledJava.path) {
            let runtimes = resources.appendingPathComponent("runtimes")
            java = bundledJava.path
            jvmOptions.append("-Dorg.sqlite.lib.path=" + runtimes.path)
            let manifestURL = resources.appendingPathComponent("startup.txt")
            if let rawManifest = try? String(contentsOf: manifestURL, encoding: .utf8) {
                startup = parseStartupManifest(rawManifest)
            }
        }

        for required in ["llm/attachments", "llm/server", "llm/http-server", "llm/server-owner"] {
            if !startup.contains(required) {
                startup.append(required)
            }
        }
        if let extra = env["CORDIS_PLUGIN_PATH"], !extra.isEmpty { pluginPaths.append(extra) }
        env["CORDIS_PLUGIN_PATH"] = pluginPaths.joined(separator: ":")

        let child = Process()
        child.executableURL = URL(fileURLWithPath: java)
        child.environment = env
        child.arguments = jvmOptions + [
            "-cp", resources.appendingPathComponent("src").path + ":" + plugins.path + "/llm/lib/*",
            "clojure.main", "-m", "cordis.main", "cordis/plugins/startup"
        ] + startup.map { $0.hasPrefix("cordis/plugins/") ? $0 : "cordis/plugins/" + $0 }
          + ["--", "--owner-eof"]
        return try spawnLocalServer(process: child)
    }

    static func spawnLocalServer(process child: Process, timeout: TimeInterval = 45) throws -> ServerConnection {
        let stdinPipe = Pipe()
        let stdoutPipe = Pipe()
        child.standardInput = stdinPipe
        child.standardOutput = stdoutPipe
        child.standardError = FileHandle.standardError
        try child.run()

        let reader = stdoutPipe.fileHandleForReading
        let sem = DispatchSemaphore(value: 0)
        var handshakeResult: Result<[String: Any], Error>?
        DispatchQueue.global(qos: .userInitiated).async {
            var line = Data()
            var buf = [UInt8](repeating: 0, count: 4096)
            var found: [String: Any]?
            while found == nil {
                let n = Darwin.read(reader.fileDescriptor, &buf, buf.count)
                if n == 0 { break }
                if n < 0 {
                    if errno == EINTR { continue }
                    handshakeResult = .failure(POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO))
                    sem.signal()
                    return
                }
                let slice = buf.prefix(n)
                var start = slice.startIndex
                for end in slice.indices where slice[end] == 10 {
                    line.append(contentsOf: slice[start..<end])
                    let text = String(decoding: line, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
                    line.removeAll(keepingCapacity: true)
                    start = slice.index(after: end)
                    if text.hasPrefix("{"),
                       let data = text.data(using: .utf8),
                       let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                        if let errMsg = obj["error"] as? String, !errMsg.isEmpty {
                            let reason = (obj["reason"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
                            let detail = (reason != nil && !reason!.isEmpty) ? "\(errMsg) (\(reason!))" : errMsg
                            handshakeResult = .failure(ChatError(detail))
                            sem.signal()
                            return
                        }
                        if obj["url"] is String {
                            found = obj
                            break
                        }
                    }
                }
                if found == nil {
                    line.append(contentsOf: slice[start...])
                }
            }
            if let found {
                handshakeResult = .success(found)
                sem.signal()
                // Drain remaining stdout so the server process never blocks on a full pipe.
                while true {
                    let n = Darwin.read(reader.fileDescriptor, &buf, buf.count)
                    if n <= 0 && errno != EINTR { break }
                }
            } else {
                handshakeResult = .failure(ChatError("Cordis server exited before completing the startup handshake."))
                sem.signal()
            }
        }

        if sem.wait(timeout: .now() + timeout) == .timedOut {
            try? stdinPipe.fileHandleForWriting.close()
            terminateProcess(child, eofGrace: 0, termGrace: 1.5)
            throw ChatError("Timed out waiting for the local Cordis server to start.")
        }

        switch handshakeResult {
        case .success(let handshake):
            guard let urlStr = handshake["url"] as? String, let url = URL(string: urlStr) else {
                try? stdinPipe.fileHandleForWriting.close()
                terminateProcess(child, eofGrace: 0, termGrace: 1.5)
                throw ChatError("Cordis server handshake omitted URL.")
            }
            let master = handshake["token"] as? String
            var desktop = handshake["desktop-token"] as? String
            if desktop == nil, let m = master {
                desktop = mintDesktopSession(baseURL: urlStr, masterToken: m).desktopToken
            }
            return try ServerConnection(serverURL: url, masterToken: master, desktopToken: desktop,
                                        process: child, stdinHandle: stdinPipe.fileHandleForWriting)
        case .failure(let error):
            try? stdinPipe.fileHandleForWriting.close()
            terminateProcess(child, eofGrace: 0, termGrace: 1.5)
            throw error
        case .none:
            try? stdinPipe.fileHandleForWriting.close()
            terminateProcess(child, eofGrace: 0, termGrace: 1.5)
            throw ChatError("Cordis server failed to start.")
        }
    }

    private func makeRequest(method: String, path: String, token: String?,
                             body: Data? = nil, headers: [String: String] = [:]) throws -> URLRequest {
        guard path.hasPrefix("/"), !path.hasPrefix("//"), !path.contains("\\"),
              let url = URL(string: baseURL + path) else {
            throw ChatError("Invalid server URL path: \(path)")
        }
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.httpBody = body
        if let token, !token.isEmpty {
            req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        }
        for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
        return req
    }

    func stageFile(at fileURL: URL, index: Int, count: Int,
                   onProgress: @escaping ([String: Any]) -> Void) async throws -> String {
        guard isLoopback else {
            throw ChatError("Native file staging is disabled for non-loopback origins.")
        }
        guard let token = desktopToken else {
            throw ChatError("Desktop session token unavailable.")
        }
        let filename = fileURL.lastPathComponent
        let fileSize = (try? fileURL.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
        onProgress(["type": "upload", "name": filename, "index": index, "count": count, "bytes": 0, "size": fileSize])

        let encodedName = filename.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? ""
        let req = try makeRequest(method: "POST",
                                  path: "/v1/workspace/files?filename=\(encodedName)",
                                  token: token,
                                  headers: ["Content-Type": "application/octet-stream"])
        let taskDelegate = UploadTaskDelegate(filename: filename, index: index, count: count,
                                                fileSize: fileSize, onProgress: onProgress)
        let (respData, resp): (Data, URLResponse) = try await withCheckedThrowingContinuation { cont in
            let taskId = UUID()
            let task = uploadSession.uploadTask(with: req, fromFile: fileURL) { data, response, error in
                _ = taskDelegate
                self.lock.withLock { _ = self.activeStageTasks.removeValue(forKey: taskId) }
                if let error {
                    cont.resume(throwing: error)
                } else if let response {
                    cont.resume(returning: (data ?? Data(), response))
                } else {
                    cont.resume(throwing: ChatError("Upload failed without a server response."))
                }
            }
            task.delegate = taskDelegate
            let alreadyClosed = self.lock.withLock { () -> Bool in
                if self.closed { return true }
                self.activeStageTasks[taskId] = task
                return false
            }
            if alreadyClosed {
                task.cancel()
            } else {
                task.resume()
            }
        }
        let status = (resp as? HTTPURLResponse)?.statusCode ?? 500
        let obj = try? JSONSerialization.jsonObject(with: respData)
        guard (200...299).contains(status),
              let dict = obj as? [String: Any],
              let fileUUID = dict["uuid"] as? String, !fileUUID.isEmpty else {
            if let dict = obj as? [String: Any], let err = dict["error"] as? [String: Any] {
                let msg = (err["message"] as? String) ?? "Failed to upload attachment \(filename)"
                var fields = err
                fields["status"] = status
                throw ChatError(msg, fields: fields)
            }
            throw ChatError("Failed to upload attachment \(filename)", fields: ["status": status])
        }
        onProgress(["type": "upload", "name": filename, "index": index, "count": count, "bytes": fileSize, "size": fileSize])
        return fileUUID
    }

    func cancelActiveStage() {
        let tasks = lock.withLock { () -> [URLSessionTask] in
            let current = Array(activeStageTasks.values)
            activeStageTasks.removeAll()
            return current
        }
        for task in tasks {
            task.cancel()
        }
    }

    func validateDownloadSourceURL(_ contentURL: String) throws {
        let lower = contentURL.lowercased()
        let allowedPrefixes = ["/v1/workspace/files/", "/v1/attachments/"]
        guard !contentURL.isEmpty,
              contentURL == contentURL.trimmingCharacters(in: .whitespacesAndNewlines),
              allowedPrefixes.contains(where: { contentURL.hasPrefix($0) }),
              !contentURL.hasPrefix("//"),
              !contentURL.contains("\\"),
              !contentURL.contains(".."),
              !contentURL.contains("#"),
              !lower.contains("%2e"),
              !lower.contains("%2f"),
              !lower.contains("%5c"),
              !lower.contains("%00"),
              !contentURL.unicodeScalars.contains(where: { $0.value < 0x20 || $0.value == 0x7F }) else {
            throw ChatError("Refusing to download untrusted preview URL.")
        }
        // Iteratively percent-decode the path portion to block double/multi-encoded traversal.
        let pathOnly = contentURL.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? contentURL
        var decoded = pathOnly
        for _ in 0..<3 {
            guard let next = decoded.removingPercentEncoding else {
                throw ChatError("Refusing to download untrusted preview URL.")
            }
            if next == decoded { break }
            decoded = next
            let decodedLower = decoded.lowercased()
            if decoded.contains("\\") || decoded.contains("..") || decoded.contains("\0")
                || decodedLower.contains("%2e") || decodedLower.contains("%2f") || decodedLower.contains("%5c")
                || decoded.unicodeScalars.contains(where: { $0.value < 0x20 || $0.value == 0x7F }) {
                throw ChatError("Refusing to download untrusted preview URL.")
            }
        }
        let segments = decoded.dropFirst().split(separator: "/", omittingEmptySubsequences: false)
        guard !segments.contains("."), !segments.contains(".."), !segments.contains("") else {
            throw ChatError("Refusing to download untrusted preview URL.")
        }
        guard let url = URL(string: baseURL + contentURL), isSameOrigin(url) else {
            throw ChatError("Refusing to download untrusted preview URL.")
        }
        let normalizedPath = url.standardized.path
        guard let matchedPrefix = allowedPrefixes.first(where: { normalizedPath.hasPrefix($0) }),
              normalizedPath.count > matchedPrefix.count else {
            throw ChatError("Refusing to download untrusted preview URL.")
        }
    }

    func downloadSource(contentURL: String, filename: String) async throws -> String {
        try validateDownloadSourceURL(contentURL)
        let req = try makeRequest(method: "GET", path: contentURL, token: desktopToken)
        let (file, resp) = try await uploadSession.download(for: req)
        defer { try? FileManager.default.removeItem(at: file) }
        let status = (resp as? HTTPURLResponse)?.statusCode ?? 500
        guard (200...299).contains(status) else {
            throw ChatError("Failed to download attachment preview (HTTP \(status))")
        }
        let ext = URL(fileURLWithPath: filename).pathExtension
        let safeName = UUID().uuidString + (ext.isEmpty ? "" : "." + ext)
        let dest = tempDir.appendingPathComponent(safeName)
        try FileManager.default.moveItem(at: file, to: dest)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: dest.path)
        return dest.path
    }

    private func postAdminJSON(path: String, body: [String: Any],
                               forbiddenMessage: String, fallbackError: String) async throws -> Any {
        guard let token = masterToken else {
            throw ChatError(forbiddenMessage, fields: ["reason": "forbidden", "status": 403])
        }
        let data = try JSONSerialization.data(withJSONObject: body)
        let req = try makeRequest(method: "POST", path: path, token: token,
                                  body: data, headers: ["Content-Type": "application/json"])
        let (respData, resp) = try await apiSession.data(for: req)
        let status = (resp as? HTTPURLResponse)?.statusCode ?? 500
        let obj = (try? JSONSerialization.jsonObject(with: respData)) ?? [:]
        guard (200...299).contains(status) else {
            if let dict = obj as? [String: Any], let err = dict["error"] as? [String: Any] {
                let msg = (err["message"] as? String) ?? "\(fallbackError) (HTTP \(status))"
                var fields = err
                fields["status"] = status
                throw ChatError(msg, fields: fields)
            }
            throw ChatError("\(fallbackError) (HTTP \(status))", fields: ["status": status])
        }
        return obj
    }

    func reloadPlugins(id: String?) async throws -> Any {
        var body: [String: Any] = [:]
        if let id, !id.isEmpty { body["id"] = id }
        return try await postAdminJSON(
            path: "/v1/plugins/reload",
            body: body,
            forbiddenMessage: "Admin authentication is required to reload plugins.",
            fallbackError: "Plugin reload failed"
        )
    }

    func monitorProcessExit(_ onExited: @escaping @Sendable (String) -> Void) {
        guard let process else { return }
        process.terminationHandler = { [weak self] _ in
            guard let self else { return }
            let wasClosed = self.lock.withLock { self.closed }
            if !wasClosed {
                onExited("The local Cordis server exited. Reopen the app to reconnect.")
            }
        }
        if !process.isRunning {
            let wasClosed = lock.withLock { closed }
            if !wasClosed {
                process.terminationHandler = nil
                onExited("The local Cordis server exited. Reopen the app to reconnect.")
            }
        }
    }

    func cuPromptPermissions(options: [String: Any] = [:]) async throws -> Any {
        var body = options
        body.removeValue(forKey: "op")
        return try await postAdminJSON(
            path: "/v1/computer-use/permissions/prompt",
            body: body,
            forbiddenMessage: "Admin authentication is required to prompt computer-use permissions.",
            fallbackError: "Computer-use permissions prompt failed"
        )
    }

    func cuSetPolicy(updates: [String: Any]) async throws -> Any {
        var body = updates
        body.removeValue(forKey: "op")
        return try await postAdminJSON(
            path: "/v1/computer-use/policy",
            body: body,
            forbiddenMessage: "Admin authentication is required to update computer-use policy.",
            fallbackError: "Computer-use policy update failed"
        )
    }

    static func terminateProcess(_ process: Process, eofGrace: TimeInterval = 2.0, termGrace: TimeInterval = 2.5) {
        guard process.isRunning else { return }
        if eofGrace > 0 {
            let eofDeadline = Date().addingTimeInterval(eofGrace)
            while process.isRunning && Date() < eofDeadline {
                usleep(20_000)
            }
        }
        if process.isRunning {
            process.terminate()
            let termDeadline = Date().addingTimeInterval(max(0, termGrace))
            while process.isRunning && Date() < termDeadline {
                usleep(20_000)
            }
        }
        if process.isRunning {
            let pid = process.processIdentifier
            if pid > 0 {
                _ = Darwin.kill(pid, SIGKILL)
            }
            let killDeadline = Date().addingTimeInterval(1.0)
            while process.isRunning && Date() < killDeadline {
                usleep(20_000)
            }
        }
    }

    func close() {
        let (alreadyClosed, stageTasks): (Bool, [URLSessionTask]) = lock.withLock {
            if closed { return (true, []) }
            closed = true
            let tasks = Array(activeStageTasks.values)
            activeStageTasks.removeAll()
            return (false, tasks)
        }
        if alreadyClosed { return }
        process?.terminationHandler = nil
        for task in stageTasks {
            task.cancel()
        }
        apiSession.invalidateAndCancel()
        uploadSession.invalidateAndCancel()
        try? stdinHandle?.close()
        if let process {
            Self.terminateProcess(process, eofGrace: 2.0, termGrace: 2.5)
        }
        try? FileManager.default.removeItem(at: tempDir)
    }
}
