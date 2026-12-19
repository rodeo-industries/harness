using System.Diagnostics;
using System.Globalization;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows.Forms;

namespace CordisComputerUse;

public sealed record DisplayInfo(
    string DisplayId,
    string Name,
    bool Primary,
    RectDto Bounds,
    RectDto WorkArea,
    double ScaleFactor,
    int Dpi);

public sealed record WindowInfo(
    IntPtr Hwnd,
    string WindowId,
    int Pid,
    string AppName,
    string AppId,
    string ExeName,
    string ClassName,
    string Title,
    RectDto Bounds,
    string DisplayId,
    bool Focused,
    bool Minimized,
    bool Elevated,
    int IntegrityRid,
    string IntegrityLevel);

/// <summary>
/// Win32 P/Invoke wrappers for PerMonitorV2 window/monitor enumeration, DWM cloaking &amp;
/// extended frame bounds, UIPI token integrity inspection, focus activation, and UTF-16 clipboard I/O.
/// </summary>
public static class WindowsInterop
{
    public const int DWMWA_EXTENDED_FRAME_BOUNDS = 9;
    public const int DWMWA_CLOAKED = 14;

    public const int GWL_EXSTYLE = -20;
    public const uint WS_EX_TOOLWINDOW = 0x00000080;

    public const uint PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;
    public const uint TOKEN_QUERY = 0x0008;
    public const int TokenIntegrityLevel = 25;

    public const int SM_XVIRTUALSCREEN = 76;
    public const int SM_YVIRTUALSCREEN = 77;
    public const int SM_CXVIRTUALSCREEN = 78;
    public const int SM_CYVIRTUALSCREEN = 79;

    public const uint MONITOR_DEFAULTTONEAREST = 2;
    public const uint MONITORINFOF_PRIMARY = 1;
    public const int MDT_EFFECTIVE_DPI = 0;

    public const int SW_RESTORE = 9;
    public const int SW_SHOW = 5;

    public const uint GA_ROOT = 2;

    public const uint PW_RENDERFULLCONTENT = 0x00000002;

    public const int SRCCOPY = 0x00CC0020;
    public const int CAPTUREBLT = 0x40000000;

    [StructLayout(LayoutKind.Sequential)]
    public struct RECT
    {
        public int Left;
        public int Top;
        public int Right;
        public int Bottom;

        public RectDto ToDto() => new(Left, Top, Math.Max(0, Right - Left), Math.Max(0, Bottom - Top));
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct POINT
    {
        public int X;
        public int Y;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    public struct MONITORINFOEXW
    {
        public int cbSize;
        public RECT rcMonitor;
        public RECT rcWork;
        public uint dwFlags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)]
        public string szDevice;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct SID_AND_ATTRIBUTES
    {
        public IntPtr Sid;
        public uint Attributes;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct TOKEN_MANDATORY_LABEL
    {
        public SID_AND_ATTRIBUTES Label;
    }

    public delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);
    public delegate bool MonitorEnumProc(IntPtr hMonitor, IntPtr hdcMonitor, ref RECT lprcMonitor, IntPtr dwData);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool IsWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool IsWindowVisible(IntPtr hWnd);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool IsIconic(IntPtr hWnd);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    public static extern int GetWindowTextLengthW(IntPtr hWnd);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    public static extern int GetWindowTextW(IntPtr hWnd, StringBuilder lpString, int nMaxCount);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    public static extern int GetClassNameW(IntPtr hWnd, StringBuilder lpClassName, int nMaxCount);

    [DllImport("user32.dll", EntryPoint = "GetWindowLongW")]
    public static extern int GetWindowLongW(IntPtr hWnd, int nIndex);

    [DllImport("user32.dll")]
    public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint lpdwProcessId);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool GetWindowRect(IntPtr hWnd, out RECT lpRect);

    [DllImport("user32.dll")]
    public static extern IntPtr GetForegroundWindow();

    [DllImport("user32.dll")]
    public static extern IntPtr WindowFromPoint(POINT point);

