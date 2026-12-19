import Foundation
import CoreGraphics
import CoreImage
import CoreMedia
import CoreVideo
import ImageIO
import ScreenCaptureKit
import UniformTypeIdentifiers

// MARK: - Pure Coordinate Mapping & Geometry Math

enum CoordinateMapper {
    static func imagePixelToLogicalPoint(
        x: Double,
        y: Double,
        imageWidth: Int,
        imageHeight: Int,
        logicalBounds: CGRect
    ) -> CGPoint {
        guard imageWidth > 0, imageHeight > 0 else { return logicalBounds.origin }
        let clampedX = max(0.0, min(Double(imageWidth - 1), x))
        let clampedY = max(0.0, min(Double(imageHeight - 1), y))
        let ptX = Double(logicalBounds.origin.x) + (clampedX + 0.5) * (Double(logicalBounds.size.width) / Double(imageWidth))
        let ptY = Double(logicalBounds.origin.y) + (clampedY + 0.5) * (Double(logicalBounds.size.height) / Double(imageHeight))
        return CGPoint(x: ptX, y: ptY)
    }

    static func scaledDimensions(width: Int, height: Int, maxEdge: Int) -> (width: Int, height: Int) {
        guard width > 0, height > 0 else { return (1, 1) }
        let clampedMax = max(64, maxEdge)
        let longest = max(width, height)
        if longest <= clampedMax { return (width, height) }
        let ratio = Double(clampedMax) / Double(longest)
        return (max(1, Int(round(Double(width) * ratio))), max(1, Int(round(Double(height) * ratio))))
    }

    static func zoomCropMapping(
        x1: Double, y1: Double, x2: Double, y2: Double,
        parentOutputWidth: Int, parentOutputHeight: Int,
        fullWidth: Int, fullHeight: Int,
        parentLogicalBounds: CGRect
    ) -> (cropPixelRect: CGRect, cropLogicalBounds: CGRect)? {
        guard parentOutputWidth > 0, parentOutputHeight > 0, fullWidth > 0, fullHeight > 0 else { return nil }
        let left = max(0.0, min(Double(parentOutputWidth), min(x1, x2)))
        let right = max(0.0, min(Double(parentOutputWidth), max(x1, x2)))
        let top = max(0.0, min(Double(parentOutputHeight), min(y1, y2)))
        let bottom = max(0.0, min(Double(parentOutputHeight), max(y1, y2)))
        if (right - left) < 1.0 || (bottom - top) < 1.0 { return nil }

        let scaleX = Double(fullWidth) / Double(parentOutputWidth)
        let scaleY = Double(fullHeight) / Double(parentOutputHeight)
        let fx1 = max(0, min(fullWidth - 1, Int(floor(left * scaleX))))
        let fy1 = max(0, min(fullHeight - 1, Int(floor(top * scaleY))))
        let fx2 = max(fx1 + 1, min(fullWidth, Int(ceil(right * scaleX))))
        let fy2 = max(fy1 + 1, min(fullHeight, Int(ceil(bottom * scaleY))))
        let cropW = fx2 - fx1, cropH = fy2 - fy1
        guard cropW >= 1, cropH >= 1 else { return nil }

        let cropPixelRect = CGRect(x: fx1, y: fy1, width: cropW, height: cropH)
        let logX = Double(parentLogicalBounds.origin.x) + (Double(fx1) / Double(fullWidth)) * Double(parentLogicalBounds.size.width)
        let logY = Double(parentLogicalBounds.origin.y) + (Double(fy1) / Double(fullHeight)) * Double(parentLogicalBounds.size.height)
        let logW = (Double(cropW) / Double(fullWidth)) * Double(parentLogicalBounds.size.width)
        let logH = (Double(cropH) / Double(fullHeight)) * Double(parentLogicalBounds.size.height)
        return (cropPixelRect, CGRect(x: logX, y: logY, width: logW, height: logH))
    }

