# bZ3X-RU Studio

Программа оператора для GAC-Toyota bZ3X (EG10/AY502, 2025, SA8155P, AAOS + QNX):
русификация экрана 14,6" и приборки 8,8", установка приложений и голосовой
ассистент. Работа идёт по ТЗ ред. 23.0, этапы 0–6 из [PLAN.md](PLAN.md)
сделаны: запуск в одну кнопку (Фаза 0, заводской архив, модули 1–4, проверка
после перезагрузки, отчёт) и стресс-тесты на поддельных машинах Android 11 и
AAOS 14. На настоящей машине программа ещё не запускалась. Приложение
ассистента «Той» собирается в GitHub Actions из `android/`, обучение кнопкам
машины описано в [docs/CARUI.md](docs/CARUI.md). APK приложений для модуля 4
пока нет, список в [MISSING_ASSETS.md](MISSING_ASSETS.md).

Оператору: [docs/TRANSFER.md](docs/TRANSFER.md) (в папке переноса это
`ПРОЧТИ.txt`) и [CHECKLIST_OPERATOR.md](CHECKLIST_OPERATOR.md)
(`ПАМЯТКА-ОПЕРАТОРА.txt`).

## Части программы

| Часть | Где лежит | Что делает |
|---|---|---|
| Реестр автомобилей | `src/bz3x_studio/registry/` | SQLite: машины, прошивки, визиты, бэкапы. VIN и заводской архив защищены триггерами от изменения и удаления |
| Паспорт машины | `contracts/vehicle_profile.py` | Факты Фазы 0 со ссылкой на пробу adb или подтверждение оператора, список запретов на запись |
| Журнал отката | `contracts/rollback_manifest.py` | Шаги с парными компенсациями, WAL с цепочкой SHA-256, повторный откат после обрыва |
| Голосовые намерения | `contracts/voice_intent.py` | До 5 намерений за фразу, обязательный флаг стоянки, ответ не длиннее двух фраз |
| Оффлайн-репозиторий | `offline_repo/manifest.json` | SHA-256 и размер каждого файла; лишний или изменённый файл блокирует работу |
| Исполнитель записи | `src/bz3x_studio/orchestrator/` | Шаги манифеста с журналом до и после действия, сверка с машиной, откат при сбое, пауза при потере связи и продолжение с того же шага |
| Модуль 1: магнитола | `src/bz3x_studio/localization/center.py` | Уровень 1Б: языки профиля водителя `ru-RU,en-US`, скрытие подтверждённых медиаприложений |
| Фаза 0 и паспорт | `car/`, `introspector/` | Чтение машины без записи, проба возможностей shell, паспорт с источником каждого факта |
| Заводской архив | `backup/factory.py` | Настройки, пакеты, роли и белый список до первой записи; докачка после обрыва |
| Каталог приложений | `apps/` | Разбор APK (ZIP и двоичный манифест) без сторонних библиотек, `catalog.json` с SHA-256 |
| Модули 2–4 | `modules/` | Приборка (сценарии A и B), голос, установка приложений сессией `pm install-*` |
| Кнопка 3 | `cli_visit.py`, `orchestrator/visit.py`, `orchestrator/report.py` | Визит целиком: модули по очереди, пауза и продолжение, перезагрузка и проверка, отчёт с ИТОГ |
| Сессия записи | `orchestrator/session.py`, `orchestrator/watchdog.py` | Удержание экрана, уборка временной папки и сессий установки, сторож процессов и питания |
| Приёмка | `orchestrator/invariants.py` | Пять проверок после перезагрузки (язык, водитель, наложения, автономность, лаунчер и слот) с автооткатом |
| Слой автономности | `modules/autonomy.py`, `localization/audit.py` | Сервер времени, часовой пояс, фон приложений; аудит русификации и ветки прошивки S273 |
| Диагностика ELS27 | `src/bz3x_studio/obd/`, `cli_obd.py` | ELM327/STN через pyserial, ISO-TP, UDS с ожиданием `7F xx 78`, коды ошибок по-русски, напряжение бортсети, импорт журналов |
| Автопилот | `cli_autopilot.py` | Визит одной кнопкой: ELS27 → служебный режим USB → тест кабеля → сверка VIN → кнопка 3 → коды после визита |
| Кнопка ОТКАТ | `cli_visit._undo` | `autopilot --undo` и `run --undo`: все прогоны машины откатываются по журналам, новые первыми, затем перезагрузка |
| Цифровой двойник | `src/bz3x_studio/twin/` | AAOS 14 в эмуляторе: экран и приборка, водитель не id 10, без root, SELinux enforcing, 10 искусственных сбоев |

JSON Schema контрактов для Android-части лежат в `schemas/`. Тест в CI падает,
если схема разошлась с моделью.

## Окружение разработчика

