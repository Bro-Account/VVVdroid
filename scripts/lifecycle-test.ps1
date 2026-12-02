#Requires -Version 5.1
<#
.SYNOPSIS
    Regression test for file-manager opens, Back/Activity cleanup, rapid and
    repeated opens, switching during search/copy, private-copy cleanup and the
    open-screen layout.

.DESCRIPTION
    Uses a debuggable APK and `adb shell run-as` to inspect the app process's
    own file descriptors. Only copies under test\ are pushed; originals are
    checked by MD5 before and after the run. The emulator is expected to keep
    the app process cached after Back, which is the lifecycle case that used
    to leak the first Firebird attachment. Stage 8 resizes the display to
    tablet viewports (restored in a finally block) and checks the two-pane
    layout: browse, full-screen Search with Back, long-press volume details,
    and the compact-landscape variant.

.PARAMETER Serial
    Specific adb device/emulator serial. Uses the default device when omitted.

.PARAMETER NoBuild
    Install the existing app-debug.apk without running Gradle.

.EXAMPLE
    .\scripts\lifecycle-test.ps1
#>
[CmdletBinding()]
param(
    [string]$Serial,
    [switch]$NoBuild,
    [string]$RoCatalog = "$PSScriptRoot\..\test\_AndroidTest_ro.vvv",
    [string]$SecondCatalog = "$PSScriptRoot\..\test\_AndroidTest_audio.vvv",
    [string]$RwCatalog = "$PSScriptRoot\..\test\_AndroidTest.vvv"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path $PSScriptRoot -Parent
$Adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
$Apk = Join-Path $Root "app\build\outputs\apk\debug\app-debug.apk"
$Pkg = "com.vvvdroid.app"
$RemoteDir = "/sdcard/Download/vvvdroid-lifecycle"

function Invoke-Adb {
    param([string[]]$Arguments)
    $target = if ($Serial) { @("-s", $Serial) } else { @() }
    $previous = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $allArguments = @($target) + @($Arguments)
        $lines = @(& $Adb $allArguments 2>&1 | ForEach-Object { $_.ToString() })
    }
    finally { $ErrorActionPreference = $previous }
    return [pscustomobject]@{ Lines = $lines; Text = ($lines -join "`n"); Code = $LASTEXITCODE }
}

function Dump-Ui {
    Invoke-Adb @("shell", "uiautomator", "dump", "/sdcard/vvvdroid-lifecycle.xml") | Out-Null
    $xml = (Invoke-Adb @("shell", "cat", "/sdcard/vvvdroid-lifecycle.xml")).Text
    return [System.Net.WebUtility]::HtmlDecode($xml)
}

function Wait-Ui {
    param([string]$Pattern, [int]$TimeoutSeconds = 45)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    $xml = ""
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Seconds 1
        $xml = Dump-Ui
        if ($xml -match $Pattern) { return $xml }
    }
    throw "Timed out waiting for UI /$Pattern/. Last text: $xml"
}

function Wait-Log {
    param([string]$Pattern, [int]$TimeoutSeconds = 10)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 250
        $text = (Invoke-Adb @("logcat", "-d", "-b", "main", "-s", "VVVdroid")).Text
        if ($text -match $Pattern) { return }
    }
    throw "Timed out waiting for log /$Pattern/."
}

function Tap-Text {
    param([string]$Text)
    $xml = Dump-Ui
    $match = [regex]::Match(
        $xml,
        'text="' + [regex]::Escape($Text) + '"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
    )
    if (-not $match.Success) { throw "Could not find tappable text: $Text" }
    $x = ([int]$match.Groups[1].Value + [int]$match.Groups[3].Value) / 2
    $y = ([int]$match.Groups[2].Value + [int]$match.Groups[4].Value) / 2
    Invoke-Adb @("shell", "input", "tap", "$x", "$y") | Out-Null
}

