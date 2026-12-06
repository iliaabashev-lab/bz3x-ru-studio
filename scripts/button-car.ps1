# Кнопка 2: проверка машины (Фаза 0, только чтение). Запускается ярлыком 2-МАШИНА.cmd.
param([string]$Address = "", [switch]$NoPrompt, [int]$Wait = 180)
$ErrorActionPreference = "Stop"
$candidates = @()
if ($env:BZ3X_STUDIO_HOME) { $candidates += Join-Path $env:BZ3X_STUDIO_HOME "venv\Scripts\bz3x-studio.exe" }
$candidates += Join-Path $env:LOCALAPPDATA "bz3x-ru-studio\venv\Scripts\bz3x-studio.exe"
$candidates += Join-Path "$($env:SystemDrive)\" "bz3x-studio\venv\Scripts\bz3x-studio.exe"
$exe = $candidates | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
if (-not $exe) {
    Write-Host "Программа ещё не подготовлена: сначала нажмите кнопку 1." -ForegroundColor Red
    exit 1
}
Write-Host "bZ3X-RU Studio: проверка машины. В машине ничего не меняется, программа только читает."
Write-Host ""
if (-not $NoPrompt -and -not $Address) {
    Write-Host "Машина подключена кабелем USB: просто нажмите Enter."
    $answer = Read-Host "Машина подключена по Wi-Fi: введите её IP-адрес и нажмите Enter"
    if ($answer) { $Address = $answer.Trim() }
}
$cliArgs = @("car", "check", "--open", "--wait", "$Wait")
if ($Address) { $cliArgs += @("--address", $Address) }
$env:PYTHONUNBUFFERED = "1"
& $exe @cliArgs
exit $LASTEXITCODE
