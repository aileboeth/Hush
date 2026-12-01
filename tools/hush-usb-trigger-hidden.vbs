' Silent launcher for hush-usb-recover.ps1 so Task Scheduler triggers with zero console flash.
Option Explicit
Dim shell, args, i, cmd, rc
Set shell = CreateObject("WScript.Shell")
cmd = "powershell.exe -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden"
Set args = WScript.Arguments
For i = 0 To args.Count - 1
    cmd = cmd & " " & """" & Replace(args(i), """", """""") & """"
Next
rc = shell.Run(cmd, 0, True)
WScript.Quit rc
