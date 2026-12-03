package com.aileboeth.hush.bootstrap

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import com.aileboeth.hush.contract.BootstrapController
import com.aileboeth.hush.contract.BootstrapState
import com.aileboeth.hush.contract.HushLog
import com.aileboeth.hush.contract.HushProtocol
import com.aileboeth.hush.contract.SafetyGuardrails
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom

/**
 * Production implementation of [BootstrapController].
 * Handles mDNS discovery, TLS 1.3 + SPAKE2 pairing, launching `daemon-shell` via `app_process64`,
 * and providing a USB one-liner fallback.
 */
class WirelessBootstrapController(
    context: Context,
    private val versionCode: Int,
    private val onDaemonReady: suspend (port: Int, token: String) -> Result<Unit>,
    private val onVerifyDaemonAlive: suspend () -> Boolean = { true },
    private val onFastAttachDaemon: suspend (port: Int, token: String) -> Result<Unit> = onDaemonReady,
) : BootstrapController {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(BOOTSTRAP_PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val keyManager = AdbKeyManager(appContext)
    private val pairingClient = AdbPairingClient(keyManager)
    private val adbTlsClient = AdbTlsClient(keyManager)
    private val mdns = AdbMdnsDiscovery(appContext)

    private val manualPort = 38921
    private val manualToken: String = generateRandomHexToken()
    private var discoveryJob: Job? = null
    private val autoRecoverMutex = Mutex()

    @Volatile
    private var pairingNotificationActive: Boolean = false
    private var lastAlertedPairingPort: Int = -1

    private val _state = MutableStateFlow<BootstrapState>(BootstrapState.Idle)
    override val state: StateFlow<BootstrapState> = _state.asStateFlow()

    private val _hasPairedBefore = MutableStateFlow(keyManager.hasPairedBefore)
    override val hasPairedBefore: StateFlow<Boolean> = _hasPairedBefore.asStateFlow()

    override val usbFallbackCommand: String
        get() = "adb shell 'APK=\$(pm path ${SafetyGuardrails.SELF_PACKAGE} | head -n1 | cut -d: -f2); " +
            "trap \"\" HUP; CLASSPATH=\"\$APK\" nohup setsid -d /system/bin/app_process64 /system/bin --nice-name=hush_daemon " +
            "${HushProtocol.DAEMON_MAIN_CLASS} --port=$manualPort --version=$versionCode --token=$manualToken " +
            "</dev/null >/dev/null 2>&1 &'"

    val manualFallbackPort: Int get() = manualPort
    val manualFallbackToken: String get() = manualToken

    init {
        PairingNotificationReceiver.onPairCodeSubmitted = { code ->
            val ep = mdns.endpoints.value.pairing
            if (ep != null) {
                pairWithCode(ep.host, ep.port, code)
            } else {
                val msg = "未发现无线调试配对端口，请确认已点开「使用配对码配对设备」"
                _state.value = BootstrapState.Error(msg)
                // Re-post notification to clear Android's RemoteInput spinning indicator
                PairingNotificationReceiver.showPairingPrompt(
                    context = appContext,
                    title = "未发现配对服务",
                    subtitle = "$msg，可重试",
                    alertHeadsUp = true,
                )
            }
        }
    }

    override fun startDiscovery() {
        mdns.start()
        val initial = _state.value
        if (initial !is BootstrapState.Pairing && initial !is BootstrapState.Launching) {
            _state.value = BootstrapState.Discovering(
                pairingEndpoint = mdns.endpoints.value.pairing,
                connectEndpoint = mdns.endpoints.value.connect,
            )
        }
        discoveryJob?.cancel()
        discoveryJob = scope.launch {
            mdns.endpoints.collect { result ->
                val cur = _state.value
                if (cur is BootstrapState.Idle ||
                    cur is BootstrapState.Discovering ||
                    cur is BootstrapState.Error ||
                    cur is BootstrapState.Ready
                ) {
                    _state.value = BootstrapState.Discovering(
                        pairingEndpoint = result.pairing,
                        connectEndpoint = result.connect,
                    )
                }
                // Auto-popup heads-up notification the moment `_adb-tls-pairing._tcp` appears!
                val pairEp = result.pairing
                if (pairEp != null && pairEp.port != lastAlertedPairingPort &&
                    (pairingNotificationActive || !_hasPairedBefore.value)
                ) {
                    lastAlertedPairingPort = pairEp.port
                    pairingNotificationActive = true
                    PairingNotificationReceiver.showPairingPrompt(
                        context = appContext,
                        title = "已发现无线调试配对服务",
                        subtitle = "端口 ${pairEp.port} · 点「输入配对码」填入 6 位数字",
                        alertHeadsUp = true,
                    )
                }
            }
        }
    }

    override fun stopDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = null
        lastAlertedPairingPort = -1
        mdns.stop()
        if (_state.value is BootstrapState.Discovering) {
            _state.value = BootstrapState.Idle
        }
    }

    override fun showPairingNotification() {
        pairingNotificationActive = true
        val ep = mdns.endpoints.value.pairing
        val (title, subtitle) = if (ep != null) {
            lastAlertedPairingPort = ep.port
            "已发现无线调试配对服务" to "端口 ${ep.port} · 点「输入配对码」填入 6 位数字"
        } else {
            "Hush 等待无线调试配对" to "请切到无线调试 → 点「使用配对码配对设备」，出现后会自动提醒"
        }
        PairingNotificationReceiver.showPairingPrompt(
            context = appContext,
            title = title,
            subtitle = subtitle,
            alertHeadsUp = true,
        )
    }

    override fun dismissPairingNotification() {
        pairingNotificationActive = false
        lastAlertedPairingPort = -1
        PairingNotificationReceiver.dismiss(appContext)
    }

    override suspend fun pairWithCode(host: String, port: Int, pairingCode: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val resolvedHost = host.trim().ifBlank { mdns.endpoints.value.pairing?.host ?: "127.0.0.1" }
            _state.value = BootstrapState.Pairing(resolvedHost, port)
            var res = pairingClient.pair(resolvedHost, port, pairingCode)
            if (res.isFailure && resolvedHost != "127.0.0.1") {
                val fallback = pairingClient.pair("127.0.0.1", port, pairingCode)
                if (fallback.isSuccess) res = fallback
            }
            res.fold(
                onSuccess = {
                    HushLog.i("Bootstrap", "Wireless ADB paired successfully on $resolvedHost:$port")
                    _hasPairedBefore.value = true
                    _state.value = BootstrapState.Paired(resolvedHost)
                    pairingNotificationActive = false
                    lastAlertedPairingPort = -1
                    PairingNotificationReceiver.dismiss(appContext)
                    Result.success(Unit)
                },
                onFailure = { err ->
                    HushLog.w("Bootstrap", "Wireless ADB pairing failed on $resolvedHost:$port", err)
                    val errMsg = "配对失败：${err.message ?: "请检查配对码是否正确"}"
                    _state.value = BootstrapState.Error(errMsg, err.stackTraceToString())
                    PairingNotificationReceiver.showPairingPrompt(
                        context = appContext,
                        title = "Hush 配对未成功",
                        subtitle = "$errMsg，可重新输入",
                        alertHeadsUp = true,
                    )
                    Result.failure(err)
                },
            )
        }

    override suspend fun launchDaemon(host: String?, port: Int?): Result<Unit> =
        launchDaemonInternal(host = host, port = port, allowAutoDisableWifiAdb = true)

    private suspend fun launchDaemonInternal(
        host: String?,
        port: Int?,
        allowAutoDisableWifiAdb: Boolean,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            val targetHost = host?.trim()?.takeIf { it.isNotEmpty() }
                ?: mdns.endpoints.value.connect?.host
                ?: "127.0.0.1"
            val targetPort = port ?: mdns.endpoints.value.connect?.port
                ?: return@withContext Result.failure<Unit>(
                    IllegalStateException("未发现无线调试端口，请先开启无线调试或手动填写端口")
                ).also {
                    _state.value = BootstrapState.Error("未发现无线调试端口，请先开启无线调试")
                }

            _state.value = BootstrapState.Launching(targetHost, targetPort)

            val sessionToken = generateRandomHexToken()
            // Bulletproof detached launch over ADB `exec:` (no PTY):
            // 1. Read token from stdin, write to mode-0600 temp file (deleted right after boot) so token
            //    NEVER appears in `/proc/<pid>/cmdline` and no lingering subshell holds stdin/stdout pipes.
            // 2. Launch via `trap '' HUP` + `nohup setsid -d` so `SigIgn` permanently ignores SIGHUP,
            //    `tty=0`, new session (`SID = PGID = PID`), and `PPID` reparents to `init` (PID 1).
            // 3. Keep foreground shell polling `$OUT` until `HUSH_DAEMON_READY:<port>` appears, print it,
            //    clean up both temp files, and `exit 0` cleanly.
            val cmd = "read -r HUSH_TOK; " +
                "HUSH_TOK=\$(printf '%s' \"\$HUSH_TOK\" | tr -d '\\r'); " +
                "APK=\$(pm path ${SafetyGuardrails.SELF_PACKAGE} | head -n1 | cut -d: -f2); " +
                "OUT=\"/data/local/tmp/hush_boot_\$\$.out\"; " +
                "TOK=\"/data/local/tmp/hush_tok_\$\$\"; " +
                "rm -f \"\$OUT\" \"\$TOK\"; " +
                "umask 077; printf '%s\\n' \"\$HUSH_TOK\" >\"\$TOK\"; " +
                "trap '' HUP; " +
                "CLASSPATH=\"\$APK\" nohup setsid -d /system/bin/app_process64 /system/bin " +
                "--nice-name=hush_daemon ${HushProtocol.DAEMON_MAIN_CLASS} --port=0 --version=$versionCode --token-stdin " +
                "<\"\$TOK\" >\"\$OUT\" 2>&1 & " +
                "i=0; while [ \$i -lt 50 ]; do " +
                "if grep -q '[H]USH_DAEMON_READY:' \"\$OUT\" 2>/dev/null; then cat \"\$OUT\"; rm -f \"\$OUT\" \"\$TOK\"; exit 0; fi; " +
                "sleep 0.2; i=\$((i + 1)); done; " +
                "cat \"\$OUT\" 2>/dev/null; rm -f \"\$OUT\" \"\$TOK\""

            var shellRes = adbTlsClient.runShellAndWaitForPrefix(
                host = targetHost,
                port = targetPort,
                shellCommand = cmd,
                stdinLine = sessionToken,
                readyPrefix = HushProtocol.READY_PREFIX,
            )
            if (shellRes.isFailure && targetHost != "127.0.0.1") {
                val fallback = adbTlsClient.runShellAndWaitForPrefix(
                    host = "127.0.0.1",
                    port = targetPort,
                    shellCommand = cmd,
                    stdinLine = sessionToken,
                    readyPrefix = HushProtocol.READY_PREFIX,
                )
                if (fallback.isSuccess) shellRes = fallback
            }

            shellRes.fold(
                onSuccess = { output ->
                    val boundPort = parseReadyPort(output)
                        ?: return@withContext Result.failure<Unit>(
                            IllegalStateException("守护进程未返回监听端口：${output.trim().take(200)}")
                        ).also {
                            _state.value = BootstrapState.Error("守护进程启动异常", output.trim().take(300))
                        }

                    var attach = onDaemonReady(boundPort, sessionToken)
                    if (attach.isFailure) {
                        for (delayMs in longArrayOf(200L, 400L)) {
                            kotlinx.coroutines.delay(delayMs)
                            attach = onDaemonReady(boundPort, sessionToken)
                            if (attach.isSuccess) break
                        }
                    }
                    attach.fold(
                        onSuccess = {
                            HushLog.i("Bootstrap", "Daemon launched and attached on loopback port=$boundPort")
                            stopDiscovery()
                            if (allowAutoDisableWifiAdb) {
                                when (maybeAutoDisableWirelessDebug(boundPort)) {
                                    AutoDisableOutcome.DISABLED_AND_ALIVE,
                                    AutoDisableOutcome.SKIPPED_ALREADY_OFF,
                                    -> {
                                        _state.value = BootstrapState.Ready(
                                            port = boundPort,
                                            suggestDisableWirelessDebug = false,
                                        )
                                        return@fold Result.success(Unit)
                                    }

                                    AutoDisableOutcome.DIED_TRIPPED_BREAKER -> {
                                        // Circuit-breaker is now persisted; recover immediately with wireless ADB kept on.
                                        val recovered = recoverAfterAutoDisableKill()
                                        if (recovered.isSuccess) {
                                            return@fold Result.success(Unit)
                                        }
                                        val err = recovered.exceptionOrNull()
                                            ?: IllegalStateException("自动关闭无线调试后守护退出，已停用该优化，请重试启动")
                                        _state.value = BootstrapState.Error(err.message ?: "请重试启动守护进程")
                                        return@fold Result.failure(err)
                                    }

                                    AutoDisableOutcome.SKIPPED_NO_PERMISSION,
                                    AutoDisableOutcome.SKIPPED_USB_DEBUG_OFF,
                                    AutoDisableOutcome.SKIPPED_BREAKER_TRIPPED,
                                    -> Unit
                                }
                            }
                            _state.value = BootstrapState.Ready(
                                port = boundPort,
                                suggestDisableWirelessDebug = true,
                            )
                            Result.success(Unit)
                        },
                        onFailure = { err ->
                            HushLog.e("Bootstrap", "Daemon started on port=$boundPort but attach failed", err)
                            _state.value = BootstrapState.Error("守护进程已启动但连接失败：${err.message}")
                            Result.failure(err)
                        },
                    )
                },
                onFailure = { err ->
                    HushLog.e("Bootstrap", "Wireless ADB launch failed on $targetHost:$targetPort", err)
                    _state.value = BootstrapState.Error("连接无线调试失败：${err.message}", err.stackTraceToString())
                    Result.failure(err)
                },
            )
        }

    private enum class AutoDisableOutcome {
        DISABLED_AND_ALIVE,
        SKIPPED_NO_PERMISSION,
        SKIPPED_USB_DEBUG_OFF,
        SKIPPED_ALREADY_OFF,
        SKIPPED_BREAKER_TRIPPED,
        DIED_TRIPPED_BREAKER,
    }

    private fun isAutoDisableBreakerTripped(): Boolean =
        prefs.getString(KEY_AUTO_DISABLE_TRIPPED_FINGERPRINT, null) == Build.FINGERPRINT

    private fun tripAutoDisableBreaker() {
        prefs.edit().putString(KEY_AUTO_DISABLE_TRIPPED_FINGERPRINT, Build.FINGERPRINT).apply()
    }

    /**
     * On OriginOS 6 / Android 16, leaving `adb_wifi_enabled=1` causes the OS to tear down `adbd`
     * (and every process in its cgroup, including `hush_daemon`) the moment Wi-Fi disconnects.
     * Turning `adb_wifi_enabled` back to `0` immediately after attaching—ONLY when USB debugging
     * (`adb_enabled=1`) is enabled so `adbd` stays up—lets the daemon survive Wi-Fi disconnects
     * seamlessly. Includes a short liveness verification and persistent per-ROM circuit-breaker.
     */
    private suspend fun maybeAutoDisableWirelessDebug(boundPort: Int): AutoDisableOutcome {
        if (isAutoDisableBreakerTripped()) {
            HushLog.i("Bootstrap", "Skipped auto-disabling adb_wifi_enabled: circuit-breaker tripped for this ROM")
            return AutoDisableOutcome.SKIPPED_BREAKER_TRIPPED
        }
        val hasPerm = appContext.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            return AutoDisableOutcome.SKIPPED_NO_PERMISSION
        }
        val cr = appContext.contentResolver
        val wifiAdbOn = runCatching { Settings.Global.getInt(cr, "adb_wifi_enabled", 0) == 1 }.getOrDefault(false)
        if (!wifiAdbOn) {
            return AutoDisableOutcome.SKIPPED_ALREADY_OFF
        }
        val usbAdbOn = runCatching {
            Settings.Global.getInt(cr, Settings.Global.ADB_ENABLED, 0) == 1
        }.getOrDefault(false)
        if (!usbAdbOn) {
            HushLog.i("Bootstrap", "Skipped auto-disabling adb_wifi_enabled: USB debugging (adb_enabled) is off")
            return AutoDisableOutcome.SKIPPED_USB_DEBUG_OFF
        }

        val disabled = runCatching {
            Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        }.getOrDefault(false)
        if (!disabled) {
            HushLog.w("Bootstrap", "Failed to write adb_wifi_enabled=0 via WRITE_SECURE_SETTINGS")
            return AutoDisableOutcome.SKIPPED_NO_PERMISSION
        }

        delay(AUTO_DISABLE_VERIFY_DELAY_MS)
        val stillAlive = runCatching { onVerifyDaemonAlive() }.getOrDefault(false)
        if (stillAlive) {
            HushLog.i(
                "Bootstrap",
                "Auto-disabled adb_wifi_enabled=0 after attach (adb_enabled=1); daemon verified alive on port=$boundPort",
            )
            return AutoDisableOutcome.DISABLED_AND_ALIVE
        }

        tripAutoDisableBreaker()
        HushLog.w(
            "Bootstrap",
            "Daemon died after auto-disabling adb_wifi_enabled=0; tripped circuit-breaker and re-launching",
        )
        return AutoDisableOutcome.DIED_TRIPPED_BREAKER
    }

    private suspend fun recoverAfterAutoDisableKill(): Result<Unit> {
        if (!isWifiConnectedInternal()) {
            return Result.failure(IllegalStateException("自动关闭无线调试触发了系统重启，已停用该优化，请连 Wi-Fi 重试"))
        }
        runCatching { Settings.Global.putInt(appContext.contentResolver, "adb_wifi_enabled", 1) }
        mdns.start()
        val ep = withTimeoutOrNull(5_000L) {
            mdns.endpoints.map { it.connect }.filterNotNull().first()
        }
        if (ep == null) {
            mdns.stop()
            return Result.failure(IllegalStateException("已停用自动关闭无线调试优化，但重新发现无线调试端口超时"))
        }
        val res = launchDaemonInternal(host = ep.host, port = ep.port, allowAutoDisableWifiAdb = false)
        if (res.isFailure) mdns.stop()
        return res
    }

    override suspend fun attachManualDaemon(port: Int, token: String): Result<Unit> {
        val resolvedPort = if (port > 0) port else manualPort
        val resolvedToken = token.ifBlank { manualToken }
        return onDaemonReady(resolvedPort, resolvedToken).onSuccess {
            _state.value = BootstrapState.Ready(
                port = resolvedPort,
                suggestDisableWirelessDebug = false,
            )
        }.onFailure { err ->
            _state.value = BootstrapState.Error("手动连接失败：${err.message}")
        }
    }

    override suspend fun attachManualDaemonFast(port: Int, token: String): Result<Unit> {
        val resolvedPort = if (port > 0) port else manualPort
        val resolvedToken = token.ifBlank { manualToken }
        return onFastAttachDaemon(resolvedPort, resolvedToken).onSuccess {
            _state.value = BootstrapState.Ready(
                port = resolvedPort,
                suggestDisableWirelessDebug = false,
            )
        }.onFailure { err ->
            _state.value = BootstrapState.Error("手动连接失败：${err.message}")
        }
    }

    override suspend fun autoRecoverOnWifi(timeoutMs: Long): Result<Unit> = withContext(Dispatchers.IO) {
        autoRecoverMutex.withLock {
            if (runCatching { onVerifyDaemonAlive() }.getOrDefault(false)) {
                HushLog.i("Bootstrap", "Auto-recover skipped: daemon already online")
                return@withLock Result.success(Unit)
            }
            if (!_hasPairedBefore.value) {
                return@withLock Result.failure(IllegalStateException("尚未完成无线调试配对"))
            }
            if (!isWifiConnectedInternal()) {
                HushLog.i("Bootstrap", "Auto-recover skipped: Wi-Fi not connected")
                return@withLock Result.failure(WifiUnavailableException())
            }

            val hasPerm = appContext.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
                PackageManager.PERMISSION_GRANTED
            val wifiAdbOn = runCatching {
                Settings.Global.getInt(appContext.contentResolver, "adb_wifi_enabled", 0) == 1
            }.getOrDefault(false)
            if (!wifiAdbOn) {
                if (hasPerm) {
                    val toggled = runCatching {
                        Settings.Global.putInt(appContext.contentResolver, "adb_wifi_enabled", 1)
                    }.getOrDefault(false)
                    HushLog.i("Bootstrap", "Auto-enabling adb_wifi_enabled via WRITE_SECURE_SETTINGS ok=$toggled")
                } else {
                    HushLog.i("Bootstrap", "adb_wifi_enabled=0 and WRITE_SECURE_SETTINGS not granted; scanning existing mDNS only")
                }
            }

            val existing = mdns.endpoints.value.connect
            val startedTemporarily = discoveryJob == null && existing == null
            if (startedTemporarily) {
                mdns.start()
            }
            val effectiveTimeout = timeoutMs.coerceIn(2_000L, 10_000L)
            var ep = existing ?: withTimeoutOrNull(effectiveTimeout) {
                mdns.endpoints.map { it.connect }.filterNotNull().first()
            }

            // If adb_wifi_enabled was already 1 but mDNS broadcast went stale (common after IP/DHCP bounce),
            // toggle 0 -> 1 once to force adbd to re-advertise `_adb-tls-connect._tcp`.
            if (ep == null && wifiAdbOn && hasPerm) {
                HushLog.i("Bootstrap", "Auto-recover mDNS timed out with adb_wifi_enabled=1; bouncing 0->1 to refresh")
                runCatching { Settings.Global.putInt(appContext.contentResolver, "adb_wifi_enabled", 0) }
                delay(600L)
                runCatching { Settings.Global.putInt(appContext.contentResolver, "adb_wifi_enabled", 1) }
                mdns.start()
                ep = withTimeoutOrNull(4_500L) {
                    mdns.endpoints.map { it.connect }.filterNotNull().first()
                }
            }

            if (ep == null) {
                if (startedTemporarily) mdns.stop()
                HushLog.w("Bootstrap", "Auto-recover timed out waiting for wireless ADB mDNS (wifiAdbOn=$wifiAdbOn hasPerm=$hasPerm)")
                return@withLock Result.failure(IllegalStateException("未检测到无线调试端口，请确认已开启无线调试"))
            }

            HushLog.i("Bootstrap", "Auto-recover discovered wireless ADB ${ep.host}:${ep.port}, launching daemon")
            val launchRes = launchDaemon(ep.host, ep.port)
            if (launchRes.isFailure && startedTemporarily) {
                mdns.stop()
            }
            launchRes
        }
    }

    @Suppress("DEPRECATION")
    private fun isWifiConnectedInternal(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val activeCaps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) return true
        // When a VPN/proxy is active, activeNetwork may report TRANSPORT_VPN without TRANSPORT_WIFI;
        // inspect all networks for an active Wi-Fi transport so auto-recovery still works under VPN!
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            ) {
                return true
            }
        }
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val info = runCatching { wm?.connectionInfo }.getOrNull()
        return info != null && info.networkId != -1 && info.ipAddress != 0
    }

    companion object {
        private const val BOOTSTRAP_PREFS_NAME = "hush_bootstrap_prefs"
        private const val KEY_AUTO_DISABLE_TRIPPED_FINGERPRINT = "auto_disable_wifi_adb_tripped_fp"
        private const val AUTO_DISABLE_VERIFY_DELAY_MS = 1_200L
        const val NO_WIFI_ERROR_MESSAGE = "当前未连接 Wi-Fi，无法自动拉起无线调试"

        private fun generateRandomHexToken(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            val sb = StringBuilder(64)
            for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xFF))
            return sb.toString()
        }

        internal fun parseReadyPort(output: String): Int? {
            val idx = output.indexOf(HushProtocol.READY_PREFIX)
            if (idx < 0) return null
            val tail = output.substring(idx + HushProtocol.READY_PREFIX.length)
            return tail.takeWhile { it.isDigit() }.toIntOrNull()
        }
    }
}

class WifiUnavailableException : IllegalStateException(WirelessBootstrapController.NO_WIFI_ERROR_MESSAGE)
