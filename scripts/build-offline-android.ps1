param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$Gradle,
    [string]$Output = '.runtime/android/DriveCopilot-Offline.apk'
)
$ErrorActionPreference = 'Stop'
if (!$Sdk) { $Sdk = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
$repository = Split-Path $PSScriptRoot
$runtime = Join-Path $repository '.runtime/android-offline'
$stage = Join-Path $runtime 'stage'
$assets = Join-Path $stage 'assets'
$python = Join-Path $stage 'python'
New-Item -ItemType Directory -Force -Path "$stage/res/values",$assets,"$assets/models", "$python/backend/drive_copilot", "$python/data/demo", "$python/config", "$python/prompts" | Out-Null
$manifest = Get-Content -LiteralPath "$repository/android/AndroidManifest.xml" -Raw -Encoding UTF8
$manifest = $manifest.Replace(' package="ru.drivecopilot.mobile"', '').Replace('<application ', '<application android:name=".OfflineApplication" ')
$manifest = $manifest -replace '(?m)^\s*<uses-sdk[^>]+/>\r?\n', ''
$manifest | Set-Content -LiteralPath "$stage/AndroidManifest.xml" -Encoding UTF8
'<resources><string name="default_server">https://localhost</string><bool name="local_case_build">false</bool></resources>' |
    Set-Content -LiteralPath "$stage/res/values/server.xml" -Encoding UTF8
Copy-Item -LiteralPath "$repository/frontend/src/fonts/Onest.ttf" -Destination $assets
Copy-Item -LiteralPath "$repository/frontend/src/fonts/OFL.txt" -Destination "$assets/Onest-OFL.txt"
Copy-Item -LiteralPath "$repository/frontend/public/licenses/lucide.txt" -Destination "$assets/Lucide-LICENSE.txt"
Copy-Item -LiteralPath "$repository/android/offline/python/device_replay.py" -Destination $python
foreach ($module in '__init__.py','ai.py','analytics.py','commands.py','data.py','gigachat.py','rules.py','simulator.py') {
    Copy-Item -LiteralPath "$repository/backend/drive_copilot/$module" -Destination "$python/backend/drive_copilot"
}
New-Item -ItemType File -Force -Path "$python/backend/__init__.py" | Out-Null
Copy-Item -Path "$repository/data/demo/*.csv" -Destination "$python/data/demo"
Copy-Item -LiteralPath "$repository/config/rules.json" -Destination "$python/config"
Copy-Item -LiteralPath "$repository/config/gigachat-root.pem" -Destination "$python/config"
Copy-Item -LiteralPath "$repository/prompts/general_questions.md" -Destination "$python/prompts"
$downloaded = Join-Path $repository '.runtime/models'
$bundleFiles = @{
    'vosk-model-small-ru-0.22.zip' = 'vosk-model-small-ru-0.22.zip'
    'driver-vits/model.onnx' = 'voice.onnx'
    'driver-vits/vocab.json' = 'vocab.json'
    'driver-vits/README.md' = 'Voice-MODEL-CARD.md'
}
foreach ($from in $bundleFiles.Keys) {
    Copy-Item -LiteralPath "$downloaded/$from" -Destination "$assets/models/$($bundleFiles[$from])"
}
if (!$Gradle) {
    $cached = Join-Path $env:USERPROFILE '.gradle/wrapper/dists/gradle-9.6.0-bin'
    $Gradle = Get-ChildItem -LiteralPath $cached -Recurse -Filter 'gradle.bat' | Select-Object -First 1 -ExpandProperty FullName
}
if (!$Gradle) { throw 'Provide Gradle 9.6.0 via -Gradle.' }
$env:ANDROID_HOME = $Sdk
$env:ANDROID_SDK_ROOT = $Sdk
& $Gradle -p "$repository/android" --project-cache-dir "$runtime/gradle" --no-daemon --console=plain :assembleRelease
if ($LASTEXITCODE -ne 0) { throw 'Android offline build failed.' }
$outputFile = [IO.Path]::GetFullPath($Output, $repository)
$signer = Join-Path $Sdk 'build-tools/36.0.0/lib/apksigner.jar'
$keystore = Join-Path $repository '.runtime/android/local-test.jks'
$outputFolder = Split-Path -Parent $outputFile
New-Item -ItemType Directory -Path $outputFolder -Force | Out-Null
$unsigned = Get-ChildItem -LiteralPath "$runtime/build/outputs/apk/release" -Filter '*-unsigned.apk' | Select-Object -First 1
if (!$unsigned) { throw 'Gradle did not generate a release APK.' }
& java -jar $signer sign --ks $keystore --ks-pass pass:android --out $outputFile $unsigned.FullName
if ($LASTEXITCODE -ne 0) { throw 'Could not sign offline APK.' }
& java -jar $signer verify --verbose $outputFile
if ($LASTEXITCODE -ne 0) { throw 'Could not verify offline APK.' }
Get-Item -LiteralPath $outputFile | Select-Object FullName,Length
Get-FileHash -LiteralPath $outputFile
