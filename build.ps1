param(
    [string]$MinecraftRoot = (Join-Path (Split-Path $PSScriptRoot -Parent) '.minecraft'),
    [string]$Profile = '26.3-Fabric 0.20.1',
    [string]$JavaHome = "$env:APPDATA\.minecraft\runtime\java-runtime-epsilon",
    [switch]$Regression
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$profileDir = Join-Path $MinecraftRoot "versions\$Profile"
$minecraft = Join-Path $profileDir "$Profile.jar"
$fabric = Join-Path $profileDir 'mods\fabric-api-0.167.0+26.3.jar'
$profileJson = Get-Content -Raw -LiteralPath (Join-Path $profileDir "$Profile.json") | ConvertFrom-Json
$libraries = foreach ($library in $profileJson.libraries) {
    $artifact = $library.downloads.artifact.path
    if (-not $artifact) {
        $group, $name, $version = $library.name -split ':', 3
        if (-not $version) { continue }
        $artifact = "$($group.Replace('.', '/'))/$name/$version/$name-$version.jar"
    }
    $path = Join-Path $MinecraftRoot "libraries\$artifact"
    if (Test-Path -LiteralPath $path) { $path }
}
$build = Join-Path $PSScriptRoot 'build'
$dist = Join-Path $build 'libs'
$stage = Join-Path $build ('compile-' + [Guid]::NewGuid().ToString('N'))
$classes = Join-Path $stage 'classes'
$api = Join-Path $stage 'fabric-api'
$resources = Join-Path $PSScriptRoot 'src/main/resources'
$manifest = Get-Content -Raw -LiteralPath (Join-Path $resources 'fabric.mod.json') | ConvertFrom-Json
$name = "aicraft-$($manifest.version)"
New-Item -ItemType Directory -Force -Path $dist, $classes, $api | Out-Null
try {
    $archive = [IO.Compression.ZipFile]::OpenRead($fabric)
    try {
        foreach ($entry in $archive.Entries) {
            if ($entry.FullName -like 'META-INF/jars/*.jar') {
                [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $api $entry.Name))
            }
        }
    } finally { $archive.Dispose() }
    $classpath = (@($minecraft, "$api\*") + @($libraries)) -join ';'
    $sources = @(Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'src/main/java') -Recurse -Filter '*.java' | Select-Object -ExpandProperty FullName)
    & (Join-Path $JavaHome 'bin/javac.exe') --release 25 -encoding UTF-8 -proc:none -classpath $classpath -d $classes @sources
    if ($LASTEXITCODE -ne 0) { throw 'Java compilation failed.' }
    & (Join-Path $JavaHome 'bin/jar.exe') --create --file (Join-Path $stage "$name.jar") -C $classes . -C $resources .
    if ($LASTEXITCODE -ne 0) { throw 'JAR creation failed.' }
    $archive = [IO.Compression.ZipFile]::OpenRead((Join-Path $stage "$name.jar"))
    try {
        $wiki = $archive.GetEntry('aicraft/aicraft-wiki-26.3.json.gz')
        if (!$wiki -or !$wiki.Length) { throw 'Missing bundled Wiki in release JAR.' }
        $sourceWiki = Join-Path $resources $wiki.FullName
        $stream = $wiki.Open()
        $sha = [Security.Cryptography.SHA256]::Create()
        try {
            $digest = [BitConverter]::ToString($sha.ComputeHash($stream)).Replace('-', '')
            if ($digest -ne (Get-FileHash -LiteralPath $sourceWiki -Algorithm SHA256).Hash) {
                throw 'Bundled Wiki checksum mismatch.'
            }
        } finally { $sha.Dispose(); $stream.Dispose() }
        Write-Output "Bundled Wiki verified ($($wiki.Length) bytes)"
    } finally { $archive.Dispose() }
    $regressionSources = Join-Path $stage 'sources/regression'
    New-Item -ItemType Directory -Path $regressionSources -Force | Out-Null
    foreach ($entry in @('java', 'resources', 'scenes', 'kits', 'README.md', 'run.py', 'run_client.py', 'run_planner_suite.ps1',
            'run_transfer_defense.ps1', 'run_iron_pickaxe.ps1', 'run_portal_rolling_elytra.ps1', 'run_survival_kit.ps1',
            'run_deepslate_emerald.ps1', 'run_oak_family_crafting.ps1', 'run_dripleaf_delivery.ps1', 'benchmark.py')) {
        Copy-Item -LiteralPath (Join-Path $PSScriptRoot "regression/$entry") -Destination $regressionSources -Recurse
    }
    $sourceInputs = @('src', 'build.ps1', 'generate-knowledge.py', 'import-wiki.py', 'pack-wiki-markdown.py', 'wiki-pages-26.3.tsv', 'README.md', 'engineering-ui.svg', 'control-center.svg') |
        ForEach-Object { Join-Path $PSScriptRoot $_ }
    $sourceInputs += (Join-Path $PSScriptRoot 'DEVLOG.md')
    $sourceInputs += $regressionSources
    Compress-Archive -LiteralPath $sourceInputs -DestinationPath (Join-Path $stage "$name-sources.zip")
    $outputs = @("$name.jar", "$name-sources.zip")
    if ($Regression) {
        $testClasses = Join-Path $stage 'regression'
        New-Item -ItemType Directory -Path $testClasses | Out-Null
        $testSources = @(Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'regression/java') -Recurse -Filter '*.java' |
            Select-Object -ExpandProperty FullName)
        & (Join-Path $JavaHome 'bin/javac.exe') --release 25 -encoding UTF-8 -proc:none -classpath "$classes;$classpath" -d $testClasses @testSources
        if ($LASTEXITCODE -ne 0) { throw 'Regression mod compilation failed.' }
        $testJar = "aicraft-regression-$($manifest.version).jar"
        & (Join-Path $JavaHome 'bin/jar.exe') --create --file (Join-Path $stage $testJar) -C $testClasses . -C (Join-Path $PSScriptRoot 'regression/resources') .
        if ($LASTEXITCODE -ne 0) { throw 'Regression JAR creation failed.' }
        $outputs += $testJar
    }
    foreach ($file in $outputs) {
        $target = Join-Path $dist $file
        if (Test-Path -LiteralPath $target) { Remove-Item -LiteralPath $target -Force }
        [IO.File]::Move((Join-Path $stage $file), $target)
        Write-Output $target
    }
} finally {
    $resolvedStage = (Resolve-Path -LiteralPath $stage).Path
    if ((Split-Path $resolvedStage -Parent) -eq (Resolve-Path -LiteralPath $build).Path -and
        (Split-Path $resolvedStage -Leaf) -match '^compile-[0-9a-f]{32}$') {
        Remove-Item -LiteralPath $resolvedStage -Recurse -Force
    }
}
