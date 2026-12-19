import Foundation
import AppKit
import ApplicationServices
import CoreGraphics

// MARK: - Canonical KeyCode Mapping & OS-Fatal Shortcut Guard

enum KeyMapper {
    // US ANSI macOS CGKeyCode table for canonical key names (from Clojure policy.clj)
    static let keyCodes: [String: CGKeyCode] = [
        "a": 0, "s": 1, "d": 2, "f": 3, "h": 4, "g": 5, "z": 6, "x": 7,
        "c": 8, "v": 9, "b": 11, "q": 12, "w": 13, "e": 14, "r": 15,
        "y": 16, "t": 17, "1": 18, "2": 19, "3": 20, "4": 21, "6": 22,
        "5": 23, "=": 24, "9": 25, "7": 26, "-": 27, "8": 28, "0": 29,
        "]": 30, "o": 31, "u": 32, "[": 33, "i": 34, "p": 35,
        "enter": 36, "l": 37, "j": 38, "'": 39, "k": 40, ";": 41,
        "\\": 42, ",": 43, "/": 44, "n": 45, "m": 46, ".": 47,
        "tab": 48, "space": 49, "`": 50, "backspace": 51, "escape": 53,
        "f17": 64, "f18": 79, "f19": 80, "f20": 90,
        "f5": 96, "f6": 97, "f7": 98, "f3": 99, "f8": 100, "f9": 101,
        "f11": 103, "f13": 105, "f16": 106, "f14": 107, "f10": 109,
        "f12": 111, "f15": 113, "help": 114, "home": 115, "pageup": 116,
        "delete": 117, "f4": 118, "end": 119, "f2": 120, "pagedown": 121,
        "f1": 122, "left": 123, "right": 124, "down": 125, "up": 126
    ]

    static let modifierKeyCodes: [String: CGKeyCode] = [
        "meta": 55, "shift": 56, "alt": 58, "ctrl": 59
    ]

    static func flagForModifier(_ mod: String) -> CGEventFlags {
        switch mod {
        case "meta": return .maskCommand
        case "ctrl": return .maskControl
        case "alt": return .maskAlternate
        case "shift": return .maskShift
        default: return []
        }
    }

    static func flagsForModifiers(_ mods: [String]) throws -> (Set<String>, CGEventFlags) {
        var modSet = Set<String>()
        var flags: CGEventFlags = []
        for raw in mods {
            let m = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            guard !m.isEmpty else { continue }
            guard modifierKeyCodes[m] != nil else {
                throw RPCError(.invalidParams, "Unknown canonical modifier: '\(m)'.")
            }
            modSet.insert(m)
            flags.insert(flagForModifier(m))
        }
        return (modSet, flags)
    }

    /// Defense-in-depth guard for macOS-fatal OS shortcuts on structured {modifiers, key}.
    /// Uses subset matching so adding extra modifiers (e.g. alt+meta+shift+q for instant logout,
    /// alt+meta+shift+escape for force-quit active app, or extra modifiers on self-quit) cannot bypass.
    static func checkOsFatalShortcut(modifiers: Set<String>, key: String, isSelfTarget: Bool) throws {
        func has(_ required: Set<String>) -> Bool {
            required.isSubset(of: modifiers)
        }
        if (has(["ctrl", "meta"]) && key == "q") ||
           (has(["meta", "shift"]) && key == "q") ||
           (has(["alt", "meta"]) && key == "escape") ||
           (has(["alt", "meta"]) && key == "eject") ||
           (has(["ctrl", "meta"]) && key == "power") ||
           (has(["ctrl", "alt"]) && key == "delete") ||
           (has(["ctrl", "shift"]) && key == "escape") ||
           (isSelfTarget && has(["meta"]) && key == "q") ||
           (isSelfTarget && has(["alt"]) && key == "f4") {
            let canonical = (modifiers.sorted() + [key]).joined(separator: "+")
            throw RPCError(.policyDenied, "Shortcut '\(canonical)' is blocked on macOS.", data: ["chord": canonical])
        }
    }
}

// MARK: - Input Synthesis Engine

final class InputEngine {
    private let eventSource: CGEventSource?

    init() {
        self.eventSource = CGEventSource(stateID: .hidSystemState)
    }

