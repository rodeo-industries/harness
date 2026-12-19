using System.Diagnostics;
using System.Runtime.InteropServices;

namespace CordisComputerUse;

/// <summary>
/// COM UI Automation engine running inline on the helper's STA work thread using
/// IUIAutomation + IUIAutomationCacheRequest, strict IsPassword masking ("••••"),
/// 8-snapshot epoch ring buffer with explicit Marshal.ReleaseComObject,
/// RuntimeId + drift STALE_REF validation, and semantic control pattern execution.
/// </summary>
public sealed class UiaEngine : IDisposable
{
    public const int MaxCachedSnapshots = 8;
    public const double MaxBoundsDriftPixels = 160.0;
    public const string MaskedPasswordValue = "••••";

    private readonly LinkedList<SnapshotEpoch> _epochs = new();
    private readonly Dictionary<string, SnapshotEpoch> _epochById = new(StringComparer.Ordinal);
    private readonly string _bootTag;
    private long _nextEpoch;
    private IUIAutomation? _automation;
    private bool _disposed;

    public string BootTag => _bootTag;

    public UiaEngine(string? bootTag = null)
    {
        _bootTag = string.IsNullOrWhiteSpace(bootTag) ? CoordinateMath.ProcessBootTag : bootTag.Trim();
    }

    private IUIAutomation EnsureAutomation()
    {
        if (_disposed)
            throw new RpcException(RpcErrorCodes.InternalError, "UIA engine is disposed.");
        if (_automation is not null)
            return _automation;
        if (!OperatingSystem.IsWindows())
            throw new RpcException(RpcErrorCodes.InternalError, "COM IUIAutomation is unavailable on this OS.");

        try
        {
            var uiaType = Type.GetTypeFromCLSID(UiaSdkConstants.CUIAutomationGuid, throwOnError: true)!;
            _automation = (IUIAutomation)Activator.CreateInstance(uiaType)!;
            return _automation;
        }
        catch (Exception ex)
        {
            throw new RpcException(RpcErrorCodes.InternalError, $"COM IUIAutomation initialization failed: {ex.Message}");
        }
    }