# Long-press the center of a text node (input swipe to the same point,
# held for 900 ms) — used for the tablet volume details dialog.
function Hold-Text {
    param([string]$Text)
    $xml = Dump-Ui
    $match = [regex]::Match(
        $xml,
        'text="' + [regex]::Escape($Text) + '"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
    )
    if (-not $match.Success) { throw "Could not find long-pressable text: $Text" }
    $x = ([int]$match.Groups[1].Value + [int]$match.Groups[3].Value) / 2
    $y = ([int]$match.Groups[2].Value + [int]$match.Groups[4].Value) / 2
    Invoke-Adb @("shell", "input", "swipe", "$x", "$y", "$x", "$y", "900") | Out-Null
}

function Get-AppPid {
    $text = (Invoke-Adb @("shell", "pidof", $Pkg)).Text.Trim()
    if (-not $text) { return $null }
    return $text.Split(" ")[0]
}

function Get-CatalogFds {
    param([string]$AppPid)
    $target = if ($Serial) { @("-s", $Serial) } else { @() }
    $command = $target + @("shell", "run-as", $Pkg, "ls", "-l", "/proc/$AppPid/fd")
    $lines = (Invoke-Adb $command).Lines
    $text = $lines -join "`n"
    # Some lock targets wrap onto a second ls line; the trailing arrow catches
    # those as well as the database and private-copy descriptors.
    return @(($text -split '\r?\n') | Where-Object {
        $_ -match '\.vvv(?: \(deleted\))?\s*$|/fb_(lock|monitor|tpc|snap)|->\s*$'
    })
}

function Wait-NoCatalog {
    param([string]$AppPid)
    $emptyChecks = 0
    for ($i = 0; $i -lt 90; $i++) {
        Start-Sleep -Milliseconds 500
        $appPid = Get-AppPid
        if (-not $appPid) { return }
        if (-not (Get-CatalogFds $AppPid)) {
            $emptyChecks++
            if ($emptyChecks -ge 3) { return }
        } else {
            $emptyChecks = 0
        }
    }
    throw "Catalog descriptors remained open after Back (pid $AppPid)."
}

function Assert-SingleCatalog {
    param([string]$AppPid, [string]$ExpectedName)
    $databases = @()
    for ($i = 0; $i -lt 20 -and $databases.Count -eq 0; $i++) {
        $databases = @((Get-CatalogFds $AppPid) | Where-Object { $_ -match '\.vvv(?: \(deleted\))?\s*$' })
        if ($databases.Count -eq 0) { Start-Sleep -Milliseconds 250 }
    }
    if ($databases.Count -ne 1 -or $databases[0] -notmatch [regex]::Escape($ExpectedName)) {
        throw "Expected only $ExpectedName, found: $($databases -join '; ')"
    }
}

function Start-View {
    param([string]$RemotePath, [int]$CopyDelayMs = 0)
    $arguments = @(
        "shell", "am", "start", "-n", "$Pkg/.MainActivity",
        "-a", "android.intent.action.VIEW",
        "-d", "file://$RemotePath", "-t", "application/octet-stream"
    )
    if ($CopyDelayMs -gt 0) {
        $arguments += @("-e", "vvv.copyDelayMs", "$CopyDelayMs")
    }
    $launch = Invoke-Adb $arguments
    if ($launch.Code -ne 0 -or $launch.Text -match '(?m)^Error:') {
        throw "VIEW launch failed: $($launch.Text)"
    }
}

function Assert-Md5 {
    param([string]$LocalPath, [string]$RemotePath)
    $expected = (Get-FileHash -LiteralPath $LocalPath -Algorithm MD5).Hash.ToLowerInvariant()
    $actual = ((Invoke-Adb @("shell", "md5sum", $RemotePath)).Text.Split(" ")[0]).Trim()
    if ($actual -ne $expected) {
        throw "MD5 changed for $RemotePath`: host=$expected device=$actual"
    }
}

if (-not (Test-Path -LiteralPath $Adb)) { throw "adb not found: $Adb" }
$catalogs = @($RoCatalog, $SecondCatalog, $RwCatalog) | ForEach-Object {
    $full = [System.IO.Path]::GetFullPath($_)
    if (-not (Test-Path -LiteralPath $full)) { throw "Test catalog not found: $full" }
    $full
}

