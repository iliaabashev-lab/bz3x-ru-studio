#!/usr/bin/env bash
# Перевод остатка на настоящем Android 11 (эмулятор в GitHub Actions). Зовёт .github/workflows/toy-screen.yml.
# run.sh <APK Тоя> <APK примера> <папка для снимков>
set -u
TOY=ru.bz3x.assistant; DEMO=com.gxatek.cockpit.demo; OUT=$3; mkdir -p "$OUT"; OK=0
SVC=$TOY/$TOY.CarUi; KEYS=$DEMO/$DEMO.Keys
say() { echo "$*" | tee -a "$OUT/report.txt"; }
need() { if [ "$2" = "$3" ]; then say "[да]  $1"; else say "[нет] $1: '$2' вместо '$3'"; OK=1; fi; }
state() { adb shell am broadcast --user 0 -f 32 -n $TOY/.StatusReceiver | tr -d '\r' | grep -o "$1=[^;\"]*" | head -1 | cut -d= -f2; }
list() { adb shell settings get secure enabled_accessibility_services | tr -d '\r'; }
scene() { adb shell am start -n $DEMO/.Demo --es scene "$1" > /dev/null; sleep "${2:-5}"; }
shot() { adb exec-out screencap -p > "$OUT/$1.png"; }
tr_() { adb shell am broadcast --user 0 -f 32 -n $TOY/.ConfigReceiver --ez screen_translate "$1" > /dev/null; sleep 2; }
boot() { adb wait-for-device; until [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 3; done; sleep 15; adb shell input keyevent 82; }

adb install -r -g "$1" | tail -1; adb install -r "$2" | tail -1
adb shell wm size 1920x1080; adb shell wm density 240
adb shell settings put secure immersive_mode_confirmations confirmed
adb shell settings put global window_animation_scale 0; adb shell settings put global transition_animation_scale 0
adb shell settings put system accelerometer_rotation 0; adb shell settings put system user_rotation 0
adb shell appops set $TOY SYSTEM_ALERT_WINDOW allow; adb shell appops set $TOY WRITE_SETTINGS allow
adb shell pm grant $TOY android.permission.WRITE_SECURE_SETTINGS
adb shell cmd deviceidle whitelist +$TOY > /dev/null
adb shell am start -W -n $TOY/.MainActivity > /dev/null; sleep 8
tr_ false
for s in day ru scroll color night panel dialog veil quick; do scene $s 3; shot "$s-zh"; done
scene night 3; adb shell input tap 190 278; sleep 2; shot tab-zh

adb shell settings put secure enabled_accessibility_services "$KEYS:$SVC"; adb shell settings put secure accessibility_enabled 1
adb shell setprop log.tag.ToyScreen DEBUG
tr_ true; sleep 3
need "служба CarUi подключена" "$(state carui)" 1
look() { scene "$1" "${3:-6}"; shot "$2"; say "$2: надписей $(state labels), без перевода $(state missed)"; }
look day day-ru; look color color-ru; look night night-ru
# Диалог и панель открываются поверх уже переведённого экрана. Сразу после появления и спустя время.
look dialog dialog-first 1; sleep 5; shot dialog-ru; adb shell input keyevent 4; sleep 4; shot after-dialog
look veil veil-first 1; sleep 5; shot veil-ru; adb shell input keyevent 4; sleep 4; shot after-veil
look panel panel-ru; look dialog ghost-first 1; sleep 5; shot ghost-ru; adb shell input keyevent 4; sleep 3
# Экран и диалог появились одновременно: прочитать экран система уже не даёт.
look day day-again; look quick quick-ru; adb shell input keyevent 4; sleep 4; shot after-quick
look night night-again; adb shell input tap 190 278; sleep 5; shot tab-ru
scene ru 5; shot ru-ru; need "русский экран: плашек нет" "$(state labels)" 0
scene scroll 5; shot scroll-ru; adb shell input swipe 900 900 900 300 300; sleep 0.4; shot scroll-move; sleep 3; shot scroll-after

# Служба пропала из списка: Той возвращает её сам, чужая остаётся.
adb shell settings put secure enabled_accessibility_services "$KEYS"; sleep 45
need "служба вернулась в список" "$(list)" "$KEYS:$SVC"
scene night 6; shot guard; need "и переводит" "$([ "$(state labels)" -gt 10 ] && echo 1)" 1

# Перезагрузка: настройки, служба и перевод на месте без единой команды.
adb logcat -d -v time | grep -E "/Toy|ScreenDemo|FATAL|ANR in" | grep -v " car: " | tail -900 > "$OUT/logcat-before.txt"
adb reboot; sleep 10; boot; sleep 25
need "после перезагрузки список служб тот же" "$(list)" "$KEYS:$SVC"
adb shell wm size 1920x1080; adb shell wm density 240
scene night 8; shot reboot; need "после перезагрузки перевод работает" "$([ "$(state labels)" -gt 10 ] && echo 1)" 1

adb logcat -d -v time | grep -E "/Toy|AndroidRuntime|ScreenDemo|FATAL" | tail -400 > "$OUT/logcat.txt"
need "падений нет" "$(grep -c "FATAL EXCEPTION" "$OUT/logcat.txt")" 0
adb shell dumpsys gfxinfo $TOY | head -30 > "$OUT/gfx.txt"; adb shell top -b -n 1 | grep -m1 bz3x >> "$OUT/gfx.txt"
python3 "$(dirname "$0")/check.py" "$OUT" | tee -a "$OUT/report.txt"; [ "${PIPESTATUS[0]}" = 0 ] || OK=1
exit $OK
