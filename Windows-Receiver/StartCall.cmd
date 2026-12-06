@echo off
cd /d "%~dp0"
if not exist ".call-env\Scripts\python.exe" (
  py -3.12 -m venv .call-env
  if errorlevel 1 goto fail
)
if not exist ".call-env\ready-v2" (
  ".call-env\Scripts\python.exe" -m pip install requests sounddevice opencv-python pillow
  if errorlevel 1 goto fail
  echo ready>".call-env\ready-v2"
)
start "" ".call-env\Scripts\pythonw.exe" ClassBoardCall.py %*
if errorlevel 1 goto fail
exit /b 0
:fail
echo Install 64-bit Python 3.12 with the py launcher, then retry.
pause
