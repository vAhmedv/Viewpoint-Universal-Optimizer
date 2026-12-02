# PZViewpointOptimizer v4.2.3 Universal Build Script
param(
    [string]$GameDir = "",
    [string]$ZomboidUserDir = "",
    [string]$JdkBin = "",
    [string]$ZombieBuddyJar = "",
    [string]$ViewpointJar = ""
)

$ErrorActionPreference = "Stop"

$ProjectRoot = Split-Path -Parent $PSScriptRoot

# Locate Steam libraries if needed
$SteamLibs = New-Object System.Collections.Generic.List[string]
$SteamPath = (Get-ItemProperty "HKCU:\Software\Valve\Steam" -ErrorAction SilentlyContinue).SteamPath
if ($SteamPath) {
    $CleanSteam = ($SteamPath -replace '/', '\')
    $SteamLibs.Add($CleanSteam)
    $Vdf = Join-Path $CleanSteam "steamapps\libraryfolders.vdf"
    if (Test-Path $Vdf) {
        Get-Content $Vdf | ForEach-Object {
            if ($_ -match '"path"\s+"([^"]+)"') {
                $SteamLibs.Add(($Matches[1] -replace '\\\\', '\'))
            }
        }
    }
}
foreach ($FallbackLib in @("C:\Program Files (x86)\Steam", "C:\SteamLibrary", "D:\SteamLibrary", "E:\SteamLibrary")) {
    if (Test-Path $FallbackLib) { $SteamLibs.Add($FallbackLib) }
}
$UniqueLibs = $SteamLibs | Select-Object -Unique

if (-not $GameDir) {
    $GameDir = $UniqueLibs |
        ForEach-Object { Join-Path $_ "steamapps\common\ProjectZomboid" } |
        Where-Object { Test-Path (Join-Path $_ "projectzomboid.jar") } |
        Select-Object -First 1
}
if (-not $GameDir -or -not (Test-Path (Join-Path $GameDir "projectzomboid.jar"))) {
    throw "Could not locate Project Zomboid install directory. Pass -GameDir <path>."
}

if (-not $ZomboidUserDir) {
    $ZomboidUserDir = Join-Path $env:USERPROFILE "Zomboid"
}

if (-not $JdkBin) {
    if (Test-Path "$ProjectRoot\tools\jdk25\bin\javac.exe") {
        $JdkBin = "$ProjectRoot\tools\jdk25\bin"
    } elseif (Test-Path "$GameDir\jre64\bin\javac.exe") {
        $JdkBin = "$GameDir\jre64\bin"
    } else {
        $JavacCmd = Get-Command javac.exe -ErrorAction SilentlyContinue
        if ($JavacCmd) {
            $JdkBin = Split-Path -Parent $JavacCmd.Source
        }
    }
}
$Javac = Join-Path $JdkBin "javac.exe"
$JarTool = Join-Path $JdkBin "jar.exe"
if (-not (Test-Path $Javac) -or -not (Test-Path $JarTool)) {
    throw "JDK 25 javac/jar not found. Pass -JdkBin <path\to\jdk\bin>."
}

if (-not $ZombieBuddyJar) {
    if (Test-Path "$ProjectRoot\raw_sources\ZombieBuddy.jar") {
        $ZombieBuddyJar = "$ProjectRoot\raw_sources\ZombieBuddy.jar"
    } else {
        $ZombieBuddyJar = $UniqueLibs |
            ForEach-Object { Join-Path $_ "steamapps\workshop\content\108600\3619862853\mods\ZombieBuddy\42\media\java\ZombieBuddy.jar" } |
            Where-Object { Test-Path $_ } |
            Select-Object -First 1
    }
}
if (-not $ViewpointJar) {
    if (Test-Path "$ProjectRoot\raw_sources\Viewpoint.jar") {
        $ViewpointJar = "$ProjectRoot\raw_sources\Viewpoint.jar"
    } else {
        $ViewpointJar = $UniqueLibs |
            ForEach-Object { Join-Path $_ "steamapps\workshop\content\108600\3809306528\mods\Viewpoint\42\media\java\client\Viewpoint.jar" } |
            Where-Object { Test-Path $_ } |
            Select-Object -First 1
    }
}
if (-not $ZombieBuddyJar -or -not (Test-Path $ZombieBuddyJar)) {
    throw "ZombieBuddy.jar not found in raw_sources or Steam Workshop. Pass -ZombieBuddyJar <path>."
}
if (-not $ViewpointJar -or -not (Test-Path $ViewpointJar)) {
    throw "Viewpoint.jar not found in raw_sources or Steam Workshop. Pass -ViewpointJar <path>."
}

$Classpath = "$ZombieBuddyJar;$ViewpointJar;$GameDir\projectzomboid.jar"

$BuildDir = "$ProjectRoot\build"
$ClassesDir = "$BuildDir\classes"
$OutModRoot = "$ZomboidUserDir\mods\PZViewpointOptimizer"
$OutModCommonDir = "$OutModRoot\common"
$OutModDir = "$OutModRoot\42"
$OutJarDir = "$OutModDir\media\java\client"
$OutLuaClientDir = "$OutModDir\media\lua\client"
$OutLuaSharedDir = "$OutModDir\media\lua\shared"

$WorkshopSrcDir = "$ProjectRoot\src\resources\workshop"
$WorkshopRoot = "$ZomboidUserDir\Workshop\PZViewpointOptimizer"
$WorkshopModRoot = "$WorkshopRoot\Contents\mods\PZViewpointOptimizer"
$WorkshopCommonDir = "$WorkshopModRoot\common"
$WorkshopV42Dir = "$WorkshopModRoot\42"

Write-Host "=== Building PZViewpointOptimizer v4.2.3 Universal ===" -ForegroundColor Cyan

# 1. Clean classes dir and ensure target directories
if (Test-Path $ClassesDir) { Remove-Item -Recurse -Force $ClassesDir }
New-Item -ItemType Directory -Force -Path $ClassesDir, $OutModCommonDir, $OutJarDir, $OutLuaClientDir, $OutLuaSharedDir | Out-Null
New-Item -ItemType Directory -Force -Path $WorkshopCommonDir, "$WorkshopV42Dir\media\java\client", "$WorkshopV42Dir\media\lua\client", "$WorkshopV42Dir\media\lua\shared" | Out-Null

# 2. Remove any legacy third-party asset directories (100% zero-asset Steam Workshop clean)
foreach ($legacyDir in @("$OutModDir\media\voxel-studio", "$OutModDir\media\vpak", "$OutModDir\media\models")) {
    if (Test-Path $legacyDir) {
        Write-Host "Removing legacy asset folder ($legacyDir)..." -ForegroundColor Yellow
        Remove-Item -Recurse -Force $legacyDir
    }
}

# 3. Compile Java sources
Write-Host "Compiling Java 25 runtime and patches..." -ForegroundColor Yellow
$javaSources = Get-ChildItem -Path "$ProjectRoot\src\java" -Filter *.java -Recurse | Select-Object -ExpandProperty FullName
& $Javac -Xlint:unchecked -cp $Classpath -d $ClassesDir $javaSources

if ($LASTEXITCODE -ne 0) {
    Write-Host "Java compilation failed!" -ForegroundColor Red
    exit 1
}

# 4. Copy compute shader & resources into classes dir before JAR creation
$ResShaders = "$ProjectRoot\src\resources\shaders"
if (Test-Path $ResShaders) {
    $DestShaders = "$ClassesDir\shaders"
    New-Item -ItemType Directory -Force -Path $DestShaders | Out-Null
    Copy-Item -Path "$ResShaders\*" -Destination $DestShaders -Recurse -Force
    Write-Host "Bundled OpenGL 4.3 compute shader(s) into classes/shaders" -ForegroundColor Green
}

# 5. Create Manifest
$manifestFile = "$BuildDir\MANIFEST.MF"
@"
Manifest-Version: 1.0
ZB-Preload: true
Created-By: PZViewpointOptimizer v4.2.3 Universal Build Script

"@ | Set-Content -Path $manifestFile -Encoding ASCII

# 6. Package JAR
$targetJar = "$OutJarDir\PZViewpointOptimizer.jar"
Write-Host "Packaging JAR to $targetJar..." -ForegroundColor Yellow
& $JarTool --create --file $targetJar --manifest $manifestFile -C $ClassesDir .

if ($LASTEXITCODE -ne 0) {
    Write-Host "JAR packaging failed!" -ForegroundColor Red
    exit 1
}
Write-Host "JAR successfully built: $((Get-Item $targetJar).Length) bytes" -ForegroundColor Green

# 7. Create B42 common/mod.info & poster.png (matching Viewpoint layout; remove legacy 42/mod.info)
if (Test-Path "$OutModDir\mod.info") { Remove-Item -Force "$OutModDir\mod.info" }
$modInfoPath = "$OutModCommonDir\mod.info"
@"
name=PZViewpointOptimizer
id=PZViewpointOptimizer
description=v4.2.3 Universal Project Viewpoint Optimizer: Adaptive SoftHeap peak-RAM control, Zero-Loss GPU Compute Mipmaps + BC7/BC3 Atlas Disk Cache & Floor Compression, 28B ShellArena + KeptShell Disk Cache, Far & Micro-Prop Outline Culling, MAIN Thread Intra-Frame Spike Pacer (1% Low Smoother), 4-Axis Hardware Profiler (SteamOS/ROG Ally/Steam Deck APU & Linux Mesa detection, Terrain Relief Pool.RELIEF >=192M floor, 16GB Smart TexSizeCap, Dynamic 224-256M Pool.WALLS), Isometric VP Plus & Cabinet UV/Normal-Safe LOD1, Foliage-Safe LOD2 + Auto-Locking LOD Sliders, CharacterCull ratchet fix, Auto AMD GPU Guard.
author=Ahmed
modversion=4.2.3
poster=poster.png
versionMin=42.0.0
require=\ZombieBuddy,\Viewpoint
ZBVersionMin=2.3.0
javaJarFile=media/java/client/PZViewpointOptimizer.jar
javaPkgName=pz.viewpoint.optimizer.patches

"@ | Set-Content -Path $modInfoPath -Encoding UTF8
if (Test-Path "$WorkshopSrcDir\poster.png") {
    Copy-Item -Path "$WorkshopSrcDir\poster.png" -Destination "$OutModCommonDir\poster.png" -Force
}
Write-Host "Generated mod.info & poster.png at $OutModCommonDir (require=\ZombieBuddy,\Viewpoint)" -ForegroundColor Green

# 8. Copy Lua scripts (clean legacy keybinds from shared dir)
Copy-Item -Path "$ProjectRoot\src\lua\client\*.lua" -Destination $OutLuaClientDir -Force
Get-ChildItem -Path $OutLuaSharedDir -Filter "*.lua" -ErrorAction SilentlyContinue | Remove-Item -Force
$sharedLua = Get-ChildItem -Path "$ProjectRoot\src\lua\shared" -Filter "*.lua" -ErrorAction SilentlyContinue
if ($sharedLua) {
    Copy-Item -Path "$ProjectRoot\src\lua\shared\*.lua" -Destination $OutLuaSharedDir -Force
}
Write-Host "Copied Lua scripts to mod directory (no separate keybinds)" -ForegroundColor Green

# 9. Sync Steam Workshop package (preserving any existing workshop.txt ID/visibility)
if (Test-Path "$WorkshopSrcDir\preview.png") {
    Copy-Item -Path "$WorkshopSrcDir\preview.png" -Destination "$WorkshopRoot\preview.png" -Force
}
if (-not (Test-Path "$WorkshopRoot\workshop.txt") -and (Test-Path "$WorkshopSrcDir\workshop.txt")) {
    Copy-Item -Path "$WorkshopSrcDir\workshop.txt" -Destination "$WorkshopRoot\workshop.txt" -Force
    Write-Host "Created initial $WorkshopRoot\workshop.txt (visibility=unlisted)" -ForegroundColor Green
} else {
    Write-Host "Preserved existing $WorkshopRoot\workshop.txt" -ForegroundColor Yellow
}
Copy-Item -Path "$OutModCommonDir\*" -Destination $WorkshopCommonDir -Recurse -Force
Copy-Item -Path "$OutModDir\*" -Destination $WorkshopV42Dir -Recurse -Force
if (Test-Path "$WorkshopV42Dir\mod.info") { Remove-Item -Force "$WorkshopV42Dir\mod.info" }
Write-Host "Synced Steam Workshop staging package to $WorkshopRoot" -ForegroundColor Green

# 10. Steam Workshop Hygiene Verification (0 forbidden files / 0 redistributed assets / preview size check)
$forbidden = Get-ChildItem -Path $OutModRoot, $WorkshopRoot -Recurse -File | Where-Object {
    $_.Extension -in @('.exe', '.dll', '.bat', '.app', '.dylib', '.sh', '.so', '.zip', '.vpak', '.obj', '.mtl')
}
if ($forbidden) {
    Write-Host "ERROR: Forbidden or asset files detected in mod/workshop output!" -ForegroundColor Red
    $forbidden | ForEach-Object { Write-Host "  $($_.FullName)" -ForegroundColor Red }
    exit 1
}
$previewItem = Get-Item "$WorkshopRoot\preview.png" -ErrorAction SilentlyContinue
if (-not $previewItem -or $previewItem.Length -gt 1024000) {
    Write-Host "ERROR: Workshop preview.png missing or exceeds 1024000 bytes!" -ForegroundColor Red
    exit 1
}
Write-Host "Workshop hygiene check passed: 0 forbidden assets, preview.png=$($previewItem.Length) bytes" -ForegroundColor Green
Write-Host "=== Build Completed Successfully! ===" -ForegroundColor Cyan
