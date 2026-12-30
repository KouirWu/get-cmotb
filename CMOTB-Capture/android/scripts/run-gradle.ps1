# Build / test helper for Windows.
#
# Why this exists: Gradle 8.9 on Windows mis-reads the test-worker classpath when the project path
# or GRADLE_USER_HOME contains non-ASCII characters (e.g. "E:\RGBT摄像"). The worker fails with
#   java.lang.ClassNotFoundException: worker.org.gradle.process.internal.worker.GradleWorkerMain
# (Gradle issue #30304). An ASCII-only directory junction in %TEMP% avoids the bug.
#
# Usage (from anywhere):
#   pwsh -File scripts\run-gradle.ps1                              # testDebugUnitTest + assembleDebug
#   pwsh -File scripts\run-gradle.ps1 :app:assembleDebug           # any Gradle args
#   pwsh -File scripts\run-gradle.ps1 --offline :app:testDebugUnitTest
#
# Environment fallbacks (only used when the variable is unset):
#   ANDROID_HOME    -> <repo>\.toolchain\android-sdk     (this workspace's lead-installed SDK)
#   GRADLE_USER_HOME-> <repo>\.toolchain\gradle-home
#   JAVA_HOME       -> D:\pycharm\PyCharm 2025.1\jbr    (JDK 21)
param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$GradleArgs
)

$ErrorActionPreference = 'Stop'

$androidDir = Split-Path -Parent $PSScriptRoot          # ...\CMOTB-Capture\android
$repoRoot = Split-Path -Parent (Split-Path -Parent $androidDir)  # ...\RGBT摄像

if (-not $GradleArgs -or $GradleArgs.Count -eq 0) {
    $GradleArgs = @('--no-daemon', '--console=plain', ':app:testDebugUnitTest', ':app:assembleDebug')
}

# The junction must exist before we derive fallback environment paths from it.
$link = Join-Path $env:TEMP 'cmotb-android-dev-link'
if (-not (Test-Path -LiteralPath $link)) {
    New-Item -ItemType Junction -Path $link -Target $repoRoot | Out-Null
}
$linkedAndroid = Join-Path $link 'CMOTB-Capture\android'
$linkedRoot = $link

if (-not $env:ANDROID_HOME) {
    $candidate = Join-Path $linkedRoot '.toolchain\android-sdk'
    if (Test-Path -LiteralPath $candidate) { $env:ANDROID_HOME = $candidate }
}
if (-not $env:GRADLE_USER_HOME) {
    $candidate = Join-Path $linkedRoot '.toolchain\gradle-home'
    if (Test-Path -LiteralPath $candidate) { $env:GRADLE_USER_HOME = $candidate }
}
if (-not $env:JAVA_HOME -and (Test-Path -LiteralPath 'D:\pycharm\PyCharm 2025.1\jbr')) {
    $env:JAVA_HOME = 'D:\pycharm\PyCharm 2025.1\jbr'
}
if (-not $env:ANDROID_HOME) {
    throw 'ANDROID_HOME is not set and no SDK was found at <repo>\.toolchain\android-sdk. Install Android SDK (platform 35, build-tools 35.0.0) and set ANDROID_HOME.'
}

# Offline/network fallback for the Gradle wrapper cache. This workspace keeps a pre-downloaded
# gradle-8.9-bin.zip at <repo>\.toolchain\android-dev\. Some networks block the wrapper's Java
# downloader (or the mirror returns an anti-bot HTML page that is not a zip). If the wrapper cache
# entry is missing or too small to be a real distribution, pre-seed it from that local zip.
try {
    $localZip = Join-Path $linkedRoot '.toolchain\android-dev\gradle-8.9-bin.zip'
    if ($env:GRADLE_USER_HOME -and (Test-Path -LiteralPath $localZip) -and ((Get-Item -LiteralPath $localZip).Length -gt 50000000)) {
        $dists = Join-Path $env:GRADLE_USER_HOME 'wrapper\dists\gradle-8.9-bin'
        if (Test-Path -LiteralPath $dists) {
            foreach ($hashDir in Get-ChildItem -LiteralPath $dists -Directory) {
                $zipPath = Join-Path $hashDir.FullName 'gradle-8.9-bin.zip'
                $ok = (Test-Path -LiteralPath $zipPath) -and ((Get-Item -LiteralPath $zipPath).Length -gt 50000000)
                if (-not $ok) {
                    Copy-Item -LiteralPath $localZip -Destination $zipPath -Force
                    Remove-Item -LiteralPath (Join-Path $hashDir.FullName 'gradle-8.9-bin.zip.part') -ErrorAction SilentlyContinue
                }
            }
        }
    }
} catch { }

# Always run through the ASCII junction (even if this checkout itself is ASCII, the SDK/toolchain
# sibling directory may not be).
Push-Location -LiteralPath $linkedAndroid
try {
    & (Join-Path $linkedAndroid 'gradlew.bat') @GradleArgs
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
