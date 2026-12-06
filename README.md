# bZ3X-RU Studio

Программа оператора для GAC-Toyota bZ3X (EG10/AY502, 2025, SA8155P, AAOS + QNX):
русификация экрана 14,6" и приборки 8,8", установка приложений и голосовой
ассистент. Работа идёт по ТЗ ред. 23.0 в пять этапов, сейчас готов этап 1
и модуль 1 (магнитола). План остальных модулей в [PLAN.md](PLAN.md).

## Что есть в этапе 1

| Часть | Где лежит | Что делает |
|---|---|---|
| Реестр автомобилей | `src/bz3x_studio/registry/` | SQLite: машины, прошивки, визиты, бэкапы. VIN и заводской архив защищены триггерами от изменения и удаления |
| Паспорт машины | `contracts/vehicle_profile.py` | Факты Фазы 0 со ссылкой на пробу adb или подтверждение оператора, список запретов на запись |
| Журнал отката | `contracts/rollback_manifest.py` | Шаги с парными компенсациями, WAL с цепочкой SHA-256, повторный откат после обрыва |
| Голосовые намерения | `contracts/voice_intent.py` | До 5 намерений за фразу, обязательный флаг стоянки, ответ не длиннее двух фраз |
| Оффлайн-репозиторий | `offline_repo/manifest.json` | SHA-256 и размер каждого файла; лишний или изменённый файл блокирует работу |
| Исполнитель записи | `src/bz3x_studio/orchestrator/` | Шаги манифеста с журналом до и после действия, сверка с машиной, откат при сбое, пауза при потере связи и продолжение с того же шага |
| Модуль 1: магнитола | `src/bz3x_studio/localization/center.py` | Уровень 1Б: языки профиля водителя `ru-RU,en-US`, скрытие подтверждённых медиаприложений |
| Цифровой двойник | `src/bz3x_studio/twin/` | AAOS 14 в эмуляторе: экран и приборка, водитель не id 10, без root, SELinux enforcing, 10 искусственных сбоев |

JSON Schema контрактов для Android-части лежат в `schemas/`. Тест в CI падает,
если схема разошлась с моделью.

## Установка на ноутбук

Нужны [uv](https://docs.astral.sh/uv/) 0.12.21 и интернет на время установки
(uv сам скачает Python 3.12 и зависимости по `uv.lock`).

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
bz3x-studio loc plan --profile <паспорт.json>      план модуля 1, только чтение
bz3x-studio loc apply --profile <паспорт.json>     запись с журналом отката
bz3x-studio loc status | resume --run <id> | rollback --run <id>
```

Перед командами в новом окне терминала задайте окружение, как напишет
`dev-env`, или запускайте через `uv run --no-sync bz3x-studio ...`.

Цифровой двойник описан в [docs/TWIN.md](docs/TWIN.md), устройство проекта и
план этапов 2–5 в [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), отступления от ТЗ
с причинами в [docs/SPEC_DECISIONS.md](docs/SPEC_DECISIONS.md).

## Перенос на другой ноутбук

На компьютере, где всё собрано:

```powershell
powershell -ExecutionPolicy ByPass -File scripts\make-transfer.ps1 -Destination D:\bz3x-perenos
```

Скрипт кладёт в папку переноса копию проекта без окружения и кэшей, выгрузку
реестра и памятку `ПРОЧТИ.txt`. Архивы Android SDK для Windows, macOS (Intel и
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
