using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using Windows.Graphics.Capture;
using Windows.Graphics.DirectX;
using Windows.Graphics.DirectX.Direct3D11;
using WinRT;

namespace CordisComputerUse;

/// <summary>
/// Tiered Windows screen capture engine solving Windows.Graphics.Capture FrameArrived hangs:
///   1. PrintWindow(hwnd, hdc, PW_RENDERFULLCONTENT) + fast blank-frame variance check
///   2. Bounded 1000ms Windows.Graphics.Capture (D3D11 frame pool) with immediate Dispose
///   3. BitBlt(SRCCOPY | CAPTUREBLT) fallback over DWMWA_EXTENDED_FRAME_BOUNDS
/// Includes denylisted-window redaction on monitor captures, a 4-frame full-res Bitmap LRU cache
/// with explicit Dispose on eviction/invalidation, lossless capture.zoom, and PNG/JPEG encoding &lt; 3.5 MiB.
/// </summary>
public sealed class CaptureEngine : IDisposable
{
    public const int MaxCachedFrames = 4;
    public const int MaxEncodedBytes = 3_500_000; // Strictly < 3.5 MiB (Cordis image limit is 4 MiB)
    public const int PreferredPngMaxBytes = 1_500_000;
    public const int WgcTimeoutMs = 1000;

    private readonly FrameCache _cache = new(MaxCachedFrames);
    private readonly string _bootTag;
    private readonly object _d3dLock = new();
    private IntPtr _d3dDevice;
    private IntPtr _d3dContext;
    private IntPtr _dxgiDevice;
    private IntPtr _winrtDeviceAbi;
    private IDirect3DDevice? _winrtDevice;
    private long _nextFrameSeq;
    private volatile bool _disposed;

    public string BootTag => _bootTag;
    public int CachedFrameCount => _cache.Count;

    public CaptureEngine(string? bootTag = null)
    {
        _bootTag = string.IsNullOrWhiteSpace(bootTag) ? CoordinateMath.ProcessBootTag : bootTag.Trim();
    }

    public int ClearCache() => _cache.Clear();

    public bool TryGetFrameMetadata(string frameId, out CachedFrameMetadata? metadata) =>
        _cache.TryGetMetadata(frameId, out metadata);

    public Dictionary<string, object?> CaptureScreenshot(
        string target,
        string? windowId,
        string? displayId,
        int maxEdge,
        bool gridOverlay,
        CoordinateMath.DriverPolicy policy)
    {
        var kind = string.IsNullOrWhiteSpace(target) ? "frontmost" : target.Trim().ToLowerInvariant();
        if (!string.IsNullOrWhiteSpace(windowId) && kind == "frontmost")
            kind = "window";

        var clampedMaxEdge = Math.Clamp(maxEdge, 640, 2048);

        if (kind == "display")
            return CaptureDisplay(displayId, clampedMaxEdge, gridOverlay, policy);

        if (kind is "window" or "frontmost")
            return CaptureWindow(kind == "window" ? windowId : null, clampedMaxEdge, gridOverlay, policy);

        throw RpcException.InvalidParams($"Invalid capture target '{target}'. Expected 'frontmost', 'window', or 'display'.");
    }

    private Dictionary<string, object?> CaptureWindow(
        string? windowId,
        int maxEdge,
        bool gridOverlay,
        CoordinateMath.DriverPolicy policy)
    {
        var win = WindowsInterop.ResolveTargetWindow(windowId, policy, mutating: false);
        if (win.Minimized || win.Bounds.IsEmpty)
            throw RpcException.WindowUnavailable($"Window {win.WindowId} ({win.AppName}) is minimized or has zero-area geometry.");

        var displays = WindowsInterop.ListDisplays();
        var display = displays.FirstOrDefault(d => d.DisplayId == win.DisplayId) ?? displays.FirstOrDefault();
        var scaleFactor = display?.ScaleFactor ?? 1.0;

        Bitmap? fullBmp = null;
        string captureMethod;
        var redactedWindows = 0;

        // Tier 1: PrintWindow(PW_RENDERFULLCONTENT) + DWM invisible-border crop + blank-frame variance check
        fullBmp = TryCapturePrintWindow(win.Hwnd, win.Bounds);
        if (fullBmp is not null && !IsBitmapBlank(fullBmp))
        {
            captureMethod = "print_window";
        }
        else
        {
            fullBmp?.Dispose();
            fullBmp = null;

            // Tier 2: Bounded 1000ms Windows.Graphics.Capture fallback with immediate Dispose
            fullBmp = TryCaptureWgc(win.Hwnd, WgcTimeoutMs);
            if (fullBmp is not null && !IsBitmapBlank(fullBmp))
            {
                captureMethod = "wgc";
            }
            else
            {
                fullBmp?.Dispose();
                fullBmp = null;

                // Tier 3: BitBlt(SRCCOPY | CAPTUREBLT) fallback over DWMWA_EXTENDED_FRAME_BOUNDS.
                // Redact any overlapping denied windows on the composited desktop pixels BEFORE
                // encoding or caching fullBmp so denied pixels can never leak (including via zoom).
                fullBmp = TryCaptureBitBlt(win.Bounds);
                if (fullBmp is not null && !IsBitmapBlank(fullBmp))
                {
                    redactedWindows = RedactDeniedWindowsOnBitmap(fullBmp, win.Bounds, policy);
                    captureMethod = "bitblt";
                }
                else
                {
                    fullBmp?.Dispose();
                    throw RpcException.CaptureTimeout(
                        $"Failed to capture window {win.WindowId} ({win.AppName}) after PrintWindow, bounded {WgcTimeoutMs}ms WGC, and BitBlt fallbacks.");
                }
            }
        }

        return FinalizeAndEncodeFrame(
            fullBmp,
            targetKind: "window",
            win: win,
            displayId: win.DisplayId,
            physicalBounds: win.Bounds,
            scaleFactor: scaleFactor,
            maxEdge: maxEdge,
            allowUpscale: false,
            gridOverlay: gridOverlay,
            captureMethod: captureMethod,
            redactedWindows: redactedWindows);
    }

