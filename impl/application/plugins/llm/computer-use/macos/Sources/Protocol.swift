import Foundation
import CoreGraphics

// MARK: - JSON-RPC 2.0 Error Codes

enum RPCErrorCode: Int {
    case permissionDenied = -32001
    case staleRef = -32002
    case windowUnavailable = -32003
    case uipiBlocked = -32004
    case captureTimeout = -32005
    case policyDenied = -32006
    case killed = -32007

    case invalidRequest = -32600
    case methodNotFound = -32601
    case invalidParams = -32602
    case internalError = -32603

    var symbolicName: String {
        switch self {
        case .permissionDenied: return "PERMISSION_DENIED"
        case .staleRef: return "STALE_REF"
        case .windowUnavailable: return "WINDOW_UNAVAILABLE"
        case .uipiBlocked: return "UIPI_BLOCKED"
        case .captureTimeout: return "CAPTURE_TIMEOUT"
        case .policyDenied: return "POLICY_DENIED"
        case .killed: return "KILLED"
        case .invalidRequest: return "INVALID_REQUEST"
        case .methodNotFound: return "METHOD_NOT_FOUND"
        case .invalidParams: return "INVALID_PARAMS"
        case .internalError: return "INTERNAL_ERROR"
        }
    }
}

struct RPCError: Error {
    let code: RPCErrorCode
    let message: String
    let data: [String: Any]

    init(_ code: RPCErrorCode, _ message: String, data: [String: Any] = [:]) {
        self.code = code
        self.message = message
        var merged = data
        merged["error_code"] = code.symbolicName
        self.data = merged
    }

    func toJSONObject() -> [String: Any] {
        return ["code": code.rawValue, "message": message, "data": data]
    }
}

struct RPCRequest {
    let id: Any?
    let method: String
    let params: [String: Any]
}

// MARK: - Synchronized NDJSON-RPC 2.0 Stdio Transport

final class StdioTransport {
    private let writeLock = NSLock()
    private let stderrLock = NSLock()
    private let stdoutHandle = FileHandle.standardOutput
    private let stderrHandle = FileHandle.standardError

    func sendResult(id: Any, result: [String: Any]) {
        writeJSONLine(["jsonrpc": "2.0", "id": id, "result": result])
    }

    func sendError(id: Any?, error: RPCError) {
        writeJSONLine(["jsonrpc": "2.0", "id": id ?? NSNull(), "error": error.toJSONObject()])
    }

    func sendNotification(method: String, params: [String: Any]) {
        writeJSONLine(["jsonrpc": "2.0", "method": method, "params": params])
    }

    private func writeJSONLine(_ object: [String: Any]) {
        writeLock.lock()
        defer { writeLock.unlock() }
        do {
            var data = try JSONSerialization.data(withJSONObject: object, options: [.withoutEscapingSlashes])
            data.append(0x0A)
            stdoutHandle.write(data)
        } catch {
            logStderr("Failed to serialize JSON-RPC response: \(error)")
        }
    }

    func logStderr(_ message: String) {
        stderrLock.lock()
        defer { stderrLock.unlock() }
        if let data = "[\(iso8601Now())] [CordisComputerUse] \(message)\n".data(using: .utf8) {
            stderrHandle.write(data)
        }
    }

    static func parseRequest(from line: String) throws -> RPCRequest {
        guard let data = line.data(using: .utf8) else {
            throw RPCError(.invalidRequest, "Request line is not valid UTF-8.")
        }
        let raw: Any
        do {
            raw = try JSONSerialization.jsonObject(with: data, options: [])
        } catch {
            throw RPCError(.invalidRequest, "Invalid JSON: \(error.localizedDescription)")
        }
        guard let dict = raw as? [String: Any],
              let method = dict["method"] as? String, !method.isEmpty else {
            throw RPCError(.invalidRequest, "JSON-RPC message must be an object with a non-empty 'method'.")
        }
        let params: [String: Any]
        if let p = dict["params"] as? [String: Any] {
            params = p
        } else if dict["params"] == nil || dict["params"] is NSNull {
            params = [:]
        } else {
            throw RPCError(.invalidParams, "'params' must be a JSON object.")
        }
        return RPCRequest(id: dict["id"], method: method, params: params)
    }
}

