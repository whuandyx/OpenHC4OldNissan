param(
    [string]$AndroidSdk = $env:ANDROID_HOME,
    [string]$GradleCache = $env:GRADLE_USER_HOME
)
$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
if (!$AndroidSdk) { throw 'Set ANDROID_HOME or pass -AndroidSdk.' }
if (!$GradleCache) { $GradleCache = Join-Path $env:USERPROFILE '.gradle' }
$stdlib = Get-ChildItem "$GradleCache/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib/2.1.20/*/*.jar" | Select-Object -First 1
if (!$stdlib) { throw 'Build :app:assembleDebug first (Kotlin stdlib required).' }
$androidJar = Get-ChildItem "$AndroidSdk/platforms/android-*/android.jar" | Sort-Object FullName -Descending | Select-Object -First 1
if (!$androidJar) { throw 'Android SDK android.jar not found.' }
$output = Join-Path $repoRoot 'platform/build/rootUsbHostCheck'
New-Item -ItemType Directory -Force $output | Out-Null
$classpath = @(
    (Join-Path $repoRoot 'platform/build/tmp/kotlin-classes/debug'),
    (Join-Path $repoRoot 'app/build/rootHelper/classes'),
    $androidJar.FullName,
    $stdlib.FullName
) -join [IO.Path]::PathSeparator
& javac -encoding UTF-8 -classpath $classpath -d $output (Join-Path $PSScriptRoot 'RootUsbHostCheck.java')
if ($LASTEXITCODE -ne 0) { throw 'Host check compilation failed.' }
& java -cp "$output$([IO.Path]::PathSeparator)$classpath" RootUsbHostCheck
if ($LASTEXITCODE -ne 0) { throw 'Root USB host checks failed.' }
