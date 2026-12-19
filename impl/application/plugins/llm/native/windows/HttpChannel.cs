using System.Diagnostics;
using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace CordisDesktop;

/// <summary>
/// Manages the authenticated loopback HTTP/1.1 + SSE server connection for the Windows desktop host.
/// Security invariants:
///   - AllowAutoRedirect = false and UseCookies = false so Bearer tokens never leak cross-origin.
///   - Keeps MasterToken (:scope :admin) strictly native (never exposed to WebView2 JS).
///   - Exposes only a non-expiring :client DesktopToken (principal "desktop:<uuid>") to WebView2 JS.
///   - Streams local files via POST /v1/workspace/files with the DesktopToken,
///     and disables native uploads for non-loopback origins.
///   - Downloads source previews into a private temp folder instead of trusting server paths.
/// </summary>
public sealed class HttpChannel : IDisposable
{
    public sealed class ApiErrorException : Exception
    {
        public JsonObject Error { get; }

        public ApiErrorException(string message, JsonObject? serverError, int? statusCode = null)
            : base(message)
        {
            var error = serverError is not null
                ? (JsonObject)serverError.DeepClone()
                : new JsonObject();
            if (error["message"] is not JsonValue mv
                || !mv.TryGetValue<string>(out var existing)
                || string.IsNullOrEmpty(existing))
            {
                error["message"] = message;
            }
            if (statusCode.HasValue && error["status"] is null)
            {
                error["status"] = statusCode.Value;
            }
            Error = error;
        }
    }

    private sealed class StderrCollector : IDisposable
    {
        private const int MaxLines = 40;
        private const int MaxTotalChars = 4096;
        private const long MaxLogBytes = 2 * 1024 * 1024;

        private readonly object _lock = new();
        private readonly Queue<string> _lines = new();
        private readonly string? _logFilePath;
        private StreamWriter? _writer;
        private int _totalChars;
        private bool _disposed;

        public StderrCollector(string? logsDir)
        {
            if (string.IsNullOrWhiteSpace(logsDir)) return;
            try
            {
                Directory.CreateDirectory(logsDir);
                _logFilePath = Path.Combine(logsDir, "backend-stderr.log");
                RotateIfNeeded(_logFilePath);
                _writer = new StreamWriter(
                    new FileStream(_logFilePath, FileMode.Append, FileAccess.Write, FileShare.ReadWrite),
                    new UTF8Encoding(false))
                {
                    AutoFlush = true
                };
                _writer.WriteLine($"--- Backend session started {DateTimeOffset.Now:O} ---");
            }
            catch
            {
                _writer = null;
            }
        }

        private static void RotateIfNeeded(string logPath)
        {
            try
            {
                var info = new FileInfo(logPath);
                if (info.Exists && info.Length >= MaxLogBytes)
                {
                    var backup = logPath + ".1";
                    File.Move(logPath, backup, overwrite: true);
                }
            }
            catch { /* best effort */ }
        }

        public void AppendLine(string line)
        {
            lock (_lock)
            {
                if (_disposed) return;
                _lines.Enqueue(line);
                _totalChars += line.Length + 1;
                while (_lines.Count > MaxLines || _totalChars > MaxTotalChars)
                {
                    if (_lines.Count == 0) break;
                    var removed = _lines.Dequeue();
                    _totalChars -= removed.Length + 1;
                }
                try
                {
                    _writer?.WriteLine(line);
                }
                catch { /* best effort */ }
            }
        }

        public string GetTail()
        {
            lock (_lock)
            {
                if (_lines.Count == 0) return string.Empty;
                return string.Join(Environment.NewLine, _lines);
            }
        }

        public void Dispose()
        {
            lock (_lock)
            {
                if (_disposed) return;
                _disposed = true;
                try { _writer?.Dispose(); } catch { /* ignore */ }
                _writer = null;
            }
        }
    }

    private readonly Uri _serverUri;
    private readonly string _baseUrl;
    private readonly string? _masterToken;
    private readonly string? _desktopToken;
    private readonly Process? _process;
    private readonly StderrCollector? _stderrCollector;
    private readonly HttpClient _apiHttp;
    private readonly HttpClient _uploadHttp;
    private readonly string _tempDir;
    private readonly CancellationTokenSource _cts = new();
    private readonly object _stageLock = new();
    private CancellationTokenSource? _activeStageCts;
    private int _closed;

