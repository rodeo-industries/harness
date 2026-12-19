using System.Text.Json;
using CordisComputerUse;
using Xunit;

namespace CordisComputerUse.Tests;

public sealed class ProtocolAndPolicyTests
{
    [Fact]
    public void ErrorCodes_MatchCrossPlatformSpecification()
    {
        Assert.Equal("PERMISSION_DENIED", RpcErrorCodes.SymbolicName(-32001));
        Assert.Equal("STALE_REF", RpcErrorCodes.SymbolicName(-32002));
        Assert.Equal("WINDOW_UNAVAILABLE", RpcErrorCodes.SymbolicName(-32003));
        Assert.Equal("UIPI_BLOCKED", RpcErrorCodes.SymbolicName(-32004));
        Assert.Equal("CAPTURE_TIMEOUT", RpcErrorCodes.SymbolicName(-32005));
        Assert.Equal("POLICY_DENIED", RpcErrorCodes.SymbolicName(-32006));
        Assert.Equal("KILLED", RpcErrorCodes.SymbolicName(-32007));
    }

    [Fact]
    public void ProtocolCodec_SerializesAndParsesJsonRpc20Envelopes()
    {
        var line = """{"jsonrpc":"2.0","id":42,"method":"ax.snapshot","params":{"window_id":"4821","interactive_only":true,"max_depth":8}}""";
        var req = ProtocolCodec.TryParseRequest(line, out var err);
        Assert.Null(err);
        Assert.NotNull(req);
        Assert.Equal("2.0", req!.JsonRpc);
        Assert.Equal("ax.snapshot", req.Method);
        Assert.Equal("4821", ProtocolCodec.GetString(req.Params, "window_id"));
        Assert.True(ProtocolCodec.GetBool(req.Params, false, "interactive_only"));
        Assert.Equal(8, ProtocolCodec.GetInt(req.Params, 1, "max_depth"));

        // Serialize result
        var resultJson = ProtocolCodec.SerializeResult(req.Id, new Dictionary<string, object?>
        {
            ["protocol_version"] = 1,
            ["os"] = "windows"
        });
        using (var doc = JsonDocument.Parse(resultJson))
        {
            Assert.Equal("2.0", doc.RootElement.GetProperty("jsonrpc").GetString());
            Assert.Equal(42, doc.RootElement.GetProperty("id").GetInt32());
            Assert.Equal("windows", doc.RootElement.GetProperty("result").GetProperty("os").GetString());
            Assert.False(doc.RootElement.TryGetProperty("error", out _));
        }

        // Serialize UIPI error
        var errJson = ProtocolCodec.SerializeError(req.Id, RpcException.UipiBlocked("Elevated window"));
        using (var doc = JsonDocument.Parse(errJson))
        {
            var errObj = doc.RootElement.GetProperty("error");
            Assert.Equal(-32004, errObj.GetProperty("code").GetInt32());
            Assert.Equal("UIPI_BLOCKED", errObj.GetProperty("data").GetProperty("error_code").GetString());
        }

        // Serialize kill-switch notification (no id)
        var notifJson = ProtocolCodec.SerializeNotification("event.kill_switch", new Dictionary<string, object?>
        {
            ["hotkey"] = "ctrl+alt+shift+escape"
        });
        using (var doc = JsonDocument.Parse(notifJson))
        {
            Assert.False(doc.RootElement.TryGetProperty("id", out _));
            Assert.Equal("event.kill_switch", doc.RootElement.GetProperty("method").GetString());
            Assert.Equal("ctrl+alt+shift+escape", doc.RootElement.GetProperty("params").GetProperty("hotkey").GetString());
        }
    }

    [Theory]
    [InlineData("meta", "l")]
    [InlineData("meta", "r")]
    [InlineData("meta", "x")]
    [InlineData("ctrl,alt", "delete")]
    [InlineData("ctrl,shift", "escape")]
    public void OsFatalShortcuts_AreBlocked(string modsCsv, string key)
    {
        var mods = new HashSet<string>(modsCsv.Split(',', StringSplitOptions.RemoveEmptyEntries), StringComparer.Ordinal);
        var (allowed, reason) = CoordinateMath.CheckOsFatalShortcut(mods, key, isSelfTarget: false);
        Assert.False(allowed);
        Assert.False(string.IsNullOrWhiteSpace(reason));
    }

