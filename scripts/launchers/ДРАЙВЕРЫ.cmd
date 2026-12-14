@echo off
rem bZ3X-RU Studio, drivers: ELS27 (FTDI, CH340) and head unit USB debugging go into Windows in advance.
rem No cables and no internet needed. Windows asks for permission once: answer Yes.
setlocal
set "PY=%~dp0runtime\windows-x86_64\python\python.exe"
if not exist "%PY%" (
    echo runtime\windows-x86_64 is missing: copy the whole bz3x-perenos folder again.
    pause
    exit /b 1
)
"%PY%" -I -X utf8 "%~dp0bz3x-ru-studio\scripts\bz3x_boot.py" drivers install %*
echo.
pause