    func releaseAllModifiers() {
        for code: CGKeyCode in [55, 56, 58, 59, 54, 60, 61, 62] {
            if let up = CGEvent(keyboardEventSource: eventSource, virtualKey: code, keyDown: false) {
                up.flags = []
                up.post(tap: .cghidEventTap)
            }
        }
    }

    func executeAction(
        params: [String: Any],
        policy: DriverPolicy,
        windowManager: WindowManager,
        accessibility: AccessibilityEngine,
        capture: CaptureEngine,
        killSwitch: KillSwitchManager
    ) throws -> [String: Any] {
        guard !killSwitch.isKilled else {
            throw RPCError(.killed, killSwitch.killReason ?? "Computer-use kill switch is engaged.")
        }
        guard let action = stringParam(params, "action")?.lowercased() else {
            throw RPCError(.invalidParams, "input.act requires an 'action' field.")
        }

        var actionResult: [String: Any]

        switch action {
        case "ax_press":
            guard let ref = stringParam(params, "ref") else { throw RPCError(.invalidParams, "ax_press requires 'ref'.") }
            actionResult = try accessibility.performPress(ref: ref, policy: policy)

        case "ax_set_value":
            guard let ref = stringParam(params, "ref") else { throw RPCError(.invalidParams, "ax_set_value requires 'ref'.") }
            guard let value = rawStringParam(params, "value") else { throw RPCError(.invalidParams, "ax_set_value requires 'value'.") }
            actionResult = try accessibility.performSetValue(ref: ref, value: value, policy: policy)

        case "ax_focus":
            guard let ref = stringParam(params, "ref") else { throw RPCError(.invalidParams, "ax_focus requires 'ref'.") }
            actionResult = try accessibility.performFocus(ref: ref, policy: policy)

        case "ax_scroll":
            guard let ref = stringParam(params, "ref") else { throw RPCError(.invalidParams, "ax_scroll requires 'ref'.") }
            let dx = intParam(params, "dx") ?? 0
            let dy = intParam(params, "dy") ?? 0
            let res = try accessibility.performScroll(ref: ref, dx: dx, dy: dy, policy: policy)
            if !res.performedViaAX {
                guard res.bounds.width > 0 && res.bounds.height > 0 else {
                    throw RPCError(.windowUnavailable, "Element '\(ref)' has empty bounds and cannot be scrolled.", data: ["ref": ref])
                }
                try ensureAccessibilityPermission()
                let (windows, _) = windowManager.listWindows(includeMinimized: false, policy: policy, includeElevatedLayers: true, includeSystemOverlays: true)
                try Self.verifyPointPolicyAgainstWindows(point: res.center, windows: windows, policy: policy, expectedWindowId: nil)
                try postScroll(at: res.center, dx: dx, dy: dy)
            }
            actionResult = ["ok": true, "ref": ref, "dx": dx, "dy": dy]

        case "click":
            actionResult = try performMouseClick(
                params: params, policy: policy, windowManager: windowManager, capture: capture, killSwitch: killSwitch
            )

        case "move":
            try ensureAccessibilityPermission()
            let pt = try resolvePoint(
                params: params, xKey: "x", yKey: "y", policy: policy,
                windowManager: windowManager, capture: capture, activateTarget: false
            )
            try postMouseEvent(type: .mouseMoved, point: pt, button: .left, clickState: 0, flags: [])
            actionResult = ["ok": true, "point": ["x": Double(pt.x), "y": Double(pt.y)]]

        case "drag":
            actionResult = try performDrag(
                params: params, policy: policy, windowManager: windowManager, capture: capture, killSwitch: killSwitch
            )

        case "scroll":
            try ensureAccessibilityPermission()
            let dx = intParam(params, "dx") ?? 0
            let dy = intParam(params, "dy") ?? 0
            let pt: CGPoint
            if doubleParam(params, "x") != nil && doubleParam(params, "y") != nil {
                pt = try resolvePoint(
                    params: params, xKey: "x", yKey: "y", policy: policy,
                    windowManager: windowManager, capture: capture, activateTarget: false
                )
            } else {
                pt = CGEvent(source: nil)?.location ?? .zero
                let (windows, _) = windowManager.listWindows(includeMinimized: false, policy: policy, includeElevatedLayers: true, includeSystemOverlays: true)
                try Self.verifyPointPolicyAgainstWindows(point: pt, windows: windows, policy: policy, expectedWindowId: nil)
            }
            try postScroll(at: pt, dx: dx, dy: dy)
            actionResult = ["ok": true, "point": ["x": Double(pt.x), "y": Double(pt.y)], "dx": dx, "dy": dy]

        case "type_text":
            guard let text = rawStringParam(params, "text") else { throw RPCError(.invalidParams, "type_text requires 'text'.") }
            let intervalMs = max(0, min(100, intParam(params, "interval_ms") ?? 10))
            let expectedPid = intParam(params, "pid").map { pid_t($0) }
            try performTypeText(
                text: text, windowId: stringParam(params, "window_id"), expectedPid: expectedPid,
                intervalMs: intervalMs, policy: policy, windowManager: windowManager, killSwitch: killSwitch
            )
            actionResult = ["ok": true, "length": text.count]

        case "press_key":
            guard let key = stringParam(params, "key")?.lowercased() else {
                throw RPCError(.invalidParams, "press_key requires 'key'.")
            }
            let modifiers = stringArrayParam(params, "modifiers") ?? []
            let expectedPid = intParam(params, "pid").map { pid_t($0) }
            let canonical = try performPressKey(
                key: key, modifiers: modifiers, windowId: stringParam(params, "window_id"),
                expectedPid: expectedPid, policy: policy, windowManager: windowManager, killSwitch: killSwitch
            )
            actionResult = ["ok": true, "canonical": canonical]

        case "focus_window":
            let win = try windowManager.focusWindow(windowId: stringParam(params, "window_id"), policy: policy)
            actionResult = ["ok": true, "window": win.toSummaryDict()]

        case "launch_app":
            actionResult = try windowManager.launchApp(app: stringParam(params, "app"), policy: policy)
            actionResult["ok"] = true

        default:
            throw RPCError(.invalidParams, "Unsupported input.act action: '\(action)'.")
        }

        actionResult["action"] = action
        if let frontmost = windowManager.frontmostWindowSummary(policy: policy) {
            actionResult["frontmost_window"] = frontmost
        }
        return actionResult
    }