    [Fact]
    public void SelfQuitShortcuts_BlockedOnlyOnSelfTarget()
    {
        var alt = new HashSet<string>(StringComparer.Ordinal) { "alt" };
        var meta = new HashSet<string>(StringComparer.Ordinal) { "meta" };

        Assert.False(CoordinateMath.CheckOsFatalShortcut(alt, "f4", isSelfTarget: true).Allowed);
        Assert.False(CoordinateMath.CheckOsFatalShortcut(meta, "q", isSelfTarget: true).Allowed);

        // Normal apps can receive Alt+F4 when user approves
        Assert.True(CoordinateMath.CheckOsFatalShortcut(alt, "f4", isSelfTarget: false).Allowed);
        Assert.True(CoordinateMath.CheckOsFatalShortcut(new HashSet<string> { "ctrl" }, "s", isSelfTarget: false).Allowed);
    }

    [Fact]
    public void DriverPolicy_EnforcesConfiguredDenylistSelfProtectionAndAllowlist()
    {
        var policy = new CoordinateMath.DriverPolicy(currentPid: 5000, parentPid: 4000);
        policy.Configure(
            deniedIds: new[] { "1password.exe", "bitwarden.exe", "keepassxc.exe", "credentialuibroker.exe", "consent.exe", "taskmgr.exe", "powershell.exe" },
            deniedNames: new[] { "1password", "bitwarden", "keepassxc", "credential manager", "user account control", "task manager", "powershell" },
            allowlist: Array.Empty<string>(),
            selfIds: new[] { "cordis.exe", "cordiscomputeruse.exe" },
            selfPids: new[] { 4000 },
            currentPid: 5000,
            parentPid: 4000);

        // Configured sensitive apps blocked
        Assert.False(policy.Evaluate(100, "1Password.exe", "1Password", mutating: false).Allowed);
        Assert.False(policy.Evaluate(101, "Bitwarden.exe", "Bitwarden", mutating: true).Allowed);
        Assert.False(policy.Evaluate(102, "KeePassXC.exe", "KeePassXC", mutating: false).Allowed);
        Assert.False(policy.Evaluate(103, "CredentialUIBroker.exe", "Credential Manager", mutating: false).Allowed);
        Assert.False(policy.Evaluate(104, "consent.exe", "User Account Control", mutating: true).Allowed);
        Assert.False(policy.Evaluate(105, "Taskmgr.exe", "Task Manager", mutating: true).Allowed);
        Assert.False(policy.Evaluate(106, "powershell.exe", "PowerShell", mutating: false).Allowed);

        // Display capture redaction covers denied apps
        Assert.True(policy.ShouldRedactInDisplayCapture(100, "1Password.exe", "1Password"));
        Assert.False(policy.ShouldRedactInDisplayCapture(200, "notepad.exe", "Notepad"));

        // Normal app allowed
        Assert.True(policy.Evaluate(200, "notepad.exe", "Notepad", mutating: true).Allowed);

        // Self-PID and self-ID blocked for mutating input, allowed for non-mutating inspection
        Assert.False(policy.Evaluate(4000, "javaw.exe", "Cordis", mutating: true).Allowed);
        Assert.False(policy.Evaluate(9999, "Cordis.exe", "Cordis", mutating: true).Allowed);
        Assert.True(policy.Evaluate(4000, "javaw.exe", "Cordis", mutating: false).Allowed);
        Assert.True(policy.Evaluate(9999, "Cordis.exe", "Cordis", mutating: false).Allowed);

        // Strict allowlist mode with wildcard
        policy.Configure(
            deniedIds: new[] { "1password.exe" },
            deniedNames: new[] { "1password" },
            allowlist: new[] { "notepad*", "chrome.exe" },
            selfIds: new[] { "cordis.exe" },
            selfPids: new[] { 4000 },
            currentPid: 5000,
            parentPid: 4000);

        Assert.True(policy.Evaluate(200, "notepad.exe", "Notepad", mutating: true).Allowed);
        Assert.True(policy.Evaluate(201, "chrome.exe", "Google Chrome", mutating: true).Allowed);
        Assert.False(policy.Evaluate(202, "calc.exe", "Calculator", mutating: false).Allowed);
        Assert.True(policy.ShouldRedactInDisplayCapture(202, "calc.exe", "Calculator"));
        Assert.True(policy.ShouldRedactInDisplayCapture(4000, "cordis.exe", "Cordis"));
    }

