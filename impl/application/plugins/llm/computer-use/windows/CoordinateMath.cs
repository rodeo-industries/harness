using System.Globalization;
using System.Security.Cryptography;

namespace CordisComputerUse;

/// <summary>
/// Pure, OS-independent coordinate translation, blank-frame detection, UIPI integrity comparison,
/// launch_app validation, Windows-fatal shortcut guard, and flat-set driver policy lookup.
/// Linked directly into CordisComputerUse.Tests so every invariant is unit-testable on any OS.
/// </summary>
public static class CoordinateMath
{
    public const int SecurityMandatoryUntrustedRid = 0x0000;
    public const int SecurityMandatoryLowRid = 0x1000;
    public const int SecurityMandatoryMediumRid = 0x2000;
    public const int SecurityMandatoryMediumPlusRid = 0x2100;
    public const int SecurityMandatoryHighRid = 0x3000;
    public const int SecurityMandatorySystemRid = 0x4000;
    public const int SecurityMandatoryProtectedProcessRid = 0x5000;

    public static (double PhysX, double PhysY) ImageToPhysical(
        double imageX, double imageY, int imageWidth, int imageHeight, RectDto capturePhysBounds)
    {
        if (imageWidth <= 0 || imageHeight <= 0)
            throw new ArgumentOutOfRangeException(nameof(imageWidth), "Image dimensions must be positive.");
        if (capturePhysBounds.W <= 0 || capturePhysBounds.H <= 0)
            throw new ArgumentOutOfRangeException(nameof(capturePhysBounds), "Capture bounds must be positive.");

        var clampedX = Math.Clamp(imageX, 0.0, imageWidth - 1.0);
        var clampedY = Math.Clamp(imageY, 0.0, imageHeight - 1.0);
        var physX = capturePhysBounds.X + (clampedX + 0.5) * ((double)capturePhysBounds.W / imageWidth);
        var physY = capturePhysBounds.Y + (clampedY + 0.5) * ((double)capturePhysBounds.H / imageHeight);
        return (physX, physY);
    }

    public static (int VirtualX, int VirtualY) PhysicalToVirtualDesktop(double physX, double physY, RectDto virtualScreen)
    {
        if (virtualScreen.W <= 1 || virtualScreen.H <= 1)
            throw new ArgumentOutOfRangeException(nameof(virtualScreen), "Virtual screen dimensions must be > 1.");

        var normX = (physX - virtualScreen.X) * 65535.0 / (virtualScreen.W - 1.0);
        var normY = (physY - virtualScreen.Y) * 65535.0 / (virtualScreen.H - 1.0);
        return (
            Math.Clamp((int)Math.Round(normX, MidpointRounding.AwayFromZero), 0, 65535),
            Math.Clamp((int)Math.Round(normY, MidpointRounding.AwayFromZero), 0, 65535)
        );
    }

    public static (double PhysX, double PhysY, int VirtualX, int VirtualY) ImageToVirtualDesktop(
        double imageX, double imageY, int imageWidth, int imageHeight, RectDto capturePhysBounds, RectDto virtualScreen)
    {
        var (px, py) = ImageToPhysical(imageX, imageY, imageWidth, imageHeight, capturePhysBounds);
        var (vx, vy) = PhysicalToVirtualDesktop(px, py, virtualScreen);
        return (px, py, vx, vy);
    }

