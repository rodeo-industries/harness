import Foundation
import AppKit
import ApplicationServices
import CoreGraphics

struct StoredAXElement {
    let ref: String
    let element: AXUIElement
    let rawRole: String
    let bounds: CGRect
    let pid: pid_t
    let windowId: CGWindowID
    let appId: String
    let appName: String
}

struct SnapshotEntry {
    let snapshotId: String
    let epoch: Int
    let windowId: CGWindowID
    let pid: pid_t
    let appId: String
    let appName: String
    let elements: [String: StoredAXElement]
}

final class AccessibilityEngine {
    static let maxCachedSnapshots = 8
    static let messagingTimeoutSeconds: Float = 1.0

    private static let chromiumElectronBundlePrefixes: [String] = [
        "com.google.chrome", "com.brave.browser", "com.microsoft.edgemac",
        "company.thebrowser.browser", "org.chromium.chromium", "com.microsoft.vscode",
        "com.tinyspeck.slackmacgap", "com.hnc.discord", "com.linear",
        "notion.id", "com.figma.desktop", "md.obsidian", "com.electron."
    ]

    private static let interactiveRoles: Set<String> = [
        "AXButton", "AXTextField", "AXSecureTextField", "AXTextArea",
        "AXCheckBox", "AXRadioButton", "AXPopUpButton", "AXComboBox",
        "AXMenuButton", "AXMenuItem", "AXTab", "AXSlider", "AXLink",
        "AXSwitch", "AXIncrementor", "AXSearchField", "AXDisclosureTriangle",
        "AXCell", "AXRow", "AXOutline", "AXTable", "AXScrollArea",
        "AXToolbar", "AXSegmentedControl", "AXDateField", "AXColorWell"
    ]

    private static let interactiveActions: Set<String> = [
        "AXPress", "AXConfirm", "AXShowMenu", "AXIncrement", "AXDecrement",
        "AXPick", "AXCancel", "AXOpen"
    ]

    let bootTag: String
    private let lock = NSLock()
    private var nextEpoch: Int = 0
    private var snapshotOrder: [String] = []
    private var snapshotsById: [String: SnapshotEntry] = [:]

    init(bootTag: String = HelperIdentity.bootTag) {
        self.bootTag = bootTag
    }

    func clearCache() {
        lock.lock()
        snapshotOrder.removeAll()
        snapshotsById.removeAll()
        lock.unlock()
    }

    // MARK: - Window Matching (100% Public API)

    private static func axWindowMatchScore(candidate: AXUIElement, matching win: WindowInfo) -> Double {
        var score: Double = 0.0
        if let rect = axBounds(of: candidate) {
            let diff = abs(rect.origin.x - win.bounds.origin.x)
                + abs(rect.origin.y - win.bounds.origin.y)
                + abs(rect.size.width - win.bounds.size.width)
                + abs(rect.size.height - win.bounds.size.height)
            if diff <= 8.0 { score += 100.0 - diff }
            else if diff <= 60.0 { score += 50.0 - (diff * 0.5) }
        }
        if !win.title.isEmpty, let title = axString(candidate, kAXTitleAttribute as CFString), title == win.title {
            score += 40.0
        }
        return score
    }

    static func findAXWindow(for appEl: AXUIElement, matching win: WindowInfo, allowFallback: Bool = true) -> AXUIElement? {
        AXUIElementSetMessagingTimeout(appEl, messagingTimeoutSeconds)

        var windowsRef: CFTypeRef?
        let status = AXUIElementCopyAttributeValue(appEl, kAXWindowsAttribute as CFString, &windowsRef)
        if status == .success, let axWindows = windowsRef as? [AXUIElement], !axWindows.isEmpty {
            var bestWindow: AXUIElement?
            var bestScore: Double = -1.0
            for candidate in axWindows {
                let score = axWindowMatchScore(candidate: candidate, matching: win)
                if score > bestScore {
                    bestScore = score
                    bestWindow = candidate
                }
            }
            if let matched = bestWindow, bestScore >= 20.0 { return matched }
            guard allowFallback else { return nil }
            if let focused = axElementAttribute(appEl, kAXFocusedWindowAttribute as CFString) { return focused }
            if let main = axElementAttribute(appEl, kAXMainWindowAttribute as CFString) { return main }
            return axWindows.first
        }

        guard allowFallback else {
            for attr in [kAXFocusedWindowAttribute as CFString, kAXMainWindowAttribute as CFString] {
                if let candidate = axElementAttribute(appEl, attr),
                   axWindowMatchScore(candidate: candidate, matching: win) >= 20.0 {
                    return candidate
                }
            }
            return nil
        }

        return axElementAttribute(appEl, kAXFocusedWindowAttribute as CFString)
            ?? axElementAttribute(appEl, kAXMainWindowAttribute as CFString)
    }