    [DllImport("user32.dll")]
    public static extern IntPtr GetAncestor(IntPtr hwnd, uint gaFlags);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool SetForegroundWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool BringWindowToTop(IntPtr hWnd);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool AttachThreadInput(uint idAttach, uint idAttachTo, [MarshalAs(UnmanagedType.Bool)] bool fAttach);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool AllowSetForegroundWindow(int dwProcessId);

    [DllImport("user32.dll")]
    public static extern int GetSystemMetrics(int nIndex);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool EnumDisplayMonitors(IntPtr hdc, IntPtr lprcClip, MonitorEnumProc lpfnEnum, IntPtr dwData);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool GetMonitorInfoW(IntPtr hMonitor, ref MONITORINFOEXW lpmi);

    [DllImport("user32.dll")]
    public static extern IntPtr MonitorFromWindow(IntPtr hwnd, uint dwFlags);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool PrintWindow(IntPtr hwnd, IntPtr hdcBlt, uint nFlags);

    [DllImport("user32.dll")]
    public static extern IntPtr GetDC(IntPtr hWnd);

    [DllImport("user32.dll")]
    public static extern int ReleaseDC(IntPtr hWnd, IntPtr hDC);

    [DllImport("gdi32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool BitBlt(
        IntPtr hdcDest, int xDest, int yDest, int width, int height,
        IntPtr hdcSrc, int xSrc, int ySrc, int rop);

    [DllImport("dwmapi.dll")]
    public static extern int DwmGetWindowAttribute(IntPtr hwnd, int dwAttribute, out int pvAttribute, int cbAttribute);

    [DllImport("dwmapi.dll")]
    public static extern int DwmGetWindowAttribute(IntPtr hwnd, int dwAttribute, out RECT pvAttribute, int cbAttribute);

    [DllImport("shcore.dll")]
    public static extern int GetDpiForMonitor(IntPtr hmonitor, int dpiType, out uint dpiX, out uint dpiY);

    [DllImport("kernel32.dll")]
    public static extern uint GetCurrentThreadId();

    [DllImport("kernel32.dll", SetLastError = true)]
    public static extern IntPtr OpenProcess(uint dwDesiredAccess, [MarshalAs(UnmanagedType.Bool)] bool bInheritHandle, uint dwProcessId);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool QueryFullProcessImageNameW(IntPtr hProcess, uint dwFlags, StringBuilder lpExeName, ref uint lpdwSize);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool CloseHandle(IntPtr hObject);

    [DllImport("advapi32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool OpenProcessToken(IntPtr ProcessHandle, uint DesiredAccess, out IntPtr TokenHandle);

    [DllImport("advapi32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    public static extern bool GetTokenInformation(
        IntPtr TokenHandle,
        int TokenInformationClass,
        IntPtr TokenInformation,
        uint TokenInformationLength,
        out uint ReturnLength);

    [DllImport("advapi32.dll")]
    public static extern IntPtr GetSidSubAuthorityCount(IntPtr pSid);

    [DllImport("advapi32.dll")]
    public static extern IntPtr GetSidSubAuthority(IntPtr pSid, uint nSubAuthority);

    // ---- High-level Windows Queries ----

    public static RectDto GetVirtualScreenBounds()
    {
        var x = GetSystemMetrics(SM_XVIRTUALSCREEN);
        var y = GetSystemMetrics(SM_YVIRTUALSCREEN);
        var w = Math.Max(1, GetSystemMetrics(SM_CXVIRTUALSCREEN));
        var h = Math.Max(1, GetSystemMetrics(SM_CYVIRTUALSCREEN));
        return new RectDto(x, y, w, h);
    }

    public static bool IsWindowCloaked(IntPtr hwnd)
    {
        try
        {
            var hr = DwmGetWindowAttribute(hwnd, DWMWA_CLOAKED, out int cloaked, sizeof(int));
            return hr == 0 && cloaked != 0;
        }
        catch
        {
            return false;
        }
    }

    public static RectDto GetExtendedWindowBounds(IntPtr hwnd)
    {
        try
        {
            var hr = DwmGetWindowAttribute(hwnd, DWMWA_EXTENDED_FRAME_BOUNDS, out RECT dwmRect, Marshal.SizeOf<RECT>());
            if (hr == 0)
            {
                var dto = dwmRect.ToDto();
                if (!dto.IsEmpty)
                    return dto;
            }
        }
        catch
        {
            // Fallback to GetWindowRect
        }

        if (GetWindowRect(hwnd, out var rect))
            return rect.ToDto();

        return new RectDto(0, 0, 0, 0);
    }

    public static string GetWindowTitle(IntPtr hwnd)
    {
        var len = GetWindowTextLengthW(hwnd);
        if (len <= 0) return string.Empty;
        var sb = new StringBuilder(len + 1);
        var copied = GetWindowTextW(hwnd, sb, sb.Capacity);
        return copied > 0 ? sb.ToString(0, copied) : string.Empty;
    }

    public static string GetWindowClassName(IntPtr hwnd)
    {
        var sb = new StringBuilder(256);
        var len = GetClassNameW(hwnd, sb, sb.Capacity);
        return len > 0 ? sb.ToString(0, len) : string.Empty;
    }

    public static string GetProcessExeName(int pid)
    {
        if (pid <= 0) return string.Empty;
        var hProc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, (uint)pid);
        if (hProc == IntPtr.Zero)
            return TryGetProcessNameFallback(pid);

        try
        {
            var sb = new StringBuilder(1024);
            uint size = (uint)sb.Capacity;
            if (QueryFullProcessImageNameW(hProc, 0, sb, ref size) && size > 0)
            {
                var fullPath = sb.ToString(0, (int)size);
                return Path.GetFileName(fullPath);
            }
        }
        finally
        {
            CloseHandle(hProc);
        }

        return TryGetProcessNameFallback(pid);
    }

    private static string TryGetProcessNameFallback(int pid)
    {
        try
        {
            using var proc = Process.GetProcessById(pid);
            return string.IsNullOrEmpty(proc.ProcessName) ? string.Empty : $"{proc.ProcessName}.exe";
        }
        catch
        {
            return string.Empty;
        }
    }

    /// <summary>
    /// Query Windows Mandatory Integrity Level RID for a process via OpenProcess + GetTokenInformation(TokenIntegrityLevel).
    /// Returns 0 if inaccessible (often indicating a higher-integrity / protected process when OpenProcess/OpenProcessToken returns ACCESS_DENIED).
    /// </summary>
    public static int GetProcessIntegrityRid(int pid, out bool accessDenied)
    {
        accessDenied = false;
        if (pid <= 0) return 0;

        var hProc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, (uint)pid);
        if (hProc == IntPtr.Zero)
        {
            var err = Marshal.GetLastWin32Error();
            if (err == 5) accessDenied = true; // ERROR_ACCESS_DENIED
            return 0;
        }

        try
        {
            if (!OpenProcessToken(hProc, TOKEN_QUERY, out var hToken) || hToken == IntPtr.Zero)
            {
                var err = Marshal.GetLastWin32Error();
                if (err == 5) accessDenied = true;
                return 0;
            }

            try
            {
                GetTokenInformation(hToken, TokenIntegrityLevel, IntPtr.Zero, 0, out var needed);
                if (needed == 0) return 0;

                var buf = Marshal.AllocHGlobal((int)needed);
                try
                {
                    if (!GetTokenInformation(hToken, TokenIntegrityLevel, buf, needed, out _))
                        return 0;

                    var tml = Marshal.PtrToStructure<TOKEN_MANDATORY_LABEL>(buf);
                    if (tml.Label.Sid == IntPtr.Zero) return 0;

                    var countPtr = GetSidSubAuthorityCount(tml.Label.Sid);
                    if (countPtr == IntPtr.Zero) return 0;
                    var subAuthCount = Marshal.ReadByte(countPtr);
                    if (subAuthCount == 0) return 0;

                    var ridPtr = GetSidSubAuthority(tml.Label.Sid, (uint)(subAuthCount - 1));
                    if (ridPtr == IntPtr.Zero) return 0;
                    return Marshal.ReadInt32(ridPtr);
                }
                finally
                {
                    Marshal.FreeHGlobal(buf);
                }
            }
            finally
            {
                CloseHandle(hToken);
            }
        }
        finally
        {
            CloseHandle(hProc);
        }
    }

    public static int GetSelfIntegrityRid()
    {
        var rid = GetProcessIntegrityRid(Environment.ProcessId, out _);
        return rid > 0 ? rid : CoordinateMath.SecurityMandatoryMediumRid;
    }

    public static List<(IntPtr Handle, DisplayInfo Info)> EnumerateDisplaysWithHandles()
    {
        var list = new List<(IntPtr Handle, DisplayInfo Info)>();
        var idx = 0;

        EnumDisplayMonitors(IntPtr.Zero, IntPtr.Zero, (IntPtr hMon, IntPtr _, ref RECT _, IntPtr _) =>
        {
            idx++;
            var mi = new MONITORINFOEXW { cbSize = Marshal.SizeOf<MONITORINFOEXW>() };
            if (!GetMonitorInfoW(hMon, ref mi))
                return true;

            var dpi = 96;
            try
            {
                if (GetDpiForMonitor(hMon, MDT_EFFECTIVE_DPI, out var dpiX, out _) == 0 && dpiX > 0)
                    dpi = (int)dpiX;
            }
            catch
            {
                dpi = 96;
            }

            var isPrimary = (mi.dwFlags & MONITORINFOF_PRIMARY) != 0;
            var name = string.IsNullOrWhiteSpace(mi.szDevice) ? $"DISPLAY{idx}" : mi.szDevice;
            var displayId = $"display-{idx}";
            var scale = Math.Round(dpi / 96.0, 4);

            list.Add((hMon, new DisplayInfo(
                displayId,
                name,
                isPrimary,
                mi.rcMonitor.ToDto(),
                mi.rcWork.ToDto(),
                scale,
                dpi)));
            return true;
        }, IntPtr.Zero);

        return list;
    }

    public static List<DisplayInfo> ListDisplays() =>
        EnumerateDisplaysWithHandles().Select(x => x.Info).ToList();

    public static string ResolveDisplayIdForWindow(IntPtr hwnd, List<(IntPtr Handle, DisplayInfo Info)> displays)
    {
        if (displays.Count == 0) return "display-1";
        var hMon = MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST);
        foreach (var (h, info) in displays)
        {
            if (h == hMon) return info.DisplayId;
        }
        return displays[0].Info.DisplayId;
    }

    public static string FormatWindowId(IntPtr hwnd) =>
        hwnd.ToInt64().ToString(CultureInfo.InvariantCulture);

    public static WindowInfo? GetWindowInfo(IntPtr hwnd, List<(IntPtr Handle, DisplayInfo Info)>? cachedDisplays = null)
    {
        if (hwnd == IntPtr.Zero || !IsWindow(hwnd))
            return null;

        GetWindowThreadProcessId(hwnd, out var pidUint);
        var pid = unchecked((int)pidUint);
        var title = GetWindowTitle(hwnd);
        var className = GetWindowClassName(hwnd);
        var exeName = GetProcessExeName(pid);
        var appId = exeName.ToLowerInvariant();
        var appName = string.IsNullOrEmpty(exeName)
            ? className
            : Path.GetFileNameWithoutExtension(exeName);

        var minimized = IsIconic(hwnd);
        var bounds = minimized ? new RectDto(0, 0, 0, 0) : GetExtendedWindowBounds(hwnd);
        var displays = cachedDisplays ?? EnumerateDisplaysWithHandles();
        var displayId = ResolveDisplayIdForWindow(hwnd, displays);
        var focused = GetForegroundWindow() == hwnd;

        var integrityRid = GetProcessIntegrityRid(pid, out var accessDenied);
        var selfRid = GetSelfIntegrityRid();
        // If OpenProcess/OpenProcessToken was denied (ERROR_ACCESS_DENIED), treat target as elevated/UIPI-protected.
        var elevated = accessDenied
            || CoordinateMath.IsElevatedIntegrity(integrityRid)
            || CoordinateMath.IsUipiBlocked(selfRid, integrityRid);
        var integrityName = accessDenied && integrityRid == 0
            ? "high"
            : CoordinateMath.IntegrityLevelName(integrityRid);

        return new WindowInfo(
            hwnd,
            FormatWindowId(hwnd),
            pid,
            appName,
            appId,
            exeName,
            className,
            title,
            bounds,
            displayId,
            focused,
            minimized,
            elevated,
            accessDenied && integrityRid == 0 ? CoordinateMath.SecurityMandatoryHighRid : integrityRid,
            integrityName);
    }

    public static List<WindowInfo> ListWindows(bool includeMinimized = false)
    {
        var displays = EnumerateDisplaysWithHandles();
        var fg = GetForegroundWindow();
        var results = new List<WindowInfo>();

        EnumWindows((hwnd, _) =>
        {
            if (!IsWindowVisible(hwnd) || IsWindowCloaked(hwnd))
                return true;

            var minimized = IsIconic(hwnd);
            if (minimized && !includeMinimized)
                return true;

            var exStyle = unchecked((uint)GetWindowLongW(hwnd, GWL_EXSTYLE));
            var title = GetWindowTitle(hwnd);
            if ((exStyle & WS_EX_TOOLWINDOW) != 0 && string.IsNullOrWhiteSpace(title))
                return true;

            var bounds = minimized ? new RectDto(0, 0, 0, 0) : GetExtendedWindowBounds(hwnd);
            if (!minimized && (bounds.W <= 1 || bounds.H <= 1))
                return true;

            var className = GetWindowClassName(hwnd);
            if (className is "Progman" or "WorkerW" or "Shell_TrayWnd")
                return true;

            var info = GetWindowInfo(hwnd, displays);
            if (info is not null)
                results.Add(info with { Focused = hwnd == fg });
            return true;
        }, IntPtr.Zero);

        return results;
    }

    /// <summary>
    /// Capture-specific window enumeration for display and Tier-3 BitBlt redaction.
    /// Unlike ListWindows (which skips untitled WS_EX_TOOLWINDOW helpers and the taskbar),
    /// this returns every visible, non-cloaked, non-minimized top-level window with non-empty
    /// bounds (skipping only desktop background workers Progman/WorkerW) so floating tool
    /// windows and popups from denied or non-allowlisted apps cannot survive masking.
    /// </summary>
    public static List<WindowInfo> ListVisibleWindowsForRedaction()
    {
        var displays = EnumerateDisplaysWithHandles();
        var fg = GetForegroundWindow();
        var results = new List<WindowInfo>();

        EnumWindows((hwnd, _) =>
        {
            if (!IsWindowVisible(hwnd))
                return true;

            if (IsWindowCloaked(hwnd))
                return true;

            if (IsIconic(hwnd))
                return true;

            var bounds = GetExtendedWindowBounds(hwnd);
            if (bounds.W <= 1 || bounds.H <= 1)
                return true;

            var className = GetWindowClassName(hwnd);
            if (string.Equals(className, "Progman", StringComparison.Ordinal) ||
                string.Equals(className, "WorkerW", StringComparison.Ordinal))
                return true;

            var info = GetWindowInfo(hwnd, displays);
            if (info is null)
                return true;

            results.Add(info with { Focused = hwnd == fg });
            return true;
        }, IntPtr.Zero);

        return results;
    }

    public static WindowInfo? GetFrontmostWindow()
    {
        var fg = GetForegroundWindow();
        if (fg == IntPtr.Zero || !IsWindow(fg))
            return null;
        return GetWindowInfo(fg);
    }

    public static IntPtr GetRootWindow(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero)
            return IntPtr.Zero;
        var root = GetAncestor(hwnd, GA_ROOT);
        return root != IntPtr.Zero ? root : hwnd;
    }

