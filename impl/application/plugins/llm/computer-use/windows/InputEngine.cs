using System.Diagnostics;
using System.Runtime.InteropServices;

namespace CordisComputerUse;

/// <summary>
/// Windows SendInput synthesis engine with PerMonitorV2 MOUSEEVENTF_VIRTUALDESK normalization,
/// smooth interpolated drag, KEYEVENTF_UNICODE with UTF-16 surrogate pair support, MapVirtualKeyEx
/// scan codes + KEYEVENTF_EXTENDEDKEY, guaranteed modifier key-up cleanup in finally,
/// TOCTOU window validation, destructive shortcut guard, and explicit UIPI_BLOCKED enforcement.
/// </summary>
public sealed class InputEngine
{
    private const uint INPUT_MOUSE = 0;
    private const uint INPUT_KEYBOARD = 1;

    private const uint MOUSEEVENTF_MOVE = 0x0001;
    private const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    private const uint MOUSEEVENTF_LEFTUP = 0x0004;
    private const uint MOUSEEVENTF_RIGHTDOWN = 0x0008;
    private const uint MOUSEEVENTF_RIGHTUP = 0x0010;
    private const uint MOUSEEVENTF_MIDDLEDOWN = 0x0020;
    private const uint MOUSEEVENTF_MIDDLEUP = 0x0040;
    private const uint MOUSEEVENTF_WHEEL = 0x0800;
    private const uint MOUSEEVENTF_HWHEEL = 0x1000;
    private const uint MOUSEEVENTF_VIRTUALDESK = 0x4000;
    private const uint MOUSEEVENTF_ABSOLUTE = 0x8000;

    private const uint KEYEVENTF_EXTENDEDKEY = 0x0001;
    private const uint KEYEVENTF_KEYUP = 0x0002;
    private const uint KEYEVENTF_UNICODE = 0x0004;
    private const uint KEYEVENTF_SCANCODE = 0x0008;

    private const uint MAPVK_VK_TO_VSC = 0;
    private const int WHEEL_DELTA = 120;

    private readonly CaptureEngine _capture;
    private readonly UiaEngine _uia;
    private readonly KillSwitch _killSwitch;
    private readonly CoordinateMath.DriverPolicy _policy;

    public InputEngine(
        CaptureEngine capture,
        UiaEngine uia,
        KillSwitch killSwitch,
        CoordinateMath.DriverPolicy policy)
    {
        _capture = capture;
        _uia = uia;
        _killSwitch = killSwitch;
        _policy = policy;
    }

    public Dictionary<string, object?> ExecuteAction(System.Text.Json.JsonElement? @params)
    {
        EnsureNotKilled();

        var action = ProtocolCodec.GetString(@params, "action")?.Trim().ToLowerInvariant();
        if (string.IsNullOrEmpty(action))
            throw RpcException.InvalidParams("input.act requires a non-empty 'action' field.");

        switch (action)
        {
            case "ax_press":
            case "ax_set_value":
            case "ax_focus":
            case "ax_scroll":
            {
                var refStr = ProtocolCodec.GetString(@params, "ref")
                    ?? throw RpcException.InvalidParams($"{action} requires a 'ref' parameter.");
                var value = ProtocolCodec.GetString(@params, "value");
                var dir = ProtocolCodec.GetString(@params, "direction");
                var amount = ProtocolCodec.GetInt(@params, 1, "amount");
                var dx = ProtocolCodec.GetInt(@params, 0, "dx");
                var dy = ProtocolCodec.GetInt(@params, 0, "dy");
                return _uia.PerformSemanticAction(action, refStr, value, dir, amount, dx, dy, _policy);
            }

            case "click":
            case "move":
                return ExecutePointerAction(action, @params);

            case "drag":
                return ExecuteDrag(@params);

            case "scroll":
                return ExecuteScroll(@params);

            case "type_text":
                return ExecuteTypeText(@params);

            case "press_key":
                return ExecutePressKey(@params);

            case "focus_window":
                return ExecuteFocusWindow(@params);

            case "launch_app":
                return ExecuteLaunchApp(@params);

            default:
                throw RpcException.InvalidParams($"Unsupported input.act action: '{action}'.");
        }
    }

