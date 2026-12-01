<#
.SYNOPSIS
    Registers or removes a zero-resident Windows USB auto-recovery trigger for Hush.

.DESCRIPTION
    Two zero-resident (0 MB idle RAM, 0 polling) trigger tiers:
      1. Standard user (no UAC required): Windows Task Scheduler unified 5-channel EventTrigger
         covering USB tethering (`rndis,adb` / Wcmsvc 1009), MTP (WPD 1000), virtual CD-ROM
         (Kernel-Cache 101), USB composite mode switches (PnP 1010), and first-time WinUSB (PnP 410).
      2. Optional `-EnableWmiTrigger` (one-time UAC Administrator elevation): also registers a
         native WMI Permanent Event Subscription (`Win32_DeviceChangeEvent` in `root\subscription`)
         hosted inside Windows's existing `Winmgmt` service (0 extra processes, ~0 KB RAM).
         Catches 100% of USB arrivals INCLUDING pure WinUSB ADB (`PID_6001`) on already-installed
         ports after reboots, by invoking `schtasks.exe /Run /TN "<TaskName>"`.

    Non-Android device events exit in ~75 ms via `pnputil` without ever starting `adb.exe`.

.EXAMPLE
    .\install-usb-trigger.ps1 -StopAdbServerAfter
    .\install-usb-trigger.ps1 -EnableWmiTrigger -StopAdbServerAfter
    .\install-usb-trigger.ps1 -Uninstall
