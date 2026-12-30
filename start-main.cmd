@echo off
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0deploy\start-main.ps1" %*
if errorlevel 1 pause