    private Dictionary<string, object?> ExecutePointerAction(string action, System.Text.Json.JsonElement? @params)
    {
        var (vx, vy, px, py, targetWin) = ResolvePixelTarget(@params, "x", "y");

        if (targetWin is not null)
            ValidateAndFocusWindow(targetWin, requireExactForegroundMatch: false);

        // Always hit-test actual screen coordinates via WindowFromPoint + GetAncestor(GA_ROOT)
        // so display-frame clicks or overlapping topmost denied/elevated/self windows can never be clicked.
        ValidatePointForInput(px, py, expectedBoundWindow: targetWin);

        var button = (ProtocolCodec.GetString(@params, "button") ?? "left").ToLowerInvariant();
        var count = Math.Clamp(ProtocolCodec.GetInt(@params, 1, "count"), 1, 3);
        var modifiers = MapModifiersToVks(ProtocolCodec.GetNullableStringList(@params, "modifiers"));

        var heldMods = new List<ushort>();
        try
        {
            PressModifiers(modifiers, heldMods);
            SendMouseMove(vx, vy);
            Thread.Sleep(15);

            if (action == "click")
            {
                for (var c = 0; c < count; c++)
                {
                    if (c > 0)
                    {
                        Thread.Sleep(45);
                        EnsureNotKilled();
                    }
                    SendMouseClick(vx, vy, button);
                }
            }
        }
        finally
        {
            ReleaseModifiers(heldMods);
        }

        return ActionOk(action, $"Executed {action} at physical ({Math.Round(px)}, {Math.Round(py)}).");
    }

    private Dictionary<string, object?> ExecuteDrag(System.Text.Json.JsonElement? @params)
    {
        var (vx1, vy1, px1, py1, targetWin) = ResolvePixelTarget(@params, "x", "y");
        var (vx2, vy2, px2, py2, _) = ResolvePixelTarget(@params, "x2", "y2");

        if (targetWin is not null)
            ValidateAndFocusWindow(targetWin, requireExactForegroundMatch: false);

        ValidatePointForInput(px1, py1, expectedBoundWindow: targetWin);
        ValidatePointForInput(px2, py2, expectedBoundWindow: null);

        var button = (ProtocolCodec.GetString(@params, "button") ?? "left").ToLowerInvariant();
        var (downFlag, upFlag) = ButtonFlags(button);
        var modifiers = MapModifiersToVks(ProtocolCodec.GetNullableStringList(@params, "modifiers"));
        var heldMods = new List<ushort>();
        var buttonPressed = false;

        try
        {
            PressModifiers(modifiers, heldMods);
            SendMouseMove(vx1, vy1);
            Thread.Sleep(20);
            SendMouseRaw(vx1, vy1, MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK | MOUSEEVENTF_MOVE | downFlag, 0);
            buttonPressed = true;
            Thread.Sleep(30);

            const int steps = 16;
            for (var i = 1; i <= steps; i++)
            {
                EnsureNotKilled();
                var t = (double)i / steps;
                var ix = (int)Math.Round(vx1 + (vx2 - vx1) * t);
                var iy = (int)Math.Round(vy1 + (vy2 - vy1) * t);
                SendMouseMove(ix, iy);
                Thread.Sleep(12);
            }

            SendMouseRaw(vx2, vy2, MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK | MOUSEEVENTF_MOVE | upFlag, 0);
            buttonPressed = false;
        }
        finally
        {
            if (buttonPressed)
                SendMouseRaw(vx2, vy2, MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK | MOUSEEVENTF_MOVE | upFlag, 0);
            ReleaseModifiers(heldMods);
        }

        return ActionOk("drag", $"Dragged from ({Math.Round(px1)}, {Math.Round(py1)}) to ({Math.Round(px2)}, {Math.Round(py2)}).");
    }

    private Dictionary<string, object?> ExecuteScroll(System.Text.Json.JsonElement? @params)
    {
        if (ProtocolCodec.GetNullableDouble(@params, "x") is not null &&
            ProtocolCodec.GetNullableDouble(@params, "y") is not null)
        {
            var (vx, vy, px, py, targetWin) = ResolvePixelTarget(@params, "x", "y");
            if (targetWin is not null)
                ValidateAndFocusWindow(targetWin, requireExactForegroundMatch: false);

            ValidatePointForInput(px, py, expectedBoundWindow: targetWin);
            SendMouseMove(vx, vy);
            Thread.Sleep(15);
        }
        else
        {
            ValidateFrontmostForInput();
        }

        var dx = ProtocolCodec.GetInt(@params, 0, "dx");
        var dy = ProtocolCodec.GetInt(@params, 0, "dy");
        if (dx == 0 && dy == 0)
        {
            var dir = (ProtocolCodec.GetString(@params, "direction") ?? "down").ToLowerInvariant();
            var amt = ProtocolCodec.GetInt(@params, 3, "amount");
            switch (dir)
            {
                case "up": dy = Math.Abs(amt); break;
                case "down": dy = -Math.Abs(amt); break;
                case "left": dx = -Math.Abs(amt); break;
                case "right": dx = Math.Abs(amt); break;
            }
        }

        if (dy != 0)
            SendMouseWheel(MOUSEEVENTF_WHEEL, dy * WHEEL_DELTA);
        if (dx != 0)
            SendMouseWheel(MOUSEEVENTF_HWHEEL, dx * WHEEL_DELTA);

        return ActionOk("scroll", $"Scrolled (dx={dx}, dy={dy}).");
    }

