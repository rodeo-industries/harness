import Foundation
import AppKit
import ApplicationServices
import CoreGraphics

struct DisplayInfo {
    let displayId: CGDirectDisplayID
    let isPrimary: Bool
    let bounds: CGRect // Quartz global top-left logical coordinates
    let pixelWidth: Int
    let pixelHeight: Int
    let scaleFactor: Double

    func toJSONDict() -> [String: Any] {
        [
            "display_id": String(displayId),
            "primary": isPrimary,
            "bounds": bounds.toJSONDict(),
            "pixel_width": pixelWidth,
            "pixel_height": pixelHeight,
            "scale_factor": scaleFactor
        ]
    }
}

struct WindowInfo {
    let windowId: CGWindowID
    let pid: pid_t
    let appName: String
    let appId: String
    let title: String
    let bounds: CGRect // Quartz global top-left logical coordinates
    let displayId: CGDirectDisplayID
    let focused: Bool
    let minimized: Bool
    let layer: Int
    let policyAllowed: Bool
    let policyReason: String?

    func toJSONDict() -> [String: Any] {
        [
            "window_id": String(windowId),
            "pid": Int(pid),
            "app_name": appName,
            "app_id": appId,
            "title": policyAllowed ? title : "",
            "bounds": bounds.toJSONDict(),
            "display_id": String(displayId),
            "focused": focused,
            "minimized": minimized,
            "elevated": false,
            "policy": policyAllowed ? "allowed" : "denied"
        ]
    }

    func toSummaryDict() -> [String: Any] {
        [
            "window_id": String(windowId),
            "pid": Int(pid),
            "app_name": appName,
            "app_id": appId,
            "title": policyAllowed ? title : "",
            "bounds": bounds.toJSONDict()
        ]
    }
}

final class WindowManager {
    private static let ignoredOwners: Set<String> = [
        "Window Server", "Dock", "SystemUIServer", "Control Center", "Notification Center", "Spotlight"
    ]

    /// Maximum CoreGraphics layer for interactive high-layer windows (covers kCGAssistiveTechHighWindowLevel=1500
    /// and auth/security overlays while excluding kCGShieldingWindowLevel=2000+ compositor shields & backdrops).
    static let shieldingWindowLayerFloor = 2000

    static func isIgnoredOwner(_ ownerName: String) -> Bool {
        ignoredOwners.contains(ownerName)
    }

    static func isLayerIncluded(_ layer: Int, includeElevatedLayers: Bool, includeHighLayers: Bool = false) -> Bool {
        if includeHighLayers { return layer >= 0 && layer < shieldingWindowLayerFloor }
        return includeElevatedLayers ? (layer >= 0 && layer <= 1000) : (layer == 0)
    }

    /// Non-interactive macOS compositor shields and giant loginwindow backdrops appear above
    /// normal windows in CGWindowListCopyWindowInfo and must NEVER occlude hit-tests, trigger
    /// STALE_REF, or black out display redaction.
    static func isNonInteractiveCompositorWindow(
        ownerName: String,
        appId: String,
        layer: Int,
        bounds: CGRect
    ) -> Bool {
        let normOwner = ownerName.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let normId = appId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if normOwner == "window server" || normId == "com.apple.windowserver" {
            return true
        }
        if layer >= shieldingWindowLayerFloor {
            return true
        }
        if (normOwner == "loginwindow" || normId == "com.apple.loginwindow") &&
            (layer >= 1000 || bounds.width >= 10000 || bounds.height >= 10000) {
            return true
        }
        return false
    }