    public static (RectDto SourcePixelRect, RectDto SubPhysicalBounds) ComputeZoomMapping(
        int x1, int y1, int x2, int y2,
        int imageWidth, int imageHeight, int originalWidth, int originalHeight, RectDto parentPhysBounds)
    {
        if (imageWidth <= 0 || imageHeight <= 0 || originalWidth <= 0 || originalHeight <= 0)
            throw new ArgumentOutOfRangeException(nameof(imageWidth), "Image dimensions must be positive.");

        var left = Math.Clamp(Math.Min(x1, x2), 0, imageWidth - 1);
        var top = Math.Clamp(Math.Min(y1, y2), 0, imageHeight - 1);
        var right = Math.Clamp(Math.Max(x1, x2), left + 1, imageWidth);
        var bottom = Math.Clamp(Math.Max(y1, y2), top + 1, imageHeight);

        var scaleX = (double)originalWidth / imageWidth;
        var scaleY = (double)originalHeight / imageHeight;
        var srcX = Math.Clamp((int)Math.Floor(left * scaleX), 0, originalWidth - 1);
        var srcY = Math.Clamp((int)Math.Floor(top * scaleY), 0, originalHeight - 1);
        var srcRight = Math.Clamp((int)Math.Ceiling(right * scaleX), srcX + 1, originalWidth);
        var srcBottom = Math.Clamp((int)Math.Ceiling(bottom * scaleY), srcY + 1, originalHeight);
        var srcRect = new RectDto(srcX, srcY, srcRight - srcX, srcBottom - srcY);

        var physScaleX = (double)parentPhysBounds.W / originalWidth;
        var physScaleY = (double)parentPhysBounds.H / originalHeight;
        var subPhys = new RectDto(
            parentPhysBounds.X + (int)Math.Round(srcRect.X * physScaleX),
            parentPhysBounds.Y + (int)Math.Round(srcRect.Y * physScaleY),
            Math.Max(1, (int)Math.Round(srcRect.W * physScaleX)),
            Math.Max(1, (int)Math.Round(srcRect.H * physScaleY)));
        return (srcRect, subPhys);
    }

    public static (int OutWidth, int OutHeight) ComputeScaledDimensions(
        int srcWidth, int srcHeight, int maxEdge, bool allowUpscale = false)
    {
        if (srcWidth <= 0 || srcHeight <= 0)
            throw new ArgumentOutOfRangeException(nameof(srcWidth), "Source dimensions must be positive.");
        var clampedMax = Math.Clamp(maxEdge, 64, 4096);
        var longest = Math.Max(srcWidth, srcHeight);
        if (!allowUpscale && longest <= clampedMax) return (srcWidth, srcHeight);
        var ratio = (double)clampedMax / longest;
        return (Math.Max(1, (int)Math.Round(srcWidth * ratio)), Math.Max(1, (int)Math.Round(srcHeight * ratio)));
    }

    public static RectDto? IntersectRect(RectDto a, RectDto b)
    {
        var x1 = Math.Max(a.X, b.X);
        var y1 = Math.Max(a.Y, b.Y);
        var x2 = Math.Min(a.Right, b.Right);
        var y2 = Math.Min(a.Bottom, b.Bottom);
        return (x2 <= x1 || y2 <= y1) ? null : new RectDto(x1, y1, x2 - x1, y2 - y1);
    }

    /// <summary>
    /// Compute the crop rectangle inside a PrintWindow bitmap (sized to GetWindowRect) that aligns
    /// pixel (0, 0) with the visible DWMWA_EXTENDED_FRAME_BOUNDS rectangle.
    /// Returns null if the rectangles already align or inputs are empty.
    /// </summary>
    public static RectDto? ComputeDwmCropRect(RectDto windowRect, RectDto extendedFrameBounds)
    {
        if (windowRect.IsEmpty || extendedFrameBounds.IsEmpty)
            return null;

        var offsetX = Math.Clamp(extendedFrameBounds.X - windowRect.X, 0, Math.Max(0, windowRect.W - 1));
        var offsetY = Math.Clamp(extendedFrameBounds.Y - windowRect.Y, 0, Math.Max(0, windowRect.H - 1));
        var cropW = Math.Min(extendedFrameBounds.W, windowRect.W - offsetX);
        var cropH = Math.Min(extendedFrameBounds.H, windowRect.H - offsetY);

        if (cropW <= 0 || cropH <= 0)
            return null;
        if (offsetX == 0 && offsetY == 0 && cropW == windowRect.W && cropH == windowRect.H)
            return null;

        return new RectDto(offsetX, offsetY, cropW, cropH);
    }