    [Theory]
    [InlineData("https://example.com")]
    [InlineData("http://127.0.0.1:8080/evil")]
    [InlineData("file:///C:/Windows/System32/cmd.exe")]
    [InlineData("ms-settings:privacy")]
    [InlineData("mailto:user@example.com")]
    [InlineData(@"\\fileserver\share\payload.exe")]
    [InlineData(@"\\?\C:\Windows\notepad.exe")]
    [InlineData("//fileserver/share/payload.exe")]
    [InlineData("script.bat")]
    [InlineData("runner.cmd")]
    [InlineData("deploy.ps1")]
    [InlineData("macro.vbs")]
    [InlineData("helper.js")]
    [InlineData("shortcut.lnk")]
    [InlineData("secpol.msc")]
    [InlineData(@"C:\Tools\script.bat")]
    [InlineData(@"C:\Users\Public\shell.ps1")]
    [InlineData(@"..\notepad.exe")]
    [InlineData(@"C:\Windows\notepad.exe:hiddenstream")]
    [InlineData("notepad.exe.")]
    public void LaunchAppValidation_RejectsUrisUncAndNonExeScripts(string rawAppSpec)
    {
        var ok = CoordinateMath.TryValidateLaunchAppSpec(rawAppSpec, out var spec, out var error);
        Assert.False(ok, $"Expected '{rawAppSpec}' to be rejected.");
        Assert.Null(spec);
        Assert.False(string.IsNullOrWhiteSpace(error));
    }

    [Theory]
    [InlineData("cmd", "cmd.exe")]
    [InlineData("pwsh", "pwsh.exe")]
    [InlineData("powershell", "powershell.exe")]
    [InlineData("wt", "wt.exe")]
    [InlineData("regedit", "regedit.exe")]
    [InlineData(@"C:\Windows\System32\cmd", "cmd.exe")]
    [InlineData(@"C:\Program Files\1Password\app\8\1Password", "1password.exe")]
    [InlineData("Cordis", "cordis.exe")]
    public void LaunchAppNormalization_AppendsExeAndDeniedByPolicy(string rawAppSpec, string expectedExeBasename)
    {
        var ok = CoordinateMath.TryValidateLaunchAppSpec(rawAppSpec, out var spec, out var error);
        Assert.True(ok, error);
        Assert.NotNull(spec);
        Assert.Equal(expectedExeBasename, spec!.ExeBasename);

        var policy = new CoordinateMath.DriverPolicy(currentPid: 5000, parentPid: 4000);
        policy.Configure(
            deniedIds: new[] { "cmd.exe", "pwsh.exe", "powershell.exe", "wt.exe", "regedit.exe", "1password.exe" },
            deniedNames: new[] { "1password" },
            allowlist: Array.Empty<string>(),
            selfIds: new[] { "cordis.exe" },
            selfPids: new[] { 4000 },
            currentPid: 5000,
            parentPid: 4000);
        var (allowed, reason) = policy.EvaluateCandidates(
            pid: 0,
            appIds: new[] { spec.ExeBasename },
            appNames: new[] { spec.AppNameCandidate, rawAppSpec.Trim() },
            mutating: true);
        Assert.False(allowed, $"Expected '{rawAppSpec}' (normalized to '{spec.ExeBasename}') to be denied by policy.");
        Assert.False(string.IsNullOrWhiteSpace(reason));
    }

