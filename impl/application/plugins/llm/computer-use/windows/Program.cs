using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using System.Threading.Channels;
using System.Windows.Forms;

namespace CordisComputerUse;

/// <summary>
/// Entry point for the Cordis Windows Computer-Use Native Helper.
/// Runs a UTF-8 (no-BOM) NDJSON-RPC 2.0 loop over stdin/stdout with:
///   - synchronized stdout writer (safe for out-of-band kill_switch notifications)
///   - parent PID watchdog via CORDIS_CU_PARENT_PID
///   - two dedicated FIFO serial dispatch lanes (control lane bypasses slow actions without reordering)
///   - bounded graceful drain on clean stdin EOF so pipelined responses are never dropped
///   - all 15 JSON-RPC 2.0 methods matching macos-helper and computer-use.clj 1:1
///   - deterministic disposal of COM UIA, GDI/WGC bitmaps, and global hotkey pump
/// </summary>
internal static class Program
{
    public const string HelperVersion = "1.0.0";

    private static readonly object StdoutLock = new();
    private static int _maxImageEdge = 1280;

    private static int Main(string[] args)
    {
        var utf8NoBom = new UTF8Encoding(encoderShouldEmitUTF8Identifier: false);
        Console.InputEncoding = utf8NoBom;
        Console.OutputEncoding = utf8NoBom;

        if (OperatingSystem.IsWindows())
        {
            try
            {
                Application.SetHighDpiMode(HighDpiMode.PerMonitorV2);
            }
            catch
            {
                // Manifest already declares PerMonitorV2
            }
        }

        var parentPid = ParseEnvInt("CORDIS_CU_PARENT_PID");

        using var cts = new CancellationTokenSource();
        var policy = new CoordinateMath.DriverPolicy(Environment.ProcessId, parentPid);
        using var killSwitch = new KillSwitch(EmitNotification);
        using var capture = new CaptureEngine();

        // Two strict-FIFO single-consumer lanes:
        // - controlChannel: driver.hello, driver.configure, permissions.status, kill.engage, kill.reset
        //   (executes without waiting behind slow capture/snapshot/input actions)
        // - workChannel: runs on a dedicated STA thread so COM UIA and WinForms Clipboard run natively inline
        var channelOpts = new UnboundedChannelOptions { SingleReader = true, SingleWriter = true };
        var controlChannel = Channel.CreateUnbounded<RpcRequest>(channelOpts);
        var workChannel = Channel.CreateUnbounded<RpcRequest>(channelOpts);

        var controlWorker = Task.Run(async () =>
        {
            await foreach (var req in controlChannel.Reader.ReadAllAsync(cts.Token).ConfigureAwait(false))
            {
                HandleRequest(req, policy, killSwitch, uia: null, capture, input: null);
            }
        });

        var workDone = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var workThread = new Thread(() =>
        {
            try
            {
                using var uia = new UiaEngine();
                var input = new InputEngine(capture, uia, killSwitch, policy);
                while (workChannel.Reader.WaitToReadAsync(cts.Token).AsTask().GetAwaiter().GetResult())
                {
                    while (workChannel.Reader.TryRead(out var req))
                    {
                        HandleRequest(req, policy, killSwitch, uia, capture, input);
                    }
                }
            }
            catch (OperationCanceledException)
            {
                // Normal shutdown
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine($"[cordis-cu] Work STA thread error: {ex}");
            }
            finally
            {
                workDone.TrySetResult();
            }
        })
        {
            IsBackground = true,
            Name = "CordisCU-Work-STA"
        };
        if (OperatingSystem.IsWindows())
            workThread.SetApartmentState(ApartmentState.STA);
        workThread.Start();
        var workWorker = workDone.Task;

        Console.CancelKeyPress += (_, e) =>
        {
            e.Cancel = true;
            cts.Cancel();
        };

        AppDomain.CurrentDomain.ProcessExit += (_, _) =>
        {
            InputEngine.ReleaseAllModifiers();
        };

        // Start parent PID watchdog so helper never lingers if Cordis JVM crashes
        Task? watchdogTask = null;
        if (parentPid is > 0)
        {
            watchdogTask = StartParentWatchdog(parentPid.Value, cts);
        }

        var cleanEof = false;
        try
        {
            using var stdin = Console.OpenStandardInput();
            var reader = new BoundedUtf8LineReader(stdin, ProtocolCodec.MaxLineBytes, bufferSize: 16384);

            while (!cts.IsCancellationRequested)
            {
                BoundedLineResult readResult;
                try
                {
                    readResult = ReadLineWithCancellation(reader, cts.Token);
                }
                catch (OperationCanceledException)
                {
                    break;
                }

                if (readResult.IsEof)
                {
                    // Clean EOF on stdin -> drain already-enqueued requests before exiting
                    cleanEof = true;
                    break;
                }

                if (readResult.IsOversized)
                {
                    WriteStdoutLine(ProtocolCodec.SerializeError(
                        null,
                        RpcErrorCodes.InvalidRequest,
                        $"JSON-RPC frame exceeded {ProtocolCodec.MaxLineBytes} bytes."));
                    continue;
                }

                var line = readResult.Line;
                if (string.IsNullOrWhiteSpace(line))
                    continue;

                var req = ProtocolCodec.TryParseRequest(line, out var parseErr);
                if (req is null)
                {
                    WriteStdoutLine(ProtocolCodec.SerializeError(
                        null,
                        RpcErrorCodes.ParseError,
                        parseErr ?? "Malformed JSON-RPC request."));
                    continue;
                }

                var isControl = req.Method is "driver.hello" or "driver.configure" or "permissions.status"
                    or "kill.engage" or "kill.reset";

                if (isControl)
                    controlChannel.Writer.TryWrite(req);
                else
                    workChannel.Writer.TryWrite(req);
            }
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine($"[cordis-cu] Fatal loop error: {ex.Message}");
            return 1;
        }
        finally
        {
            controlChannel.Writer.TryComplete();
            workChannel.Writer.TryComplete();

            if (cleanEof && !cts.IsCancellationRequested)
            {
                // Bounded drain so pipelined stdin requests flush all responses cleanly before exit
                try
                {
                    Task.WhenAll(controlWorker, workWorker).Wait(TimeSpan.FromSeconds(10));
                }
                catch
                {
                    // Proceed with teardown on drain error/timeout
                }
            }

            cts.Cancel();
            InputEngine.ReleaseAllModifiers();
            try { Task.WhenAll(controlWorker, workWorker).Wait(TimeSpan.FromMilliseconds(500)); } catch { }
            try { watchdogTask?.Wait(TimeSpan.FromMilliseconds(250)); } catch { }
        }

        return 0;
    }

