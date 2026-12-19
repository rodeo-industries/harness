Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$Cordis = Join-Path $PSScriptRoot 'cordis.ps1'
& $Cordis --startup-plugin cordis/plugins/llm/server-bootstrap @args
exit $LASTEXITCODE