    // MARK: - Clipboard Helpers

    func readClipboard(maxChars: Int) -> [String: Any] {
        let clampedMax = max(1, min(16_384, maxChars))
        let block: () -> String? = { NSPasteboard.general.string(forType: .string) }
        let raw = Thread.isMainThread ? block() : DispatchQueue.main.sync(execute: block)
        guard let text = raw else { return ["text": "", "truncated": false, "length": 0, "has_text": false] }
        let truncated = text.count > clampedMax
        let outText = truncated ? String(text[..<text.index(text.startIndex, offsetBy: clampedMax)]) : text
        return ["text": outText, "truncated": truncated, "length": text.count, "has_text": true]
    }

    func writeClipboard(_ text: String) {
        let block = {
            let pb = NSPasteboard.general
            pb.clearContents()
            pb.setString(text, forType: .string)
        }
        if Thread.isMainThread { block() } else { DispatchQueue.main.sync(execute: block) }
    }

    // MARK: - Coordinate Resolution & Single-Snapshot TOCTOU Verification

    private func ensureAccessibilityPermission() throws {
        guard AXIsProcessTrusted() else {
            throw RPCError(
                .permissionDenied,
                "macOS Accessibility permission is required for input synthesis. Grant access in System Settings -> Privacy & Security -> Accessibility.",
                data: ["missing_permission": "accessibility"]
            )
        }
    }