    [Fact]
    public void LaunchAppNormalization_AllowsLegitExeAndChecksFileVersionInfoCandidates()
    {
        Assert.True(CoordinateMath.TryValidateLaunchAppSpec("notepad", out var bareSpec, out var err1), err1);
        Assert.Equal("notepad.exe", bareSpec!.NormalizedSpec);
        Assert.Equal("notepad.exe", bareSpec.ExeBasename);
        Assert.False(bareSpec.IsRootedPath);

        Assert.True(CoordinateMath.TryValidateLaunchAppSpec(@"C:\Program Files\Acme 1.2\Editor", out var pathSpec, out var err2), err2);
        Assert.Equal(@"C:\Program Files\Acme 1.2\Editor.exe", pathSpec!.NormalizedSpec);
        Assert.Equal("editor.exe", pathSpec.ExeBasename);
        Assert.True(pathSpec.IsRootedPath);

        var policy = new CoordinateMath.DriverPolicy(currentPid: 5000, parentPid: 4000);
        policy.Configure(
            deniedIds: new[] { "pwsh.exe", "1password.exe" },
            deniedNames: new[] { "powershell", "1password" },
            allowlist: Array.Empty<string>(),
            selfIds: null,
            selfPids: new[] { 4000 },
            currentPid: 5000,
            parentPid: 4000);

        // Renamed binary whose PE FileVersionInfo reveals it is PowerShell or 1Password must be denied!
        var (renamedDenied, _) = policy.EvaluateCandidates(
            pid: 0,
            appIds: new[] { "totally_harmless.exe", "pwsh.exe" },
            appNames: new[] { "totally_harmless", "PowerShell", "PowerShell" },
            mutating: true);
        Assert.False(renamedDenied);

        var (productNameDenied, _) = policy.EvaluateCandidates(
            pid: 0,
            appIds: new[] { "renamed_vault.exe" },
            appNames: new[] { "renamed_vault", "1Password", "Password Manager" },
            mutating: true);
        Assert.False(productNameDenied);

        // With allowlist configured, Notepad allowed even when ProductName is "Microsoft Windows Operating System"
        policy.Configure(
            deniedIds: new[] { "1password.exe" },
            deniedNames: new[] { "1password" },
            allowlist: new[] { "notepad.exe" },
            selfIds: null,
            selfPids: new[] { 4000 },
            currentPid: 5000,
            parentPid: 4000);
        var (allowlistOk, allowlistErr) = policy.EvaluateCandidates(
            pid: 0,
            appIds: new[] { "notepad.exe", "NOTEPAD.EXE" },
            appNames: new[] { "notepad", "Microsoft Windows Operating System", "Notepad" },
            mutating: true);
        Assert.True(allowlistOk, allowlistErr);
    }

