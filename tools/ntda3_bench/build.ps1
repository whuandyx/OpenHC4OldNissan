param([Parameter(Mandatory)][string]$OutputDir, [string]$Sdk = $env:ANDROID_HOME)
$ErrorActionPreference = 'Stop'
$android = Join-Path $Sdk 'platforms/android-36/android.jar'
$tools = Join-Path $Sdk 'build-tools/35.0.0'
function Invoke-BenchTool([string]$Executable, [string[]]$Arguments) {
    & $Executable @Arguments
    if ($LASTEXITCODE) { throw "$Executable failed ($LASTEXITCODE)" }
}
[void][IO.Directory]::CreateDirectory($OutputDir)
Push-Location $OutputDir
try {
    Invoke-BenchTool javac @('-encoding','UTF-8','-source','8','-target','8','-bootclasspath',$android,'-d','.ProjectionClasses',"$PSScriptRoot/Guard.java","$PSScriptRoot/Bench.java")
    Invoke-BenchTool jar @('cf','input.jar','-C','.ProjectionClasses','local')
    Invoke-BenchTool "$tools/d8.bat" @('--min-api','19','--lib',$android,'--output','.','input.jar')
    Invoke-BenchTool "$tools/aapt.exe" @('package','-f','-M',"$PSScriptRoot/AndroidManifest.xml",'-I',$android,'-F','mock.apk')
    Invoke-BenchTool "$tools/aapt.exe" @('add','mock.apk','classes.dex')
    # Disposable local test key. Never use an OpenHC signing identity here.
    if (!(Test-Path bench.jks)) {
        Invoke-BenchTool keytool @('-genkeypair','-keystore','bench.jks','-storepass','android','-keypass','android','-alias','bench','-keyalg','RSA','-validity','365','-dname','CN=LocalBench')
    }
    Invoke-BenchTool "$tools/apksigner.bat" @('sign','--ks','bench.jks','--ks-pass','pass:android','--out','bench.apk','mock.apk')
    Invoke-BenchTool "$tools/apksigner.bat" @('verify','bench.apk')
} finally { Pop-Location }
