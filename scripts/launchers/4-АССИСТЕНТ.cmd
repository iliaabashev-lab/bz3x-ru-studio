@echo off
rem bZ3X-RU Studio, button 4: read-only. Collects how the car's own voice assistant can be called, so that Toy
rem can hand commands to it. Nothing is written to the car. Run after button 2, with the same USB cable.
rem adb uses the studio's own server on port 5039 and talks only to the one device it found (-s).
setlocal EnableExtensions
set "ADB=%~dp0runtime\windows-x86_64\sdk\platform-tools\adb.exe"
set "OUT=%~dp0assistant-report.txt"
set "PORT=5039"
set "LIST=%TEMP%\bz3x-assistant-devices-%RANDOM%.txt"
if not exist "%ADB%" (
    echo adb is missing: run button 1 first.
    pause
    exit /b 1
)
set "OWN="
"%ADB%" -P %PORT% start-server 1>"%LIST%" 2>&1
findstr /c:"started successfully" "%LIST%" 1>nul 2>nul && set "OWN=1"
set "LIST=%TEMP%\bz3x-assistant-list-%RANDOM%.txt"
"%ADB%" -P %PORT% devices 1>"%LIST%" 2>nul
set "SERIAL="
set "READY=0"
set "WAITING=0"
for /f "usebackq skip=1 tokens=1,2" %%a in ("%LIST%") do (
    if "%%b"=="device" (
        set /a READY+=1
        set "SERIAL=%%a"
    ) else (
        set /a WAITING+=1
        echo Found %%a in state %%b.
    )
)
del "%LIST%" 1>nul 2>nul
if %READY%==0 (
    if %WAITING% GTR 0 (
        echo unauthorized: allow USB debugging on the car screen. offline: plug the cable in again. Then run this again.
    ) else (
        echo The car is not connected. Plug in the USB cable, allow USB debugging on the car screen and run this again.
    )
    set "CODE=1"
    goto finish
)
if %READY% GTR 1 (
    echo More than one Android device is connected. Leave only the car USB cable and run this again.
    set "CODE=1"
    goto finish
)
set "D="%ADB%" -P %PORT% -s %SERIAL%"
echo Car %SERIAL%: reading the car assistant, about 1 minute...
> "%OUT%" echo == bZ3X assistant report, read-only, device %SERIAL% ==
>> "%OUT%" echo == voice packages ==
%D% shell "pm list packages -f 2>&1 | grep -i -E 'voice|speech|asr|vui|assist|iflytek|aispeech|txz|cerence|nuance|bear|xiaoxiong|xiaobai|baidu|tencent|semantic|nlu'" >> "%OUT%" 2>&1
>> "%OUT%" echo == assistant settings ==
%D% shell "settings get secure voice_interaction_service; settings get secure assistant; settings get secure voice_recognition_service; cmd role get-role-holders android.app.role.ASSISTANT" >> "%OUT%" 2>&1
>> "%OUT%" echo == packages in detail ==
%D% shell "for p in $(pm list packages 2>/dev/null | cut -d: -f2 | grep -i -E 'voice|speech|asr|vui|assist|iflytek|aispeech|txz|cerence|nuance|bear|xiaoxiong|xiaobai|semantic|nlu'); do echo \"##### $p\"; dumpsys package $p 2>&1 | head -n 600; done" >> "%OUT%" 2>&1
>> "%OUT%" echo == running voice services ==
%D% shell "dumpsys activity services 2>&1 | grep -i -E 'ServiceRecord.*(voice|speech|asr|vui|assist|iflytek|aispeech|txz|bear)'" >> "%OUT%" 2>&1
echo.
echo DONE. The file assistant-report.txt is in this folder. Send it to the person who set up Toy.
echo It holds only names of programs in the car, no personal data.
set "CODE=0"
:finish
rem Stop only the adb server that this button started: it would keep the folder busy.
if defined OWN "%ADB%" -P %PORT% kill-server 1>nul 2>nul
del "%TEMP%\bz3x-assistant-devices-*.txt" 1>nul 2>nul
pause
exit /b %CODE%
