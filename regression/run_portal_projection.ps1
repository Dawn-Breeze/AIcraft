param([string]$KeyFile = (Join-Path $PSScriptRoot '../../key.txt'), [switch]$SkipBuild, [switch]$Plan)
$ErrorActionPreference = 'Stop'
$scene = Join-Path $PSScriptRoot 'scenes/portal-projection.json'
$kit = Join-Path $PSScriptRoot 'kits/netherite-survival.json'
if ($Plan) {
    Write-Output "Kit $kit"
    Get-Content -Raw -Encoding UTF8 -LiteralPath $scene
    return
}
if (-not $SkipBuild) {
    & (Join-Path $PSScriptRoot '../build.ps1') -Regression
    if (-not $?) { exit 1 }
}
& python -X utf8 -u (Join-Path $PSScriptRoot 'run_client.py') --timeout 3700 --opencode-key-file $KeyFile --model deepseek-v4.1-flash --thinking auto --json-mode --seed=0 --no-monsters --kit $kit $scene
exit $LASTEXITCODE
