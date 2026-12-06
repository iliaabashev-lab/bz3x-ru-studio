@echo off
rem bZ3X-RU Studio on Windows: Python and libraries only from the bz3x-perenos folder.
setlocal
set "PY=%~dp0..\..\runtime\windows-x86_64\python\python.exe"
if not exist "%PY%" (
    echo runtime\windows-x86_64 is missing next to bz3x-ru-studio: run scripts\make-transfer.ps1
    exit /b 1
)
"%PY%" -I -X utf8 "%~dp0bz3x_boot.py" %*
exit /b %ERRORLEVEL%
