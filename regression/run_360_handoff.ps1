param(
    [ValidateSet('Core', 'Regression', 'Dripleaf')]
    [string]$Suite = 'Core',
    [switch]$Build,
    [switch]$Plan,
    [string]$KeyFile = (Join-Path $PSScriptRoot '../../key.txt'),
    [long]$Seed = 5788344346391385474
)

$ErrorActionPreference = 'Stop'
if ($Suite -eq 'Dripleaf') {
    & (Join-Path $PSScriptRoot 'run_dripleaf_delivery.ps1') -KeyFile $KeyFile -Seed $Seed -Build:$Build -Plan:$Plan
    if ($Plan) { return }
    exit $LASTEXITCODE
}

$repository = Split-Path -Parent $PSScriptRoot
$launcher = Join-Path $PSScriptRoot 'run_client.py'
$scenes = switch ($Suite) {
    'Core' {
        'cruise-economy', 'cruise-nether-roof', 'end-transit-overworld', 'prospect-nether-lava-pocket'
    }
    'Regression' {
        'vertical-flight-takeoff', 'void-flight-go-around', 'precision-elytra-long', 'portal-rolling-elytra',
        'biome-prospecting', 'prospect-segmented-tunnel', 'planning-biome-approach',
        'prospect-height-dripleaf', 'shallow-water-gathering', 'mine-defense-shelter', 'mine-egress-reconnect'
    }
}
$timeoutSeconds = switch ($Suite) {
    'Core' { 300 }
    'Regression' { 620 }
}
$scenePaths = @($scenes | ForEach-Object {
    (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot "scenes/$_.json")).Path
})

$manifestPath = Join-Path $repository 'src/main/resources/fabric.mod.json'
$version = (Get-Content -Raw -LiteralPath $manifestPath | ConvertFrom-Json).version
Write-Output "AICraft $version · $Suite · 每次客户端启动最多 $timeoutSeconds 秒"
$scenes | Write-Output
Write-Output '离线运行，无模型调用，从空白路线簿开始。'
if ($Plan) { return }

if ($Build) {
    & (Join-Path $repository 'build.ps1') -Regression
    if (-not $?) { exit 1 }
}

& python -X utf8 -u $launcher --timeout $timeoutSeconds @scenePaths
exit $LASTEXITCODE
