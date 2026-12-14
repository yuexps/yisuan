@echo off
chcp 65001 >nul
cd /d "%~dp0"
if exist "desktop\build\package\Yisuan\Yisuan.exe" (
    start "" "desktop\build\package\Yisuan\Yisuan.exe"
) else (
    call gradlew.bat :desktop:run --no-daemon
)