    public static bool IsBlankFrame(ReadOnlySpan<byte> bgraPixels, int width, int height, int stride, double minStdDev = 1.5)
    {
        if (width <= 0 || height <= 0 || stride < width * 4 || bgraPixels.Length < (height - 1) * stride + width * 4)
            return true;

        var stepX = Math.Max(1, width / 32);
        var stepY = Math.Max(1, height / 32);
        long count = 0;
        double sum = 0, sumSq = 0;
        var allZeroRgb = true;

        for (var y = 0; y < height; y += stepY)
        {
            var rowOffset = y * stride;
            for (var x = 0; x < width; x += stepX)
            {
                var idx = rowOffset + x * 4;
                byte b = bgraPixels[idx], g = bgraPixels[idx + 1], r = bgraPixels[idx + 2];
                if (r != 0 || g != 0 || b != 0) allZeroRgb = false;
                var luma = 0.299 * r + 0.587 * g + 0.114 * b;
                sum += luma;
                sumSq += luma * luma;
                count++;
            }
        }
        if (count == 0 || allZeroRgb) return true;
        var mean = sum / count;
        return Math.Sqrt(Math.Max(0.0, (sumSq / count) - (mean * mean))) < minStdDev;
    }

    public static bool IsUipiBlocked(int selfIntegrityRid, int targetIntegrityRid) =>
        targetIntegrityRid > 0 && selfIntegrityRid > 0 && targetIntegrityRid > selfIntegrityRid;

    public static string IntegrityLevelName(int rid) => rid switch
    {
        <= 0 => "unknown",
        < SecurityMandatoryLowRid => "untrusted",
        < SecurityMandatoryMediumRid => "low",
        < SecurityMandatoryHighRid => "medium",
        < SecurityMandatorySystemRid => "high",
        < SecurityMandatoryProtectedProcessRid => "system",
        _ => "protected"
    };

    public static bool IsElevatedIntegrity(int rid) => rid >= SecurityMandatoryHighRid;

    // ---- Per-Launch Boot Tag & Snapshot/Frame Identifier Helpers ----

    public static readonly string ProcessBootTag = GenerateBootTag();

    public static string GenerateBootTag() =>
        Convert.ToHexString(RandomNumberGenerator.GetBytes(2)).ToLowerInvariant();

    public static string FormatSnapshotId(string bootTag, long sequence) => $"s{bootTag}_{sequence}";
    public static string FormatSnapshotRef(string snapshotId, int elementIndex) => $"@{snapshotId}:e{elementIndex}";
    public static string FormatFrameId(string bootTag, long sequence) => $"f{bootTag}_{sequence}";

    public static bool TryParseSnapshotRef(string? refStr, out string snapshotId, out long sequence, out int elementIndex)
    {
        snapshotId = string.Empty; sequence = 0; elementIndex = 0;
        if (string.IsNullOrWhiteSpace(refStr)) return false;
        var s = refStr.Trim();
        if (!s.StartsWith("@s", StringComparison.Ordinal)) return false;
        var colon = s.IndexOf(":e", StringComparison.Ordinal);
        if (colon < 3) return false;

        var body = s.AsSpan(2, colon - 2);
        var elemPart = s.AsSpan(colon + 2);
        if (!int.TryParse(elemPart, NumberStyles.None, CultureInfo.InvariantCulture, out elementIndex) || elementIndex <= 0)
            return false;

        var underscore = body.LastIndexOf('_');
        if (underscore >= 0)
        {
            var tagPart = body[..underscore];
            var seqPart = body[(underscore + 1)..];
            if (tagPart.IsEmpty || seqPart.IsEmpty) return false;
            foreach (var c in tagPart)
                if (!char.IsAsciiLetterOrDigit(c) && c != '-') return false;
            if (!long.TryParse(seqPart, NumberStyles.None, CultureInfo.InvariantCulture, out sequence) || sequence <= 0)
                return false;
        }
        else if (!long.TryParse(body, NumberStyles.None, CultureInfo.InvariantCulture, out sequence) || sequence <= 0)
        {
            return false;
        }

        snapshotId = s[1..colon];
        return true;
    }

    public static bool TryParseSnapshotRef(string? refStr, out long epoch, out int elementIndex) =>
        TryParseSnapshotRef(refStr, out _, out epoch, out elementIndex);

    // ---- LaunchApp Specification Validation & Normalization ----

    public sealed record ValidatedLaunchSpec(
        string NormalizedSpec,
        string ExeBasename,
        string AppNameCandidate,
        bool IsRootedPath);