    private static void HandleRequest(
        RpcRequest req,
        CoordinateMath.DriverPolicy policy,
        KillSwitch killSwitch,
        UiaEngine? uia,
        CaptureEngine capture,
        InputEngine? input)
    {
        try
        {
            var result = Dispatch(req.Method, req.Params, policy, killSwitch, uia, capture, input);
            if (req.Id.HasValue)
                WriteStdoutLine(ProtocolCodec.SerializeResult(req.Id, result));
        }
        catch (RpcException ex)
        {
            if (req.Id.HasValue)
                WriteStdoutLine(ProtocolCodec.SerializeError(req.Id, ex));
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine($"[cordis-cu] Unhandled error in {req.Method}: {ex}");
            if (req.Id.HasValue)
                WriteStdoutLine(ProtocolCodec.SerializeError(req.Id, RpcErrorCodes.InternalError, ex.Message));
        }
    }

    private static Dictionary<string, object?> Dispatch(
        string method,
        JsonElement? @params,
        CoordinateMath.DriverPolicy policy,
        KillSwitch killSwitch,
        UiaEngine? uia,
        CaptureEngine capture,
        InputEngine? input)
    {
        switch (method)
        {
            case "driver.hello":
                return HandleDriverHello(killSwitch);

            case "driver.configure":
                return HandleDriverConfigure(@params, policy, capture);

            case "permissions.status":
            case "permissions.prompt":
                return BuildPermissionsStatus(prompted: false);

            case "displays.list":
            {
                var displays = WindowsInterop.ListDisplays();
                return new Dictionary<string, object?>
                {
                    ["displays"] = displays.Select(d => new Dictionary<string, object?>
                    {
                        ["display_id"] = d.DisplayId,
                        ["name"] = d.Name,
                        ["primary"] = d.Primary,
                        ["bounds"] = d.Bounds,
                        ["work_area"] = d.WorkArea,
                        ["scale_factor"] = d.ScaleFactor,
                        ["dpi"] = d.Dpi
                    }).ToList(),
                    ["virtual_screen"] = WindowsInterop.GetVirtualScreenBounds()
                };
            }

            case "windows.list":
            {
                var includeMinimized = ProtocolCodec.GetBool(@params, false, "include_minimized");
                var windows = WindowsInterop.ListWindows(includeMinimized);
                var fg = WindowsInterop.GetForegroundWindow();
                var fgId = fg != IntPtr.Zero ? WindowsInterop.FormatWindowId(fg) : null;

                return new Dictionary<string, object?>
                {
                    ["windows"] = windows.Select(w => WindowsInterop.WindowToDto(w, policy)).ToList(),
                    ["frontmost_window_id"] = fgId
                };
            }

            case "ax.snapshot":
            {
                var windowId = ProtocolCodec.GetString(@params, "window_id");
                var interactiveOnly = ProtocolCodec.GetBool(@params, true, "interactive_only");
                var maxDepth = ProtocolCodec.GetInt(@params, 8, "max_depth");
                var maxNodes = ProtocolCodec.GetInt(@params, 150, "max_nodes");
                var query = ProtocolCodec.GetString(@params, "query");
                var timeoutMs = ProtocolCodec.GetInt(@params, 2500, "timeout_ms");

                var targetWin = WindowsInterop.ResolveTargetWindow(windowId, policy, mutating: false);
                return uia!.Snapshot(targetWin, interactiveOnly, maxDepth, maxNodes, query, timeoutMs);
            }

            case "capture.screenshot":
            {
                var target = ProtocolCodec.GetString(@params, "target") ?? "frontmost";
                var windowId = ProtocolCodec.GetString(@params, "window_id");
                var displayId = ProtocolCodec.GetString(@params, "display_id");
                var currentMaxEdge = Volatile.Read(ref _maxImageEdge);
                var reqMaxEdge = ProtocolCodec.GetInt(@params, currentMaxEdge, "max_edge");
                var gridOverlay = ProtocolCodec.GetBool(@params, false, "grid_overlay");

                return capture.CaptureScreenshot(target, windowId, displayId, reqMaxEdge, gridOverlay, policy);
            }

            case "capture.zoom":
            {
                var frameId = ProtocolCodec.GetString(@params, "frame_id")
                    ?? throw RpcException.InvalidParams("capture.zoom requires 'frame_id'.");
                var x1 = ProtocolCodec.GetNullableInt(@params, "x1")
                    ?? throw RpcException.InvalidParams("capture.zoom requires integer 'x1'.");
                var y1 = ProtocolCodec.GetNullableInt(@params, "y1")
                    ?? throw RpcException.InvalidParams("capture.zoom requires integer 'y1'.");
                var x2 = ProtocolCodec.GetNullableInt(@params, "x2")
                    ?? throw RpcException.InvalidParams("capture.zoom requires integer 'x2'.");
                var y2 = ProtocolCodec.GetNullableInt(@params, "y2")
                    ?? throw RpcException.InvalidParams("capture.zoom requires integer 'y2'.");
                var zoomMaxEdge = ProtocolCodec.GetInt(@params, 1024, "max_edge");

                return capture.Zoom(frameId, x1, y1, x2, y2, zoomMaxEdge);
            }

            case "clipboard.read":
            {
                var maxChars = ProtocolCodec.GetInt(@params, 4096, "max_chars");
                var (text, truncated, origLen) = WindowsInterop.ReadClipboardText(maxChars);
                return new Dictionary<string, object?>
                {
                    ["text"] = text,
                    ["truncated"] = truncated,
                    ["length"] = origLen
                };
            }

            case "clipboard.write":
            {
                if (killSwitch.IsKilled)
                    throw RpcException.Killed();
                var text = ProtocolCodec.GetString(@params, "text") ?? string.Empty;
                var len = WindowsInterop.WriteClipboardText(text);
                return new Dictionary<string, object?>
                {
                    ["written"] = true,
                    ["length"] = len
                };
            }

            case "input.act":
                return input!.ExecuteAction(@params);

            case "kill.engage":
            {
                var reason = ProtocolCodec.GetString(@params, "reason") ?? "manual";
                killSwitch.Engage(reason, emitEvent: false);
                return new Dictionary<string, object?>
                {
                    ["killed"] = true,
                    ["reason"] = reason
                };
            }

            case "kill.reset":
            {
                killSwitch.Reset();
                return new Dictionary<string, object?>
                {
                    ["killed"] = false
                };
            }

            default:
                throw RpcException.MethodNotFound(method);
        }
    }

