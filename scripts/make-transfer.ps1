# Готовит папку для переноса на ноутбук оператора: код, окружение Python
# (runtime\windows-x86_64: Python 3.12 и библиотеки по requirements.lock),
# манифесты SHA-256 окружения и кода, выгрузку реестра, сверку оффлайн-архивов,
# памятки и кнопки. На ноутбуке оператора интернет потом не нужен.
param([string]$Destination = "D:\bz3x-perenos")
$ErrorActionPreference = "Stop"
$root = (Resolve-Path (Split-Path -Parent $PSScriptRoot)).Path
New-Item -ItemType Directory -Force -Path $Destination | Out-Null
$Destination = (Resolve-Path $Destination).Path
$project = Join-Path $Destination "bz3x-ru-studio"
if ($project -ne $root) {
    Write-Host "Копия проекта: $project"
    robocopy $root $project /MIR /XD .git .venv venv __pycache__ .mypy_cache .ruff_cache .pytest_cache build dist /XF *.sqlite3 *.sqlite3-wal *.sqlite3-shm *.pyc /NFL /NDL /NJH /NJS /NP | Out-Null
    if ($LASTEXITCODE -ge 8) { throw "robocopy завершился с кодом $LASTEXITCODE" }
} else {
    Write-Host "Проект уже лежит в папке переноса: $project"
}

if (-not (Get-Command uv -ErrorAction SilentlyContinue)) { throw "Нужен uv: им собирается окружение для переноса." }
$basePy = (& uv python find 3.12 2>$null)
if ($LASTEXITCODE -ne 0 -or -not $basePy) { throw "Python 3.12 не найден: uv python install 3.12" }
$baseDir = Split-Path -Parent $basePy
$runtime = Join-Path $Destination "runtime\windows-x86_64"
$pyDir = Join-Path $runtime "python"
$site = Join-Path $runtime "site"
Write-Host "Python 3.12: $baseDir -> $pyDir"
robocopy $baseDir $pyDir /MIR /XD __pycache__ /XF *.pyc /NFL /NDL /NJH /NJS /NP | Out-Null
if ($LASTEXITCODE -ge 8) { throw "robocopy Python завершился с кодом $LASTEXITCODE" }
Get-ChildItem -LiteralPath (Join-Path $pyDir "Lib\site-packages") -Directory -Filter "pip*" -ErrorAction SilentlyContinue | Remove-Item -Recurse -Force
$py = Join-Path $pyDir "python.exe"

Write-Host "Библиотеки по requirements.lock -> $site"
if (Test-Path -LiteralPath $site) { Remove-Item -LiteralPath $site -Recurse -Force }
$lock = Join-Path $project "requirements.lock"
& uv pip install --python $py --target $site --no-deps --require-hashes --offline -r $lock
if ($LASTEXITCODE -ne 0) {
    Write-Host "В кэше uv библиотек нет, качаю по requirements.lock (хэши сверяются) ..."
    & uv pip install --python $py --target $site --no-deps --require-hashes -r $lock
    if ($LASTEXITCODE -ne 0) { throw "Библиотеки не установлены (код $LASTEXITCODE)" }
}
Get-ChildItem -LiteralPath $site -Recurse -Directory -Filter "__pycache__" | Remove-Item -Recurse -Force

Write-Host "Манифесты SHA-256 окружения и кода ..."
$seal = "import sys; sys.path.insert(0, sys.argv[1]); from bz3x_studio.bundle import find_bundle, seal_code, seal_runtime; b = find_bundle(); print('окружение:', seal_runtime(b), 'файлов; код:', seal_code(b), 'файлов')"
& $py -I -X utf8 -B -c $seal (Join-Path $project "src")
if ($LASTEXITCODE -ne 0) { throw "Манифесты не записаны" }
$boot = Join-Path $project "scripts\bz3x_boot.py"

