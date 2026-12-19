<#
.SYNOPSIS
    Build the native Windows AppContainer sandbox launcher (cordis-win-sandbox.exe).
.DESCRIPTION
    Compiles cordis-win-sandbox.c into a standalone x64 Win32 executable using MSVC cl.exe,
    clang-cl, or MinGW gcc (zero external dependencies; links only advapi32, userenv, ole32).
#>
[CmdletBinding()]
param(
    [string]$OutFile
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$Here = Split-Path -Parent $MyInvocation.MyCommand.Path
$SrcFile = Join-Path $Here 'cordis-win-sandbox.c'
if ([string]::IsNullOrWhiteSpace($OutFile)) {
    $OutFile = Join-Path $Here 'cordis-win-sandbox.exe'
}
$OutDir = Split-Path -Parent $OutFile
if (-not [string]::IsNullOrWhiteSpace($OutDir)) {
    New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
}

function Find-VsDevCmd {
    $vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
    if (Test-Path -LiteralPath $vswhere -PathType Leaf) {
        $installPath = (& $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath | Select-Object -First 1)
        if (-not [string]::IsNullOrWhiteSpace($installPath)) {
            $vcvars = Join-Path $installPath 'VC\Auxiliary\Build\vcvars64.bat'
            if (Test-Path -LiteralPath $vcvars -PathType Leaf) {
                return $vcvars
            }
        }
    }
    return $null
}

$ObjFile = [IO.Path]::ChangeExtension($OutFile, '.obj')

try {
    $cl = Get-Command cl.exe -ErrorAction SilentlyContinue
    if ($cl) {
        Write-Host "Building $OutFile with cl.exe..."
        & $cl.Source /nologo /W4 /WX /O2 /DUNICODE /D_UNICODE /Fo"$ObjFile" "$SrcFile" /link advapi32.lib userenv.lib ole32.lib /OUT:"$OutFile"
        if ($LASTEXITCODE -ne 0) { throw "cl.exe failed (exit $LASTEXITCODE)" }
    }
    elseif ($vcvars = Find-VsDevCmd) {
        Write-Host "Building $OutFile via MSVC ($vcvars)..."
        $cmd = "call `"$vcvars`" >nul && cl /nologo /W4 /WX /O2 /DUNICODE /D_UNICODE /Fo`"$ObjFile`" `"$SrcFile`" /link advapi32.lib userenv.lib ole32.lib /OUT:`"$OutFile`""
        & cmd.exe /d /c $cmd
        if ($LASTEXITCODE -ne 0) { throw "MSVC build failed (exit $LASTEXITCODE)" }
    }
    elseif ($clangCl = Get-Command clang-cl.exe -ErrorAction SilentlyContinue) {
        Write-Host "Building $OutFile with clang-cl.exe..."
        & $clangCl.Source /nologo /W4 /WX /O2 /DUNICODE /D_UNICODE /Fo"$ObjFile" "$SrcFile" /link advapi32.lib userenv.lib ole32.lib /OUT:"$OutFile"
        if ($LASTEXITCODE -ne 0) { throw "clang-cl.exe failed (exit $LASTEXITCODE)" }
    }
    elseif ($gcc = Get-Command gcc.exe -ErrorAction SilentlyContinue) {
        Write-Host "Building $OutFile with gcc.exe..."
        & $gcc.Source -Wall -Wextra -Werror -O2 -municode -DUNICODE -D_UNICODE "$SrcFile" -o "$OutFile" -ladvapi32 -luserenv -lole32
        if ($LASTEXITCODE -ne 0) { throw "gcc.exe failed (exit $LASTEXITCODE)" }
    }
    else {
        throw 'No C compiler found (install Visual Studio C++ Build Tools, clang-cl, or MinGW-w64 gcc).'
    }

    if (-not (Test-Path -LiteralPath $OutFile -PathType Leaf)) {
        throw "Build succeeded but output executable was not created: $OutFile"
    }
    Write-Output (Resolve-Path -LiteralPath $OutFile).Path
}
finally {
    if (Test-Path -LiteralPath $ObjFile -PathType Leaf) {
        Remove-Item -LiteralPath $ObjFile -Force -ErrorAction SilentlyContinue
    }
}