    private static Dictionary<string, object?> HandleDriverHello(KillSwitch killSwitch)
    {
        var perms = BuildPermissionsStatus(prompted: false);
        return new Dictionary<string, object?>
        {
            ["protocol_version"] = ProtocolCodec.ProtocolVersion,
            ["os"] = "windows",
            ["os_version"] = Environment.OSVersion.VersionString,
            ["arch"] = RuntimeInformation.ProcessArchitecture.ToString().ToLowerInvariant(),
            ["pid"] = Environment.ProcessId,
            ["boot_tag"] = CoordinateMath.ProcessBootTag,
            ["helper_version"] = HelperVersion,
            ["kill_hotkey"] = KillSwitch.DefaultHotkeyLabel,
            ["hotkey_registered"] = killSwitch.HotkeyRegistered,
            ["killed"] = killSwitch.IsKilled,
            ["capabilities"] = new Dictionary<string, object?>
            {
                ["accessibility"] = true,
                ["screen_capture"] = true,
                ["print_window"] = true,
                ["wgc_fallback"] = OperatingSystem.IsWindowsVersionAtLeast(10, 0, 19041),
                ["input_synthesis"] = true,
                ["kill_switch"] = true,
                ["clipboard"] = true,
                ["zoom"] = true,
                ["uipi_detection"] = true,
                ["per_monitor_dpi"] = true,
                ["display_redaction"] = true
            },
            ["permissions"] = perms
        };
    }