    private func resolvePoint(
        params: [String: Any],
        xKey: String,
        yKey: String,
        policy: DriverPolicy,
        windowManager: WindowManager,
        capture: CaptureEngine,
        activateTarget: Bool,
        enforceBoundWindow: Bool = true
    ) throws -> CGPoint {
        guard let x = doubleParam(params, xKey), let y = doubleParam(params, yKey) else {
            throw RPCError(.invalidParams, "Coordinate action requires numeric '\(xKey)' and '\(yKey)'.")
        }

        var snapshot = windowManager.listWindows(includeMinimized: false, policy: policy, includeElevatedLayers: true, includeSystemOverlays: true)
        let frontPid = windowManager.frontmostApplicationPid()

        let point: CGPoint
        var expectedWindowId: CGWindowID? = nil
        if let frameId = stringParam(params, "frame_id") {
            guard let frame = capture.frameCache.get(frameId) else {
                throw RPCError(.staleRef, "Frame '\(frameId)' has expired from the 4-frame cache. Take a fresh screenshot.", data: ["frame_id": frameId])
            }

            if frame.targetKind == "window", let wid = frame.windowId {
                let currentWin = try windowManager.findWindow(windowId: String(wid), policy: policy, mutating: true, snapshot: snapshot)
                if let expectedPid = frame.pid, currentWin.pid != expectedPid {
                    throw RPCError(.staleRef, "Window '\(wid)' changed owning process since capture.", data: ["window_id": String(wid)])
                }
                let isFrontmost = windowManager.isWindowFrontmost(currentWin, frontmostWindowId: snapshot.frontmostWindowId, frontmostPid: frontPid)
                if activateTarget && !isFrontmost {
                    _ = try windowManager.activateWindow(currentWin, explicitWindow: true)
                    // Refresh snapshot only when activation actually changed window z-order
                    snapshot = windowManager.listWindows(includeMinimized: false, policy: policy, includeElevatedLayers: true, includeSystemOverlays: true)
                }
                if enforceBoundWindow { expectedWindowId = wid }
            }

            point = CoordinateMapper.imagePixelToLogicalPoint(
                x: x, y: y, imageWidth: frame.outputWidth, imageHeight: frame.outputHeight, logicalBounds: frame.logicalBounds
            )
        } else {
            point = CGPoint(x: x, y: y)
        }

        try Self.verifyPointPolicyAgainstWindows(
            point: point, windows: snapshot.windows, policy: policy, expectedWindowId: expectedWindowId
        )
        return point
    }

    static func verifyPointPolicyAgainstWindows(
        point: CGPoint,
        windows: [WindowInfo],
        policy: DriverPolicy,
        expectedWindowId: CGWindowID? = nil
    ) throws {
        let hitCandidates = windows.filter {
            !WindowManager.isNonInteractiveCompositorWindow(
                ownerName: $0.appName, appId: $0.appId, layer: $0.layer, bounds: $0.bounds
            )
        }
        if let topWindow = hitCandidates.first(where: { $0.bounds.contains(point) }) {
            let decision = policy.evaluate(appId: topWindow.appId, appName: topWindow.appName, pid: topWindow.pid, mutating: true)
            if !decision.allowed {
                throw RPCError(
                    .policyDenied,
                    decision.reason ?? "Topmost window at target point is blocked by policy.",
                    data: ["window_id": String(topWindow.windowId), "app_id": topWindow.appId, "app_name": topWindow.appName, "layer": topWindow.layer]
                )
            }
            if let expectedWid = expectedWindowId, topWindow.windowId != expectedWid {
                throw RPCError(
                    .staleRef,
                    "Bound window '\(expectedWid)' is no longer topmost at target point (hit window '\(topWindow.windowId)' / \(topWindow.appName)); take a fresh screenshot.",
                    data: ["expected_window_id": String(expectedWid), "actual_window_id": String(topWindow.windowId), "actual_app_id": topWindow.appId, "actual_app_name": topWindow.appName, "layer": topWindow.layer]
                )
            }
        } else if let expectedWid = expectedWindowId {
            throw RPCError(
                .staleRef,
                "Bound window '\(expectedWid)' moved away from target point; take a fresh screenshot.",
                data: ["expected_window_id": String(expectedWid), "x": Double(point.x), "y": Double(point.y)]
            )
        } else if policy.hasAllowlist {
            throw RPCError(
                .policyDenied,
                "Target point (\(Int(round(point.x))), \(Int(round(point.y)))) is outside all allowlisted application windows.",
                data: ["x": Double(point.x), "y": Double(point.y)]
            )
        }
    }

    static func isIgnorableStatusBarIcon(_ win: WindowInfo) -> Bool {
        win.layer == Int(CGWindowLevelForKey(.statusWindow)) && win.bounds.height <= 40
    }