    public Dictionary<string, object?> Snapshot(
        WindowInfo targetWindow,
        bool interactiveOnly,
        int maxDepth,
        int maxNodes,
        string? query,
        int timeoutMs = 2500)
    {
        if (targetWindow.Minimized || targetWindow.Bounds.IsEmpty)
            throw RpcException.WindowUnavailable($"Window {targetWindow.WindowId} is minimized or has empty geometry.");

        var clampedDepth = Math.Clamp(maxDepth, 1, 15);
        var clampedNodes = Math.Clamp(maxNodes, 10, 400);
        var clampedTimeout = Math.Clamp(timeoutMs, 500, 10000);
        var filterQuery = string.IsNullOrWhiteSpace(query) ? null : query.Trim();

        var sw = Stopwatch.StartNew();
        var uia = EnsureAutomation();

        // Build IUIAutomationCacheRequest so subtree properties & patterns are fetched in bulk
        CheckHr(uia.CreateCacheRequest(out var cacheReq), "CreateCacheRequest");
        IUIAutomationCondition? trueCond = null;
        IUIAutomationElement? root = null;
        var entries = new Dictionary<int, CachedElementEntry>();
        var queue = new Queue<(IUIAutomationElement Element, int Depth, bool OwnReference)>();
        var epochStored = false;
        try
        {
            CheckHr(uia.CreateTrueCondition(out trueCond), "CreateTrueCondition");
            ConfigureCacheRequest(cacheReq, trueCond, TreeScope.Subtree);

            var hrRoot = uia.ElementFromHandleBuildCache(targetWindow.Hwnd, cacheReq, out root);
            if (hrRoot != 0 || root is null)
                throw RpcException.WindowUnavailable($"Could not acquire UIA root for window {targetWindow.WindowId} (HRESULT 0x{hrRoot:X8}).");

            var epochSeq = Interlocked.Increment(ref _nextEpoch);
            var snapshotId = CoordinateMath.FormatSnapshotId(_bootTag, epochSeq);
            var serializedElements = new List<Dictionary<string, object?>>();
            var truncated = false;
            var elementIndex = 0;

            queue.Enqueue((root, 0, false));

            while (queue.Count > 0)
            {
                if (sw.ElapsedMilliseconds >= clampedTimeout || serializedElements.Count >= clampedNodes)
                {
                    truncated = true;
                    while (queue.Count > 0)
                    {
                        var leftover = queue.Dequeue();
                        if (leftover.OwnReference) ReleaseCom(leftover.Element);
                    }
                    break;
                }

                var (el, depth, ownsRef) = queue.Dequeue();
                var retained = false;

                try
                {
                    var node = ExtractCachedNode(el);
                    if (ShouldIncludeNode(node, interactiveOnly, filterQuery))
                    {
                        elementIndex++;
                        var refId = $"@{snapshotId}:e{elementIndex}";
                        var runtimeId = TryGetRuntimeId(el);

                        entries[elementIndex] = new CachedElementEntry(
                            el, runtimeId, node.ControlType, node.Bounds, targetWindow.Hwnd, targetWindow.Pid);
                        retained = true;

                        serializedElements.Add(new Dictionary<string, object?>
                        {
                            ["ref"] = refId,
                            ["role"] = node.Role,
                            ["name"] = node.Name,
                            ["automation_id"] = string.IsNullOrEmpty(node.AutomationId) ? null : node.AutomationId,
                            ["value"] = node.Value,
                            ["enabled"] = node.Enabled,
                            ["focused"] = node.Focused,
                            ["actions"] = node.Actions,
                            ["bounds"] = node.Bounds,
                            ["depth"] = depth
                        });
                    }

                    if (depth < clampedDepth && !truncated && el.GetCachedChildren(out var children) == 0 && children is not null)
                    {
                        try
                        {
                            if (children.get_Length(out var len) == 0 && len > 0)
                            {
                                for (var i = 0; i < len; i++)
                                {
                                    if (children.GetElement(i, out var child) == 0 && child is not null)
                                        queue.Enqueue((child, depth + 1, true));
                                }
                            }
                        }
                        finally { ReleaseCom(children); }
                    }
                }
                finally
                {
                    if (!retained && ownsRef) ReleaseCom(el);
                }
            }

            StoreEpoch(new SnapshotEpoch(snapshotId, targetWindow.Hwnd, targetWindow.Pid, entries));
            epochStored = true;

            return new Dictionary<string, object?>
            {
                ["snapshot_id"] = snapshotId,
                ["window"] = new Dictionary<string, object?>
                {
                    ["window_id"] = targetWindow.WindowId,
                    ["pid"] = targetWindow.Pid,
                    ["app_name"] = targetWindow.AppName,
                    ["app_id"] = targetWindow.AppId,
                    ["title"] = targetWindow.Title,
                    ["bounds"] = targetWindow.Bounds,
                    ["focused"] = targetWindow.Focused,
                    ["elevated"] = targetWindow.Elevated
                },
                ["truncated"] = truncated,
                ["element_count"] = serializedElements.Count,
                ["elements"] = serializedElements
            };
        }
        finally
        {
            while (queue.Count > 0)
            {
                var leftover = queue.Dequeue();
                if (leftover.OwnReference) ReleaseCom(leftover.Element);
            }
            if (!epochStored)
            {
                foreach (var entry in entries.Values)
                {
                    if (!ReferenceEquals(entry.Element, root))
                        ReleaseCom(entry.Element);
                }
                entries.Clear();
                ReleaseCom(root);
            }
            else if (root is not null && !entries.Values.Any(v => ReferenceEquals(v.Element, root)))
            {
                ReleaseCom(root);
            }
            ReleaseCom(trueCond);
            ReleaseCom(cacheReq);
        }
    }

    public Dictionary<string, object?> PerformSemanticAction(
        string action,
        string refStr,
        string? value,
        string? direction,
        int amount,
        int dx,
        int dy,
        CoordinateMath.DriverPolicy policy)
    {
        if (!CoordinateMath.TryParseSnapshotRef(refStr, out var snapshotId, out _, out var elemIdx))
            throw RpcException.InvalidParams($"Invalid snapshot ref '{refStr}'. Expected format '@s<bootTag>_<epoch>:e<index>'.");

        EnsureAutomation();

        if (!_epochById.TryGetValue(snapshotId, out var epoch))
            throw RpcException.StaleRef($"Snapshot '{snapshotId}' has expired or belongs to a previous helper session (only last {MaxCachedSnapshots} snapshots are retained). Re-run computer_snapshot.");

        if (!epoch.Entries.TryGetValue(elemIdx, out var entry))
            throw RpcException.StaleRef($"Element '{refStr}' not found in snapshot '{snapshotId}'. Re-run computer_snapshot.");

        if (!WindowsInterop.IsWindow(entry.Hwnd) || WindowsInterop.IsWindowCloaked(entry.Hwnd))
            throw RpcException.StaleRef($"Window for '{refStr}' is no longer available.");

        var winInfo = WindowsInterop.GetWindowInfo(entry.Hwnd);
        if (winInfo is null || winInfo.Pid != entry.Pid)
            throw RpcException.StaleRef($"Window ownership changed for '{refStr}'. Re-run computer_snapshot.");

        var (allowed, reason) = policy.Evaluate(winInfo.Pid, winInfo.AppId, winInfo.AppName, mutating: true);
        if (!allowed)
            throw RpcException.PolicyDenied(reason ?? "Target window is denied by policy.");

        if (winInfo.Elevated)
            throw RpcException.UipiBlocked($"Window '{winInfo.AppName}' runs elevated ({winInfo.IntegrityLevel} integrity); UIPI blocks automation. Please complete this step manually.");

        ValidateElementStaleness(entry, refStr);

        var detail = action switch
        {
            "ax_press" => ExecutePress(entry.Element),
            "ax_set_value" => ExecuteSetValue(entry.Element, value ?? string.Empty),
            "ax_focus" => ExecuteFocus(entry.Element),
            "ax_scroll" => ExecuteScroll(entry.Element, direction, amount, dx, dy),
            _ => throw RpcException.InvalidParams($"Unsupported semantic action: {action}")
        };

        var fg = WindowsInterop.GetFrontmostWindow();
        return new Dictionary<string, object?>
        {
            ["ok"] = true,
            ["action"] = action,
            ["ref"] = refStr,
            ["detail"] = detail,
            ["frontmost_window"] = fg is null ? null : WindowsInterop.WindowToDto(fg, policy)
        };
    }