// MARK: - Per-Launch Helper Identity

enum HelperIdentity {
    static let bootTag: String = String(format: "%04x", UInt16.random(in: 0...UInt16.max))
}

// MARK: - Flat Set Policy Lookup (Configured by Clojure policy.clj)

struct PolicyDecision {
    let allowed: Bool
    let reason: String?
    let isSelfTarget: Bool
}

final class DriverPolicy {
    private let lock = NSLock()

    private static let initialSelfIds: Set<String> = [
        "co.cordis.desktop", "co.cordis.desktop.computer-use",
        "org.cordis.chat", "org.cordis.chat.dev"
    ]

    private var deniedIds: [String] = []
    private var deniedNames: Set<String> = []
    private var allowlist: [String] = []
    private var selfIds: Set<String> = DriverPolicy.initialSelfIds
    private var selfPids: Set<pid_t>
    private var defaultMaxImageEdge: Int = 1280

    init(parentPid: pid_t?) {
        var pids: Set<pid_t> = [ProcessInfo.processInfo.processIdentifier]
        if let ppid = parentPid, ppid > 0 { pids.insert(ppid) }
        self.selfPids = pids
    }

    var configuredMaxImageEdge: Int {
        lock.lock(); defer { lock.unlock() }
        return defaultMaxImageEdge
    }

    var hasAllowlist: Bool {
        lock.lock(); defer { lock.unlock() }
        return !allowlist.isEmpty
    }

    func configure(
        deniedIds: [String]?,
        deniedNames: [String]?,
        allowlist: [String]?,
        selfIds: [String]?,
        selfPids: [pid_t]?,
        maxImageEdge: Int?,
        onFilterChange: (() -> Void)? = nil
    ) -> [String: Any] {
        lock.lock()
        let prev = (self.deniedIds, self.deniedNames, self.allowlist, self.selfIds, self.selfPids)

        if let ids = deniedIds { self.deniedIds = Array(Set(ids.map(Self.normalize).filter { !$0.isEmpty })).sorted() }
        if let names = deniedNames { self.deniedNames = Set(names.map(Self.normalize).filter { !$0.isEmpty }) }
        if let allow = allowlist { self.allowlist = Array(Set(allow.map(Self.normalize).filter { !$0.isEmpty })).sorted() }
        if let sids = selfIds { self.selfIds = Self.initialSelfIds.union(sids.map(Self.normalize).filter { !$0.isEmpty }) }
        if let pids = selfPids {
            for p in pids where p > 0 { self.selfPids.insert(p) }
        }
        if let edge = maxImageEdge { self.defaultMaxImageEdge = max(640, min(2048, edge)) }

        let changed = self.deniedIds != prev.0 || self.deniedNames != prev.1 ||
            self.allowlist != prev.2 || self.selfIds != prev.3 || self.selfPids != prev.4

        let summary: [String: Any] = [
            "denied_count": self.deniedIds.count + self.deniedNames.count,
            "allowlist_count": self.allowlist.count,
            "self_pids": self.selfPids.sorted().map { Int($0) },
            "max_image_edge": self.defaultMaxImageEdge
        ]
        lock.unlock()

        if changed { onFilterChange?() }
        return summary
    }