$stamp = Get-Date -Format "yyyyMMdd-HHmm"
$registry = Join-Path $Destination "registry-$stamp.sqlite3"
& $py -I -X utf8 -B $boot registry export $registry
if ($LASTEXITCODE -ne 0) { throw "Реестр не выгружен" }

# Драйверы ELS27 (FTDI, CH340) из каталога Центра обновления Microsoft, SHA-256 закреплены в коде.
& $py -I -X utf8 -B $boot drivers fetch --dest $Destination
if ($LASTEXITCODE -ne 0) { throw "Драйверы ELS27 не скачаны" }

$offline = Join-Path $Destination "offline_repo"
if (Test-Path $offline) {
    & $py -I -X utf8 -B $boot offline verify --repo $offline --manifest (Join-Path $project "offline_repo\manifest.json")
    if ($LASTEXITCODE -ne 0) { throw "Архивы в $offline не совпадают с манифестом" }
} else {
    Write-Host "Папки $offline нет: без неё кнопка 1 не поставит adb."
}

$config = Join-Path $Destination "config"
New-Item -ItemType Directory -Force -Path $config | Out-Null
$hide = Join-Path $config "hide-packages.txt"
if (-not (Test-Path -LiteralPath $hide)) {
    Copy-Item (Join-Path $project "docs\hide-packages.example.txt") $hide
}
Copy-Item (Join-Path $project "docs\TRANSFER.md") (Join-Path $Destination "ПРОЧТИ.txt") -Force
Copy-Item (Join-Path $project "docs\VISIT.txt") (Join-Path $Destination "ИНСТРУКЦИЯ-НА-ВИЗИТ.txt") -Force
$checklist = Join-Path $project "CHECKLIST_OPERATOR.md"
if (Test-Path -LiteralPath $checklist) {
    Copy-Item $checklist (Join-Path $Destination "ПАМЯТКА-ОПЕРАТОРА.txt") -Force
}
$launchers = Join-Path $project "scripts\launchers"
# Кнопки 0–4 и автопилот: каждая для Windows (.cmd) и для macOS/Linux (.command).
$buttons = "0-ФЛЕШКА", "1-ПОДГОТОВКА", "2-МАШИНА", "3-ЗАПИСЬ", "4-АССИСТЕНТ", "АВТОПИЛОТ-ELS27", "ОТКАТ", "ДРАЙВЕРЫ", "САМОПРОВЕРКА"
$missing = foreach ($name in $buttons) {
    foreach ($ext in ".cmd", ".command") {
        if (-not (Test-Path -LiteralPath (Join-Path $launchers "$name$ext"))) { "$name$ext" }
    }
}
if ($missing) { throw "В scripts\launchers нет кнопок: $($missing -join ', ')" }
foreach ($file in Get-ChildItem -LiteralPath $launchers -File) {
    # Сценарий sh с CRLF не запускается на macOS и Linux.
    if ($file.Extension -eq ".command" -and ([IO.File]::ReadAllText($file.FullName)).Contains("`r")) {
        throw "$($file.Name): концы строк CRLF, нужен LF"
    }
    Copy-Item -LiteralPath $file.FullName -Destination $Destination -Force
}
Write-Host ""
Write-Host "Готово: $Destination. Скопируйте папку целиком."
Write-Host "На ноутбуке: 1-ПОДГОТОВКА.cmd; у машины 2-МАШИНА.cmd (только чтение), затем 3-ЗАПИСЬ.cmd."
Write-Host "Дома на ноутбуке один раз ДРАЙВЕРЫ.cmd, перед каждым выездом САМОПРОВЕРКА.cmd (без кабелей и интернета). С кабелем ELS27 весь визит делает АВТОПИЛОТ-ELS27.cmd, вернуть машину как было: ОТКАТ.cmd; 0-ФЛЕШКА.cmd пишет флешку прошивки, 4-АССИСТЕНТ.cmd читает ассистента машины."