    private Dictionary<string, object?> CaptureDisplay(
        string? displayId,
        int maxEdge,
        bool gridOverlay,
        CoordinateMath.DriverPolicy policy)
    {
        var displays = WindowsInterop.ListDisplays();
        if (displays.Count == 0)
            throw RpcException.WindowUnavailable("No active Windows display monitors found.");

        DisplayInfo? targetDisplay = null;
        if (!string.IsNullOrWhiteSpace(displayId))
        {
            targetDisplay = displays.FirstOrDefault(d =>
                string.Equals(d.DisplayId, displayId.Trim(), StringComparison.OrdinalIgnoreCase) ||
                string.Equals(d.Name, displayId.Trim(), StringComparison.OrdinalIgnoreCase));
        }
        targetDisplay ??= displays.FirstOrDefault(d => d.Primary) ?? displays[0];

        var fullBmp = TryCaptureBitBlt(targetDisplay.Bounds);
        if (fullBmp is null)
            throw RpcException.CaptureTimeout($"BitBlt display capture failed for {targetDisplay.DisplayId}.");

        // Paint solid redaction rectangles over every visible on-screen window matching the denylist / outside allowlist
        var redactedCount = RedactDeniedWindowsOnBitmap(fullBmp, targetDisplay.Bounds, policy);

        return FinalizeAndEncodeFrame(
            fullBmp,
            targetKind: "display",
            win: null,
            displayId: targetDisplay.DisplayId,
            physicalBounds: targetDisplay.Bounds,
            scaleFactor: targetDisplay.ScaleFactor,
            maxEdge: maxEdge,
            allowUpscale: false,
            gridOverlay: gridOverlay,
            captureMethod: "bitblt_display",
            redactedWindows: redactedCount);
    }