    /// <summary>
    /// Hit-test a physical screen coordinate (x, y) via WindowFromPoint + GetAncestor(GA_ROOT)
    /// and return metadata for the top-level window actually located under that screen pixel.
    /// </summary>
    public static WindowInfo? GetWindowAtPoint(double physX, double physY)
    {
        var pt = new POINT
        {
            X = (int)Math.Round(physX),
            Y = (int)Math.Round(physY)
        };
        var hwnd = WindowFromPoint(pt);
        if (hwnd == IntPtr.Zero)
            return null;
        var root = GetRootWindow(hwnd);
        if (root == IntPtr.Zero || !IsWindow(root))
            return null;
        return GetWindowInfo(root);
    }

    public static WindowInfo ResolveTargetWindow(
        string? windowId,
        CoordinateMath.DriverPolicy policy,
        bool mutating)
    {
        WindowInfo? info;
        if (!string.IsNullOrWhiteSpace(windowId))
        {
            if (!CoordinateMath.TryParseWindowId(windowId, out var rawHwnd))
                throw RpcException.InvalidParams($"Invalid window_id: '{windowId}'.");

            var hwnd = new IntPtr(rawHwnd);
            if (!IsWindow(hwnd) || !IsWindowVisible(hwnd) || IsWindowCloaked(hwnd))
                throw RpcException.WindowUnavailable($"Window {windowId} is closed, hidden, or cloaked.");

            info = GetWindowInfo(hwnd);
            if (info is null)
                throw RpcException.WindowUnavailable($"Window {windowId} is unavailable.");
        }
        else
        {
            info = GetFrontmostWindow();
            if (info is null)
            {
                // Fall back to first allowed non-minimized window
                var all = ListWindows(includeMinimized: false);
                info = all.FirstOrDefault(w => policy.Evaluate(w.Pid, w.AppId, w.AppName, mutating).Allowed);
            }
            if (info is null)
                throw RpcException.WindowUnavailable("No visible frontmost window is available.");
        }

        var (allowed, reason) = policy.Evaluate(info.Pid, info.AppId, info.AppName, mutating);
        if (!allowed)
            throw RpcException.PolicyDenied(reason ?? "Target window is denied by policy.");

        return info;
    }