    public Uri ServerUri => _serverUri;
    public string BaseUrl => _baseUrl;
    public string AppPageUrl => _baseUrl + "/";
    public string TempDir => _tempDir;
    public bool IsLoopback { get; }
    public bool HasMasterToken => _masterToken is not null;
    public string? DesktopToken => _desktopToken;

    private HttpChannel(
        Uri serverUri,
        string? masterToken,
        string? desktopToken,
        Process? process = null,
        StderrCollector? stderrCollector = null)
    {
        if ((serverUri.Scheme != Uri.UriSchemeHttp && serverUri.Scheme != Uri.UriSchemeHttps)
            || string.IsNullOrEmpty(serverUri.Host))
        {
            throw new InvalidOperationException($"Invalid Cordis server URL: {serverUri}");
        }

        _serverUri = serverUri;
        _baseUrl = serverUri.GetLeftPart(UriPartial.Authority).TrimEnd('/');
        IsLoopback = IsLoopbackHost(serverUri.Host);
        _masterToken = string.IsNullOrWhiteSpace(masterToken) ? null : masterToken;
        _desktopToken = string.IsNullOrWhiteSpace(desktopToken) ? null : desktopToken;
        _process = process;
        _stderrCollector = stderrCollector;

        _apiHttp = new HttpClient(new HttpClientHandler
        {
            AllowAutoRedirect = false,
            UseCookies = false
        })
        { Timeout = TimeSpan.FromSeconds(30) };

        _uploadHttp = new HttpClient(new HttpClientHandler
        {
            AllowAutoRedirect = false,
            UseCookies = false
        })
        { Timeout = TimeSpan.FromSeconds(300) };

        _tempDir = Path.Combine(Path.GetTempPath(), $"cordis-http-previews-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
    }

    public static bool IsLoopbackHost(string host)
    {
        return host.Equals("127.0.0.1", StringComparison.OrdinalIgnoreCase)
            || host.Equals("localhost", StringComparison.OrdinalIgnoreCase)
            || host.Equals("::1", StringComparison.OrdinalIgnoreCase)
            || host.Equals("[::1]", StringComparison.OrdinalIgnoreCase);
    }

    public bool IsSameOrigin(string? rawUri)
    {
        if (string.IsNullOrWhiteSpace(rawUri) || !Uri.TryCreate(rawUri, UriKind.Absolute, out var uri))
        {
            return false;
        }
        return IsSameOrigin(uri);
    }

    public bool IsSameOrigin(Uri? uri)
    {
        if (uri is null || !string.IsNullOrEmpty(uri.UserInfo))
        {
            return false;
        }
        return string.Equals(uri.Scheme, _serverUri.Scheme, StringComparison.OrdinalIgnoreCase)
            && string.Equals(uri.Host, _serverUri.Host, StringComparison.OrdinalIgnoreCase)
            && uri.Port == _serverUri.Port;
    }

    public bool IsAllowedAppPage(string? rawUri)
    {
        if (string.IsNullOrWhiteSpace(rawUri) || !Uri.TryCreate(rawUri, UriKind.Absolute, out var uri))
        {
            return false;
        }
        if (!IsSameOrigin(uri))
        {
            return false;
        }
        var path = uri.AbsolutePath;
        return string.IsNullOrEmpty(path) || path == "/" || path.Equals("/index.html", StringComparison.OrdinalIgnoreCase);
    }

    public static string? ParseServerArgument(string[] args)
    {
        for (var i = 0; i < args.Length - 1; i++)
        {
            if (args[i] == "--server" && !string.IsNullOrWhiteSpace(args[i + 1]))
            {
                return args[i + 1];
            }
        }
        var envUrl = Environment.GetEnvironmentVariable("CORDIS_SERVER_URL");
        return string.IsNullOrWhiteSpace(envUrl) ? null : envUrl;
    }

    private static (string? DesktopToken, bool MasterValid) MintDesktopSession(Uri serverUri, string masterToken)
    {
        using var http = new HttpClient(new HttpClientHandler
        {
            AllowAutoRedirect = false,
            UseCookies = false
        })
        { Timeout = TimeSpan.FromSeconds(10) };

        var url = serverUri.GetLeftPart(UriPartial.Authority).TrimEnd('/') + "/auth/desktop-session";
        using var req = new HttpRequestMessage(HttpMethod.Post, url)
        {
            Content = new StringContent("{}", Encoding.UTF8, "application/json")
        };
        req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", masterToken);

        try
        {
            using var resp = http.Send(req);
            var text = resp.Content.ReadAsStringAsync().GetAwaiter().GetResult();
            if (resp.IsSuccessStatusCode)
            {
                try
                {
                    if (JsonNode.Parse(text) is JsonObject obj
                        && obj["token"] is JsonValue tv
                        && tv.TryGetValue<string>(out var tok)
                        && !string.IsNullOrWhiteSpace(tok))
                    {
                        return (tok, true);
                    }
                }
                catch (JsonException) { }
            }
            else if ((int)resp.StatusCode == 403)
            {
                // Never expose masterToken to WebView JS on 403 (could be Host/Origin or non-admin rejection).
                return (null, false);
            }
        }
        catch
        {
            // Fall through if server rejected or timed out.
        }
        return (null, true);
    }

    public static HttpChannel ConnectRemote(string serverUrl, string? masterToken, string? desktopToken = null)
    {
        if (!Uri.TryCreate(serverUrl, UriKind.Absolute, out var uri))
        {
            throw new InvalidOperationException($"Invalid server URL: {serverUrl}");
        }
        var effectiveMaster = string.IsNullOrWhiteSpace(masterToken) ? null : masterToken;
        var effectiveDesktop = string.IsNullOrWhiteSpace(desktopToken) ? null : desktopToken;
        if (effectiveDesktop is null && effectiveMaster is not null)
        {
            var (minted, masterValid) = MintDesktopSession(uri, effectiveMaster);
            effectiveDesktop = minted;
            if (!masterValid)
            {
                effectiveMaster = null;
            }
        }
        return new HttpChannel(uri, effectiveMaster, effectiveDesktop, null);
    }

    public static HttpChannel SpawnLocalServer(ProcessStartInfo psi, int timeoutMs = 90000, string? logsDir = null)
    {
        if (!psi.Environment.TryGetValue("CORDIS_DESKTOP_PID", out var existingPid) ||
            string.IsNullOrWhiteSpace(existingPid))
        {
            psi.Environment["CORDIS_DESKTOP_PID"] = Environment.ProcessId.ToString();
        }

        var process = Process.Start(psi)
            ?? throw new InvalidOperationException("Failed to start the local Cordis HTTP server.");

        var stderrCollector = psi.RedirectStandardError ? new StderrCollector(logsDir) : null;
        Task? stderrDrainTask = null;
        if (stderrCollector is not null)
        {
            stderrDrainTask = Task.Run(() =>
            {
                try
                {
                    while (true)
                    {
                        var errLine = process.StandardError.ReadLine();
                        if (errLine is null) break;
                        stderrCollector.AppendLine(errLine);
                    }
                }
                catch { /* process closed or disposed */ }
            });
        }

        string FormatWithStderr(string baseMessage)
        {
            if (stderrDrainTask is not null)
            {
                try { stderrDrainTask.Wait(400); } catch { /* ignore */ }
            }
            var tail = stderrCollector?.GetTail();
            return string.IsNullOrWhiteSpace(tail)
                ? baseMessage
                : $"{baseMessage}\n\nBackend stderr:\n{tail}";
        }

        try
        {
            var handshakeTask = Task.Run(() =>
            {
                while (true)
                {
                    var line = process.StandardOutput.ReadLine();
                    if (line is null)
                    {
                        throw new InvalidOperationException("Cordis server exited before completing the startup handshake.");
                    }
                    var trimmed = line.Trim();
                    if (!trimmed.StartsWith('{'))
                    {
                        continue;
                    }
                    try
                    {
                        if (JsonNode.Parse(trimmed) is JsonObject obj)
                        {
                            if (obj["error"] is JsonValue ev
                                && ev.TryGetValue<string>(out var errMsg)
                                && !string.IsNullOrWhiteSpace(errMsg))
                            {
                                return obj;
                            }
                            if (obj["url"] is JsonValue)
                            {
                                return obj;
                            }
                        }
                    }
                    catch (JsonException)
                    {
                        // Ignore non-JSON lines starting with '{' (e.g., EDN diagnostics).
                    }
                }
            });

            if (!handshakeTask.Wait(timeoutMs))
            {
                throw new TimeoutException(FormatWithStderr("Timed out waiting for the local Cordis server to start."));
            }

            var handshake = handshakeTask.Result;
            if (handshake["error"] is JsonValue errVal
                && errVal.TryGetValue<string>(out var handshakeErr)
                && !string.IsNullOrWhiteSpace(handshakeErr))
            {
                var reason = handshake["reason"] is JsonValue rv
                    && rv.TryGetValue<string>(out var r)
                    && !string.IsNullOrWhiteSpace(r)
                    ? r
                    : null;
                var detail = reason is not null ? $"{handshakeErr} ({reason})" : handshakeErr;
                throw new InvalidOperationException(detail);
            }
            _ = process.StandardOutput.BaseStream.CopyToAsync(Stream.Null);
            var urlStr = DesktopShellGuards.TryGetJsonString(handshake, "url")
                ?? throw new InvalidOperationException(FormatWithStderr("Cordis server handshake omitted URL."));
            if (!Uri.TryCreate(urlStr, UriKind.Absolute, out var uri))
            {
                throw new InvalidOperationException(FormatWithStderr($"Cordis server handshake returned invalid URL: {urlStr}"));
            }
            var masterToken = DesktopShellGuards.TryGetJsonString(handshake, "token");
            var desktopToken = DesktopShellGuards.TryGetJsonString(handshake, "desktop-token");
            if (string.IsNullOrWhiteSpace(desktopToken) && !string.IsNullOrWhiteSpace(masterToken))
            {
                desktopToken = MintDesktopSession(uri, masterToken).DesktopToken;
            }
            return new HttpChannel(uri, masterToken, desktopToken, process, stderrCollector);
        }
        catch (Exception ex)
        {
            var baseEx = ex is AggregateException agg ? agg.GetBaseException() : ex;
            try
            {
                if (!process.HasExited)
                {
                    process.Kill(entireProcessTree: true);
                }
            }
            catch { /* ignore */ }
            var enriched = baseEx is TimeoutException || baseEx.Message.Contains("Backend stderr:", StringComparison.Ordinal)
                ? baseEx
                : new InvalidOperationException(FormatWithStderr(baseEx.Message), baseEx);
            stderrCollector?.Dispose();
            process.Dispose();
            throw enriched;
        }
    }

    public void MonitorProcessExit(Action<string> onExited)
    {
        if (_process is null) return;
        var ct = _cts.Token;
        _ = Task.Run(async () =>
        {
            try
            {
                await _process.WaitForExitAsync(ct).ConfigureAwait(false);
                if (Volatile.Read(ref _closed) == 0)
                {
                    onExited("The local Cordis server exited. Reopen the app to reconnect.");
                }
            }
            catch (OperationCanceledException) { }
            catch (ObjectDisposedException) { }
        });
    }

    private HttpRequestMessage MakeRequest(HttpMethod method, string path, string? token, HttpContent? content = null)
    {
        if (!path.StartsWith('/') || path.StartsWith("//", StringComparison.Ordinal) || path.Contains('\\'))
        {
            throw new InvalidOperationException("Expected a server-relative API path.");
        }
        var req = new HttpRequestMessage(method, _baseUrl + path) { Content = content };
        if (!string.IsNullOrEmpty(token))
        {
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
        }
        return req;
    }

    private sealed class ProgressReadStream : Stream
    {
        private readonly Stream _inner;
        private readonly long _totalLength;
        private readonly Action<long> _onBytes;
        private readonly long _throttleTicks = Stopwatch.Frequency / 10;
        private long _lastEmitTick;
        private long _lastReported;
        private long _bytesRead;

        public ProgressReadStream(Stream inner, long totalLength, Action<long> onBytes)
        {
            _inner = inner;
            _totalLength = totalLength;
            _onBytes = onBytes;
        }

        public override bool CanRead => _inner.CanRead;
        public override bool CanSeek => _inner.CanSeek;
        public override bool CanWrite => false;
        public override long Length => _inner.Length;
        public override long Position
        {
            get => _inner.Position;
            set => _inner.Position = value;
        }

        public override void Flush() {}
        public override long Seek(long offset, SeekOrigin origin) => _inner.Seek(offset, origin);
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

        public override int Read(byte[] buffer, int offset, int count)
        {
            var n = _inner.Read(buffer, offset, count);
            if (n > 0) Report(n);
            return n;
        }

        public override async Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken)
        {
            var n = await _inner.ReadAsync(buffer, offset, count, cancellationToken).ConfigureAwait(false);
            if (n > 0) Report(n);
            return n;
        }

        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            var n = await _inner.ReadAsync(buffer, cancellationToken).ConfigureAwait(false);
            if (n > 0) Report(n);
            return n;
        }