    func listDisplays() -> [DisplayInfo] {
        var displayCount: UInt32 = 0
        guard CGGetActiveDisplayList(0, nil, &displayCount) == .success, displayCount > 0 else {
            return []
        }
        var displayIds = [CGDirectDisplayID](repeating: 0, count: Int(displayCount))
        guard CGGetActiveDisplayList(displayCount, &displayIds, &displayCount) == .success else {
            return []
        }

        let screenScales = readScreenBackingScales()
        var results: [DisplayInfo] = []
        for id in displayIds.prefix(Int(displayCount)) {
            let bounds = CGDisplayBounds(id)
            let isPrimary = CGDisplayIsMain(id) != 0
            let mode = CGDisplayCopyDisplayMode(id)
            let modePixelW = mode?.pixelWidth ?? Int(bounds.width)
            let modePixelH = mode?.pixelHeight ?? Int(bounds.height)

            let scale: Double
            if let nsScale = screenScales[id], nsScale > 0 {
                scale = nsScale
            } else if bounds.width > 0 {
                scale = max(1.0, Double(modePixelW) / Double(bounds.width))
            } else {
                scale = 1.0
            }

            let pixelW = Int(round(Double(bounds.width) * scale))
            let pixelH = Int(round(Double(bounds.height) * scale))

            results.append(DisplayInfo(
                displayId: id,
                isPrimary: isPrimary,
                bounds: bounds,
                pixelWidth: pixelW > 0 ? pixelW : modePixelW,
                pixelHeight: pixelH > 0 ? pixelH : modePixelH,
                scaleFactor: scale
            ))
        }
        return results
    }

    private func readScreenBackingScales() -> [CGDirectDisplayID: Double] {
        let block: () -> [CGDirectDisplayID: Double] = {
            var map: [CGDirectDisplayID: Double] = [:]
            for screen in NSScreen.screens {
                if let num = screen.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? NSNumber {
                    map[CGDirectDisplayID(num.uint32Value)] = Double(screen.backingScaleFactor)
                }
            }
            return map
        }
        return Thread.isMainThread ? block() : DispatchQueue.main.sync(execute: block)
    }

    func displayForRect(_ rect: CGRect, displays: [DisplayInfo]) -> DisplayInfo? {
        if displays.isEmpty { return nil }
        let center = CGPoint(x: rect.midX, y: rect.midY)
        if let containing = displays.first(where: { $0.bounds.contains(center) }) {
            return containing
        }
        var best: DisplayInfo?
        var bestArea: CGFloat = 0
        for d in displays {
            let inter = d.bounds.intersection(rect)
            if !inter.isNull {
                let area = inter.width * inter.height
                if area > bestArea {
                    bestArea = area
                    best = d
                }
            }
        }
        return best ?? displays.first(where: { $0.isPrimary }) ?? displays.first
    }

