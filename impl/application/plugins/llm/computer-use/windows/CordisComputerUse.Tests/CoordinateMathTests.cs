using CordisComputerUse;
using Xunit;

namespace CordisComputerUse.Tests;

public sealed class CoordinateMathTests
{
    [Fact]
    public void ImageToPhysical_MapsCenterPixelAccurately_ForScaledHighDpiWindow()
    {
        // 150% DPI window: 1920x1200 physical pixels downscaled to 1280x800 image pixels
        var physBounds = new RectDto(200, 100, 1920, 1200);
        var (px, py) = CoordinateMath.ImageToPhysical(640, 400, 1280, 800, physBounds);

        // (640 + 0.5) * (1920 / 1280) = 640.5 * 1.5 = 960.75 -> 200 + 960.75 = 1160.75
        Assert.Equal(1160.75, px, precision: 4);
        // (400 + 0.5) * (1200 / 800) = 400.5 * 1.5 = 600.75 -> 100 + 600.75 = 700.75
        Assert.Equal(700.75, py, precision: 4);
    }

    [Fact]
    public void PhysicalToVirtualDesktop_HandlesNegativeSecondaryMonitorAndMixedDpi()
    {
        // Secondary 100% 1920x1080 monitor placed to the LEFT of a 150% 2560x1440 primary monitor:
        // SM_XVIRTUALSCREEN = -1920, SM_YVIRTUALSCREEN = 0, SM_CXVIRTUALSCREEN = 4480, SM_CYVIRTUALSCREEN = 1440
        var virtualScreen = new RectDto(-1920, 0, 4480, 1440);

        // Top-left corner of left secondary monitor (-1920, 0) -> (0, 0)
        var (vxLeft, vyTop) = CoordinateMath.PhysicalToVirtualDesktop(-1920, 0, virtualScreen);
        Assert.Equal(0, vxLeft);
        Assert.Equal(0, vyTop);

        // Bottom-right corner of primary monitor (2559, 1439) -> (65535, 65535)
        var (vxRight, vyBottom) = CoordinateMath.PhysicalToVirtualDesktop(2559, 1439, virtualScreen);
        Assert.Equal(65535, vxRight);
        Assert.Equal(65535, vyBottom);

        // Origin of primary monitor (0, 0) should land at 1920 / 4479 * 65535 = ~28093
        var (vxOrigin, vyOrigin) = CoordinateMath.PhysicalToVirtualDesktop(0, 0, virtualScreen);
        var expectedOriginX = (int)Math.Round(1920.0 * 65535.0 / 4479.0, MidpointRounding.AwayFromZero);
        Assert.Equal(expectedOriginX, vxOrigin);
        Assert.Equal(0, vyOrigin);

        // Click on negative-X secondary monitor (-960, 540)
        var (vxMidLeft, vyMidLeft) = CoordinateMath.PhysicalToVirtualDesktop(-960, 540, virtualScreen);
        Assert.InRange(vxMidLeft, 14000, 14100);
        Assert.InRange(vyMidLeft, 24500, 24650);
    }

    [Fact]
    public void PhysicalToVirtualDesktop_HandlesNegativeTopMonitor()
    {
        // Secondary monitor stacked ABOVE primary monitor (negative Y)
        var virtualScreen = new RectDto(0, -1080, 2560, 2520);
        var (vx, vy) = CoordinateMath.PhysicalToVirtualDesktop(1280, -540, virtualScreen);

        var expectedX = (int)Math.Round(1280.0 * 65535.0 / 2559.0, MidpointRounding.AwayFromZero);
        var expectedY = (int)Math.Round(540.0 * 65535.0 / 2519.0, MidpointRounding.AwayFromZero);
        Assert.Equal(expectedX, vx);
        Assert.Equal(expectedY, vy);
    }

    [Fact]
    public void ImageToVirtualDesktop_EndToEndMixedDpiPipeline()
    {
        // Window on negative-X left monitor (-1600, 120, 1200, 800) scaled to 1200x800 (1:1)
        var winBounds = new RectDto(-1600, 120, 1200, 800);
        var virtualScreen = new RectDto(-1920, 0, 4480, 1440);

        var (px, py, vx, vy) = CoordinateMath.ImageToVirtualDesktop(600, 400, 1200, 800, winBounds, virtualScreen);
        Assert.Equal(-999.5, px, precision: 4);
        Assert.Equal(520.5, py, precision: 4);
        Assert.InRange(vx, 13400, 13550);
        Assert.InRange(vy, 23650, 23750);
    }