    private Dictionary<string, object?> ExecuteTypeText(System.Text.Json.JsonElement? @params)
    {
        var text = ProtocolCodec.GetString(@params, "text");
        if (string.IsNullOrEmpty(text))
            throw RpcException.InvalidParams("type_text requires a non-empty 'text' parameter.");

        var (_, boundRootHwnd) = ResolveAndFocusKeyboardTarget(@params);

        // Emit KEYEVENTF_UNICODE events handling UTF-16 surrogate pairs cleanly!
        var i = 0;
        while (i < text.Length)
        {
            EnsureNotKilled();
            if (boundRootHwnd != IntPtr.Zero)
                EnsureForegroundStillMatches(boundRootHwnd, "mid-typing");

            if (text[i] == '\r' && i + 1 < text.Length && text[i + 1] == '\n')
            {
                SendVirtualKeyTap(VK_RETURN);
                i += 2;
                Thread.Sleep(10);
                continue;
            }
            if (text[i] is '\n' or '\r')
            {
                SendVirtualKeyTap(VK_RETURN);
                i++;
                Thread.Sleep(10);
                continue;
            }
            if (text[i] == '\t')
            {
                SendVirtualKeyTap(VK_TAB);
                i++;
                Thread.Sleep(10);
                continue;
            }

            if (char.IsHighSurrogate(text[i]) && i + 1 < text.Length && char.IsLowSurrogate(text[i + 1]))
            {
                // Surrogate pair (emoji / supplementary Unicode plane): emit both UTF-16 code units down then up
                var high = text[i];
                var low = text[i + 1];
                var inputs = new INPUT[4];
                inputs[0] = MakeUnicodeInput(high, keyUp: false);
                inputs[1] = MakeUnicodeInput(low, keyUp: false);
                inputs[2] = MakeUnicodeInput(high, keyUp: true);
                inputs[3] = MakeUnicodeInput(low, keyUp: true);
                SendInputsChecked(inputs);
                i += 2;
            }
            else
            {
                var ch = text[i];
                var inputs = new INPUT[2];
                inputs[0] = MakeUnicodeInput(ch, keyUp: false);
                inputs[1] = MakeUnicodeInput(ch, keyUp: true);
                SendInputsChecked(inputs);
                i++;
            }

            if (i % 8 == 0)
                Thread.Sleep(8);
        }

        return ActionOk("type_text", $"Typed {text.Length} UTF-16 code units.");
    }

    private Dictionary<string, object?> ExecutePressKey(System.Text.Json.JsonElement? @params)
    {
        var rawKey = ProtocolCodec.GetString(@params, "key")?.Trim().ToLowerInvariant();
        if (string.IsNullOrEmpty(rawKey))
            throw RpcException.InvalidParams("press_key requires a non-empty 'key' parameter.");

        var (targetWin, boundRootHwnd) = ResolveAndFocusKeyboardTarget(@params);

        var rawMods = ProtocolCodec.GetNullableStringList(@params, "modifiers") ?? new List<string>();
        var modSet = new HashSet<string>(rawMods.Select(m => m.Trim().ToLowerInvariant()), StringComparer.Ordinal);
        var isSelf = targetWin is not null && _policy.IsSelfTarget(targetWin.Pid, targetWin.AppId, targetWin.AppName);
        var (safe, unsafeReason) = CoordinateMath.CheckOsFatalShortcut(modSet, rawKey, isSelf);
        if (!safe)
            throw RpcException.PolicyDenied(unsafeReason ?? $"Shortcut '{rawKey}' is blocked.");

        if (!TryMapCanonicalKeyToVk(rawKey, out var mainVk))
            throw RpcException.InvalidParams($"Unrecognized key name '{rawKey}'.");

        var modVks = MapModifiersToVks(modSet);
        var heldMods = new List<ushort>();
        try
        {
            if (boundRootHwnd != IntPtr.Zero)
                EnsureForegroundStillMatches(boundRootHwnd, "before press_key");

            PressModifiers(modVks, heldMods);
            Thread.Sleep(18);
            if (boundRootHwnd != IntPtr.Zero)
                EnsureForegroundStillMatches(boundRootHwnd, "during press_key");

            SendScanOrVkKey(mainVk, keyUp: false);
            Thread.Sleep(20);
            SendScanOrVkKey(mainVk, keyUp: true);
            Thread.Sleep(15);
        }
        finally
        {
            ReleaseModifiers(heldMods);
        }

        var label = modSet.Count > 0 ? $"{string.Join("+", modSet)}+{rawKey}" : rawKey;
        return ActionOk("press_key", $"Pressed key '{label}'.");
    }

