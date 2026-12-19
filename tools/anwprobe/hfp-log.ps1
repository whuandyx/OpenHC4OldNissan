[CmdletBinding()]
param([string]$Serial, [switch]$Follow)
$ErrorActionPreference = 'Stop'
$target = @()
if ($Serial) { $target = @('-s', $Serial) }
$device = (& adb @target shell getprop ro.build.display.id | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $device -ne 'NTDA3_P350') { throw 'Expected NTDA3_P350. Use -Serial when needed.' }
$package = & adb @target shell dumpsys package io.github.gcbond.openhc
if ($LASTEXITCODE -ne 0 -or !(($package -join ' ') -match 'versionName=\S*-nissan-vehicle(?:8|9|10|11|12)\b')) {
    throw 'Install the vehicle8, vehicle9, vehicle10, vehicle11 or vehicle12 main APK first.'
}
$dir = Join-Path $env:LOCALAPPDATA 'OpenHC/anwprobe'
New-Item -ItemType Directory -Force $dir | Out-Null
$log = Join-Path $dir ("hfp-{0}.log" -f (Get-Date -Format 'yyyyMMdd-HHmmss-fff'))
$opts = @('-d')
if ($Follow) { $opts = @() }
Write-Host "HFP log $log"
& adb @target logcat @opts -v time -s 'OpenHC-AnwHfp:I' 'OpenHC-AnwSubnet:I' 'OpenHC-AnwAuto:I' '*:S' |
    Where-Object { $_ -match 'OpenHC-Anw(Hfp|Subnet|Auto)' -and $_ -match 'vehicle(?:8|9|10|11|12)' } |
    Tee-Object -FilePath $log
if ($LASTEXITCODE -ne 0) { throw 'adb logcat failed.' }
if (!(Test-Path $log) -or !(Get-Item $log).Length) {
    Write-Warning 'No ANW records. Check connection logging and open the main OpenHC app.'
}