    static func isIgnorableNonKeyboardOverlay(_ win: WindowInfo) -> Bool {
        if WindowManager.isNonInteractiveCompositorWindow(
            ownerName: win.appName, appId: win.appId, layer: win.layer, bounds: win.bounds
        ) {
            return true
        }
        if isIgnorableStatusBarIcon(win) { return true }
        let normName = win.appName.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let normId = win.appId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        // Dock (layer 20) and thin menu bar strips (layer 24, height <= 40) are always-visible
        // desktop chrome that do not capture keyboard input from the frontmost application.
        if (normName == "dock" || normId == "com.apple.dock") && win.layer <= Int(CGWindowLevelForKey(.dockWindow)) {
            return true
        }
        if win.layer == Int(CGWindowLevelForKey(.mainMenuWindow)) && win.bounds.height <= 40 {
            return true
        }
        return false
    }

    static func verifyElevatedLayerKeyboardPolicy(windows: [WindowInfo], policy: DriverPolicy) throws {
        for win in windows where !win.minimized && win.layer > 0 {
            if isIgnorableNonKeyboardOverlay(win) { continue }
            let decision = policy.evaluate(appId: win.appId, appName: win.appName, pid: win.pid, mutating: true)
            if !decision.allowed {
                throw RPCError(
                    .policyDenied,
                    decision.reason ?? "Blocked elevated-layer window '\(win.appName)' is visible; refusing keyboard input.",
                    data: ["window_id": String(win.windowId), "app_id": win.appId, "app_name": win.appName, "layer": win.layer]
                )
            }
        }
    }

    private func verifyActiveWindowForKeyboard(
        windowId: String?,
        expectedPid: pid_t?,
        policy: DriverPolicy,
        windowManager: WindowManager
    ) throws -> WindowInfo {
        var snapshot = windowManager.listWindows(includeMinimized: true, policy: policy, includeElevatedLayers: true, includeSystemOverlays: true)
        let frontPid = windowManager.frontmostApplicationPid()
        let targetWin: WindowInfo

        if let wid = windowId, !wid.isEmpty {
            let win = try windowManager.findWindow(windowId: wid, policy: policy, mutating: true, allowMinimized: true, snapshot: snapshot)
            if let pid = expectedPid, pid > 0, win.pid != pid {
                throw RPCError(.staleRef, "Window '\(wid)' changed owning process (expected pid \(pid), found \(win.pid)).", data: ["window_id": wid, "expected_pid": Int(pid), "actual_pid": Int(win.pid)])
            }
            if windowManager.isWindowFrontmost(win, frontmostWindowId: snapshot.frontmostWindowId, frontmostPid: frontPid) {
                targetWin = win
            } else {
                targetWin = try windowManager.activateWindow(win, explicitWindow: true)
                snapshot = windowManager.listWindows(includeMinimized: false, policy: policy, includeElevatedLayers: true, includeSystemOverlays: true)
            }
        } else if let pid = expectedPid, pid > 0 {
            guard let found = snapshot.windows.first(where: { $0.pid == pid && !$0.minimized }) ?? snapshot.windows.first(where: { $0.pid == pid }) else {
                throw RPCError(.windowUnavailable, "No visible window found for requested pid \(pid).", data: ["pid": Int(pid)])
            }
            let decision = policy.evaluate(appId: found.appId, appName: found.appName, pid: found.pid, mutating: true)
            if !decision.allowed {
                throw RPCError(.policyDenied, decision.reason ?? "Target app is blocked by policy.", data: ["window_id": String(found.windowId), "pid": Int(found.pid)])
            }
            if frontPid == pid && !found.minimized {
                targetWin = found
            } else {
                targetWin = try windowManager.activateWindow(found, explicitWindow: false)
                snapshot = windowManager.listWindows(includeMinimized: false, policy: policy, includeElevatedLayers: true, includeSystemOverlays: true)
            }
        } else {
            targetWin = try windowManager.findWindow(windowId: nil, policy: policy, mutating: true, snapshot: snapshot)
        }

        let currentFrontPid = windowManager.frontmostApplicationPid()
        guard currentFrontPid == targetWin.pid else {
            throw RPCError(
                .windowUnavailable,
                "Target window '\(targetWin.windowId)' (\(targetWin.appName)) is not frontmost before keyboard input.",
                data: ["window_id": String(targetWin.windowId), "expected_pid": Int(targetWin.pid), "actual_pid": Int(currentFrontPid ?? -1)]
            )
        }
        try Self.verifyElevatedLayerKeyboardPolicy(windows: snapshot.windows, policy: policy)
        return targetWin
    }

