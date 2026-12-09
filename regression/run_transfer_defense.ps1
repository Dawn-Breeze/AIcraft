param([switch]$SkipBuild)

$ErrorActionPreference = 'Stop'
$repository = Split-Path -Parent $PSScriptRoot
if (-not $SkipBuild) {
    & (Join-Path $repository 'build.ps1') -Regression
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

$launcher = Join-Path $PSScriptRoot 'run_client.py'
$scenes = @('transfer-defense-resume.json', 'transfer-defense-cancel.json') |
    ForEach-Object { Join-Path $PSScriptRoot "scenes/$_" }
& python -u $launcher --seed-routes @scenes
exit $LASTEXITCODE