    private static string ExecuteFocus(IUIAutomationElement el)
    {
        CheckHr(el.SetFocus(), "SetFocus");
        return "Focused element via UIA SetFocus.";
    }

    private static void ValidateElementStaleness(CachedElementEntry entry, string refStr)
    {
        var liveRuntimeId = TryGetRuntimeId(entry.Element);
        if (liveRuntimeId is null || liveRuntimeId.Length == 0)
            throw RpcException.StaleRef($"Element '{refStr}' vanished from the UIA tree. Re-run computer_snapshot.");

        if (entry.RuntimeId is { Length: > 0 } origId &&
            (origId.Length != liveRuntimeId.Length || !origId.SequenceEqual(liveRuntimeId)))
            throw RpcException.StaleRef($"Element '{refStr}' RuntimeId no longer matches. Re-run computer_snapshot.");

        if (entry.Element.GetCurrentPropertyValue(UiaSdkConstants.UIA_ControlTypePropertyId, out var ctObj) == 0 &&
            ctObj is int liveCt && liveCt != entry.ControlType)
            throw RpcException.StaleRef($"Element '{refStr}' control type changed. Re-run computer_snapshot.");

        if (entry.Element.GetCurrentPropertyValue(UiaSdkConstants.UIA_BoundingRectanglePropertyId, out var rectObj) == 0 &&
            TryDecodeRect(rectObj, out var liveBounds) && !liveBounds.IsEmpty && !entry.Bounds.IsEmpty)
        {
            var drift = CoordinateMath.RectCenterDrift(entry.Bounds, liveBounds);
            if (drift > MaxBoundsDriftPixels)
                throw RpcException.StaleRef($"Element '{refStr}' moved by {Math.Round(drift)}px since snapshot. Re-run computer_snapshot.");
        }
    }

    private static string ExecutePress(IUIAutomationElement el)
    {
        if (TryGetPattern<IUIAutomationInvokePattern>(el, UiaSdkConstants.UIA_InvokePatternId, out var invoke) && invoke is not null)
        {
            try { CheckHr(invoke.Invoke(), "InvokePattern.Invoke"); return "Executed InvokePattern.Invoke."; }
            finally { ReleaseCom(invoke); }
        }
        if (TryGetPattern<IUIAutomationTogglePattern>(el, UiaSdkConstants.UIA_TogglePatternId, out var toggle) && toggle is not null)
        {
            try { CheckHr(toggle.Toggle(), "TogglePattern.Toggle"); return "Executed TogglePattern.Toggle."; }
            finally { ReleaseCom(toggle); }
        }
        if (TryGetPattern<IUIAutomationExpandCollapsePattern>(el, UiaSdkConstants.UIA_ExpandCollapsePatternId, out var exp) && exp is not null)
        {
            try
            {
                exp.get_CurrentExpandCollapseState(out var state);
                if (state == ExpandCollapseState.Expanded)
                {
                    CheckHr(exp.Collapse(), "ExpandCollapsePattern.Collapse");
                    return "Executed ExpandCollapsePattern.Collapse.";
                }
                CheckHr(exp.Expand(), "ExpandCollapsePattern.Expand");
                return "Executed ExpandCollapsePattern.Expand.";
            }
            finally { ReleaseCom(exp); }
        }
        if (TryGetPattern<IUIAutomationSelectionItemPattern>(el, UiaSdkConstants.UIA_SelectionItemPatternId, out var sel) && sel is not null)
        {
            try { CheckHr(sel.Select(), "SelectionItemPattern.Select"); return "Executed SelectionItemPattern.Select."; }
            finally { ReleaseCom(sel); }
        }
        if (TryGetPattern<IUIAutomationWindowPattern>(el, UiaSdkConstants.UIA_WindowPatternId, out var winPat) && winPat is not null)
        {
            try { CheckHr(winPat.SetWindowVisualState(WindowVisualState.Normal), "WindowPattern.SetWindowVisualState"); return "Executed WindowPattern.SetWindowVisualState(Normal)."; }
            finally { ReleaseCom(winPat); }
        }

        throw new RpcException(RpcErrorCodes.InvalidParams, "Element does not support Invoke, Toggle, ExpandCollapse, SelectionItem, or Window UIA pattern; use pixel click fallback.");
    }

