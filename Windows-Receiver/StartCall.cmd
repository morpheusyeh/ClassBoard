@echo off
rem Auto-detect Python 3.9+, repair broken .call-env, fall back to Tsinghua PyPI mirror,
rem install aiortc as optional wheel-only (HTTPS fallback works without it), and log to call-start.log.
setlocal EnableDelayedExpansion
set "quiet="
if /i "%~1"=="--quiet" set "quiet=1"
cd /d "%~dp0"
set "LOG=%~dp0call-start.log"
set "MIRROR=https://pypi.tuna.tsinghua.edu.cn/simple"

if exist ".call-env\Scripts\python.exe" (
  ".call-env\Scripts\python.exe" -c "import sys" >nul 2>&1
  if errorlevel 1 rmdir /s /q ".call-env" >nul 2>&1
)

if not exist ".call-env\Scripts\python.exe" (
  call :find_python
  if not defined PYCMD (
    >"%LOG%" echo [%date% %time%] No usable Python 3.9+ found ^(tried py -3.12/-3.11/-3.13/-3.10/-3 and python^).
    goto fail
  )
  >>"%LOG%" echo [%date% %time%] Creating .call-env with !PYCMD!
  !PYCMD! -m venv .call-env >>"%LOG%" 2>&1
  if errorlevel 1 (
    rmdir /s /q ".call-env" >nul 2>&1
    goto fail
  )
)

if not exist ".call-env\ready-v3" (
  >>"%LOG%" echo [%date% %time%] Installing core call dependencies...
  ".call-env\Scripts\python.exe" -m pip install --disable-pip-version-check --timeout 30 requests sounddevice opencv-python pillow >>"%LOG%" 2>&1
  if errorlevel 1 (
    >>"%LOG%" echo [%date% %time%] Default PyPI failed, retrying via Tsinghua mirror...
    ".call-env\Scripts\python.exe" -m pip install --disable-pip-version-check --timeout 30 -i "%MIRROR%" --trusted-host pypi.tuna.tsinghua.edu.cn requests sounddevice opencv-python pillow >>"%LOG%" 2>&1
    if errorlevel 1 goto fail
  )
  >>"%LOG%" echo [%date% %time%] Installing optional WebRTC ^(aiortc^) wheel...
  ".call-env\Scripts\python.exe" -m pip install --disable-pip-version-check --timeout 30 --only-binary :all: aiortc >>"%LOG%" 2>&1
  if errorlevel 1 (
    ".call-env\Scripts\python.exe" -m pip install --disable-pip-version-check --timeout 30 --only-binary :all: -i "%MIRROR%" --trusted-host pypi.tuna.tsinghua.edu.cn aiortc >>"%LOG%" 2>&1
  )
  echo ready>".call-env\ready-v3"
)

set "PYW=.call-env\Scripts\pythonw.exe"
if not exist "%PYW%" set "PYW=.call-env\Scripts\python.exe"
if defined quiet (
  start "" /b "%PYW%" ClassBoardCall.py
) else (
  start "" "%PYW%" ClassBoardCall.py %*
)
if errorlevel 1 goto fail
exit /b 0

:find_python
set "PYCMD="
for %%P in ("py -3.12" "py -3.11" "py -3.13" "py -3.10" "py -3" "python") do (
  if not defined PYCMD (
    %%~P -c "import sys; raise SystemExit(0 if sys.version_info >= (3, 9) else 1)" >nul 2>&1
    if not errorlevel 1 set "PYCMD=%%~P"
  )
)
exit /b 0

:fail
if defined quiet exit /b 1
echo Failed to start ClassBoardCall. See call-start.log in this folder.
echo Install 64-bit Python 3.9-3.13 ^(3.12 recommended^) and check network, then retry.
pause
exit /b 1