Кнопкам оператора окружение не нужно: они берут Python из `runtime/` папки
переноса. Для разработки нужны [uv](https://docs.astral.sh/uv/) 0.12.21 и
интернет на время установки (uv сам скачает Python 3.12 и зависимости по
`uv.lock`).

Windows (PowerShell):

```powershell
powershell -ExecutionPolicy ByPass -File scripts\dev-env.ps1
```

macOS или Linux:

```sh
sh scripts/dev-env.sh
```

Скрипт кладёт окружение Python в короткую латинскую папку
(`%LOCALAPPDATA%\bz3x-ru-studio\venv` или `~/.bz3x-ru-studio/venv`). Внутри
папки проекта окружение на Windows не ставится: длинный путь упирается в лимит
260 символов, и библиотеки не загружаются.

Если в имени пользователя Windows есть кириллица или пробел, данные уйдут в
`C:\bz3x-studio`. Свою папку можно задать переменной `BZ3X_STUDIO_HOME`.

## Команды

```text
bz3x-studio paths                          папки данных, реестра и двойника
bz3x-studio vin <VIN>                      проверка VIN и контрольной цифры
bz3x-studio registry add-vehicle --vin ... --model ... [--year --color --owner]
bz3x-studio registry list | history <ключ> | export <файл> | import <файл>
bz3x-studio offline verify [--repo <папка>]
bz3x-studio offline add <путь> --kind ... --version ... --source ... --required-by ...
bz3x-studio schemas export | check
bz3x-studio twin sdk-install | doctor | render | up | provision | parity | fault | down
bz3x-studio setup --bundle <папка>                 кнопка 1
bz3x-studio car check [--ask-address]              кнопка 2, только чтение
bz3x-studio run [--dry-run] [--only center,cluster,voice,apps] [--no-reboot]
          [--obd-port auto|COMx] [--voltage-offset В] [--timezone Europe/Moscow]
                                                   кнопка 3
bz3x-studio autopilot [--dry-run] [--adb-address IP:5039] [--clear-dtc]
          [--hard-reset] [--wait 120] [--obd-port] [--voltage-offset]
                                                   АВТОПИЛОТ-ELS27: визит через ELS27
bz3x-studio autopilot --undo [--dry-run]           ОТКАТ: вернуть всё записанное программой
bz3x-studio run --undo                             то же без ELS27, по одному кабелю USB
bz3x-studio obd check [--port COMx] [--voltage-offset В]
                                                   ELS27: кабель, напряжение, VIN, коды
bz3x-studio obd service --procedure prepare_usb_service|ecu_hard_reset [--apply --yes]
                                                   процедура UDS, без --apply сухой прогон
bz3x-studio obd import-log <журнал COM>            профиль диагностики из журнала
bz3x-studio firmware check | usb [--archive <zip>] кнопка 0: флешка прошивки
bz3x-studio apps add <apk или папка> [--assistant] [--background] | list
bz3x-studio runtime seal | verify                  печать кода и проверка папки
bz3x-studio drivers install | status | fetch       драйверы ELS27 и ГУ в Windows (ДРАЙВЕРЫ)
bz3x-studio selfcheck                              ноутбук и папка перед выездом (САМОПРОВЕРКА)
bz3x-studio loc plan --profile <паспорт.json>      план модуля 1, только чтение
bz3x-studio loc apply --profile <паспорт.json>     запись модуля 1 отдельно
bz3x-studio loc status | resume --run <id> | rollback --run <id>
                                                   прогоны любого модуля
```

Перед командами в новом окне терминала задайте окружение, как напишет
`dev-env`, или запускайте через `uv run --no-sync bz3x-studio ...`.

Цифровой двойник описан в [docs/TWIN.md](docs/TWIN.md), устройство проекта в
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), решения по ТЗ с причинами в
[PLAN.md](PLAN.md) и [docs/SPEC_DECISIONS.md](docs/SPEC_DECISIONS.md).

## Перенос на другой ноутбук

На компьютере, где всё собрано:

```powershell
powershell -ExecutionPolicy ByPass -File scripts\make-transfer.ps1 -Destination D:\bz3x-perenos
```

Скрипт кладёт в папку переноса копию проекта без окружения и кэшей, выгрузку
реестра, кнопки и памятки `ПРОЧТИ.txt` и `ПАМЯТКА-ОПЕРАТОРА.txt`. Архивы
Android SDK для Windows, macOS (Intel и
Apple Silicon) и Linux лежат там же в `offline_repo/android`. Папку целиком
копируют на внешний диск, на втором ноутбуке выполняют шаги из `ПРОЧТИ.txt`.

Реестр с данными клиентов в git не попадает: файлы `*.sqlite3` исключены в
`.gitignore`, тесты используют синтетические VIN.

## Проверка

```sh
uv run --no-sync ruff format --check src tests
uv run --no-sync ruff check src tests
uv run --no-sync mypy
uv run --no-sync pytest
```
