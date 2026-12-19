import Foundation
import AppKit
import CoreGraphics
import Darwin

// MARK: - Bounded NDJSON Stdin Framer

struct BoundedLineFramer {
    enum Frame: Equatable {
        case line(Data)
        case oversized
    }

    let maxLineBytes: Int
    private var lineBuf = Data()
    private var lineOversized = false

    init(maxLineBytes: Int = 8 * 1024 * 1024) {
        self.maxLineBytes = max(1, maxLineBytes)
        self.lineBuf.reserveCapacity(min(4096, self.maxLineBytes))
    }

    mutating func feed(_ bytes: UnsafeBufferPointer<UInt8>) -> [Frame] {
        var results: [Frame] = []
        var startIdx = 0

        for i in 0..<bytes.count where bytes[i] == 0x0A {
            let segLen = i - startIdx
            if lineOversized {
                lineBuf.removeAll(keepingCapacity: false)
                lineOversized = false
                results.append(.oversized)
            } else {
                let hasTrailingCR = segLen > 0 ? (bytes[i - 1] == 0x0D) : (lineBuf.last == 0x0D)
                let effectiveLen = lineBuf.count + segLen - (hasTrailingCR ? 1 : 0)
                if effectiveLen > maxLineBytes {
                    lineBuf.removeAll(keepingCapacity: false)
                    results.append(.oversized)
                } else {
                    if segLen > 0 {
                        let copyEnd = hasTrailingCR ? (i - 1) : i
                        if copyEnd > startIdx {
                            lineBuf.append(contentsOf: bytes[startIdx..<copyEnd])
                        }
                    } else if hasTrailingCR {
                        lineBuf.removeLast()
                    }
                    if !lineBuf.isEmpty {
                        results.append(.line(lineBuf))
                    }
                    lineBuf.removeAll(keepingCapacity: true)
                }
            }
            startIdx = i + 1
        }

        if startIdx < bytes.count {
            if !lineOversized {
                let remaining = bytes.count - startIdx
                if lineBuf.count + remaining > maxLineBytes + 1 {
                    lineBuf.removeAll(keepingCapacity: false)
                    lineOversized = true
                } else {
                    lineBuf.append(contentsOf: bytes[startIdx..<bytes.count])
                    if lineBuf.count > maxLineBytes && lineBuf.last != 0x0D {
                        lineBuf.removeAll(keepingCapacity: false)
                        lineOversized = true
                    }
                }
            }
            // When lineOversized is true, discard remaining bytes until '\n'.
        }

        return results
    }

    mutating func feed(_ data: Data) -> [Frame] {
        data.withUnsafeBytes { rawBuf in
            guard let base = rawBuf.bindMemory(to: UInt8.self).baseAddress else { return [] }
            return feed(UnsafeBufferPointer(start: base, count: rawBuf.count))
        }
    }

    mutating func finish() -> Frame? {
        if lineOversized {
            lineOversized = false
            lineBuf.removeAll(keepingCapacity: false)
            return .oversized
        }
        guard !lineBuf.isEmpty else { return nil }
        if lineBuf.last == 0x0D { lineBuf.removeLast() }
        defer { lineBuf.removeAll(keepingCapacity: false) }
        if lineBuf.count > maxLineBytes { return .oversized }
        return lineBuf.isEmpty ? nil : .line(lineBuf)
    }
}

// MARK: - Helper Controller & RPC Dispatcher

final class ComputerUseHelper {
    static let protocolVersion = 1
    static let helperVersion = "1.0.0"

    let transport = StdioTransport()
    let permissions = PermissionsManager()
    let windowManager = WindowManager()
    let accessibility = AccessibilityEngine()
    let capture = CaptureEngine()
    let input = InputEngine()
    let policy: DriverPolicy
    let killSwitch: KillSwitchManager

    private let parentPid: pid_t?
    private let workQueue = DispatchQueue(label: "co.cordis.computer-use.work", qos: .userInitiated)
    private let controlQueue = DispatchQueue(label: "co.cordis.computer-use.control", qos: .userInteractive)
    private let inFlightGroup = DispatchGroup()
    private var watchdogTimer: DispatchSourceTimer?
    private var signalSources: [DispatchSourceSignal] = []
    private let shutdownLock = NSLock()
    private var isShuttingDown = false

