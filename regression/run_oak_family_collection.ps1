param(
    [string]$KeyFile = (Join-Path $PSScriptRoot '../../key.txt'),
    [switch]$SkipBuild,
    [switch]$Plan
)

$ErrorActionPreference = 'Stop'
$repository = Split-Path -Parent $PSScriptRoot
$scene = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'scenes/live-oak-family-collection.json')).Path

$kit = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'kits/netherite-survival.json')).Path

if ($Plan) {
    Write-Output '主世界自然地形 · 出生点空箱 · 下界合金生存 Kit · OpenCode Go · deepseek-v4.1-flash · 单次任务'
    Get-Content -Raw -Encoding UTF8 -LiteralPath $scene
    return
}

$credentialFile = (Resolve-Path -LiteralPath $KeyFile).Path
if (-not $SkipBuild) {
    & (Join-Path $repository 'build.ps1') -Regression
    if (-not $?) { exit 1 }
}

$launcher = Join-Path $PSScriptRoot 'run_client.py'
& python -X utf8 -u $launcher --timeout 3700 --seed=0 --no-monsters --kit $kit `
    --opencode-key-file $credentialFile --model deepseek-v4.1-flash --thinking auto --json-mode $scene
exit $LASTEXITCODE