    [Fact]
    public void ComputeZoomMapping_PreservesExactPhysicalCoordinatesForZoomedClicks()
    {
        // Original 2560x1440 display at (0,0), downscaled to 1280x720
        var displayBounds = new RectDto(0, 0, 2560, 1440);
        // Zoom into [200..400, 100..200] in 1280x720 space
        var (srcRect, subPhys) = CoordinateMath.ComputeZoomMapping(
            200, 100, 400, 200,
            imageWidth: 1280, imageHeight: 720,
            originalWidth: 2560, originalHeight: 1440,
            parentPhysBounds: displayBounds);

        Assert.Equal(new RectDto(400, 200, 400, 200), srcRect);
        Assert.Equal(new RectDto(400, 200, 400, 200), subPhys);

        // Zoomed bitmap (400x200) upscaled to 1024x512; clicking center (512, 256) in zoomed frame
        // should land near center of [400..800, 200..400] = (600, 300) physical
        var (px, py) = CoordinateMath.ImageToPhysical(512, 256, 1024, 512, subPhys);
        Assert.InRange(px, 599.0, 601.0);
        Assert.InRange(py, 299.0, 301.0);
    }

    [Fact]
    public void IsBlankFrame_DetectsSolidBlackAndSolidWhiteFrames()
    {
        const int w = 128, h = 128, stride = w * 4;
        var black = new byte[stride * h];
        Assert.True(CoordinateMath.IsBlankFrame(black, w, h, stride));

        var solidWhite = new byte[stride * h];
        Array.Fill(solidWhite, (byte)255);
        Assert.True(CoordinateMath.IsBlankFrame(solidWhite, w, h, stride));

        var solidGray = new byte[stride * h];
        Array.Fill(solidGray, (byte)128);
        Assert.True(CoordinateMath.IsBlankFrame(solidGray, w, h, stride));
    }

    [Fact]
    public void IsBlankFrame_AcceptsRealRenderedContentWithVariance()
    {
        const int w = 128, h = 128, stride = w * 4;
        var frame = new byte[stride * h];
        for (var y = 0; y < h; y++)
        {
            for (var x = 0; x < w; x++)
            {
                var idx = y * stride + x * 4;
                // Simulate title bar + white content + dark button
                byte luma = y < 24 ? (byte)30 : (x > 40 && x < 90 && y > 50 && y < 80 ? (byte)50 : (byte)245);
                frame[idx] = luma;
                frame[idx + 1] = luma;
                frame[idx + 2] = luma;
                frame[idx + 3] = 255;
            }
        }

        Assert.False(CoordinateMath.IsBlankFrame(frame, w, h, stride));
    }

    [Fact]
    public void UipiIntegrityComparison_DetectsElevatedTargets()
    {
        var medium = CoordinateMath.SecurityMandatoryMediumRid;
        var high = CoordinateMath.SecurityMandatoryHighRid;
        var system = CoordinateMath.SecurityMandatorySystemRid;
        var low = CoordinateMath.SecurityMandatoryLowRid;

        Assert.True(CoordinateMath.IsUipiBlocked(medium, high));
        Assert.True(CoordinateMath.IsUipiBlocked(medium, system));
        Assert.False(CoordinateMath.IsUipiBlocked(medium, medium));
        Assert.False(CoordinateMath.IsUipiBlocked(medium, low));
        Assert.False(CoordinateMath.IsUipiBlocked(high, high));
        Assert.True(CoordinateMath.IsUipiBlocked(high, system));

        Assert.Equal("medium", CoordinateMath.IntegrityLevelName(medium));
        Assert.Equal("high", CoordinateMath.IntegrityLevelName(high));
        Assert.Equal("system", CoordinateMath.IntegrityLevelName(system));
        Assert.False(CoordinateMath.IsElevatedIntegrity(medium));
        Assert.True(CoordinateMath.IsElevatedIntegrity(high));
    }

