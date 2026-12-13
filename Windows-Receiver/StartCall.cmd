@echo off
rem Resolve dependencies relative to this script even when started from a shortcut.
setlocal
set "quiet="
if /i "%~1"=="--quiet" set "quiet=1"
cd /d "%~dp0"
if not exist ".call-env\Scripts\python.exe" (
  py -3.12 -m venv .call-env
  if errorlevel 1 goto fail
)
if not exist ".call-env\ready-v3" (
  ".call-env\Scripts\python.exe" -m pip install requests sounddevice opencv-python pillow
  if errorlevel 1 goto fail
  ".call-env\Scripts\python.exe" -m pip install aiortc
  if errorlevel 1 goto fail
  echo ready>".call-env\ready-v3"
)
if defined quiet (
  start "" /b ".call-env\Scripts\pythonw.exe" ClassBoardCall.py
) else (
  start "" ".call-env\Scripts\pythonw.exe" ClassBoardCall.py %*
)
if errorlevel 1 goto fail
exit /b 0
:fail
if defined quiet exit /b 1
echo Install 64-bit Python 3.12 with the py launcher, then retry.
pause