    func listWindows(
        includeMinimized: Bool,
        policy: DriverPolicy,
        includeElevatedLayers: Bool = false,
        includeSystemOverlays: Bool = false
    ) -> (windows: [WindowInfo], frontmostWindowId: String?) {
        let displays = listDisplays()
        let selfPid = ProcessInfo.processInfo.processIdentifier
        let frontmostPid = NSWorkspace.shared.frontmostApplication?.processIdentifier ?? -1

        let onScreenRaw = (CGWindowListCopyWindowInfo(
            [.optionOnScreenOnly, .excludeDesktopElements],
            kCGNullWindowID
        ) as? [[String: Any]]) ?? []

        var onScreenIds = Set<CGWindowID>()
        var combinedRaw: [(dict: [String: Any], isOnScreen: Bool)] = []
        for dict in onScreenRaw {
            if let wid = (dict[kCGWindowNumber as String] as? NSNumber)?.uint32Value {
                onScreenIds.insert(wid)
                combinedRaw.append((dict, true))
            }
        }

        if includeMinimized {
            let allRaw = (CGWindowListCopyWindowInfo(
                [.optionAll, .excludeDesktopElements],
                kCGNullWindowID
            ) as? [[String: Any]]) ?? []
            for dict in allRaw {
                if let wid = (dict[kCGWindowNumber as String] as? NSNumber)?.uint32Value,
                   !onScreenIds.contains(wid) {
                    combinedRaw.append((dict, false))
                }
            }
        }

        var appCache: [pid_t: NSRunningApplication?] = [:]
        var results: [WindowInfo] = []
        var frontmostWindowId: String? = nil

        for (dict, isOnScreen) in combinedRaw {
            let layer = (dict[kCGWindowLayer as String] as? NSNumber)?.intValue ?? -1
            if !Self.isLayerIncluded(layer, includeElevatedLayers: includeElevatedLayers || includeSystemOverlays, includeHighLayers: includeSystemOverlays) { continue }

            guard let widNum = dict[kCGWindowNumber as String] as? NSNumber,
                  let pidNum = dict[kCGWindowOwnerPID as String] as? NSNumber else {
                continue
            }
            let wid = CGWindowID(widNum.uint32Value)
            let pid = pid_t(pidNum.int32Value)
            if pid == selfPid { continue }

            let ownerName = (dict[kCGWindowOwnerName as String] as? String) ?? ""
            if !includeSystemOverlays && Self.ignoredOwners.contains(ownerName) { continue }

            guard let boundsDict = dict[kCGWindowBounds as String] as? NSDictionary,
                  let bounds = CGRect(dictionaryRepresentation: boundsDict),
                  bounds.width >= 2, bounds.height >= 2 else {
                continue
            }

            if Self.isNonInteractiveCompositorWindow(ownerName: ownerName, appId: "", layer: layer, bounds: bounds) {
                continue
            }

            let alpha = (dict[kCGWindowAlpha as String] as? NSNumber)?.doubleValue ?? 1.0
            if isOnScreen && alpha <= 0.01 { continue }

            let runningApp: NSRunningApplication?
            if let cached = appCache[pid] {
                runningApp = cached
            } else {
                let resolved = NSRunningApplication(processIdentifier: pid)
                appCache[pid] = resolved
                runningApp = resolved
            }

            if !isOnScreen {
                guard let app = runningApp, app.activationPolicy == .regular else { continue }
            }

            let appName = runningApp?.localizedName ?? ownerName
            let appId = runningApp?.bundleIdentifier ?? ""
            if Self.isNonInteractiveCompositorWindow(ownerName: appName, appId: appId, layer: layer, bounds: bounds) {
                continue
            }
            let rawTitle = (dict[kCGWindowName as String] as? String) ?? ""
            let minimized = !isOnScreen
            if minimized && rawTitle.isEmpty && appName.isEmpty { continue }

            let decision = policy.evaluate(appId: appId, appName: appName, pid: pid, mutating: false)
            let displayId = displayForRect(bounds, displays: displays)?.displayId ?? CGMainDisplayID()

            let isFocused: Bool
            if isOnScreen && layer == 0 && frontmostWindowId == nil && pid == frontmostPid {
                isFocused = true
                frontmostWindowId = String(wid)
            } else {
                isFocused = false
            }

            results.append(WindowInfo(
                windowId: wid,
                pid: pid,
                appName: appName,
                appId: appId,
                title: rawTitle,
                bounds: bounds,
                displayId: displayId,
                focused: isFocused,
                minimized: minimized,
                layer: layer,
                policyAllowed: decision.allowed,
                policyReason: decision.reason
            ))
        }

        if frontmostWindowId == nil,
           let first = results.first(where: { !$0.minimized && $0.layer == 0 && !Self.isIgnoredOwner($0.appName) })
            ?? results.first(where: { !$0.minimized && $0.layer == 0 })
            ?? results.first(where: { !$0.minimized && !Self.isIgnoredOwner($0.appName) })
            ?? results.first(where: { !$0.minimized }) {
            frontmostWindowId = String(first.windowId)
        }

        return (results, frontmostWindowId)
    }

    func frontmostApplicationPid() -> pid_t? {
        NSWorkspace.shared.frontmostApplication?.processIdentifier
    }

    func isWindowFrontmost(_ win: WindowInfo, frontmostWindowId: String?, frontmostPid: pid_t?) -> Bool {
        guard !win.minimized, let fpid = frontmostPid, fpid == win.pid else { return false }
        if win.layer > 0 { return true }
        if let fid = frontmostWindowId { return fid == String(win.windowId) }
        return true
    }

