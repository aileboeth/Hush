package com.aileboeth.hush

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.aileboeth.hush.contract.HushLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Privileged local broadcast receiver protected by `android.permission.DUMP` (only grantable to
 * `uid=0` / `uid=2000` ADB shell or system processes—unreachable by ordinary third-party apps).
 *
 * Allows a lightweight host-side USB PnP trigger (e.g. when switching USB tethering `rndis,adb`
 * restarts `adbd` without Wi-Fi) to silently hand off a freshly launched loopback `hush_daemon`
 * port & 256-bit token so Hush attaches without needing Wi-Fi or opening the UI.
 */
class HushUsbAttachReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_ATTACH_DAEMON) return
        val port = intent.getIntExtra(EXTRA_PORT, -1)
        val token = intent.getStringExtra(EXTRA_TOKEN)?.trim().orEmpty()
        val force = intent.getBooleanExtra(EXTRA_FORCE, false)

        if (port !in 1024..65535 || token.length < MIN_TOKEN_LENGTH) {
            HushLog.w("UsbAttach", "Rejected invalid USB attach broadcast (port=$port tokenLen=${token.length})")
            return
        }

        val app = context.applicationContext as? HushApplication ?: return
        val pending = goAsync()
        receiverScope.launch {
            try {
                withTimeoutOrNull(ATTACH_TIMEOUT_MS) {
                    app.store.attachDaemonFromUsbBroadcast(port = port, token = token, force = force)
                } ?: HushLog.w("UsbAttach", "Timed out attaching USB daemon on port=$port")
            } catch (t: Throwable) {
                HushLog.w("UsbAttach", "Failed attaching USB daemon on port=$port", t)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_ATTACH_DAEMON = "com.aileboeth.hush.ACTION_ATTACH_DAEMON"
        const val EXTRA_PORT = "port"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_FORCE = "force"
        private const val MIN_TOKEN_LENGTH = 32
        private const val ATTACH_TIMEOUT_MS = 12_000L

        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
