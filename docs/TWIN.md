# Цифровой двойник AAOS в режиме Production-Parity

Двойник нужен, чтобы каждая операция программы сначала прошла на эмуляторе с
теми же ограничениями, что у серийной машины: adb без root, сборка user,
SELinux enforcing, водитель в отдельном профиле с id не 10, без сервисов Google
у водителя, два экрана.

## Требования к ноутбуку

| Что | Минимум | Как проверить |
|---|---|---|
| Память | 12 ГиБ (6 ГиБ эмулятору и 6 ГиБ системе), лучше 16 | `bz3x-studio twin doctor` |
| Свободно на диске | 30 ГиБ | `twin doctor` |
| Виртуализация | VT-x или AMD-V включены в BIOS; Apple Silicon подходит | `twin doctor` (внутри `emulator -accel-check`) |
| Windows | компонент «Платформа низкоуровневой оболочки Windows» (WHPX) или драйвер AEHD | Панель управления → Программы → Включение компонентов Windows |
| Linux | доступ пользователя к `/dev/kvm` | `ls -l /dev/kvm` |

Компьютер, на котором собран этап 1, двойник не тянет: 8 ГБ памяти и выключенная
в BIOS виртуализация. Двойник запускается на ноутбуке друга или в GitHub Actions
(`.github/workflows/twin-parity.yml`).

## Два профиля

| Профиль | Образ | Сборка | Для чего |
|---|---|---|---|
| `parity-user` | `system-images;android-34-ext9;android-automotive-playstore` r5 | user | всё, что зависит от прав: установка, оверлеи, настройки, откат |
| `parity-vhal` | `system-images;android-34-ext9;android-automotive` r6 | userdebug | сценарии с движением: скорость и селектор подаются через `cmd car_service inject-vhal-event` |
| `parity-a11` | `system-images;android-30;android-automotive-playstore` r2 | user | та же версия Android, что в машине (11, API 30): полный визит кнопками 2 и 3 с приложением Тои и откатом (`twin-visit.yml`) |

Команда `inject-vhal-event` в AOSP закрыта на user-сборках (CarShellCommand,
«requires non-user build»), поэтому второй профиль собран на userdebug. Канал
программы в нём остаётся непривилегированным: проверка Parity требует uid 2000.
Исполнитель команд не выполняет `adb root`, `remount`, `disable-verity`,
`reboot-bootloader` и `sideload` ни для кого, а канал программы вдобавок не может
запустить `su`, `setenforce`, `setprop`, `mount`, `dd` и `reboot`.

Образы Play содержат сервисы Google. В машине их нет, поэтому `twin provision`
удаляет `com.google.android.gms`, `com.google.android.gsf` и
`com.android.vending` у профиля водителя (`pm uninstall -k --user <id>`).

Версии пакетов закреплены в `src/bz3x_studio/twin/sdk_catalog.json` по индексам
dl.google.com на 06.12.2026: эмулятор 37.3.10, platform-tools 37.0.3, для
каждого архива SHA-1 и размер. Установщик ставит ровно эти архивы, а не
последнюю версию из sdkmanager. Java и Android Studio не нужны: AVD пишется
напрямую, ключи `config.ini` и флаги эмулятора сверены с исходниками эмулятора
(`hardware-properties.ini`, `cmdline-options.h`).

## Запуск

Пути ниже для папки переноса `D:\bz3x-perenos`. Двойник ставится в папку
данных программы, другую папку можно задать переменной `BZ3X_TWIN_HOME`
(латиница, без пробелов).

```powershell
bz3x-studio twin sdk-install --profile parity-user --archives D:\bz3x-perenos\offline_repo\android
bz3x-studio twin sdk-install --profile parity-vhal --archives D:\bz3x-perenos\offline_repo\android
bz3x-studio twin doctor --profile parity-user
bz3x-studio twin up --profile parity-user
bz3x-studio twin provision --profile parity-user
bz3x-studio twin parity --profile parity-user --json parity-user.json
```

Без `--archives` архивы скачиваются с dl.google.com с докачкой после обрыва.
Архив с неверной суммой SHA-1 не ставится и откладывается с суффиксом `.bad`.

`twin up` пишет AVD, запускает эмулятор с холодным стартом, своим сервером adb
на порту 5038 (adb других программ работает на 5037 и не мешает) и ждёт
`sys.boot_completed=1` до 15 минут. Журнал эмулятора лежит в папке `logs`.

`twin provision` создаёт запасного пользователя, затем водителя `TwinDriver`.
Водитель получает id 12, а не 10, как на машине после повторной настройки
профилей. Повторный запуск ничего не меняет.

Остановка: `bz3x-studio twin down --profile parity-user`.

## Что проверяет `twin parity`

| Проверка | Ожидание |
|---|---|
| `build_type` | `user` (`userdebug` для parity-vhal) |
| `debuggable` | `ro.debuggable=0` (только user) |
| `no_su_binary` | `su` нет в PATH (только user) |
| `selinux_enforcing` | `getenforce` = Enforcing |
| `shell_uid` | `id -u` = 2000 |
| `headless_system_user` | `ro.fw.mu.headless_system_user=true` |
| `driver_is_dynamic` | активный пользователь не 0 и не 10 |
| `driver_name` | активный пользователь `TwinDriver` |
| `gms_absent_for_driver` | пакетов Google нет у водителя |
| `center_display` | размер и плотность экрана 14,6" из профиля |
| `cluster_display` | среди экранов Android есть приборка 8,8" размера из профиля |

