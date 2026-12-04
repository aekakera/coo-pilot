param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$Gradle,
    [switch]$EmulatorAssistant,
    [string]$AssistantOrigin,
    [string]$AssistantCa,
    [string]$Output = '.runtime/android/DriveCopilot-Offline.apk'
)
$ErrorActionPreference = 'Stop'
if (!$Sdk) { $Sdk = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
if ($AssistantOrigin) {
    $assistantAddress = $null
    if ($EmulatorAssistant -or ![Uri]::TryCreate($AssistantOrigin, [UriKind]::Absolute, [ref]$assistantAddress) -or
        $assistantAddress.Scheme -ne 'https' -or !$assistantAddress.Host -or $assistantAddress.Port -eq 0 -or
        $assistantAddress.UserInfo -or $assistantAddress.Query -or $assistantAddress.Fragment -or $assistantAddress.AbsolutePath -ne '/') {
        throw 'Use -AssistantOrigin with an HTTPS origin and no emulator loopback.'
    }
}
if ($AssistantCa) {
    $lanAddress = $null
    if (!$AssistantOrigin -or ![Net.IPAddress]::TryParse($assistantAddress.Host, [ref]$lanAddress) -or
        $lanAddress.AddressFamily -ne [Net.Sockets.AddressFamily]::InterNetwork) {
        throw 'Use -AssistantCa only with a private IPv4 assistant origin.'
    }
    $lanBytes = $lanAddress.GetAddressBytes()
    if (!($lanBytes[0] -eq 10 -or ($lanBytes[0] -eq 172 -and $lanBytes[1] -in (16..31)) -or
        ($lanBytes[0] -eq 192 -and $lanBytes[1] -eq 168))) {
        throw 'Use -AssistantCa only with a private IPv4 assistant origin.'
    }
    $publicCertificate = Get-Content -Raw -LiteralPath $AssistantCa
    if ($publicCertificate -notmatch '\A\s*-----BEGIN CERTIFICATE-----\r?\n[A-Za-z0-9+/=\r\n]+-----END CERTIFICATE-----\s*\z') {
        throw 'Use a single public PEM CA certificate for -AssistantCa.'
    }
}
$repository = Split-Path $PSScriptRoot
$runtime = Join-Path $repository '.runtime/android-offline'
$stage = Join-Path $runtime 'stage'
$assets = Join-Path $stage 'assets'
$python = Join-Path $stage 'python'
New-Item -ItemType Directory -Force -Path "$stage/res/values",$assets,"$assets/models", "$python/backend/drive_copilot", "$python/data/demo", "$python/data/rehearsal", "$python/config", "$python/prompts" | Out-Null
$manifest = Get-Content -LiteralPath "$repository/android/AndroidManifest.xml" -Raw -Encoding UTF8
$manifest = $manifest.Replace(' package="ru.drivecopilot.mobile"', '').Replace('<application ', '<application android:name=".OfflineApplication" ')
$manifest = $manifest -replace '(?m)^\s*<uses-sdk[^>]+/>\r?\n', ''
if ($EmulatorAssistant) {
    $manifest = $manifest.Replace('<application ', '<application android:networkSecurityConfig="@xml/coo_local_network" ')
    $manifest = $manifest.Replace('<receiver ', '<meta-data android:name="coo.loopback" android:value="true"/><receiver ')
}
if ($AssistantOrigin) {
    $escapedOrigin = [System.Security.SecurityElement]::Escape($assistantAddress.GetLeftPart([UriPartial]::Authority))
    $manifest = $manifest.Replace('<receiver ', "<meta-data android:name=`"coo.origin`" android:value=`"$escapedOrigin`"/><receiver ")
}
if ($AssistantCa) {
    New-Item -ItemType Directory -Force -Path "$stage/res/xml", "$stage/res/raw" | Out-Null
    $publicCertificate | Set-Content -LiteralPath "$stage/res/raw/coo_assistant_ca.pem" -Encoding ascii
    @"
<network-security-config>
    <domain-config cleartextTrafficPermitted="false">
        <domain includeSubdomains="false">$($assistantAddress.Host)</domain>
        <trust-anchors><certificates src="@raw/coo_assistant_ca"/></trust-anchors>
    </domain-config>
</network-security-config>
"@ | Set-Content -LiteralPath "$stage/res/xml/coo_assistant_network.xml" -Encoding utf8
    $manifest = $manifest.Replace('<application ', '<application android:networkSecurityConfig="@xml/coo_assistant_network" ')
} else {
    foreach ($optional in "$stage/res/raw/coo_assistant_ca.pem", "$stage/res/xml/coo_assistant_network.xml") {
        if (Test-Path -LiteralPath $optional -PathType Leaf) { Remove-Item -LiteralPath $optional }
    }
}
$manifest | Set-Content -LiteralPath "$stage/AndroidManifest.xml" -Encoding UTF8
'<resources><string name="default_server">https://localhost</string><bool name="local_case_build">false</bool></resources>' |
    Set-Content -LiteralPath "$stage/res/values/server.xml" -Encoding UTF8
Copy-Item -LiteralPath "$repository/frontend/src/fonts/Onest.ttf" -Destination $assets
Copy-Item -LiteralPath "$repository/frontend/src/fonts/OFL.txt" -Destination "$assets/Onest-OFL.txt"
Copy-Item -LiteralPath "$repository/frontend/public/licenses/lucide.txt" -Destination "$assets/Lucide-LICENSE.txt"
Copy-Item -LiteralPath "$repository/android/offline/python/device_replay.py" -Destination $python
Copy-Item -LiteralPath "$repository/android/offline/python/assistant_relay.py" -Destination $python
Copy-Item -LiteralPath "$repository/android/offline/python/competition_replay.py" -Destination $python
foreach ($module in '__init__.py','ai.py','analytics.py','commands.py','data.py','demo_scene.py','finance_book.py','gigachat.py','rules.py','simulator.py','semifinal_case.py','semifinal_run.py','semifinal_rules.py') {
    Copy-Item -LiteralPath "$repository/backend/drive_copilot/$module" -Destination "$python/backend/drive_copilot"
}
New-Item -ItemType File -Force -Path "$python/backend/__init__.py" | Out-Null
Copy-Item -Path "$repository/data/demo/*.csv" -Destination "$python/data/demo"
foreach ($caseFile in 'feed_snapshots.csv','smart_notifications.csv','orders.csv','zone_distances.csv') {
    Copy-Item -LiteralPath "$repository/data/rehearsal/$caseFile" -Destination "$python/data/rehearsal"
}
Copy-Item -LiteralPath "$repository/config/rules.json" -Destination "$python/config"
Copy-Item -LiteralPath "$repository/config/gigachat-root.pem" -Destination "$python/config"
Copy-Item -LiteralPath "$repository/prompts/general_questions.md" -Destination "$python/prompts"
$downloaded = Join-Path $repository '.runtime/models'
function Get-VerifiedAsset($name, $url, $hash) {
    $target = Join-Path $downloaded $name
    if (!(Test-Path -LiteralPath $target)) {
        & curl.exe -fLsS --retry 2 -o "$target.part" $url
        if ($LASTEXITCODE -ne 0) { throw "Could not download $name." }
        if ((Get-FileHash -LiteralPath "$target.part").Hash -ne $hash) { throw "Unexpected checksum for $name." }
        Move-Item -LiteralPath "$target.part" -Destination $target
    } elseif ((Get-FileHash -LiteralPath $target).Hash -ne $hash) {
        throw "Unexpected checksum for $name. Replace the local file with the official release."
    }
    return $target
}
New-Item -ItemType Directory -Force -Path $downloaded,"$assets/models/supertonic" | Out-Null
$voiceRelease = 'sherpa-onnx-supertonic-3-tts-int8-2026-05-11'
$voiceArchive = Get-VerifiedAsset "$voiceRelease.tar.bz2" "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$voiceRelease.tar.bz2" '82FA96F91C4EF8ABAAE3A14A3F4153FACF88BED821D1F7331CEC2700F432C427'
$null = Get-VerifiedAsset 'sherpa-onnx-2.0.3.aar' 'https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar' '4C766E2E74C9D33D595338C21FE3B305C73BA45D47E96A235675C33142A2EC50'
$voiceLicense = Get-VerifiedAsset 'Supertonic-3-OpenRAIL-M.txt' 'https://huggingface.co/Supertone/supertonic-3/resolve/main/LICENSE' '0D944A9110FED9A9602D60E0423A272903E7BD21AB060490774EFC77C2275E9F'
$voiceFiles = @('duration_predictor.int8.onnx', 'text_encoder.int8.onnx', 'vector_estimator.int8.onnx', 'vocoder.int8.onnx', 'tts.json', 'unicode_indexer.bin', 'voice.bin', 'LICENSE')
$voiceMembers = $voiceFiles | ForEach-Object { "$voiceRelease/$_" }
& tar.exe -xf $voiceArchive -C $downloaded @voiceMembers
if ($LASTEXITCODE -ne 0) { throw 'Could not extract Supertonic 3.' }
foreach ($file in $voiceFiles) {
    Copy-Item -LiteralPath "$downloaded/$voiceRelease/$file" -Destination "$assets/models/supertonic/$file"
}
Copy-Item -LiteralPath $voiceLicense -Destination "$assets/models/supertonic/OpenRAIL-M.txt"
Copy-Item -LiteralPath "$downloaded/vosk-model-small-ru-0.22.zip" -Destination "$assets/models"
foreach ($old in 'voice.onnx','vocab.json','Voice-MODEL-CARD.md') {
    $oldAsset = Join-Path "$assets/models" $old
    if (Test-Path -LiteralPath $oldAsset) { Remove-Item -LiteralPath $oldAsset }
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
