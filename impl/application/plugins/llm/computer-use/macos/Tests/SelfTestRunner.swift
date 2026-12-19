import Foundation
import CoreGraphics

// Standalone deterministic self-test suite for the macOS computer-use helper.
// Compiled ONLY via `build.sh --test` (-DCORDIS_TEST); NEVER linked into production CordisComputerUse.app.

@main
struct SelfTestMain {
    static func main() {
        var passed = 0
        var failed = 0

        func assertTrue(_ cond: Bool, _ name: String) {
            if cond { passed += 1 }
            else { failed += 1; fputs("FAIL: \(name)\n", stderr) }
        }

        // 1. Coordinate scaling math (1:1 pixel -> logical points)
        let bounds = CGRect(x: 120, y: 48, width: 1440, height: 900)
        let ptOrigin = CoordinateMapper.imagePixelToLogicalPoint(x: 0, y: 0, imageWidth: 1280, imageHeight: 800, logicalBounds: bounds)
        assertTrue(abs(ptOrigin.x - (120.0 + 0.5 * 1440.0 / 1280.0)) < 0.001, "coord origin x")
        assertTrue(abs(ptOrigin.y - (48.0 + 0.5 * 900.0 / 800.0)) < 0.001, "coord origin y")

        let negBounds = CGRect(x: -1920, y: 0, width: 1920, height: 1080)
        let ptNeg = CoordinateMapper.imagePixelToLogicalPoint(x: 0, y: 0, imageWidth: 960, imageHeight: 540, logicalBounds: negBounds)
        assertTrue(abs(ptNeg.x - (-1919.0)) < 0.001, "negative display origin x")
        assertTrue(abs(ptNeg.y - 1.0) < 0.001, "negative display origin y")

        // 2. Proportional downscaling without upscaling
        let scaled1 = CoordinateMapper.scaledDimensions(width: 2880, height: 1800, maxEdge: 1280)
        assertTrue(scaled1.width == 1280 && scaled1.height == 800, "downscale 2880x1800 -> 1280x800")
        let scaled2 = CoordinateMapper.scaledDimensions(width: 800, height: 600, maxEdge: 1280)
        assertTrue(scaled2.width == 800 && scaled2.height == 600, "no upscale 800x600")

        // 3. Zoom crop mapping from full-res cached frame
        let zoomMap = CoordinateMapper.zoomCropMapping(
            x1: 320, y1: 200, x2: 640, y2: 400,
            parentOutputWidth: 1280, parentOutputHeight: 800,
            fullWidth: 2880, fullHeight: 1800,
            parentLogicalBounds: bounds
        )
        assertTrue(zoomMap != nil, "zoom crop mapping valid")
        if let zm = zoomMap {
            assertTrue(zm.cropPixelRect == CGRect(x: 720, y: 450, width: 720, height: 450), "zoom crop full-res pixel rect")
            assertTrue(abs(zm.cropLogicalBounds.origin.x - 480.0) < 0.01, "zoom logical x")
            assertTrue(abs(zm.cropLogicalBounds.origin.y - 273.0) < 0.01, "zoom logical y")
            assertTrue(abs(zm.cropLogicalBounds.size.width - 360.0) < 0.01, "zoom logical w")
            assertTrue(abs(zm.cropLogicalBounds.size.height - 225.0) < 0.01, "zoom logical h")
        }

        // 4. 4-frame LRU cache eviction, boot-tagged IDs, redaction & bounded encoding
        let cache = FrameCache(capacity: 4, bootTag: "a1b2")
        let nextLaunchCache = FrameCache(capacity: 4, bootTag: "c3d4")
        if let ctx = CGContext(data: nil, width: 16, height: 16, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue),
           let img = ctx.makeImage() {
            let f1 = cache.store(image: img, outputWidth: 16, outputHeight: 16, logicalBounds: bounds, scaleFactor: 1, targetKind: "window", windowId: 1, pid: 1, appName: "A", appId: "a", displayId: 1)
            let f2 = cache.store(image: img, outputWidth: 16, outputHeight: 16, logicalBounds: bounds, scaleFactor: 1, targetKind: "window", windowId: 2, pid: 1, appName: "A", appId: "a", displayId: 1)
            _ = cache.store(image: img, outputWidth: 16, outputHeight: 16, logicalBounds: bounds, scaleFactor: 1, targetKind: "window", windowId: 3, pid: 1, appName: "A", appId: "a", displayId: 1)
            _ = cache.store(image: img, outputWidth: 16, outputHeight: 16, logicalBounds: bounds, scaleFactor: 1, targetKind: "window", windowId: 4, pid: 1, appName: "A", appId: "a", displayId: 1)
            assertTrue(f1.frameId == "fa1b2_1", "boot-tagged frame_id fa1b2_1")
            let restartedF1 = nextLaunchCache.store(image: img, outputWidth: 16, outputHeight: 16, logicalBounds: bounds, scaleFactor: 1, targetKind: "window", windowId: 1, pid: 1, appName: "A", appId: "a", displayId: 1)
            assertTrue(restartedF1.frameId == "fc3d4_1" && nextLaunchCache.get(f1.frameId) == nil, "distinct frame_id across restarts")

            _ = cache.get(f1.frameId)
            let f5 = cache.store(image: img, outputWidth: 16, outputHeight: 16, logicalBounds: bounds, scaleFactor: 1, targetKind: "window", windowId: 5, pid: 1, appName: "A", appId: "a", displayId: 1)
            assertTrue(cache.count == 4 && cache.get(f1.frameId) != nil && cache.get(f2.frameId) == nil && cache.get(f5.frameId) != nil, "LRU eviction")

            let redacted = CaptureEngine.redactRectangles(in: img, displayBounds: CGRect(x: 0, y: 0, width: 16, height: 16), redactionLogicalRects: [CGRect(x: 2, y: 2, width: 8, height: 8)])
            assertTrue(redacted != nil && redacted!.width == 16 && redacted!.height == 16, "redaction preserves dimensions")
            let failedRedact = CaptureEngine.redactRectangles(in: img, displayBounds: .zero, redactionLogicalRects: [CGRect(x: 2, y: 2, width: 8, height: 8)])
            assertTrue(failedRedact == nil, "redaction fails closed on invalid display bounds")
            if let encoded = try? CaptureEngine.encodeBoundedImage(img) {
                assertTrue(encoded.mimeType == "image/png" && encoded.byteLength > 0, "bounded PNG encoding")
            } else {
                assertTrue(false, "bounded PNG encoding")
            }
        } else {
            assertTrue(false, "synthetic CGImage creation")
        }

        // 5. Structured OS-fatal macOS shortcut guard & modifier flag mapping
        for (mods, key, isSelf, expectBlock) in [
            (["ctrl", "meta"], "q", false, true),
            (["meta", "shift"], "q", false, true),
            (["alt", "meta"], "escape", false, true),
            (["meta"], "q", true, true),
            (["meta"], "q", false, false),
            (["meta"], "x", false, false),
            (["meta"], "r", false, false),
            (["meta"], "l", false, false),
            (["meta", "shift"], "s", false, false)
        ] as [(Set<String>, String, Bool, Bool)] {
            var blocked = false
            do {
                try KeyMapper.checkOsFatalShortcut(modifiers: mods, key: key, isSelfTarget: isSelf)
            } catch let err as RPCError {
                blocked = (err.code == .policyDenied)
            } catch {}
            assertTrue(blocked == expectBlock, "shortcut \(mods)+\(key) self=\(isSelf) expectBlock=\(expectBlock)")
        }

        // 6. Flat DriverPolicy (configured by Clojure, self_ids strictly separate from denied_ids)
        let policy = DriverPolicy(parentPid: 4242)
        _ = policy.configure(
            deniedIds: ["com.agilebits.onepassword*", "com.apple.terminal"],
            deniedNames: ["1password", "keychain access"],
            allowlist: [],
            selfIds: ["co.cordis.desktop"],
            selfPids: [5555],
            maxImageEdge: 1024
        )
        assertTrue(!policy.evaluate(appId: "com.agilebits.onepassword7", appName: "1Password", pid: 100, mutating: false).allowed, "1Password wildcard denied")
        assertTrue(!policy.evaluate(appId: "com.apple.Terminal", appName: "Terminal", pid: 102, mutating: false).allowed, "Terminal denied")
        assertTrue(!policy.evaluate(appId: "com.example.App", appName: "App", pid: 4242, mutating: true).allowed, "parent self-PID blocked mutating")
        assertTrue(policy.evaluate(appId: "com.example.App", appName: "App", pid: 4242, mutating: false).allowed, "parent self-PID allowed read")
        assertTrue(!policy.evaluate(appId: "co.cordis.desktop", appName: "Cordis", pid: 999, mutating: true).allowed, "Cordis self blocked mutating")
        assertTrue(policy.evaluate(appId: "co.cordis.desktop", appName: "Cordis", pid: 999, mutating: false).allowed, "Cordis self allowed read")
        assertTrue(policy.evaluate(appId: "com.apple.Notes", appName: "Notes", pid: 200, mutating: true).allowed, "Notes allowed")
        assertTrue(policy.isSelfTarget(appId: nil, pid: 5555), "configured self_pids tracked")

        _ = policy.configure(deniedIds: nil, deniedNames: nil, allowlist: ["com.apple.notes"], selfIds: nil, selfPids: nil, maxImageEdge: nil)
        assertTrue(policy.evaluate(appId: "com.apple.Notes", appName: "Notes", pid: 200, mutating: true).allowed, "allowlist permits Notes")
        assertTrue(!policy.evaluate(appId: "com.apple.Safari", appName: "Safari", pid: 201, mutating: false).allowed, "allowlist blocks Safari")

        // 7. AX ref parsing, window layer filtering, bound-window hit-test & elevated-layer keyboard guard
        assertTrue(AccessibilityEngine.parseRef("@s3a9f_12:e4")?.snapshotId == "s3a9f_12", "parse boot-tagged ref")
        assertTrue(AccessibilityEngine.parseRef("badref") == nil, "reject bad ref")
        assertTrue(AccessibilityEngine.normalizeAXToken("AXButton") == "button", "normalize AXButton")
        assertTrue(WindowManager.isLayerIncluded(0, includeElevatedLayers: false) && !WindowManager.isLayerIncluded(3, includeElevatedLayers: false), "standard layer filter")
        assertTrue(WindowManager.isLayerIncluded(1000, includeElevatedLayers: true) && !WindowManager.isLayerIncluded(1001, includeElevatedLayers: true), "elevated layer filter")

        let hitPolicy = DriverPolicy(parentPid: nil)
        _ = hitPolicy.configure(deniedIds: ["com.1password.1password", "com.apple.securityagent"], deniedNames: [], allowlist: [], selfIds: nil, selfPids: nil, maxImageEdge: nil)
        let notesWin = WindowInfo(windowId: 101, pid: 1001, appName: "Notes", appId: "com.apple.Notes", title: "Note", bounds: CGRect(x: 100, y: 100, width: 400, height: 300), displayId: 1, focused: true, minimized: false, layer: 0, policyAllowed: true, policyReason: nil)
        let safariWin = WindowInfo(windowId: 202, pid: 1002, appName: "Safari", appId: "com.apple.Safari", title: "Web", bounds: CGRect(x: 100, y: 100, width: 400, height: 300), displayId: 1, focused: true, minimized: false, layer: 0, policyAllowed: true, policyReason: nil)
        let deniedWin = WindowInfo(windowId: 303, pid: 1003, appName: "1Password", appId: "com.1password.1password", title: "Vault", bounds: CGRect(x: 100, y: 100, width: 400, height: 300), displayId: 1, focused: true, minimized: false, layer: 3, policyAllowed: false, policyReason: "Denied")

        do {
            try InputEngine.verifyPointPolicyAgainstWindows(point: CGPoint(x: 200, y: 200), windows: [safariWin, notesWin], policy: hitPolicy, expectedWindowId: 101)
            assertTrue(false, "occluded bound window should throw STALE_REF")
        } catch let err as RPCError {
            assertTrue(err.code == .staleRef, "occluded bound window throws STALE_REF")
        } catch { assertTrue(false, "unexpected error") }

        do {
            try InputEngine.verifyPointPolicyAgainstWindows(point: CGPoint(x: 200, y: 200), windows: [deniedWin, notesWin], policy: hitPolicy, expectedWindowId: 101)
            assertTrue(false, "denied window should throw POLICY_DENIED")
        } catch let err as RPCError {
            assertTrue(err.code == .policyDenied, "denied window throws POLICY_DENIED")
        } catch { assertTrue(false, "unexpected error") }

        let statusLayer = Int(CGWindowLevelForKey(.statusWindow))
        let secWin = WindowInfo(windowId: 401, pid: 2001, appName: "SecurityAgent", appId: "com.apple.SecurityAgent", title: "Auth", bounds: CGRect(x: 400, y: 300, width: 420, height: 220), displayId: 1, focused: false, minimized: false, layer: 8, policyAllowed: false, policyReason: "Denied")
        let statusIcon = WindowInfo(windowId: 403, pid: 2002, appName: "1Password", appId: "com.1password.1password", title: "", bounds: CGRect(x: 1100, y: 0, width: 28, height: 24), displayId: 1, focused: false, minimized: false, layer: statusLayer, policyAllowed: false, policyReason: "Denied")
        do {
            try InputEngine.verifyElevatedLayerKeyboardPolicy(windows: [secWin, notesWin], policy: hitPolicy)
            assertTrue(false, "SecurityAgent should block keyboard")
        } catch let err as RPCError {
            assertTrue(err.code == .policyDenied, "SecurityAgent blocks keyboard")
        } catch { assertTrue(false, "unexpected error") }
        do {
            try InputEngine.verifyElevatedLayerKeyboardPolicy(windows: [statusIcon, notesWin], policy: hitPolicy)
            assertTrue(true, "tiny status bar icon ignored")
        } catch { assertTrue(false, "tiny status bar icon should be ignored: \(error)") }

        // 8. driver.configure clears frame cache on filter change
        if let ctx = CGContext(data: nil, width: 32, height: 32, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue),
           let img = ctx.makeImage() {
            let helper = ComputerUseHelper()
            let f = helper.capture.frameCache.store(image: img, outputWidth: 32, outputHeight: 32, logicalBounds: CGRect(x: 0, y: 0, width: 32, height: 32), scaleFactor: 1, targetKind: "display", windowId: nil, pid: nil, appName: nil, appId: nil, displayId: 1)
            _ = try? helper.dispatch(method: "driver.configure", params: ["max_image_edge": 1024])
            assertTrue(helper.capture.frameCache.count == 1 && helper.capture.frameCache.get(f.frameId) != nil, "non-filter configure preserves frame cache")
            _ = try? helper.dispatch(method: "driver.configure", params: ["denied_ids": ["com.apple.safari"]])
            assertTrue(helper.capture.frameCache.count == 0, "filter configure clears frame cache")
        }

        // 9. RPC request parsing & error code mapping
        if let req = try? StdioTransport.parseRequest(from: #"{"jsonrpc":"2.0","id":7,"method":"driver.hello","params":{}}"#) {
            assertTrue(req.method == "driver.hello" && (req.id as? Int) == 7, "parse JSON-RPC request")
        } else { assertTrue(false, "parse JSON-RPC request") }
        assertTrue(RPCErrorCode.permissionDenied.rawValue == -32001 && RPCErrorCode.staleRef.rawValue == -32002 && RPCErrorCode.killed.rawValue == -32007, "error codes")

        // 10. Audit regression: subset destructive shortcut guard (extra modifiers must not bypass)
        for (mods, key, isSelf, expectBlock) in [
            (["alt", "meta", "shift"], "q", false, true),
            (["alt", "meta", "shift"], "escape", false, true),
            (["ctrl", "meta", "shift"], "q", false, true),
            (["alt", "ctrl", "meta"], "q", false, true),
            (["ctrl", "alt", "shift"], "delete", false, true),
            (["ctrl", "alt", "shift"], "escape", false, true),
            (["alt", "meta", "shift"], "eject", false, true),
            (["ctrl", "meta", "alt"], "power", false, true),
            (["alt", "meta"], "q", true, true),
            (["alt", "shift"], "f4", true, true),
            (["ctrl", "alt"], "f4", true, true),
            (["meta", "shift"], "r", false, false),
            (["meta", "shift"], "l", false, false),
            (["meta", "shift"], "x", false, false),
            (["alt"], "f4", false, false)
        ] as [(Set<String>, String, Bool, Bool)] {
            var blocked = false
            do {
                try KeyMapper.checkOsFatalShortcut(modifiers: mods, key: key, isSelfTarget: isSelf)
            } catch let err as RPCError {
                blocked = (err.code == .policyDenied)
            } catch {}
            assertTrue(blocked == expectBlock, "subset shortcut \(mods)+\(key) self=\(isSelf) expectBlock=\(expectBlock)")
        }

        // 11. Audit regression: macOS launchApp hardening (paths, scripts, traversal, symlinks, missing bundle ID)
        do {
            let fm = FileManager.default
            let tmpRoot = URL(fileURLWithPath: NSTemporaryDirectory())
                .appendingPathComponent("cordis-cu-launch-test-\(UUID().uuidString)", isDirectory: true)
            let trustedDir = tmpRoot.appendingPathComponent("TrustedApps", isDirectory: true)
            let outsideDir = tmpRoot.appendingPathComponent("OutsideApps", isDirectory: true)
            try fm.createDirectory(at: trustedDir, withIntermediateDirectories: true)
            try fm.createDirectory(at: outsideDir, withIntermediateDirectories: true)
            defer { try? fm.removeItem(at: tmpRoot) }

            func makeAppBundle(
                at url: URL,
                bundleId: String?,
                displayName: String? = nil,
                bundleName: String? = nil,
                executableName: String? = nil
            ) throws {
                let contents = url.appendingPathComponent("Contents", isDirectory: true)
                try fm.createDirectory(at: contents, withIntermediateDirectories: true)
                var plist: [String: Any] = ["CFBundlePackageType": "APPL"]
                if let bid = bundleId { plist["CFBundleIdentifier"] = bid }
                if let dn = displayName { plist["CFBundleDisplayName"] = dn }
                if let bn = bundleName { plist["CFBundleName"] = bn }
                if let ex = executableName { plist["CFBundleExecutable"] = ex }
                let data = try PropertyListSerialization.data(fromPropertyList: plist, format: .xml, options: 0)
                try data.write(to: contents.appendingPathComponent("Info.plist"))
            }

            let notesApp = trustedDir.appendingPathComponent("Notes.app", isDirectory: true)
            try makeAppBundle(at: notesApp, bundleId: "com.apple.Notes", displayName: "Notes")

            let vscodeApp = trustedDir.appendingPathComponent("Visual Studio Code.app", isDirectory: true)
            try makeAppBundle(
                at: vscodeApp,
                bundleId: "com.microsoft.VSCode",
                displayName: "Visual Studio Code",
                bundleName: "Code",
                executableName: "Electron"
            )

            let disguisedExecApp = trustedDir.appendingPathComponent("SneakyExec.app", isDirectory: true)
            try makeAppBundle(
                at: disguisedExecApp,
                bundleId: "com.example.sneaky",
                displayName: "SneakyExec",
                bundleName: "SneakyExec",
                executableName: "Terminal"
            )

            let disguisedTermApp = trustedDir.appendingPathComponent("Harmless.app", isDirectory: true)
            try makeAppBundle(at: disguisedTermApp, bundleId: "com.apple.Terminal", displayName: "Harmless")

            let disguisedNameApp = trustedDir.appendingPathComponent("VaultTool.app", isDirectory: true)
            try makeAppBundle(at: disguisedNameApp, bundleId: "com.example.vaulttool", displayName: "1Password")

            let noBundleIdApp = trustedDir.appendingPathComponent("NoBundleId.app", isDirectory: true)
            try makeAppBundle(at: noBundleIdApp, bundleId: nil, displayName: "NoBundleId")

            let regularFileApp = trustedDir.appendingPathComponent("RegularFile.app")
            try Data("#!/bin/sh\necho hi\n".utf8).write(to: regularFileApp)

            let outsideApp = outsideDir.appendingPathComponent("Outside.app", isDirectory: true)
            try makeAppBundle(at: outsideApp, bundleId: "com.example.outside", displayName: "Outside")

            let escapeSymlink = trustedDir.appendingPathComponent("EscapeLink.app")
            try fm.createSymbolicLink(at: escapeSymlink, withDestinationURL: outsideApp)

            let shSymlink = trustedDir.appendingPathComponent("ShellLink.app")
            try fm.createSymbolicLink(at: shSymlink, withDestinationURL: URL(fileURLWithPath: "/bin/sh"))

            let launchPolicy = DriverPolicy(parentPid: nil)
            _ = launchPolicy.configure(
                deniedIds: ["com.apple.terminal", "com.agilebits.onepassword*"],
                deniedNames: ["1password", "terminal"],
                allowlist: [],
                selfIds: nil,
                selfPids: nil,
                maxImageEdge: nil
            )

            func assertLaunchDenied(_ input: String, _ label: String, resolver: (String) -> URL? = { _ in nil }) {
                do {
                    _ = try WindowManager.resolveAndValidateLaunchApp(
                        app: input,
                        policy: launchPolicy,
                        trustedDirectories: [trustedDir.path],
                        bundleIdResolver: resolver
                    )
                    assertTrue(false, "launchApp should reject \(label)")
                } catch let err as RPCError {
                    assertTrue(err.code == .policyDenied, "launchApp rejects \(label) with POLICY_DENIED (got \(err.code))")
                } catch {
                    assertTrue(false, "launchApp unexpected error for \(label): \(error)")
                }
            }

            assertLaunchDenied("/bin/sh", "absolute path /bin/sh")
            assertLaunchDenied("/System/Applications/Utilities/Terminal.app", "absolute .app path")
            assertLaunchDenied("evil.command", ".command script")
            assertLaunchDenied("run.sh", ".sh script")
            assertLaunchDenied("../OutsideApps/Outside.app", "path traversal ..")
            assertLaunchDenied("sub/Notes.app", "relative path separator")
            assertLaunchDenied(".hidden.app", "leading dot")
            assertLaunchDenied("EscapeLink", "symlink escaping trusted directory")
            assertLaunchDenied("ShellLink", "symlink to /bin/sh")
            assertLaunchDenied("RegularFile", "non-directory .app file")
            assertLaunchDenied("NoBundleId", "bundle missing CFBundleIdentifier")
            assertLaunchDenied("Harmless", "disguised bundle with denied CFBundleIdentifier")
            assertLaunchDenied("VaultTool", "disguised bundle with denied CFBundleDisplayName")
            assertLaunchDenied("SneakyExec", "disguised bundle with denied CFBundleExecutable")
            assertLaunchDenied("com.example.outside", "bundle ID resolving outside trusted dir", resolver: { _ in outsideApp })

            // Name-based allowlist succeeds when CFBundleDisplayName matches even if CFBundleName differs
            let nameAllowPolicy = DriverPolicy(parentPid: nil)
            _ = nameAllowPolicy.configure(
                deniedIds: ["com.apple.terminal"],
                deniedNames: ["terminal"],
                allowlist: ["Visual Studio Code"],
                selfIds: nil,
                selfPids: nil,
                maxImageEdge: nil
            )
            if let resolvedVSCode = try? WindowManager.resolveAndValidateLaunchApp(
                app: "Visual Studio Code",
                policy: nameAllowPolicy,
                trustedDirectories: [trustedDir.path],
                bundleIdResolver: { _ in nil }
            ) {
                assertTrue(
                    resolvedVSCode.bundleId == "com.microsoft.VSCode" && resolvedVSCode.appName == "Visual Studio Code",
                    "name-based allowlist allows bundle where CFBundleDisplayName != CFBundleName"
                )
            } else {
                assertTrue(false, "name-based allowlist allows bundle where CFBundleDisplayName != CFBundleName")
            }

            // Valid trusted .app passes both by name and by bundle ID
            if let resolved = try? WindowManager.resolveAndValidateLaunchApp(
                app: "Notes",
                policy: launchPolicy,
                trustedDirectories: [trustedDir.path],
                bundleIdResolver: { _ in nil }
            ) {
                assertTrue(resolved.bundleId == "com.apple.Notes" && resolved.appName == "Notes", "valid trusted Notes.app allowed")
            } else {
                assertTrue(false, "valid trusted Notes.app allowed")
            }

            if let resolvedById = try? WindowManager.resolveAndValidateLaunchApp(
                app: "com.apple.Notes",
                policy: launchPolicy,
                trustedDirectories: [trustedDir.path],
                bundleIdResolver: { $0 == "com.apple.Notes" ? notesApp : nil }
            ) {
                assertTrue(resolvedById.bundleId == "com.apple.Notes", "valid trusted bundle ID allowed")
            } else {
                assertTrue(false, "valid trusted bundle ID allowed")
            }
        } catch {
            assertTrue(false, "launchApp temp fixture setup failed: \(error)")
        }

        // 12. Audit regression: system overlay / high-layer hit-test, compositor shield filtering, keyboard overlay checks, allowlist empty-desktop fail-closed, & redaction
        assertTrue(WindowManager.isLayerIncluded(1500, includeElevatedLayers: true, includeHighLayers: true), "high interactive layer (1500) included for security snapshot")
        assertTrue(!WindowManager.isLayerIncluded(2000, includeElevatedLayers: true, includeHighLayers: true), "shielding layer (2000) excluded from security snapshot")
        assertTrue(!WindowManager.isLayerIncluded(2147483646, includeElevatedLayers: true, includeHighLayers: true), "Window Server Display Shield layer (2147483646) excluded from security snapshot")

        let allowPolicy = DriverPolicy(parentPid: nil)
        _ = allowPolicy.configure(deniedIds: [], deniedNames: [], allowlist: ["com.apple.notes"], selfIds: nil, selfPids: nil, maxImageEdge: nil)
        assertTrue(allowPolicy.hasAllowlist, "allowlist tracked via hasAllowlist")
        assertTrue(!hitPolicy.hasAllowlist, "empty allowlist hasAllowlist == false")

        let shieldWin = WindowInfo(windowId: 599, pid: 100, appName: "Window Server", appId: "", title: "Display 1 Shield", bounds: CGRect(x: 0, y: 0, width: 1728, height: 1117), displayId: 1, focused: false, minimized: false, layer: 2147483646, policyAllowed: false, policyReason: "Not in allowlist")
        let loginBackdrop1 = WindowInfo(windowId: 598, pid: 101, appName: "loginwindow", appId: "com.apple.loginwindow", title: "", bounds: CGRect(x: 0, y: 0, width: 1728, height: 1117), displayId: 1, focused: false, minimized: false, layer: 2004, policyAllowed: false, policyReason: "Not in allowlist")
        let loginBackdrop2 = WindowInfo(windowId: 597, pid: 101, appName: "loginwindow", appId: "com.apple.loginwindow", title: "", bounds: CGRect(x: -15000, y: -15000, width: 30000, height: 30000), displayId: 1, focused: false, minimized: false, layer: 2001, policyAllowed: false, policyReason: "Not in allowlist")
        let dockWin = WindowInfo(windowId: 596, pid: 102, appName: "Dock", appId: "com.apple.dock", title: "", bounds: CGRect(x: 0, y: 830, width: 1440, height: 70), displayId: 1, focused: false, minimized: false, layer: 20, policyAllowed: false, policyReason: "Not in allowlist")
        let statusIconWin = WindowInfo(windowId: 595, pid: 103, appName: "Control Center", appId: "com.apple.controlcenter", title: "", bounds: CGRect(x: 1300, y: 0, width: 32, height: 24), displayId: 1, focused: false, minimized: false, layer: 25, policyAllowed: false, policyReason: "Not in allowlist")
        let spotlightWin = WindowInfo(windowId: 501, pid: 3001, appName: "Spotlight", appId: "com.apple.Spotlight", title: "", bounds: CGRect(x: 150, y: 150, width: 500, height: 80), displayId: 1, focused: false, minimized: false, layer: 25, policyAllowed: false, policyReason: "Not in allowlist")
        let notifWin = WindowInfo(windowId: 502, pid: 3002, appName: "Notification Center", appId: "com.apple.notificationcenterui", title: "Banner", bounds: CGRect(x: 900, y: 40, width: 340, height: 90), displayId: 1, focused: false, minimized: false, layer: 1200, policyAllowed: false, policyReason: "Not in allowlist")
        let highLayerWin = WindowInfo(windowId: 503, pid: 3003, appName: "Control Center", appId: "com.apple.controlcenter", title: "", bounds: CGRect(x: 1000, y: 30, width: 300, height: 400), displayId: 1, focused: false, minimized: false, layer: 1500, policyAllowed: false, policyReason: "Not in allowlist")
        let secAgentWin = WindowInfo(windowId: 504, pid: 3004, appName: "SecurityAgent", appId: "com.apple.SecurityAgent", title: "Authentication", bounds: CGRect(x: 400, y: 300, width: 420, height: 240), displayId: 1, focused: false, minimized: false, layer: 1500, policyAllowed: false, policyReason: "Not in allowlist")

        // Window Server shield & loginwindow backdrops must NOT cause POLICY_DENIED or STALE_REF on allowlisted window
        do {
            try InputEngine.verifyPointPolicyAgainstWindows(
                point: CGPoint(x: 150, y: 150),
                windows: [shieldWin, loginBackdrop1, loginBackdrop2, notesWin],
                policy: allowPolicy,
                expectedWindowId: notesWin.windowId
            )
            assertTrue(true, "Window Server shield & loginwindow backdrops do not cause POLICY_DENIED or STALE_REF")
        } catch {
            assertTrue(false, "Window Server shield & loginwindow backdrops should not block allowlisted click: \(error)")
        }

        // Live macOS listWindows(includeSystemOverlays: true) must exclude Window Server & >=2000 shield/backdrop windows
        let liveSecSnapshot = WindowManager().listWindows(includeMinimized: false, policy: allowPolicy, includeElevatedLayers: true, includeSystemOverlays: true)
        assertTrue(!liveSecSnapshot.windows.contains(where: { $0.appName == "Window Server" || $0.layer >= WindowManager.shieldingWindowLayerFloor }),
                   "live macOS security snapshot excludes Window Server and layer >= 2000 shields/backdrops")

        // Elevated-layer keyboard policy: Spotlight & SecurityAgent block keyboard input, while visible Dock / status icon / backdrops do NOT
        do {
            try InputEngine.verifyElevatedLayerKeyboardPolicy(windows: [spotlightWin, notesWin], policy: allowPolicy)
            assertTrue(false, "visible Spotlight overlay must block keyboard input under allowlist")
        } catch let err as RPCError {
            assertTrue(err.code == .policyDenied, "visible Spotlight overlay throws POLICY_DENIED on keyboard input")
        } catch { assertTrue(false, "unexpected error") }

        do {
            try InputEngine.verifyElevatedLayerKeyboardPolicy(windows: [secAgentWin, notesWin], policy: allowPolicy)
            assertTrue(false, "visible SecurityAgent auth dialog (layer 1500) must block keyboard input under allowlist")
        } catch let err as RPCError {
            assertTrue(err.code == .policyDenied, "visible SecurityAgent auth dialog throws POLICY_DENIED on keyboard input")
        } catch { assertTrue(false, "unexpected error") }

        do {
            try InputEngine.verifyElevatedLayerKeyboardPolicy(
                windows: [shieldWin, loginBackdrop1, loginBackdrop2, dockWin, statusIconWin, notesWin],
                policy: allowPolicy
            )
            assertTrue(true, "visible Dock, status-bar icon, and compositor backdrops do not block keyboard input")
        } catch {
            assertTrue(false, "visible Dock/status icon/backdrops should not block keyboard input: \(error)")
        }

        // Clicking Spotlight overlay under allowlist must throw POLICY_DENIED
        do {
            try InputEngine.verifyPointPolicyAgainstWindows(point: CGPoint(x: 200, y: 180), windows: [spotlightWin, notesWin], policy: allowPolicy, expectedWindowId: nil)
            assertTrue(false, "click onto Spotlight overlay must throw POLICY_DENIED")
        } catch let err as RPCError {
            assertTrue(err.code == .policyDenied, "click onto Spotlight overlay throws POLICY_DENIED")
        } catch { assertTrue(false, "unexpected error") }

        // Clicking high-layer Notification Center overlay under allowlist must throw POLICY_DENIED
        do {
            try InputEngine.verifyPointPolicyAgainstWindows(point: CGPoint(x: 950, y: 60), windows: [notifWin, notesWin], policy: allowPolicy, expectedWindowId: nil)
            assertTrue(false, "click onto high-layer Notification Center must throw POLICY_DENIED")
        } catch let err as RPCError {
            assertTrue(err.code == .policyDenied, "click onto high-layer Notification Center throws POLICY_DENIED")
        } catch { assertTrue(false, "unexpected error") }

        // Clicking empty desktop (topWindow == nil) under allowlist must FAIL CLOSED with POLICY_DENIED
        do {
            try InputEngine.verifyPointPolicyAgainstWindows(point: CGPoint(x: 5, y: 5), windows: [notesWin], policy: allowPolicy, expectedWindowId: nil)
            assertTrue(false, "empty desktop click under allowlist must fail closed")
        } catch let err as RPCError {
            assertTrue(err.code == .policyDenied, "empty desktop click under allowlist throws POLICY_DENIED")
        } catch { assertTrue(false, "unexpected error") }

        // Clicking empty desktop (topWindow == nil) WITHOUT allowlist remains allowed
        do {
            try InputEngine.verifyPointPolicyAgainstWindows(point: CGPoint(x: 5, y: 5), windows: [notesWin], policy: hitPolicy, expectedWindowId: nil)
            assertTrue(true, "empty desktop click without allowlist allowed")
        } catch { assertTrue(false, "empty desktop click without allowlist should be allowed: \(error)") }

        // Display capture redaction includes system overlays (Spotlight, Notification Center, Control Center) and excludes Notes & compositor shields/backdrops
        let displayRect = CGRect(x: 0, y: 0, width: 1440, height: 900)
        let redactRects = CaptureEngine.redactionRects(for: [shieldWin, loginBackdrop1, loginBackdrop2, highLayerWin, notifWin, spotlightWin, notesWin], displayBounds: displayRect, policy: allowPolicy)
        assertTrue(redactRects.count == 3, "redactionRects includes 3 disallowed system overlays and excludes Notes & Window Server/loginwindow shields")

        // 13. Audit regression: BoundedLineFramer oversize rejection & clean recovery
        var framer = BoundedLineFramer(maxLineBytes: 64)
        let exact64 = String(repeating: "a", count: 64)
        let fExact = framer.feed(Data((exact64 + "\r\n").utf8))
        assertTrue(fExact == [.line(Data(exact64.utf8))], "exact 64-byte CRLF line accepted")

        // Oversized line split across multiple chunks, immediately followed by a valid JSON-RPC request
        let bigChunk1 = Data(repeating: 0x41, count: 50)
        let bigChunk2 = Data(repeating: 0x42, count: 50)
        let validJson = #"{"jsonrpc":"2.0","id":9,"method":"kill.reset","params":{}}"#
        let bigTailAndNext = Data((String(repeating: "C", count: 30) + "\n" + validJson + "\n").utf8)
        let r1 = framer.feed(bigChunk1)
        let r2 = framer.feed(bigChunk2)
        let r3 = framer.feed(bigTailAndNext)
        assertTrue(r1.isEmpty && r2.isEmpty, "oversized line discards chunks without emitting prematurely")
        assertTrue(r3.count == 2 && r3[0] == .oversized && r3[1] == .line(Data(validJson.utf8)), "oversized line emits single .oversized and recovers cleanly for next JSON-RPC frame")
        if case .line(let recoveredData) = r3[1],
           let recoveredStr = String(data: recoveredData, encoding: .utf8),
           let parsedReq = try? StdioTransport.parseRequest(from: recoveredStr) {
            assertTrue(parsedReq.method == "kill.reset" && (parsedReq.id as? Int) == 9, "recovered frame parses as valid JSON-RPC")
        } else {
            assertTrue(false, "recovered frame parses as valid JSON-RPC")
        }

        // Unterminated oversized line at EOF emits .oversized on finish()
        var eofFramer = BoundedLineFramer(maxLineBytes: 16)
        _ = eofFramer.feed(Data(repeating: 0x58, count: 40))
        assertTrue(eofFramer.finish() == .oversized, "unterminated oversized line reports .oversized on finish")

        // 14. Audit regression: KillSwitchManager async notification off caller thread
        do {
            let ks = KillSwitchManager(transport: StdioTransport())
            let sema = DispatchSemaphore(value: 0)
            let callerThread = Thread.current
            var notifiedOnDifferentThread = false
            var receivedHotkey = ""
            // Install callback directly via engage test hook
            ks.startEventTap { hotkey in
                receivedHotkey = hotkey
                notifiedOnDifferentThread = (Thread.current !== callerThread)
                sema.signal()
            }
            _ = ks.engage(reason: "Test async kill", notify: true, asyncNotify: true)
            assertTrue(ks.isKilled, "kill switch sets isKilled synchronously before async notify")
            let waited = sema.wait(timeout: .now() + 2.0)
            assertTrue(waited == .success && notifiedOnDifferentThread && receivedHotkey == KillSwitchManager.defaultHotkeyLabel,
                       "asyncNotify dispatches kill callback off event-tap thread")
            ks.stop()
        }

        fputs("Self-test complete: \(passed) passed, \(failed) failed.\n", stderr)
        exit(failed == 0 ? 0 : 1)
    }
}
