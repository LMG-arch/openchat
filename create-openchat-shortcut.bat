@echo off
setlocal
chcp 65001 >nul
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0deploy\windows\create-desktop-shortcut.ps1" %*
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" (
    echo.
    echo [openchat] shortcut creation failed with exit code %RC%.
    pause
)
exit /b %RC%