    public static bool FocusWindow(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero || !IsWindow(hwnd))
            return false;

        if (IsIconic(hwnd))
            ShowWindow(hwnd, SW_RESTORE);

        if (SetForegroundWindow(hwnd))
            return true;

        // AttachThreadInput fallback when foreground lock prevents SetForegroundWindow
        var fg = GetForegroundWindow();
        var fgThread = fg != IntPtr.Zero ? GetWindowThreadProcessId(fg, out _) : 0;
        var targetThread = GetWindowThreadProcessId(hwnd, out _);
        var currentThread = GetCurrentThreadId();

        var attachedFg = false;
        var attachedTarget = false;
        try
        {
            if (fgThread != 0 && fgThread != currentThread)
                attachedFg = AttachThreadInput(currentThread, fgThread, true);
            if (targetThread != 0 && targetThread != currentThread)
                attachedTarget = AttachThreadInput(currentThread, targetThread, true);

            AllowSetForegroundWindow(-1);
            BringWindowToTop(hwnd);
            ShowWindow(hwnd, SW_SHOW);
            return SetForegroundWindow(hwnd);
        }
        finally
        {
            if (attachedTarget)
                AttachThreadInput(currentThread, targetThread, false);
            if (attachedFg)
                AttachThreadInput(currentThread, fgThread, false);
        }
    }

    public static (bool Launched, int? Pid, string Detail) LaunchApp(
        string appSpec,
        CoordinateMath.DriverPolicy policy)
    {
        if (!CoordinateMath.TryValidateLaunchAppSpec(appSpec, out var spec, out var validationError) || spec is null)
            throw RpcException.PolicyDenied(validationError ?? $"Invalid or blocked launch_app target '{appSpec}'.");

        // Pre-resolution policy check against normalized .exe basename & stem
        var (preAllowed, preReason) = policy.EvaluateCandidates(
            pid: 0,
            appIds: new[] { spec.ExeBasename },
            appNames: new[] { spec.AppNameCandidate, appSpec.Trim() },
            mutating: true);
        if (!preAllowed)
            throw RpcException.PolicyDenied(preReason ?? $"Launching '{appSpec}' is blocked by policy.");

        // Resolve actual .exe path (checking absolute path or PATH / System32 / Program Files)
        var resolvedPath = ResolveExecutablePath(spec);
        if (resolvedPath is null)
            throw RpcException.InvalidParams($"Executable '{spec.NormalizedSpec}' was not found in PATH, System32, or Program Files.");

        // Follow symlinks/reparse points to the final target and verify it is still a real .exe
        resolvedPath = ResolveFinalExecutablePath(resolvedPath);
        var resolvedExeName = CoordinateMath.GetWindowsFileName(resolvedPath);
        if (!resolvedExeName.EndsWith(".exe", StringComparison.OrdinalIgnoreCase))
            throw RpcException.PolicyDenied($"Resolved target '{resolvedExeName}' is not a .exe executable.");

        var resolvedStem = resolvedExeName[..^4];
        string? productName = null;
        string? fileDescription = null;
        string? originalFilename = null;
        try
        {
            var fvi = FileVersionInfo.GetVersionInfo(resolvedPath);
            productName = string.IsNullOrWhiteSpace(fvi.ProductName) ? null : fvi.ProductName.Trim();
            fileDescription = string.IsNullOrWhiteSpace(fvi.FileDescription) ? null : fvi.FileDescription.Trim();
            originalFilename = string.IsNullOrWhiteSpace(fvi.OriginalFilename) ? null : fvi.OriginalFilename.Trim();
        }
        catch
        {
            // Continue with filename-based policy evaluation if PE version info is absent
        }

        // Re-evaluate policy against the resolved .exe basename, OriginalFilename, ProductName, and FileDescription
        var (postAllowed, postReason) = policy.EvaluateCandidates(
            pid: 0,
            appIds: new[] { resolvedExeName.ToLowerInvariant(), originalFilename?.ToLowerInvariant() },
            appNames: new[] { resolvedStem, productName, fileDescription },
            mutating: true);
        if (!postAllowed)
            throw RpcException.PolicyDenied(postReason ?? $"Launching '{resolvedExeName}' is blocked by policy.");

        var psi = new ProcessStartInfo
        {
            FileName = resolvedPath,
            UseShellExecute = false
        };
        using var proc = Process.Start(psi);
        return (true, proc?.Id, $"Launched '{resolvedExeName}' ({resolvedPath}).");
    }

    private static string? ResolveExecutablePath(CoordinateMath.ValidatedLaunchSpec spec)
    {
        if (spec.IsRootedPath)
        {
            var full = Path.GetFullPath(spec.NormalizedSpec);
            return File.Exists(full) ? full : null;
        }

        var exeName = spec.ExeBasename;
        var searchDirs = new List<string>();
        var seenDirs = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        void AddDir(string? dir)
        {
            if (string.IsNullOrWhiteSpace(dir)) return;
            var trimmed = dir.Trim().Trim('"');
            if (string.IsNullOrWhiteSpace(trimmed)) return;
            if (seenDirs.Add(trimmed) && Directory.Exists(trimmed))
                searchDirs.Add(trimmed);
        }

        // 1. PATH entries
        var pathEnv = Environment.GetEnvironmentVariable("PATH");
        if (!string.IsNullOrWhiteSpace(pathEnv))
        {
            foreach (var entry in pathEnv.Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
                AddDir(entry);
        }

        // 2. System32 & Windows directory
        AddDir(Environment.SystemDirectory);
        AddDir(Environment.GetFolderPath(Environment.SpecialFolder.Windows));

        // 3. Direct lookup in PATH / System32 / Windows first
        foreach (var dir in searchDirs)
        {
            try
            {
                var candidate = Path.Combine(dir, exeName);
                if (File.Exists(candidate))
                    return Path.GetFullPath(candidate);
            }
            catch
            {
                // Ignore inaccessible PATH directories
            }
        }

        // 4. Program Files / Program Files (x86) / %LOCALAPPDATA%\Programs (direct + 1 level of subdirectories)
        var programRoots = new[]
        {
            Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles),
            Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86),
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs")
        };

        foreach (var root in programRoots)
        {
            if (string.IsNullOrWhiteSpace(root) || !Directory.Exists(root))
                continue;

            try
            {
                var direct = Path.Combine(root, exeName);
                if (File.Exists(direct))
                    return Path.GetFullPath(direct);

                foreach (var subDir in Directory.EnumerateDirectories(root))
                {
                    try
                    {
                        var nested = Path.Combine(subDir, exeName);
                        if (File.Exists(nested))
                            return Path.GetFullPath(nested);
                    }
                    catch
                    {
                        // Ignore inaccessible app subdirectories
                    }
                }
            }
            catch
            {
                // Ignore inaccessible Program Files roots
            }
        }

        return null;
    }

    private static string ResolveFinalExecutablePath(string path)
    {
        try
        {
            var info = new FileInfo(path);
            var target = info.ResolveLinkTarget(returnFinalTarget: true);
            if (target is not null && !string.IsNullOrWhiteSpace(target.FullName))
                return Path.GetFullPath(target.FullName);
        }
        catch
        {
            // Fall back to original path if link target resolution is unavailable
        }
        return Path.GetFullPath(path);
    }

    public static (string Text, bool Truncated, int OriginalLength) ReadClipboardText(int maxChars)
    {
        var limit = Math.Clamp(maxChars, 1, 16384);
        for (var attempt = 0; attempt < 10; attempt++)
        {
            try
            {
                if (!Clipboard.ContainsText(TextDataFormat.UnicodeText))
                    return (string.Empty, false, 0);
                var text = Clipboard.GetText(TextDataFormat.UnicodeText) ?? string.Empty;
                return text.Length > limit
                    ? (text[..limit], true, text.Length)
                    : (text, false, text.Length);
            }
            catch (ExternalException) when (attempt < 9)
            {
                Thread.Sleep(15);
            }
        }
        throw new RpcException(RpcErrorCodes.InternalError, "Unable to read Windows clipboard (locked by another application).");
    }

    public static int WriteClipboardText(string text)
    {
        var value = text ?? string.Empty;
        for (var attempt = 0; attempt < 10; attempt++)
        {
            try
            {
                if (value.Length == 0)
                    Clipboard.Clear();
                else
                    Clipboard.SetText(value, TextDataFormat.UnicodeText);
                return value.Length;
            }
            catch (ExternalException) when (attempt < 9)
            {
                Thread.Sleep(15);
            }
        }
        throw new RpcException(RpcErrorCodes.InternalError, "Unable to write Windows clipboard (locked by another application).");
    }

    public static Dictionary<string, object?> WindowToDto(WindowInfo w, CoordinateMath.DriverPolicy policy)
    {
        var (allowed, _) = policy.Evaluate(w.Pid, w.AppId, w.AppName, mutating: false);
        return new Dictionary<string, object?>
        {
            ["window_id"] = w.WindowId,
            ["pid"] = w.Pid,
            ["app_name"] = w.AppName,
            ["app_id"] = w.AppId,
            ["exe_name"] = w.ExeName,
            ["class_name"] = w.ClassName,
            ["title"] = allowed ? w.Title : "[REDACTED]",
            ["bounds"] = w.Bounds,
            ["display_id"] = w.DisplayId,
            ["focused"] = w.Focused,
            ["minimized"] = w.Minimized,
            ["elevated"] = w.Elevated,
            ["integrity_level"] = w.IntegrityLevel,
            ["policy"] = allowed ? "allowed" : "denied"
        };
    }
}
