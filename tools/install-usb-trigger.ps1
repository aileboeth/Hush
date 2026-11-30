<#
.SYNOPSIS
    Registers or removes a zero-resident Windows Task Scheduler Event Trigger for Hush USB auto-recovery.

.DESCRIPTION
    Subscribes to Windows native `Microsoft-Windows-Kernel-PnP/Configuration` Event ID 410
    (filtered strictly to WinUSB / Android ADB interface arrivals). No script stays in memory
    between USB plug-in / USB tethering (`rndis,adb`) transitions.

.EXAMPLE
    .\install-usb-trigger.ps1
    .\install-usb-trigger.ps1 -Serial <YOUR_DEVICE_SERIAL> -StopAdbServerAfter
    .\install-usb-trigger.ps1 -Uninstall
#>
[CmdletBinding()]
param(
    [string]$TaskName = "Hush USB Auto Recover",
    [string]$Serial = "",
    [string]$AdbPath = "",
    [switch]$StopAdbServerAfter,
    [switch]$Force,
    [switch]$Uninstall
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

if ($Uninstall) {
    $null = & schtasks.exe /Delete /TN $TaskName /F 2>&1
    if ($LASTEXITCODE -eq 0) {
        Write-Host "Removed scheduled task '$TaskName'."
    } else {
        Write-Host "Scheduled task '$TaskName' was not found (nothing to remove)."
    }
    exit 0
}

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$recoverScript = Join-Path $scriptDir "hush-usb-recover.ps1"
$vbsWrapper = Join-Path $scriptDir "hush-usb-trigger-hidden.vbs"

if (-not (Test-Path -LiteralPath $recoverScript) -or -not (Test-Path -LiteralPath $vbsWrapper)) {
    throw "Missing hush-usb-recover.ps1 or hush-usb-trigger-hidden.vbs in $scriptDir"
}

$argParts = @(
    """$vbsWrapper""",
    "-File",
    """$recoverScript"""
)
if ($Serial) {
    $argParts += @("-Serial", """$Serial""")
}
if ($AdbPath) {
    $argParts += @("-AdbPath", """$AdbPath""")
}
if ($StopAdbServerAfter) {
    $argParts += "-StopAdbServerAfter"
}
if ($Force) {
    $argParts += "-Force"
}

$escapedArgs = [System.Security.SecurityElement]::Escape(($argParts -join " "))
$userId = "$env:USERDOMAIN\$env:USERNAME"
$escapedUser = [System.Security.SecurityElement]::Escape($userId)

# Subscribes ONLY to WinUSB / Android ADB PnP device start events (Event ID 410).
$subscription = @"
<QueryList><Query Id="0" Path="Microsoft-Windows-Kernel-PnP/Configuration"><Select Path="Microsoft-Windows-Kernel-PnP/Configuration">*[System[Provider[@Name='Microsoft-Windows-Kernel-PnP'] and (EventID=410)] and EventData[(Data[@Name='ServiceName']='WINUSB') or (Data[@Name='ClassGuid']='{3f966bd9-fa04-4ec5-991c-d326973b5128}') or (Data[@Name='ClassGuid']='{88bae032-5a81-49f0-bc3d-a4ff138216d6}')]]</Select></Query></QueryList>
"@
$escapedSub = [System.Security.SecurityElement]::Escape($subscription.Trim())

$taskXml = @"
<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo>
    <Description>Zero-resident USB ADB auto-recover for Hush (triggers only when an Android ADB USB interface starts).</Description>
  </RegistrationInfo>
  <Triggers>
    <EventTrigger>
      <Enabled>true</Enabled>
      <Subscription>$escapedSub</Subscription>
    </EventTrigger>
  </Triggers>
  <Principals>
    <Principal id="Author">
      <UserId>$escapedUser</UserId>
      <LogonType>InteractiveToken</LogonType>
      <RunLevel>LeastPrivilege</RunLevel>
    </Principal>
  </Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <AllowHardTerminate>true</AllowHardTerminate>
    <StartWhenAvailable>false</StartWhenAvailable>
    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>
    <IdleSettings>
      <StopOnIdleEnd>false</StopOnIdleEnd>
      <RestartOnIdle>false</RestartOnIdle>
    </IdleSettings>
    <AllowStartOnDemand>true</AllowStartOnDemand>
    <Enabled>true</Enabled>
    <Hidden>true</Hidden>
    <RunOnlyIfIdle>false</RunOnlyIfIdle>
    <WakeToRun>false</WakeToRun>
    <ExecutionTimeLimit>PT1M</ExecutionTimeLimit>
    <Priority>7</Priority>
  </Settings>
  <Actions Context="Author">
    <Exec>
      <Command>wscript.exe</Command>
      <Arguments>$escapedArgs</Arguments>
    </Exec>
  </Actions>
</Task>
"@

$tmpXml = Join-Path $env:TEMP "hush-usb-trigger-task.xml"
try {
    [System.IO.File]::WriteAllText($tmpXml, $taskXml, [System.Text.Encoding]::Unicode)
    $out = & schtasks.exe /Create /TN $TaskName /XML $tmpXml /F 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "schtasks failed ($LASTEXITCODE): $out"
    }
    Write-Host "Installed zero-resident USB Event Trigger task '$TaskName'."
    Write-Host "Idle memory: 0 MB (triggers only on Android USB/ADB plug-in or rndis,adb switch)."
} finally {
    if (Test-Path -LiteralPath $tmpXml) {
        Remove-Item -LiteralPath $tmpXml -Force -ErrorAction SilentlyContinue
    }
}
