param(
    [string]$Python = 'python',
    [string]$Port = '8000',
    [switch]$SkipInstall
)
$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..')
$driveVenvPython = Join-Path (Get-Location).Path '.venv/Scripts/python.exe'

if (-not $SkipInstall) {
    if (-not (Test-Path $driveVenvPython)) {
        & $Python -m venv .venv
        if ($LASTEXITCODE) { throw 'Не удалось создать окружение Python.' }
    }
    & $driveVenvPython -m pip install -r requirements.txt
    if ($LASTEXITCODE) { throw 'Не удалось установить зависимости Python.' }
}

if (-not (Test-Path $driveVenvPython)) { throw 'Запустите скрипт для установки зависимостей или создайте .venv.' }
if (-not (Test-Path 'frontend/dist/index.html')) {
    Push-Location frontend
    try {
        npm ci
        if ($LASTEXITCODE) { throw 'Не удалось установить зависимости интерфейса.' }
        npm run build
        if ($LASTEXITCODE) { throw 'Не удалось собрать интерфейс.' }
    } finally {
        Pop-Location
    }
}
& $driveVenvPython -m uvicorn backend.drive_copilot.main:app --host 127.0.0.1 --port $Port
