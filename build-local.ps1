$ErrorActionPreference = "Stop"

$Project = Split-Path -Parent $MyInvocation.MyCommand.Path
$Version = "0.1.0"
$Artifact = "sable-physics-tree"
$Instance = if ($env:MC_INSTANCE) { $env:MC_INSTANCE } else { "C:\Users\n3m0\curseforge\minecraft\Instances\tfg-aero (test)" }
$Install = if ($env:MC_INSTALL) { $env:MC_INSTALL } else { "C:\Users\n3m0\curseforge\minecraft\Install" }
$JavaHome = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { "C:\Program Files\Java\jdk-21.0.10" }
$Java = Join-Path $JavaHome "bin"

$Classes = Join-Path $Project "build\classes"
$Deps = Join-Path $Project "build\deps"
$Libs = Join-Path $Project "build\libs"

function Resolve-One($Path, $Filter) {
    $matches = Get-ChildItem -Path $Path -Filter $Filter -Recurse -File -ErrorAction SilentlyContinue | Sort-Object FullName -Descending
    if (!$matches -or $matches.Count -eq 0) {
        throw "Missing dependency matching '$Filter' in '$Path'"
    }
    return $matches[0].FullName
}

function Resolve-LibraryJar($Base, $Relative, $Filter) {
    $path = Join-Path $Base $Relative
    return Resolve-One $path $Filter
}

New-Item -ItemType Directory -Force $Classes, $Deps, $Libs | Out-Null
Remove-Item -Recurse -Force (Join-Path $Classes "*") -ErrorAction SilentlyContinue
Remove-Item -Recurse -Force (Join-Path $Deps "*") -ErrorAction SilentlyContinue

$SableJar = Resolve-One (Join-Path $Instance "mods") "sable-neoforge-1.21.1-*.jar"
$NeoForgeVersion = (Get-ChildItem (Join-Path $Install "libraries\net\neoforged\neoforge") -Directory | Sort-Object Name -Descending | Select-Object -First 1).Name
$NeoForgeDir = Join-Path $Install "libraries\net\neoforged\neoforge\$NeoForgeVersion"

$JarjarEntries = & tar -tf $SableJar | Where-Object { $_ -like "META-INF/jarjar/sable-companion-common-*.jar" -or $_ -like "META-INF/jarjar/veil-neoforge-*.jar" }
foreach ($entry in $JarjarEntries) {
    & tar -xf $SableJar -C $Deps $entry
    if ($LASTEXITCODE -ne 0) { throw "Failed to extract $entry from $SableJar" }
}
$NestedJars = Get-ChildItem -Path (Join-Path $Deps "META-INF\jarjar") -Filter "*.jar" -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName }

$ClasspathEntries = @(
    (Resolve-LibraryJar $Install "libraries\net\minecraft\client" "client-*-srg.jar"),
    (Join-Path $NeoForgeDir "neoforge-$NeoForgeVersion-universal.jar"),
    (Join-Path $NeoForgeDir "neoforge-$NeoForgeVersion-client.jar"),
    (Resolve-LibraryJar $Install "libraries\net\neoforged\fancymodloader" "*.jar"),
    (Resolve-LibraryJar $Install "libraries\net\neoforged\bus" "*.jar"),
    (Resolve-LibraryJar $Install "libraries\net\fabricmc\sponge-mixin" "*.jar"),
    (Resolve-LibraryJar $Install "libraries\org\joml\joml" "*.jar"),
    (Resolve-LibraryJar $Install "libraries\it\unimi\dsi\fastutil" "*.jar"),
    (Resolve-LibraryJar $Install "libraries\org\slf4j\slf4j-api" "*.jar"),
    $SableJar
) + $NestedJars

$Classpath = $ClasspathEntries -join ";"
$Sources = Get-ChildItem -Recurse -Filter *.java (Join-Path $Project "src\main\java") | ForEach-Object { $_.FullName }
if (!$Sources -or $Sources.Count -eq 0) { throw "No Java sources found." }

& (Join-Path $Java "javac.exe") -proc:none --release 21 -encoding UTF-8 -cp $Classpath -d $Classes $Sources
if ($LASTEXITCODE -ne 0) { throw "javac failed with exit code $LASTEXITCODE" }

Copy-Item -Recurse -Force (Join-Path $Project "src\main\resources\*") $Classes
$JarPath = Join-Path $Libs "$Artifact-$Version.jar"
Remove-Item -Force $JarPath -ErrorAction SilentlyContinue
$Manifest = Join-Path $Project "build\MANIFEST.MF"
@(
    "Manifest-Version: 1.0",
    "Implementation-Title: Sable Physics Tree",
    "Implementation-Version: $Version",
    "Implementation-Vendor: Atl4s",
    ""
) | Set-Content -Encoding ASCII -LiteralPath $Manifest
& (Join-Path $Java "jar.exe") --create --file $JarPath --manifest $Manifest -C $Classes .
if ($LASTEXITCODE -ne 0) { throw "jar failed with exit code $LASTEXITCODE" }

Write-Host "Built $JarPath"

