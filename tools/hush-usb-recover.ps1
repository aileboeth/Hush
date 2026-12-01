<#
.SYNOPSIS
    One-shot, zero-resident USB ADB auto-recover helper for Hush (com.aileboeth.hush).

.DESCRIPTION
    Designed to be triggered ONLY on Windows native USB/RNDIS/MTP/PnP events via Task Scheduler.
    Runs for ~0.1-2 seconds and exits immediately -> 0 MB resident memory when idle.

    Fast path on non-Android events (e.g. onboard Ethernet, Bluetooth sleep/wake, USB unplug):
      - Checks `pnputil /enum-devices /connected /ids` (~75 ms) for the universal USB ADB
        interface descriptor (`Class_ff&SubClass_42&Prot_01`).
      - Exits immediately without ever starting `adb.exe` if no USB ADB device is connected.

    For each authorized physical USB Android device with Hush installed:
      1. Polls briefly if `adbd` is still finishing a USB mode transition (`rndis,adb` / `offline`).
      2. Checks if `hush_daemon` is already running; if so, leaves it untouched.
      3. Otherwise launches `hush_daemon` detached with a fresh 256-bit random token via stdin.
      4. Hands the bound loopback port + token to Hush's DUMP-protected `HushUsbAttachReceiver`.
#>
[CmdletBinding()]
param(
    [string]$AdbPath = "",
    [string]$Serial = "",
    [int]$DelayMs = 0,
    [int]$MaxWaitAdbMs = 6000,
    [switch]$Force,
    [switch]$StopAdbServerAfter,
    [switch]$SkipPnpPrecheck
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$script:LogPath = Join-Path $env:LOCALAPPDATA "Hush\usb-recover.log"
$script:StampPath = Join-Path $env:LOCALAPPDATA "Hush\.last-usb-check"

function Write-HushLog([string]$Message) {
    try {
        $dir = Split-Path -Parent $script:LogPath
        if (-not (Test-Path -LiteralPath $dir)) {
            [void](New-Item -ItemType Directory -Path $dir -Force)
        }
        $ts = (Get-Date).ToString("yyyy-MM-dd HH:mm:ss.fff")
        $line = "[$ts] $Message"
        $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
        [System.IO.File]::AppendAllText($script:LogPath, $line + [Environment]::NewLine, $utf8NoBom)

        $all = [System.IO.File]::ReadAllLines($script:LogPath, $utf8NoBom)
        if ($all.Length -gt 250) {
            $trimmed = $all[($all.Length - 200)..($all.Length - 1)]
            [System.IO.File]::WriteAllLines($script:LogPath, $trimmed, $utf8NoBom)
        }
    } catch {
        # Never fail recovery because of diagnostics logging
    }
}

function Resolve-AdbPath([string]$ExplicitPath) {
    if ($ExplicitPath -and (Test-Path -LiteralPath $ExplicitPath)) {
        return $ExplicitPath
    }
    $candidates = @()
    if ($env:ANDROID_HOME) {
        $candidates += (Join-Path $env:ANDROID_HOME "platform-tools\adb.exe")
    }
    if ($env:ANDROID_SDK_ROOT) {
        $candidates += (Join-Path $env:ANDROID_SDK_ROOT "platform-tools\adb.exe")
    }
    $candidates += "D:\Development\android-sdk\platform-tools\adb.exe"
    $candidates += (Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe")
    foreach ($c in $candidates) {
        if ($c -and (Test-Path -LiteralPath $c)) {
            return $c
        }
    }
    $cmd = Get-Command adb.exe -ErrorAction SilentlyContinue
    if ($cmd) {
        return $cmd.Source
    }
    return $null
}

function Invoke-ProcessCapture {
    param(
        [string]$FilePath,
        [string[]]$Arguments,
        [string]$StdInText = $null,
        [int]$TimeoutMs = 15000
    )
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $FilePath
    $psi.Arguments = ($Arguments -join " ")
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.RedirectStandardInput = ($null -ne $StdInText)
    $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
    $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8

    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $psi
    [void]$proc.Start()

    $outTask = $proc.StandardOutput.ReadToEndAsync()
    $errTask = $proc.StandardError.ReadToEndAsync()

    if ($null -ne $StdInText) {
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($StdInText)
        $proc.StandardInput.BaseStream.Write($bytes, 0, $bytes.Length)
        $proc.StandardInput.BaseStream.Flush()
        $proc.StandardInput.Close()
    }

    if (-not $proc.WaitForExit($TimeoutMs)) {
        try { $proc.Kill() } catch {}
        return [PSCustomObject]@{ ExitCode = -1; StdOut = ""; StdErr = "Timed out after ${TimeoutMs}ms" }
    }
    return [PSCustomObject]@{
        ExitCode = $proc.ExitCode
        StdOut   = $outTask.GetAwaiter().GetResult()
        StdErr   = $errTask.GetAwaiter().GetResult()
    }
}

function Get-ConnectedUsbAdbSignature {
    $pnputil = Join-Path $env:SystemRoot "System32\pnputil.exe"
    if (-not (Test-Path -LiteralPath $pnputil)) {
        return "PNPUTIL_UNAVAILABLE"
    }
    $res = Invoke-ProcessCapture -FilePath $pnputil -Arguments @("/enum-devices", "/connected", "/ids") -TimeoutMs 5000
    if ($res.ExitCode -ne 0) {
        return "PNPUTIL_UNAVAILABLE"
    }
    # Universal USB ADB interface descriptor across all Android OEMs (Class 0xFF, SubClass 0x42, Protocol 0x01)
    $ids = New-Object System.Collections.Generic.List[string]
    $currentInstance = $null
    $matchedCurrent = $false
    foreach ($line in ($res.StdOut -split "`r?`n")) {
        if ($line -match '^\s*Instance ID:\s*(.+)$') {
            if ($matchedCurrent -and $currentInstance) {
                $ids.Add($currentInstance)
            }
            $currentInstance = $Matches[1].Trim()
            $matchedCurrent = $false
        } elseif ($line -imatch 'Class_ff&SubClass_42&Prot_01') {
            $matchedCurrent = $true
        }
    }
    if ($matchedCurrent -and $currentInstance) {
        $ids.Add($currentInstance)
    }
    if ($ids.Count -eq 0) {
        return $null
    }
    return (($ids | Sort-Object -Unique) -join ";")
}

function Test-ConnectedUsbAdbDevice {
    return ($null -ne (Get-ConnectedUsbAdbSignature))
}

function Test-RecentDuplicateCheck([string]$Signature, [int]$WindowSec = 8) {
    if ([string]::IsNullOrWhiteSpace($Signature) -or $Signature -eq "PNPUTIL_UNAVAILABLE") {
        return $false
    }
    try {
        if (-not (Test-Path -LiteralPath $script:StampPath)) { return $false }
        $raw = [System.IO.File]::ReadAllText($script:StampPath, [System.Text.Encoding]::UTF8).Trim()
        $parts = $raw -split '\|', 2
        if ($parts.Length -ne 2) { return $false }
        $prevTicks = [long]$parts[0]
        $prevSig = $parts[1]
        if ($prevSig -ne $Signature) { return $false }
        $elapsed = ([DateTime]::UtcNow - [DateTime]::FromBinary($prevTicks)).TotalSeconds
        return ($elapsed -ge 0 -and $elapsed -lt $WindowSec)
    } catch {
        return $false
    }
}

function Save-CheckStamp([string]$Signature) {
    if ([string]::IsNullOrWhiteSpace($Signature) -or $Signature -eq "PNPUTIL_UNAVAILABLE") { return }
    try {
        $dir = Split-Path -Parent $script:StampPath
        if (-not (Test-Path -LiteralPath $dir)) {
            [void](New-Item -ItemType Directory -Path $dir -Force)
        }
        $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
        [System.IO.File]::WriteAllText($script:StampPath, "$([DateTime]::UtcNow.ToBinary())|$Signature", $utf8NoBom)
    } catch {}
}

function New-RandomHexToken {
    $bytes = New-Object byte[] 32
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($bytes)
    } finally {
        $rng.Dispose()
    }
    return ([BitConverter]::ToString($bytes) -replace "-", "").ToLowerInvariant()
}

function Get-PhysicalUsbAdbDevices([string]$AdbExe, [string]$FilterSerial) {
    $res = Invoke-ProcessCapture -FilePath $AdbExe -Arguments @("devices") -TimeoutMs 8000
    $online = @()
    $pending = @()
    $unauthorized = @()
    if ($res.ExitCode -ne 0) {
        return [PSCustomObject]@{
            ExitCode     = $res.ExitCode
            Online       = $online
            Pending      = $pending
            Unauthorized = $unauthorized
            Raw          = ($res.StdOut + " " + $res.StdErr).Trim()
        }
    }

    foreach ($line in ($res.StdOut -split "`r?`n")) {
        $trimmed = $line.Trim()
        if ($trimmed -match '^(\S+)\s+(\S+)$') {
            $id = $Matches[1]
            $state = $Matches[2]
            if ($id -eq "List" -or $id -match ':\d+$') {
                continue
            }
            if (-not [string]::IsNullOrWhiteSpace($FilterSerial) -and $id -ne $FilterSerial) {
                continue
            }
            switch ($state) {
                "device"       { $online += $id }
                "unauthorized" { $unauthorized += $id }
                default        { $pending += "${id}:${state}" }
            }
        }
    }

    return [PSCustomObject]@{
        ExitCode     = 0
        Online       = $online
        Pending      = $pending
        Unauthorized = $unauthorized
        Raw          = ""
    }
}

# Serialize concurrent triggers (e.g. fast USB plug-in -> rndis,adb switch) instead of dropping the second event
$mutexName = "Local\HushUsbAutoRecoverMutex"
$createdNew = $false
$mutex = New-Object System.Threading.Mutex($false, $mutexName, [ref]$createdNew)
$acquired = $false
$adb = $null
$adbWasUsed = $false

try {
    try {
        $acquired = $mutex.WaitOne(15000)
    } catch [System.Threading.AbandonedMutexException] {
        $acquired = $true
    }
    if (-not $acquired) {
        Write-HushLog "skip: timed out waiting for mutex"
        exit 0
    }

    $pnpSig = $null
    if (-not $SkipPnpPrecheck) {
        $pnpSig = Get-ConnectedUsbAdbSignature
        if ($null -eq $pnpSig) {
            Write-HushLog "skip: no connected USB ADB interface (Class_ff&SubClass_42&Prot_01)"
            exit 0
        }
        if (-not $Force -and (Test-RecentDuplicateCheck -Signature $pnpSig -WindowSec 8)) {
            Write-HushLog "skip: duplicate trigger within 8s for same interface ($pnpSig)"
            exit 0
        }
    }

    if ($DelayMs -gt 0) {
        Start-Sleep -Milliseconds $DelayMs
    }

    $adb = Resolve-AdbPath $AdbPath
    if (-not $adb) {
        Write-HushLog "error: adb.exe not found"
        Write-Warning "adb.exe not found; pass -AdbPath or set ANDROID_HOME."
        exit 1
    }

    $targets = @()
    $deadline = (Get-Date).AddMilliseconds([Math]::Max(0, $MaxWaitAdbMs))
    $lastStateNote = "none"

    while ($true) {
        $adbWasUsed = $true
        $scan = Get-PhysicalUsbAdbDevices -AdbExe $adb -FilterSerial $Serial
        if ($scan.Online.Count -gt 0) {
            $targets = $scan.Online
            break
        }
        if ($scan.Unauthorized.Count -gt 0) {
            $lastStateNote = "unauthorized=(" + ($scan.Unauthorized -join ",") + ")"
            break
        }
        if ($scan.Pending.Count -gt 0) {
            $lastStateNote = "pending=(" + ($scan.Pending -join ",") + ")"
        } elseif ($scan.ExitCode -ne 0) {
            $lastStateNote = "adb-exit=$($scan.ExitCode)"
        } else {
            $lastStateNote = "no-usb-adb-device"
        }

        if ((Get-Date) -ge $deadline) {
            break
        }
        if (-not $SkipPnpPrecheck -and -not (Test-ConnectedUsbAdbDevice)) {
            $lastStateNote = "disconnected-while-waiting"
            break
        }
        Start-Sleep -Milliseconds 1000
    }

    if ($targets.Count -eq 0) {
        Write-HushLog "skip: no online physical USB ADB target ($lastStateNote)"
        exit 0
    }

    $pkg = "com.aileboeth.hush"
    $forceFlag = if ($Force) { "true" } else { "false" }

    foreach ($dev in $targets) {
        $token = New-RandomHexToken
        $shLines = @(
            "APK=`$(pm path $pkg 2>/dev/null | head -n1 | cut -d: -f2)"
            "[ -z `"`$APK`" ] && { echo 'HUSH_NOT_INSTALLED'; exit 0; }"
            "if ps -A -o NAME,ARGS 2>/dev/null | grep -q '[h]ush_daemon'; then"
            "  echo 'HUSH_ALREADY_RUNNING'"
            "  exit 0"
            "fi"
            "VC=`$(dumpsys package $pkg 2>/dev/null | grep 'versionCode=' | head -n1 | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p')"
            "[ -z `"`$VC`" ] && VC=1"
            "OUT=`"/data/local/tmp/hush_boot_`$`$.out`""
            "TOK=`"/data/local/tmp/hush_tok_`$`$`""
            "rm -f `"`$OUT`" `"`$TOK`""
            "umask 077"
            "printf '%s\n' '$token' >`"`$TOK`""
            "trap '' HUP"
            "CLASSPATH=`"`$APK`" nohup setsid -d /system/bin/app_process64 /system/bin --nice-name=hush_daemon com.aileboeth.hush.daemon.DaemonMain --port=0 --version=`"`$VC`" --token-stdin <`"`$TOK`" >`"`$OUT`" 2>&1 &"
            "i=0"
            "while [ `$i -lt 50 ]; do"
            "  if grep -q '[H]USH_DAEMON_READY:' `"`$OUT`" 2>/dev/null; then"
            "    cat `"`$OUT`""
            "    rm -f `"`$OUT`" `"`$TOK`""
            "    exit 0"
            "  fi"
            "  sleep 0.2"
            "  i=`$((i + 1))"
            "done"
            "cat `"`$OUT`" 2>/dev/null"
            "rm -f `"`$OUT`" `"`$TOK`""
            "exit 11"
        )
        $shPayload = ($shLines -join "`n") + "`n"

        $launchRes = Invoke-ProcessCapture -FilePath $adb -Arguments @("-s", $dev, "shell", "sh", "-s") -StdInText $shPayload -TimeoutMs 15000
        if ($launchRes.StdOut -match 'HUSH_NOT_INSTALLED') {
            Write-HushLog "dev=${dev}: hush not installed"
            continue
        }
        if ($launchRes.StdOut -match 'HUSH_ALREADY_RUNNING') {
            Save-CheckStamp $pnpSig
            Write-HushLog "dev=${dev}: daemon already running"
            continue
        }
        if ($launchRes.StdOut -match 'HUSH_DAEMON_READY:(\d+)') {
            $port = [int]$Matches[1]
            if ($port -ge 1024 -and $port -le 65535) {
                # 0x10000020 = FLAG_RECEIVER_FOREGROUND | FLAG_INCLUDE_STOPPED_PACKAGES
                $bcRes = Invoke-ProcessCapture -FilePath $adb -Arguments @(
                    "-s", $dev, "shell", "am", "broadcast",
                    "-f", "0x10000020",
                    "-n", "$pkg/.HushUsbAttachReceiver",
                    "-a", "$pkg.ACTION_ATTACH_DAEMON",
                    "--ei", "port", "$port",
                    "--es", "token", $token,
                    "--ez", "force", $forceFlag
                ) -TimeoutMs 10000
                $bcOut = ($bcRes.StdOut -replace '\r?\n', ' ').Trim()
                if ($bcOut.Length -gt 120) { $bcOut = $bcOut.Substring(0, 120) }
                Save-CheckStamp $pnpSig
                Write-HushLog "dev=${dev}: launched port=${port} force=${forceFlag} broadcastExit=$($bcRes.ExitCode) out='$bcOut'"
            }
        } else {
            $errSnippet = (($launchRes.StdOut + " " + $launchRes.StdErr) -replace '\r?\n', ' ').Trim()
            if ($errSnippet.Length -gt 180) { $errSnippet = $errSnippet.Substring(0, 180) }
            Write-HushLog "dev=${dev}: launch failed exit=$($launchRes.ExitCode) out='$errSnippet'"
        }
    }
} catch {
    Write-HushLog "error: $($_.Exception.Message)"
    throw
} finally {
    if ($StopAdbServerAfter -and $adbWasUsed -and $adb) {
        try {
            [void](Invoke-ProcessCapture -FilePath $adb -Arguments @("kill-server") -TimeoutMs 5000)
        } catch {}
    }
    if ($acquired) {
        try { $mutex.ReleaseMutex() } catch {}
    }
    $mutex.Dispose()
}