    public Dictionary<string, object?> Zoom(
        string frameId,
        int x1,
        int y1,
        int x2,
        int y2,
        int maxEdge = 1024)
    {
        if (string.IsNullOrWhiteSpace(frameId))
            throw RpcException.InvalidParams("capture.zoom requires a non-empty frame_id.");

        var found = _cache.TryUseFrame<Bitmap, (Bitmap Cropped, CachedFrameMetadata ParentMeta, RectDto SrcRect, RectDto SubPhys)>(
            frameId.Trim(),
            (fullBitmap, meta) =>
            {
                var (srcRect, subPhys) = CoordinateMath.ComputeZoomMapping(
                    x1, y1, x2, y2,
                    meta.ImageWidth,
                    meta.ImageHeight,
                    fullBitmap.Width,
                    fullBitmap.Height,
                    meta.PhysicalBounds);

                var cropped = new Bitmap(srcRect.W, srcRect.H, PixelFormat.Format32bppArgb);
                try
                {
                    using var g = Graphics.FromImage(cropped);
                    g.CompositingMode = CompositingMode.SourceCopy;
                    g.InterpolationMode = InterpolationMode.NearestNeighbor;
                    g.DrawImage(
                        fullBitmap,
                        new Rectangle(0, 0, srcRect.W, srcRect.H),
                        new Rectangle(srcRect.X, srcRect.Y, srcRect.W, srcRect.H),
                        GraphicsUnit.Pixel);

                    return (Cropped: cropped, ParentMeta: meta, SrcRect: srcRect, SubPhys: subPhys);
                }
                catch
                {
                    cropped.Dispose();
                    throw;
                }
            },
            out var zoomData);

        if (!found)
            throw RpcException.StaleRef($"Frame '{frameId}' is no longer in the {MaxCachedFrames}-frame capture cache. Re-run computer_screenshot.");

        var croppedFull = zoomData.Cropped;
        var parentMeta = zoomData.ParentMeta;
        var srcPixelRect = zoomData.SrcRect;
        var subPhysBounds = zoomData.SubPhys;

        var result = FinalizeAndEncodeFrame(
            croppedFull,
            targetKind: parentMeta.TargetKind,
            win: parentMeta.WindowId is null
                ? null
                : new WindowInfo(
                    parentMeta.WindowHwnd,
                    parentMeta.WindowId,
                    parentMeta.WindowPid ?? 0,
                    parentMeta.AppName ?? string.Empty,
                    parentMeta.AppId ?? string.Empty,
                    parentMeta.AppId ?? string.Empty,
                    string.Empty,
                    parentMeta.Title ?? string.Empty,
                    subPhysBounds,
                    parentMeta.DisplayId ?? "display-1",
                    parentMeta.WindowFocused, false, false, 0, "medium"),
            displayId: parentMeta.DisplayId,
            physicalBounds: subPhysBounds,
            scaleFactor: parentMeta.ScaleFactor,
            maxEdge: Math.Clamp(maxEdge, 256, 1536),
            allowUpscale: true,
            gridOverlay: false,
            captureMethod: "zoom_crop",
            redactedWindows: 0);

        result["parent_frame_id"] = parentMeta.FrameId;
        result["crop_rect"] = new RectDto(
            Math.Min(x1, x2),
            Math.Min(y1, y2),
            Math.Abs(x2 - x1),
            Math.Abs(y2 - y1));
        result["source_pixel_rect"] = srcPixelRect;
        return result;
    }

    private Dictionary<string, object?> FinalizeAndEncodeFrame(
        Bitmap fullBmp,
        string targetKind,
        WindowInfo? win,
        string? displayId,
        RectDto physicalBounds,
        double scaleFactor,
        int maxEdge,
        bool allowUpscale,
        bool gridOverlay,
        string captureMethod,
        int redactedWindows)
    {
        var origW = fullBmp.Width;
        var origH = fullBmp.Height;
        var (outW, outH) = CoordinateMath.ComputeScaledDimensions(origW, origH, maxEdge, allowUpscale);

        Bitmap? scaledBmp = null;
        try
        {
            if (outW == origW && outH == origH && !gridOverlay)
            {
                scaledBmp = (Bitmap)fullBmp.Clone();
            }
            else
            {
                scaledBmp = new Bitmap(outW, outH, PixelFormat.Format32bppArgb);
                using var g = Graphics.FromImage(scaledBmp);
                g.CompositingQuality = CompositingQuality.HighQuality;
                g.InterpolationMode = InterpolationMode.HighQualityBicubic;
                g.SmoothingMode = SmoothingMode.HighQuality;
                g.PixelOffsetMode = PixelOffsetMode.HighQuality;
                g.DrawImage(fullBmp, new Rectangle(0, 0, outW, outH), new Rectangle(0, 0, origW, origH), GraphicsUnit.Pixel);

                if (gridOverlay)
                    DrawCoordinateGrid(g, outW, outH);
            }

            var (bytes, mimeType) = EncodeBoundedImage(scaledBmp);
            var frameId = CoordinateMath.FormatFrameId(_bootTag, Interlocked.Increment(ref _nextFrameSeq));
            var boundHwnd = win?.Hwnd ?? IntPtr.Zero;
            if (boundHwnd == IntPtr.Zero && !string.IsNullOrWhiteSpace(win?.WindowId) &&
                CoordinateMath.TryParseWindowId(win.WindowId, out var parsedHwnd))
            {
                boundHwnd = new IntPtr(parsedHwnd);
            }
            var metadata = new CachedFrameMetadata(
                frameId,
                targetKind,
                win?.WindowId,
                win?.Pid,
                win?.AppName,
                win?.AppId,
                win?.Title,
                displayId,
                outW,
                outH,
                origW,
                origH,
                physicalBounds,
                scaleFactor,
                boundHwnd,
                win?.Focused ?? false);

            // Cache unscaled fullBmp (ownership transferred to LRU cache)
            StoreInCache(frameId, fullBmp, metadata);
            fullBmp = null!; // owned by cache now

            var base64 = Convert.ToBase64String(bytes);
            var targetDto = new Dictionary<string, object?>
            {
                ["kind"] = targetKind
            };
            if (win is not null)
            {
                targetDto["window_id"] = win.WindowId;
                targetDto["pid"] = win.Pid;
                targetDto["app_name"] = win.AppName;
                targetDto["app_id"] = win.AppId;
                targetDto["title"] = win.Title;
                targetDto["focused"] = win.Focused;
            }
            if (!string.IsNullOrEmpty(displayId))
                targetDto["display_id"] = displayId;

            return new Dictionary<string, object?>
            {
                ["frame_id"] = frameId,
                ["target"] = targetDto,
                ["image_width"] = outW,
                ["image_height"] = outH,
                ["original_width"] = origW,
                ["original_height"] = origH,
                ["coord_space"] = "image_pixels",
                ["logical_bounds"] = physicalBounds,
                ["scale_factor"] = scaleFactor,
                ["mime_type"] = mimeType,
                ["byte_length"] = bytes.Length,
                ["image_base64"] = base64,
                ["capture_method"] = captureMethod,
                ["redacted_windows"] = redactedWindows
            };
        }
        finally
        {
            scaledBmp?.Dispose();
            fullBmp?.Dispose(); // Only disposes if not transferred to cache
        }
    }