    private static Dictionary<string, object?> HandleDriverConfigure(
        JsonElement? @params,
        CoordinateMath.DriverPolicy policy,
        CaptureEngine capture)
    {
        var deniedIds = ProtocolCodec.GetNullableStringList(@params, "denied_ids");
        var deniedNames = ProtocolCodec.GetNullableStringList(@params, "denied_names");
        var allowlist = ProtocolCodec.GetNullableStringList(@params, "allowlist");
        var selfIds = ProtocolCodec.GetNullableStringList(@params, "self_ids");
        var selfPids = ProtocolCodec.GetNullableIntList(@params, "self_pids");

        var parentPid = ParseEnvInt("CORDIS_CU_PARENT_PID");
        var filtersChanged = policy.Configure(deniedIds, deniedNames, allowlist, selfIds, selfPids, Environment.ProcessId, parentPid);
        var clearedFrames = filtersChanged ? capture.ClearCache() : 0;

        var edge = ProtocolCodec.GetNullableInt(@params, "max_image_edge");
        if (edge.HasValue)
            Interlocked.Exchange(ref _maxImageEdge, Math.Clamp(edge.Value, 640, 2048));

        var (deniedCount, allowCount) = policy.Counts;
        return new Dictionary<string, object?>
        {
            ["ok"] = true,
            ["configured"] = true,
            ["denylist_app_ids_count"] = deniedCount,
            ["allowlist_count"] = allowCount,
            ["cleared_frames"] = clearedFrames,
            ["max_image_edge"] = Volatile.Read(ref _maxImageEdge)
        };
    }

    private static Dictionary<string, object?> BuildPermissionsStatus(bool prompted)
    {
        var selfRid = WindowsInterop.GetSelfIntegrityRid();
        var level = CoordinateMath.IntegrityLevelName(selfRid);
        var elevated = CoordinateMath.IsElevatedIntegrity(selfRid);

        return new Dictionary<string, object?>
        {
            ["os"] = "windows",
            ["accessibility"] = true,
            ["screen_recording"] = true,
            ["all_granted"] = true,
            ["uipi_integrity"] = level,
            ["uipi_rid"] = selfRid,
            ["elevated"] = elevated,
            ["prompted"] = prompted,
            ["guidance"] = elevated
                ? "Running elevated (High integrity)."
                : "Windows UIA and screen capture are ready at Medium integrity. Elevated (Administrator/UAC) windows cannot be controlled due to Windows UIPI."
        };
    }

    private static void EmitNotification(string method, object @params)
    {
        WriteStdoutLine(ProtocolCodec.SerializeNotification(method, @params));
    }

    private static void WriteStdoutLine(string json)
    {
        lock (StdoutLock)
        {
            Console.Out.Write(json);
            Console.Out.Write('\n');
            Console.Out.Flush();
        }
    }

    private static Task StartParentWatchdog(int parentPid, CancellationTokenSource cts)
    {
        return Task.Run(async () =>
        {
            while (!cts.IsCancellationRequested)
            {
                try
                {
                    await Task.Delay(2000, cts.Token).ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    break;
                }

                if (!IsProcessAlive(parentPid))
                {
                    Console.Error.WriteLine($"[cordis-cu] Parent PID {parentPid} exited; shutting down helper.");
                    cts.Cancel();
                    // Force clean exit if stdin read is blocked
                    Environment.Exit(0);
                    return;
                }
            }
        });
    }

    private static bool IsProcessAlive(int pid)
    {
        try
        {
            using var proc = Process.GetProcessById(pid);
            return !proc.HasExited;
        }
        catch
        {
            return false;
        }
    }

    private static BoundedLineResult ReadLineWithCancellation(BoundedUtf8LineReader reader, CancellationToken ct)
    {
        var task = reader.ReadLineAsync(ct).AsTask();
        return task.GetAwaiter().GetResult();
    }

    private static int? ParseEnvInt(string name)
    {
        var raw = Environment.GetEnvironmentVariable(name);
        return int.TryParse(raw, out var v) && v > 0 ? v : null;
    }
}
