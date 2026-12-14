@echo off
rem bZ3X-RU Studio, UNDO: the same two cables as the autopilot (ELS27 in the OBD port, USB to the head unit).
rem Everything the program wrote into this car is undone step by step from its journals, then the head unit reboots.
rem Extra keys are passed on, for example: --dry-run (only show what would be undone), --adb-address IP:5039.
setlocal
set "PY=%~dp0runtime\windows-x86_64\python\python.exe"
if not exist "%PY%" (
    echo runtime\windows-x86_64 is missing: copy the whole bz3x-perenos folder again.
    pause
    exit /b 1
)
"%PY%" -I -X utf8 "%~dp0bz3x-ru-studio\scripts\bz3x_boot.py" autopilot --undo %*
echo.
pause
