using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace CordisComputerUse;

/// <summary>
/// Standard NDJSON-RPC 2.0 error codes matching macOS helper and Clojure protocol.clj 1:1.
/// </summary>
public static class RpcErrorCodes
{
    public const int PermissionDenied = -32001;
    public const int StaleRef = -32002;
    public const int WindowUnavailable = -32003;
    public const int UipiBlocked = -32004;
    public const int CaptureTimeout = -32005;
    public const int PolicyDenied = -32006;
    public const int Killed = -32007;

    public const int ParseError = -32700;
    public const int InvalidRequest = -32600;
    public const int MethodNotFound = -32601;
    public const int InvalidParams = -32602;
    public const int InternalError = -32603;

    public static string SymbolicName(int code) => code switch
    {
        PermissionDenied => "PERMISSION_DENIED",
        StaleRef => "STALE_REF",
        WindowUnavailable => "WINDOW_UNAVAILABLE",
        UipiBlocked => "UIPI_BLOCKED",
        CaptureTimeout => "CAPTURE_TIMEOUT",
        PolicyDenied => "POLICY_DENIED",
        Killed => "KILLED",
        ParseError => "PARSE_ERROR",
        InvalidRequest => "INVALID_REQUEST",
        MethodNotFound => "METHOD_NOT_FOUND",
        InvalidParams => "INVALID_PARAMS",
        InternalError => "INTERNAL_ERROR",
        _ => "DRIVER_ERROR"
    };
}

public sealed class RpcException : Exception
{
    public int Code { get; }
    public string ErrorCode { get; }
    public object? ExtraData { get; }

    public RpcException(int code, string message, object? extraData = null) : base(message)
    {
        Code = code;
        ErrorCode = RpcErrorCodes.SymbolicName(code);
        ExtraData = extraData;
    }

    public static RpcException PermissionDenied(string message, object? data = null) => new(RpcErrorCodes.PermissionDenied, message, data);
    public static RpcException StaleRef(string message, object? data = null) => new(RpcErrorCodes.StaleRef, message, data);
    public static RpcException WindowUnavailable(string message, object? data = null) => new(RpcErrorCodes.WindowUnavailable, message, data);
    public static RpcException UipiBlocked(string message, object? data = null) => new(RpcErrorCodes.UipiBlocked, message, data);
    public static RpcException CaptureTimeout(string message, object? data = null) => new(RpcErrorCodes.CaptureTimeout, message, data);
    public static RpcException PolicyDenied(string message, object? data = null) => new(RpcErrorCodes.PolicyDenied, message, data);
    public static RpcException Killed(string message = "Computer-use kill switch is active.") => new(RpcErrorCodes.Killed, message);
    public static RpcException InvalidParams(string message) => new(RpcErrorCodes.InvalidParams, message);
    public static RpcException MethodNotFound(string method) => new(RpcErrorCodes.MethodNotFound, $"Unknown JSON-RPC method: {method}");
}

public sealed record RectDto(
    [property: JsonPropertyName("x")] int X,
    [property: JsonPropertyName("y")] int Y,
    [property: JsonPropertyName("w")] int W,
    [property: JsonPropertyName("h")] int H)
{
    public int Right => X + W;
    public int Bottom => Y + H;
    public bool IsEmpty => W <= 0 || H <= 0;
}

public sealed record RpcRequest(
    [property: JsonPropertyName("jsonrpc")] string JsonRpc,
    [property: JsonPropertyName("id")] JsonElement? Id,
    [property: JsonPropertyName("method")] string Method,
    [property: JsonPropertyName("params")] JsonElement? Params);

public sealed record RpcErrorObject(
    [property: JsonPropertyName("code")] int Code,
    [property: JsonPropertyName("message")] string Message,
    [property: JsonPropertyName("data")] object? Data = null);

public sealed record RpcResponse(
    [property: JsonPropertyName("jsonrpc")] string JsonRpc,
    [property: JsonPropertyName("id")] JsonElement? Id,
    [property: JsonPropertyName("result"), JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] object? Result = null,
    [property: JsonPropertyName("error"), JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] RpcErrorObject? Error = null);

public sealed record RpcNotification(
    [property: JsonPropertyName("jsonrpc")] string JsonRpc,
    [property: JsonPropertyName("method")] string Method,
    [property: JsonPropertyName("params")] object Params);

/// <summary>
/// Serialization helpers and strict snake_case parameter accessors for NDJSON-RPC 2.0.
/// </summary>
public static class ProtocolCodec
{
    public const int ProtocolVersion = 1;
    public const int MaxLineBytes = 8 * 1024 * 1024;

