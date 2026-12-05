@echo off
rem bZ3X-RU Studio: runs the CLI from the environment made by scripts\dev-env.ps1
setlocal
set "EXE="
if defined BZ3X_STUDIO_HOME if exist "%BZ3X_STUDIO_HOME%\venv\Scripts\bz3x-studio.exe" set "EXE=%BZ3X_STUDIO_HOME%\venv\Scripts\bz3x-studio.exe"
if not defined EXE if exist "%LOCALAPPDATA%\bz3x-ru-studio\venv\Scripts\bz3x-studio.exe" set "EXE=%LOCALAPPDATA%\bz3x-ru-studio\venv\Scripts\bz3x-studio.exe"
if not defined EXE if exist "%SystemDrive%\bz3x-studio\venv\Scripts\bz3x-studio.exe" set "EXE=%SystemDrive%\bz3x-studio\venv\Scripts\bz3x-studio.exe"
if not defined EXE (
    echo Environment not found. Run first: powershell -ExecutionPolicy ByPass -File "%~dp0dev-env.ps1"
    exit /b 1
)
"%EXE%" %*
exit /b %ERRORLEVEL%