        private void Report(int read)
        {
            _bytesRead += read;
            var sent = _inner.CanSeek ? _inner.Position : _bytesRead;
            if (_totalLength > 0) sent = Math.Min(sent, _totalLength);
            if (sent <= _lastReported) return;

            var now = Stopwatch.GetTimestamp();
            if (_lastEmitTick != 0 && now - _lastEmitTick < _throttleTicks && (_totalLength <= 0 || sent < _totalLength))
            {
                return;
            }
            _lastEmitTick = now;
            _lastReported = sent;
            _onBytes(sent);
        }
    }

    public async Task<string> StageLocalFileAsync(string filePath, int index, int count, Action<JsonObject> onProgress)
    {
        if (!IsLoopback)
        {
            throw new InvalidOperationException("Native file staging is disabled for non-loopback origins.");
        }
        if (string.IsNullOrEmpty(_desktopToken))
        {
            throw new InvalidOperationException("Desktop session token is unavailable.");
        }

        var info = new FileInfo(filePath);
        if (!info.Exists)
        {
            throw new FileNotFoundException("Selected attachment no longer exists.", filePath);
        }

        JsonObject MakeUploadProgress(long bytes) => new()
        {
            ["type"] = "upload",
            ["name"] = info.Name,
            ["index"] = index,
            ["count"] = count,
            ["bytes"] = bytes,
            ["size"] = info.Length
        };

        onProgress(MakeUploadProgress(0L));

        using var linkedCts = CancellationTokenSource.CreateLinkedTokenSource(_cts.Token);
        lock (_stageLock) { _activeStageCts = linkedCts; }
        try
        {
            await using var fs = new FileStream(filePath, FileMode.Open, FileAccess.Read, FileShare.Read, 65536, useAsync: true);
            using var progressStream = new ProgressReadStream(fs, info.Length, sent => onProgress(MakeUploadProgress(sent)));
            using var content = new StreamContent(progressStream);
            content.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");

            var encoded = Uri.EscapeDataString(info.Name);
            using var req = MakeRequest(HttpMethod.Post, $"/v1/workspace/files?filename={encoded}", _desktopToken, content);
            using var resp = await _uploadHttp.SendAsync(req, linkedCts.Token).ConfigureAwait(false);
            var text = await resp.Content.ReadAsStringAsync(linkedCts.Token).ConfigureAwait(false);
            JsonNode? parsed = null;
            if (!string.IsNullOrWhiteSpace(text))
            {
                try { parsed = JsonNode.Parse(text); } catch (JsonException) { }
            }

            if (!resp.IsSuccessStatusCode)
            {
                var serverErr = parsed?["error"] as JsonObject;
                var msg = DesktopShellGuards.TryGetJsonString(serverErr, "message")
                    ?? $"Failed to upload attachment {info.Name} (HTTP {(int)resp.StatusCode})";
                throw new ApiErrorException(msg, serverErr, (int)resp.StatusCode);
            }

            var fileUuid = DesktopShellGuards.TryGetJsonString(parsed?["uuid"]);
            if (string.IsNullOrWhiteSpace(fileUuid))
            {
                throw new InvalidOperationException($"Server did not return a uuid for {info.Name}.");
            }

            onProgress(MakeUploadProgress(info.Length));

            return fileUuid;
        }
        finally
        {
            lock (_stageLock)
            {
                if (ReferenceEquals(_activeStageCts, linkedCts)) _activeStageCts = null;
            }
        }
    }

    public void CancelActiveStage()
    {
        lock (_stageLock)
        {
            try { _activeStageCts?.Cancel(); } catch { /* ignore */ }
        }
    }

    public async Task<string> DownloadContentToTempAsync(string contentUrl, string filename)
    {
        if (Volatile.Read(ref _closed) != 0)
        {
            throw new OperationCanceledException();
        }
        if (!DesktopShellGuards.IsSafeContentDownloadPath(contentUrl, _serverUri))
        {
            throw new InvalidOperationException("Refusing to download untrusted attachment preview URL.");
        }

        using var req = MakeRequest(HttpMethod.Get, contentUrl, _desktopToken);
        using var resp = await _uploadHttp.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, _cts.Token).ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode)
        {
            throw new InvalidOperationException($"Failed to download attachment preview (HTTP {(int)resp.StatusCode}).");
        }

        var ext = Path.GetExtension(Path.GetFileName(filename));
        var safeName = $"{Guid.NewGuid():N}{(string.IsNullOrEmpty(ext) ? string.Empty : ext)}";
        var dest = Path.Combine(_tempDir, safeName);
        try
        {
            await using var remote = await resp.Content.ReadAsStreamAsync(_cts.Token).ConfigureAwait(false);
            await using var local = new FileStream(dest, FileMode.CreateNew, FileAccess.Write, FileShare.None, 65536, useAsync: true);
            await remote.CopyToAsync(local, _cts.Token).ConfigureAwait(false);
            return dest;
        }
        catch
        {
            try { File.Delete(dest); } catch { /* ignore */ }
            throw;
        }
    }

    private async Task<JsonNode?> PostAdminJsonAsync(
        string path,
        JsonObject body,
        string forbiddenMessage,
        string fallbackError)
    {
        if (_masterToken is null)
        {
            throw new ApiErrorException(forbiddenMessage, new JsonObject { ["reason"] = "forbidden" }, 403);
        }
        using var content = new StringContent(body.ToJsonString(), Encoding.UTF8, "application/json");
        using var req = MakeRequest(HttpMethod.Post, path, _masterToken, content);
        using var resp = await _apiHttp.SendAsync(req, _cts.Token).ConfigureAwait(false);
        var text = await resp.Content.ReadAsStringAsync(_cts.Token).ConfigureAwait(false);
        JsonNode? parsed = null;
        if (!string.IsNullOrWhiteSpace(text))
        {
            try { parsed = JsonNode.Parse(text); } catch (JsonException) { }
        }
        if (!resp.IsSuccessStatusCode)
        {
            var serverErr = parsed?["error"] as JsonObject;
            var msg = DesktopShellGuards.TryGetJsonString(serverErr, "message")
                ?? $"{fallbackError} (HTTP {(int)resp.StatusCode})";
            throw new ApiErrorException(msg, serverErr, (int)resp.StatusCode);
        }
        return parsed;
    }

    public Task<JsonNode?> ReloadPluginsAsync(string? pluginId)
    {
        var body = new JsonObject();
        if (!string.IsNullOrWhiteSpace(pluginId))
        {
            body["id"] = pluginId;
        }
        return PostAdminJsonAsync(
            "/v1/plugins/reload",
            body,
            "Admin authentication is required to reload plugins.",
            "Plugin reload failed");
    }

    public Task<JsonNode?> CuPromptPermissionsAsync(JsonObject? payload = null)
    {
        var body = payload is not null ? (JsonObject)payload.DeepClone() : new JsonObject();
        body.Remove("op");
        return PostAdminJsonAsync(
            "/v1/computer-use/permissions/prompt",
            body,
            "Admin authentication is required to prompt computer-use permissions.",
            "Computer-use permissions prompt failed");
    }

    public Task<JsonNode?> CuSetPolicyAsync(JsonObject? payload = null)
    {
        var body = payload is not null ? (JsonObject)payload.DeepClone() : new JsonObject();
        body.Remove("op");
        return PostAdminJsonAsync(
            "/v1/computer-use/policy",
            body,
            "Admin authentication is required to update computer-use policy.",
            "Computer-use policy update failed");
    }

    public void Close()
    {
        if (Interlocked.Exchange(ref _closed, 1) != 0)
        {
            return;
        }

        CancelActiveStage();
        try { _cts.Cancel(); } catch { /* ignore */ }
        try { _apiHttp.Dispose(); } catch { /* ignore */ }
        try { _uploadHttp.Dispose(); } catch { /* ignore */ }

        if (_process is not null)
        {
            try { _process.StandardInput.Close(); } catch { /* ignore */ }
            try
            {
                if (!_process.WaitForExit(2500))
                {
                    _process.Kill(entireProcessTree: true);
                }
            }
            catch { /* ignore */ }
            try { _process.Dispose(); } catch { /* ignore */ }
        }

        try { _stderrCollector?.Dispose(); } catch { /* ignore */ }

        try
        {
            if (Directory.Exists(_tempDir))
            {
                Directory.Delete(_tempDir, recursive: true);
            }
        }
        catch { /* best effort */ }
    }

    public void Dispose() => Close();
}
