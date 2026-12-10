param(
    [string]$KeyFile = (Join-Path $PSScriptRoot '..\..\key.txt'),
    [string]$Model = 'deepseek-v4.1-flash',
    [Nullable[long]]$Seed,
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
    '--model', $Model, '--json-mode', (Join-Path $PSScriptRoot 'scenes/live-survival-iron-pickaxe.json'))
if ($PSBoundParameters.ContainsKey('Seed')) { $arguments += "--seed=$Seed" }
if ($NoMonsters) { $arguments += '--no-monsters' }
& python -u @arguments
exit $LASTEXITCODE
