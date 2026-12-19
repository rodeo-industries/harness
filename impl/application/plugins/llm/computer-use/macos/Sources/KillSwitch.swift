import Foundation
import CoreGraphics

final class KillSwitchManager {
    private let lock = NSLock()
    private var _killed: Bool = false
    private var _killReason: String? = nil

    private var eventTap: CFMachPort?
    private var runLoopSource: CFRunLoopSource?
    private var onKillTriggered: ((_ hotkey: String) -> Void)?
    private let transport: StdioTransport

    static let defaultHotkeyLabel = "ctrl+opt+cmd+escape"

    init(transport: StdioTransport) {
        self.transport = transport
    }

    var isKilled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return _killed
    }

    var killReason: String? {
        lock.lock()
        defer { lock.unlock() }
        return _killReason
    }

    func engage(reason: String, notify: Bool, asyncNotify: Bool = false) -> [String: Any] {
        lock.lock()
        let wasKilled = _killed
        _killed = true
        _killReason = reason
        let callback = onKillTriggered
        lock.unlock()

        if notify && !wasKilled, let callback = callback {
            if asyncNotify {
                DispatchQueue.global(qos: .userInitiated).async {
                    callback(Self.defaultHotkeyLabel)
                }
            } else {
                callback(Self.defaultHotkeyLabel)
            }
        }

        return ["killed": true, "reason": reason]
    }

    func reset() -> [String: Any] {
        lock.lock()
        _killed = false
        _killReason = nil
        lock.unlock()
        return ["killed": false]
    }

    /// Install the global CGEventTap at .cgSessionEventTap on the main runloop.
    /// Safe to call even before Accessibility permission is granted (retries cleanly).
    func startEventTap(onTriggered: @escaping (_ hotkey: String) -> Void) {
        lock.lock()
        self.onKillTriggered = onTriggered
        let alreadyRunning = (eventTap != nil)
        lock.unlock()

        if alreadyRunning { return }

        let installBlock: () -> Void = { [weak self] in self?.installTapOnMainRunLoop() }
        if Thread.isMainThread {
            installBlock()
        } else {
            DispatchQueue.main.async(execute: installBlock)
        }
    }

    func retryEventTapIfNeeded() {
        lock.lock()
        let needsInstall = (eventTap == nil)
        lock.unlock()
        guard needsInstall else { return }
        DispatchQueue.main.async { [weak self] in
            self?.installTapOnMainRunLoop()
        }
    }

    func stop() {
        let teardown = { [weak self] in
            guard let self = self else { return }
            self.lock.lock()
            let tap = self.eventTap
            let src = self.runLoopSource
            self.eventTap = nil
            self.runLoopSource = nil
            self.lock.unlock()

            if let tap = tap {
                CGEvent.tapEnable(tap: tap, enable: false)
            }
            if let src = src {
                CFRunLoopRemoveSource(CFRunLoopGetMain(), src, .commonModes)
            }
        }
        if Thread.isMainThread {
            teardown()
        } else {
            DispatchQueue.main.sync(execute: teardown)
        }
    }

    private func installTapOnMainRunLoop() {
        lock.lock()
        if eventTap != nil {
            lock.unlock()
            return
        }
        lock.unlock()

        let mask: CGEventMask = (1 << CGEventType.keyDown.rawValue)
        let refcon = Unmanaged.passUnretained(self).toOpaque()

        let callback: CGEventTapCallBack = { proxy, type, event, userInfo in
            guard let userInfo = userInfo else {
                return Unmanaged.passUnretained(event)
            }
            let manager = Unmanaged<KillSwitchManager>.fromOpaque(userInfo).takeUnretainedValue()
            return manager.handleTapEvent(proxy: proxy, type: type, event: event)
        }

        var tap = CGEvent.tapCreate(
            tap: .cgSessionEventTap,
            place: .headInsertEventTap,
            options: .defaultTap,
            eventsOfInterest: mask,
            callback: callback,
            userInfo: refcon
        )
        if tap == nil {
            tap = CGEvent.tapCreate(
                tap: .cgSessionEventTap,
                place: .headInsertEventTap,
                options: .listenOnly,
                eventsOfInterest: mask,
                callback: callback,
                userInfo: refcon
            )
        }

        guard let createdTap = tap else {
            transport.logStderr("CGEventTap for kill switch could not be created yet (waiting for Accessibility permission).")
            return
        }

        let source = CFMachPortCreateRunLoopSource(kCFAllocatorDefault, createdTap, 0)
        lock.lock()
        self.eventTap = createdTap
        self.runLoopSource = source
        lock.unlock()

        if let source = source {
            CFRunLoopAddSource(CFRunLoopGetMain(), source, .commonModes)
            CGEvent.tapEnable(tap: createdTap, enable: true)
            transport.logStderr("Global kill-switch CGEventTap active (Ctrl+Option+Cmd+Escape).")
        }
    }

    private func handleTapEvent(
        proxy: CGEventTapProxy,
        type: CGEventType,
        event: CGEvent
    ) -> Unmanaged<CGEvent>? {
        if type == .tapDisabledByTimeout || type == .tapDisabledByUserInput {
            lock.lock()
            let tap = eventTap
            lock.unlock()
            if let tap = tap {
                CGEvent.tapEnable(tap: tap, enable: true)
                let reason = (type == .tapDisabledByTimeout) ? "timeout" : "user input"
                DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                    self?.transport.logStderr("Kill-switch CGEventTap re-enabled after \(reason).")
                }
            }
            return Unmanaged.passUnretained(event)
        }

        if type == .keyDown {
            let keyCode = event.getIntegerValueField(.keyboardEventKeycode)
            let flags = event.flags
            let requiredFlags: CGEventFlags = [.maskControl, .maskAlternate, .maskCommand]
            // KeyCode 53 = Escape
            if keyCode == 53 && flags.contains(requiredFlags) {
                // Never acquire writeLock or write to stdout synchronously on the CGEventTap thread;
                // set killed immediately and dispatch notification/modifier release asynchronously.
                _ = engage(
                    reason: "Global kill switch triggered (Ctrl+Option+Cmd+Escape).",
                    notify: true,
                    asyncNotify: true
                )
                return nil
            }
        }

        return Unmanaged.passUnretained(event)
    }
}
