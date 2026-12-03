param([Parameter(Mandatory)][string]$Destination)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$synthType = [Windows.Media.SpeechSynthesis.SpeechSynthesizer, Windows.Media.SpeechSynthesis, ContentType=WindowsRuntime]
$streamType = [Windows.Media.SpeechSynthesis.SpeechSynthesisStream, Windows.Media.SpeechSynthesis, ContentType=WindowsRuntime]
$async = [System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.IsGenericMethodDefinition -and $_.GetParameters().Count -eq 1 -and
    $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
} | Select-Object -First 1
$awaitStream = $async.MakeGenericMethod($streamType)
$phrases = Get-Content -Raw -Encoding utf8 -LiteralPath (Join-Path $PSScriptRoot 'semifinal-driver-phrases.json') | ConvertFrom-Json
$target = New-Item -ItemType Directory -Force -Path $Destination
$synth = [Activator]::CreateInstance($synthType)
$voice = $synthType::AllVoices | Where-Object { $_.Language -eq 'ru-RU' } | Select-Object -First 1
if (!$voice) { throw 'A Russian Windows speech voice is required for the driver test.' }
$synth.Voice = $voice
try {
    for ($index = 0; $index -lt $phrases.Length; $index++) {
        $operation = $synth.SynthesizeTextToStreamAsync($phrases[$index])
        $task = $awaitStream.Invoke($null, @($operation))
        $task.GetAwaiter().GetResult() | Out-Null
        $input = [System.IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($task.Result)
        $output = [System.IO.File]::Create((Join-Path $target.FullName ('driver-{0:00}.wav' -f $index)))
        try { $input.CopyTo($output) } finally { $output.Dispose(); $input.Dispose() }
    }
} finally { $synth.Dispose() }
$voice.DisplayName
