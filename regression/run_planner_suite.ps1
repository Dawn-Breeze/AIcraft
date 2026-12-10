param(
    [string]$KeyFile = (Join-Path $PSScriptRoot '..\..\key.txt'),
    [string]$Model = 'deepseek-v4.1-flash',
    [switch]$LongTaskOnly,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$repository = Split-Path -Parent $PSScriptRoot
$launcher = Join-Path $PSScriptRoot 'run_client.py'
$scenes = Join-Path $PSScriptRoot 'scenes'
$credentialFile = (Resolve-Path -LiteralPath $KeyFile).Path

if (-not $SkipBuild) {
    & (Join-Path $repository 'build.ps1') -Regression
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

$offline = @('planning-auto-budget.json', 'planning-slot-address.json', 'planning-revision.json', 'planning-survival-recovery.json') |
    ForEach-Object { Join-Path $scenes $_ }
& python -u $launcher @offline
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$liveCases = @('live-long-logistics.json')
if (-not $LongTaskOnly) { $liveCases += @('live-task-switching.json', 'live-chat-routing.json', 'live-cancel-pending.json') }
$live = @($liveCases | ForEach-Object { Join-Path $scenes $_ })
& python -u $launcher --opencode-key-file $credentialFile --model $Model --json-mode @live
exit $LASTEXITCODE