    // MARK: - Mouse Synthesis

    private func performMouseClick(
        params: [String: Any],
        policy: DriverPolicy,
        windowManager: WindowManager,
        capture: CaptureEngine,
        killSwitch: KillSwitchManager
    ) throws -> [String: Any] {
        try ensureAccessibilityPermission()
        let (mods, flags) = try KeyMapper.flagsForModifiers(stringArrayParam(params, "modifiers") ?? [])
        let buttonStr = (stringParam(params, "button") ?? "left").lowercased()
        let clickCount = max(1, min(3, intParam(params, "count") ?? 1))

        let pt = try resolvePoint(
            params: params, xKey: "x", yKey: "y", policy: policy,
            windowManager: windowManager, capture: capture, activateTarget: true
        )

        let pressedModCodes = pressModifiers(mods)
        defer { releaseModifiers(pressedModCodes) }

        try postMouseEvent(type: .mouseMoved, point: pt, button: .left, clickState: 0, flags: flags)
        usleep(12_000)

        let (downType, upType, button): (CGEventType, CGEventType, CGMouseButton) = {
            switch buttonStr {
            case "right": return (.rightMouseDown, .rightMouseUp, .right)
            case "middle": return (.otherMouseDown, .otherMouseUp, .center)
            default: return (.leftMouseDown, .leftMouseUp, .left)
            }
        }()

        for clickIdx in 1...clickCount {
            if killSwitch.isKilled { throw RPCError(.killed, killSwitch.killReason ?? "Kill switch engaged during click.") }
            try postMouseEvent(type: downType, point: pt, button: button, clickState: Int64(clickIdx), flags: flags)
            usleep(18_000)
            try postMouseEvent(type: upType, point: pt, button: button, clickState: Int64(clickIdx), flags: flags)
            if clickIdx < clickCount { usleep(35_000) }
        }

        return ["ok": true, "point": ["x": Double(pt.x), "y": Double(pt.y)], "button": buttonStr, "click_count": clickCount]
    }

    private func performDrag(
        params: [String: Any],
        policy: DriverPolicy,
        windowManager: WindowManager,
        capture: CaptureEngine,
        killSwitch: KillSwitchManager
    ) throws -> [String: Any] {
        try ensureAccessibilityPermission()
        let (mods, flags) = try KeyMapper.flagsForModifiers(stringArrayParam(params, "modifiers") ?? [])
        let startPt = try resolvePoint(
            params: params, xKey: "x", yKey: "y", policy: policy,
            windowManager: windowManager, capture: capture, activateTarget: true, enforceBoundWindow: true
        )
        let endPt = try resolvePoint(
            params: params, xKey: "x2", yKey: "y2", policy: policy,
            windowManager: windowManager, capture: capture, activateTarget: false, enforceBoundWindow: false
        )

        let steps = max(4, min(60, intParam(params, "steps") ?? 18))
        let pressedModCodes = pressModifiers(mods)
        defer { releaseModifiers(pressedModCodes) }

        try postMouseEvent(type: .mouseMoved, point: startPt, button: .left, clickState: 0, flags: flags)
        usleep(15_000)
        try postMouseEvent(type: .leftMouseDown, point: startPt, button: .left, clickState: 1, flags: flags)
        usleep(20_000)

        var lastPt = startPt
        defer { _ = try? postMouseEvent(type: .leftMouseUp, point: lastPt, button: .left, clickState: 1, flags: flags) }

        for i in 1...steps {
            if killSwitch.isKilled { throw RPCError(.killed, killSwitch.killReason ?? "Kill switch engaged during drag.") }
            let t = CGFloat(i) / CGFloat(steps)
            let cur = CGPoint(x: startPt.x + (endPt.x - startPt.x) * t, y: startPt.y + (endPt.y - startPt.y) * t)
            lastPt = cur
            try postMouseEvent(type: .leftMouseDragged, point: cur, button: .left, clickState: 1, flags: flags)
            usleep(10_000)
        }

        return ["ok": true, "start": ["x": Double(startPt.x), "y": Double(startPt.y)], "end": ["x": Double(endPt.x), "y": Double(endPt.y)], "steps": steps]
    }