    public static string GetWindowsFileName(string path)
    {
        if (string.IsNullOrWhiteSpace(path)) return string.Empty;
        var trimmed = path.Trim();
        var lastSep = Math.Max(trimmed.LastIndexOf('\\'), trimmed.LastIndexOf('/'));
        return lastSep >= 0 ? trimmed[(lastSep + 1)..] : trimmed;
    }

    public static bool TryValidateLaunchAppSpec(string? rawAppSpec, out ValidatedLaunchSpec? spec, out string? error)
    {
        spec = null; error = null;
        if (string.IsNullOrWhiteSpace(rawAppSpec)) { error = "launch_app requires a non-empty app name or executable path."; return false; }

        var trimmed = rawAppSpec.Trim();
        foreach (var ch in trimmed)
        {
            if (char.IsControl(ch) || ch is '"' or '\'' or '&' or '|' or ';' or '<' or '>' or '`' or '*' or '?')
            { error = $"Invalid character in launch_app target '{trimmed}'."; return false; }
        }
        if (trimmed.StartsWith("\\\\", StringComparison.Ordinal) || trimmed.StartsWith("//", StringComparison.Ordinal))
        { error = $"UNC or network paths are blocked in launch_app: '{trimmed}'."; return false; }
        if (trimmed.Contains("://", StringComparison.Ordinal))
        { error = $"URIs are blocked in launch_app: '{trimmed}'."; return false; }

        var firstColon = trimmed.IndexOf(':');
        var isRooted = false;
        if (firstColon >= 0)
        {
            var validDrive = firstColon == 1 && char.IsAsciiLetter(trimmed[0]) && trimmed.Length >= 3
                && (trimmed[2] == '\\' || trimmed[2] == '/') && trimmed.IndexOf(':', 2) < 0;
            if (!validDrive) { error = $"URI schemes and non-standard colons are blocked in launch_app: '{trimmed}'."; return false; }
            isRooted = true;
        }
        if ((trimmed.Contains('\\') || trimmed.Contains('/')) && !isRooted)
        { error = $"Relative paths with directory separators are blocked in launch_app: '{trimmed}'."; return false; }
        if (isRooted && trimmed[3..].Split(new[] { '\\', '/' }, StringSplitOptions.None).Any(seg => seg is "." or ".."))
        { error = $"Path traversal segments are blocked in launch_app: '{trimmed}'."; return false; }

        var fileName = GetWindowsFileName(trimmed);
        if (string.IsNullOrWhiteSpace(fileName) || fileName is "." or "..")
        { error = $"launch_app target does not specify an executable filename: '{trimmed}'."; return false; }
        if (fileName.EndsWith('.') || fileName.EndsWith(' '))
        { error = $"Executable filename must not end with a dot or space: '{trimmed}'."; return false; }

        var lastDot = fileName.LastIndexOf('.');
        string normalizedSpec, exeBasename;
        if (lastDot >= 0)
        {
            var ext = fileName[lastDot..];
            if (!ext.Equals(".exe", StringComparison.OrdinalIgnoreCase))
            { error = $"Only .exe executables may be launched (blocked extension '{ext}' in '{trimmed}')."; return false; }
            if (lastDot == 0)
            { error = $"Executable filename is empty before '.exe': '{trimmed}'."; return false; }
            normalizedSpec = trimmed;
            exeBasename = fileName;
        }
        else
        {
            normalizedSpec = trimmed + ".exe";
            exeBasename = fileName + ".exe";
        }

        spec = new ValidatedLaunchSpec(normalizedSpec, exeBasename.ToLowerInvariant(), exeBasename[..^4], isRooted);
        return true;
    }

    public static bool TryParseWindowId(string? windowId, out long hwndValue)
    {
        hwndValue = 0;
        if (string.IsNullOrWhiteSpace(windowId)) return false;
        var s = windowId.Trim();
        if (s.StartsWith("0x", StringComparison.OrdinalIgnoreCase))
            return long.TryParse(s.AsSpan(2), NumberStyles.HexNumber, CultureInfo.InvariantCulture, out hwndValue) && hwndValue != 0;
        return long.TryParse(s, NumberStyles.Integer, CultureInfo.InvariantCulture, out hwndValue) && hwndValue != 0;
    }