    public static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = null,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
        WriteIndented = false
    };

    public static string SerializeResult(JsonElement? id, object result) =>
        JsonSerializer.Serialize(new RpcResponse("2.0", id, Result: result), JsonOptions);

    public static string SerializeError(JsonElement? id, int code, string message, object? extraData = null)
    {
        var data = new Dictionary<string, object?> { ["error_code"] = RpcErrorCodes.SymbolicName(code) };
        if (extraData is Dictionary<string, object?> dict)
        {
            foreach (var kv in dict) data[kv.Key] = kv.Value;
        }
        else if (extraData is not null)
        {
            data["detail"] = extraData;
        }
        return JsonSerializer.Serialize(new RpcResponse("2.0", id, Error: new RpcErrorObject(code, message, data)), JsonOptions);
    }

    public static string SerializeError(JsonElement? id, RpcException ex) =>
        SerializeError(id, ex.Code, ex.Message, ex.ExtraData);

    public static string SerializeNotification(string method, object @params) =>
        JsonSerializer.Serialize(new RpcNotification("2.0", method, @params), JsonOptions);

    public static RpcRequest? TryParseRequest(string line, out string? errorMessage)
    {
        errorMessage = null;
        try
        {
            using var doc = JsonDocument.Parse(line);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                errorMessage = "JSON-RPC payload must be an object.";
                return null;
            }
            var version = root.TryGetProperty("jsonrpc", out var vEl) && vEl.ValueKind == JsonValueKind.String
                ? vEl.GetString() ?? "2.0" : "2.0";
            if (!root.TryGetProperty("method", out var mEl) || mEl.ValueKind != JsonValueKind.String)
            {
                errorMessage = "JSON-RPC request missing string 'method'.";
                return null;
            }
            JsonElement? id = root.TryGetProperty("id", out var idEl) ? idEl.Clone() : null;
            JsonElement? @params = root.TryGetProperty("params", out var pEl) ? pEl.Clone() : null;
            return new RpcRequest(version, id, mEl.GetString()!, @params);
        }
        catch (JsonException ex)
        {
            errorMessage = $"Invalid JSON: {ex.Message}";
            return null;
        }
    }

    public static string? GetString(JsonElement? obj, string key)
    {
        if (obj is { ValueKind: JsonValueKind.Object } el && el.TryGetProperty(key, out var prop))
        {
            if (prop.ValueKind == JsonValueKind.String) return prop.GetString();
            if (prop.ValueKind == JsonValueKind.Number) return prop.GetRawText();
        }
        return null;
    }

    public static bool GetBool(JsonElement? obj, bool defaultValue, string key)
    {
        if (obj is { ValueKind: JsonValueKind.Object } el && el.TryGetProperty(key, out var prop))
        {
            if (prop.ValueKind == JsonValueKind.True) return true;
            if (prop.ValueKind == JsonValueKind.False) return false;
        }
        return defaultValue;
    }

    public static int GetInt(JsonElement? obj, int defaultValue, string key) =>
        GetNullableInt(obj, key) ?? defaultValue;

    public static int? GetNullableInt(JsonElement? obj, string key)
    {
        if (obj is { ValueKind: JsonValueKind.Object } el && el.TryGetProperty(key, out var prop))
        {
            if (prop.ValueKind == JsonValueKind.Number && prop.TryGetInt32(out var iv)) return iv;
            if (prop.ValueKind == JsonValueKind.Number && prop.TryGetDouble(out var dv)) return (int)Math.Round(dv);
        }
        return null;
    }

    public static double? GetNullableDouble(JsonElement? obj, string key)
    {
        if (obj is { ValueKind: JsonValueKind.Object } el && el.TryGetProperty(key, out var prop) &&
            prop.ValueKind == JsonValueKind.Number && prop.TryGetDouble(out var dv))
            return dv;
        return null;
    }

    public static List<string>? GetNullableStringList(JsonElement? obj, string key)
    {
        if (obj is not { ValueKind: JsonValueKind.Object } el || !el.TryGetProperty(key, out var prop) ||
            prop.ValueKind != JsonValueKind.Array)
            return null;
        var result = new List<string>();
        foreach (var item in prop.EnumerateArray())
        {
            if (item.ValueKind == JsonValueKind.String)
            {
                var s = item.GetString()?.Trim();
                if (!string.IsNullOrEmpty(s)) result.Add(s);
            }
        }
        return result;
    }

    public static List<int>? GetNullableIntList(JsonElement? obj, string key)
    {
        if (obj is not { ValueKind: JsonValueKind.Object } el || !el.TryGetProperty(key, out var prop) ||
            prop.ValueKind != JsonValueKind.Array)
            return null;
        var result = new List<int>();
        foreach (var item in prop.EnumerateArray())
        {
            if (item.ValueKind == JsonValueKind.Number && item.TryGetInt32(out var n))
                result.Add(n);
        }
        return result;
    }
}