    private func postMouseEvent(type: CGEventType, point: CGPoint, button: CGMouseButton, clickState: Int64, flags: CGEventFlags) throws {
        guard let ev = CGEvent(mouseEventSource: eventSource, mouseType: type, mouseCursorPosition: point, mouseButton: button) else {
            throw RPCError(.internalError, "Failed to allocate CGEvent for mouse action.")
        }
        if clickState > 0 { ev.setIntegerValueField(.mouseEventClickState, value: clickState) }
        if !flags.isEmpty { ev.flags = flags }
        ev.post(tap: .cghidEventTap)
    }

    private func postScroll(at point: CGPoint, dx: Int, dy: Int) throws {
        try postMouseEvent(type: .mouseMoved, point: point, button: .left, clickState: 0, flags: [])
        usleep(10_000)
        guard let ev = CGEvent(scrollWheelEvent2Source: eventSource, units: .pixel, wheelCount: 2, wheel1: Int32(dy), wheel2: Int32(dx), wheel3: 0) else {
            throw RPCError(.internalError, "Failed to allocate CGEvent for scroll.")
        }
        ev.location = point
        ev.post(tap: .cghidEventTap)
    }

    // MARK: - Keyboard Synthesis

    private func performTypeText(
        text: String, windowId: String?, expectedPid: pid_t?, intervalMs: Int,
        policy: DriverPolicy, windowManager: WindowManager, killSwitch: KillSwitchManager
    ) throws {
        try ensureAccessibilityPermission()
        let targetWin = try verifyActiveWindowForKeyboard(windowId: windowId, expectedPid: expectedPid, policy: policy, windowManager: windowManager)

        func verifyFrontmostMidTyping() throws {
            let currentFrontPid = windowManager.frontmostApplicationPid()
            if currentFrontPid != targetWin.pid {
                throw RPCError(
                    .windowUnavailable,
                    "Frontmost application changed mid-typing (expected pid \(targetWin.pid), got \(currentFrontPid ?? -1)); aborted remaining keystrokes.",
                    data: ["window_id": String(targetWin.windowId), "expected_pid": Int(targetWin.pid), "actual_pid": Int(currentFrontPid ?? -1)]
                )
            }
            let (windows, _) = windowManager.listWindows(includeMinimized: false, policy: policy, includeElevatedLayers: true)
            try Self.verifyElevatedLayerKeyboardPolicy(windows: windows, policy: policy)
        }

        let chunkLimit = 12
        var buffer: [UniChar] = []

        func flushBuffer() throws {
            guard !buffer.isEmpty else { return }
            if killSwitch.isKilled { throw RPCError(.killed, killSwitch.killReason ?? "Kill switch engaged during typing.") }
            try verifyFrontmostMidTyping()
            guard let down = CGEvent(keyboardEventSource: eventSource, virtualKey: 0, keyDown: true),
                  let up = CGEvent(keyboardEventSource: eventSource, virtualKey: 0, keyDown: false) else {
                throw RPCError(.internalError, "Failed to allocate CGEvent for Unicode typing.")
            }
            down.flags = []; up.flags = []
            down.keyboardSetUnicodeString(stringLength: buffer.count, unicodeString: buffer)
            up.keyboardSetUnicodeString(stringLength: buffer.count, unicodeString: buffer)
            down.post(tap: .cghidEventTap); up.post(tap: .cghidEventTap)
            buffer.removeAll(keepingCapacity: true)
            if intervalMs > 0 { usleep(useconds_t(intervalMs * 1000)) }
        }

        func sendVirtualKey(_ code: CGKeyCode) throws {
            if killSwitch.isKilled { throw RPCError(.killed, killSwitch.killReason ?? "Kill switch engaged during typing.") }
            try verifyFrontmostMidTyping()
            guard let down = CGEvent(keyboardEventSource: eventSource, virtualKey: code, keyDown: true),
                  let up = CGEvent(keyboardEventSource: eventSource, virtualKey: code, keyDown: false) else {
                throw RPCError(.internalError, "Failed to allocate CGEvent for key.")
            }
            down.flags = []; up.flags = []
            down.post(tap: .cghidEventTap); up.post(tap: .cghidEventTap)
            if intervalMs > 0 { usleep(useconds_t(intervalMs * 1000)) }
        }

        for scalar in text.unicodeScalars {
            if scalar == "\n" { try flushBuffer(); try sendVirtualKey(36) }
            else if scalar == "\r" { continue }
            else if scalar == "\t" { try flushBuffer(); try sendVirtualKey(48) }
            else {
                let units = Array(String(scalar).utf16)
                if buffer.count + units.count > chunkLimit { try flushBuffer() }
                buffer.append(contentsOf: units)
            }
        }
        try flushBuffer()
    }