Код выхода 0 только если все проверки прошли; `--json` сохраняет отчёт.

Что показал первый запуск в облаке (06.12.2026, `dumpsys display` двойника):
образ AAOS сам добавляет физическую приборку 528×792, а приборку 1280×480 из
`hw.display1` эмулятор делает виртуальным экраном через приложение multidisplay.
Поэтому проверка сверяет размер приборки, а не число экранов: два экрана есть
всегда. В машине приборка bZ3X может работать на QNX и в Android не видна
совсем; это покажет кнопка 2 (Фаза 0).

Сервер adb запускается раньше эмулятора. Первый запуск сервера создаёт ключ
`~/.android/adbkey`, а эмулятор вшивает `adbkey.pub` в user-образ при старте.
Если ключа ещё нет, user-сборка до перезапуска отвечает `unauthorized`: так
завис один из прогонов в облаке.

## Полный визит на Android 11

`twin-visit.yml` (запуск вручную) собирает приложение Тои с библиотекой под x86_64 (код тот же,
что у APK для машины), поднимает `parity-a11` и проходит визит как оператор: кнопка 2, кнопка 3
с перезагрузкой и проверкой, проверка языка, установки, службы кнопок, доставки ключа облака
(ключ случайный, пробный) и того, что Той не падает 90 секунд; повторная кнопка 3 (ничего не
пишет), кнопка 2 (забирает журнал Тои), откат всех прогонов и сверка, что языки, спецвозможности
и список приложений вернулись как были. Отчёты, снимок экрана и logcat лежат в артефакте
`twin-visit`. APK с двумя ABI (почти 400 МБ) переходит от сборки к визиту через кэш Actions,
а не артефактом: место под артефакты на бесплатном тарифе 500 МБ.

## Экраны, датчики, микрофон

Пока нет паспорта машины, экраны синтетические: центр 1920×1080 при 160 dpi,
приборка 1280×480 при 160 dpi. После Фазы 0 на машине:

```powershell
bz3x-studio twin render --profile parity-user --vehicle-profile passport.json
```

Геометрия центра и приборки (если приборка в домене Android) берётся из
паспорта. Если приборка в домене QNX, у двойника остаётся один экран.

В AVD включены GPS, датчики освещённости и температуры, вход микрофона.
Эмулятор запускается с `-allow-host-audio`, иначе микрофон ноутбука не попадает
в гостевую систему и голосовой ассистент этапа 4 не проверить. Координаты
задаются при подготовке: `emu geo fix 37.6208 55.7539`.

## Искусственные сбои

```powershell
bz3x-studio twin fault <имя> on|off [--profile ...] [--value ...]
```

| Сбой | Как вносится | Что должна сделать программа |
|---|---|---|
| `thermal-severe` | `cmd thermalservice override-status 3` | ассистент снижает анимацию до 30 FPS |
| `thermal-critical` | `override-status 4` | отложить тяжёлые операции |
| `network-dead` | прокси на `10.0.2.2:18080`, где слушает `twin blackhole` | сработает сетевой предохранитель, ассистент уйдёт в оффлайн |
| `wifi-off` | `svc wifi disable` | оффлайн без зависаний |
| `crash-systemui` | `am crash com.android.systemui` | Watchdog дождётся восстановления |
| `crash-carservice` | `am crash com.android.car` | то же для CarService |
| `vehicle-moving` | VHAL: селектор D, скорость 4,1667 м/с (15 км/ч); только parity-vhal | опасные команды блокируются |
| `disk-pressure` | файл-заполнитель, свободно остаётся 4096 МиБ (`--value`) | установка блокируется (нужно 5 ГиБ) |
| `low-voltage` | файл имитатора 12 В, по умолчанию 12,5 В (`--value`) | запись ставится на паузу |
| `adb-link-drop` | сервер adb двойника останавливается | докачка или откат по WAL |

Для `network-dead` в отдельном окне запустите `bz3x-studio twin blackhole`:
он принимает соединения и никогда не отвечает, как раздача с iPhone в туннеле.

## GitHub Actions

`ci.yml` гоняет линтер, типы, тесты и сверку схем на Windows, macOS и Linux
с Python 3.11 и 3.12. `twin-parity.yml` запускается вручную: включает KVM на
Linux-машине GitHub, ставит закреплённый SDK, поднимает оба профиля без окна
с программной отрисовкой на двух машинах параллельно, готовит водителя,
проверяет Parity, прогоняет кнопку 2 без машины (должна сказать «не видна») и
на двойнике, снимает PNG каждого физического экрана и сохраняет отчёты,
снимки и logcat в артефакты. Обычная Linux-машина GitHub для приватного репозитория может иметь
7–8 ГБ памяти, поэтому там AVD получает 4096 МБ (`--ram-mb 4096`).
