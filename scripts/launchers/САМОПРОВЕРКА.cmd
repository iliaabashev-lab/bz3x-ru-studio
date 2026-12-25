@echo off
rem bZ3X-RU Studio, SELF-CHECK: run at home before the trip. No car, no cables, no internet, a few seconds.
rem Nothing is sent to the car or to the ports.
setlocal
set "PY=%~dp0runtime\windows-x86_64\python\python.exe"
if not exist "%PY%" (
    echo runtime\windows-x86_64 is missing: copy the whole bz3x-perenos folder again.
    pause
    exit /b 1
)
"%PY%" -I -X utf8 "%~dp0bz3x-ru-studio\scripts\bz3x_boot.py" selfcheck %*
echo.
pause