    private Dictionary<string, object?> ExecuteFocusWindow(System.Text.Json.JsonElement? @params)
    {
        var windowId = ProtocolCodec.GetString(@params, "window_id")
            ?? throw RpcException.InvalidParams("focus_window requires a 'window_id' parameter.");
        var win = WindowsInterop.ResolveTargetWindow(windowId, _policy, mutating: true);
        ValidateAndFocusWindow(win, requireExactForegroundMatch: true);
        return ActionOk("focus_window", $"Focused window {win.WindowId} ({win.AppName}).");
    }

    private Dictionary<string, object?> ExecuteLaunchApp(System.Text.Json.JsonElement? @params)
    {
        var app = ProtocolCodec.GetString(@params, "app")
            ?? throw RpcException.InvalidParams("launch_app requires an 'app' parameter.");

        var (_, pid, detail) = WindowsInterop.LaunchApp(app, _policy);
        var res = ActionOk("launch_app", detail);
        if (pid.HasValue) res["pid"] = pid.Value;
        return res;
    }

    private (int VirtualX, int VirtualY, double PhysX, double PhysY, WindowInfo? TargetWindow) ResolvePixelTarget(
        System.Text.Json.JsonElement? @params,
        string xKey,
        string yKey)
    {
        var x = ProtocolCodec.GetNullableDouble(@params, xKey)
            ?? throw RpcException.InvalidParams($"Missing numeric coordinate '{xKey}'.");
        var y = ProtocolCodec.GetNullableDouble(@params, yKey)
            ?? throw RpcException.InvalidParams($"Missing numeric coordinate '{yKey}'.");

        var frameId = ProtocolCodec.GetString(@params, "frame_id");
        var virtualScreen = WindowsInterop.GetVirtualScreenBounds();

        if (!string.IsNullOrWhiteSpace(frameId))
        {
            if (!_capture.TryGetFrameMetadata(frameId.Trim(), out var meta) || meta is null)
                throw RpcException.StaleRef($"Frame '{frameId}' expired from capture cache. Re-run computer_screenshot.");

            WindowInfo? targetWin = null;
            if (meta.TargetKind == "window" && (meta.WindowHwnd != IntPtr.Zero || !string.IsNullOrWhiteSpace(meta.WindowId)))
            {
                IntPtr hwnd;
                if (meta.WindowHwnd != IntPtr.Zero)
                    hwnd = meta.WindowHwnd;
                else if (CoordinateMath.TryParseWindowId(meta.WindowId, out var rawHwnd))
                    hwnd = new IntPtr(rawHwnd);
                else
                    throw RpcException.WindowUnavailable($"Invalid cached window handle {meta.WindowId}.");

                if (!WindowsInterop.IsWindow(hwnd) || WindowsInterop.IsIconic(hwnd) || WindowsInterop.IsWindowCloaked(hwnd))
                    throw RpcException.WindowUnavailable($"Window {meta.WindowId} is minimized, cloaked, or closed.");

                targetWin = WindowsInterop.GetWindowInfo(hwnd);
                if (targetWin is null || (meta.WindowPid.HasValue && targetWin.Pid != meta.WindowPid.Value))
                    throw RpcException.WindowUnavailable($"Target window {meta.WindowId} changed ownership (TOCTOU guard).");
            }

            var (px, py, vx, vy) = CoordinateMath.ImageToVirtualDesktop(
                x, y, meta.ImageWidth, meta.ImageHeight, meta.PhysicalBounds, virtualScreen);

            return (vx, vy, px, py, targetWin);
        }

        var (dvx, dvy) = CoordinateMath.PhysicalToVirtualDesktop(x, y, virtualScreen);
        return (dvx, dvy, x, y, null);
    }

    private (WindowInfo? TargetWindow, IntPtr BoundRootHwnd) ResolveAndFocusKeyboardTarget(
        System.Text.Json.JsonElement? @params)
    {
        var windowId = ProtocolCodec.GetString(@params, "window_id");
        var expectedPid = ProtocolCodec.GetNullableInt(@params, "pid");

        if (!string.IsNullOrWhiteSpace(windowId))
        {
            var target = WindowsInterop.ResolveTargetWindow(windowId, _policy, mutating: true);
            if (expectedPid.HasValue && target.Pid != expectedPid.Value)
                throw RpcException.WindowUnavailable($"Target window {windowId} PID changed (expected {expectedPid.Value}, actual {target.Pid}).");

            var boundRoot = ValidateAndFocusWindow(target, requireExactForegroundMatch: true);
            return (target, boundRoot);
        }

        var fg = ValidateFrontmostForInput();
        if (fg is null)
            throw RpcException.WindowUnavailable("No visible foreground window is currently focused for keyboard input.");
        if (expectedPid.HasValue && fg.Pid != expectedPid.Value)
            throw RpcException.WindowUnavailable($"Foreground window PID ({fg.Pid}) does not match expected target PID {expectedPid.Value}.");

        return (fg, WindowsInterop.GetRootWindow(fg.Hwnd));
    }