    init() {
        let env = ProcessInfo.processInfo.environment
        if let ppidStr = env["CORDIS_CU_PARENT_PID"], let ppidVal = Int32(ppidStr), ppidVal > 0 {
            self.parentPid = pid_t(ppidVal)
        } else {
            self.parentPid = nil
        }
        self.policy = DriverPolicy(parentPid: self.parentPid)
        self.killSwitch = KillSwitchManager(transport: self.transport)
    }

    func start() {
        setupSignalHandlers()
        startParentWatchdog()

        killSwitch.startEventTap { [weak self] hotkey in
            guard let self = self else { return }
            self.input.releaseAllModifiers()
            self.transport.sendNotification(method: "event.kill_switch", params: [
                "hotkey": hotkey, "source": "hotkey", "timestamp": iso8601Now()
            ])
        }

        permissions.startMonitoring { [weak self] ax, sr in
            guard let self = self else { return }
            if ax { self.killSwitch.retryEventTapIfNeeded() }
            self.transport.sendNotification(method: "event.permissions_changed", params: [
                "accessibility": ax, "screen_recording": sr, "all_granted": ax && sr, "timestamp": iso8601Now()
            ])
        }

        startStdinReaderThread()
    }

    func shutdown(reason: String, exitCode: Int32 = 0) {
        shutdownLock.lock()
        if isShuttingDown { shutdownLock.unlock(); return }
        isShuttingDown = true
        shutdownLock.unlock()

        transport.logStderr("Shutting down: \(reason)")
        watchdogTimer?.cancel()
        watchdogTimer = nil
        permissions.stopMonitoring()
        input.releaseAllModifiers()
        accessibility.clearCache()
        capture.clearCache()
        killSwitch.stop()
        exit(exitCode)
    }

    private func setupSignalHandlers() {
        for sig in [SIGTERM, SIGINT] {
            signal(sig, SIG_IGN)
            let src = DispatchSource.makeSignalSource(signal: sig, queue: DispatchQueue.global(qos: .userInteractive))
            src.setEventHandler { [weak self] in self?.shutdown(reason: "Received signal \(sig)", exitCode: 0) }
            src.resume()
            signalSources.append(src)
        }
    }

    private func startParentWatchdog() {
        guard let ppid = parentPid, ppid > 1 else { return }
        let timer = DispatchSource.makeTimerSource(queue: DispatchQueue.global(qos: .utility))
        timer.schedule(deadline: .now() + 2.0, repeating: 2.0)
        timer.setEventHandler { [weak self] in
            guard let self = self else { return }
            let alive = (kill(ppid, 0) == 0 || errno == EPERM)
            if !alive || getppid() == 1 {
                self.shutdown(reason: "Parent process \(ppid) exited.", exitCode: 0)
            }
        }
        watchdogTimer = timer
        timer.resume()
    }

    private func startStdinReaderThread() {
        let thread = Thread { [weak self] in self?.readStdinLoop() }
        thread.name = "co.cordis.computer-use.stdin"
        thread.start()
    }

    private func readStdinLoop() {
        let maxLineBytes = 8 * 1024 * 1024
        var readBuf = [UInt8](repeating: 0, count: 16_384)
        var framer = BoundedLineFramer(maxLineBytes: maxLineBytes)

        func handleFrame(_ frame: BoundedLineFramer.Frame) {
            switch frame {
            case .line(let lineData):
                if let lineStr = String(data: lineData, encoding: .utf8) {
                    handleIncomingLine(lineStr)
                } else {
                    transport.sendError(id: nil, error: RPCError(.invalidRequest, "Invalid UTF-8 in JSON-RPC request."))
                }
            case .oversized:
                transport.sendError(id: nil, error: RPCError(.invalidRequest, "JSON-RPC frame exceeded 8 MiB limit."))
            }
        }

        while true {
            let bytesRead = Darwin.read(STDIN_FILENO, &readBuf, readBuf.count)
            if bytesRead == 0 {
                if let trailing = framer.finish() {
                    handleFrame(trailing)
                }
                _ = inFlightGroup.wait(timeout: .now() + .seconds(10))
                shutdown(reason: "stdin EOF", exitCode: 0)
                return
            }
            if bytesRead < 0 {
                if errno == EINTR { continue }
                shutdown(reason: "stdin read error (errno \(errno))", exitCode: 1)
                return
            }

            let frames = readBuf.withUnsafeBufferPointer { buf -> [BoundedLineFramer.Frame] in
                guard let base = buf.baseAddress else { return [] }
                return framer.feed(UnsafeBufferPointer(start: base, count: bytesRead))
            }
            for frame in frames {
                handleFrame(frame)
            }
        }
    }

