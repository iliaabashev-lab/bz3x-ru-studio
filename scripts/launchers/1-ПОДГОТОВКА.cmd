@echo off
rem bZ3X-RU Studio, button 1: prepare this laptop (internet is needed once).
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0bz3x-ru-studio\scripts\button-setup.ps1" -Bundle "%~dp0."
echo.
pause