    /// <summary>
    /// Hit-test physical screen coordinates (physX, physY) via WindowFromPoint + GetAncestor(GA_ROOT)
    /// and enforce policy, UIPI integrity, and bound window-frame match (STALE_REF on move/occlusion).
    /// </summary>
    private WindowInfo ValidatePointForInput(double physX, double physY, WindowInfo? expectedBoundWindow = null)
    {
        var hitWin = WindowsInterop.GetWindowAtPoint(physX, physY);
        if (hitWin is null)
        {
            if (expectedBoundWindow is not null)
                throw RpcException.StaleRef($"Bound window '{expectedBoundWindow.AppName}' ({expectedBoundWindow.WindowId}) is no longer at physical coordinates ({Math.Round(physX)}, {Math.Round(physY)}). Re-run computer_screenshot.");
            throw RpcException.WindowUnavailable($"No top-level window found at physical coordinates ({Math.Round(physX)}, {Math.Round(physY)}).");
        }

        var (allowed, reason) = _policy.Evaluate(hitWin.Pid, hitWin.AppId, hitWin.AppName, mutating: true);
        if (!allowed)
            throw RpcException.PolicyDenied(reason ?? $"Window '{hitWin.AppName}' at ({Math.Round(physX)}, {Math.Round(physY)}) is blocked by policy.");

        var selfRid = WindowsInterop.GetSelfIntegrityRid();
        if (hitWin.Elevated || CoordinateMath.IsUipiBlocked(selfRid, hitWin.IntegrityRid))
            throw RpcException.UipiBlocked($"Window '{hitWin.AppName}' at ({Math.Round(physX)}, {Math.Round(physY)}) runs elevated ({hitWin.IntegrityLevel} integrity); Windows UIPI blocks SendInput.");

        if (expectedBoundWindow is not null)
        {
            var expectedRoot = WindowsInterop.GetRootWindow(expectedBoundWindow.Hwnd);
            var hitRoot = WindowsInterop.GetRootWindow(hitWin.Hwnd);
            if (expectedRoot == IntPtr.Zero || hitRoot != expectedRoot || hitWin.Pid != expectedBoundWindow.Pid)
                throw RpcException.StaleRef($"Window-scoped frame target moved or is covered at ({Math.Round(physX)}, {Math.Round(physY)}): expected window {expectedBoundWindow.WindowId} ('{expectedBoundWindow.AppName}'), found {hitWin.WindowId} ('{hitWin.AppName}'). Re-run computer_screenshot.");
        }

        return hitWin;
    }

    private IntPtr ValidateAndFocusWindow(WindowInfo targetWin, bool requireExactForegroundMatch)
    {
        var (allowed, reason) = _policy.Evaluate(targetWin.Pid, targetWin.AppId, targetWin.AppName, mutating: true);
        if (!allowed)
            throw RpcException.PolicyDenied(reason ?? "Target window is denied by policy.");

        var selfRid = WindowsInterop.GetSelfIntegrityRid();
        if (targetWin.Elevated || CoordinateMath.IsUipiBlocked(selfRid, targetWin.IntegrityRid))
            throw RpcException.UipiBlocked($"Window '{targetWin.AppName}' runs elevated ({targetWin.IntegrityLevel} integrity); Windows UIPI blocks SendInput. Ask the user to perform this step manually.");

        if (targetWin.Hwnd == IntPtr.Zero || targetWin.Minimized || targetWin.Bounds.IsEmpty)
            throw RpcException.WindowUnavailable($"Window '{targetWin.AppName}' is minimized or has empty geometry.");

        var targetRoot = WindowsInterop.GetRootWindow(targetWin.Hwnd);
        var fgRoot = WindowsInterop.GetRootWindow(WindowsInterop.GetForegroundWindow());

        if (fgRoot != targetRoot)
        {
            WindowsInterop.FocusWindow(targetWin.Hwnd);
            var sw = Stopwatch.StartNew();
            var landed = false;
            var retried = false;
            while (sw.ElapsedMilliseconds < 200)
            {
                EnsureNotKilled();
                if (WindowsInterop.GetRootWindow(WindowsInterop.GetForegroundWindow()) == targetRoot)
                {
                    landed = true;
                    break;
                }
                if (!retried && sw.ElapsedMilliseconds >= 80)
                {
                    retried = true;
                    WindowsInterop.FocusWindow(targetWin.Hwnd);
                }
                Thread.Sleep(20);
            }

            if (!landed && WindowsInterop.GetRootWindow(WindowsInterop.GetForegroundWindow()) == targetRoot)
                landed = true;

            if (requireExactForegroundMatch && !landed)
                throw RpcException.WindowUnavailable($"Target window '{targetWin.AppName}' ({targetWin.WindowId}) failed to acquire foreground focus within 200ms.");
        }

        var fg = WindowsInterop.GetFrontmostWindow();
        if (fg is not null)
        {
            var (fgAllowed, fgReason) = _policy.Evaluate(fg.Pid, fg.AppId, fg.AppName, mutating: true);
            if (!fgAllowed)
                throw RpcException.PolicyDenied(fgReason ?? "Foreground window is blocked by policy (TOCTOU guard).");
            if (fg.Elevated || CoordinateMath.IsUipiBlocked(selfRid, fg.IntegrityRid))
                throw RpcException.UipiBlocked($"Foreground window '{fg.AppName}' is elevated ({fg.IntegrityLevel}); Windows UIPI blocks SendInput.");
        }

        if (requireExactForegroundMatch &&
            (fg is null || WindowsInterop.GetRootWindow(fg.Hwnd) != targetRoot || fg.Pid != targetWin.Pid))
            throw RpcException.WindowUnavailable($"Foreground window does not match target window '{targetWin.AppName}' ({targetWin.WindowId}).");

        return targetRoot;
    }

