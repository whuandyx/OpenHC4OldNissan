param([string]$Sdk="D:\Android\Sdk")
$ErrorActionPreference="Stop"
$build=Join-Path $Sdk "build-tools\35.0.0"
$android=Join-Path $Sdk "platforms\android-35\android.jar"
$cache=if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { "$HOME/.gradle" }
$qr=(Get-Item "$cache/caches/modules-2/files-2.1/com.google.zxing/core/3.4.1/*/core-3.4.1.jar").FullName
$out=Join-Path $env:LOCALAPPDATA "OpenHC\anwprobe"
function Invoke-ProbeTool($exe) {
    & $exe @args
    if ($LASTEXITCODE -ne 0) { throw "$exe failed" }
}
New-Item -ItemType Directory -Force "$out/classes" | Out-Null
Push-Location $out
try {
    if (!(Test-Path probe.jks)) {
        Invoke-ProbeTool keytool -genkeypair -keystore probe.jks -alias probe -storepass android -keypass android -keyalg RSA -validity 3650 -dname CN=Probe
    }
    Invoke-ProbeTool javac -encoding UTF-8 --release 8 -cp "$android;$qr" -d classes "$PSScriptRoot/Probe.java" "$PSScriptRoot/Scan.java" "$PSScriptRoot/../../platform/src/main/java/io/github/gcbond/openhc/platform/bluetooth/AnwPeer.java"
    Invoke-ProbeTool jar cf probe.jar -C classes .
    Invoke-ProbeTool "$build/d8.bat" --min-api 19 --lib $android --output . probe.jar $qr
    Invoke-ProbeTool "$build/aapt.exe" package -f -M "$PSScriptRoot/AndroidManifest.xml" -I $android -F raw.apk
    Invoke-ProbeTool "$build/aapt.exe" add raw.apk classes.dex
    Invoke-ProbeTool "$build/apksigner.bat" sign --ks probe.jks --ks-pass pass:android --out probe.apk raw.apk
    Invoke-ProbeTool "$build/apksigner.bat" verify --min-sdk-version 19 probe.apk
    Write-Output "$out/probe.apk"
} finally { Pop-Location }