    static func normalize(_ value: String) -> String {
        value.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    private static func matches(_ patterns: [String], _ candidates: [String]) -> Bool {
        for pat in patterns {
            if pat.hasSuffix("*") {
                let pfx = String(pat.dropLast())
                if candidates.contains(where: { $0.hasPrefix(pfx) }) { return true }
            } else if candidates.contains(pat) {
                return true
            }
        }
        return false
    }

    func isSelfTarget(appId: String?, pid: pid_t?) -> Bool {
        lock.lock()
        let pids = selfPids, ids = selfIds
        lock.unlock()
        if let pid = pid, pids.contains(pid) { return true }
        if let appId = appId, ids.contains(Self.normalize(appId)) { return true }
        return false
    }

    func evaluate(appId: String?, appName: String?, pid: pid_t?, mutating: Bool) -> PolicyDecision {
        let names = appName.map { [$0] } ?? []
        return evaluate(appId: appId, appNames: names, pid: pid, mutating: mutating)
    }

    func evaluate(appId: String?, appNames: [String], pid: pid_t?, mutating: Bool) -> PolicyDecision {
        lock.lock()
        let curDeniedIds = deniedIds, curDeniedNames = deniedNames, curAllowlist = allowlist
        let curSelfPids = selfPids, curSelfIds = selfIds
        lock.unlock()

        let normId = appId.map(Self.normalize) ?? ""
        var seen = Set<String>()
        var normNames: [String] = []
        for name in appNames {
            let n = Self.normalize(name)
            if !n.isEmpty && seen.insert(n).inserted {
                normNames.append(n)
            }
        }
        let candidates = (normId.isEmpty ? [] : [normId]) + normNames
        let label = appNames.first(where: { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty })
            ?? (appId?.isEmpty == false ? appId! : "unknown")
        let isSelf = (pid != nil && curSelfPids.contains(pid!)) || (!normId.isEmpty && curSelfIds.contains(normId))

        if mutating && isSelf {
            return PolicyDecision(allowed: false, reason: "Mutating computer-use input targeting Cordis itself is blocked.", isSelfTarget: true)
        }
        if Self.matches(curDeniedIds, candidates) || normNames.contains(where: { curDeniedNames.contains($0) }) {
            return PolicyDecision(allowed: false, reason: "Target app '\(label)' is blocked by the computer-use denylist.", isSelfTarget: isSelf)
        }
        if !curAllowlist.isEmpty && !Self.matches(curAllowlist, candidates) {
            return PolicyDecision(allowed: false, reason: "Target app '\(label)' is not in the computer-use allowlist.", isSelfTarget: isSelf)
        }
        return PolicyDecision(allowed: true, reason: nil, isSelfTarget: isSelf)
    }

    func shouldRedactWindow(appId: String?, appName: String?, pid: pid_t?) -> Bool {
        !evaluate(appId: appId, appName: appName, pid: pid, mutating: false).allowed
    }
}

// MARK: - Strict snake_case Param Helpers

func iso8601Now() -> String {
    let fmt = ISO8601DateFormatter()
    fmt.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    return fmt.string(from: Date())
}

extension CGRect {
    func toJSONDict() -> [String: Any] {
        ["x": Double(origin.x), "y": Double(origin.y), "w": Double(size.width), "h": Double(size.height)]
    }
}

func stringParam(_ params: [String: Any], _ key: String) -> String? {
    if let s = params[key] as? String {
        let trimmed = s.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : trimmed
    }
    if let n = params[key] as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID() { return n.stringValue }
    return nil
}

func rawStringParam(_ params: [String: Any], _ key: String) -> String? {
    params[key] as? String
}

func intParam(_ params: [String: Any], _ key: String) -> Int? {
    if let v = params[key] as? Int { return v }
    if let n = params[key] as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID() { return n.intValue }
    return nil
}

func doubleParam(_ params: [String: Any], _ key: String) -> Double? {
    if let v = params[key] as? Double { return v }
    if let v = params[key] as? Int { return Double(v) }
    if let n = params[key] as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID() { return n.doubleValue }
    return nil
}

func boolParam(_ params: [String: Any], _ key: String) -> Bool? {
    if let b = params[key] as? Bool { return b }
    if let n = params[key] as? NSNumber, CFGetTypeID(n) == CFBooleanGetTypeID() { return n.boolValue }
    return nil
}

func stringArrayParam(_ params: [String: Any], _ key: String) -> [String]? {
    if let arr = params[key] as? [String] { return arr }
    if let arr = params[key] as? [Any] { return arr.compactMap { $0 as? String } }
    return nil
}

func pidArrayParam(_ params: [String: Any], _ key: String) -> [pid_t]? {
    guard let arr = params[key] as? [Any] else { return nil }
    return arr.compactMap { item in
        if let n = item as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID() { return pid_t(n.int32Value) }
        return nil
    }
}
