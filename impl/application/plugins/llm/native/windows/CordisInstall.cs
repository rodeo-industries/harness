using System.Diagnostics;

namespace CordisDesktop;

internal sealed class CordisInstall
{
    private static readonly string[] DefaultPlugins =
    {
        "settings", "secrets", "llm/libraries", "llm/common", "llm/provider", "llm/provider/openai",
        "llm/sqlite", "llm/sandbox", "llm/tools", "llm/core-utilities", "llm/events", "llm/threads",
        "llm/runs", "llm/attachments", "llm/server", "llm/subagents", "llm/computer-use",
        "integrations/core", "integrations/google", "integrations/ms365",
        "llm/gui", "llm/http-server", "llm/server-owner"
    };

    public string ResourcesDir { get; }
    public string HomeDir { get; }
    public string LogsDir { get; }
    public bool IsDistribution { get; }

    public CordisInstall(string resourcesDir)
    {
        ResourcesDir = Path.GetFullPath(resourcesDir);
        var localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        if (string.IsNullOrWhiteSpace(localAppData))
        {
            localAppData = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "AppData", "Local");
        }
        HomeDir = Path.Combine(localAppData, "Cordis");
        LogsDir = Path.Combine(HomeDir, "logs");
        IsDistribution = File.Exists(Path.Combine(ResourcesDir, "runtimes", "java", "bin", "java.exe"));
    }

    public static string ResolveResourcesDirectory(string[] args)
    {
        for (var i = 0; i < args.Length - 1; i++)
        {
            if (string.Equals(args[i], "--resources", StringComparison.Ordinal))
            {
                return Path.GetFullPath(args[i + 1]);
            }
        }
        var baseDir = AppContext.BaseDirectory;
        var candidate = Path.Combine(baseDir, "resources");
        return Directory.Exists(candidate) ? candidate : baseDir;
    }

    public ProcessStartInfo BuildBackendStartInfo(string[] args)
    {
        Directory.CreateDirectory(HomeDir);
        Directory.CreateDirectory(LogsDir);

        var pluginsDir = Path.Combine(ResourcesDir, "plugins");
        var srcDir = Path.Combine(ResourcesDir, "src");
        var libGlob = Path.Combine(pluginsDir, "llm", "lib", "*");

        var javaExe = ResolveJavaExecutable();
        var psi = new ProcessStartInfo(javaExe)
        {
            UseShellExecute = false,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            CreateNoWindow = true
        };

        var existingPluginPath = Environment.GetEnvironmentVariable("CORDIS_PLUGIN_PATH");
        psi.Environment["CORDIS_PLUGIN_PATH"] = string.IsNullOrWhiteSpace(existingPluginPath)
            ? pluginsDir
            : pluginsDir + Path.PathSeparator + existingPluginPath;

        psi.ArgumentList.Add("--enable-native-access=ALL-UNNAMED");
        if (IsDistribution)
        {
            psi.ArgumentList.Add("-Dorg.sqlite.lib.path=" + Path.Combine(ResourcesDir, "runtimes"));
        }
        psi.ArgumentList.Add("-cp");
        psi.ArgumentList.Add(srcDir + Path.PathSeparator + libGlob);
        psi.ArgumentList.Add("clojure.main");
        psi.ArgumentList.Add("-m");
        psi.ArgumentList.Add("cordis.main");
        psi.ArgumentList.Add("cordis/plugins/startup");

        var startup = LoadStartupPlugins();
        foreach (var plugin in startup)
        {
            psi.ArgumentList.Add(plugin.StartsWith("cordis/plugins/", StringComparison.Ordinal)
                ? plugin
                : "cordis/plugins/" + plugin);
        }
        psi.ArgumentList.Add("--");
        psi.ArgumentList.Add("--owner-eof");
        return psi;
    }

    private string ResolveJavaExecutable()
    {
        var bundled = Path.Combine(ResourcesDir, "runtimes", "java", "bin", "java.exe");
        if (File.Exists(bundled)) return bundled;

        var envHome = Environment.GetEnvironmentVariable("JAVA_HOME");
        if (!string.IsNullOrWhiteSpace(envHome))
        {
            var candidate = Path.Combine(envHome, "bin", "java.exe");
            if (File.Exists(candidate)) return candidate;
        }

        var buildJdkPath = Path.Combine(ResourcesDir, "build-jdk");
        if (File.Exists(buildJdkPath))
        {
            var jdk = File.ReadAllText(buildJdkPath).Trim();
            if (!string.IsNullOrWhiteSpace(jdk))
            {
                var candidate = Path.Combine(jdk, "bin", "java.exe");
                if (File.Exists(candidate)) return candidate;
            }
        }

        return "java.exe";
    }

    private List<string> LoadStartupPlugins()
    {
        var manifestPath = Path.Combine(ResourcesDir, "startup.txt");
        var list = File.Exists(manifestPath)
            ? File.ReadAllLines(manifestPath)
                .Select(l => l.Trim())
                .Where(l => !string.IsNullOrEmpty(l) && !l.StartsWith('#'))
                .ToList()
            : DefaultPlugins.ToList();

        foreach (var req in new[] { "llm/attachments", "llm/server", "llm/http-server", "llm/server-owner" })
        {
            if (!list.Contains(req, StringComparer.Ordinal))
            {
                list.Add(req);
            }
        }
        return list;
    }
}
