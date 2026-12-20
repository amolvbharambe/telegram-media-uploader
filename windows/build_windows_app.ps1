<#
.SYNOPSIS
  Zero-Token Local Builder for Telegram Media Uploader (Windows x64).
  Builds a native Edge WebView2 desktop .exe (--onedir), version+build stamped portable .zip,
  and optional Inno Setup per-user Setup.exe installer.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File windows\build_windows_app.ps1
  powershell -ExecutionPolicy Bypass -File windows\build_windows_app.ps1 -SkipInstaller
#>
param(
    [switch]$SkipVenv,
    [switch]$SkipInstaller,
    [string]$PythonExe = "python"
)

$ErrorActionPreference = "Stop"

$WinDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = Resolve-Path (Join-Path $WinDir "..")
$VersionMeta = Get-Content (Join-Path $WinDir "version.json") -Raw | ConvertFrom-Json
$AppVersion = [string]$VersionMeta.version
$AppBuild = [string]$VersionMeta.build
$BaseName = "TelegramUploader_v${AppVersion}_Build${AppBuild}_Windows_x64"

Write-Host "=== Building Telegram Media Uploader v$AppVersion (Build $AppBuild) [Windows x64] ==="

if (-not $SkipVenv) {
    $BuildVenv = Join-Path $WinDir "build_venv"
    if (-not (Test-Path $BuildVenv)) {
        Write-Host "1. Creating Windows build virtualenv..."
        & $PythonExe -m venv $BuildVenv
    }
    $PyBin = Join-Path $BuildVenv "Scripts\python.exe"
    Write-Host "2. Installing Windows dependencies (requirements-windows.txt)..."
    & $PyBin -m pip install --upgrade pip wheel
    & $PyBin -m pip install -r (Join-Path $WinDir "requirements-windows.txt")
} else {
    $PyBin = $PythonExe
}

Write-Host "3. Generating multi-resolution AppIcon.ico..."
$IconPath = Join-Path $WinDir "AppIcon.ico"
& $PyBin (Join-Path $WinDir "generate_icon.py") $IconPath

Write-Host "4. Refreshing Windows version_info.txt..."
$Parts = $AppVersion.Split(".")
$Maj = if ($Parts.Length -ge 1) { [int]$Parts[0] } else { 1 }
$Min = if ($Parts.Length -ge 2) { [int]$Parts[1] } else { 0 }
$Pat = if ($Parts.Length -ge 3) { [int]$Parts[2] } else { 0 }
$VersionInfoPath = Join-Path $WinDir "version_info.txt"
@"
VSVersionInfo(
  ffi=FixedFileInfo(
    filevers=($Maj, $Min, $Pat, $AppBuild),
    prodvers=($Maj, $Min, $Pat, $AppBuild),
    mask=0x3f,
    flags=0x0,
    OS=0x40004,
    fileType=0x1,
    subtype=0x0,
    date=(0, 0)
  ),
  kids=[
    StringFileInfo([
      StringTable(
        '040904B0',
        [
          StringStruct('CompanyName', 'amolvbharambe'),
          StringStruct('FileDescription', 'Telegram Media Uploader (Standalone Desktop App)'),
          StringStruct('FileVersion', '$AppVersion.$AppBuild'),
          StringStruct('InternalName', 'TelegramUploader'),
          StringStruct('LegalCopyright', 'Personal open-source project'),
          StringStruct('OriginalFilename', 'TelegramUploader.exe'),
          StringStruct('ProductName', 'Telegram Media Uploader'),
          StringStruct('ProductVersion', '$AppVersion (Build $AppBuild)')
        ]
      )
    ]),
    VarFileInfo([VarStruct('Translation', [1033, 1200])])
  ]
)
"@ | Set-Content -Path $VersionInfoPath -Encoding UTF8

