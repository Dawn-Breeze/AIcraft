param(
    [string]$Scene = (Join-Path $PSScriptRoot 'scenes/survival-kit.json'),
    [string]$Kit = (Join-Path $PSScriptRoot 'kits/netherite-survival.json'),
    [Nullable[long]]$Seed,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
if (-not $SkipBuild) {
    & (Join-Path (Split-Path -Parent $PSScriptRoot) 'build.ps1') -Regression
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

$arguments = @($Scene, '--kit', $Kit)
if ($null -ne $Seed) { $arguments += @('--seed', "$Seed") }
& python -u (Join-Path $PSScriptRoot 'run_client.py') @arguments
exit $LASTEXITCODE
