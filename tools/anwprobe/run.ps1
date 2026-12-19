[CmdletBinding()]
param(
    [ValidateSet('phone','watch','discover','refresh','dial')][string]$Mode='phone',
    [switch]$Install,
    [switch]$ParkedAndIdle,
    [string]$Serial
)
$ErrorActionPreference='Stop'
$Mode=$Mode.ToLowerInvariant()
if ($Mode -eq 'dial' -and !$ParkedAndIdle) { throw 'Confirm parked, idle, no calls or competing Bluetooth sessions with -ParkedAndIdle.' }
$target=@()
if ($Serial) { $target=@('-s',$Serial) }
$dir=Join-Path $env:LOCALAPPDATA 'OpenHC/anwprobe'
$apk=Join-Path $dir 'probe.apk'
$device=(& adb @target shell getprop ro.build.display.id | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $device -ne 'NTDA3_P350') { throw 'Expected one connected NTDA3_P350. Use -Serial when multiple devices are attached.' }
if ($Install) {
    if (!(Test-Path $apk)) { throw 'Run build.ps1 first.' }
    $result=& adb @target install -r $apk
    if ($LASTEXITCODE -ne 0 -or $result -notcontains 'Success' -and ($result -join ' ') -notmatch '\bSuccess\b') { throw "Probe install failed: $result" }
}
New-Item -ItemType Directory -Force $dir | Out-Null
$log=Join-Path $dir ("{0}-{1}.log" -f (Get-Date -Format 'yyyyMMdd-HHmmss'),$Mode)
Write-Host "ANW $Mode   $log"
$output=& adb @target shell am instrument -w -e mode $Mode io.github.gcbond.anwprobe/.Probe
$rc=$LASTEXITCODE
$output | Set-Content -Encoding utf8 $log
$output
$summary=$output -join ' '
if ($rc -ne 0 -or $summary -notmatch 'binder=ok' -or $summary -match 'failure=|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED') {
    throw "Probe incomplete. Inspect $log before retrying."
}
if ($summary -notmatch ' hfp=') { throw 'Old probe or missing HFP result. Update the probe with -Install.' }
if ($Mode -eq 'discover' -and $summary -notmatch ' fe35Channel=') { throw 'FE35 not confirmed.' }
if ($Mode -eq 'dial' -and $summary -notmatch 'rfcommConfirmed=true close=1 slotAfter=0 deinit=1 socketAfter=0') {
    throw 'Connection or cleanup not confirmed. Do not retry automatically.'
}

if ($Mode -eq 'refresh' -and $summary -notmatch 'refreshedFE35=\d+ cachedAfter=\d+') { throw 'No SDP refresh result.' }