if (-not $NoBuild) {
    $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
    Push-Location $Root
    try {
        & .\gradlew.bat :app:assembleDebug --console=plain -q
        if ($LASTEXITCODE -ne 0) { throw "Gradle build failed." }
    }
    finally { Pop-Location }
}
if (-not (Test-Path -LiteralPath $Apk)) { throw "APK not found: $Apk" }

Invoke-Adb @("install", "-r", $Apk) | ForEach-Object {
    if ($_.Text -notmatch "Success") { throw "Install failed: $($_.Text)" }
}
Invoke-Adb @("shell", "appops", "set", $Pkg, "MANAGE_EXTERNAL_STORAGE", "allow") | Out-Null
Invoke-Adb @("shell", "mkdir", "-p", $RemoteDir) | Out-Null
$remote = @{}
foreach ($local in $catalogs) {
    $name = Split-Path $local -Leaf
    $remote[$local] = "$RemoteDir/$name"
    Invoke-Adb @("push", $local, "$RemoteDir/") | ForEach-Object {
        if ($_.Code -ne 0) { throw "adb push failed: $($_.Text)" }
    }
    Assert-Md5 $local $remote[$local]
}
Invoke-Adb @("shell", "logcat", "-c") | Out-Null

Write-Host "1/8 VIEW -> Back -> second VIEW, same cached process"
Invoke-Adb @("shell", "am", "force-stop", $Pkg) | Out-Null
Start-Sleep -Seconds 1
Start-View $remote[$catalogs[1]]
Wait-Ui 'Schema version' | Out-Null
$appPid = Get-AppPid
Assert-SingleCatalog $appPid (Split-Path $remote[$catalogs[1]] -Leaf)
Invoke-Adb @("shell", "input", "keyevent", "4") | Out-Null
Wait-NoCatalog $appPid
if ((Get-AppPid) -ne $appPid) { throw "Process did not remain cached; leak path was not exercised." }
Start-View $remote[$catalogs[0]]
Wait-Ui 'Schema version' | Out-Null
if ((Get-AppPid) -ne $appPid) { throw "Process changed between file-manager opens." }
Assert-SingleCatalog $appPid (Split-Path $remote[$catalogs[0]] -Leaf)

Write-Host "2/8 Same URI delivered twice through onNewIntent"
Start-View $remote[$catalogs[0]]
Start-Sleep -Seconds 2
Wait-Ui 'Schema version' | Out-Null
Assert-SingleCatalog $appPid (Split-Path $remote[$catalogs[0]] -Leaf)

Write-Host "3/8 Back-to-back opens cannot overlap attachments"
Start-View $remote[$catalogs[0]]
Start-View $remote[$catalogs[1]]
Start-Sleep -Seconds 2
Wait-Ui 'Schema version' | Out-Null
Assert-SingleCatalog $appPid (Split-Path $remote[$catalogs[1]] -Leaf)

Write-Host "4/8 Replace catalog while a search is still running"
Invoke-Adb @("shell", "am", "force-stop", $Pkg) | Out-Null
Start-Sleep -Seconds 1
Invoke-Adb @(
    "shell", "am", "start", "-n", "$Pkg/.MainActivity",
    "-e", "vvv.catalog", $remote[$catalogs[0]],
    "-e", "vvv.mode", "inplace", "-e", "vvv.search", "windows"
) | Out-Null
Wait-Ui 'File name contains' | Out-Null
$appPid = Get-AppPid
Invoke-Adb @("shell", "input", "keyevent", "KEYCODE_HOME") | Out-Null
Start-View $remote[$catalogs[1]]
Wait-Ui 'Schema version' | Out-Null
Assert-SingleCatalog $appPid (Split-Path $remote[$catalogs[1]] -Leaf)

Write-Host "5/8 VIEW arriving during a copy is queued, not lost"
Start-View $remote[$catalogs[2]] -CopyDelayMs 2000
Wait-Ui 'Copy & open' | Out-Null
Tap-Text 'Copy & open'
Start-View $remote[$catalogs[1]]
Wait-Log 'Queued ACTION_VIEW during copy'
Wait-Ui 'Schema version' | Out-Null
Assert-SingleCatalog $appPid (Split-Path $remote[$catalogs[1]] -Leaf)
$target = if ($Serial) { @("-s", $Serial) } else { @() }
$command = $target + @("shell", "run-as", $Pkg, "ls", "files/catalogs")
$left = (& $Adb $command 2>$null)
if ($left) { throw "Unused copy remained after queued VIEW: $left" }

