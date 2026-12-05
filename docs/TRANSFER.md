bZ3X-RU Studio: установка на ноутбук из папки переноса
=======================================================

В папке:
  bz3x-ru-studio\              программа (исходники, тесты, документация)
  offline_repo\android\        архивы Android SDK: эмулятор, platform-tools,
                               образы AAOS 14 для Windows, macOS и Linux
  registry-ГГГГММДД-ЧЧММ.sqlite3   реестр автомобилей (данные клиентов)
  ПРОЧТИ.txt                   эта памятка

Реестр содержит VIN и ФИО владельцев. Не выкладывайте его в интернет и не
отправляйте в чаты.


1. Куда положить
----------------
Скопируйте папку целиком в путь латиницей без пробелов:
  Windows:       C:\bz3x-perenos
  macOS, Linux:  ~/bz3x-perenos
Свободно должно остаться не меньше 30 ГБ.


2. Установить uv (один раз, нужен интернет)
-------------------------------------------
Windows, PowerShell:
  powershell -ExecutionPolicy ByPass -c "irm https://astral.sh/uv/0.12.21/install.ps1 | iex"
macOS, Linux:
  curl -LsSf https://astral.sh/uv/0.12.21/install.sh | sh
После установки откройте новое окно терминала.


3. Окружение программы (нужен интернет, около 100 МБ)
-----------------------------------------------------
Windows:
  powershell -ExecutionPolicy ByPass -File C:\bz3x-perenos\bz3x-ru-studio\scripts\dev-env.ps1
macOS, Linux:
  sh ~/bz3x-perenos/bz3x-ru-studio/scripts/dev-env.sh

Дальше все команды запускаются из папки bz3x-ru-studio:
  Windows:       scripts\bz3x.cmd <команда>
  macOS, Linux:  sh scripts/bz3x.sh <команда>
Ниже для краткости написано bz3x <команда>.


4. Проверить, что всё перенеслось целым
---------------------------------------
  bz3x offline verify --repo C:\bz3x-perenos\offline_repo
Должно быть «Всё совпадает с манифестом». Иначе файл повреждён при
копировании: скопируйте его заново.

Тесты программы (около 5 секунд):
  uv run --no-sync pytest
На Windows перед этим выполните в том же окне:
  $env:UV_PROJECT_ENVIRONMENT = "$env:LOCALAPPDATA\bz3x-ru-studio\venv"
На macOS и Linux:
  export UV_PROJECT_ENVIRONMENT=~/.bz3x-ru-studio/venv


5. Принять реестр автомобилей
-----------------------------
  bz3x registry import C:\bz3x-perenos\registry-ГГГГММДД-ЧЧММ.sqlite3
  bz3x registry list
Импорт работает, только пока на этом ноутбуке нет своего реестра.


6. Цифровой двойник
-------------------
Нужно: 16 ГБ памяти (минимум 12), включённая в BIOS виртуализация.
Windows: включите компонент «Платформа низкоуровневой оболочки Windows»
и перезагрузитесь. macOS: ничего не нужно. Linux: доступ к /dev/kvm.

  bz3x twin sdk-install --profile parity-user --archives C:\bz3x-perenos\offline_repo\android
  bz3x twin sdk-install --profile parity-vhal --archives C:\bz3x-perenos\offline_repo\android
  bz3x twin doctor
  bz3x twin up
  bz3x twin provision
  bz3x twin parity --json parity-user.json
  bz3x twin down

doctor должен показать OK во всех строках. Первая загрузка эмулятора идёт
до 15 минут. Подробности, профили и сбои: bz3x-ru-studio\docs\TWIN.md