    private static void EnsureForegroundStillMatches(IntPtr expectedRootHwnd, string phase)
    {
        var currentFg = WindowsInterop.GetForegroundWindow();
        if (currentFg == IntPtr.Zero || WindowsInterop.GetRootWindow(currentFg) != expectedRootHwnd)
        {
            throw RpcException.WindowUnavailable(
                $"Foreground focus shifted away from target window ({phase}); aborting input to prevent misdirected keystrokes.");
        }
    }

    private WindowInfo? ValidateFrontmostForInput()
    {
        var fg = WindowsInterop.GetFrontmostWindow();
        if (fg is null) return null;

        var (allowed, reason) = _policy.Evaluate(fg.Pid, fg.AppId, fg.AppName, mutating: true);
        if (!allowed)
            throw RpcException.PolicyDenied(reason ?? "Foreground window is blocked by policy.");

        var selfRid = WindowsInterop.GetSelfIntegrityRid();
        if (fg.Elevated || CoordinateMath.IsUipiBlocked(selfRid, fg.IntegrityRid))
            throw RpcException.UipiBlocked($"Foreground window '{fg.AppName}' runs elevated ({fg.IntegrityLevel}); Windows UIPI blocks SendInput.");

        return fg;
    }

    private void EnsureNotKilled()
    {
        if (_killSwitch.IsKilled)
            throw RpcException.Killed();
    }

    private Dictionary<string, object?> ActionOk(string action, string detail)
    {
        var fg = WindowsInterop.GetFrontmostWindow();
        return new Dictionary<string, object?>
        {
            ["ok"] = true,
            ["action"] = action,
            ["detail"] = detail,
            ["frontmost_window"] = fg is null ? null : WindowsInterop.WindowToDto(fg, _policy)
        };
    }

    /// <summary>
    /// Force-release all common modifier keys (called on kill switch engagement so no modifier stays stuck).
    /// </summary>
    public static void ReleaseAllModifiers()
    {
        ushort[] mods = { VK_CONTROL, VK_LCONTROL, VK_RCONTROL, VK_MENU, VK_LMENU, VK_RMENU, VK_SHIFT, VK_LSHIFT, VK_RSHIFT, VK_LWIN, VK_RWIN };
        var inputs = new INPUT[mods.Length];
        for (var i = 0; i < mods.Length; i++)
            inputs[i] = MakeKeyInput(mods[i], keyUp: true);
        try
        {
            SendInput((uint)inputs.Length, inputs, Marshal.SizeOf<INPUT>());
        }
        catch
        {
            // Best-effort cleanup
        }
    }

    private static List<ushort> MapModifiersToVks(IEnumerable<string>? modifiers)
    {
        var list = new List<ushort>();
        if (modifiers is null) return list;
        foreach (var raw in modifiers)
        {
            if (TryMapModifierToVk(raw.Trim().ToLowerInvariant(), out var vk) && !list.Contains(vk))
                list.Add(vk);
        }
        return list;
    }

    private static void PressModifiers(List<ushort> modVks, List<ushort> heldMods)
    {
        foreach (var vk in modVks)
        {
            SendScanOrVkKey(vk, keyUp: false);
            heldMods.Add(vk);
            Thread.Sleep(15);
        }
    }

    private static void ReleaseModifiers(List<ushort> heldMods)
    {
        for (var i = heldMods.Count - 1; i >= 0; i--)
        {
            try
            {
                SendScanOrVkKey(heldMods[i], keyUp: true);
                Thread.Sleep(10);
            }
            catch
            {
                // Always continue releasing remaining modifiers
            }
        }
        heldMods.Clear();
    }

    private static void SendMouseMove(int vx, int vy) =>
        SendMouseRaw(vx, vy, MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK | MOUSEEVENTF_MOVE, 0);

