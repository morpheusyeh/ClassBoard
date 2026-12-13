@echo off
rem Remove the recovery task without deleting classroom data.
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File "%~dp0ReceiverRecovery.ps1" -Mode Remove
pause