    private static string ExecuteSetValue(IUIAutomationElement el, string value)
    {
        if (TryGetPattern<IUIAutomationValuePattern>(el, UiaSdkConstants.UIA_ValuePatternId, out var valPat) && valPat is not null)
        {
            try
            {
                if (valPat.get_CurrentIsReadOnly(out var isReadOnly) == 0 && isReadOnly != 0)
                    throw new RpcException(RpcErrorCodes.PolicyDenied, "Target control ValuePattern is read-only.");
                CheckHr(valPat.SetValue(value), "ValuePattern.SetValue");
                return $"Set value via ValuePattern ({value.Length} chars).";
            }
            finally { ReleaseCom(valPat); }
        }

        throw new RpcException(RpcErrorCodes.InvalidParams, "Element does not support UIA ValuePattern; focus and use type_text fallback.");
    }

    private static string ExecuteScroll(IUIAutomationElement el, string? direction, int amount, int dx, int dy)
    {
        if (TryGetPattern<IUIAutomationScrollPattern>(el, UiaSdkConstants.UIA_ScrollPatternId, out var scroll) && scroll is not null)
        {
            try
            {
                var hAmt = ScrollAmount.NoAmount;
                var vAmt = ScrollAmount.NoAmount;
                var repeat = 1;
                string summary;

                if (dx != 0 || dy != 0)
                {
                    if (dx > 0) hAmt = Math.Abs(dx) >= 3 ? ScrollAmount.LargeIncrement : ScrollAmount.SmallIncrement;
                    else if (dx < 0) hAmt = Math.Abs(dx) >= 3 ? ScrollAmount.LargeDecrement : ScrollAmount.SmallDecrement;

                    if (dy > 0) vAmt = Math.Abs(dy) >= 3 ? ScrollAmount.LargeDecrement : ScrollAmount.SmallDecrement;
                    else if (dy < 0) vAmt = Math.Abs(dy) >= 3 ? ScrollAmount.LargeIncrement : ScrollAmount.SmallIncrement;

                    var mag = Math.Max(Math.Abs(dx), Math.Abs(dy));
                    repeat = mag >= 3 ? 1 : Math.Clamp(mag, 1, 5);
                    summary = $"dx={dx}, dy={dy}";
                }
                else
                {
                    var steps = Math.Clamp(Math.Abs(amount == 0 ? 1 : amount), 1, 10);
                    var large = steps >= 3;
                    var dir = (direction ?? "down").Trim().ToLowerInvariant();
                    switch (dir)
                    {
                        case "up":
                            vAmt = large ? ScrollAmount.LargeDecrement : ScrollAmount.SmallDecrement;
                            break;
                        case "down":
                            vAmt = large ? ScrollAmount.LargeIncrement : ScrollAmount.SmallIncrement;
                            break;
                        case "left":
                            hAmt = large ? ScrollAmount.LargeDecrement : ScrollAmount.SmallDecrement;
                            break;
                        case "right":
                            hAmt = large ? ScrollAmount.LargeIncrement : ScrollAmount.SmallIncrement;
                            break;
                        default:
                            vAmt = ScrollAmount.SmallIncrement;
                            break;
                    }
                    repeat = large ? 1 : steps;
                    summary = dir;
                }

                for (var i = 0; i < repeat; i++)
                {
                    CheckHr(scroll.Scroll(hAmt, vAmt), "ScrollPattern.Scroll");
                }
                return $"Scrolled ({summary}) via UIA ScrollPattern.";
            }
            finally { ReleaseCom(scroll); }
        }

        throw new RpcException(RpcErrorCodes.InvalidParams, "Element does not support UIA ScrollPattern; use pixel scroll fallback.");
    }

    private static bool TryGetPattern<TPattern>(IUIAutomationElement el, int patternId, out TPattern? pattern)
        where TPattern : class
    {
        pattern = null;
        if (el.GetCurrentPattern(patternId, out var raw) == 0 && raw is not null)
        {
            pattern = raw as TPattern;
            if (pattern is null)
                ReleaseCom(raw);
            return pattern is not null;
        }
        return false;
    }