    func findWindow(
        windowId: String?,
        policy: DriverPolicy,
        mutating: Bool,
        allowMinimized: Bool = false,
        snapshot: (windows: [WindowInfo], frontmostWindowId: String?)? = nil
    ) throws -> WindowInfo {
        let (windows, frontmostId) = snapshot ?? listWindows(includeMinimized: true, policy: policy)
        let target: WindowInfo?

        if let wid = windowId, !wid.isEmpty {
            target = windows.first(where: { String($0.windowId) == wid })
            if target == nil {
                throw RPCError(.windowUnavailable, "Window '\(wid)' was not found or has been closed.")
            }
        } else {
            if let fid = frontmostId {
                target = windows.first(where: { String($0.windowId) == fid })
            } else {
                target = windows.first(where: { !$0.minimized })
            }
            if target == nil {
                throw RPCError(.windowUnavailable, "No visible frontmost window is currently available.")
            }
        }

        guard let win = target else {
            throw RPCError(.windowUnavailable, "Target window is unavailable.")
        }

        let decision = policy.evaluate(appId: win.appId, appName: win.appName, pid: win.pid, mutating: mutating)
        if !decision.allowed {
            throw RPCError(.policyDenied, decision.reason ?? "Target window is blocked by policy.", data: [
                "window_id": String(win.windowId), "app_id": win.appId, "app_name": win.appName
            ])
        }

        if win.minimized && !allowMinimized {
            throw RPCError(.windowUnavailable, "Target window '\(win.windowId)' is minimized.", data: [
                "window_id": String(win.windowId), "minimized": true
            ])
        }

        if win.bounds.width < 2 || win.bounds.height < 2 {
            throw RPCError(.windowUnavailable, "Target window '\(win.windowId)' has zero-area geometry.")
        }

        return win
    }

    func frontmostWindowSummary(
        policy: DriverPolicy,
        snapshot: (windows: [WindowInfo], frontmostWindowId: String?)? = nil
    ) -> [String: Any]? {
        let (windows, frontmostId) = snapshot ?? listWindows(includeMinimized: false, policy: policy)
        if let fid = frontmostId, let w = windows.first(where: { String($0.windowId) == fid }) {
            return w.toSummaryDict()
        }
        return windows.first?.toSummaryDict()
    }

    func focusWindow(windowId: String?, policy: DriverPolicy) throws -> WindowInfo {
        guard let wid = windowId, !wid.isEmpty else {
            throw RPCError(.invalidParams, "focus_window requires 'window_id'.")
        }
        let win = try findWindow(windowId: wid, policy: policy, mutating: true, allowMinimized: true)
        return try activateWindow(win, explicitWindow: true)
    }

    func activateWindow(_ win: WindowInfo, explicitWindow: Bool) throws -> WindowInfo {
        guard let runningApp = NSRunningApplication(processIdentifier: win.pid) else {
            throw RPCError(.windowUnavailable, "Application for window '\(win.windowId)' is no longer running.")
        }

        let wasFrontmost = (NSWorkspace.shared.frontmostApplication?.processIdentifier == win.pid) && !win.minimized
        if runningApp.isHidden { runningApp.unhide() }
        if #available(macOS 14.0, *) {
            runningApp.activate()
        } else {
            runningApp.activate(options: [.activateIgnoringOtherApps])
        }

        if AXIsProcessTrusted() {
            let appEl = AXUIElementCreateApplication(win.pid)
            AXUIElementSetMessagingTimeout(appEl, 1.0)
            if let axWin = AccessibilityEngine.findAXWindow(for: appEl, matching: win, allowFallback: !explicitWindow) {
                var minimizedVal: CFTypeRef?
                if AXUIElementCopyAttributeValue(axWin, kAXMinimizedAttribute as CFString, &minimizedVal) == .success,
                   let isMin = minimizedVal as? Bool, isMin {
                    AXUIElementSetAttributeValue(axWin, kAXMinimizedAttribute as CFString, kCFBooleanFalse)
                }
                AXUIElementSetAttributeValue(axWin, kAXMainAttribute as CFString, kCFBooleanTrue)
                AXUIElementPerformAction(axWin, kAXRaiseAction as CFString)
            }
        }

        let verifyDeadline = Date().addingTimeInterval(0.22)
        var focusConfirmed = false
        while true {
            if NSWorkspace.shared.frontmostApplication?.processIdentifier == win.pid {
                focusConfirmed = true
                break
            }
            if Date() >= verifyDeadline { break }
            usleep(20_000)
        }

