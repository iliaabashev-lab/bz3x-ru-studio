# Кнопка 1: подготовка ноутбука из папки переноса. Запускается ярлыком 1-ПОДГОТОВКА.cmd.
# Ставит uv (если его нет), окружение Python по uv.lock и вызывает bz3x-studio setup.
param([Parameter(Mandatory = $true)][string]$Bundle)
$ErrorActionPreference = "Stop"
$code = 1
try {
    $Bundle = (Resolve-Path -LiteralPath $Bundle).Path
    $log = Join-Path $Bundle "setup-log.txt"
    Write-Host "bZ3X-RU Studio: подготовка ноутбука. Журнал: $log"
    Write-Host ""
    $uvBin = Join-Path $env:USERPROFILE ".local\bin"
    if (-not (Get-Command uv -ErrorAction SilentlyContinue) -and (Test-Path -LiteralPath (Join-Path $uvBin "uv.exe"))) {
        $env:Path = "$uvBin;$env:Path"
    }
    if (-not (Get-Command uv -ErrorAction SilentlyContinue)) {
        Write-Host "Ставлю uv 0.12.21 (нужен интернет, около 20 МБ) ..."
        # Windows PowerShell 5.1 на старых сборках Windows 10 без этого не открывает HTTPS.
        [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
        try {
            Invoke-RestMethod "https://astral.sh/uv/0.12.21/install.ps1" | Invoke-Expression
        } catch {
            throw "uv не скачался: $($_.Exception.Message). Подключите интернет и нажмите кнопку 1 ещё раз."
        }
        $env:Path = "$uvBin;$env:Path"
        if (-not (Get-Command uv -ErrorAction SilentlyContinue)) {
            throw "uv не установился. Подключите интернет и нажмите кнопку 1 ещё раз."
        }
    }
    Write-Host "Окружение Python (в первый раз нужен интернет, около 100 МБ) ..."
    & (Join-Path $PSScriptRoot "dev-env.ps1") -Quiet
    if ($LASTEXITCODE -ne 0) { throw "Окружение Python не собрано (код $LASTEXITCODE)." }
    $exe = Join-Path $env:UV_PROJECT_ENVIRONMENT "Scripts\bz3x-studio.exe"
    $env:PYTHONUNBUFFERED = "1"
    & $exe setup --bundle $Bundle --log $log
    $code = $LASTEXITCODE
} catch {
    Write-Host ""
    Write-Host "ОШИБКА: $($_.Exception.Message)" -ForegroundColor Red
    $code = 1
}
exit $code