    static func zoomOutputDimensions(cropWidth: Int, cropHeight: Int, maxEdge: Int) -> (width: Int, height: Int) {
        guard cropWidth > 0, cropHeight > 0 else { return (1, 1) }
        let clampedMax = max(64, maxEdge)
        let longest = max(cropWidth, cropHeight)
        if longest > clampedMax { return scaledDimensions(width: cropWidth, height: cropHeight, maxEdge: clampedMax) }
        if longest < 512 {
            let factor = min(2.0, Double(clampedMax) / Double(longest))
            return (max(1, Int(round(Double(cropWidth) * factor))), max(1, Int(round(Double(cropHeight) * factor))))
        }
        return (cropWidth, cropHeight)
    }
}

// MARK: - 4-Frame Full-Res CGImage Ring/LRU Cache

struct CachedFrame {
    let frameId: String
    let image: CGImage
    let fullWidth: Int
    let fullHeight: Int
    let outputWidth: Int
    let outputHeight: Int
    let logicalBounds: CGRect
    let scaleFactor: Double
    let targetKind: String
    let windowId: CGWindowID?
    let pid: pid_t?
    let appName: String?
    let appId: String?
    let displayId: CGDirectDisplayID
}

final class FrameCache {
    let capacity: Int
    let bootTag: String
    private let lock = NSLock()
    private var nextId: Int = 0
    private var entries: [CachedFrame] = [] // oldest at 0, newest at end

    init(capacity: Int = 4, bootTag: String = HelperIdentity.bootTag) {
        self.capacity = max(1, capacity)
        self.bootTag = bootTag
    }

    func store(
        image: CGImage,
        outputWidth: Int, outputHeight: Int,
        logicalBounds: CGRect, scaleFactor: Double,
        targetKind: String, windowId: CGWindowID?, pid: pid_t?,
        appName: String?, appId: String?, displayId: CGDirectDisplayID
    ) -> CachedFrame {
        lock.lock(); defer { lock.unlock() }
        nextId += 1
        let entry = CachedFrame(
            frameId: "f\(bootTag)_\(nextId)", image: image,
            fullWidth: image.width, fullHeight: image.height,
            outputWidth: outputWidth, outputHeight: outputHeight,
            logicalBounds: logicalBounds, scaleFactor: scaleFactor,
            targetKind: targetKind, windowId: windowId, pid: pid,
            appName: appName, appId: appId, displayId: displayId
        )
        entries.append(entry)
        if entries.count > capacity { entries.removeFirst(entries.count - capacity) }
        return entry
    }

    func get(_ frameId: String) -> CachedFrame? {
        lock.lock(); defer { lock.unlock() }
        guard let idx = entries.firstIndex(where: { $0.frameId == frameId }) else { return nil }
        let entry = entries.remove(at: idx)
        entries.append(entry)
        return entry
    }

    var count: Int { lock.lock(); defer { lock.unlock() }; return entries.count }

    func clear() {
        lock.lock()
        entries.removeAll()
        lock.unlock()
    }
}

// MARK: - macOS 13 SCStream Single-Frame Fallback

private final class SingleFrameStreamOutput: NSObject, SCStreamOutput {
    private let lock = NSLock()
    private var capturedImage: CGImage?
    private let semaphore = DispatchSemaphore(value: 0)
    private let ciContext = CIContext(options: nil)
    private var signaled = false

    func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer, of type: SCStreamOutputType) {
        guard type == .screen, CMSampleBufferIsValid(sampleBuffer),
              let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        lock.lock()
        if signaled { lock.unlock(); return }
        let ciImage = CIImage(cvImageBuffer: pixelBuffer)
        if let cgImg = ciContext.createCGImage(ciImage, from: ciImage.extent) {
            capturedImage = cgImg
            signaled = true
            lock.unlock()
            semaphore.signal()
        } else {
            lock.unlock()
        }
    }

    func waitForImage(timeoutMs: Int) -> CGImage? {
        guard semaphore.wait(timeout: .now() + .milliseconds(timeoutMs)) != .timedOut else { return nil }
        lock.lock(); defer { lock.unlock() }
        return capturedImage
    }
}

