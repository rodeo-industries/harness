Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$tempProbe = Join-Path ([IO.Path]::GetTempPath()) ("cordis-paths-" + [Guid]::NewGuid().ToString('N') + '.clj')
Push-Location $Root
try {
    [IO.File]::WriteAllText(
        $tempProbe,
        '(require (quote [clojure.java.io :as io])) (let [app-src (.getParentFile (io/file (io/resource "cordis.clj"))) core-src (.getParentFile (.getParentFile (io/file (io/resource "cordis/core.clj")))) base-plugins (io/file (.getParentFile app-src) "plugins")] (run! println [(.getCanonicalPath core-src) (.getCanonicalPath app-src) (.getCanonicalPath base-plugins) (System/getProperty "java.class.path")]))' + "`n",
        [Text.UTF8Encoding]::new($false)
    )
    $raw = & clojure -Srepro -M $tempProbe
    if ($LASTEXITCODE -ne 0) {
        exit $LASTEXITCODE
    }
    $lines = @($raw | ForEach-Object { [string]$_ } | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
    if ($lines.Count -lt 4) {
        throw 'Failed to resolve Cordis paths via clojure.'
    }
    $lines[($lines.Count - 4)..($lines.Count - 1)] | ForEach-Object { Write-Output $_.Trim() }
}
finally {
    Pop-Location
    if (Test-Path -LiteralPath $tempProbe -PathType Leaf) {
        Remove-Item -LiteralPath $tempProbe -Force -ErrorAction SilentlyContinue
    }
}
