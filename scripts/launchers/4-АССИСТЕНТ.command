#!/bin/sh
# bZ3X-RU Studio, кнопка 4: только чтение. Собирает, как вызывается штатный голосовой ассистент машины,
# чтобы Той мог передавать ему команды. В машину ничего не пишется. Запускать после кнопки 2, с тем же
# кабелем USB. adb работает через свой сервер студии (порт 5039) и только с одним найденным устройством (-s).
# macOS: двойной щелчок. Linux: sh 4-АССИСТЕНТ.command
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd) || exit 1
case "$(uname -s)" in
    Darwin) os=macos ;;
    *) os=linux ;;
esac
case "$(uname -m)" in
    arm64|aarch64) arch=arm64 ;;
    *) arch=x86_64 ;;
esac
adb="$here/runtime/$os-$arch/sdk/platform-tools/adb"
out="$here/assistant-report.txt"
port=5039

own=
finish() {
    [ -z "$own" ] || "$adb" -P "$port" kill-server >/dev/null 2>&1
    printf '\nНажмите Enter, чтобы закрыть окно. '
    read -r _ || true
    exit "$1"
}

if [ ! -x "$adb" ]; then
    echo "Нет adb ($adb): сначала кнопка 1."
    finish 1
fi
# Свой сервер adb закрывается в finish: иначе он держит папку занятой.
case "$("$adb" -P "$port" start-server 2>&1)" in
    *"started successfully"*) own=1 ;;
esac
devices=$("$adb" -P "$port" devices 2>/dev/null | sed '1d' | tr -d '\r' | grep .)
ready=$(printf '%s\n' "$devices" | awk '$2 == "device" { print $1 }')
count=$(printf '%s\n' "$ready" | grep -c .)
if [ "$count" -eq 0 ]; then
    if [ -n "$devices" ]; then
        printf '%s\n' "$devices"
        echo "unauthorized: разрешите отладку по USB на экране машины; offline: переподключите кабель. Затем запустите снова."
    else
        echo "Машина не подключена: вставьте кабель USB, разрешите отладку по USB на экране машины и запустите снова."
    fi
    finish 1
fi
if [ "$count" -gt 1 ]; then
    echo "Подключено несколько устройств Android:"
    printf '%s\n' "$ready"
    echo "Оставьте только кабель машины и запустите снова."
    finish 1
fi
serial=$ready

D() {
    "$adb" -P "$port" -s "$serial" shell "$1"
}

echo "Машина $serial: читаю ассистента машины, около минуты..."
{
    echo "== bZ3X assistant report, read-only, device $serial =="
    echo "== voice packages =="
    D 'pm list packages -f 2>&1 | grep -i -E "voice|speech|asr|vui|assist|iflytek|aispeech|txz|cerence|nuance|bear|xiaoxiong|xiaobai|baidu|tencent|semantic|nlu"'
    echo "== assistant settings =="
    D 'settings get secure voice_interaction_service; settings get secure assistant; settings get secure voice_recognition_service; cmd role get-role-holders android.app.role.ASSISTANT'
    echo "== packages in detail =="
    D 'for p in $(pm list packages 2>/dev/null | cut -d: -f2 | grep -i -E "voice|speech|asr|vui|assist|iflytek|aispeech|txz|cerence|nuance|bear|xiaoxiong|xiaobai|semantic|nlu"); do echo "##### $p"; dumpsys package $p 2>&1 | head -n 600; done'
    echo "== running voice services =="
    D 'dumpsys activity services 2>&1 | grep -i -E "ServiceRecord.*(voice|speech|asr|vui|assist|iflytek|aispeech|txz|bear)"'
} > "$out" 2>&1
echo
echo "ГОТОВО. Файл assistant-report.txt лежит в этой папке: отправьте его тому, кто настраивал Тоя."
echo "В нём только названия программ машины, личных данных нет."
finish 0
