@echo off
rem bZ3X-RU Studio, autopilot: ELS27 cable in the OBD port, USB cable to the head unit, the whole visit in one run.
rem Extra keys are passed on, for example: --dry-run, --clear-dtc, --hard-reset, --adb-address IP:5039.
setlocal
set "PY=%~dp0runtime\windows-x86_64\python\python.exe"
if not exist "%PY%" (
    echo runtime\windows-x86_64 is missing: copy the whole bz3x-perenos folder again.
    pause
    exit /b 1
)
"%PY%" -I -X utf8 "%~dp0bz3x-ru-studio\scripts\bz3x_boot.py" autopilot %*
echo.
pause