// MARK: - Capture Engine

final class CaptureEngine {
    static let maxEncodedBytes = 3_500_000
    static let pngPreferredMaxBytes = 1_572_864

    let frameCache = FrameCache(capacity: 4)

    func clearCache() { frameCache.clear() }

    func screenshot(
        target: String,
        windowId: String?,
        displayId: String?,
        maxEdge: Int,
        gridOverlay: Bool,
        policy: DriverPolicy,
        windowManager: WindowManager
    ) throws -> [String: Any] {
        guard CGPreflightScreenCaptureAccess() else {
            throw RPCError(
                .permissionDenied,
                "macOS Screen Recording permission is required for capture.screenshot. Grant access in System Settings -> Privacy & Security -> Screen & System Audio Recording.",
                data: ["missing_permission": "screen_recording"]
            )
        }

        let clampedMaxEdge = max(640, min(2048, maxEdge))
        let displays = windowManager.listDisplays()
        let shareable = try fetchShareableContent(timeoutMs: 2500)

        if target == "display" {
            let selectedDisplay: DisplayInfo
            if let did = displayId, !did.isEmpty {
                guard let found = displays.first(where: { String($0.displayId) == did }) else {
                    throw RPCError(.windowUnavailable, "Display '\(did)' was not found.")
                }
                selectedDisplay = found
            } else {
                guard let primary = displays.first(where: { $0.isPrimary }) ?? displays.first else {
                    throw RPCError(.windowUnavailable, "No active display is available.")
                }
                selectedDisplay = primary
            }

            guard let scDisplay = shareable.displays.first(where: { $0.displayID == selectedDisplay.displayId }) else {
                throw RPCError(.windowUnavailable, "ScreenCaptureKit could not find display '\(selectedDisplay.displayId)'.")
            }

            let selfPid = ProcessInfo.processInfo.processIdentifier
            let excludedApps = shareable.applications.filter { app in
                if app.processID == selfPid { return true }
                let normName = app.applicationName.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                let normId = app.bundleIdentifier.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                if normName == "window server" || normId == "com.apple.windowserver" { return false }
                return policy.shouldRedactWindow(appId: app.bundleIdentifier, appName: app.applicationName, pid: app.processID)
            }
            let filter = SCContentFilter(display: scDisplay, excludingApplications: excludedApps, exceptingWindows: [])
            let config = SCStreamConfiguration()
            config.width = max(1, selectedDisplay.pixelWidth)
            config.height = max(1, selectedDisplay.pixelHeight)
            config.showsCursor = false
            config.scalesToFit = true
            config.pixelFormat = kCVPixelFormatType_32BGRA

            let rawImage = try captureCGImage(filter: filter, config: config, timeoutMs: 1500)

            let (onScreenWindows, _) = windowManager.listWindows(
                includeMinimized: false,
                policy: policy,
                includeElevatedLayers: true,
                includeSystemOverlays: true
            )
            let deniedRects = Self.redactionRects(for: onScreenWindows, displayBounds: selectedDisplay.bounds, policy: policy)

            let finalFullImage: CGImage
            if deniedRects.isEmpty {
                finalFullImage = rawImage
            } else {
                guard let redacted = Self.redactRectangles(in: rawImage, displayBounds: selectedDisplay.bounds, redactionLogicalRects: deniedRects) else {
                    throw RPCError(
                        .internalError,
                        "Failed to redact \(deniedRects.count) policy-blocked window(s) from display capture; refusing to return unredacted image.",
                        data: ["redacted_windows": deniedRects.count]
                    )
                }
                finalFullImage = redacted
            }

            let (outW, outH) = CoordinateMapper.scaledDimensions(width: finalFullImage.width, height: finalFullImage.height, maxEdge: clampedMaxEdge)
            let scaledImg = Self.renderImage(finalFullImage, targetWidth: outW, targetHeight: outH, gridOverlay: gridOverlay) ?? finalFullImage
            let encoded = try Self.encodeBoundedImage(scaledImg)

            let cached = frameCache.store(
                image: finalFullImage, outputWidth: encoded.width, outputHeight: encoded.height,
                logicalBounds: selectedDisplay.bounds, scaleFactor: selectedDisplay.scaleFactor,
                targetKind: "display", windowId: nil, pid: nil, appName: nil, appId: nil,
                displayId: selectedDisplay.displayId
            )

            return [
                "frame_id": cached.frameId,
                "target": ["kind": "display", "display_id": String(selectedDisplay.displayId)],
                "mime_type": encoded.mimeType,
                "image_base64": encoded.base64,
                "byte_length": encoded.byteLength,
                "image_width": encoded.width,
                "image_height": encoded.height,
                "full_width": cached.fullWidth,
                "full_height": cached.fullHeight,
                "coord_space": "image_pixels",
                "logical_bounds": selectedDisplay.bounds.toJSONDict(),
                "scale_factor": selectedDisplay.scaleFactor,
                "redacted_windows": deniedRects.count
            ]
        } else {
            let targetWinId = (target == "window") ? windowId : (windowId ?? nil)
            let win = try windowManager.findWindow(windowId: targetWinId, policy: policy, mutating: false)
            guard let scWindow = shareable.windows.first(where: { $0.windowID == win.windowId }) else {
                throw RPCError(.windowUnavailable, "Window '\(win.windowId)' is not shareable or is currently off-screen.")
            }

            let scale = windowManager.displayForRect(win.bounds, displays: displays)?.scaleFactor ?? 2.0
            let filter = SCContentFilter(desktopIndependentWindow: scWindow)
            let config = SCStreamConfiguration()
            config.width = max(1, Int(round(Double(win.bounds.width) * scale)))
            config.height = max(1, Int(round(Double(win.bounds.height) * scale)))
            config.showsCursor = false
            config.scalesToFit = true
            config.pixelFormat = kCVPixelFormatType_32BGRA

            let fullImage = try captureCGImage(filter: filter, config: config, timeoutMs: 1500)
            let (outW, outH) = CoordinateMapper.scaledDimensions(width: fullImage.width, height: fullImage.height, maxEdge: clampedMaxEdge)
            let scaledImg = Self.renderImage(fullImage, targetWidth: outW, targetHeight: outH, gridOverlay: gridOverlay) ?? fullImage
            let encoded = try Self.encodeBoundedImage(scaledImg)

            let cached = frameCache.store(
                image: fullImage, outputWidth: encoded.width, outputHeight: encoded.height,
                logicalBounds: win.bounds, scaleFactor: scale,
                targetKind: "window", windowId: win.windowId, pid: win.pid,
                appName: win.appName, appId: win.appId, displayId: win.displayId
            )

            return [
                "frame_id": cached.frameId,
                "target": [
                    "kind": "window", "window_id": String(win.windowId),
                    "pid": Int(win.pid), "app_name": win.appName, "app_id": win.appId,
                    "display_id": String(win.displayId)
                ],
                "mime_type": encoded.mimeType,
                "image_base64": encoded.base64,
                "byte_length": encoded.byteLength,
                "image_width": encoded.width,
                "image_height": encoded.height,
                "full_width": cached.fullWidth,
                "full_height": cached.fullHeight,
                "coord_space": "image_pixels",
                "logical_bounds": win.bounds.toJSONDict(),
                "scale_factor": scale,
                "redacted_windows": 0
            ]
        }
    }

