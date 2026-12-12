param(
    [string]$KeyFile = (Join-Path $PSScriptRoot '../../key.txt'),
    [long]$Seed = 5788344346391385474,
    [switch]$Build,
    [switch]$Plan
)

$ErrorActionPreference = 'Stop'
$repository = Split-Path -Parent $PSScriptRoot
$manifest = Join-Path $repository 'src/main/resources/fabric.mod.json'
$version = (Get-Content -Raw -LiteralPath $manifest | ConvertFrom-Json).version
$scene = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'scenes/live-dripleaf-delivery.json')).Path
$kit = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'kits/netherite-survival.json')).Path

Write-Output "AICraft $version · live-dripleaf-delivery · 种子 $Seed"
Write-Output 'OpenCode Go · deepseek-v4.1-flash · 自动思考 · 观察者夜视 · 一项交付任务'
if ($Plan) {
    $scenario = Get-Content -Raw -Encoding UTF8 -LiteralPath $scene | ConvertFrom-Json
    $queueStep = $scenario.steps | Where-Object id -eq 'request-one-of-each-dripleaf'
    Write-Output "任务提示词 · $scene"
    Write-Output ($queueStep.actions | Where-Object type -eq 'queue').text
    Write-Output "完整 Kit · $kit"
    Get-Content -Raw -Encoding UTF8 -LiteralPath $kit
    return
}

if ($Build) {
    & (Join-Path $repository 'build.ps1') -Regression
    if (-not $?) { exit 1 }
}

$credentialFile = (Resolve-Path -LiteralPath $KeyFile).Path
$launcherArgs = @((Join-Path $PSScriptRoot 'run_client.py'), '--timeout', '3700',
    '--opencode-key-file', $credentialFile, '--model', 'deepseek-v4.1-flash', '--thinking', 'auto',
    '--json-mode', "--seed=$Seed", '--kit', $kit, $scene)
& python -X utf8 -u @launcherArgs
exit $LASTEXITCODE
