@echo off
setlocal
if not exist "%~dp0runtime\python.exe" (
    echo Extract the entire ZIP into a folder, then run this file again.
    pause
    exit /b 1
)
"%~dp0runtime\python.exe" -B -X utf8 "%~dp0app\start.py" %*
if errorlevel 1 (
    pause
    exit /b 1
)
