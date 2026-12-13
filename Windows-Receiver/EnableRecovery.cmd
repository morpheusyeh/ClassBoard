@echo off
rem Register the recovery task for the current Windows user.
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File "%~dp0ReceiverRecovery.ps1" -Mode Install
pause