    // MARK: - Snapshot Tree Walk

    func snapshot(
        windowId: String?,
        interactiveOnly: Bool,
        maxDepth: Int,
        maxNodes: Int,
        query: String?,
        timeoutMs: Int,
        policy: DriverPolicy,
        windowManager: WindowManager
    ) throws -> [String: Any] {
        guard AXIsProcessTrusted() else {
            throw RPCError(
                .permissionDenied,
                "macOS Accessibility permission is required for ax.snapshot. Grant access in System Settings -> Privacy & Security -> Accessibility.",
                data: ["missing_permission": "accessibility"]
            )
        }

        let win = try windowManager.findWindow(windowId: windowId, policy: policy, mutating: false)
        let appEl = AXUIElementCreateApplication(win.pid)
        AXUIElementSetMessagingTimeout(appEl, Self.messagingTimeoutSeconds)

        let clampedDepth = max(1, min(15, maxDepth))
        let clampedNodes = max(10, min(400, maxNodes))
        let clampedTimeoutMs = max(500, min(10_000, timeoutMs))
        let queryNorm = query?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()

        let explicitWindow = (windowId != nil && !windowId!.isEmpty)
        let isChromiumLike = Self.isChromiumOrElectron(bundleId: win.appId)
        if isChromiumLike {
            _ = AXUIElementSetAttributeValue(appEl, "AXManualAccessibility" as CFString, kCFBooleanTrue)
        }

        var axWindow = Self.findAXWindow(for: appEl, matching: win, allowFallback: !explicitWindow)
        if axWindow == nil {
            _ = AXUIElementSetAttributeValue(appEl, "AXManualAccessibility" as CFString, kCFBooleanTrue)
            usleep(50_000)
            axWindow = Self.findAXWindow(for: appEl, matching: win, allowFallback: !explicitWindow)
        }

        guard let rootWindow = axWindow else {
            throw RPCError(
                .windowUnavailable,
                explicitWindow
                    ? "Requested window '\(win.windowId)' could not be matched to an Accessibility window."
                    : "Accessibility tree for window '\(win.windowId)' is unavailable.",
                data: ["window_id": String(win.windowId)]
            )
        }

        var walk = walkTree(
            root: rootWindow,
            interactiveOnly: interactiveOnly,
            maxDepth: clampedDepth,
            maxNodes: clampedNodes,
            queryNorm: queryNorm,
            timeoutMs: clampedTimeoutMs
        )

        if walk.items.count <= 2 && !isChromiumLike {
            if AXUIElementSetAttributeValue(appEl, "AXManualAccessibility" as CFString, kCFBooleanTrue) == .success {
                usleep(60_000)
                if let refreshedRoot = Self.findAXWindow(for: appEl, matching: win, allowFallback: !explicitWindow) {
                    let retryWalk = walkTree(
                        root: refreshedRoot,
                        interactiveOnly: interactiveOnly,
                        maxDepth: clampedDepth,
                        maxNodes: clampedNodes,
                        queryNorm: queryNorm,
                        timeoutMs: clampedTimeoutMs
                    )
                    if retryWalk.items.count > walk.items.count { walk = retryWalk }
                }
            }
        }

        lock.lock()
        nextEpoch += 1
        let epoch = nextEpoch
        let snapshotId = "s\(bootTag)_\(epoch)"

        var storedMap: [String: StoredAXElement] = [:]
        var serializedElements: [[String: Any]] = []
        serializedElements.reserveCapacity(walk.items.count)

        for (index, item) in walk.items.enumerated() {
            let ref = "@\(snapshotId):e\(index + 1)"
            storedMap[ref] = StoredAXElement(
                ref: ref, element: item.element, rawRole: item.rawRole, bounds: item.bounds,
                pid: win.pid, windowId: win.windowId, appId: win.appId, appName: win.appName
            )
            var dict: [String: Any] = [
                "ref": ref, "role": item.normalizedRole, "name": item.name,
                "enabled": item.enabled, "focused": item.focused, "depth": item.depth,
                "bounds": item.bounds.toJSONDict(), "actions": item.actions
            ]
            if !item.subrole.isEmpty { dict["subrole"] = item.subrole }
            if !item.descriptionText.isEmpty { dict["description"] = item.descriptionText }
            if let val = item.value { dict["value"] = val }
            serializedElements.append(dict)
        }

        snapshotsById[snapshotId] = SnapshotEntry(
            snapshotId: snapshotId, epoch: epoch, windowId: win.windowId,
            pid: win.pid, appId: win.appId, appName: win.appName, elements: storedMap
        )
        snapshotOrder.append(snapshotId)
        while snapshotOrder.count > Self.maxCachedSnapshots {
            snapshotsById.removeValue(forKey: snapshotOrder.removeFirst())
        }
        lock.unlock()

        return [
            "snapshot_id": snapshotId,
            "epoch": epoch,
            "window": win.toSummaryDict(),
            "truncated": walk.truncated,
            "element_count": serializedElements.count,
            "elements": serializedElements
        ]
    }