    private static void ConfigureCacheRequest(IUIAutomationCacheRequest req, IUIAutomationCondition filter, TreeScope scope)
    {
        CheckHr(req.put_TreeScope(scope), "CacheRequest.put_TreeScope");
        CheckHr(req.put_TreeFilter(filter), "CacheRequest.put_TreeFilter");
        CheckHr(req.put_AutomationElementMode(AutomationElementMode.Full), "CacheRequest.put_AutomationElementMode");

        int[] props =
        {
            UiaSdkConstants.UIA_ControlTypePropertyId,
            UiaSdkConstants.UIA_NamePropertyId,
            UiaSdkConstants.UIA_AutomationIdPropertyId,
            UiaSdkConstants.UIA_BoundingRectanglePropertyId,
            UiaSdkConstants.UIA_IsEnabledPropertyId,
            UiaSdkConstants.UIA_IsPasswordPropertyId,
            UiaSdkConstants.UIA_HasKeyboardFocusPropertyId,
            UiaSdkConstants.UIA_IsOffscreenPropertyId,
            UiaSdkConstants.UIA_ValueValuePropertyId,
            UiaSdkConstants.UIA_ToggleToggleStatePropertyId,
            UiaSdkConstants.UIA_IsInvokePatternAvailablePropertyId,
            UiaSdkConstants.UIA_IsValuePatternAvailablePropertyId,
            UiaSdkConstants.UIA_IsTogglePatternAvailablePropertyId,
            UiaSdkConstants.UIA_IsSelectionItemPatternAvailablePropertyId,
            UiaSdkConstants.UIA_IsExpandCollapsePatternAvailablePropertyId,
            UiaSdkConstants.UIA_IsScrollPatternAvailablePropertyId,
            UiaSdkConstants.UIA_IsWindowPatternAvailablePropertyId
        };

        foreach (var p in props)
            CheckHr(req.AddProperty(p), $"CacheRequest.AddProperty({p})");
    }

    private sealed record ExtractedNode(
        int ControlType,
        string Role,
        string Name,
        string AutomationId,
        string? Value,
        bool Enabled,
        bool Focused,
        bool Offscreen,
        bool IsPassword,
        List<string> Actions,
        RectDto Bounds);

    private static ExtractedNode ExtractCachedNode(IUIAutomationElement el)
    {
        var ct = GetCachedInt(el, UiaSdkConstants.UIA_ControlTypePropertyId, 0);
        var name = GetCachedString(el, UiaSdkConstants.UIA_NamePropertyId);
        var autoId = GetCachedString(el, UiaSdkConstants.UIA_AutomationIdPropertyId);
        var enabled = GetCachedBool(el, UiaSdkConstants.UIA_IsEnabledPropertyId, true);
        var focused = GetCachedBool(el, UiaSdkConstants.UIA_HasKeyboardFocusPropertyId, false);
        var offscreen = GetCachedBool(el, UiaSdkConstants.UIA_IsOffscreenPropertyId, false);
        var isPassword = GetCachedBool(el, UiaSdkConstants.UIA_IsPasswordPropertyId, false);

        var bounds = new RectDto(0, 0, 0, 0);
        if (el.GetCachedPropertyValue(UiaSdkConstants.UIA_BoundingRectanglePropertyId, out var rectObj) == 0)
            TryDecodeRect(rectObj, out bounds);

        string? value = null;
        if (isPassword)
        {
            value = MaskedPasswordValue;
        }
        else
        {
            var rawVal = GetCachedString(el, UiaSdkConstants.UIA_ValueValuePropertyId);
            if (!string.IsNullOrEmpty(rawVal))
            {
                value = rawVal.Length > 256 ? rawVal[..256] + "…" : rawVal;
            }
            else if (el.GetCachedPropertyValue(UiaSdkConstants.UIA_ToggleToggleStatePropertyId, out var toggleObj) == 0 && toggleObj is int ts)
            {
                value = ts switch { 0 => "off", 1 => "on", 2 => "indeterminate", _ => null };
            }
        }

        var actions = new List<string>();
        if (GetCachedBool(el, UiaSdkConstants.UIA_IsInvokePatternAvailablePropertyId, false)) actions.Add("press");
        if (GetCachedBool(el, UiaSdkConstants.UIA_IsValuePatternAvailablePropertyId, false)) actions.Add("set_value");
        if (GetCachedBool(el, UiaSdkConstants.UIA_IsTogglePatternAvailablePropertyId, false)) actions.Add("toggle");
        if (GetCachedBool(el, UiaSdkConstants.UIA_IsSelectionItemPatternAvailablePropertyId, false)) actions.Add("select");
        if (GetCachedBool(el, UiaSdkConstants.UIA_IsExpandCollapsePatternAvailablePropertyId, false)) actions.Add("expand_collapse");
        if (GetCachedBool(el, UiaSdkConstants.UIA_IsScrollPatternAvailablePropertyId, false)) actions.Add("scroll");
        if (GetCachedBool(el, UiaSdkConstants.UIA_IsWindowPatternAvailablePropertyId, false)) actions.Add("window");

        return new ExtractedNode(
            ct,
            ControlTypeToRole(ct),
            name.Length > 200 ? name[..200] + "…" : name,
            autoId,
            value,
            enabled,
            focused,
            offscreen,
            isPassword,
            actions,
            bounds);
    }

