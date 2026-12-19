<#
.SYNOPSIS
    Build/publish the Windows C# / .NET 8 Cordis Computer-Use native helper.
.DESCRIPTION
    Publishes CordisComputerUse.csproj for win-x64 into .build\win-x64\CordisComputerUse.exe
    (matching impl/application/plugins/llm/computer-use/driver.clj resolution order).
    Uses a SHA-256 source fingerprint to skip redundant rebuilds unless inputs change or -Force is set.
.EXAMPLE
    .\impl\application\plugins\llm\computer-use\windows\build.ps1
.EXAMPLE
    .\impl\application\plugins\llm\computer-use\windows\build.ps1 -BuildOnly
.EXAMPLE
    .\impl\application\plugins\llm\computer-use\windows\build.ps1 -SelfContained -Configuration Release
#>
[CmdletBinding()]
param(
    [switch]$SelfContained,
    [switch]$BuildOnly,
    [switch]$Force,
    [string]$Configuration = 'Release',
    [string]$OutputDir
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$Here = Split-Path -Parent $MyInvocation.MyCommand.Path
$ProjectPath = Join-Path $Here 'CordisComputerUse.csproj'
if ([string]::IsNullOrWhiteSpace($OutputDir)) {
    $OutputDir = Join-Path $Here '.build\win-x64'
}
$ExePath = Join-Path $OutputDir 'CordisComputerUse.exe'
$FingerprintPath = Join-Path $OutputDir '.build-fingerprint'

# Compute deterministic fingerprint across all helper sources, csproj, manifest, and build flags
$SourceFiles = @()
foreach ($name in @('CordisComputerUse.csproj', 'app.manifest')) {
    $p = Join-Path $Here $name
    if (Test-Path -LiteralPath $p) {
        $SourceFiles += Get-Item -LiteralPath $p
    }
}
$SourceFiles += Get-ChildItem -Path $Here -Filter '*.cs' -File | Sort-Object Name

$HashBuilder = New-Object System.Text.StringBuilder
[void]$HashBuilder.AppendLine("config=$Configuration;selfContained=$($SelfContained.IsPresent)")
foreach ($file in $SourceFiles) {
    $h = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash
    [void]$HashBuilder.AppendLine("$($file.Name)=$h")
}
$Sha256 = [System.Security.Cryptography.SHA256]::Create()
try {
    $Bytes = [System.Text.Encoding]::UTF8.GetBytes($HashBuilder.ToString())
    $Fingerprint = [BitConverter]::ToString($Sha256.ComputeHash($Bytes)).Replace('-', '').ToLowerInvariant()
}
finally {
    $Sha256.Dispose()
}

$NeedsBuild = $Force.IsPresent -or (-not (Test-Path -LiteralPath $ExePath))
if (-not $NeedsBuild -and (Test-Path -LiteralPath $FingerprintPath)) {
    $Prev = (Get-Content -LiteralPath $FingerprintPath -Raw -ErrorAction SilentlyContinue).Trim()
    if ($Prev -ne $Fingerprint) {
        $NeedsBuild = $true
    }
}
elseif (-not (Test-Path -LiteralPath $FingerprintPath)) {
    $NeedsBuild = $true
}

if ($NeedsBuild) {
    New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
    $SelfContainedArg = if ($SelfContained.IsPresent) { 'true' } else { 'false' }

    $PublishArgs = @(
        'publish', $ProjectPath,
        '-c', $Configuration,
        '-r', 'win-x64',
        '--self-contained', $SelfContainedArg,
        '-o', $OutputDir
    )

    if ($BuildOnly.IsPresent) {
        & dotnet @PublishArgs 1>&2
    }
    else {
        & dotnet @PublishArgs
    }

    if ($LASTEXITCODE -ne 0) {
        throw "dotnet publish failed for CordisComputerUse.csproj (exit $LASTEXITCODE)"
    }

    if (-not (Test-Path -LiteralPath $ExePath)) {
        throw "Expected CordisComputerUse.exe not found at $ExePath"
    }

    Set-Content -LiteralPath $FingerprintPath -Value $Fingerprint -NoNewline -Encoding UTF8
}

if ($BuildOnly.IsPresent) {
    Write-Output $ExePath
}
else {
    Write-Host "Built CordisComputerUse helper: $ExePath"
}