public readonly record struct BoundedLineResult(bool IsEof, bool IsOversized, string? Line);

/// <summary>
/// Bounded UTF-8 NDJSON line reader enforcing maxLineBytes before allocating unbounded memory.
/// When a line exceeds maxLineBytes, remaining bytes through '\n' are drained and discarded so
/// subsequent frames remain cleanly synchronized.
/// </summary>
public sealed class BoundedUtf8LineReader
{
    private readonly Stream _stream;
    private readonly int _maxLineBytes;
    private readonly byte[] _buffer;
    private int _pos;
    private int _len;
    private static readonly UTF8Encoding Utf8NoBom = new(encoderShouldEmitUTF8Identifier: false, throwOnInvalidBytes: false);

    public BoundedUtf8LineReader(Stream stream, int maxLineBytes = ProtocolCodec.MaxLineBytes, int bufferSize = 16384)
    {
        _stream = stream ?? throw new ArgumentNullException(nameof(stream));
        _maxLineBytes = Math.Max(1, maxLineBytes);
        _buffer = new byte[Math.Max(64, bufferSize)];
    }

    public async ValueTask<BoundedLineResult> ReadLineAsync(CancellationToken ct = default)
    {
        using var ms = new MemoryStream();
        var oversized = false;

        while (true)
        {
            if (_pos >= _len)
            {
                _pos = 0;
                _len = await _stream.ReadAsync(_buffer.AsMemory(0, _buffer.Length), ct).ConfigureAwait(false);
                if (_len == 0)
                {
                    if (oversized)
                        return new BoundedLineResult(IsEof: false, IsOversized: true, Line: null);
                    if (ms.Length == 0)
                        return new BoundedLineResult(IsEof: true, IsOversized: false, Line: null);
                    return FinishLine(ms);
                }
            }

            var nlIndex = Array.IndexOf(_buffer, (byte)'\n', _pos, _len - _pos);
            if (nlIndex >= 0)
            {
                var segStart = _pos;
                var segLen = nlIndex - _pos;
                _pos = nlIndex + 1;

                if (oversized)
                    return new BoundedLineResult(IsEof: false, IsOversized: true, Line: null);

                var trailingCr = segLen > 0
                    ? _buffer[segStart + segLen - 1] == (byte)'\r'
                    : (ms.Length > 0 && ms.GetBuffer()[ms.Length - 1] == (byte)'\r');
                var effectiveLen = ms.Length + segLen - (trailingCr ? 1 : 0);
                if (effectiveLen > _maxLineBytes)
                    return new BoundedLineResult(IsEof: false, IsOversized: true, Line: null);

                if (segLen > 0)
                {
                    var copyLen = trailingCr ? segLen - 1 : segLen;
                    if (copyLen > 0)
                        ms.Write(_buffer, segStart, copyLen);
                }
                else if (trailingCr)
                {
                    ms.SetLength(ms.Length - 1);
                }

                return new BoundedLineResult(
                    IsEof: false,
                    IsOversized: false,
                    Line: Utf8NoBom.GetString(ms.GetBuffer(), 0, (int)ms.Length));
            }
            else
            {
                var segLen = _len - _pos;
                if (!oversized)
                {
                    if (ms.Length + segLen > (long)_maxLineBytes + 1)
                    {
                        oversized = true;
                        ms.SetLength(0);
                    }
                    else
                    {
                        ms.Write(_buffer, _pos, segLen);
                        if (ms.Length > _maxLineBytes && ms.GetBuffer()[ms.Length - 1] != (byte)'\r')
                        {
                            oversized = true;
                            ms.SetLength(0);
                        }
                    }
                }
                _pos = _len;
            }
        }
    }

    private BoundedLineResult FinishLine(MemoryStream ms)
    {
        var len = (int)ms.Length;
        if (len > 0 && ms.GetBuffer()[len - 1] == (byte)'\r')
            len--;
        if (len > _maxLineBytes)
            return new BoundedLineResult(IsEof: false, IsOversized: true, Line: null);
        return new BoundedLineResult(
            IsEof: false,
            IsOversized: false,
            Line: Utf8NoBom.GetString(ms.GetBuffer(), 0, len));
    }
}
