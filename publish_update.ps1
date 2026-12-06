param(
    [Parameter(Mandatory = $true)]
    [string]$VersionName,
    [Parameter(Mandatory = $true)]
    [string]$CommitMessage,
    [Parameter(Mandatory = $true)]
    [string]$ReleaseTitle,
    [string]$ReleaseNotes = ""
)

$ErrorActionPreference = "Stop"
Set-Location "D:\antigravity_app"

# 1. Auto-increment versionCode & set versionName in app/build.gradle.kts
$gradleFile = "D:\antigravity_app\app\build.gradle.kts"
$content = Get-Content $gradleFile -Raw -Encoding UTF8
if ($content -match 'versionCode\s*=\s*(\d+)') {
    $nextCode = [int]$Matches[1] + 1
    $content = $content -replace 'versionCode\s*=\s*\d+', "versionCode = $nextCode"
    $content = $content -replace 'versionName\s*=\s*"[^"]+"', "versionName = `"$VersionName`""
    Set-Content -Path $gradleFile -Value $content -Encoding UTF8 -NoNewline
    Write-Host "[1/5] Bumped versionCode -> $nextCode, versionName -> $VersionName"
}

# 2. Build APK & Unit Tests
$env:GRADLE_USER_HOME = "D:\.gradle"
$env:GRADLE_OPTS = "-Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=7897 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7897"
Write-Host "[2/5] Building APK & running unit tests..."
.\gradlew.bat assembleDebug testDebugUnitTest --stacktrace
if ($LASTEXITCODE -ne 0) { throw "Gradle build failed with exit code $LASTEXITCODE" }

$apkPath = "D:\antigravity_app\app\build\outputs\apk\debug\app-debug.apk"

# 3. Git Sync & Push
Write-Host "[3/5] Committing and pushing to origin/main..."
git fetch --prune
git add -A
git commit -m $CommitMessage
git push origin main

# 4. Push directly via ADB (USB or Wireless ADB) to any connected physical phone
$adbExe = if (Test-Path "D:\AndroidSdk\platform-tools\adb.exe") { "D:\AndroidSdk\platform-tools\adb.exe" } else { "adb" }
$adbLines = & $adbExe devices
foreach ($line in ($adbLines | Select-Object -Skip 1)) {
    if ($line -match '^(\S+)\s+device$' -and $Matches[1] -notmatch '^(127\.0\.0\.1:|emulator-)') {
        $serial = $Matches[1]
        Write-Host "[4/5] Silently pushing update to connected phone ($serial)..."
        & $adbExe -s $serial install -r $apkPath
        & $adbExe -s $serial shell am start -n com.google.antigravity.mobile/com.example.antigravity.MainActivity
    }
}

# 5. Publish GitHub Release (and Local Bridge :8765/api/apk automatically serves $apkPath immediately!)
Write-Host "[5/5] Publishing GitHub Release v$VersionName..."
$tempDir = Join-Path $env:TEMP ("agy_rel_" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $tempDir | Out-Null
try {
    $namedApk = Join-Path $tempDir "Antigravity-Mobile.apk"
    Copy-Item $apkPath $namedApk -Force
    $notesPath = Join-Path $tempDir "notes.md"
    if ([string]::IsNullOrWhiteSpace($ReleaseNotes)) {
        $ReleaseNotes = "## Antigravity Mobile v$VersionName`n`n$ReleaseTitle"
    }
    Set-Content -Path $notesPath -Value $ReleaseNotes -Encoding UTF8
    gh release create "v$VersionName" $namedApk -R SucyMambavarang/antigravity_app -t "v$VersionName - $ReleaseTitle" -F $notesPath
} finally {
    Remove-Item $tempDir -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Host "[DONE] v$VersionName pushed to GitHub, Local Bridge (:8765/api/apk), and connected ADB devices!"
