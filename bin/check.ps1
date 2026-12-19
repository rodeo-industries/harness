Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$PluginFlags = [System.Collections.Generic.List[string]]::new()

foreach ($arg in $args) {
    switch ($arg) {
        '--native' { $PluginFlags.Add('--native') }
        '-Native' { $PluginFlags.Add('--native') }
        '--all' {
            $PluginFlags.Clear()
            $PluginFlags.Add('--native')
        }
        '-All' {
            $PluginFlags.Clear()
            $PluginFlags.Add('--native')
        }
        '--skip-proofs' { }
        '-SkipProofs' { }
        '-h' {
            Write-Output 'Usage: bin\check.ps1 [--native] [--all]'
            Write-Output 'Runs the Cordis LLM harness plugin test suite against the pinned cordis-impl dependency.'
            exit 0
        }
        '--help' {
            Write-Output 'Usage: bin\check.ps1 [--native] [--all]'
            Write-Output 'Runs the Cordis LLM harness plugin test suite against the pinned cordis-impl dependency.'
            exit 0
        }
        default {
            [Console]::Error.WriteLine("Unknown option: $arg")
            exit 2
        }
    }
}

$ClojureCmd = Get-Command clojure -ErrorAction SilentlyContinue
if (-not $ClojureCmd) {
    throw 'Missing Clojure CLI (clojure) on PATH.'
}

Push-Location $Root
try {
    Write-Host '==> Cordis LLM harness plugin test suite'
    & clojure -Srepro -M:plugin-test @PluginFlags
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
finally {
    Pop-Location
}
