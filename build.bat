@echo off
rem ============================================================
rem  CamRec build script - ASCII only (cmd.exe reads GBK)
rem  usage: build.bat          -> debug apk
rem         build.bat clean    -> wipe build output
rem
rem  Toolchain lookup:
rem    1. JAVA_HOME / ANDROID_HOME already set in the environment
rem    2. legacy D:\AndroidDev\... paths, if they exist
rem  Gradle comes from the wrapper, no local Gradle install is required.
rem ============================================================
setlocal

if not defined JAVA_HOME if exist "D:\AndroidDev\jdk17" set "JAVA_HOME=D:\AndroidDev\jdk17"
if not defined ANDROID_HOME if exist "D:\AndroidDev\sdk" set "ANDROID_HOME=D:\AndroidDev\sdk"
if not defined ANDROID_SDK_ROOT if defined ANDROID_HOME set "ANDROID_SDK_ROOT=%ANDROID_HOME%"
if not defined GRADLE_USER_HOME if exist "D:\AndroidDev\.gradle" set "GRADLE_USER_HOME=D:\AndroidDev\.gradle"

rem Optional: keep generated files out of the source tree.
if not defined CAMREC_OUTPUT_ROOT if exist "D:\AndroidDev\_build" set "CAMREC_OUTPUT_ROOT=D:\AndroidDev\_build"

cd /d "%~dp0"

if /i "%~1"=="clean" (
    call gradlew.bat cleanAll --console=plain --no-daemon
    goto :end
)

rem --no-daemon avoids the occasional "Address already in use: bind" when
rem a new Gradle daemon tries to reserve its lock-listener UDP port.
call gradlew.bat assembleDebug --console=plain --no-daemon

echo.
echo ===== APK output =====
if defined CAMREC_OUTPUT_ROOT (
    set "APK=%CAMREC_OUTPUT_ROOT%\CamRec\app\outputs\apk\debug\app-debug.apk"
) else (
    set "APK=app\build\outputs\apk\debug\app-debug.apk"
)
if exist "%APK%" echo %APK%

:end
endlocal

