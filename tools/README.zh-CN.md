# Hush USB 插入 / USB 网络共享（`rndis,adb`）零常驻自动恢复工具

## 原理（0 MB 常驻内存）

当手机在纯 5G 流量下插线开启/切换 **USB 网络共享（`rndis,adb`）** 或重启时，Android 会重启 `adbd` 并清理整个 `adbd` cgroup（导致运行于其中的 `hush_daemon` 退出）。

本工具**不常驻后台、不轮询检测、空闲时内存占用 0 MB**：
1. **标准用户零权限方案**（默认）：通过 Windows 计划任务单个 `<EventTrigger>` 订阅统一 5 路系统事件（覆盖 USB 网络共享 `Wcmsvc 1009`、MTP `WPD 1000`、虚拟光驱 `Kernel-Cache 101`、USB 复合模式切换 `Kernel-PnP 1010`、首次装驱动 `Kernel-PnP 410`）。
2. **全模式覆盖方案（推荐，`-EnableWmiTrigger`）**：在计划任务基础上额外注册一条原生 **WMI 永久事件订阅**（`root\subscription` 下的 `Win32_DeviceChangeEvent`，挂载于系统原本就在运行的 `Winmgmt` 服务内，**0 额外进程、几乎 0 KB 内存**），连重启后只暴露纯 WinUSB 的 `PID_6001`（无 MTP/无光驱/无 RNDIS）也能 100% 自动触发。
3. 触发后无黑框运行 `hush-usb-recover.ps1`：
   - 先在 ~75 ms 内用 `pnputil` 校验当前是否连接了通用 USB ADB 接口（`Class_ff&SubClass_42&Prot_01`），非 Android 设备事件**立即退出且不启动 `adb.exe`**；同接口 8 秒内重复事件自动去重（切换 `rndis,adb` 换 PID 时不去重）；
   - 检测到物理 USB ADB 设备后，等待 `adbd` 就绪并检查 `hush_daemon`：已在运行则跳过；已退出则生成 256-bit 随机令牌、无 PTY 脱离拉起 `hush_daemon`，并通过受 `android.permission.DUMP` 权限保护的显式前台广播 `com.aileboeth.hush.ACTION_ATTACH_DAEMON` 让 Hush 静默接管；
   - 若指定 `-StopAdbServerAfter`，无论本次是否需要拉起，退出前都会在 `finally` 中结束 `adb.exe`，确保 0 驻留。

## 使用方法

### 1. 注册 Windows 自动触发（推荐管理员模式加 `-EnableWmiTrigger`）

```powershell
# 推荐（以管理员身份运行 PowerShell，一次注册永久生效，连纯 ADB PID_6001 重启也 100% 触发）
powershell -ExecutionPolicy Bypass -File .\tools\install-usb-trigger.ps1 -EnableWmiTrigger -StopAdbServerAfter

# 免管理员方案（覆盖 MTP / USB 网络共享 rndis,adb / 首次插线）
powershell -ExecutionPolicy Bypass -File .\tools\install-usb-trigger.ps1 -StopAdbServerAfter
```

### 2. 手动执行一次测试与查看日志

```powershell
powershell -ExecutionPolicy Bypass -File .\tools\hush-usb-recover.ps1 -DelayMs 0
Get-Content "$env:LOCALAPPDATA\Hush\usb-recover.log" -Tail 20
```

### 3. 一键卸载

```powershell
# 若装过 -EnableWmiTrigger，请以管理员身份运行以一并清除 WMI 订阅
powershell -ExecutionPolicy Bypass -File .\tools\install-usb-trigger.ps1 -Uninstall
```

## 安全说明

- 广播接收器 `HushUsbAttachReceiver` 声明了 `android:permission="android.permission.DUMP"`，普通第三方 App 无权发送，仅 `adb shell`（`uid=2000`）与系统进程可调用。
- 若你在 Hush 内主动点击过「停止守护」，默认尊重手动停止状态不会强行拉回（如需强制恢复可传 `-Force`）。
