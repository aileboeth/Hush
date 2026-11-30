<#
.SYNOPSIS
    One-shot, zero-resident USB ADB auto-recover helper for Hush (com.aileboeth.hush).

.DESCRIPTION
    Designed to be triggered ONLY when Windows detects a USB ADB device arrival / USB tethering
    (rndis,adb) re-enumeration via Task Scheduler (Microsoft-Windows-Kernel-PnP/Configuration
    Event ID 410). Runs for ~1-2 seconds and exits immediately -> 0 MB resident memory when idle.

    For each authorized USB Android device with Hush installed:
      1. Checks if `hush_daemon` is already running; if so, leaves it untouched.
      2. Otherwise launches `hush_daemon` detached with a fresh 256-bit random token via stdin.
      3. Hands the bound loopback port + token to Hush's DUMP-protected `HushUsbAttachReceiver`.
#>
[CmdletBinding()]
param(
    [string]$AdbPath = "",
    [string]$Serial = "",
    [int]$DelayMs = 1500,
    [switch]$Force,
    [switch]$StopAdbServerAfter
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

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

# Single-instance guard so rapid multi-interface USB PnP events never double-launch
$mutexName = "Local\HushUsbAutoRecoverMutex"
$createdNew = $false
$mutex = New-Object System.Threading.Mutex($false, $mutexName, [ref]$createdNew)
$acquired = $false
try {
    try {
        $acquired = $mutex.WaitOne(0)
    } catch [System.Threading.AbandonedMutexException] {
        $acquired = $true
    }
    if (-not $acquired) {
        exit 0
    }

    $adb = Resolve-AdbPath $AdbPath
    if (-not $adb) {
        Write-Warning "adb.exe not found; pass -AdbPath or set ANDROID_HOME."
        exit 1
    }

    if ($DelayMs -gt 0) {
        Start-Sleep -Milliseconds $DelayMs
    }

    $devRes = Invoke-ProcessCapture -FilePath $adb -Arguments @("devices") -TimeoutMs 8000
    if ($devRes.ExitCode -ne 0) {
        exit 0
    }

    $targets = @()
    foreach ($line in ($devRes.StdOut -split "`r?`n")) {
        $trimmed = $line.Trim()
        if ($trimmed -match '^(\S+)\s+device$') {
            $id = $Matches[1]
            # Only act on physical USB devices (skip wireless ip:port endpoints)
            if ($id -notmatch ':\d+$') {
                if ([string]::IsNullOrWhiteSpace($Serial) -or $id -eq $Serial) {
                    $targets += $id
                }
            }
        }
    }

    if ($targets.Count -eq 0) {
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
        if ($launchRes.StdOut -match 'HUSH_NOT_INSTALLED' -or $launchRes.StdOut -match 'HUSH_ALREADY_RUNNING') {
            continue
        }
        if ($launchRes.StdOut -match 'HUSH_DAEMON_READY:(\d+)') {
            $port = [int]$Matches[1]
            if ($port -ge 1024 -and $port -le 65535) {
                [void](Invoke-ProcessCapture -FilePath $adb -Arguments @(
                    "-s", $dev, "shell", "am", "broadcast",
                    "-n", "$pkg/.HushUsbAttachReceiver",
                    "-a", "$pkg.ACTION_ATTACH_DAEMON",
                    "--ei", "port", "$port",
                    "--es", "token", $token,
                    "--ez", "force", $forceFlag
                ) -TimeoutMs 10000)
            }
        }
    }

    if ($StopAdbServerAfter) {
        [void](Invoke-ProcessCapture -FilePath $adb -Arguments @("kill-server") -TimeoutMs 5000)
    }
} finally {
    if ($acquired) {
        try { $mutex.ReleaseMutex() } catch {}
    }
    $mutex.Dispose()
}