    private struct WalkedItem {
        let element: AXUIElement
        let rawRole: String
        let normalizedRole: String
        let subrole: String
        let name: String
        let descriptionText: String
        let value: String?
        let enabled: Bool
        let focused: Bool
        let depth: Int
        let bounds: CGRect
        let actions: [String]
    }

    private struct WalkResult {
        let items: [WalkedItem]
        let truncated: Bool
    }

    private func walkTree(
        root: AXUIElement,
        interactiveOnly: Bool,
        maxDepth: Int,
        maxNodes: Int,
        queryNorm: String?,
        timeoutMs: Int
    ) -> WalkResult {
        let deadline = Date().addingTimeInterval(Double(timeoutMs) / 1000.0)
        var queue: [(AXUIElement, Int)] = [(root, 0)]
        var queueHead = 0
        var items: [WalkedItem] = []
        var visitedCount = 0
        let maxVisitedNodes = 2500
        var truncated = false

        while queueHead < queue.count {
            if items.count >= maxNodes || visitedCount >= maxVisitedNodes || Date() >= deadline {
                truncated = true
                break
            }

            let (el, depth) = queue[queueHead]
            queueHead += 1
            visitedCount += 1

            let rawRole = Self.axString(el, kAXRoleAttribute as CFString) ?? ""
            let rawSubrole = Self.axString(el, kAXSubroleAttribute as CFString) ?? ""
            let title = Self.axString(el, kAXTitleAttribute as CFString) ?? ""
            let desc = Self.axString(el, kAXDescriptionAttribute as CFString) ?? ""
            let label = Self.axString(el, "AXLabel" as CFString) ?? ""
            let placeholder = Self.axString(el, kAXPlaceholderValueAttribute as CFString) ?? ""
            let enabled = Self.axBool(el, kAXEnabledAttribute as CFString) ?? true
            let focused = Self.axBool(el, kAXFocusedAttribute as CFString) ?? false
            let bounds = Self.axBounds(of: el) ?? .zero

            let isSecure = (rawRole == "AXSecureTextField" || rawSubrole == "AXSecureTextField")
            let maskedValue: String? = isSecure ? "••••" : Self.axValueString(el)

            let rawActions = Self.axActionNames(el)
            let normActions = rawActions.map { Self.normalizeAXToken($0) }
            let normRole = Self.normalizeAXToken(rawRole)
            let normSubrole = Self.normalizeAXToken(rawSubrole)

            let displayName: String
            if !title.isEmpty { displayName = title }
            else if !label.isEmpty { displayName = label }
            else if !desc.isEmpty { displayName = desc }
            else if !placeholder.isEmpty { displayName = placeholder }
            else if !isSecure, let v = maskedValue, !v.isEmpty, rawRole == "AXStaticText" { displayName = v }
            else { displayName = "" }

            let isInteractive = Self.interactiveRoles.contains(rawRole)
                || rawActions.contains(where: { Self.interactiveActions.contains($0) })
                || focused

            let includeNode: Bool
            if depth == 0 { includeNode = !interactiveOnly }
            else if interactiveOnly { includeNode = isInteractive }
            else { includeNode = isInteractive || !displayName.isEmpty || (maskedValue != nil && !maskedValue!.isEmpty) }

            if includeNode {
                let matchesQuery: Bool
                if let q = queryNorm, !q.isEmpty {
                    let searchableValue = isSecure ? "" : (maskedValue ?? "")
                    matchesQuery = normRole.contains(q) || displayName.lowercased().contains(q)
                        || desc.lowercased().contains(q) || searchableValue.lowercased().contains(q)
                } else {
                    matchesQuery = true
                }

                if matchesQuery {
                    items.append(WalkedItem(
                        element: el, rawRole: rawRole, normalizedRole: normRole, subrole: normSubrole,
                        name: Self.truncateText(displayName, maxLen: 200),
                        descriptionText: Self.truncateText(desc, maxLen: 200),
                        value: maskedValue.map { isSecure ? $0 : Self.truncateText($0, maxLen: 200) },
                        enabled: enabled, focused: focused, depth: depth, bounds: bounds, actions: normActions
                    ))
                }
            }

            if depth < maxDepth {
                for child in Self.axChildren(of: el) {
                    queue.append((child, depth + 1))
                }
            }
        }

        return WalkResult(items: items, truncated: truncated)
    }