    private static void SendMouseClick(int vx, int vy, string button)
    {
        var (down, up) = ButtonFlags(button);
        SendMouseRaw(vx, vy, MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK | MOUSEEVENTF_MOVE | down, 0);
        Thread.Sleep(25);
        SendMouseRaw(vx, vy, MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK | MOUSEEVENTF_MOVE | up, 0);
    }

    private static (uint Down, uint Up) ButtonFlags(string button) => button switch
    {
        "right" => (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP),
        "middle" => (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP),
        _ => (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP)
    };

    private static void SendMouseRaw(int vx, int vy, uint flags, int mouseData)
    {
        var input = new INPUT
        {
            type = INPUT_MOUSE,
            u = new INPUTUNION
            {
                mi = new MOUSEINPUT
                {
                    dx = vx,
                    dy = vy,
                    mouseData = unchecked((uint)mouseData),
                    dwFlags = flags,
                    time = 0,
                    dwExtraInfo = IntPtr.Zero
                }
            }
        };
        SendInputsChecked(new[] { input });
    }

    private static void SendMouseWheel(uint wheelFlag, int delta)
    {
        var input = new INPUT
        {
            type = INPUT_MOUSE,
            u = new INPUTUNION
            {
                mi = new MOUSEINPUT
                {
                    dx = 0,
                    dy = 0,
                    mouseData = unchecked((uint)delta),
                    dwFlags = wheelFlag,
                    time = 0,
                    dwExtraInfo = IntPtr.Zero
                }
            }
        };
        SendInputsChecked(new[] { input });
    }

    private static void SendVirtualKeyTap(ushort vk)
    {
        SendScanOrVkKey(vk, keyUp: false);
        Thread.Sleep(15);
        SendScanOrVkKey(vk, keyUp: true);
    }

    private static void SendScanOrVkKey(ushort vk, bool keyUp)
    {
        var input = MakeKeyInput(vk, keyUp);
        SendInputsChecked(new[] { input });
    }

    private static INPUT MakeKeyInput(ushort vk, bool keyUp)
    {
        var fg = WindowsInterop.GetForegroundWindow();
        var fgThreadId = fg != IntPtr.Zero ? WindowsInterop.GetWindowThreadProcessId(fg, out _) : 0u;
        var layout = GetKeyboardLayout(fgThreadId);
        var scan = (ushort)(MapVirtualKeyExW(vk, MAPVK_VK_TO_VSC, layout) & 0xFF);
        var flags = keyUp ? KEYEVENTF_KEYUP : 0u;
        if (IsExtendedKey(vk))
            flags |= KEYEVENTF_EXTENDEDKEY;
        if (scan != 0 && vk is not (VK_LWIN or VK_RWIN))
            flags |= KEYEVENTF_SCANCODE;

        return new INPUT
        {
            type = INPUT_KEYBOARD,
            u = new INPUTUNION
            {
                ki = new KEYBDINPUT
                {
                    wVk = (flags & KEYEVENTF_SCANCODE) != 0 ? (ushort)0 : vk,
                    wScan = scan,
                    dwFlags = flags,
                    time = 0,
                    dwExtraInfo = IntPtr.Zero
                }
            }
        };
    }

    private static INPUT MakeUnicodeInput(char ch, bool keyUp) =>
        new()
        {
            type = INPUT_KEYBOARD,
            u = new INPUTUNION
            {
                ki = new KEYBDINPUT
                {
                    wVk = 0,
                    wScan = ch,
                    dwFlags = KEYEVENTF_UNICODE | (keyUp ? KEYEVENTF_KEYUP : 0u),
                    time = 0,
                    dwExtraInfo = IntPtr.Zero
                }
            }
        };

    private static void SendInputsChecked(INPUT[] inputs)
    {
        var sent = SendInput((uint)inputs.Length, inputs, Marshal.SizeOf<INPUT>());
        if (sent == 0)
        {
            var err = Marshal.GetLastWin32Error();
            if (err == 5)
                throw RpcException.UipiBlocked("SendInput returned ERROR_ACCESS_DENIED (blocked by Windows UIPI).");
            throw new RpcException(RpcErrorCodes.InternalError, $"SendInput failed (Win32 error {err}).");
        }
    }

    private static bool IsExtendedKey(ushort vk) => vk is
        VK_INSERT or VK_DELETE or VK_HOME or VK_END or VK_PRIOR or VK_NEXT or
        VK_LEFT or VK_UP or VK_RIGHT or VK_DOWN or
        VK_RCONTROL or VK_RMENU or VK_LWIN or VK_RWIN or VK_APPS or VK_DIVIDE or VK_NUMLOCK or VK_SNAPSHOT;

    private static bool TryMapModifierToVk(string canonicalMod, out ushort vk)
    {
        vk = canonicalMod switch
        {
            "ctrl" => VK_CONTROL,
            "alt" => VK_MENU,
            "shift" => VK_SHIFT,
            "meta" or "win" or "cmd" => VK_LWIN,
            _ => 0
        };
        return vk != 0;
    }

