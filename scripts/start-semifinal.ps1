param(
    [string]$PythonPath,
    [string]$Models,
    [string]$Database,
    [ValidateRange(1024, 65535)][int]$Port = 8796,
    [switch]$Prepare,
    [switch]$Cold
)

$ErrorActionPreference = 'Stop'
$driveRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$driveLocal = Join-Path $driveRoot '.runtime'
if (!$PythonPath) { $PythonPath = Join-Path $driveRoot '.venv/Scripts/python.exe' }
if (!$Models) { $Models = Join-Path $driveLocal 'models' }
if (!$Database) { $Database = Join-Path $driveLocal 'semifinal.sqlite' }

if ($Prepare) {
    if (!(Test-Path -LiteralPath $PythonPath -PathType Leaf)) {
        python -m venv (Split-Path (Split-Path $PythonPath))
        if ($LASTEXITCODE) { exit $LASTEXITCODE }
    }
    & $PythonPath -m pip install -r (Join-Path $driveRoot 'requirements-voice.txt')
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
    Push-Location (Join-Path $driveRoot 'frontend')
    try {
        npm.cmd ci
        if ($LASTEXITCODE) { exit $LASTEXITCODE }
        npm.cmd run build
        if ($LASTEXITCODE) { exit $LASTEXITCODE }
    } finally { Pop-Location }
}

$driveStt = Join-Path $Models 'sherpa-onnx-small-zipformer-ru-2024-09-18'
$driveTts = Join-Path $Models 'sherpa-onnx-supertonic-3-tts-int8-2026-05-11'
foreach ($driveFile in @($PythonPath, (Join-Path $driveRoot 'frontend/dist/index.html'),
    (Join-Path $driveStt 'encoder.int8.onnx'), (Join-Path $driveTts 'vocoder.int8.onnx'))) {
    if (!(Test-Path -LiteralPath $driveFile -PathType Leaf)) { throw "Не найден файл $driveFile" }
}

$env:PYTHON_DOTENV_DISABLED = '1'
$env:DRIVE_CASE_DATASET = ''
$env:DRIVE_CASE_SHIFT = ''
$env:DRIVE_SEMIFINAL = '1'
$env:DRIVE_SEMIFINAL_COLD = if ($Cold) { '1' } else { '0' }
$env:DRIVE_DB_PATH = [IO.Path]::GetFullPath($Database, $driveRoot)
$env:ZIPFORMER_MODEL_PATH = (Resolve-Path -LiteralPath $driveStt).Path
$env:SUPERTONIC_MODEL_DIR = (Resolve-Path -LiteralPath $driveTts).Path
$driveVosk = Join-Path $Models 'vosk-model-small-ru-0.22'
$env:VOSK_MODEL_PATH = if (Test-Path -LiteralPath $driveVosk -PathType Container) { (Resolve-Path -LiteralPath $driveVosk).Path } else { '' }

Write-Host "Drive Copilot · http://127.0.0.1:$Port/semifinal"
Push-Location $driveRoot
try {
    & $PythonPath -m uvicorn backend.drive_copilot.main:app --host 127.0.0.1 --port $Port --no-access-log
    exit $LASTEXITCODE
} finally { Pop-Location }