    public static double RectCenterDrift(RectDto original, RectDto current)
    {
        var dx = (current.X + current.W / 2.0) - (original.X + original.W / 2.0);
        var dy = (current.Y + current.H / 2.0) - (original.Y + original.H / 2.0);
        return Math.Sqrt(dx * dx + dy * dy);
    }

    // ---- Defense-in-Depth Windows-Fatal Shortcut Check on Structured {modifiers, key} ----

    public static (bool Allowed, string? Reason) CheckOsFatalShortcut(
        HashSet<string> modifiers,
        string key,
        bool isSelfTarget = false)
    {
        var normalizedMods = new HashSet<string>(
            modifiers.Select(m => m.Trim().ToLowerInvariant()),
            StringComparer.Ordinal);
        var normKey = key.Trim().ToLowerInvariant();

        bool HasSubset(params string[] required) =>
            new HashSet<string>(required, StringComparer.Ordinal).IsSubsetOf(normalizedMods);

        if (HasSubset("meta") && normKey is "l" or "r" or "x")
            return (false, $"Windows system shortcut (Win+{normKey.ToUpperInvariant()}) is blocked.");
        if (HasSubset("ctrl", "alt") && normKey == "delete")
            return (false, "Ctrl+Alt+Delete security attention sequence is blocked.");
        if (HasSubset("ctrl", "shift") && normKey == "escape")
            return (false, "Task Manager shortcut (Ctrl+Shift+Esc) is blocked.");
        if (HasSubset("ctrl", "meta") && normKey == "q")
            return (false, "Lock screen shortcut (Ctrl+Meta+Q) is blocked.");
        if (HasSubset("meta", "shift") && normKey == "q")
            return (false, "Logout shortcut (Shift+Meta+Q) is blocked.");
        if (HasSubset("alt", "meta") && normKey == "escape")
            return (false, "Force Quit shortcut (Alt+Meta+Escape) is blocked.");
        if (isSelfTarget && ((HasSubset("alt") && normKey == "f4") || (HasSubset("meta") && normKey == "q")))
            return (false, "Quitting Cordis via keyboard shortcut is blocked.");
        return (true, null);
    }

    // ---- Flat Set Driver Policy Lookup (Configured by Clojure policy.clj) ----

    public static readonly string[] InitialSelfAppIds =
    {
        "cordis.exe", "cordiscomputeruse.exe",
        "co.cordis.desktop", "co.cordis.desktop.computer-use",
        "org.cordis.chat", "org.cordis.chat.dev"
    };

    public sealed class DriverPolicy
    {
        private readonly object _lock = new();
        private HashSet<string> _deniedIds = new(StringComparer.OrdinalIgnoreCase);
        private HashSet<string> _deniedNames = new(StringComparer.OrdinalIgnoreCase);
        private HashSet<string> _allowlist = new(StringComparer.OrdinalIgnoreCase);
        private HashSet<string> _selfIds = new(InitialSelfAppIds, StringComparer.OrdinalIgnoreCase);
        private HashSet<int> _selfPids;

        public DriverPolicy(int currentPid, int? parentPid = null)
        {
            _selfPids = new HashSet<int> { currentPid };
            if (parentPid is > 0) _selfPids.Add(parentPid.Value);
        }