    private void StoreInCache(string frameId, Bitmap fullBmp, CachedFrameMetadata metadata) =>
        _cache.Store(frameId, fullBmp, metadata);

    private static int RedactDeniedWindowsOnBitmap(
        Bitmap bmp,
        RectDto displayBounds,
        CoordinateMath.DriverPolicy policy)
    {
        var windows = WindowsInterop.ListVisibleWindowsForRedaction();
        var redacted = 0;

        using var g = Graphics.FromImage(bmp);
        using var fillBrush = new SolidBrush(Color.FromArgb(255, 17, 19, 24));
        using var borderPen = new Pen(Color.FromArgb(255, 220, 68, 55), 2f);
        using var textBrush = new SolidBrush(Color.FromArgb(255, 235, 238, 244));
        using var font = new Font("Segoe UI", 12f, FontStyle.Bold, GraphicsUnit.Pixel);

        foreach (var w in windows)
        {
            if (!policy.ShouldRedactInDisplayCapture(w.Pid, w.AppId, w.AppName))
                continue;

            var inter = CoordinateMath.IntersectRect(displayBounds, w.Bounds);
            if (inter is null || inter.IsEmpty)
                continue;

            var localRect = new Rectangle(
                inter.X - displayBounds.X,
                inter.Y - displayBounds.Y,
                inter.W,
                inter.H);

            g.FillRectangle(fillBrush, localRect);
            g.DrawRectangle(borderPen, localRect);
            if (localRect.Width >= 90 && localRect.Height >= 24)
            {
                g.DrawString("REDACTED", font, textBrush, localRect.X + 8, localRect.Y + 6);
            }
            redacted++;
        }

        return redacted;
    }

    private static void DrawCoordinateGrid(Graphics g, int width, int height)
    {
        var step = Math.Max(100, (int)(Math.Max(width, height) / 10.0 / 50.0) * 50);
        using var pen = new Pen(Color.FromArgb(95, 0, 220, 255), 1f);
        using var bgBrush = new SolidBrush(Color.FromArgb(165, 15, 18, 24));
        using var textBrush = new SolidBrush(Color.FromArgb(245, 0, 235, 255));
        using var font = new Font("Consolas", 11f, FontStyle.Regular, GraphicsUnit.Pixel);

        for (var x = step; x < width; x += step)
        {
            g.DrawLine(pen, x, 0, x, height);
            g.FillRectangle(bgBrush, x + 2, 2, 34, 14);
            g.DrawString(x.ToString(), font, textBrush, x + 3, 2);
        }

        for (var y = step; y < height; y += step)
        {
            g.DrawLine(pen, 0, y, width, y);
            g.FillRectangle(bgBrush, 2, y + 2, 34, 14);
            g.DrawString(y.ToString(), font, textBrush, 3, y + 2);
        }
    }

    private static (byte[] Bytes, string MimeType) EncodeBoundedImage(Bitmap bmp)
    {
        // Try PNG first for crisp UI text when under 1.5 MiB
        using (var pngMs = new MemoryStream())
        {
            bmp.Save(pngMs, ImageFormat.Png);
            if (pngMs.Length <= PreferredPngMaxBytes)
                return (pngMs.ToArray(), "image/png");
        }

        // Fall back to JPEG stepping down quality to stay strictly < 3.5 MiB
        var jpegCodec = ImageCodecInfo.GetImageEncoders()
            .FirstOrDefault(c => c.FormatID == ImageFormat.Jpeg.Guid);

        long[] qualities = { 85L, 70L, 55L, 40L };
        foreach (var q in qualities)
        {
            using var ms = new MemoryStream();
            if (jpegCodec is not null)
            {
                using var ep = new EncoderParameters(1);
                using var qualityParam = new EncoderParameter(Encoder.Quality, q);
                ep.Param[0] = qualityParam;
                bmp.Save(ms, jpegCodec, ep);
            }
            else
            {
                bmp.Save(ms, ImageFormat.Jpeg);
            }

            if (ms.Length < MaxEncodedBytes)
                return (ms.ToArray(), "image/jpeg");
        }

        throw RpcException.CaptureTimeout($"Encoded screenshot exceeded maximum budget of {MaxEncodedBytes} bytes.");
    }

