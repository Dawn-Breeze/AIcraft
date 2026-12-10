param(
    [string]$KeyFile = (Join-Path $PSScriptRoot '..\..\key.txt'),
    [string]$Model = 'deepseek-v4.1-flash',
    [Nullable[long]]$Seed,
    [int[]]$ObserverAt,
    [switch]$NoMonsters,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$credentialFile = (Resolve-Path -LiteralPath $KeyFile).Path
if (-not $SkipBuild) {
    & (Join-Path (Split-Path -Parent $PSScriptRoot) 'build.ps1') -Regression
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

$arguments = @((Join-Path $PSScriptRoot 'run_client.py'), '--opencode-key-file', $credentialFile,
    '--model', $Model, '--json-mode', '--timeout', '3200',
    '--kit', (Join-Path $PSScriptRoot 'kits/netherite-survival.json'),
    (Join-Path $PSScriptRoot 'scenes/live-deepslate-emerald.json'))
if ($PSBoundParameters.ContainsKey('Seed')) { $arguments += "--seed=$Seed" }
if ($PSBoundParameters.ContainsKey('ObserverAt')) { $arguments += @('--natural-observer') + $ObserverAt }
if ($NoMonsters) { $arguments += '--no-monsters' }
& python -u @arguments
exit $LASTEXITCODE