    func zoom(frameId: String, x1: Double, y1: Double, x2: Double, y2: Double, maxEdge: Int) throws -> [String: Any] {
        guard let parent = frameCache.get(frameId) else {
            throw RPCError(.staleRef, "Frame '\(frameId)' was evicted or does not exist in the 4-frame cache. Take a fresh screenshot.", data: ["frame_id": frameId])
        }
        guard let mapping = CoordinateMapper.zoomCropMapping(
            x1: x1, y1: y1, x2: x2, y2: y2,
            parentOutputWidth: parent.outputWidth, parentOutputHeight: parent.outputHeight,
            fullWidth: parent.fullWidth, fullHeight: parent.fullHeight,
            parentLogicalBounds: parent.logicalBounds
        ) else {
            throw RPCError(.invalidParams, "Invalid zoom crop rectangle [\(x1), \(y1), \(x2), \(y2)].")
        }
        guard let cropped = parent.image.cropping(to: mapping.cropPixelRect) else {
            throw RPCError(.internalError, "Failed to crop full-resolution frame '\(frameId)'.")
        }

        let (outW, outH) = CoordinateMapper.zoomOutputDimensions(cropWidth: cropped.width, cropHeight: cropped.height, maxEdge: max(256, min(2048, maxEdge)))
        let scaled = Self.renderImage(cropped, targetWidth: outW, targetHeight: outH, gridOverlay: false) ?? cropped
        let encoded = try Self.encodeBoundedImage(scaled)

        let zoomedFrame = frameCache.store(
            image: cropped, outputWidth: encoded.width, outputHeight: encoded.height,
            logicalBounds: mapping.cropLogicalBounds, scaleFactor: parent.scaleFactor,
            targetKind: parent.targetKind, windowId: parent.windowId, pid: parent.pid,
            appName: parent.appName, appId: parent.appId, displayId: parent.displayId
        )

        var targetDict: [String: Any] = ["kind": parent.targetKind, "display_id": String(parent.displayId)]
        if let wid = parent.windowId { targetDict["window_id"] = String(wid) }
        if let pid = parent.pid { targetDict["pid"] = Int(pid) }
        if let name = parent.appName { targetDict["app_name"] = name }
        if let aid = parent.appId { targetDict["app_id"] = aid }

        return [
            "frame_id": zoomedFrame.frameId,
            "parent_frame_id": parent.frameId,
            "target": targetDict,
            "crop_rect": ["x1": x1, "y1": y1, "x2": x2, "y2": y2],
            "mime_type": encoded.mimeType,
            "image_base64": encoded.base64,
            "byte_length": encoded.byteLength,
            "image_width": encoded.width,
            "image_height": encoded.height,
            "full_width": cropped.width,
            "full_height": cropped.height,
            "coord_space": "image_pixels",
            "logical_bounds": mapping.cropLogicalBounds.toJSONDict(),
            "scale_factor": parent.scaleFactor
        ]
    }