    [Fact]
    public void UiaSdkConstants_MatchOfficialWindowsSdkIdl()
    {
        // Critical COM CLSID & Interface IIDs from Windows SDK UIAutomationClient.idl
        Assert.Equal("FF48DBA4-60EF-4201-AA87-54103EEF594E", UiaSdkConstants.CUIAutomationClsid);
        Assert.Equal("30CBE57D-D9D0-452A-AB13-7AC5AC4825EE", UiaSdkConstants.IUIAutomationIid);
        Assert.Equal("352FFBA8-0973-437C-A61F-F64CAFD81DF9", UiaSdkConstants.IUIAutomationConditionIid);
        Assert.Equal("B32A92B5-BC25-4078-9C08-D7EE95C48E03", UiaSdkConstants.IUIAutomationCacheRequestIid);
        Assert.Equal("14314595-B4BC-4055-95F2-58F2E42C9855", UiaSdkConstants.IUIAutomationElementArrayIid);
        Assert.Equal("D22108AA-8AC5-49A5-837B-37BBB3D7591E", UiaSdkConstants.IUIAutomationElementIid);

        Assert.Equal("FB377FBE-8EA6-46D5-9C73-6499642D3059", UiaSdkConstants.IUIAutomationInvokePatternIid);
        Assert.Equal("A94CD8B1-0844-4CD6-9D2D-640537AB39E9", UiaSdkConstants.IUIAutomationValuePatternIid);
        Assert.Equal("94CF8058-9B8D-4AB9-8BFD-4CD0A33C8C70", UiaSdkConstants.IUIAutomationTogglePatternIid);
        Assert.Equal("A8EFA66A-0FDA-421A-9194-38021F3578EA", UiaSdkConstants.IUIAutomationSelectionItemPatternIid);
        Assert.Equal("619BE086-1F4E-4EE4-BAFA-210128738730", UiaSdkConstants.IUIAutomationExpandCollapsePatternIid);
        Assert.Equal("88F4D42A-E881-459D-A77C-73BBBB7E02DC", UiaSdkConstants.IUIAutomationScrollPatternIid);
        Assert.Equal("0FAEF453-9208-43EF-BBB2-3B485177864F", UiaSdkConstants.IUIAutomationWindowPatternIid);

        // Control Pattern IDs (10000..10025)
        Assert.Equal(10000, UiaSdkConstants.UIA_InvokePatternId);
        Assert.Equal(10002, UiaSdkConstants.UIA_ValuePatternId);
        Assert.Equal(10004, UiaSdkConstants.UIA_ScrollPatternId);
        Assert.Equal(10005, UiaSdkConstants.UIA_ExpandCollapsePatternId);
        Assert.Equal(10009, UiaSdkConstants.UIA_WindowPatternId);
        Assert.Equal(10010, UiaSdkConstants.UIA_SelectionItemPatternId);
        Assert.Equal(10015, UiaSdkConstants.UIA_TogglePatternId);

        // Property IDs (30001..30086) — specifically verifying Scroll (30034, NOT 30037) & SelectionItem (30036, NOT 30039)
        Assert.Equal(30001, UiaSdkConstants.UIA_BoundingRectanglePropertyId);
        Assert.Equal(30003, UiaSdkConstants.UIA_ControlTypePropertyId);
        Assert.Equal(30005, UiaSdkConstants.UIA_NamePropertyId);
        Assert.Equal(30008, UiaSdkConstants.UIA_HasKeyboardFocusPropertyId);
        Assert.Equal(30010, UiaSdkConstants.UIA_IsEnabledPropertyId);
        Assert.Equal(30011, UiaSdkConstants.UIA_AutomationIdPropertyId);
        Assert.Equal(30019, UiaSdkConstants.UIA_IsPasswordPropertyId);
        Assert.Equal(30022, UiaSdkConstants.UIA_IsOffscreenPropertyId);
        Assert.Equal(30028, UiaSdkConstants.UIA_IsExpandCollapsePatternAvailablePropertyId);
        Assert.Equal(30031, UiaSdkConstants.UIA_IsInvokePatternAvailablePropertyId);
        Assert.Equal(30034, UiaSdkConstants.UIA_IsScrollPatternAvailablePropertyId);
        Assert.Equal(30036, UiaSdkConstants.UIA_IsSelectionItemPatternAvailablePropertyId);
        Assert.Equal(30041, UiaSdkConstants.UIA_IsTogglePatternAvailablePropertyId);
        Assert.Equal(30043, UiaSdkConstants.UIA_IsValuePatternAvailablePropertyId);
        Assert.Equal(30044, UiaSdkConstants.UIA_IsWindowPatternAvailablePropertyId);
        Assert.Equal(30045, UiaSdkConstants.UIA_ValueValuePropertyId);
        Assert.Equal(30086, UiaSdkConstants.UIA_ToggleToggleStatePropertyId);

        // Official Windows SDK TreeScope flags (UIAutomationClient.idl)
        Assert.Equal(0, UiaSdkConstants.TreeScope_None);
        Assert.Equal(1, UiaSdkConstants.TreeScope_Element);
        Assert.Equal(2, UiaSdkConstants.TreeScope_Children);
        Assert.Equal(4, UiaSdkConstants.TreeScope_Descendants);
        Assert.Equal(8, UiaSdkConstants.TreeScope_Parent);
        Assert.Equal(16, UiaSdkConstants.TreeScope_Ancestors);
        Assert.Equal(7, UiaSdkConstants.TreeScope_Subtree);
        Assert.Equal(
            UiaSdkConstants.TreeScope_Element | UiaSdkConstants.TreeScope_Children | UiaSdkConstants.TreeScope_Descendants,
            UiaSdkConstants.TreeScope_Subtree);
    }

    private sealed class DisposableFrameStub : IDisposable
    {
        public string Tag { get; }
        public bool Disposed { get; private set; }
        public DisposableFrameStub(string tag) => Tag = tag;
        public void Dispose() => Disposed = true;
    }