    private static Bitmap? TryCapturePrintWindow(IntPtr hwnd, RectDto extendedBounds)
    {
        if (extendedBounds.IsEmpty) return null;

        var windowRect = WindowsInterop.GetWindowRect(hwnd, out var rawRect)
            ? rawRect.ToDto()
            : extendedBounds;
        if (windowRect.IsEmpty)
            windowRect = extendedBounds;

        var fullRawBmp = new Bitmap(windowRect.W, windowRect.H, PixelFormat.Format32bppArgb);
        try
        {
            using (var g = Graphics.FromImage(fullRawBmp))
            {
                var hdc = g.GetHdc();
                try
                {
                    var ok = WindowsInterop.PrintWindow(hwnd, hdc, WindowsInterop.PW_RENDERFULLCONTENT);
                    if (!ok)
                    {
                        // Retry without PW_RENDERFULLCONTENT for older GDI windows
                        ok = WindowsInterop.PrintWindow(hwnd, hdc, 0);
                    }
                    if (!ok)
                    {
                        fullRawBmp.Dispose();
                        return null;
                    }
                }
                finally
                {
                    g.ReleaseHdc(hdc);
                }
            }

            // PrintWindow renders the full GetWindowRect including invisible DWM resize borders;
            // crop to DWMWA_EXTENDED_FRAME_BOUNDS so captured pixels align 1:1 with win.Bounds.
            var cropRect = CoordinateMath.ComputeDwmCropRect(windowRect, extendedBounds);
            if (cropRect is null)
                return fullRawBmp;

            using (fullRawBmp)
            {
                var cropped = new Bitmap(cropRect.W, cropRect.H, PixelFormat.Format32bppArgb);
                try
                {
                    using var cg = Graphics.FromImage(cropped);
                    cg.CompositingMode = CompositingMode.SourceCopy;
                    cg.InterpolationMode = InterpolationMode.NearestNeighbor;
                    cg.DrawImage(
                        fullRawBmp,
                        new Rectangle(0, 0, cropRect.W, cropRect.H),
                        new Rectangle(cropRect.X, cropRect.Y, cropRect.W, cropRect.H),
                        GraphicsUnit.Pixel);
                    return cropped;
                }
                catch
                {
                    cropped.Dispose();
                    throw;
                }
            }
        }
        catch
        {
            fullRawBmp.Dispose();
            return null;
        }
    }

    private static Bitmap? TryCaptureBitBlt(RectDto rect)
    {
        if (rect.IsEmpty) return null;
        var bmp = new Bitmap(rect.W, rect.H, PixelFormat.Format32bppArgb);
        var desktopDc = WindowsInterop.GetDC(IntPtr.Zero);
        if (desktopDc == IntPtr.Zero)
        {
            bmp.Dispose();
            return null;
        }

        try
        {
            using var g = Graphics.FromImage(bmp);
            var destDc = g.GetHdc();
            try
            {
                var ok = WindowsInterop.BitBlt(
                    destDc, 0, 0, rect.W, rect.H,
                    desktopDc, rect.X, rect.Y,
                    WindowsInterop.SRCCOPY | WindowsInterop.CAPTUREBLT);
                if (!ok)
                {
                    bmp.Dispose();
                    return null;
                }
            }
            finally
            {
                g.ReleaseHdc(destDc);
            }
            return bmp;
        }
        catch
        {
            bmp.Dispose();
            return null;
        }
        finally
        {
            WindowsInterop.ReleaseDC(IntPtr.Zero, desktopDc);
        }
    }