$BuildDir = Join-Path $WinDir "build"
$DistDir = Join-Path $WinDir "dist"
$ReleaseDir = Join-Path $WinDir "dist_release"
foreach ($dir in @($BuildDir, $DistDir, $ReleaseDir)) {
    if (Test-Path $dir) { Remove-Item $dir -Recurse -Force }
    New-Item -ItemType Directory -Path $dir | Out-Null
}

Write-Host "5. Compiling native Windows x64 bundle with PyInstaller (--onedir --windowed)..."
$AppStatic = Join-Path $RepoRoot "app\static"
$VersionJson = Join-Path $WinDir "version.json"

Push-Location $RepoRoot
try {
    & $PyBin -m PyInstaller `
        --noconfirm `
        --clean `
        --onedir `
        --windowed `
        --name "TelegramUploader" `
        --icon "$IconPath" `
        --version-file "$VersionInfoPath" `
        --workpath "$BuildDir" `
        --distpath "$DistDir" `
        --specpath "$BuildDir" `
        --add-data "$AppStatic;app\static" `
        --add-data "$VersionJson;." `
        --collect-submodules uvicorn `
        --collect-submodules websockets `
        --collect-submodules webview `
        --hidden-import telethon `
        --hidden-import cryptg `
        --hidden-import aiosqlite `
        --hidden-import aiofiles `
        --hidden-import multipart `
        --hidden-import python_multipart `
        --hidden-import hachoir `
        --hidden-import hachoir.parser `
        --hidden-import hachoir.metadata `
        --hidden-import PIL `
        --hidden-import app.media_utils `
        --hidden-import upgrade_to_streamable `
        --hidden-import anyio `
        --hidden-import pydantic `
        --hidden-import fastapi `
        --hidden-import starlette `
        "windows\launcher.py"
} finally {
    Pop-Location
}

$OutAppDir = Join-Path $DistDir "TelegramUploader"
Copy-Item (Join-Path $RepoRoot "config.example.json") -Destination $OutAppDir -Force
Copy-Item (Join-Path $WinDir "README_Windows.md") -Destination $OutAppDir -Force
Copy-Item $VersionJson -Destination $OutAppDir -Force

# Optional: bundle ffmpeg.exe / ffprobe.exe if user placed them in windows\bin\
$LocalBinDir = Join-Path $WinDir "bin"
if (Test-Path $LocalBinDir) {
    $DestBin = Join-Path $OutAppDir "bin"
    New-Item -ItemType Directory -Path $DestBin -Force | Out-Null
    Copy-Item (Join-Path $LocalBinDir "*") -Destination $DestBin -Recurse -Force
    Write-Host "   Bundled optional binaries from windows\bin\"
}

$ZipPath = Join-Path $ReleaseDir "${BaseName}.zip"
Write-Host "6. Creating portable ZIP: $ZipPath"
Compress-Archive -Path $OutAppDir -DestinationPath $ZipPath -Force

if (-not $SkipInstaller) {
    $IsccCmd = Get-Command "iscc.exe" -ErrorAction SilentlyContinue
    $IsccPath = if ($IsccCmd) { $IsccCmd.Source } elseif (Test-Path "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe") {
        "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe"
    } elseif (Test-Path "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe") {
        "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe"
    } else {
        $null
    }

    if ($IsccPath) {
        Write-Host "7. Building Inno Setup per-user installer (.exe)..."
        & $IsccPath `
            "/DAppVersion=$AppVersion" `
            "/DAppBuild=$AppBuild" `
            "/DSourceDir=$OutAppDir" `
            "/DOutputDir=$ReleaseDir" `
            (Join-Path $WinDir "installer.iss")
    } else {
        Write-Host "7. Inno Setup (ISCC.exe) not found — portable ZIP created. Install Inno Setup 6 to also emit _Setup.exe."
    }
}

Write-Host "=== Done! Built artifacts (0 AI tokens): ==="
Get-ChildItem $ReleaseDir | Format-Table Name, @{Label="SizeMB";Expression={[math]::Round($_.Length / 1MB, 2)}} -AutoSize
