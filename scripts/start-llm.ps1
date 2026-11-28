param(
    [string]$Server = './.tools/llama/llama-server.exe',
    [string]$Model = './.runtime/models/qwen2.5-1.5b-instruct.gguf',
    [int]$Port = 11435
)
$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..')
if (-not (Test-Path -LiteralPath $Server) -or -not (Test-Path -LiteralPath $Model)) {
    throw 'Укажите пути к llama-server и модели GGUF. Ссылки есть в API_KEYS.md.'
}
$driveKeyFile = '.runtime/llama.key'
if (-not (Test-Path -LiteralPath $driveKeyFile)) {
    New-Item -ItemType Directory -Force -Path '.runtime' | Out-Null
    [guid]::NewGuid().ToString('N') | Set-Content -Encoding ascii -LiteralPath $driveKeyFile
}
& $Server -m $Model --alias 'qwen2.5:1.5b' --host 127.0.0.1 --port $Port --jinja --api-key-file $driveKeyFile -c 4096 -np 1 -t 6
