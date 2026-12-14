@echo off
setlocal
net session >nul 2>&1
if errorlevel 1 (
    echo [ERROR] Please right-click DisableSystemMode.cmd and choose "Run as administrator".
    pause
    exit /b 1
)
set "DIR=%~dp0"
echo Stopping and removing ClassBoardInputService...
sc.exe stop ClassBoardInputService >nul 2>&1
timeout /t 2 /nobreak >nul
sc.exe delete ClassBoardInputService >nul 2>&1
if exist "%DIR%ClassBoardSystem.exe" del /F /Q "%DIR%ClassBoardSystem.exe" >nul 2>&1
echo [OK] ClassBoard LocalSystem mode disabled.
pause
