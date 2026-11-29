param(
    [string]$Server,
    [string]$Model,
    [string]$Alias,
    [int]$Port,
    [switch]$Cpu
)
$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..')
if (-not $Model) {
    $Model = './.runtime/models/qwen3-4b-instruct.gguf'
    if (-not (Test-Path -LiteralPath $Model)) { $Model = './.runtime/models/qwen2.5-1.5b-instruct.gguf' }
}
if (-not $Alias) { $Alias = if ($Model -like '*qwen3-4b-instruct.gguf') { 'qwen3:4b-instruct' } else { 'qwen2.5:1.5b' } }
if (-not $Port) { $Port = if ($Alias -eq 'qwen3:4b-instruct') { 11436 } else { 11435 } }
if (-not $Server) {
    $Server = './.tools/llama-vulkan/llama-server.exe'
    if ($Cpu -or -not (Test-Path -LiteralPath $Server)) { $Server = './.tools/llama/llama-server.exe' }
}
if (-not (Test-Path -LiteralPath $Server) -or -not (Test-Path -LiteralPath $Model)) {
    throw 'Укажите пути к llama-server и модели GGUF. Ссылки есть в API_KEYS.md.'
}
$driveKeyFile = '.runtime/llama.key'
if (-not (Test-Path -LiteralPath $driveKeyFile)) {
    New-Item -ItemType Directory -Force -Path '.runtime' | Out-Null
    [guid]::NewGuid().ToString('N') | Set-Content -Encoding ascii -LiteralPath $driveKeyFile
}
$layers = if ($Cpu) { 0 } else { 99 }
& $Server -m $Model --alias $Alias --host 127.0.0.1 --port $Port --jinja --api-key-file $driveKeyFile -ngl $layers -c 4096 -np 1 -t 6
exit $LASTEXITCODE