    private static bool ShouldIncludeNode(ExtractedNode node, bool interactiveOnly, string? query)
    {
        if (node.Offscreen && node.Bounds.IsEmpty)
            return false;

        if (query is not null)
        {
            var match = node.Name.Contains(query, StringComparison.OrdinalIgnoreCase)
                || node.Role.Contains(query, StringComparison.OrdinalIgnoreCase)
                || node.AutomationId.Contains(query, StringComparison.OrdinalIgnoreCase)
                || (!node.IsPassword && (node.Value?.Contains(query, StringComparison.OrdinalIgnoreCase) ?? false));
            if (!match) return false;
        }

        if (!interactiveOnly)
            return true;

        if (node.Actions.Count > 0)
            return true;

        return node.Role is "button" or "edit" or "checkbox" or "radio" or "combobox" or "hyperlink"
            or "listitem" or "menuitem" or "tabitem" or "treeitem" or "slider" or "spinner" or "document";
    }

    private static int[]? TryGetRuntimeId(IUIAutomationElement el)
    {
        try
        {
            if (el.GetRuntimeId(out var arr) == 0 && arr is not null)
                return arr;
        }
        catch
        {
            // Element may have already detached
        }
        return null;
    }

    private static string GetCachedString(IUIAutomationElement el, int propId)
    {
        if (el.GetCachedPropertyValue(propId, out var val) == 0 && val is string s)
            return s;
        return string.Empty;
    }

    private static int GetCachedInt(IUIAutomationElement el, int propId, int fallback)
    {
        if (el.GetCachedPropertyValue(propId, out var val) == 0 && val is int n)
            return n;
        return fallback;
    }

    private static bool GetCachedBool(IUIAutomationElement el, int propId, bool fallback)
    {
        if (el.GetCachedPropertyValue(propId, out var val) == 0)
        {
            if (val is bool b) return b;
            if (val is int n) return n != 0;
        }
        return fallback;
    }

    private static bool TryDecodeRect(object? rectObj, out RectDto rect)
    {
        rect = new RectDto(0, 0, 0, 0);
        if (rectObj is double[] arr && arr.Length == 4)
        {
            if (double.IsNaN(arr[0]) || double.IsInfinity(arr[0]) ||
                double.IsNaN(arr[2]) || double.IsInfinity(arr[2]))
                return false;
            rect = new RectDto(
                (int)Math.Round(arr[0]),
                (int)Math.Round(arr[1]),
                Math.Max(0, (int)Math.Round(arr[2])),
                Math.Max(0, (int)Math.Round(arr[3])));
            return true;
        }
        return false;
    }

    private static string ControlTypeToRole(int ct) => ct switch
    {
        50000 => "button",
        50001 => "calendar",
        50002 => "checkbox",
        50003 => "combobox",
        50004 => "edit",
        50005 => "hyperlink",
        50006 => "image",
        50007 => "listitem",
        50008 => "list",
        50009 => "menu",
        50010 => "menubar",
        50011 => "menuitem",
        50012 => "progressbar",
        50013 => "radio",
        50014 => "scrollbar",
        50015 => "slider",
        50016 => "spinner",
        50017 => "statusbar",
        50018 => "tab",
        50019 => "tabitem",
        50020 => "text",
        50021 => "toolbar",
        50022 => "tooltip",
        50023 => "tree",
        50024 => "treeitem",
        50025 => "custom",
        50026 => "group",
        50027 => "thumb",
        50028 => "datagrid",
        50029 => "dataitem",
        50030 => "document",
        50031 => "splitbutton",
        50032 => "window",
        50033 => "pane",
        50034 => "header",
        50035 => "headeritem",
        50036 => "table",
        50037 => "titlebar",
        50038 => "separator",
        _ => "element"
    };

    private void StoreEpoch(SnapshotEpoch epoch)
    {
        _epochs.AddLast(epoch);
        _epochById[epoch.SnapshotId] = epoch;

        while (_epochs.Count > MaxCachedSnapshots)
        {
            var oldest = _epochs.First!.Value;
            _epochs.RemoveFirst();
            _epochById.Remove(oldest.SnapshotId);
            oldest.ReleaseAllComObjects();
        }
    }

    private static void CheckHr(int hr, string op)
    {
        if (hr < 0)
            throw new RpcException(RpcErrorCodes.InternalError, $"UIA {op} failed with HRESULT 0x{hr:X8}.");
    }

