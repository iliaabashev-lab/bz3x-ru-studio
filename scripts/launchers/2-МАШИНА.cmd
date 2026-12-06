@echo off
rem bZ3X-RU Studio, button 2: read-only check of the car (Phase 0).
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0bz3x-ru-studio\scripts\button-car.ps1"
echo.
pause
