@echo off
setlocal
net session >nul 2>&1
if errorlevel 1 (
    echo [ERROR] Please right-click EnableSystemMode.cmd and choose "Run as administrator".
    pause
    exit /b 1
)
set "DIR=%~dp0"
if not exist "%DIR%ClassBoard.exe" (
    echo [ERROR] ClassBoard.exe not found in %DIR%
    pause
    exit /b 1
)
echo Stopping existing ClassBoardInputService if present...
sc.exe stop ClassBoardInputService >nul 2>&1
timeout /t 2 /nobreak >nul
sc.exe delete ClassBoardInputService >nul 2>&1
timeout /t 1 /nobreak >nul
copy /Y "%DIR%ClassBoard.exe" "%DIR%ClassBoardSystem.exe" >nul
if errorlevel 1 (
    echo [ERROR] Failed to copy ClassBoardSystem.exe.
    pause
    exit /b 1
)
sc.exe create ClassBoardInputService binPath= "\"%DIR%ClassBoardSystem.exe\" --input-service" start= auto obj= LocalSystem DisplayName= "ClassBoard System Input Service"
if errorlevel 1 (
    echo [ERROR] Failed to register ClassBoardInputService.
    pause
    exit /b 1
)
sc.exe failure ClassBoardInputService reset= 86400 actions= restart/5000/restart/10000/restart/30000 >nul
sc.exe start ClassBoardInputService
if errorlevel 1 (
    echo [ERROR] Failed to start ClassBoardInputService.
    pause
    exit /b 1
)
echo [OK] ClassBoard LocalSystem mode enabled. Lock-screen and elevated-window control is now active.
pause