    private static bool IsBitmapBlank(Bitmap bmp)
    {
        var rect = new Rectangle(0, 0, bmp.Width, bmp.Height);
        var data = bmp.LockBits(rect, ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
        try
        {
            var byteCount = Math.Abs(data.Stride) * bmp.Height;
            var buffer = new byte[byteCount];
            Marshal.Copy(data.Scan0, buffer, 0, byteCount);
            return CoordinateMath.IsBlankFrame(buffer, bmp.Width, bmp.Height, Math.Abs(data.Stride));
        }
        finally
        {
            bmp.UnlockBits(data);
        }
    }

    /// <summary>
    /// Tier 2 bounded Windows.Graphics.Capture single-frame capture with strict timeout,
    /// lazily cached D3D11/WinRT device (reset on error), and deterministic Dispose of frame pool/session.
    /// </summary>
    private unsafe Bitmap? TryCaptureWgc(IntPtr hwnd, int timeoutMs)
    {
        if (!OperatingSystem.IsWindowsVersionAtLeast(10, 0, 19041) || !GraphicsCaptureSession.IsSupported())
            return null;

        lock (_d3dLock)
        {
            if (_disposed || !TryEnsureWgcDeviceLocked())
                return null;

            GraphicsCaptureItem? item = null;
            Direct3D11CaptureFramePool? framePool = null;
            GraphicsCaptureSession? session = null;
            var wgcLock = new object();
            var closed = false;
            ManualResetEventSlim? frameReady = null;
            Windows.Foundation.TypedEventHandler<Direct3D11CaptureFramePool, object>? onFrameArrived = null;

            try
            {
                item = CreateCaptureItemForWindow(hwnd);
                if (item is null || item.Size.Width <= 0 || item.Size.Height <= 0)
                    return null;

                framePool = Direct3D11CaptureFramePool.CreateFreeThreaded(
                    _winrtDevice!,
                    DirectXPixelFormat.B8G8R8A8UIntNormalized,
                    1,
                    item.Size);

                session = framePool.CreateCaptureSession(item);
                session.IsCursorCaptureEnabled = false;

                frameReady = new ManualResetEventSlim(false);
                Bitmap? captured = null;
                var d3dDev = _d3dDevice;
                var d3dCtx = _d3dContext;

                onFrameArrived = (sender, _) =>
                {
                    lock (wgcLock)
                    {
                        if (closed || captured is not null)
                            return;

                        using var frame = sender.TryGetNextFrame();
                        if (frame is null)
                            return;

                        try { captured = CopySurfaceToBitmap(d3dDev, d3dCtx, frame.Surface); }
                        catch { captured = null; }
                        finally { frameReady.Set(); }
                    }
                };

                framePool.FrameArrived += onFrameArrived;
                session.StartCapture();
                frameReady.Wait(timeoutMs);

                lock (wgcLock)
                {
                    closed = true;
                    return captured;
                }
            }
            catch
            {
                // Reset cached device in case of GPU TDR / device removal
                ReleaseWgcDeviceLocked();
                return null;
            }
            finally
            {
                lock (wgcLock) { closed = true; }
                if (framePool is not null && onFrameArrived is not null)
                {
                    try { framePool.FrameArrived -= onFrameArrived; } catch { }
                }
                session?.Dispose();
                framePool?.Dispose();
                frameReady?.Dispose();
            }
        }
    }

    private bool TryEnsureWgcDeviceLocked()
    {
        if (_winrtDevice is not null && _d3dDevice != IntPtr.Zero && _d3dContext != IntPtr.Zero)
            return true;

        ReleaseWgcDeviceLocked();
        var hr = D3D11CreateDevice(
            IntPtr.Zero, D3D_DRIVER_TYPE_HARDWARE, IntPtr.Zero,
            D3D11_CREATE_DEVICE_BGRA_SUPPORT, IntPtr.Zero, 0, D3D11_SDK_VERSION,
            out _d3dDevice, out _, out _d3dContext);
        if (hr < 0 || _d3dDevice == IntPtr.Zero || _d3dContext == IntPtr.Zero)
        {
            ReleaseWgcDeviceLocked();
            return false;
        }

        var iidDxgi = IID_IDXGIDevice;
        hr = Marshal.QueryInterface(_d3dDevice, ref iidDxgi, out _dxgiDevice);
        if (hr < 0 || _dxgiDevice == IntPtr.Zero)
        {
            ReleaseWgcDeviceLocked();
            return false;
        }

        hr = CreateDirect3D11DeviceFromDXGIDevice(_dxgiDevice, out _winrtDeviceAbi);
        if (hr < 0 || _winrtDeviceAbi == IntPtr.Zero)
        {
            ReleaseWgcDeviceLocked();
            return false;
        }

        _winrtDevice = MarshalInspectable<IDirect3DDevice>.FromAbi(_winrtDeviceAbi);
        return true;
    }

    private void ReleaseWgcDeviceLocked()
    {
        try { _winrtDevice?.Dispose(); } catch { }
        _winrtDevice = null;
        if (_winrtDeviceAbi != IntPtr.Zero) { Marshal.Release(_winrtDeviceAbi); _winrtDeviceAbi = IntPtr.Zero; }
        if (_dxgiDevice != IntPtr.Zero) { Marshal.Release(_dxgiDevice); _dxgiDevice = IntPtr.Zero; }
        if (_d3dContext != IntPtr.Zero) { Marshal.Release(_d3dContext); _d3dContext = IntPtr.Zero; }
        if (_d3dDevice != IntPtr.Zero) { Marshal.Release(_d3dDevice); _d3dDevice = IntPtr.Zero; }
    }

    private static GraphicsCaptureItem? CreateCaptureItemForWindow(IntPtr hwnd)
    {
        IntPtr factoryPtr = IntPtr.Zero;
        IntPtr itemPtr = IntPtr.Zero;
        try
        {
            var interopIid = IID_IGraphicsCaptureItemInterop;
            var hr = WindowsCreateString("Windows.Graphics.Capture.GraphicsCaptureItem", 44, out var hString);
            if (hr < 0) return null;
            try
            {
                hr = RoGetActivationFactory(hString, ref interopIid, out factoryPtr);
                if (hr < 0 || factoryPtr == IntPtr.Zero) return null;
            }
            finally
            {
                WindowsDeleteString(hString);
            }

            var itemIid = IID_IGraphicsCaptureItem;
            unsafe
            {
                // IGraphicsCaptureItemInterop inherits IUnknown: slot 3 = CreateForWindow(hwnd, riid, out result)
                var vtbl = *(IntPtr**)factoryPtr;
                var createForWindow = (delegate* unmanaged[Stdcall]<IntPtr, IntPtr, Guid*, IntPtr*, int>)vtbl[3];
                hr = createForWindow(factoryPtr, hwnd, &itemIid, &itemPtr);
            }
            if (hr < 0 || itemPtr == IntPtr.Zero) return null;

            return MarshalInspectable<GraphicsCaptureItem>.FromAbi(itemPtr);
        }
        finally
        {
            if (itemPtr != IntPtr.Zero) Marshal.Release(itemPtr);
            if (factoryPtr != IntPtr.Zero) Marshal.Release(factoryPtr);
        }
    }

    private static unsafe Bitmap? CopySurfaceToBitmap(IntPtr d3dDevice, IntPtr d3dContext, IDirect3DSurface surface)
    {
        IntPtr surfaceAbi = IntPtr.Zero;
        IntPtr accessPtr = IntPtr.Zero;
        IntPtr srcTex = IntPtr.Zero;
        IntPtr stagingTex = IntPtr.Zero;
        var mapped = false;

        try
        {
            surfaceAbi = MarshalInspectable<IDirect3DSurface>.FromManaged(surface);
            var accessIid = IID_IDirect3DDxgiInterfaceAccess;
            var hr = Marshal.QueryInterface(surfaceAbi, ref accessIid, out accessPtr);
            if (hr < 0 || accessPtr == IntPtr.Zero) return null;

            // IDirect3DDxgiInterfaceAccess::GetInterface is vtable slot 3
            var texIid = IID_ID3D11Texture2D;
            var accessVtbl = *(IntPtr**)accessPtr;
            var getInterface = (delegate* unmanaged[Stdcall]<IntPtr, Guid*, IntPtr*, int>)accessVtbl[3];
            hr = getInterface(accessPtr, &texIid, &srcTex);
            if (hr < 0 || srcTex == IntPtr.Zero) return null;

            // ID3D11Texture2D::GetDesc is vtable slot 10
            var texVtbl = *(IntPtr**)srcTex;
            var getDesc = (delegate* unmanaged[Stdcall]<IntPtr, D3D11_TEXTURE2D_DESC*, void>)texVtbl[10];
            D3D11_TEXTURE2D_DESC desc;
            getDesc(srcTex, &desc);
            if (desc.Width == 0 || desc.Height == 0) return null;

            desc.Usage = D3D11_USAGE_STAGING;
            desc.BindFlags = 0;
            desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
            desc.MiscFlags = 0;

            // ID3D11Device::CreateTexture2D is vtable slot 5
            var devVtbl = *(IntPtr**)d3dDevice;
            var createTex2D = (delegate* unmanaged[Stdcall]<IntPtr, D3D11_TEXTURE2D_DESC*, IntPtr, IntPtr*, int>)devVtbl[5];
            hr = createTex2D(d3dDevice, &desc, IntPtr.Zero, &stagingTex);
            if (hr < 0 || stagingTex == IntPtr.Zero) return null;

            // ID3D11DeviceContext::CopyResource is vtable slot 47
            var ctxVtbl = *(IntPtr**)d3dContext;
            var copyResource = (delegate* unmanaged[Stdcall]<IntPtr, IntPtr, IntPtr, void>)ctxVtbl[47];
            copyResource(d3dContext, stagingTex, srcTex);

            // ID3D11DeviceContext::Map is vtable slot 14
            D3D11_MAPPED_SUBRESOURCE mapInfo;
            var mapFn = (delegate* unmanaged[Stdcall]<IntPtr, IntPtr, uint, uint, uint, D3D11_MAPPED_SUBRESOURCE*, int>)ctxVtbl[14];
            hr = mapFn(d3dContext, stagingTex, 0, D3D11_MAP_READ, 0, &mapInfo);
            if (hr < 0 || mapInfo.pData == IntPtr.Zero) return null;
            mapped = true;

            var w = (int)desc.Width;
            var h = (int)desc.Height;
            var bmp = new Bitmap(w, h, PixelFormat.Format32bppArgb);
            try
            {
                var bmpData = bmp.LockBits(new Rectangle(0, 0, w, h), ImageLockMode.WriteOnly, PixelFormat.Format32bppArgb);
                try
                {
                    var rowBytes = w * 4;
                    for (var y = 0; y < h; y++)
                    {
                        var srcRow = (byte*)mapInfo.pData + y * mapInfo.RowPitch;
                        var dstRow = (byte*)bmpData.Scan0 + y * bmpData.Stride;
                        Buffer.MemoryCopy(srcRow, dstRow, rowBytes, rowBytes);
                    }
                }
                finally
                {
                    bmp.UnlockBits(bmpData);
                }

                return bmp;
            }
            catch
            {
                bmp.Dispose();
                throw;
            }
        }
        finally
        {
            if (mapped && stagingTex != IntPtr.Zero && d3dContext != IntPtr.Zero)
            {
                // ID3D11DeviceContext::Unmap is vtable slot 15
                var ctxVtbl = *(IntPtr**)d3dContext;
                var unmapFn = (delegate* unmanaged[Stdcall]<IntPtr, IntPtr, uint, void>)ctxVtbl[15];
                unmapFn(d3dContext, stagingTex, 0);
            }
            if (stagingTex != IntPtr.Zero) Marshal.Release(stagingTex);
            if (srcTex != IntPtr.Zero) Marshal.Release(srcTex);
            if (accessPtr != IntPtr.Zero) Marshal.Release(accessPtr);
            if (surfaceAbi != IntPtr.Zero) Marshal.Release(surfaceAbi);
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _cache.Dispose();
        lock (_d3dLock)
        {
            ReleaseWgcDeviceLocked();
        }
    }

    // ---- D3D11 & WinRT Interop Declarations ----

    private const uint D3D_DRIVER_TYPE_HARDWARE = 1;
    private const uint D3D11_CREATE_DEVICE_BGRA_SUPPORT = 0x20;
    private const uint D3D11_SDK_VERSION = 7;
    private const uint D3D11_USAGE_STAGING = 3;
    private const uint D3D11_CPU_ACCESS_READ = 0x20000;
    private const uint D3D11_MAP_READ = 1;

    private static readonly Guid IID_IDXGIDevice = new("54EC77FA-1377-44E6-8C32-88FD5F44C84C");
    private static readonly Guid IID_ID3D11Texture2D = new("6F15AAF2-D208-4E89-9AB4-489535D34F9C");
    private static readonly Guid IID_IDirect3DDxgiInterfaceAccess = new("A9B3D012-3DF2-4EE3-B8D1-8695F457D3C1");
    private static readonly Guid IID_IGraphicsCaptureItemInterop = new("3628E81B-3CAC-4C60-B7F4-23CE0E0C3356");
    private static readonly Guid IID_IGraphicsCaptureItem = new("79C3F95B-31F7-4EC2-A464-632EF5D30760");

    [StructLayout(LayoutKind.Sequential)]
    private struct DXGI_SAMPLE_DESC
    {
        public uint Count;
        public uint Quality;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct D3D11_TEXTURE2D_DESC
    {
        public uint Width;
        public uint Height;
        public uint MipLevels;
        public uint ArraySize;
        public uint Format;
        public DXGI_SAMPLE_DESC SampleDesc;
        public uint Usage;
        public uint BindFlags;
        public uint CPUAccessFlags;
        public uint MiscFlags;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct D3D11_MAPPED_SUBRESOURCE
    {
        public IntPtr pData;
        public uint RowPitch;
        public uint DepthPitch;
    }

    [DllImport("d3d11.dll")]
    private static extern int D3D11CreateDevice(
        IntPtr pAdapter,
        uint driverType,
        IntPtr software,
        uint flags,
        IntPtr pFeatureLevels,
        uint featureLevels,
        uint sdkVersion,
        out IntPtr ppDevice,
        out uint pFeatureLevel,
        out IntPtr ppImmediateContext);

    [DllImport("d3d11.dll")]
    private static extern int CreateDirect3D11DeviceFromDXGIDevice(IntPtr dxgiDevice, out IntPtr graphicsDevice);

    [DllImport("combase.dll", CharSet = CharSet.Unicode)]
    private static extern int WindowsCreateString(string sourceString, uint length, out IntPtr hstring);

    [DllImport("combase.dll")]
    private static extern int WindowsDeleteString(IntPtr hstring);

    [DllImport("combase.dll")]
    private static extern int RoGetActivationFactory(IntPtr activatableClassId, ref Guid iid, out IntPtr factory);
}
