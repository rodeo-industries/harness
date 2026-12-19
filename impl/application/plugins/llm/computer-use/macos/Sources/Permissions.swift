import Foundation
import ApplicationServices
import CoreGraphics

final class PermissionsManager {
    private let lock = NSLock()
    private var monitorTimer: DispatchSourceTimer?
    private var lastAccessibility: Bool
    private var lastScreenRecording: Bool

    init() {
        self.lastAccessibility = AXIsProcessTrusted()
        self.lastScreenRecording = CGPreflightScreenCaptureAccess()
    }

    func accessibilityGranted() -> Bool {
        return AXIsProcessTrusted()
    }

    func screenRecordingGranted() -> Bool {
        return CGPreflightScreenCaptureAccess()
    }

    func status() -> [String: Any] {
        let ax = accessibilityGranted()
        let sr = screenRecordingGranted()
        let bundleId = Bundle.main.bundleIdentifier ?? "co.cordis.desktop.computer-use"
        var missing: [String] = []
        if !ax {
            missing.append("Accessibility (System Settings -> Privacy & Security -> Accessibility)")
        }
        if !sr {
            missing.append("Screen & System Audio Recording (System Settings -> Privacy & Security -> Screen & System Audio Recording)")
        }
        let guidance: String
        if missing.isEmpty {
            guidance = "All required macOS computer-use permissions are granted."
        } else {
            guidance = "Grant permissions for CordisComputerUse (\(bundleId)) in: " + missing.joined(separator: "; ") + ". Restart the helper after granting access."
        }
        return [
            "accessibility": ax,
            "screen_recording": sr,
            "all_granted": ax && sr,
            "bundle_id": bundleId,
            "guidance": guidance
        ]
    }

    func prompt(accessibility: Bool, screenRecording: Bool) -> [String: Any] {
        var promptedAccessibility = false
        var promptedScreenRecording = false

        if accessibility && !accessibilityGranted() {
            let key = kAXTrustedCheckOptionPrompt.takeUnretainedValue() as String
            let options = [key: true] as CFDictionary
            _ = AXIsProcessTrustedWithOptions(options)
            promptedAccessibility = true
        }

        if screenRecording && !screenRecordingGranted() {
            _ = CGRequestScreenCaptureAccess()
            promptedScreenRecording = true
        }

        var result = status()
        result["prompted"] = promptedAccessibility || promptedScreenRecording
        result["prompted_accessibility"] = promptedAccessibility
        result["prompted_screen_recording"] = promptedScreenRecording
        result["restart_recommended"] = !(result["all_granted"] as? Bool ?? false)
        return result
    }

    func startMonitoring(onChange: @escaping (_ accessibility: Bool, _ screenRecording: Bool) -> Void) {
        lock.lock()
        defer { lock.unlock() }
        if monitorTimer != nil { return }

        let timer = DispatchSource.makeTimerSource(queue: DispatchQueue.global(qos: .utility))
        timer.schedule(deadline: .now() + 2.0, repeating: 2.0)
        timer.setEventHandler { [weak self] in
            guard let self = self else { return }
            let ax = self.accessibilityGranted()
            let sr = self.screenRecordingGranted()
            var changed = false
            self.lock.lock()
            if ax != self.lastAccessibility || sr != self.lastScreenRecording {
                self.lastAccessibility = ax
                self.lastScreenRecording = sr
                changed = true
            }
            self.lock.unlock()
            if changed {
                onChange(ax, sr)
            }
        }
        monitorTimer = timer
        timer.resume()
    }

    func stopMonitoring() {
        lock.lock()
        let timer = monitorTimer
        monitorTimer = nil
        lock.unlock()
        timer?.cancel()
    }
}