    private func performPressKey(
        key: String, modifiers: [String], windowId: String?, expectedPid: pid_t?,
        policy: DriverPolicy, windowManager: WindowManager, killSwitch: KillSwitchManager
    ) throws -> String {
        try ensureAccessibilityPermission()
        let activeWin = try verifyActiveWindowForKeyboard(windowId: windowId, expectedPid: expectedPid, policy: policy, windowManager: windowManager)
        let (modSet, flags) = try KeyMapper.flagsForModifiers(modifiers)
        let isSelf = policy.isSelfTarget(appId: activeWin.appId, pid: activeWin.pid)
        try KeyMapper.checkOsFatalShortcut(modifiers: modSet, key: key, isSelfTarget: isSelf)

        guard let keyCode = KeyMapper.keyCodes[key] else {
            throw RPCError(.invalidParams, "Unsupported canonical key name: '\(key)'.")
        }
        if killSwitch.isKilled { throw RPCError(.killed, killSwitch.killReason ?? "Kill switch engaged.") }

        let currentFrontPid = windowManager.frontmostApplicationPid()
        guard currentFrontPid == activeWin.pid else {
            throw RPCError(
                .windowUnavailable,
                "Frontmost application changed before press_key (expected pid \(activeWin.pid), got \(currentFrontPid ?? -1)).",
                data: ["window_id": String(activeWin.windowId), "expected_pid": Int(activeWin.pid), "actual_pid": Int(currentFrontPid ?? -1)]
            )
        }

        let pressedModCodes = pressModifiers(modSet)
        defer { releaseModifiers(pressedModCodes) }

        guard let down = CGEvent(keyboardEventSource: eventSource, virtualKey: keyCode, keyDown: true),
              let up = CGEvent(keyboardEventSource: eventSource, virtualKey: keyCode, keyDown: false) else {
            throw RPCError(.internalError, "Failed to allocate CGEvent for press_key.")
        }
        down.flags = flags; up.flags = flags
        down.post(tap: .cghidEventTap)
        usleep(18_000)
        up.post(tap: .cghidEventTap)
        usleep(12_000)

        return (modSet.sorted() + [key]).joined(separator: "+")
    }

    private func pressModifiers(_ mods: Set<String>) -> [CGKeyCode] {
        var pressed: [CGKeyCode] = []
        var activeFlags: CGEventFlags = []
        for mod in mods.sorted() {
            guard let code = KeyMapper.modifierKeyCodes[mod] else { continue }
            activeFlags.insert(KeyMapper.flagForModifier(mod))
            if let down = CGEvent(keyboardEventSource: eventSource, virtualKey: code, keyDown: true) {
                down.flags = activeFlags
                down.post(tap: .cghidEventTap)
                pressed.append(code)
            }
        }
        if !pressed.isEmpty { usleep(10_000) }
        return pressed
    }

    private func releaseModifiers(_ codes: [CGKeyCode]) {
        for code in codes.reversed() {
            if let up = CGEvent(keyboardEventSource: eventSource, virtualKey: code, keyDown: false) {
                up.flags = []
                up.post(tap: .cghidEventTap)
            }
        }
    }
}
