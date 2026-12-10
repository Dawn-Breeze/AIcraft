param([switch]$SkipBuild)

$ErrorActionPreference = 'Stop'
if (-not $SkipBuild) {
    & (Join-Path (Split-Path -Parent $PSScriptRoot) 'build.ps1') -Regression
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

$scene = Join-Path $PSScriptRoot 'scenes/portal-rolling-elytra.json'
& python -u (Join-Path $PSScriptRoot 'run_client.py') --timeout 620 $scene
exit $LASTEXITCODE