#>
[CmdletBinding()]
param(
    [string]$TaskName = "Hush USB Auto Recover",
    [string]$Serial = "",
    [string]$AdbPath = "",
    [switch]$StopAdbServerAfter,
    [switch]$Force,
    [switch]$EnableWmiTrigger,
    [switch]$Uninstall
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$wmiFilterName = "HushUsbDeviceChangeFilter"
$wmiConsumerName = "HushUsbDeviceChangeConsumer"

function Test-IsAdmin {
    $id = [Security.Principal.WindowsIdentity]::GetCurrent()
    $p = New-Object Security.Principal.WindowsPrincipal($id)
    return $p.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
}

function Remove-WmiUsbSubscription {
    if (-not (Test-IsAdmin)) {
        return $false
    }
    $removedAny = $false
    try {
        $bindings = @(Get-CimInstance -Namespace root\subscription -ClassName __FilterToConsumerBinding -ErrorAction SilentlyContinue |
            Where-Object { $_.Filter -like "*$wmiFilterName*" -or $_.Consumer -like "*$wmiConsumerName*" })
        foreach ($b in $bindings) {
            Remove-CimInstance -InputObject $b -ErrorAction SilentlyContinue
            $removedAny = $true
        }
        $consumers = @(Get-CimInstance -Namespace root\subscription -ClassName CommandLineEventConsumer -Filter "Name='$wmiConsumerName'" -ErrorAction SilentlyContinue)
        foreach ($c in $consumers) {
            Remove-CimInstance -InputObject $c -ErrorAction SilentlyContinue
            $removedAny = $true
        }
        $filters = @(Get-CimInstance -Namespace root\subscription -ClassName __EventFilter -Filter "Name='$wmiFilterName'" -ErrorAction SilentlyContinue)
        foreach ($f in $filters) {
            Remove-CimInstance -InputObject $f -ErrorAction SilentlyContinue
            $removedAny = $true
        }
    } catch {
        Write-Warning "Failed removing WMI subscription: $($_.Exception.Message)"
    }
    return $removedAny
}

function Install-WmiUsbSubscription([string]$TargetTaskName) {
    if (-not (Test-IsAdmin)) {
        throw "-EnableWmiTrigger requires running PowerShell as Administrator (one-time registration in root\subscription)."
    }
    [void](Remove-WmiUsbSubscription)

    $filter = New-CimInstance -Namespace root\subscription -ClassName __EventFilter -Property @{
        Name           = $wmiFilterName
        EventNamespace = "root\cimv2"
        QueryLanguage  = "WQL"
        Query          = "SELECT * FROM Win32_DeviceChangeEvent WHERE EventType = 1 OR EventType = 2"
    }

    $schtasksExe = Join-Path $env:SystemRoot "System32\schtasks.exe"
    $cmdLine = "`"$schtasksExe`" /Run /TN `"$TargetTaskName`""
    $consumer = New-CimInstance -Namespace root\subscription -ClassName CommandLineEventConsumer -Property @{
        Name                = $wmiConsumerName
        ExecutablePath      = $schtasksExe
        CommandLineTemplate = $cmdLine
    }

    [void](New-CimInstance -Namespace root\subscription -ClassName __FilterToConsumerBinding -Property @{
        Filter   = [Microsoft.Management.Infrastructure.CimInstance]$filter
        Consumer = [Microsoft.Management.Infrastructure.CimInstance]$consumer
    })
}

if ($Uninstall) {
    $null = & schtasks.exe /Delete /TN $TaskName /F 2>&1
    if ($LASTEXITCODE -eq 0) {
        Write-Host "Removed scheduled task '$TaskName'."
    } else {
        Write-Host "Scheduled task '$TaskName' was not found (nothing to remove)."
    }
    if (Test-IsAdmin) {
        if (Remove-WmiUsbSubscription) {
            Write-Host "Removed WMI Permanent Event Subscription '$wmiFilterName'."
        }
    } else {
        Write-Host "Note: If you previously installed -EnableWmiTrigger, re-run -Uninstall as Administrator to also remove the WMI subscription."
    }
    exit 0
}

if ($EnableWmiTrigger -and -not (Test-IsAdmin)) {
    throw "-EnableWmiTrigger requires Administrator privileges (one-time setup). Run this script from an elevated PowerShell window."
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
    """$recoverScript""",
    "-DelayMs",
    "1500"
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

# Unified 5-channel EventTrigger (always installed as standard-user baseline; also acts as backup when WMI is enabled).
$queryList = @(
    '<QueryList>'
    '  <Query Id="0" Path="Microsoft-Windows-Wcmsvc/Operational">'
    '    <Select Path="Microsoft-Windows-Wcmsvc/Operational">*[System[Provider[@Name=''Microsoft-Windows-Wcmsvc''] and (EventID=1009)] and EventData[Data[@Name=''MediaType'']=''1'']]</Select>'
    '  </Query>'
    '  <Query Id="1" Path="Microsoft-Windows-WPD-MTPClassDriver/Operational">'
    '    <Select Path="Microsoft-Windows-WPD-MTPClassDriver/Operational">*[System[Provider[@Name=''Microsoft-Windows-WPD-MTPClassDriver''] and (EventID=1000)]]</Select>'
    '  </Query>'
    '  <Query Id="2" Path="Microsoft-Windows-Kernel-Cache/Operational">'
    '    <Select Path="Microsoft-Windows-Kernel-Cache/Operational">*[System[Provider[@Name=''Microsoft-Windows-Kernel-Cache''] and (EventID=101)] and EventData[Data[@Name=''VolumeDeviceGuid'']=''{00000000-0000-0000-0000-000000000000}'']]</Select>'
    '  </Query>'
    '  <Query Id="3" Path="Microsoft-Windows-Kernel-PnP/Device Management">'
    '    <Select Path="Microsoft-Windows-Kernel-PnP/Device Management">*[System[Provider[@Name=''Microsoft-Windows-Kernel-PnP''] and (EventID=1010)] and EventData[Data[@Name=''DeviceCount''] &gt;= 2]]</Select>'
    '  </Query>'
    '  <Query Id="4" Path="Microsoft-Windows-Kernel-PnP/Configuration">'
    '    <Select Path="Microsoft-Windows-Kernel-PnP/Configuration">*[System[Provider[@Name=''Microsoft-Windows-Kernel-PnP''] and (EventID=410)] and EventData[(Data[@Name=''ServiceName'']=''WINUSB'') or (Data[@Name=''ClassGuid'']=''{3f966bd9-fa04-4ec5-991c-d326973b5128}'') or (Data[@Name=''ClassGuid'']=''{88bae032-5a81-49f0-bc3d-a4ff138216d6}'')]]</Select>'
    '  </Query>'
    '</QueryList>'
) -join ''
$escapedSub = [System.Security.SecurityElement]::Escape($queryList)

$taskXml = @"
<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo>
    <Description>Zero-resident USB ADB auto-recover for Hush (triggers on Android USB plug-in and USB tethering rndis,adb transitions).</Description>
  </RegistrationInfo>
  <Triggers>
    <EventTrigger>
      <Enabled>true</Enabled>
      <Subscription>$escapedSub</Subscription>
      <Delay>PT1S</Delay>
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
    <MultipleInstancesPolicy>Queue</MultipleInstancesPolicy>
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
    Write-Host "Installed zero-resident USB Event Trigger task '$TaskName' (unified 5-channel QueryList)."
    if ($EnableWmiTrigger) {
        Install-WmiUsbSubscription -TargetTaskName $TaskName
        Write-Host "Installed WMI Permanent Event Subscription '$wmiFilterName' (Win32_DeviceChangeEvent -> covers pure WinUSB PID_6001 as well)."
    }
    Write-Host "Idle memory: 0 MB. Diagnostics log: $env:LOCALAPPDATA\Hush\usb-recover.log"
} finally {
    if (Test-Path -LiteralPath $tmpXml) {
        Remove-Item -LiteralPath $tmpXml -Force -ErrorAction SilentlyContinue
    }
}
