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
$checklist = Join-Path $project "CHECKLIST_OPERATOR.md"
if (Test-Path -LiteralPath $checklist) {
    Copy-Item $checklist (Join-Path $Destination "ПАМЯТКА-ОПЕРАТОРА.txt") -Force
}
Get-ChildItem -LiteralPath (Join-Path $project "scripts\launchers") -File |
    Copy-Item -Destination $Destination -Force
Write-Host ""
Write-Host "Готово: $Destination. Скопируйте папку целиком."
Write-Host "На ноутбуке: 1-ПОДГОТОВКА.cmd; у машины 2-МАШИНА.cmd (только чтение), затем 3-ЗАПИСЬ.cmd."
