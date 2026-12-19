Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Write-CordisUsage {
    param([switch]$ToStdErr)
    $lines = @(
        'Usage: cordis [--workspace PATH] [PLUGIN-ID ...] [--plugins-file PATH | --plugins-fd FD] [-- ARG ...]',
        '       cordis [--workspace PATH] --startup-plugin ID [ARG ...]'
    )
    if ($ToStdErr) {
        foreach ($line in $lines) { [Console]::Error.WriteLine($line) }
    }
    else {
        foreach ($line in $lines) { Write-Output $line }
    }
}

$CliArgs = @($args)
$Startup = 'cordis/plugins/startup'
$WorkspaceOverride = $null
$ForwardArgs = [System.Collections.Generic.List[string]]::new()

$idx = 0
while ($idx -lt $CliArgs.Count) {
    $arg = $CliArgs[$idx]
    if ($arg -eq '-h' -or $arg -eq '--help') {
        Write-CordisUsage
        exit 0
    }
    elseif ($arg -eq '--workspace') {
        if ($idx + 1 -ge $CliArgs.Count -or [string]::IsNullOrWhiteSpace($CliArgs[$idx + 1])) {
            Write-CordisUsage -ToStdErr
            exit 2
        }
        $WorkspaceOverride = $CliArgs[$idx + 1]
        $idx += 2
    }
    elseif ($arg.StartsWith('--workspace=', [StringComparison]::Ordinal)) {
        $ws = $arg.Substring('--workspace='.Length)
        if ([string]::IsNullOrWhiteSpace($ws)) {
            Write-CordisUsage -ToStdErr
            exit 2
        }
        $WorkspaceOverride = $ws
        $idx += 1
    }
    elseif ($arg -eq '--startup-plugin') {
        if ($idx + 1 -ge $CliArgs.Count -or [string]::IsNullOrWhiteSpace($CliArgs[$idx + 1])) {
            Write-CordisUsage -ToStdErr
            exit 2
        }
        $Startup = $CliArgs[$idx + 1]
        $idx += 2
    }
    else {
        for ($j = $idx; $j -lt $CliArgs.Count; $j++) {
            $ForwardArgs.Add($CliArgs[$j])
        }
        break
    }
}

$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$ClojureCmd = Get-Command clojure -ErrorAction SilentlyContinue
if (-not $ClojureCmd) {
    throw 'Missing Clojure CLI (clojure) on PATH.'
}

# Resolve the checkout's dependencies, launcher JVM, and Cordis base plugins dir from deps.edn.
$tempProbeFile = Join-Path ([IO.Path]::GetTempPath()) ("cordis-probe-" + [Guid]::NewGuid().ToString('N') + '.clj')
Push-Location $Root
try {
    [IO.File]::WriteAllText(
        $tempProbeFile,
        '(require (quote [clojure.java.io :as io])) (let [app-src (.getParentFile (io/file (io/resource "cordis.clj"))) base-plugins (.getCanonicalPath (io/file (.getParentFile app-src) "plugins"))] (run! println [(System/getProperty "java.home") (.feature (Runtime/version)) (System/getProperty "java.class.path") base-plugins]))' + "`n",
        [Text.UTF8Encoding]::new($false)
    )
    $runtimeRaw = & clojure -Srepro -M $tempProbeFile
    if ($LASTEXITCODE -ne 0) {
        exit $LASTEXITCODE
    }
}
finally {
    Pop-Location
    if (Test-Path -LiteralPath $tempProbeFile -PathType Leaf) {
        Remove-Item -LiteralPath $tempProbeFile -Force -ErrorAction SilentlyContinue
    }
}

$runtimeLines = @($runtimeRaw | ForEach-Object { [string]$_ } | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
if ($runtimeLines.Count -lt 4) {
    throw 'Failed to resolve JVM home, classpath, and Cordis base plugins via clojure.'
}

$JavaHome = $runtimeLines[$runtimeLines.Count - 4].Trim()
$JavaFeature = 0
[void][int]::TryParse($runtimeLines[$runtimeLines.Count - 3].Trim(), [ref]$JavaFeature)
$Classpath = $runtimeLines[$runtimeLines.Count - 2].Trim()
$BasePlugins = $runtimeLines[$runtimeLines.Count - 1].Trim()

$JavaExe = Join-Path $JavaHome 'bin\java.exe'
if (-not (Test-Path -LiteralPath $JavaExe -PathType Leaf)) {
    $JavaExe = Join-Path $JavaHome 'bin\java'
}
if (-not (Test-Path -LiteralPath $JavaExe -PathType Leaf)) {
    throw "Java launcher not found under $JavaHome"
}

$PluginsRoot = Join-Path $Root 'impl\application\plugins'
$Sep = [IO.Path]::PathSeparator
$prevPluginPath = $env:CORDIS_PLUGIN_PATH
$prevWorkspace = $env:CORDIS_WORKSPACE
try {
    if ($null -ne $WorkspaceOverride) {
        $env:CORDIS_WORKSPACE = $WorkspaceOverride
    }
    $combinedPlugins = "$PluginsRoot$Sep$BasePlugins"
    if ([string]::IsNullOrEmpty($prevPluginPath)) {
        $env:CORDIS_PLUGIN_PATH = $combinedPlugins
    }
    else {
        $env:CORDIS_PLUGIN_PATH = "$combinedPlugins$Sep$prevPluginPath"
    }

    $javaArgs = [System.Collections.Generic.List[string]]::new()
    if ($JavaFeature -ge 22) {
        $javaArgs.Add('--enable-native-access=ALL-UNNAMED')
    }
    $javaArgs.Add('-cp')
    $javaArgs.Add($Classpath)
    $javaArgs.Add('clojure.main')
    $javaArgs.Add('-m')
    $javaArgs.Add('cordis.main')
    $javaArgs.Add($Startup)
    foreach ($a in $ForwardArgs) {
        $javaArgs.Add($a)
    }

    & $JavaExe @javaArgs
    exit $LASTEXITCODE
}
finally {
    $env:CORDIS_PLUGIN_PATH = $prevPluginPath
    $env:CORDIS_WORKSPACE = $prevWorkspace
}
