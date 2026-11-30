# Hush USB 插入 / USB 网络共享（`rndis,adb`）零常驻自动恢复工具

## 原理（0 MB 常驻内存）

当手机在纯 5G 流量下插线开启/切换 **USB 网络共享（`rndis,adb`）** 时，Android 会先将 `sys.usb.config` 置为 `none`，系统 `init` 随之执行 `stop adbd` 并清理整个 `adbd` cgroup（导致运行于其中的 `hush_daemon` 退出）。

本工具**不常驻后台、不轮询检测、空闲时内存占用 0 MB**：
1. 通过 Windows 原生「计划任务事件触发器」订阅 `Microsoft-Windows-Kernel-PnP/Configuration` 的 **Event ID `410`**，且 XPath 仅精确匹配 Android ADB / `WINUSB` 设备启动事件。
2. 仅当手机插上 USB 或切换 `rndis,adb` 重新枚举 ADB 接口时，Windows 瞬时无黑框拉起 `hush-usb-recover.ps1`：
   - 若 `hush_daemon` 已在运行，直接跳过并退出；
   - 若已退出，自动生成 256-bit 随机令牌、无 PTY 脱离启动 `hush_daemon`，并通过受 `android.permission.DUMP` 权限保护的显式广播 `com.aileboeth.hush.ACTION_ATTACH_DAEMON` 让 Hush 静默接管；
   - 全程约 1～2 秒，执行完毕立刻退出，内存归零。

## 使用方法

### 1. 注册 Windows 事件触发器（推荐指定主力机序列号）

```powershell
# 通用注册（仅对已安装 Hush 的 USB 设备生效）
powershell -ExecutionPolicy Bypass -File .\tools\install-usb-trigger.ps1

# 推荐：仅绑定指定主力机，并在拉起后顺手结束 adb.exe 进程（连 adb 也不驻留）
powershell -ExecutionPolicy Bypass -File .\tools\install-usb-trigger.ps1 -Serial <你的设备序列号> -StopAdbServerAfter
```

### 2. 手动执行一次测试

```powershell
powershell -ExecutionPolicy Bypass -File .\tools\hush-usb-recover.ps1 -DelayMs 0
```

### 3. 一键卸载计划任务

```powershell
powershell -ExecutionPolicy Bypass -File .\tools\install-usb-trigger.ps1 -Uninstall
```

## 安全说明

- 广播接收器 `HushUsbAttachReceiver` 声明了 `android:permission="android.permission.DUMP"`，普通第三方 App 无权发送，仅 `adb shell`（`uid=2000`）与系统进程可调用。
- 若你在 Hush 内主动点击过「停止守护」，默认尊重手动停止状态不会强行拉回（如需强制恢复可传 `-Force`）。
