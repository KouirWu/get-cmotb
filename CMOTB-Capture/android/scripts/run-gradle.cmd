@echo off
rem ASCII-path Gradle helper for Windows (see run-gradle.ps1 for the why).
rem Usage: scripts\run-gradle.cmd                      -> testDebugUnitTest + assembleDebug
rem        scripts\run-gradle.cmd :app:assembleDebug   -> any Gradle arguments
rem The -ExecutionPolicy Bypass only applies to this one process (no system setting is changed).
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0run-gradle.ps1" %*
exit /b %ERRORLEVEL%
