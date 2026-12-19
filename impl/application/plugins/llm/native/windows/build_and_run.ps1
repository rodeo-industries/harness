<#
.SYNOPSIS
    Development build-and-run launcher for the bare Cordis Desktop host on Windows (mirroring llm/native/script/build_and_run.sh).
.DESCRIPTION
    Builds CordisDesktop.csproj for win-x64 as Cordis.exe (-p:CordisAssemblyName=Cordis) with
    content-SHA256 caching, stages web assets, core/application sources, resolved Clojure JARs
    (keeping resources\plugins free of stale plugin copies so CORDIS_PLUGIN_PATH resolves directly
    against the repository checkout for live Ctrl+Shift+R hot-reload), and build-jdk metadata, and
    either prints the built Cordis.exe path (-BuildOnly) or launches the window with hot-reload
    pointed at the repository checkout.
.EXAMPLE
    .\impl\application\plugins\llm\native\windows\build_and_run.ps1
.EXAMPLE
    .\impl\application\plugins\llm\native\windows\build_and_run.ps1 -BuildOnly
.EXAMPLE
    .\impl\application\plugins\llm\native\windows\build_and_run.ps1 -ServerUrl http://127.0.0.1:41234
#>
[CmdletBinding()]
param(
    [switch]$BuildOnly,
    [string]$ServerUrl,
    [string]$Configuration = 'Release',
    [switch]$ForceRebuild
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$NativeWindows = Split-Path -Parent $MyInvocation.MyCommand.Path
$NativeDir = (Resolve-Path (Join-Path $NativeWindows '..')).Path
$LlmDir = (Resolve-Path (Join-Path $NativeDir '..')).Path
$SourcePlugins = (Resolve-Path (Join-Path $LlmDir '..')).Path
$Root = (Resolve-Path (Join-Path $SourcePlugins '..\..\..')).Path
$NativeWeb = Join-Path $NativeDir 'web'
$DevOut = Join-Path $NativeWindows '.build\cordis-win-x64'
$Resources = Join-Path $DevOut 'resources'
$CordisExe = Join-Path $DevOut 'Cordis.exe'

if (-not (Get-Command clojure -ErrorAction SilentlyContinue)) {
    throw 'Missing Clojure CLI (clojure) on PATH.'
}
if (-not (Get-Command dotnet -ErrorAction SilentlyContinue)) {
    throw 'Missing .NET SDK (dotnet) on PATH.'
}

function Get-Sha256Text {
    param([Parameter(Mandatory)][string]$Text)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $bytes = [Text.UTF8Encoding]::new($false).GetBytes($Text)
        return ([BitConverter]::ToString($sha.ComputeHash($bytes)) -replace '-', '').ToLowerInvariant()
    }
    finally {
        $sha.Dispose()
    }
}

