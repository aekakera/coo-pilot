param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$Server = 'https://drive-copilot.onrender.com',
    [string]$Platform = 'android-37.0',
    [string]$BuildTools = '36.0.0',
    [string]$LocalCertificate,
    [ValidatePattern('^[a-zA-Z0-9-]+\.apk$')][string]$OutputName = 'DriveCopilot.apk'
)
$ErrorActionPreference = 'Stop'
if (!$Sdk) { $Sdk = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
$repo = Split-Path $PSScriptRoot
$work = Join-Path $repo ('.runtime/android-build/' + [Guid]::NewGuid())
$output = Join-Path $repo '.runtime/android'
$build = Join-Path $Sdk "build-tools/$BuildTools"
$core = Join-Path $Sdk "platforms/$Platform/android.jar"
if (!(Test-Path $core)) { throw "Install SDK platform $Platform or set -Sdk and -Platform." }
if ($Server) {
    $uri = [uri]$Server
    if (!$uri.IsAbsoluteUri -or $uri.Scheme -ne 'https' -or !$uri.Host -or $uri.UserInfo) { throw 'Provide an HTTPS server URL.' }
    $Server = $uri.GetLeftPart([UriPartial]::Authority)
}
if ($LocalCertificate -and (!$Server -or $uri.Host -ne 'localhost')) {
    throw 'Use -LocalCertificate only with an HTTPS localhost server.'
}
function RunTool([string]$exe, [string[]]$arguments) {
    & $exe @arguments
    if ($LASTEXITCODE -ne 0) { throw "$exe returned $LASTEXITCODE" }
}
$source = Join-Path $repo 'android'
$classes = Join-Path $work 'classes'
$gen = Join-Path $work 'generated'
$dex = Join-Path $work 'dex'
$assets = Join-Path $work 'assets'
New-Item -ItemType Directory -Force $classes,$gen,$dex,$assets,$output | Out-Null
Copy-Item -LiteralPath (Join-Path $repo 'frontend/src/fonts/Onest.ttf') -Destination $assets
Copy-Item -LiteralPath (Join-Path $repo 'frontend/src/fonts/OFL.txt') -Destination (Join-Path $assets 'Onest-OFL.txt')
Copy-Item -LiteralPath (Join-Path $repo 'frontend/public/licenses/lucide.txt') -Destination (Join-Path $assets 'Lucide-LICENSE.txt')
Copy-Item -Recurse -LiteralPath (Join-Path $source 'res') -Destination (Join-Path $work 'res')
$localBuild = ([bool]$LocalCertificate).ToString().ToLowerInvariant()
Set-Content -Encoding utf8 -LiteralPath (Join-Path $work 'res/values/server.xml') -Value ('<resources><string name="default_server">' + [Security.SecurityElement]::Escape($Server) + '</string><bool name="local_case_build">' + $localBuild + '</bool></resources>')
$manifest = Join-Path $source 'AndroidManifest.xml'
if ($LocalCertificate) {
    $certificate = [Security.Cryptography.X509Certificates.X509Certificate2]::new((Resolve-Path -LiteralPath $LocalCertificate).Path)
    New-Item -ItemType Directory -Force -Path "$work/res/raw","$work/res/xml" | Out-Null
    [IO.File]::WriteAllBytes("$work/res/raw/local_map_ca.cer", $certificate.Export('Cert'))
    $networkConfig = '<network-security-config><domain-config><domain>localhost</domain><trust-anchors><certificates src="@raw/local_map_ca"/></trust-anchors></domain-config></network-security-config>'
    Set-Content -Encoding utf8 -LiteralPath "$work/res/xml/local_case_network.xml" -Value $networkConfig
    $manifest = Join-Path $work 'AndroidManifest.xml'
    (Get-Content -LiteralPath "$source/AndroidManifest.xml" -Raw).Replace('<application ', '<application android:networkSecurityConfig="@xml/local_case_network" ') |
        Set-Content -Encoding utf8 -LiteralPath $manifest
}
Push-Location $work
try {
    RunTool "$build/aapt2.exe" @('compile','--dir','res','-o','compiled.zip')
    RunTool "$build/aapt2.exe" @('link','-o','base.apk','--manifest',$manifest,'-I',$core,'--java',$gen,'-A',$assets,'compiled.zip')
    $javaFiles = @(Get-ChildItem "$source/src",$gen -Recurse -Filter *.java | ForEach-Object FullName)
    RunTool javac (@('-encoding','UTF-8','--release','8','-classpath',$core,'-d',$classes) + $javaFiles)
    RunTool jar @('cf','classes.jar','-C',$classes,'.')
    RunTool java @('-cp',"$build/lib/d8.jar",'com.android.tools.r8.D8','--min-api','26','--lib',$core,'--output',$dex,'classes.jar')
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::Open("$work/base.apk",'Update')
    try { [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip,"$dex/classes.dex",'classes.dex') | Out-Null } finally { $zip.Dispose() }
    RunTool "$build/zipalign.exe" @('-p','-f','4','base.apk','aligned.apk')
    $store = Join-Path $output 'local-test.jks'
    if (!(Test-Path $store)) {
        RunTool keytool @('-genkeypair','-keystore',$store,'-alias','localtest','-keyalg','RSA','-keysize','3072','-validity','3650','-dname','CN=Drive Copilot local test','-storepass','android','-keypass','android','-noprompt')
    }
    RunTool java @('-jar',"$build/lib/apksigner.jar",'sign','--ks',$store,'--ks-pass','pass:android','--out','signed.apk','aligned.apk')
    RunTool java @('-jar',"$build/lib/apksigner.jar",'verify','--verbose','signed.apk')
    RunTool "$build/zipalign.exe" @('-c','4','signed.apk')
    Copy-Item -LiteralPath "$work/signed.apk" -Destination "$output/$OutputName" -Force
    Get-FileHash "$output/$OutputName" | Format-List
} finally { Pop-Location }

