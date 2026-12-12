param(
    [ValidateSet("core", "platform", "app", "full")]
    [string] $Scope = "full",
    [ValidateRange(1, 16)]
    [int] $MaxWorkers = 2,
    [switch] $NoConfigurationCache,
    [switch] $NoDaemon,
    [switch] $TestsOnly,
    [string[]] $TestFilter = @()
)

$ErrorActionPreference = "Stop"
if ($Scope -eq "full" -and ($TestsOnly -or $TestFilter.Count -gt 0)) {
    throw "full 必须执行完整发布验证，不能省略lint/APK或过滤用例；局部验证请使用app/platform。"
}
if ($TestFilter.Count -gt 0 -and $Scope -notin @("app", "platform")) {
    throw "TestFilter 只支持app或platform局部验证。"
}
$repoRoot = Split-Path -Parent $PSScriptRoot
$gradle = Join-Path $repoRoot "gradlew.bat"
if (-not (Test-Path -LiteralPath $gradle)) {
    throw "找不到 Gradle wrapper: $gradle"
}

$coreTasks = @(
    ":core:common:test",
    ":core:nearby:test",
    ":core:auth:test",
    ":core:dmsdp:test",
    ":core:hisight:test",
    ":core:session:test"
)
$platformTasks = @(":platform:testReleaseUnitTest")
$appTasks = @(
    ":app:testNissanReleaseUnitTest",
    ":app:lintNissanRelease",
    ":app:assembleNissanRelease"
)

if ($TestsOnly) { $appTasks = @(":app:testNissanReleaseUnitTest") }

$tasks = switch ($Scope) {
    "core" { $coreTasks }
    "platform" { $platformTasks }
    "app" { $appTasks }
    "full" { $coreTasks + $platformTasks + $appTasks }
}

$arguments = @("--console=plain", "--max-workers=$MaxWorkers")
if (-not $NoConfigurationCache) { $arguments += "--configuration-cache" }
if ($NoDaemon) { $arguments += "--no-daemon" }
foreach ($task in $tasks) {
    $arguments += $task
    if ($task -like "*UnitTest") {
        foreach ($filter in $TestFilter) { $arguments += @("--tests", $filter) }
    }
}

Write-Host ("Nissan $Scope check: " + ($tasks -join " "))
& $gradle @arguments
exit $LASTEXITCODE