    private static void ReleaseCom(object? comObj)
    {
        if (comObj is null) return;
        try
        {
            if (OperatingSystem.IsWindows() && Marshal.IsComObject(comObj))
                Marshal.ReleaseComObject(comObj);
        }
        catch
        {
            // Best-effort COM release
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        foreach (var epoch in _epochs)
            epoch.ReleaseAllComObjects();
        _epochs.Clear();
        _epochById.Clear();
        ReleaseCom(_automation);
        _automation = null;
    }

    private sealed record CachedElementEntry(
        IUIAutomationElement Element,
        int[]? RuntimeId,
        int ControlType,
        RectDto Bounds,
        IntPtr Hwnd,
        int Pid);

    private sealed class SnapshotEpoch
    {
        public string SnapshotId { get; }
        public IntPtr Hwnd { get; }
        public int Pid { get; }
        public Dictionary<int, CachedElementEntry> Entries { get; }

        public SnapshotEpoch(string snapshotId, IntPtr hwnd, int pid, Dictionary<int, CachedElementEntry> entries)
        {
            SnapshotId = snapshotId;
            Hwnd = hwnd;
            Pid = pid;
            Entries = entries;
        }

        public void ReleaseAllComObjects()
        {
            foreach (var entry in Entries.Values)
                ReleaseCom(entry.Element);
            Entries.Clear();
        }
    }

    // ---- Verified COM UIA Exact Vtable Interfaces (UIAutomationClient.idl / UIAutomationClient.h) ----

    [Flags]
    private enum TreeScope
    {
        None = UiaSdkConstants.TreeScope_None,
        Element = UiaSdkConstants.TreeScope_Element,
        Children = UiaSdkConstants.TreeScope_Children,
        Descendants = UiaSdkConstants.TreeScope_Descendants,
        Parent = UiaSdkConstants.TreeScope_Parent,
        Ancestors = UiaSdkConstants.TreeScope_Ancestors,
        Subtree = UiaSdkConstants.TreeScope_Subtree
    }

    private enum AutomationElementMode
    {
        None = 0,
        Full = 1
    }

    private enum ScrollAmount
    {
        LargeDecrement = 0,
        SmallDecrement = 1,
        NoAmount = 2,
        LargeIncrement = 3,
        SmallIncrement = 4
    }

    private enum ExpandCollapseState
    {
        Collapsed = 0,
        Expanded = 1,
        PartiallyExpanded = 2,
        LeafNode = 3
    }

    private enum WindowVisualState
    {
        Normal = 0,
        Maximized = 1,
        Minimized = 2
    }

    [ComImport, Guid(UiaSdkConstants.IUIAutomationConditionIid), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IUIAutomationCondition { }

    [ComImport, Guid(UiaSdkConstants.IUIAutomationCacheRequestIid), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IUIAutomationCacheRequest
    {
        [PreserveSig] int AddProperty(int propertyId);
        [PreserveSig] int AddPattern(int patternId);
        [PreserveSig] int Clone(out IUIAutomationCacheRequest clonedRequest);
        [PreserveSig] int get_TreeScope(out TreeScope scope);
        [PreserveSig] int put_TreeScope(TreeScope scope);
        [PreserveSig] int get_TreeFilter(out IUIAutomationCondition filter);
        [PreserveSig] int put_TreeFilter(IUIAutomationCondition filter);
        [PreserveSig] int get_AutomationElementMode(out AutomationElementMode mode);
        [PreserveSig] int put_AutomationElementMode(AutomationElementMode mode);
    }

    [ComImport, Guid(UiaSdkConstants.IUIAutomationElementArrayIid), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IUIAutomationElementArray
    {
        [PreserveSig] int get_Length(out int length);
        [PreserveSig] int GetElement(int index, out IUIAutomationElement element);
    }

    [ComImport, Guid(UiaSdkConstants.IUIAutomationElementIid), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IUIAutomationElement
    {
        // Exact vtable slots 3..19 matching UIAutomationClient.h
        [PreserveSig] int SetFocus();
        [PreserveSig] int GetRuntimeId([MarshalAs(UnmanagedType.SafeArray, SafeArraySubType = VarEnum.VT_I4)] out int[] runtimeId);
        [PreserveSig] int FindFirst(TreeScope scope, IUIAutomationCondition condition, out IUIAutomationElement found);
        [PreserveSig] int FindAll(TreeScope scope, IUIAutomationCondition condition, out IUIAutomationElementArray found);
        [PreserveSig] int FindFirstBuildCache(TreeScope scope, IUIAutomationCondition condition, IUIAutomationCacheRequest cacheRequest, out IUIAutomationElement found);
        [PreserveSig] int FindAllBuildCache(TreeScope scope, IUIAutomationCondition condition, IUIAutomationCacheRequest cacheRequest, out IUIAutomationElementArray found);
        [PreserveSig] int BuildUpdatedCache(IUIAutomationCacheRequest cacheRequest, out IUIAutomationElement updatedElement);
        [PreserveSig] int GetCurrentPropertyValue(int propertyId, [MarshalAs(UnmanagedType.Struct)] out object retVal);
        [PreserveSig] int GetCurrentPropertyValueEx(int propertyId, int ignoreDefaultValue, [MarshalAs(UnmanagedType.Struct)] out object retVal);
        [PreserveSig] int GetCachedPropertyValue(int propertyId, [MarshalAs(UnmanagedType.Struct)] out object retVal);
        [PreserveSig] int GetCachedPropertyValueEx(int propertyId, int ignoreDefaultValue, [MarshalAs(UnmanagedType.Struct)] out object retVal);
        [PreserveSig] int GetCurrentPatternAs(int patternId, ref Guid riid, out IntPtr patternObject);
        [PreserveSig] int GetCachedPatternAs(int patternId, ref Guid riid, out IntPtr patternObject);
        [PreserveSig] int GetCurrentPattern(int patternId, [MarshalAs(UnmanagedType.IUnknown)] out object patternObject);
        [PreserveSig] int GetCachedPattern(int patternId, [MarshalAs(UnmanagedType.IUnknown)] out object patternObject);
        [PreserveSig] int GetCachedParent(out IUIAutomationElement parent);
        [PreserveSig] int GetCachedChildren(out IUIAutomationElementArray children);
    }

    [ComImport, Guid(UiaSdkConstants.IUIAutomationIid), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IUIAutomation
    {
        // Exact vtable slots 3..21 matching UIAutomationClient.h
        [PreserveSig] int CompareElements(IUIAutomationElement el1, IUIAutomationElement el2, out int areSame);
        [PreserveSig] int CompareRuntimeIds(IntPtr runtimeId1, IntPtr runtimeId2, out int areSame);
        [PreserveSig] int GetRootElement(out IUIAutomationElement root);
        [PreserveSig] int ElementFromHandle(IntPtr hwnd, out IUIAutomationElement element);
        [PreserveSig] int ElementFromPoint(WindowsInterop.POINT pt, out IUIAutomationElement element);
        [PreserveSig] int GetFocusedElement(out IUIAutomationElement element);
        [PreserveSig] int GetRootElementBuildCache(IUIAutomationCacheRequest cacheRequest, out IUIAutomationElement root);
        [PreserveSig] int ElementFromHandleBuildCache(IntPtr hwnd, IUIAutomationCacheRequest cacheRequest, out IUIAutomationElement element);
        [PreserveSig] int ElementFromPointBuildCache(WindowsInterop.POINT pt, IUIAutomationCacheRequest cacheRequest, out IUIAutomationElement element);
        [PreserveSig] int GetFocusedElementBuildCache(IUIAutomationCacheRequest cacheRequest, out IUIAutomationElement element);
        [PreserveSig] int CreateTreeWalker(IUIAutomationCondition pCondition, out IntPtr walker);
        [PreserveSig] int get_ControlViewWalker(out IntPtr walker);
        [PreserveSig] int get_ContentViewWalker(out IntPtr walker);
        [PreserveSig] int get_RawViewWalker(out IntPtr walker);
        [PreserveSig] int get_RawViewCondition(out IUIAutomationCondition condition);
        [PreserveSig] int get_ControlViewCondition(out IUIAutomationCondition condition);
        [PreserveSig] int get_ContentViewCondition(out IUIAutomationCondition condition);
        [PreserveSig] int CreateCacheRequest(out IUIAutomationCacheRequest cacheRequest);
        [PreserveSig] int CreateTrueCondition(out IUIAutomationCondition newCondition);
    }

    [ComImport, Guid(UiaSdkConstants.IUIAutomationInvokePatternIid), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IUIAutomationInvokePattern
    {
        [PreserveSig] int Invoke();
    }

    [ComImport, Guid(UiaSdkConstants.IUIAutomationValuePatternIid), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IUIAutomationValuePattern
    {
        [PreserveSig] int SetValue([MarshalAs(UnmanagedType.BStr)] string val);
        [PreserveSig] int get_CurrentValue([MarshalAs(UnmanagedType.BStr)] out string retVal);
        [PreserveSig] int get_CurrentIsReadOnly(out int retVal);
    }

    [ComImport, Guid(UiaSdkConstants.IUIAutomationTogglePatternIid), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IUIAutomationTogglePattern
    {
        [PreserveSig] int Toggle();
        [PreserveSig] int get_CurrentToggleState(out int retVal);
    }

    [ComImport, Guid(UiaSdkConstants.IUIAutomationSelectionItemPatternIid), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IUIAutomationSelectionItemPattern
    {
        [PreserveSig] int Select();
        [PreserveSig] int AddToSelection();
        [PreserveSig] int RemoveFromSelection();
        [PreserveSig] int get_CurrentIsSelected(out int retVal);
    }

    [ComImport, Guid(UiaSdkConstants.IUIAutomationExpandCollapsePatternIid), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IUIAutomationExpandCollapsePattern
    {
        [PreserveSig] int Expand();
        [PreserveSig] int Collapse();
        [PreserveSig] int get_CurrentExpandCollapseState(out ExpandCollapseState retVal);
    }

    [ComImport, Guid(UiaSdkConstants.IUIAutomationScrollPatternIid), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IUIAutomationScrollPattern
    {
        [PreserveSig] int Scroll(ScrollAmount horizontalAmount, ScrollAmount verticalAmount);
        [PreserveSig] int SetScrollPercent(double horizontalPercent, double verticalPercent);
    }

    [ComImport, Guid(UiaSdkConstants.IUIAutomationWindowPatternIid), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IUIAutomationWindowPattern
    {
        [PreserveSig] int Close();
        [PreserveSig] int WaitForInputIdle(int milliseconds, out int success);
        [PreserveSig] int SetWindowVisualState(WindowVisualState state);
    }
}
