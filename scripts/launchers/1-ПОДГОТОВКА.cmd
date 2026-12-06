@echo off
rem bZ3X-RU Studio, button 1: prepare this laptop from this folder. No internet needed.
setlocal
set "PY=%~dp0runtime\windows-x86_64\python\python.exe"
if not exist "%PY%" (
    echo runtime\windows-x86_64 is missing: copy the whole bz3x-perenos folder again.
    pause
    exit /b 1
)
"%PY%" -I -X utf8 "%~dp0bz3x-ru-studio\scripts\bz3x_boot.py" setup --bundle "%~dp0." --log "%~dp0setup-log.txt"
echo.
pause