    // MARK: - Ref Parsing, Validation & Semantic Actions

    static func parseRef(_ ref: String) -> (snapshotId: String, elementIndex: Int)? {
        let trimmed = ref.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix("@s") else { return nil }
        let parts = trimmed.dropFirst().split(separator: ":", omittingEmptySubsequences: false)
        guard parts.count == 2 else { return nil }
        let snapPart = String(parts[0])
        let elemPart = String(parts[1])
        guard snapPart.hasPrefix("s"), elemPart.hasPrefix("e"),
              let idx = Int(elemPart.dropFirst()), idx > 0 else {
            return nil
        }
        let snapBody = snapPart.dropFirst()
        if let underscoreIdx = snapBody.firstIndex(of: "_") {
            let tag = snapBody[..<underscoreIdx]
            let epochStr = snapBody[snapBody.index(after: underscoreIdx)...]
            guard !tag.isEmpty, tag.count <= 16,
                  tag.allSatisfy({ $0.isASCII && ($0.isHexDigit || $0.isLetter || $0.isNumber) }),
                  let epoch = Int(epochStr), epoch > 0 else {
                return nil
            }
            return (snapPart, idx)
        } else {
            guard let epoch = Int(snapBody), epoch > 0 else { return nil }
            return (snapPart, idx)
        }
    }

    func resolveAndValidateRef(_ ref: String, policy: DriverPolicy) throws -> StoredAXElement {
        guard AXIsProcessTrusted() else {
            throw RPCError(
                .permissionDenied,
                "macOS Accessibility permission is required for semantic actions.",
                data: ["missing_permission": "accessibility"]
            )
        }

        guard let parsed = Self.parseRef(ref) else {
            throw RPCError(.invalidParams, "Invalid accessibility ref '\(ref)'. Expected format '@s<tag>_<epoch>:e<idx>'.")
        }

        if !parsed.snapshotId.hasPrefix("s\(bootTag)_") {
            throw RPCError(
                .staleRef,
                "Snapshot '\(parsed.snapshotId)' is from a previous helper session. Take a fresh computer_snapshot.",
                data: ["ref": ref, "snapshot_id": parsed.snapshotId]
            )
        }

        lock.lock()
        let entry = snapshotsById[parsed.snapshotId]
        lock.unlock()

        guard let snapshot = entry else {
            throw RPCError(
                .staleRef,
                "Snapshot '\(parsed.snapshotId)' has expired from the 8-snapshot cache. Take a fresh computer_snapshot.",
                data: ["ref": ref, "snapshot_id": parsed.snapshotId]
            )
        }

        guard let stored = snapshot.elements[ref] else {
            throw RPCError(.staleRef, "Element ref '\(ref)' does not exist in snapshot '\(parsed.snapshotId)'.", data: ["ref": ref])
        }

        let decision = policy.evaluate(appId: stored.appId, appName: stored.appName, pid: stored.pid, mutating: true)
        if !decision.allowed {
            throw RPCError(.policyDenied, decision.reason ?? "Target app is blocked by policy.", data: ["ref": ref, "app_id": stored.appId])
        }

        guard NSRunningApplication(processIdentifier: stored.pid) != nil else {
            throw RPCError(.staleRef, "Application for ref '\(ref)' is no longer running.", data: ["ref": ref])
        }

        AXUIElementSetMessagingTimeout(stored.element, Self.messagingTimeoutSeconds)
        var roleRef: CFTypeRef?
        let roleStatus = AXUIElementCopyAttributeValue(stored.element, kAXRoleAttribute as CFString, &roleRef)
        guard roleStatus == .success, let currentRole = roleRef as? String else {
            throw RPCError(.staleRef, "Element '\(ref)' is no longer valid in the UI hierarchy. Re-snapshot first.", data: ["ref": ref])
        }
        if !stored.rawRole.isEmpty && currentRole != stored.rawRole {
            throw RPCError(.staleRef, "Element '\(ref)' changed role from '\(stored.rawRole)' to '\(currentRole)'. Re-snapshot first.", data: ["ref": ref])
        }

        if stored.bounds.width > 0 && stored.bounds.height > 0,
           let currentBounds = Self.axBounds(of: stored.element) {
            if currentBounds.width < 1 || currentBounds.height < 1 {
                throw RPCError(.staleRef, "Element '\(ref)' collapsed to zero size. Re-snapshot first.", data: ["ref": ref])
            }
            let driftX = abs(currentBounds.midX - stored.bounds.midX)
            let driftY = abs(currentBounds.midY - stored.bounds.midY)
            if driftX > 150.0 || driftY > 150.0 {
                throw RPCError(.staleRef, "Element '\(ref)' moved significantly since snapshot (\(Int(driftX))x\(Int(driftY))pt drift). Re-snapshot first.", data: ["ref": ref])
            }
        }

        return stored
    }

