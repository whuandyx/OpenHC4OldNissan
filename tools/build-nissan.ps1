param(
    [ValidateSet("core", "platform", "app", "full")]
    [string] $Scope = "full",
    [ValidateRange(1, 16)]
    [int] $MaxWorkers = 2,
    [switch] $NoConfigurationCache,
    [switch] $NoDaemon
)

$ErrorActionPreference = "Stop"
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

$tasks = switch ($Scope) {
    "core" { $coreTasks }
    "platform" { $platformTasks }
    "app" { $appTasks }
    "full" { $coreTasks + $platformTasks + $appTasks }
}

$arguments = @("--console=plain", "--max-workers=$MaxWorkers")
if (-not $NoConfigurationCache) { $arguments += "--configuration-cache" }
if ($NoDaemon) { $arguments += "--no-daemon" }
$arguments += $tasks

Write-Host ("Nissan $Scope check: " + ($tasks -join " "))
& $gradle @arguments
exit $LASTEXITCODE
