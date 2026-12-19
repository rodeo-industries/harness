using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using CordisDesktop;
using Xunit;

namespace CordisDesktop.Tests;

public sealed class NativeShellSecurityTests : IDisposable
{
    private readonly string _tempDir;

    public NativeShellSecurityTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), "cordis-shell-sec-tests-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        try
        {
            if (Directory.Exists(_tempDir))
            {
                Directory.Delete(_tempDir, recursive: true);
            }
        }
        catch
        {
            // Best-effort cleanup.
        }
    }

    // -------------------------------------------------------------------------
    // P1 #5: Dangerous external file extension blocking & SaveFileDialog.Filter
    // -------------------------------------------------------------------------

    [Theory]
    [InlineData("payload.exe")]
    [InlineData("PAYLOAD.EXE")]
    [InlineData("dropper.com")]
    [InlineData("run.bat")]
    [InlineData("run.cmd")]
    [InlineData("script.ps1")]
    [InlineData("module.psm1")]
    [InlineData("manifest.psd1")]
    [InlineData("evil.vbs")]
    [InlineData("evil.vbe")]
    [InlineData("evil.js")]
    [InlineData("evil.jse")]
    [InlineData("evil.wsf")]
    [InlineData("evil.wsh")]
    [InlineData("evil.hta")]
    [InlineData("installer.msi")]
    [InlineData("patch.msp")]
    [InlineData("transform.mst")]
    [InlineData("saver.scr")]
    [InlineData("dos.pif")]
    [InlineData("panel.cpl")]
    [InlineData("console.msc")]
    [InlineData("app.jar")]
    [InlineData("launch.jnlp")]
    [InlineData("shortcut.lnk")]
    [InlineData("link.url")]
    [InlineData("keys.reg")]
    [InlineData("setup.inf")]
    [InlineData("explorer.scf")]
    [InlineData("script.sh")]
    [InlineData("script.py")]
    [InlineData("script.rb")]
    [InlineData("clickonce.appref-ms")]
    [InlineData("clickonce.application")]
    [InlineData("sidebar.gadget")]
    [InlineData("help.chm")]
    [InlineData("disk.iso")]
    [InlineData("disk.img")]
    [InlineData("disk.vhd")]
    [InlineData("disk.vhdx")]
    [InlineData("lib.dll")]
    [InlineData("ctrl.ocx")]
    [InlineData("driver.sys")]
    [InlineData("driver.drv")]
    [InlineData("settings.settingcontent-ms")]
    [InlineData("lib.library-ms")]
    [InlineData("search.searchconnector-ms")]
    [InlineData("diag.diagcab")]
    [InlineData("pkg.msix")]
    [InlineData("pkg.appx")]
    [InlineData("browser.xbap")]
    [InlineData("style.xsl")]
    [InlineData(@"C:\Users\alice\Downloads\invoice.pdf.exe")]
    [InlineData("invoice.exe.")]
    [InlineData("invoice.bat ")]
    [InlineData("report.pdf:evil.exe")]
    [InlineData("extensionless")]
    [InlineData("")]
    [InlineData("   ")]
    public void IsDangerousExternalFileExtension_BlocksExecutablesScriptsAndTricks(string filename)
    {
        Assert.True(DesktopShellGuards.IsDangerousExternalFileExtension(filename));
    }

    [Theory]
    [InlineData("report.pdf")]
    [InlineData("REPORT.PDF")]
    [InlineData("document.docx")]
    [InlineData("budget.xlsx")]
    [InlineData("slides.pptx")]
    [InlineData("notes.txt")]
    [InlineData("data.csv")]
    [InlineData("config.json")]
    [InlineData("readme.md")]
    [InlineData("photo.png")]
    [InlineData("photo.jpg")]
    [InlineData("photo.jpeg")]
    [InlineData("anim.gif")]
    [InlineData("audio.mp3")]
    [InlineData("video.mp4")]
    [InlineData(@"C:\Users\alice\Documents\Q4 Report.pdf")]
    public void IsDangerousExternalFileExtension_AllowsSafeDocumentsAndMedia(string filename)
    {
        Assert.False(DesktopShellGuards.IsDangerousExternalFileExtension(filename));
    }

    [Fact]
    public void BuildSafeSaveFileDialogFilter_SanitizesExtensionsAndBlocksFilterInjection()
    {
        var (extPdf, filterPdf) = DesktopShellGuards.BuildSafeSaveFileDialogFilter("quarterly-report.pdf");
        Assert.Equal("pdf", extPdf);
        Assert.Equal("PDF File (*.pdf)|*.pdf|All Files (*.*)|*.*", filterPdf);

        var (extDocx, filterDocx) = DesktopShellGuards.BuildSafeSaveFileDialogFilter(@"C:\tmp\draft.docx");
        Assert.Equal("docx", extDocx);
        Assert.Equal("DOCX File (*.docx)|*.docx|All Files (*.*)|*.*", filterDocx);

        // Pipe injection into SaveFileDialog.Filter
        var (extPipe, filterPipe) = DesktopShellGuards.BuildSafeSaveFileDialogFilter("report.pdf|All Executables (*.exe)|*.exe");
        Assert.Equal(string.Empty, extPipe);
        Assert.Equal("All Files (*.*)|*.*", filterPipe);

        // Wildcard injection
        var (extWild, filterWild) = DesktopShellGuards.BuildSafeSaveFileDialogFilter("report.*");
        Assert.Equal(string.Empty, extWild);
        Assert.Equal("All Files (*.*)|*.*", filterWild);

        // Semicolon multi-mask injection
        var (extSemi, filterSemi) = DesktopShellGuards.BuildSafeSaveFileDialogFilter("report.pdf;*.exe");
        Assert.Equal(string.Empty, extSemi);
        Assert.Equal("All Files (*.*)|*.*", filterSemi);

        // Whitespace in extension
        var (extSpace, filterSpace) = DesktopShellGuards.BuildSafeSaveFileDialogFilter("report.pdf exe");
        Assert.Equal(string.Empty, extSpace);
        Assert.Equal("All Files (*.*)|*.*", filterSpace);

        // Oversized extension
        var (extLong, filterLong) = DesktopShellGuards.BuildSafeSaveFileDialogFilter("report.abcdefghijklmnopq");
        Assert.Equal(string.Empty, extLong);
        Assert.Equal("All Files (*.*)|*.*", filterLong);

        // Missing/empty extension
        var (extNone, filterNone) = DesktopShellGuards.BuildSafeSaveFileDialogFilter("attachment");
        Assert.Equal(string.Empty, extNone);
        Assert.Equal("All Files (*.*)|*.*", filterNone);

        var (extNull, filterNull) = DesktopShellGuards.BuildSafeSaveFileDialogFilter(null);
        Assert.Equal(string.Empty, extNull);
        Assert.Equal("All Files (*.*)|*.*", filterNull);
    }

    // -------------------------------------------------------------------------
    // P1 #11: Concurrent first-launch SecretsMasterKey atomic creation race
    // -------------------------------------------------------------------------

    [Fact]
    public async Task ReadOrCreateAtomicSecretFile_ConcurrentFirstLaunchNeverOverwritesAndReturnsIdenticalKey()
    {
        // Reversible mock protector simulating DPAPI per-user encryption cross-platform.
        static byte[] MockProtect(byte[] plain)
        {
            var output = new byte[plain.Length];
            for (var i = 0; i < plain.Length; i++) output[i] = (byte)(plain[i] ^ 0x5A);
            return output;
        }

        static byte[] MockUnprotect(byte[] cipher) => MockProtect(cipher);

        // Stress-test across 8 independent directories with 24 simultaneous racing tasks each.
        for (var round = 0; round < 8; round++)
        {
            var roundDir = Path.Combine(_tempDir, $"race-round-{round}");
            var secretPath = Path.Combine(roundDir, "secrets-key.dpapi");
            using var gate = new ManualResetEventSlim(false);
            const int concurrency = 24;

            var tasks = Enumerable.Range(0, concurrency).Select(_ => Task.Run(() =>
            {
                gate.Wait();
                return DesktopShellGuards.ReadOrCreateAtomicSecretFile(
                    secretPath,
                    generateKey: () => Convert.ToBase64String(RandomNumberGenerator.GetBytes(32)),
                    protect: MockProtect,
                    unprotect: MockUnprotect);
            })).ToArray();

            gate.Set();
            var keys = await Task.WhenAll(tasks);

            Assert.All(keys, k => Assert.False(string.IsNullOrWhiteSpace(k)));
            var distinct = keys.Distinct(StringComparer.Ordinal).ToList();
            Assert.Single(distinct);

            // Verify persisted file on disk matches the winning key and no temp files leaked.
            var persisted = Encoding.UTF8.GetString(MockUnprotect(File.ReadAllBytes(secretPath))).Trim();
            Assert.Equal(distinct[0], persisted);
            Assert.Empty(Directory.GetFiles(roundDir, "*.tmp"));

            // Subsequent call with a different generator must NEVER overwrite the winning key.
            var subsequent = DesktopShellGuards.ReadOrCreateAtomicSecretFile(
                secretPath,
                generateKey: () => "DIFFERENT-KEY-THAT-MUST-NOT-WIN",
                protect: MockProtect,
                unprotect: MockUnprotect);
            Assert.Equal(distinct[0], subsequent);
        }
    }

    // -------------------------------------------------------------------------
    // P1 #12: Windows WebView2 FrameNavigationStarting URL/origin policy
    // -------------------------------------------------------------------------

    [Theory]
    [InlineData("about:blank", true)]
    [InlineData("ABOUT:BLANK", true)]
    [InlineData("http://127.0.0.1:43210/video-viewer.html", true)]
    [InlineData("http://127.0.0.1:43210/video-viewer.html?src=%2Fv1%2Fattachments%2F1", true)]
    [InlineData("blob:http://127.0.0.1:43210/550e8400-e29b-41d4-a716-446655440000", true)]
    [InlineData("blob:http://127.0.0.1:43210/550e8400-e29b-41d4-a716-446655440000#page=2", true)]
    [InlineData("https://evil.example.com/", false)]
    [InlineData("http://evil.example.com/video-viewer.html", false)]
    [InlineData("http://127.0.0.1:9999/video-viewer.html", false)]
    [InlineData("https://127.0.0.1:43210/video-viewer.html", false)]
    [InlineData("http://user:pass@127.0.0.1:43210/video-viewer.html", false)]
    [InlineData("http://127.0.0.1:43210/", false)]
    [InlineData("http://127.0.0.1:43210/index.html", false)]
    [InlineData("http://127.0.0.1:43210/v1/workspace/files/abc", false)]
    [InlineData("http://127.0.0.1:43210/foo/../video-viewer.html", false)]
    [InlineData("blob:https://evil.example.com/550e8400-e29b-41d4-a716-446655440000", false)]
    [InlineData("blob:http://127.0.0.1:9999/550e8400-e29b-41d4-a716-446655440000", false)]
    [InlineData("blob:javascript:alert(1)", false)]
    [InlineData("file:///C:/Windows/win.ini", false)]
    [InlineData("javascript:alert(1)", false)]
    [InlineData("data:text/html,<script>alert(1)</script>", false)]
    [InlineData("", false)]
    [InlineData("   ", false)]
    public void IsAllowedSubframeNavigation_EnforcesStrictOriginAndSchemePinning(string uri, bool expected)
    {
        var serverOrigin = new Uri("http://127.0.0.1:43210/");
        Assert.Equal(expected, DesktopShellGuards.IsAllowedSubframeNavigation(uri, serverOrigin));
    }

    [Fact]
    public void IsAllowedSubframeNavigation_NullServerOriginBlocksNonBlankUrls()
    {
        Assert.True(DesktopShellGuards.IsAllowedSubframeNavigation("about:blank", null));
        Assert.False(DesktopShellGuards.IsAllowedSubframeNavigation("http://127.0.0.1:43210/video-viewer.html", null));
        Assert.False(DesktopShellGuards.IsAllowedSubframeNavigation("blob:http://127.0.0.1:43210/uuid", null));
        Assert.False(DesktopShellGuards.IsAllowedSubframeNavigation("https://evil.com", null));
    }

    // -------------------------------------------------------------------------
    // P2 #21: HttpChannel strict content download path validation
    // -------------------------------------------------------------------------

    [Theory]
    [InlineData("/v1/workspace/files/550e8400-e29b-41d4-a716-446655440000/content", true)]
    [InlineData("/v1/attachments/att-42/content", true)]
    [InlineData("/v1/attachments/att-42/content?download=1", true)]
    [InlineData("/v1/workspace/files/../secrets", false)]
    [InlineData("/v1/workspace/files/abc/../../v1/plugins/reload", false)]
    [InlineData("/v1/workspace/files/%2e%2e/secrets", false)]
    [InlineData("/v1/workspace/files/%2E%2E/secrets", false)]
    [InlineData("/v1/workspace/files/%252e%252e/secrets", false)]
    [InlineData("/v1/workspace/files/%25252e%25252e/secrets", false)]
    [InlineData("/v1/workspace/files/abc%2fdef", false)]
    [InlineData("/v1/workspace/files/abc%2F..%2Fsecrets", false)]
    [InlineData("/v1/workspace/files/abc%5cdef", false)]
    [InlineData("/v1/workspace/files/abc%5C..%5Csecrets", false)]
    [InlineData(@"/v1/workspace/files/abc\..\secrets", false)]
    [InlineData("//evil.com/v1/workspace/files/abc", false)]
    [InlineData("https://evil.com/v1/workspace/files/abc", false)]
    [InlineData("/v1/workspace/files/", false)]
    [InlineData("/v1/attachments/", false)]
    [InlineData("/v1/workspace/files/./abc", false)]
    [InlineData("/v1/workspace/files/abc//def", false)]
    [InlineData("/v1/workspace/files/abc#fragment", false)]
    [InlineData("/v1/workspace/files/abc%00.pdf", false)]
    [InlineData("/v1/workspace/files/abc\r\nX-Injected: 1", false)]
    [InlineData("/v1/plugins/reload", false)]
    [InlineData("/api/content/secret", false)]
    [InlineData(" /v1/attachments/att-1/content", false)]
    [InlineData("", false)]
    public void IsSafeContentDownloadPath_BlocksTraversalEncodingAndUntrustedPrefixes(string path, bool expected)
    {
        var serverUri = new Uri("http://127.0.0.1:43210/");
        Assert.Equal(expected, DesktopShellGuards.IsSafeContentDownloadPath(path, serverUri));
    }

    // -------------------------------------------------------------------------
    // P2 #21: Safe JSON bridge extraction helpers (no throwing GetValue<T>)
    // -------------------------------------------------------------------------

    [Fact]
    public void SafeJsonBridgeHelpers_RejectWrongTypesWithoutThrowing()
    {
        var obj = JsonNode.Parse("""
        {
            "strOk": "hello",
            "strIsNum": 42,
            "strIsBool": true,
            "strIsObj": { "nested": 1 },
            "strIsArr": ["a"],
            "strIsNull": null,
            "boolOk": true,
            "boolIsStr": "true",
            "boolIsNum": 1,
            "boolIsObj": {},
            "intOk": 7,
            "intIsStr": "7",
            "intIsFloat": 3.5,
            "intIsOverflow": 99999999999999999999,
            "intIsBool": false,
            "intIsArr": [1],
            "tokensMixed": ["tok-1", 123, true, {}, null, "tok-2"],
            "tokensNotArray": "tok-1"
        }
        """)!.AsObject();

        Assert.Equal("hello", DesktopShellGuards.TryGetJsonString(obj, "strOk"));
        Assert.Null(DesktopShellGuards.TryGetJsonString(obj, "strIsNum"));
        Assert.Null(DesktopShellGuards.TryGetJsonString(obj, "strIsBool"));
        Assert.Null(DesktopShellGuards.TryGetJsonString(obj, "strIsObj"));
        Assert.Null(DesktopShellGuards.TryGetJsonString(obj, "strIsArr"));
        Assert.Null(DesktopShellGuards.TryGetJsonString(obj, "strIsNull"));
        Assert.Null(DesktopShellGuards.TryGetJsonString(obj, "missing"));
        Assert.Null(DesktopShellGuards.TryGetJsonString(null, "strOk"));

        Assert.True(DesktopShellGuards.TryGetJsonBool(obj, "boolOk", false));
        Assert.False(DesktopShellGuards.TryGetJsonBool(obj, "boolIsStr", false));
        Assert.True(DesktopShellGuards.TryGetJsonBool(obj, "boolIsNum", true));
        Assert.False(DesktopShellGuards.TryGetJsonBool(obj, "boolIsObj", false));
        Assert.True(DesktopShellGuards.TryGetJsonBool(obj, "missing", true));

        Assert.Equal(7, DesktopShellGuards.TryGetJsonInt(obj, "intOk", 1));
        Assert.Equal(1, DesktopShellGuards.TryGetJsonInt(obj, "intIsStr", 1));
        Assert.Equal(1, DesktopShellGuards.TryGetJsonInt(obj, "intIsFloat", 1));
        Assert.Equal(1, DesktopShellGuards.TryGetJsonInt(obj, "intIsOverflow", 1));
        Assert.Equal(1, DesktopShellGuards.TryGetJsonInt(obj, "intIsBool", 1));
        Assert.Equal(1, DesktopShellGuards.TryGetJsonInt(obj, "intIsArr", 1));
        Assert.Equal(9, DesktopShellGuards.TryGetJsonInt(obj, "missing", 9));

        Assert.Equal(new[] { "tok-1", "tok-2" }, DesktopShellGuards.TryGetJsonStringArray(obj, "tokensMixed"));
        Assert.Empty(DesktopShellGuards.TryGetJsonStringArray(obj, "tokensNotArray"));
        Assert.Empty(DesktopShellGuards.TryGetJsonStringArray(obj, "missing"));
    }
}