    func performPress(ref: String, policy: DriverPolicy) throws -> [String: Any] {
        let stored = try resolveAndValidateRef(ref, policy: policy)
        let preferredActions = [kAXPressAction as String, kAXConfirmAction as String, kAXPickAction as String, kAXShowMenuAction as String]
        let supported = Set(Self.axActionNames(stored.element))

        for action in preferredActions {
            if supported.contains(action) || action == (kAXPressAction as String) {
                if AXUIElementPerformAction(stored.element, action as CFString) == .success {
                    return ["ok": true, "ref": ref, "performed_action": Self.normalizeAXToken(action)]
                }
            }
        }
        // Fallback to AXSelected for selectable rows/tabs/items (merged ax_select)
        var settable = DarwinBoolean(false)
        if AXUIElementIsAttributeSettable(stored.element, kAXSelectedAttribute as CFString, &settable) == .success,
           settable.boolValue,
           AXUIElementSetAttributeValue(stored.element, kAXSelectedAttribute as CFString, kCFBooleanTrue) == .success {
            return ["ok": true, "ref": ref, "performed_action": "select"]
        }
        throw RPCError(.internalError, "Element '\(ref)' did not accept AXPress/AXConfirm/AXSelected. Try coordinate click instead.", data: ["ref": ref])
    }

    func performSetValue(ref: String, value: String, policy: DriverPolicy) throws -> [String: Any] {
        let stored = try resolveAndValidateRef(ref, policy: policy)
        var settable = DarwinBoolean(false)
        let checkErr = AXUIElementIsAttributeSettable(stored.element, kAXValueAttribute as CFString, &settable)
        if checkErr != .success || !settable.boolValue {
            throw RPCError(.internalError, "Element '\(ref)' does not support AXSetValue. Try ax_focus + type_text.", data: ["ref": ref])
        }
        let err = AXUIElementSetAttributeValue(stored.element, kAXValueAttribute as CFString, value as CFTypeRef)
        if err != .success {
            throw RPCError(.internalError, "AXSetValue failed for '\(ref)' (AXError \(err.rawValue)).", data: ["ref": ref])
        }
        return ["ok": true, "ref": ref, "length": value.count]
    }

    func performFocus(ref: String, policy: DriverPolicy) throws -> [String: Any] {
        let stored = try resolveAndValidateRef(ref, policy: policy)
        if let app = NSRunningApplication(processIdentifier: stored.pid) {
            if #available(macOS 14.0, *) { app.activate() }
            else { app.activate(options: [.activateIgnoringOtherApps]) }
        }
        if AXUIElementSetAttributeValue(stored.element, kAXFocusedAttribute as CFString, kCFBooleanTrue) != .success {
            if let winEl = Self.axElementAttribute(stored.element, kAXWindowAttribute as CFString) {
                _ = AXUIElementPerformAction(winEl, kAXRaiseAction as CFString)
            }
            _ = AXUIElementSetAttributeValue(stored.element, kAXFocusedAttribute as CFString, kCFBooleanTrue)
        }
        return ["ok": true, "ref": ref, "performed_action": "focus"]
    }

