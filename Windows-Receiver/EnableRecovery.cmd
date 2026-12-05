@echo off
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File "%~dp0ReceiverRecovery.ps1" -Mode Install
pause