function Get-FilesHashManifest {
    param([string[]]$Paths)
    $sb = [System.Text.StringBuilder]::new()
    foreach ($p in ($Paths | Sort-Object -Unique)) {
        if (Test-Path -LiteralPath $p -PathType Leaf) {
            $h = (Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash.ToLowerInvariant()
            [void]$sb.AppendLine("$h  $p")
        }
    }
    return $sb.ToString()
}

# Resolve JDK home and Clojure classpath JARs from impl\application\plugins\llm
$tempProbeFile = Join-Path ([IO.Path]::GetTempPath()) ("cordis-probe-" + [Guid]::NewGuid().ToString('N') + '.clj')
Push-Location $LlmDir
try {
    [IO.File]::WriteAllText(
        $tempProbeFile,
        '(run! println [(System/getProperty "java.home") (System/getProperty "java.class.path")])' + "`n",
        [Text.UTF8Encoding]::new($false)
    )
    $runtimeRaw = & clojure -Srepro -M $tempProbeFile
    if ($LASTEXITCODE -ne 0) {
        throw "Could not resolve JVM home and backend classpath via clojure (exit $LASTEXITCODE)."
    }
}
finally {
    Pop-Location
    if (Test-Path -LiteralPath $tempProbeFile -PathType Leaf) {
        Remove-Item -LiteralPath $tempProbeFile -Force -ErrorAction SilentlyContinue
    }
}

$runtimeLines = @($runtimeRaw | ForEach-Object { [string]$_ } | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
if ($runtimeLines.Count -lt 2) {
    throw 'Could not parse java.home and classpath from clojure.'
}
$JdkHome = $runtimeLines[$runtimeLines.Count - 2].Trim()
$Classpath = $runtimeLines[$runtimeLines.Count - 1].Trim()
$JarEntries = @(
    ($Classpath -split [IO.Path]::PathSeparator) |
        Where-Object { -not [string]::IsNullOrWhiteSpace($_) -and (Test-Path -LiteralPath $_ -PathType Leaf) }
)

$dotnetVersion = (& dotnet --version).Trim()
$nativeInputs = @(
    (Join-Path $NativeWindows 'CordisDesktop.csproj'),
    (Join-Path $NativeWindows 'build_and_run.ps1'),
    (Join-Path $NativeWeb 'native-bridge.js')
) + @(Get-ChildItem -LiteralPath $NativeWindows -Filter '*.cs' -File | ForEach-Object { $_.FullName })
$NativeFingerprint = Get-Sha256Text ("Cordis`n$Configuration`n$dotnetVersion`n" + (Get-FilesHashManifest -Paths $nativeInputs))

$CordisPaths = @(& (Join-Path $Root 'bin\cordis-paths.ps1'))
$CordisCoreSrc = $CordisPaths[0]
$CordisAppSrc = $CordisPaths[1]
$CordisBasePlugins = $CordisPaths[2]
$resourceInputs = [System.Collections.Generic.List[string]]::new()
foreach ($f in (Get-ChildItem -LiteralPath $NativeWeb -Recurse -File)) { $resourceInputs.Add($f.FullName) }
foreach ($f in (Get-ChildItem -LiteralPath $CordisCoreSrc -Recurse -File)) { $resourceInputs.Add($f.FullName) }
foreach ($f in (Get-ChildItem -LiteralPath $CordisAppSrc -Recurse -File)) { $resourceInputs.Add($f.FullName) }
foreach ($jar in $JarEntries) { $resourceInputs.Add($jar) }
$licensePath = Join-Path $Root 'LICENSE'
if (Test-Path -LiteralPath $licensePath -PathType Leaf) { $resourceInputs.Add($licensePath) }

$FullFingerprint = Get-Sha256Text ("$NativeFingerprint`n$JdkHome`n$SourcePlugins`n" + (Get-FilesHashManifest -Paths $resourceInputs.ToArray()))

$NativeStampFile = Join-Path $DevOut '.native-fingerprint'
$FullStampFile = Join-Path $DevOut '.fingerprint'
$ExistingNativeStamp = if (Test-Path -LiteralPath $NativeStampFile -PathType Leaf) { (Get-Content -Raw -LiteralPath $NativeStampFile).Trim() } else { '' }
$ExistingFullStamp = if (Test-Path -LiteralPath $FullStampFile -PathType Leaf) { (Get-Content -Raw -LiteralPath $FullStampFile).Trim() } else { '' }

$NeedsNativeBuild = $ForceRebuild -or (-not (Test-Path -LiteralPath $CordisExe -PathType Leaf)) -or ($ExistingNativeStamp -ne $NativeFingerprint)
$NeedsStage = $ForceRebuild -or $NeedsNativeBuild -or ($ExistingFullStamp -ne $FullFingerprint)

if ($NeedsNativeBuild) {
    New-Item -ItemType Directory -Force -Path $DevOut | Out-Null
    & dotnet publish (Join-Path $NativeWindows 'CordisDesktop.csproj') `
        -c $Configuration `
        -r win-x64 `
        --self-contained false `
        '-p:CordisAssemblyName=Cordis' `
        -o $DevOut | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "dotnet publish failed (exit $LASTEXITCODE)"
    }
    [IO.File]::WriteAllText($NativeStampFile, "$NativeFingerprint`n", [Text.UTF8Encoding]::new($false))
}

if ($NeedsStage) {
    $WebDir = Join-Path $Resources 'web'
    $SrcDir = Join-Path $Resources 'src'
    $PluginsDir = Join-Path $Resources 'plugins'
    $LibDir = Join-Path $PluginsDir 'llm\lib'

    # Clear stale copied plugin sources under resources\plugins so CORDIS_PLUGIN_PATH loads
    # live checkout plugins directly (enabling Ctrl+Shift+R hot-reload without stale shadows).
    if (Test-Path -LiteralPath $PluginsDir) {
        Remove-Item -LiteralPath $PluginsDir -Recurse -Force
    }
    New-Item -ItemType Directory -Force -Path $WebDir, $SrcDir, $LibDir | Out-Null

    # Bare Cordis does not ship a product startup manifest
    Remove-Item -LiteralPath (Join-Path $Resources 'startup.txt') -Force -ErrorAction SilentlyContinue

    Copy-Item -Path (Join-Path $NativeWeb '*') -Destination $WebDir -Recurse -Force
    if (Test-Path -LiteralPath $licensePath -PathType Leaf) {
        Copy-Item -LiteralPath $licensePath -Destination (Join-Path $Resources 'LICENSE') -Force
    }
    [IO.File]::WriteAllText((Join-Path $Resources 'build-jdk'), "$JdkHome`n", [Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText((Join-Path $Resources 'build-plugin-path'), "$SourcePlugins;$CordisBasePlugins`n", [Text.UTF8Encoding]::new($false))

    Copy-Item -Path (Join-Path $CordisCoreSrc '*') -Destination $SrcDir -Recurse -Force
    Copy-Item -Path (Join-Path $CordisAppSrc '*') -Destination $SrcDir -Recurse -Force

    foreach ($jar in $JarEntries) {
        Copy-Item -LiteralPath $jar -Destination $LibDir -Force
    }

    [IO.File]::WriteAllText($FullStampFile, "$FullFingerprint`n", [Text.UTF8Encoding]::new($false))
}

if (-not (Test-Path -LiteralPath $CordisExe -PathType Leaf)) {
    throw "Expected Cordis.exe at $CordisExe"
}

if ($BuildOnly) {
    Write-Output $CordisExe
    exit 0
}

$launchArgs = @()
if (-not [string]::IsNullOrWhiteSpace($ServerUrl)) {
    $launchArgs += @('--server', $ServerUrl)
}

$Sep = [IO.Path]::PathSeparator
$prevPluginPath = $env:CORDIS_PLUGIN_PATH
$prevHotReload = $env:CORDIS_HOT_RELOAD
try {
    if ([string]::IsNullOrWhiteSpace($prevPluginPath)) {
        $env:CORDIS_PLUGIN_PATH = $SourcePlugins
    }
    else {
        $env:CORDIS_PLUGIN_PATH = "$SourcePlugins$Sep$prevPluginPath"
    }
    if ([string]::IsNullOrWhiteSpace($env:CORDIS_HOT_RELOAD)) { $env:CORDIS_HOT_RELOAD = '1' }
    if ($launchArgs.Count -gt 0) {
        Start-Process -FilePath $CordisExe -ArgumentList $launchArgs
    }
    else {
        Start-Process -FilePath $CordisExe
    }
}
finally {
    $env:CORDIS_PLUGIN_PATH = $prevPluginPath
    $env:CORDIS_HOT_RELOAD = $prevHotReload
}