    [Fact]
    public void SnapshotRefAndWindowIdParsing_HandlesValidAndMalformedInputs()
    {
        Assert.True(CoordinateMath.TryParseSnapshotRef("@s17:e4", out var legacySnapId, out var epoch, out var idx));
        Assert.Equal("s17", legacySnapId);
        Assert.Equal(17, epoch);
        Assert.Equal(4, idx);

        // Boot-tagged snapshot & frame IDs
        var bootTag = CoordinateMath.ProcessBootTag;
        Assert.Equal(4, bootTag.Length);
        Assert.Matches("^[0-9a-f]{4}$", bootTag);

        var snapId = CoordinateMath.FormatSnapshotId(bootTag, 3);
        Assert.Equal($"s{bootTag}_3", snapId);
        var snapRef = CoordinateMath.FormatSnapshotRef(snapId, 12);
        Assert.Equal($"@s{bootTag}_3:e12", snapRef);

        Assert.True(CoordinateMath.TryParseSnapshotRef(snapRef, out var parsedSnapId, out var parsedSeq, out var parsedElem));
        Assert.Equal(snapId, parsedSnapId);
        Assert.Equal(3, parsedSeq);
        Assert.Equal(12, parsedElem);

        // Refs from a different helper boot parse to a distinct snapshotId (preventing cross-restart aliasing)
        var otherBootRef = "@sffff_3:e12";
        Assert.True(CoordinateMath.TryParseSnapshotRef(otherBootRef, out var otherSnapId, out _, out _));
        if (bootTag != "ffff")
            Assert.NotEqual(snapId, otherSnapId);

        var frameId = CoordinateMath.FormatFrameId(bootTag, 5);
        Assert.Equal($"f{bootTag}_5", frameId);
        Assert.Matches("^f[0-9a-f]{4}_5$", frameId);

        Assert.False(CoordinateMath.TryParseSnapshotRef("s17:e4", out _, out _));
        Assert.False(CoordinateMath.TryParseSnapshotRef("@s0:e1", out _, out _));
        Assert.False(CoordinateMath.TryParseSnapshotRef("@s1:e", out _, out _));
        Assert.False(CoordinateMath.TryParseSnapshotRef("@s_1:e1", out _, out _));
        Assert.False(CoordinateMath.TryParseSnapshotRef("@sabcd_0:e1", out _, out _));
        Assert.False(CoordinateMath.TryParseSnapshotRef("@sabcd_:e1", out _, out _));

        Assert.True(CoordinateMath.TryParseWindowId("123456", out var decHwnd));
        Assert.Equal(123456L, decHwnd);
        Assert.True(CoordinateMath.TryParseWindowId("0x1E240", out var hexHwnd));
        Assert.Equal(123456L, hexHwnd);
        Assert.False(CoordinateMath.TryParseWindowId("0", out _));
        Assert.False(CoordinateMath.TryParseWindowId("not-a-hwnd", out _));
    }

    [Fact]
    public void IntersectRect_ComputesOverlapForDisplayRedaction()
    {
        var monitor = new RectDto(-1920, 0, 1920, 1080);
        var passwordManager = new RectDto(-200, 100, 600, 400); // straddles across monitor edge
        var overlap = CoordinateMath.IntersectRect(monitor, passwordManager);
        Assert.Equal(new RectDto(-200, 100, 200, 400), overlap);

        var otherMonitorWin = new RectDto(100, 100, 500, 400);
        Assert.Null(CoordinateMath.IntersectRect(monitor, otherMonitorWin));
    }

    [Fact]
    public void ComputeDwmCropRect_ComputesInvisibleBorderOffsetsAndHandlesAlignedWindows()
    {
        // Standard Windows 10/11 window with 7px invisible DWM border on left, right, and bottom
        var rawWinRect = new RectDto(93, 100, 814, 607);
        var dwmBounds = new RectDto(100, 100, 800, 600);
        var crop = CoordinateMath.ComputeDwmCropRect(rawWinRect, dwmBounds);
        Assert.Equal(new RectDto(7, 0, 800, 600), crop);

        // Negative-X secondary monitor window with top and left invisible DWM borders
        var negRaw = new RectDto(-1608, 46, 1216, 812);
        var negDwm = new RectDto(-1600, 50, 1200, 800);
        Assert.Equal(new RectDto(8, 4, 1200, 800), CoordinateMath.ComputeDwmCropRect(negRaw, negDwm));

        // Already-aligned borderless/maximized window needs no crop
        Assert.Null(CoordinateMath.ComputeDwmCropRect(dwmBounds, dwmBounds));

        // Empty bounds return null safely
        Assert.Null(CoordinateMath.ComputeDwmCropRect(new RectDto(0, 0, 0, 0), dwmBounds));
        Assert.Null(CoordinateMath.ComputeDwmCropRect(rawWinRect, new RectDto(0, 0, 0, 0)));
    }
}
