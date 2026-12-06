# Готовит папку для переноса на другой ноутбук: копия проекта без окружения,
# выгрузка реестра, сверка оффлайн-архивов с манифестом, памятка ПРОЧТИ.txt
# и две кнопки в корне: 1-ПОДГОТОВКА и 2-МАШИНА (.cmd для Windows, .command для macOS и Linux).
param([string]$Destination = "D:\bz3x-perenos")
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$candidates = @()
if ($env:BZ3X_STUDIO_HOME) { $candidates += Join-Path $env:BZ3X_STUDIO_HOME "venv\Scripts\bz3x-studio.exe" }
$candidates += Join-Path $env:LOCALAPPDATA "bz3x-ru-studio\venv\Scripts\bz3x-studio.exe"
$candidates += Join-Path "$($env:SystemDrive)\" "bz3x-studio\venv\Scripts\bz3x-studio.exe"
$cli = $candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $cli) { throw "Окружение не найдено. Сначала выполните scripts\dev-env.ps1" }

New-Item -ItemType Directory -Force -Path $Destination | Out-Null
$project = Join-Path $Destination "bz3x-ru-studio"
Write-Host "Копия проекта: $project"
robocopy $root $project /E /XD .venv venv __pycache__ .mypy_cache .ruff_cache .pytest_cache build dist /XF *.sqlite3 *.sqlite3-wal *.sqlite3-shm *.pyc /NFL /NDL /NJH /NJS /NP | Out-Null
if ($LASTEXITCODE -ge 8) { throw "robocopy завершился с кодом $LASTEXITCODE" }

$stamp = Get-Date -Format "yyyyMMdd-HHmm"
$registry = Join-Path $Destination "registry-$stamp.sqlite3"
& $cli registry export $registry
if ($LASTEXITCODE -ne 0) { throw "Реестр не выгружен" }

$offline = Join-Path $Destination "offline_repo"
if (Test-Path $offline) {
    & $cli offline verify --repo $offline --manifest (Join-Path $root "offline_repo\manifest.json")
    if ($LASTEXITCODE -ne 0) { throw "Архивы в $offline не совпадают с манифестом" }
} else {
    Write-Host "Папки $offline нет: архивы SDK скачаются на втором ноутбуке командой twin sdk-install."
}

Copy-Item (Join-Path $root "docs\TRANSFER.md") (Join-Path $Destination "ПРОЧТИ.txt") -Force
Get-ChildItem -LiteralPath (Join-Path $root "scripts\launchers") -File |
    Copy-Item -Destination $Destination -Force
Write-Host ""
Write-Host "Готово: $Destination. Скопируйте папку целиком."
Write-Host "На ноутбуке: двойной щелчок по 1-ПОДГОТОВКА.cmd, у машины 2-МАШИНА.cmd."