        if !focusConfirmed {
            let actualPid = NSWorkspace.shared.frontmostApplication?.processIdentifier ?? -1
            throw RPCError(
                .windowUnavailable,
                "Failed to focus target window '\(win.windowId)' (\(win.appName)): frontmost app did not switch to pid \(win.pid).",
                data: [
                    "window_id": String(win.windowId),
                    "expected_pid": Int(win.pid),
                    "actual_pid": Int(actualPid),
                    "app_name": win.appName,
                    "app_id": win.appId
                ]
            )
        }

        if !wasFrontmost { usleep(30_000) }
        return win
    }

    static var defaultTrustedAppDirectories: [String] {
        [
            "/Applications",
            "/System/Applications",
            "/System/Applications/Utilities",
            "\(NSHomeDirectory())/Applications",
            "/System/Cryptexes/App/System/Applications"
        ]
    }

    private static let blockedLaunchExtensions: Set<String> = [
        "command", "sh", "zsh", "bash", "csh", "ksh", "fish",
        "scpt", "applescript", "tool", "pkg", "mpkg", "dmg", "workflow",
        "py", "rb", "pl", "js", "mjs", "cjs", "exe", "bat", "cmd", "ps1",
        "appex", "plist", "dylib", "so", "framework", "bundle"
    ]

    static func resolveAndValidateLaunchApp(
        app: String?,
        policy: DriverPolicy,
        trustedDirectories: [String] = defaultTrustedAppDirectories,
        bundleIdResolver: (String) -> URL? = { NSWorkspace.shared.urlForApplication(withBundleIdentifier: $0) }
    ) throws -> (url: URL, bundleId: String, appName: String) {
        guard let requested = app?.trimmingCharacters(in: .whitespacesAndNewlines), !requested.isEmpty else {
            throw RPCError(.invalidParams, "launch_app requires 'app'.")
        }

        // Reject absolute/relative paths, path traversal, leading/trailing dots, and control chars.
        if requested.contains("/") || requested.contains("\\") || requested.contains("..") ||
           requested.hasPrefix(".") || requested.hasSuffix(".") ||
           requested.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) {
            throw RPCError(.policyDenied, "launch_app rejects paths, traversal, and non-bundle targets: '\(requested)'.")
        }

        if let lastDot = requested.lastIndex(of: ".") {
            let ext = String(requested[requested.index(after: lastDot)...]).lowercased()
            if blockedLaunchExtensions.contains(ext) {
                throw RPCError(.policyDenied, "launch_app only allows macOS .app bundles (blocked '.\(ext)' target '\(requested)').")
            }
        }

        let preCheck = policy.evaluate(appId: requested, appName: requested, pid: nil, mutating: true)
        if !preCheck.allowed {
            throw RPCError(.policyDenied, preCheck.reason ?? "Launching requested app is blocked by policy.")
        }

        var candidateURL: URL? = nil
        if requested.contains(".") && !requested.lowercased().hasSuffix(".app") {
            candidateURL = bundleIdResolver(requested)
        }
        if candidateURL == nil {
            let cleanName = requested.lowercased().hasSuffix(".app") ? requested : "\(requested).app"
            for dir in trustedDirectories {
                let path = "\(dir)/\(cleanName)"
                if FileManager.default.fileExists(atPath: path) {
                    candidateURL = URL(fileURLWithPath: path)
                    break
                }
            }
            if candidateURL == nil {
                candidateURL = Self.findApplicationBundle(named: requested, in: trustedDirectories)
            }
        }

        guard let unresolvedURL = candidateURL else {
            throw RPCError(.windowUnavailable, "Application '\(requested)' could not be found in trusted application directories.")
        }

        // Canonicalize symlinks and verify target stays strictly inside a trusted application directory.
        let canonicalURL = unresolvedURL.resolvingSymlinksInPath().standardizedFileURL
        let canonicalTrustedPrefixes = trustedDirectories.map { dir -> String in
            let p = URL(fileURLWithPath: dir).resolvingSymlinksInPath().standardizedFileURL.path
            return p.hasSuffix("/") ? p : p + "/"
        }
        let canonicalPath = canonicalURL.path
        let insideTrustedDir = canonicalTrustedPrefixes.contains { prefix in
            canonicalPath.hasPrefix(prefix) && canonicalPath.count > prefix.count
        }
        guard insideTrustedDir else {
            throw RPCError(.policyDenied, "Resolved application '\(requested)' escapes trusted application directories.")
        }

        guard canonicalURL.pathExtension.lowercased() == "app" else {
            throw RPCError(.policyDenied, "Resolved target for '\(requested)' is not a .app bundle.")
        }

        var isDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: canonicalPath, isDirectory: &isDir), isDir.boolValue else {
            throw RPCError(.policyDenied, "Resolved target for '\(requested)' is not a valid .app bundle directory.")
        }

        guard let resolvedBundle = Bundle(url: canonicalURL),
              let rawBundleId = resolvedBundle.bundleIdentifier?.trimmingCharacters(in: .whitespacesAndNewlines),
              !rawBundleId.isEmpty else {
            throw RPCError(.policyDenied, "Resolved bundle for '\(requested)' has no CFBundleIdentifier; refusing to launch.")
        }

        let displayName = (resolvedBundle.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let bundleName = (resolvedBundle.object(forInfoDictionaryKey: "CFBundleName") as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let executableName = (resolvedBundle.object(forInfoDictionaryKey: "CFBundleExecutable") as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let stemName = canonicalURL.deletingPathExtension().lastPathComponent
        let resolvedName = (displayName?.isEmpty == false ? displayName! : nil)
            ?? (bundleName?.isEmpty == false ? bundleName! : nil)
            ?? stemName

        // Re-evaluate policy jointly across resolved bundle ID and all bundle names (including CFBundleExecutable):
        // deny if ANY identifier/name hits self-target or denylist; if allowlist is non-empty, allow if ANY matches.
        let candidateNames = [resolvedName, displayName, bundleName, executableName, stemName].compactMap { s -> String? in
            guard let s = s, !s.isEmpty else { return nil }
            return s
        }
        let postCheck = policy.evaluate(appId: rawBundleId, appNames: candidateNames, pid: nil, mutating: true)
        if !postCheck.allowed {
            throw RPCError(.policyDenied, postCheck.reason ?? "Launching '\(resolvedName)' is blocked by policy.")
        }

        return (url: canonicalURL, bundleId: rawBundleId, appName: resolvedName)
    }

    func launchApp(app: String?, policy: DriverPolicy) throws -> [String: Any] {
        let target = try Self.resolveAndValidateLaunchApp(app: app, policy: policy)

        let config = NSWorkspace.OpenConfiguration()
        config.activates = true
        let sema = DispatchSemaphore(value: 0)
        var launchedApp: NSRunningApplication?
        var launchErr: Error?

        NSWorkspace.shared.openApplication(at: target.url, configuration: config) { runningApp, error in
            launchedApp = runningApp
            launchErr = error
            sema.signal()
        }

        if sema.wait(timeout: .now() + 5.0) == .timedOut {
            throw RPCError(.internalError, "Timed out waiting for '\(target.appName)' to launch.")
        }
        if let err = launchErr {
            throw RPCError(.internalError, "Failed to launch '\(target.appName)': \(err.localizedDescription)")
        }

        return [
            "launched": true,
            "app_name": launchedApp?.localizedName ?? target.appName,
            "app_id": launchedApp?.bundleIdentifier ?? target.bundleId,
            "pid": Int(launchedApp?.processIdentifier ?? 0)
        ]
    }

    private static func findApplicationBundle(named name: String, in directories: [String]) -> URL? {
        let needle = name.lowercased().hasSuffix(".app") ? String(name.lowercased().dropLast(4)) : name.lowercased()
        let fm = FileManager.default
        for dir in directories {
            guard let items = try? fm.contentsOfDirectory(atPath: dir) else { continue }
            for item in items where item.lowercased().hasSuffix(".app") {
                if String(item.dropLast(4)).lowercased() == needle {
                    return URL(fileURLWithPath: "\(dir)/\(item)")
                }
            }
        }
        return nil
    }
}