    private func handleIncomingLine(_ line: String) {
        let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }

        let req: RPCRequest
        do {
            req = try StdioTransport.parseRequest(from: trimmed)
        } catch let err as RPCError {
            transport.sendError(id: nil, error: err); return
        } catch {
            transport.sendError(id: nil, error: RPCError(.invalidRequest, error.localizedDescription)); return
        }

        let isControl = ["driver.hello", "driver.configure", "permissions.status", "kill.engage", "kill.reset"].contains(req.method)
        let targetQueue = isControl ? controlQueue : workQueue
        let group = inFlightGroup
        group.enter()
        targetQueue.async { [weak self] in
            defer { group.leave() }
            guard let self = self else { return }
            do {
                let result = try self.dispatch(method: req.method, params: req.params)
                if let id = req.id { self.transport.sendResult(id: id, result: result) }
            } catch let err as RPCError {
                if req.id != nil { self.transport.sendError(id: req.id, error: err) }
                else { self.transport.logStderr("Notification '\(req.method)' failed: \(err.message)") }
            } catch {
                if req.id != nil { self.transport.sendError(id: req.id, error: RPCError(.internalError, error.localizedDescription)) }
                else { self.transport.logStderr("Notification '\(req.method)' error: \(error.localizedDescription)") }
            }
        }
    }

    // MARK: - JSON-RPC 2.0 Method Dispatch (14 Methods)

    func dispatch(method: String, params: [String: Any]) throws -> [String: Any] {
        switch method {
        case "driver.hello":
            if let ppid = intParam(params, "parent_pid"), ppid > 0 {
                _ = policy.configure(deniedIds: nil, deniedNames: nil, allowlist: nil, selfIds: nil, selfPids: [pid_t(ppid)], maxImageEdge: nil)
            }
            let osVer = ProcessInfo.processInfo.operatingSystemVersion
            #if arch(arm64)
            let archStr = "arm64"
            #elseif arch(x86_64)
            let archStr = "x86_64"
            #else
            let archStr = "unknown"
            #endif
            var sckScreenshot = false
            if #available(macOS 14.0, *) { sckScreenshot = true }
            return [
                "protocol_version": Self.protocolVersion,
                "os": "macos",
                "os_version": "\(osVer.majorVersion).\(osVer.minorVersion).\(osVer.patchVersion)",
                "arch": archStr,
                "pid": Int(ProcessInfo.processInfo.processIdentifier),
                "boot_tag": HelperIdentity.bootTag,
                "helper_version": Self.helperVersion,
                "bundle_id": Bundle.main.bundleIdentifier ?? "co.cordis.desktop.computer-use",
                "killed": killSwitch.isKilled,
                "capabilities": [
                    "accessibility": true, "screen_capture": true,
                    "screen_capture_kit_screenshot": sckScreenshot,
                    "input_synthesis": true, "kill_switch": true, "clipboard": true, "zoom": true
                ],
                "permissions": permissions.status()
            ]

        case "driver.configure":
            var summary = policy.configure(
                deniedIds: stringArrayParam(params, "denied_ids"),
                deniedNames: stringArrayParam(params, "denied_names"),
                allowlist: stringArrayParam(params, "allowlist"),
                selfIds: stringArrayParam(params, "self_ids"),
                selfPids: pidArrayParam(params, "self_pids"),
                maxImageEdge: intParam(params, "max_image_edge"),
                onFilterChange: { [weak self] in self?.capture.clearCache() }
            )
            summary["ok"] = true
            return summary

        case "permissions.status":
            return permissions.status()

        case "permissions.prompt":
            let reqAx = boolParam(params, "accessibility") ?? true
            let reqSr = boolParam(params, "screen_recording") ?? true
            let status = permissions.prompt(accessibility: reqAx, screenRecording: reqSr)
            if (status["accessibility"] as? Bool) == true { killSwitch.retryEventTapIfNeeded() }
            return status

        case "displays.list":
            return ["displays": windowManager.listDisplays().map { $0.toJSONDict() }]

        case "windows.list":
            let includeMinimized = boolParam(params, "include_minimized") ?? false
            let (windows, frontmostId) = windowManager.listWindows(includeMinimized: includeMinimized, policy: policy)
            var result: [String: Any] = ["windows": windows.map { $0.toJSONDict() }, "count": windows.count]
            if let fid = frontmostId { result["frontmost_window_id"] = fid }
            return result

        case "ax.snapshot":
            return try accessibility.snapshot(
                windowId: stringParam(params, "window_id"),
                interactiveOnly: boolParam(params, "interactive_only") ?? true,
                maxDepth: intParam(params, "max_depth") ?? 8,
                maxNodes: intParam(params, "max_nodes") ?? 150,
                query: stringParam(params, "query"),
                timeoutMs: intParam(params, "timeout_ms") ?? 2500,
                policy: policy,
                windowManager: windowManager
            )

        case "capture.screenshot":
            return try capture.screenshot(
                target: (stringParam(params, "target") ?? "frontmost").lowercased(),
                windowId: stringParam(params, "window_id"),
                displayId: stringParam(params, "display_id"),
                maxEdge: intParam(params, "max_edge") ?? policy.configuredMaxImageEdge,
                gridOverlay: boolParam(params, "grid_overlay") ?? false,
                policy: policy,
                windowManager: windowManager
            )

        case "capture.zoom":
            guard let frameId = stringParam(params, "frame_id") else {
                throw RPCError(.invalidParams, "capture.zoom requires 'frame_id'.")
            }
            guard let x1 = doubleParam(params, "x1"), let y1 = doubleParam(params, "y1"),
                  let x2 = doubleParam(params, "x2"), let y2 = doubleParam(params, "y2") else {
                throw RPCError(.invalidParams, "capture.zoom requires numeric x1, y1, x2, y2.")
            }
            return try capture.zoom(frameId: frameId, x1: x1, y1: y1, x2: x2, y2: y2, maxEdge: intParam(params, "max_edge") ?? 1024)

        case "clipboard.read":
            return input.readClipboard(maxChars: intParam(params, "max_chars") ?? 4096)

        case "clipboard.write":
            guard !killSwitch.isKilled else {
                throw RPCError(.killed, killSwitch.killReason ?? "Computer-use kill switch is engaged.")
            }
            guard let text = rawStringParam(params, "text") else {
                throw RPCError(.invalidParams, "clipboard.write requires 'text'.")
            }
            input.writeClipboard(text)
            return ["written": true, "length": text.count]

        case "input.act":
            return try input.executeAction(
                params: params, policy: policy, windowManager: windowManager,
                accessibility: accessibility, capture: capture, killSwitch: killSwitch
            )

        case "kill.engage":
            let reason = stringParam(params, "reason") ?? "Kill switch engaged via RPC."
            input.releaseAllModifiers()
            return killSwitch.engage(reason: reason, notify: false)

        case "kill.reset":
            return killSwitch.reset()

        default:
            throw RPCError(.methodNotFound, "Unknown JSON-RPC method: '\(method)'.")
        }
    }
}

#if !CORDIS_TEST
@main
struct CordisComputerUseMain {
    static func main() {
        if CommandLine.arguments.contains("--version") {
            print("CordisComputerUse \(ComputerUseHelper.helperVersion) (protocol \(ComputerUseHelper.protocolVersion))")
            exit(0)
        }
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        let helper = ComputerUseHelper()
        helper.start()
        app.run()
    }
}
#endif