Write-Host "6/8 RW private copy is removed after Back"
Start-View $remote[$catalogs[2]]
Wait-Ui 'Copy & open' | Out-Null
Tap-Text 'Copy & open'
Wait-Ui 'Open \(private copy\)' | Out-Null
$appPid = Get-AppPid
Assert-SingleCatalog $appPid 'private-copy-'
Invoke-Adb @("shell", "input", "keyevent", "4") | Out-Null
Wait-NoCatalog $appPid
$target = if ($Serial) { @("-s", $Serial) } else { @() }
$command = $target + @("shell", "run-as", $Pkg, "ls", "files/catalogs")
$left = (& $Adb $command 2>$null)
if ($left) { throw "Private copy files remained: $left" }

Write-Host "7/8 Recent catalogs is below the primary controls"
Invoke-Adb @(
    "shell", "am", "start", "-n", "$Pkg/.MainActivity",
    "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER"
) | Out-Null
$xml = Wait-Ui 'Recent catalogs'
$open = [regex]::Match($xml, 'text="Open"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
$recent = [regex]::Match($xml, 'text="Recent catalogs"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
if (-not $open.Success -or -not $recent.Success) { throw "Could not locate open/recent controls." }
if ([int]$recent.Groups[2].Value -lt [int]$open.Groups[4].Value) {
    throw "Recent catalogs still moves the primary controls."
}

Write-Host "8/8 Tablet viewport: browse, search, long-press volume details"
# 1600x2560 at density 420 is 610x975dp (tablet portrait, non-compact);
# 2560x1200 is 975x457dp (tablet compact landscape). The finally block
# restores the display size even when a check fails mid-stage.
try {
    Invoke-Adb @("shell", "wm", "size", "1600x2560") | Out-Null
    Start-Sleep -Seconds 2
    Start-View $remote[$catalogs[0]]
    Wait-Ui 'Schema version' | Out-Null
    Assert-SingleCatalog (Get-AppPid) (Split-Path $remote[$catalogs[0]] -Leaf)
    $xml = Wait-Ui 'Select a volume'
    if ($xml -notmatch 'text="Path"') { throw "Tablet master pane tabs missing." }
    Tap-Text 'MOT_1_1'
    Wait-Ui 'RECYCLE' | Out-Null
    Tap-Text 'Search'
    Wait-Ui 'File name contains' | Out-Null
    Invoke-Adb @("shell", "input", "keyevent", "4") | Out-Null
    Wait-Ui 'RECYCLE' | Out-Null
    Tap-Text 'Volumes'
    Wait-Ui 'WDE_4-1' | Out-Null
    Hold-Text 'MOT_1_1'
    Wait-Ui 'cataloged' | Out-Null
    Invoke-Adb @("shell", "input", "keyevent", "4") | Out-Null
    Wait-Ui 'RECYCLE' | Out-Null
    Invoke-Adb @("shell", "wm", "size", "2560x1200") | Out-Null
    Start-Sleep -Seconds 2
    $xml = Dump-Ui
    if ($xml -notmatch 'text="Path"') { throw "Compact-landscape tablet layout missing." }
}
finally {
    Invoke-Adb @("shell", "wm", "size", "reset") | Out-Null
    Start-Sleep -Seconds 1
}

foreach ($local in $catalogs) { Assert-Md5 $local $remote[$local] }
$errors = (Invoke-Adb @("logcat", "-d", "-b", "main", "-s", "AndroidRuntime", "VVVdroid", "libc")).Lines |
    Where-Object { $_ -match 'FATAL|signal [0-9]+|Could not close catalog' }
if ($errors) { throw "Crash/close error in logcat: $($errors -join '; ')" }
Write-Host "Lifecycle regression test passed; all catalog MD5s unchanged."