    // MARK: - ScreenCaptureKit Primitives

    private func fetchShareableContent(timeoutMs: Int) throws -> SCShareableContent {
        let sema = DispatchSemaphore(value: 0)
        var resultContent: SCShareableContent?
        var resultError: Error?
        SCShareableContent.getExcludingDesktopWindows(false, onScreenWindowsOnly: true) { content, error in
            resultContent = content; resultError = error; sema.signal()
        }
        if sema.wait(timeout: .now() + .milliseconds(timeoutMs)) == .timedOut {
            throw RPCError(.captureTimeout, "Timed out querying ScreenCaptureKit shareable content.")
        }
        if let err = resultError {
            let msg = err.localizedDescription
            if msg.lowercased().contains("declined") || msg.lowercased().contains("permission") || msg.lowercased().contains("tcc") {
                throw RPCError(.permissionDenied, "Screen Recording permission denied: \(msg)")
            }
            throw RPCError(.internalError, "ScreenCaptureKit error: \(msg)")
        }
        guard let content = resultContent else {
            throw RPCError(.internalError, "ScreenCaptureKit returned empty shareable content.")
        }
        return content
    }

    private func captureCGImage(filter: SCContentFilter, config: SCStreamConfiguration, timeoutMs: Int) throws -> CGImage {
        if #available(macOS 14.0, *) {
            let sema = DispatchSemaphore(value: 0)
            var captured: CGImage?
            var capError: Error?
            SCScreenshotManager.captureImage(contentFilter: filter, configuration: config) { image, error in
                captured = image; capError = error; sema.signal()
            }
            if sema.wait(timeout: .now() + .milliseconds(timeoutMs)) == .timedOut {
                throw RPCError(.captureTimeout, "SCScreenshotManager timed out after \(timeoutMs)ms.")
            }
            if let err = capError { throw RPCError(.internalError, "SCScreenshotManager capture failed: \(err.localizedDescription)") }
            guard let img = captured else { throw RPCError(.captureTimeout, "SCScreenshotManager returned no image.") }
            return img
        } else {
            return try captureSingleFrameViaSCStream(filter: filter, config: config, timeoutMs: timeoutMs)
        }
    }

    private func captureSingleFrameViaSCStream(filter: SCContentFilter, config: SCStreamConfiguration, timeoutMs: Int) throws -> CGImage {
        let stream = SCStream(filter: filter, configuration: config, delegate: nil)
        let output = SingleFrameStreamOutput()
        let queue = DispatchQueue(label: "co.cordis.computer-use.scstream", qos: .userInitiated)
        do { try stream.addStreamOutput(output, type: .screen, sampleHandlerQueue: queue) }
        catch { throw RPCError(.internalError, "Failed to attach SCStream output: \(error.localizedDescription)") }

        let startSema = DispatchSemaphore(value: 0)
        var startErr: Error?
        stream.startCapture { err in startErr = err; startSema.signal() }
        if startSema.wait(timeout: .now() + .milliseconds(timeoutMs)) == .timedOut {
            stream.stopCapture { _ in }
            throw RPCError(.captureTimeout, "SCStream startCapture timed out after \(timeoutMs)ms.")
        }
        if let err = startErr {
            stream.stopCapture { _ in }
            throw RPCError(.internalError, "SCStream startCapture failed: \(err.localizedDescription)")
        }

        let image = output.waitForImage(timeoutMs: timeoutMs)
        let stopSema = DispatchSemaphore(value: 0)
        stream.stopCapture { _ in stopSema.signal() }
        _ = stopSema.wait(timeout: .now() + .milliseconds(500))

        guard let cgImg = image else {
            throw RPCError(.captureTimeout, "SCStream single-frame capture timed out after \(timeoutMs)ms.")
        }
        return cgImg
    }

    // MARK: - Image Processing, Redaction & Bounded Encoding

    static func redactionRects(
        for windows: [WindowInfo],
        displayBounds: CGRect,
        policy: DriverPolicy
    ) -> [CGRect] {
        windows.compactMap { win -> CGRect? in
            guard !win.minimized else { return nil }
            if WindowManager.isNonInteractiveCompositorWindow(
                ownerName: win.appName, appId: win.appId, layer: win.layer, bounds: win.bounds
            ) {
                return nil
            }
            guard policy.shouldRedactWindow(appId: win.appId, appName: win.appName, pid: win.pid) else { return nil }
            let inter = win.bounds.intersection(displayBounds)
            return inter.isNull || inter.width < 1 || inter.height < 1 ? nil : inter
        }
    }

    static func redactRectangles(in image: CGImage, displayBounds: CGRect, redactionLogicalRects: [CGRect]) -> CGImage? {
        if redactionLogicalRects.isEmpty { return image }
        guard displayBounds.width > 0, displayBounds.height > 0 else { return nil }
        let w = image.width, h = image.height
        guard let ctx = CGContext(
            data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
            space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return nil }

        ctx.draw(image, in: CGRect(x: 0, y: 0, width: w, height: h))
        let scaleX = CGFloat(w) / displayBounds.width
        let scaleY = CGFloat(h) / displayBounds.height

        for rect in redactionLogicalRects {
            let relX = (rect.origin.x - displayBounds.origin.x) * scaleX
            let relYTop = (rect.origin.y - displayBounds.origin.y) * scaleY
            let relW = rect.size.width * scaleX
            let relH = rect.size.height * scaleY
            let cgY = CGFloat(h) - (relYTop + relH)
            let pixelRect = CGRect(x: floor(relX), y: floor(cgY), width: ceil(relW), height: ceil(relH))
            ctx.setFillColor(red: 0.09, green: 0.10, blue: 0.13, alpha: 1.0)
            ctx.fill(pixelRect)
            ctx.setStrokeColor(red: 0.85, green: 0.25, blue: 0.25, alpha: 0.9)
            ctx.setLineWidth(max(2.0, min(4.0, scaleX * 1.5)))
            ctx.stroke(pixelRect.insetBy(dx: 1.0, dy: 1.0))
        }
        return ctx.makeImage()
    }

    static func renderImage(_ image: CGImage, targetWidth: Int, targetHeight: Int, gridOverlay: Bool) -> CGImage? {
        if !gridOverlay && image.width == targetWidth && image.height == targetHeight { return image }
        guard let ctx = CGContext(
            data: nil, width: targetWidth, height: targetHeight, bitsPerComponent: 8, bytesPerRow: 0,
            space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return nil }
        ctx.interpolationQuality = .high
        ctx.draw(image, in: CGRect(x: 0, y: 0, width: targetWidth, height: targetHeight))

        if gridOverlay {
            let step = max(targetWidth, targetHeight) > 1200 ? 200 : 100
            ctx.setStrokeColor(red: 1.0, green: 0.28, blue: 0.28, alpha: 0.32)
            ctx.setLineWidth(1.0)
            var x = step
            while x < targetWidth {
                ctx.move(to: CGPoint(x: CGFloat(x) + 0.5, y: 0))
                ctx.addLine(to: CGPoint(x: CGFloat(x) + 0.5, y: CGFloat(targetHeight)))
                x += step
            }
            var y = step
            while y < targetHeight {
                let cgY = CGFloat(targetHeight - y) + 0.5
                ctx.move(to: CGPoint(x: 0, y: cgY))
                ctx.addLine(to: CGPoint(x: CGFloat(targetWidth), y: cgY))
                y += step
            }
            ctx.strokePath()
        }
        return ctx.makeImage()
    }

    struct EncodedImage {
        let mimeType: String
        let base64: String
        let byteLength: Int
        let width: Int
        let height: Int
    }

    static func encodeBoundedImage(_ image: CGImage) throws -> EncodedImage {
        if let pngData = encodeImageData(image, uti: UTType.png.identifier, quality: nil),
           pngData.count <= pngPreferredMaxBytes {
            return EncodedImage(mimeType: "image/png", base64: pngData.base64EncodedString(), byteLength: pngData.count, width: image.width, height: image.height)
        }
        for q: CGFloat in [0.85, 0.72, 0.58, 0.45] {
            if let jpgData = encodeImageData(image, uti: UTType.jpeg.identifier, quality: q),
               jpgData.count < maxEncodedBytes {
                return EncodedImage(mimeType: "image/jpeg", base64: jpgData.base64EncodedString(), byteLength: jpgData.count, width: image.width, height: image.height)
            }
        }
        let smallerW = max(1, Int(Double(image.width) * 0.75))
        let smallerH = max(1, Int(Double(image.height) * 0.75))
        if let smaller = renderImage(image, targetWidth: smallerW, targetHeight: smallerH, gridOverlay: false),
           let jpgData = encodeImageData(smaller, uti: UTType.jpeg.identifier, quality: 0.65),
           jpgData.count < maxEncodedBytes {
            return EncodedImage(mimeType: "image/jpeg", base64: jpgData.base64EncodedString(), byteLength: jpgData.count, width: smaller.width, height: smaller.height)
        }
        throw RPCError(.internalError, "Failed to encode screenshot within the 3.5 MiB payload limit.")
    }

    private static func encodeImageData(_ image: CGImage, uti: String, quality: CGFloat?) -> Data? {
        let data = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(data as CFMutableData, uti as CFString, 1, nil) else { return nil }
        var options: [CFString: Any] = [:]
        if let q = quality { options[kCGImageDestinationLossyCompressionQuality] = q }
        CGImageDestinationAddImage(dest, image, options.isEmpty ? nil : options as CFDictionary)
        return CGImageDestinationFinalize(dest) ? (data as Data) : nil
    }
}