    [Fact]
    public void FrameCache_ClearInvalidatesAndDisposesAllCachedFrames()
    {
        using var cache = new FrameCache(capacity: 4);
        var stubs = new List<DisposableFrameStub>();

        static CachedFrameMetadata MakeMeta(string id, IntPtr hwnd) => new(
            FrameId: id,
            TargetKind: "window",
            WindowId: hwnd.ToInt64().ToString(),
            WindowPid: 1234,
            AppName: "Notepad",
            AppId: "notepad.exe",
            Title: "Untitled - Notepad",
            DisplayId: "display-1",
            ImageWidth: 800,
            ImageHeight: 600,
            OriginalWidth: 1600,
            OriginalHeight: 1200,
            PhysicalBounds: new RectDto(0, 0, 1600, 1200),
            ScaleFactor: 2.0,
            WindowHwnd: hwnd);

        for (var i = 1; i <= 5; i++)
        {
            var stub = new DisposableFrameStub($"f{i}");
            stubs.Add(stub);
            cache.Store($"f0000_{i}", stub, MakeMeta($"f0000_{i}", new IntPtr(1000 + i)));
        }

        // Capacity 4 -> oldest frame (f1) was evicted and disposed immediately
        Assert.Equal(4, cache.Count);
        Assert.True(stubs[0].Disposed);
        Assert.False(cache.TryGetMetadata("f0000_1", out _));
        Assert.True(cache.TryGetMetadata("f0000_5", out var meta5));
        Assert.Equal(new IntPtr(1005), meta5!.WindowHwnd);

        // Policy-change invalidation clears all remaining frames and disposes them immediately
        var cleared = cache.Clear();
        Assert.Equal(4, cleared);
        Assert.Equal(0, cache.Count);
        Assert.All(stubs, s => Assert.True(s.Disposed));

        // Subsequent lookups & zoom reads fail cleanly (caller throws STALE_REF)
        Assert.False(cache.TryGetMetadata("f0000_5", out _));
        Assert.False(cache.TryUseFrame<DisposableFrameStub, string>("f0000_5", (f, _) => f.Tag, out _));
    }

    [Fact]
    public void DriverPolicy_Configure_ReturnsTrueOnlyWhenEffectiveCaptureFiltersChange()
    {
        var policy = new CoordinateMath.DriverPolicy(currentPid: 5000, parentPid: 4000);

        // Omitting all filter fields does not change filters
        Assert.False(policy.Configure(
            deniedIds: null, deniedNames: null, allowlist: null, selfIds: null, selfPids: null,
            currentPid: 5000, parentPid: 4000));

        // Initial configure establishing baseline capture filters returns true
        Assert.True(policy.Configure(
            deniedIds: new[] { "slack.exe" },
            deniedNames: new[] { "Slack" },
            allowlist: new[] { "notepad.exe", "chrome.exe" },
            selfIds: new[] { "cordis.exe" },
            selfPids: new[] { 4000, 4001 },
            currentPid: 5000,
            parentPid: 4000));

        // Re-applying identical filters (even reordered / differently cased) returns false
        Assert.False(policy.Configure(
            deniedIds: new[] { "SLACK.EXE" },
            deniedNames: new[] { "slack" },
            allowlist: new[] { "CHROME.EXE", "Notepad.exe" },
            selfIds: new[] { "CORDIS.EXE" },
            selfPids: new[] { 4001, 4000 },
            currentPid: 5000,
            parentPid: 4000));

        // Omitting filter fields afterwards also returns false and preserves existing selfPids
        Assert.False(policy.Configure(
            deniedIds: null, deniedNames: null, allowlist: null, selfIds: null, selfPids: null,
            currentPid: 5000, parentPid: 4000));
        Assert.True(policy.IsSelfTarget(4001, "javaw.exe", "Cordis"));

        // Changing deniedIds returns true
        Assert.True(policy.Configure(
            deniedIds: new[] { "slack.exe", "discord.exe" },
            deniedNames: new[] { "Slack" },
            allowlist: new[] { "notepad.exe", "chrome.exe" },
            selfIds: new[] { "cordis.exe" },
            selfPids: new[] { 4000, 4001 },
            currentPid: 5000,
            parentPid: 4000));

        // Changing deniedNames returns true
        Assert.True(policy.Configure(
            deniedIds: new[] { "slack.exe", "discord.exe" },
            deniedNames: new[] { "Slack", "Discord" },
            allowlist: new[] { "notepad.exe", "chrome.exe" },
            selfIds: new[] { "cordis.exe" },
            selfPids: new[] { 4000, 4001 },
            currentPid: 5000,
            parentPid: 4000));

        // Changing allowlist returns true
        Assert.True(policy.Configure(
            deniedIds: new[] { "slack.exe", "discord.exe" },
            deniedNames: new[] { "Slack", "Discord" },
            allowlist: new[] { "notepad.exe" },
            selfIds: new[] { "cordis.exe" },
            selfPids: new[] { 4000, 4001 },
            currentPid: 5000,
            parentPid: 4000));

        // Changing selfPids returns true
        Assert.True(policy.Configure(
            deniedIds: new[] { "slack.exe", "discord.exe" },
            deniedNames: new[] { "Slack", "Discord" },
            allowlist: new[] { "notepad.exe" },
            selfIds: new[] { "cordis.exe" },
            selfPids: new[] { 4000, 4002 },
            currentPid: 5000,
            parentPid: 4000));
    }