    private static bool TryMapCanonicalKeyToVk(string key, out ushort vk)
    {
        if (key.Length == 1)
        {
            var c = char.ToUpperInvariant(key[0]);
            if (c is >= 'A' and <= 'Z') { vk = c; return true; }
            if (c is >= '0' and <= '9') { vk = c; return true; }
            vk = c switch
            {
                '-' => 0xBD,
                '=' => 0xBB,
                '[' => 0xDB,
                ']' => 0xDD,
                '\\' => 0xDC,
                ';' => 0xBA,
                '\'' => 0xDE,
                ',' => 0xBC,
                '.' => 0xBE,
                '/' => 0xBF,
                '`' => 0xC0,
                _ => 0
            };
            if (vk != 0) return true;
        }

        vk = key switch
        {
            "enter" => VK_RETURN,
            "tab" => VK_TAB,
            "escape" => VK_ESCAPE,
            "space" => VK_SPACE,
            "backspace" => VK_BACK,
            "delete" => VK_DELETE,
            "insert" => VK_INSERT,
            "home" => VK_HOME,
            "end" => VK_END,
            "pageup" => VK_PRIOR,
            "pagedown" => VK_NEXT,
            "left" => VK_LEFT,
            "up" => VK_UP,
            "right" => VK_RIGHT,
            "down" => VK_DOWN,
            "capslock" => 0x14,
            "printscreen" => VK_SNAPSHOT,
            "f1" => 0x70, "f2" => 0x71, "f3" => 0x72, "f4" => 0x73,
            "f5" => 0x74, "f6" => 0x75, "f7" => 0x76, "f8" => 0x77,
            "f9" => 0x78, "f10" => 0x79, "f11" => 0x7A, "f12" => 0x7B,
            "ctrl" => VK_CONTROL,
            "alt" => VK_MENU,
            "shift" => VK_SHIFT,
            "meta" or "win" or "cmd" or "command" or "super" or "windows" => VK_LWIN,
            _ => 0
        };
        return vk != 0;
    }

    // ---- Virtual Key Constants & SendInput Structs ----

    private const ushort VK_BACK = 0x08;
    private const ushort VK_TAB = 0x09;
    private const ushort VK_RETURN = 0x0D;
    private const ushort VK_SHIFT = 0x10;
    private const ushort VK_CONTROL = 0x11;
    private const ushort VK_MENU = 0x12;
    private const ushort VK_ESCAPE = 0x1B;
    private const ushort VK_SPACE = 0x20;
    private const ushort VK_PRIOR = 0x21;
    private const ushort VK_NEXT = 0x22;
    private const ushort VK_END = 0x23;
    private const ushort VK_HOME = 0x24;
    private const ushort VK_LEFT = 0x25;
    private const ushort VK_UP = 0x26;
    private const ushort VK_RIGHT = 0x27;
    private const ushort VK_DOWN = 0x28;
    private const ushort VK_SNAPSHOT = 0x2C;
    private const ushort VK_INSERT = 0x2D;
    private const ushort VK_DELETE = 0x2E;
    private const ushort VK_LWIN = 0x5B;
    private const ushort VK_RWIN = 0x5C;
    private const ushort VK_APPS = 0x5D;
    private const ushort VK_DIVIDE = 0x6F;
    private const ushort VK_NUMLOCK = 0x90;
    private const ushort VK_LSHIFT = 0xA0;
    private const ushort VK_RSHIFT = 0xA1;
    private const ushort VK_LCONTROL = 0xA2;
    private const ushort VK_RCONTROL = 0xA3;
    private const ushort VK_LMENU = 0xA4;
    private const ushort VK_RMENU = 0xA5;

    [StructLayout(LayoutKind.Sequential)]
    private struct INPUT
    {
        public uint type;
        public INPUTUNION u;
    }

    [StructLayout(LayoutKind.Explicit)]
    private struct INPUTUNION
    {
        [FieldOffset(0)] public MOUSEINPUT mi;
        [FieldOffset(0)] public KEYBDINPUT ki;
        [FieldOffset(0)] public HARDWAREINPUT hi;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MOUSEINPUT
    {
        public int dx;
        public int dy;
        public uint mouseData;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct KEYBDINPUT
    {
        public ushort wVk;
        public ushort wScan;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct HARDWAREINPUT
    {
        public uint uMsg;
        public ushort wParamL;
        public ushort wParamH;
    }

    [DllImport("user32.dll", SetLastError = true)]
    private static extern uint SendInput(uint nInputs, [In] INPUT[] pInputs, int cbSize);

    [DllImport("user32.dll")]
    private static extern uint MapVirtualKeyExW(uint uCode, uint uMapType, IntPtr dwhkl);

    [DllImport("user32.dll")]
    private static extern IntPtr GetKeyboardLayout(uint idThread);
}
