# Окружение bZ3X-RU Studio на Windows: Python 3.12 и зависимости строго по uv.lock.
# Окружение лежит в короткой латинской папке: внутри длинного пути проекта
# Windows упирается в лимит 260 символов, и библиотеки не загружаются.
param([switch]$Quiet)  # -Quiet: без подсказок в конце (так зовёт кнопка 1)
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
if (-not (Get-Command uv -ErrorAction SilentlyContinue)) {
    Write-Host "Не найден uv. Установите его командой:"
    Write-Host '  powershell -ExecutionPolicy ByPass -c "irm https://astral.sh/uv/0.12.21/install.ps1 | iex"'
    Write-Host "и откройте новое окно PowerShell."
    exit 1
}
$safe = '^[A-Za-z0-9._~\-\\/:]{1,100}$'
if ($env:BZ3X_STUDIO_HOME) {
    $data = $env:BZ3X_STUDIO_HOME
} else {
    $data = Join-Path $env:LOCALAPPDATA "bz3x-ru-studio"
    if ($data -notmatch $safe) { $data = Join-Path "$($env:SystemDrive)\" "bz3x-studio" }
}
if ($data -notmatch $safe) {
    Write-Host "Папка данных '$data' не подходит: нужна латиница без пробелов, до 100 символов."
    Write-Host "Задайте другую: `$env:BZ3X_STUDIO_HOME = 'C:\bz3x-studio'"
    exit 1
}
$env:UV_PROJECT_ENVIRONMENT = Join-Path $data "venv"
Push-Location $root
try {
    if ($Quiet) {
        # Кнопке 1 инструменты разработчика (pytest, mypy, ruff) не нужны. Кэш uv и
        # окружение бывают на разных дисках: копирование вместо жёстких ссылок.
        $env:UV_LINK_MODE = "copy"
        uv sync --locked --no-dev -q
    } else {
        uv sync --locked
    }
    if ($LASTEXITCODE -ne 0) { throw "uv sync завершился с кодом $LASTEXITCODE" }
    if (-not $Quiet) { & (Join-Path $env:UV_PROJECT_ENVIRONMENT "Scripts\bz3x-studio.exe") paths }
} finally {
    Pop-Location
}
if ($Quiet) { exit 0 }
Write-Host ""
Write-Host "Готово. Команды запускаются так: scripts\bz3x.cmd twin doctor"
Write-Host "Если папку проекта перенесли в другое место, запустите этот скрипт ещё раз."