    [Theory]
    [InlineData("meta,shift", "l")]
    [InlineData("meta,ctrl", "r")]
    [InlineData("meta,alt", "x")]
    [InlineData("ctrl,alt,shift", "delete")]
    [InlineData("ctrl,alt,meta", "delete")]
    [InlineData("ctrl,alt,shift", "escape")]
    [InlineData("alt,meta,shift", "q")]
    [InlineData("ctrl,meta,shift", "q")]
    [InlineData("alt,meta,shift", "escape")]
    public void OsFatalShortcuts_SubsetMatchingBlocksExtraModifierBypasses(string modsCsv, string key)
    {
        var mods = new HashSet<string>(modsCsv.Split(',', StringSplitOptions.RemoveEmptyEntries), StringComparer.Ordinal);
        var (allowed, reason) = CoordinateMath.CheckOsFatalShortcut(mods, key, isSelfTarget: false);
        Assert.False(allowed);
        Assert.False(string.IsNullOrWhiteSpace(reason));
    }

    [Theory]
    [InlineData("alt,shift", "f4")]
    [InlineData("ctrl,alt", "f4")]
    [InlineData("alt,meta", "f4")]
    [InlineData("alt,meta", "q")]
    [InlineData("meta,shift", "q")]
    public void SelfQuitShortcuts_SubsetMatchingBlocksExtraModifiersOnSelfTarget(string modsCsv, string key)
    {
        var mods = new HashSet<string>(modsCsv.Split(',', StringSplitOptions.RemoveEmptyEntries), StringComparer.Ordinal);
        Assert.False(CoordinateMath.CheckOsFatalShortcut(mods, key, isSelfTarget: true).Allowed);
    }

    [Fact]
    public async Task BoundedUtf8LineReader_RejectsOversizedFramesAndRecoversCleanly()
    {
        const int maxBytes = 64;
        var exact = new string('a', maxBytes);
        var huge = new string('B', maxBytes * 10);
        var validJson = """{"jsonrpc":"2.0","id":11,"method":"driver.hello"}""";

        var payload = $"{exact}\r\n{huge}\n{validJson}\n{new string('Z', maxBytes + 5)}";
        await using var ms = new MemoryStream(System.Text.Encoding.UTF8.GetBytes(payload));
        var reader = new BoundedUtf8LineReader(ms, maxLineBytes: maxBytes, bufferSize: 64);

        var r1 = await reader.ReadLineAsync();
        Assert.False(r1.IsEof);
        Assert.False(r1.IsOversized);
        Assert.Equal(exact, r1.Line);

        var r2 = await reader.ReadLineAsync();
        Assert.False(r2.IsEof);
        Assert.True(r2.IsOversized);
        Assert.Null(r2.Line);

        var r3 = await reader.ReadLineAsync();
        Assert.False(r3.IsEof);
        Assert.False(r3.IsOversized);
        Assert.Equal(validJson, r3.Line);
        var parsed = ProtocolCodec.TryParseRequest(r3.Line!, out var parseErr);
        Assert.Null(parseErr);
        Assert.NotNull(parsed);
        Assert.Equal("driver.hello", parsed!.Method);

        // Unterminated oversized trailing line at EOF reports IsOversized, then IsEof
        var r4 = await reader.ReadLineAsync();
        Assert.False(r4.IsEof);
        Assert.True(r4.IsOversized);

        var r5 = await reader.ReadLineAsync();
        Assert.True(r5.IsEof);
    }
}