    func performScroll(ref: String, dx: Int, dy: Int, policy: DriverPolicy) throws -> (performedViaAX: Bool, center: CGPoint, bounds: CGRect, stored: StoredAXElement) {
        let stored = try resolveAndValidateRef(ref, policy: policy)
        let currentBounds = Self.axBounds(of: stored.element) ?? stored.bounds
        let center = CGPoint(x: currentBounds.midX, y: currentBounds.midY)
        if dx == 0 && dy == 0,
           AXUIElementPerformAction(stored.element, "AXScrollToVisible" as CFString) == .success {
            return (true, center, currentBounds, stored)
        }
        return (false, center, currentBounds, stored)
    }

    // MARK: - Low-level AX Helpers

    private static func isChromiumOrElectron(bundleId: String) -> Bool {
        let norm = DriverPolicy.normalize(bundleId)
        return chromiumElectronBundlePrefixes.contains { norm.hasPrefix($0) }
    }

    static func normalizeAXToken(_ token: String) -> String {
        if token.hasPrefix("AX") && token.count > 2 { return String(token.dropFirst(2)).lowercased() }
        return token.lowercased()
    }

    private static func truncateText(_ text: String, maxLen: Int) -> String {
        guard text.count > maxLen else { return text }
        return String(text[..<text.index(text.startIndex, offsetBy: maxLen)]) + "…"
    }

    private static func axString(_ el: AXUIElement, _ attr: CFString) -> String? {
        var ref: CFTypeRef?
        guard AXUIElementCopyAttributeValue(el, attr, &ref) == .success else { return nil }
        return ref as? String
    }

    private static func axBool(_ el: AXUIElement, _ attr: CFString) -> Bool? {
        var ref: CFTypeRef?
        guard AXUIElementCopyAttributeValue(el, attr, &ref) == .success else { return nil }
        return ref as? Bool
    }

    private static func axValueString(_ el: AXUIElement) -> String? {
        var ref: CFTypeRef?
        guard AXUIElementCopyAttributeValue(el, kAXValueAttribute as CFString, &ref) == .success, let val = ref else { return nil }
        if let s = val as? String { return s }
        if let n = val as? NSNumber {
            return CFGetTypeID(n) == CFBooleanGetTypeID() ? (n.boolValue ? "true" : "false") : n.stringValue
        }
        return nil
    }

    private static func axElementAttribute(_ el: AXUIElement, _ attr: CFString) -> AXUIElement? {
        var ref: CFTypeRef?
        guard AXUIElementCopyAttributeValue(el, attr, &ref) == .success, let val = ref,
              CFGetTypeID(val) == AXUIElementGetTypeID() else { return nil }
        return (val as! AXUIElement)
    }

    private static func axChildren(of el: AXUIElement) -> [AXUIElement] {
        var ref: CFTypeRef?
        if AXUIElementCopyAttributeValue(el, kAXVisibleChildrenAttribute as CFString, &ref) == .success,
           let arr = ref as? [AXUIElement], !arr.isEmpty { return arr }
        ref = nil
        if AXUIElementCopyAttributeValue(el, kAXChildrenAttribute as CFString, &ref) == .success,
           let arr = ref as? [AXUIElement] { return arr }
        return []
    }

    private static func axActionNames(_ el: AXUIElement) -> [String] {
        var namesRef: CFArray?
        guard AXUIElementCopyActionNames(el, &namesRef) == .success, let names = namesRef as? [String] else { return [] }
        return names
    }

    static func axBounds(of el: AXUIElement) -> CGRect? {
        var posRef: CFTypeRef?
        var sizeRef: CFTypeRef?
        guard AXUIElementCopyAttributeValue(el, kAXPositionAttribute as CFString, &posRef) == .success,
              AXUIElementCopyAttributeValue(el, kAXSizeAttribute as CFString, &sizeRef) == .success,
              let posVal = posRef, let sizeVal = sizeRef,
              CFGetTypeID(posVal) == AXValueGetTypeID(), CFGetTypeID(sizeVal) == AXValueGetTypeID() else { return nil }
        var pt = CGPoint.zero, sz = CGSize.zero
        guard AXValueGetValue(posVal as! AXValue, .cgPoint, &pt),
              AXValueGetValue(sizeVal as! AXValue, .cgSize, &sz) else { return nil }
        return CGRect(origin: pt, size: sz)
    }
}
