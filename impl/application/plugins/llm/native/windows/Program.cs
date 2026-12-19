using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;

namespace CordisDesktop;

internal static class Program
{
    private const uint ATTACH_PARENT_PROCESS = 0xFFFFFFFF;

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool AttachConsole(uint dwProcessId);

    [STAThread]
    private static int Main(string[] args)
    {
        var resourcesDir = CordisInstall.ResolveResourcesDirectory(args);
        var install = new CordisInstall(resourcesDir);

        var allowMultiple = HasFlag(args, "--allow-multiple")
            || !string.IsNullOrEmpty(HttpChannel.ParseServerArgument(args));

        Mutex? singleInstanceMutex = null;
        CancellationTokenSource? activationCts = null;
        string? activationPipeName = null;

        if (OperatingSystem.IsWindows() && install.IsDistribution && !allowMultiple)
        {
            var instanceKey = ComputeInstanceKey(install.HomeDir);
            var mutexName = $"Local\\Cordis-SingleInstance-{instanceKey}";
            activationPipeName = $"Cordis-Activate-{instanceKey}";

            singleInstanceMutex = new Mutex(initiallyOwned: true, name: mutexName, out var createdNew);
            if (!createdNew)
            {
                SignalExistingInstance(activationPipeName);
                singleInstanceMutex.Dispose();
                return 0;
            }
        }

        try
        {
            ApplicationConfiguration.Initialize();

            var isRemoteServer = !string.IsNullOrEmpty(HttpChannel.ParseServerArgument(args));
            using var form = new MainForm(install, () => CreateConnection(args, install), isRemoteServer: isRemoteServer);

            if (activationPipeName is not null)
            {
                activationCts = new CancellationTokenSource();
                _ = ListenForActivationAsync(activationPipeName, form, activationCts.Token);
            }

            Application.Run(form);
            return 0;
        }
        finally
        {
            if (activationCts is not null)
            {
                try { activationCts.Cancel(); } catch { /* ignore */ }
                activationCts.Dispose();
            }
            if (singleInstanceMutex is not null)
            {
                try { singleInstanceMutex.ReleaseMutex(); } catch { /* ignore */ }
                singleInstanceMutex.Dispose();
            }
        }
    }

    private static string? FindMaintenanceCommand(string[] args)
    {
        for (var i = 0; i < args.Length; i++)
        {
            var arg = args[i];
            if (arg == "--resources" || arg == "--server")
            {
                i++; // skip option value
                continue;
            }
            if (arg == "--prepare-home" || arg == "--import-openrouter-key" || arg == "--import-inference-key")
            {
                return arg;
            }
        }
        return null;
    }

    private static bool HasFlag(string[] args, string flag)
    {
        for (var i = 0; i < args.Length; i++)
        {
            var arg = args[i];
            if (arg == "--resources" || arg == "--server")
            {
                i++;
                continue;
            }
            if (arg == flag)
            {
                return true;
            }
        }
        return false;
    }

    private static string ComputeInstanceKey(string homeDir)
    {
        var normalized = Path.GetFullPath(homeDir).ToUpperInvariant();
        var hash = SHA256.HashData(Encoding.UTF8.GetBytes(normalized));
        return Convert.ToHexString(hash)[..24];
    }

    private static void SignalExistingInstance(string pipeName)
    {
        for (var attempt = 0; attempt < 3; attempt++)
        {
            try
            {
                using var client = new NamedPipeClientStream(".", pipeName, PipeDirection.Out, PipeOptions.CurrentUserOnly);
                client.Connect(600);
                var payload = Encoding.UTF8.GetBytes("ACTIVATE\n");
                client.Write(payload, 0, payload.Length);
                client.Flush();
                return;
            }
            catch
            {
                Thread.Sleep(150);
            }
        }
    }

    private static async Task ListenForActivationAsync(string pipeName, MainForm form, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                await using var server = new NamedPipeServerStream(
                    pipeName,
                    PipeDirection.In,
                    1,
                    PipeTransmissionMode.Byte,
                    PipeOptions.CurrentUserOnly | PipeOptions.Asynchronous);

                await server.WaitForConnectionAsync(ct).ConfigureAwait(false);

                using var reader = new StreamReader(server, Encoding.UTF8, detectEncodingFromByteOrderMarks: false, leaveOpen: true);
                var line = await reader.ReadLineAsync(ct).ConfigureAwait(false);
                if (string.Equals(line, "ACTIVATE", StringComparison.Ordinal))
                {
                    form.ActivateFromSecondInstance();
                }
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch
            {
                try { await Task.Delay(200, ct).ConfigureAwait(false); }
                catch (OperationCanceledException) { break; }
            }
        }
    }

    private static HttpChannel CreateConnection(string[] args, CordisInstall install)
    {
        var serverUrl = HttpChannel.ParseServerArgument(args);
        if (!string.IsNullOrEmpty(serverUrl))
        {
            var masterToken = Environment.GetEnvironmentVariable("CORDIS_SERVER_TOKEN");
            var desktopToken = Environment.GetEnvironmentVariable("CORDIS_DESKTOP_TOKEN");
            return HttpChannel.ConnectRemote(serverUrl, masterToken, desktopToken);
        }

        // Default standalone launch: spawn bundled Cordis HTTP/1.1 + SSE server on loopback with --owner-eof.
        var serverPsi = install.BuildBackendStartInfo(args);
        return HttpChannel.SpawnLocalServer(serverPsi, logsDir: install.LogsDir);
    }
}