        public bool Configure(
            IEnumerable<string>? deniedIds,
            IEnumerable<string>? deniedNames,
            IEnumerable<string>? allowlist,
            IEnumerable<string>? selfIds,
            IEnumerable<int>? selfPids,
            int currentPid,
            int? parentPid)
        {
            lock (_lock)
            {
                var changed = false;

                if (deniedIds is not null)
                {
                    var next = NormalizeSet(deniedIds);
                    if (!_deniedIds.SetEquals(next)) { _deniedIds = next; changed = true; }
                }
                if (deniedNames is not null)
                {
                    var next = NormalizeSet(deniedNames);
                    if (!_deniedNames.SetEquals(next)) { _deniedNames = next; changed = true; }
                }
                if (allowlist is not null)
                {
                    var next = NormalizeSet(allowlist);
                    if (!_allowlist.SetEquals(next)) { _allowlist = next; changed = true; }
                }
                if (selfIds is not null)
                {
                    var next = new HashSet<string>(InitialSelfAppIds, StringComparer.OrdinalIgnoreCase);
                    foreach (var s in selfIds)
                    {
                        var norm = s.Trim().ToLowerInvariant();
                        if (norm.Length > 0) next.Add(norm);
                    }
                    if (!_selfIds.SetEquals(next)) { _selfIds = next; changed = true; }
                }
                if (selfPids is not null)
                {
                    var pids = new HashSet<int> { currentPid };
                    if (parentPid is > 0) pids.Add(parentPid.Value);
                    foreach (var p in selfPids) if (p > 0) pids.Add(p);
                    if (!_selfPids.SetEquals(pids)) { _selfPids = pids; changed = true; }
                }
                else
                {
                    if (_selfPids.Add(currentPid)) changed = true;
                    if (parentPid is > 0 && _selfPids.Add(parentPid.Value)) changed = true;
                }

                return changed;
            }
        }

        public (int DeniedCount, int AllowlistCount) Counts
        {
            get { lock (_lock) { return (_deniedIds.Count + _deniedNames.Count, _allowlist.Count); } }
        }

        public bool IsSelfTarget(int pid, string? appId, string? appName)
        {
            lock (_lock)
            {
                return (pid > 0 && _selfPids.Contains(pid)) || MatchesAny(_selfIds, appId, appName);
            }
        }

        public (bool Allowed, string? Reason) Evaluate(int pid, string? appId, string? appName, bool mutating) =>
            EvaluateCandidates(pid, new[] { appId }, new[] { appName }, mutating);

        public (bool Allowed, string? Reason) EvaluateCandidates(
            int pid, IEnumerable<string?> appIds, IEnumerable<string?> appNames, bool mutating)
        {
            var idList = appIds.Where(s => !string.IsNullOrWhiteSpace(s)).Select(s => s!.Trim()).ToArray();
            var nameList = appNames.Where(s => !string.IsNullOrWhiteSpace(s)).Select(s => s!.Trim()).ToArray();
            var all = idList.Concat(nameList).ToArray();
            var label = nameList.FirstOrDefault() ?? idList.FirstOrDefault() ?? "unknown";

            lock (_lock)
            {
                var isSelf = (pid > 0 && _selfPids.Contains(pid)) || MatchesAny(_selfIds, all);
                if (mutating && isSelf)
                    return (false, "Mutating computer-use input targeting Cordis itself is blocked.");
                if (MatchesAny(_deniedIds, all) || (nameList.Length > 0 && MatchesAny(_deniedNames, nameList)))
                    return (false, $"Target app '{label}' is blocked by the sensitive-app denylist.");
                if (_allowlist.Count > 0 && !MatchesAny(_allowlist, all))
                    return (false, $"Target app '{label}' is not in the configured app allowlist.");
                return (true, null);
            }
        }

        public bool ShouldRedactInDisplayCapture(int pid, string? appId, string? appName) =>
            !Evaluate(pid, appId, appName, mutating: false).Allowed;

        private static HashSet<string> NormalizeSet(IEnumerable<string> items)
        {
            var set = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (var raw in items)
            {
                var norm = raw?.Trim().ToLowerInvariant();
                if (!string.IsNullOrEmpty(norm)) set.Add(norm);
            }
            return set;
        }

        private static bool MatchesAny(IEnumerable<string> patterns, params string?[] candidates)
        {
            foreach (var pat in patterns)
            {
                var wildcard = pat.EndsWith('*');
                var prefix = wildcard ? pat[..^1] : pat;
                foreach (var cand in candidates)
                {
                    if (string.IsNullOrWhiteSpace(cand)) continue;
                    var v = cand.Trim();
                    if (wildcard ? v.StartsWith(prefix, StringComparison.OrdinalIgnoreCase)
                                 : string.Equals(pat, v, StringComparison.OrdinalIgnoreCase))
                        return true;
                }
            }
            return false;
        }
    }
}
