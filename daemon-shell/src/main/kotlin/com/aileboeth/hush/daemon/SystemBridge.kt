package com.aileboeth.hush.daemon

import com.aileboeth.hush.contract.AppRestriction
import com.aileboeth.hush.contract.AppRuntimeSample
import com.aileboeth.hush.contract.AppTarget
import com.aileboeth.hush.contract.MemoryOverview
import com.aileboeth.hush.contract.SecondaryUserInfo
import com.aileboeth.hush.contract.StandbyBucket

/**
 * Point-in-time snapshot of screen power state and all currently visible/focused foreground apps
 * (including multi-window, freeform, PiP, and cold-start splash transitions).
 */
data class LiveForegroundSnapshot(
    val isAwake: Boolean,
    val foregroundTargets: Set<AppTarget>,
    val rawAvailable: Boolean = true,
)

/**
 * Abstraction over privileged Android `uid=2000` (`shell`) operations.
 * Implemented by [AndroidSystemBridge] on device and faked in unit tests.
 */
interface SystemBridge {
    fun nowMs(): Long
    fun currentPid(): Int
    fun currentUid(): Int
    fun getSelfApkPath(): String?

    fun readMemoryOverview(): MemoryOverview
    fun getForegroundPackage(): String?
    fun getForegroundTarget(): AppTarget? = getForegroundPackage()?.let { AppTarget(it, 0) }
    fun getForegroundTargets(): Set<AppTarget> = getForegroundTarget()?.let { setOf(it) } ?: emptySet()
    fun isScreenAwake(): Boolean

    /**
     * Lightweight real-time check combining wakefulness and all live foreground/focused targets.
     * Used immediately before destructive actions (`force-stop`) to eliminate TOCTOU races.
     */
    fun readLiveForegroundSnapshot(): LiveForegroundSnapshot =
        LiveForegroundSnapshot(
            isAwake = isScreenAwake(),
            foregroundTargets = getForegroundTargets(),
            rawAvailable = true,
        )

    /**
     * Returns packages genuinely playing audible media right now.
     * Must exclude frozen processes and stale `active=true` MediaSessions without PLAYING state.
     */
    fun getActiveAudioPackages(): Set<String>
    fun getActiveAudioTargets(): Set<AppTarget> = getActiveAudioPackages().mapTo(LinkedHashSet()) { AppTarget(it, 0) }

    /**
     * Returns targets that should be automatically exempted when cleaning unclassified (`UNSET`)
     * apps during one-tap deep cleanup: active foreground services (e.g. MCP servers, VPNs,
     * navigation), perceptible/visible overlays, active Accessibility/NotificationListener/IME
     * services, user-approved battery-unrestricted apps, and detectable system Recents-locked apps.
     */
    fun getProtectedActiveTargets(): Set<AppTarget> = emptySet()

    fun listUserPackages(): Set<String>

    /** Lists cloned/dual-space app instances installed in clone profiles (e.g., Xspace / MultiApp user 999). */
    fun listClonePackages(): List<AppTarget> = emptyList()

    /**
     * Single-package sample (used for before/after measurements on manual/single actions).
     */
    fun samplePackage(packageName: String, userId: Int = 0): AppRuntimeSample

    /**
     * O(1) batch snapshot across all requested packages (avoids N*4 shell forks for 100+ apps).
     * Default implementation delegates to [samplePackage] for simple test fakes.
     */
    fun samplePackagesBatch(packages: List<String>, userId: Int = 0): Map<String, AppRuntimeSample> {
        val out = LinkedHashMap<String, AppRuntimeSample>(packages.size)
        for (pkg in packages) {
            out[pkg] = samplePackage(pkg, userId)
        }
        return out
    }

    /**
     * O(1) multi-user batch snapshot across both primary (`user 0`) and clone (`user 999`, etc.) targets.
     * Set [includeRestrictions] to `false` for fast policy ticks that only need running state & PSS.
     */
    fun sampleTargetsBatch(
        targets: List<AppTarget>,
        includeRestrictions: Boolean = true,
    ): Map<AppTarget, AppRuntimeSample> {
        val out = LinkedHashMap<AppTarget, AppRuntimeSample>(targets.size)
        for ((uid, group) in targets.groupBy { it.userId }) {
            val batch = samplePackagesBatch(group.map { it.packageName }.distinct(), userId = uid)
            for (t in group) {
                out[t] = batch[t.packageName] ?: AppRuntimeSample(packageName = t.packageName, userId = uid)
            }
        }
        return out
    }

    fun forceStop(packageName: String, userId: Int = 0): Boolean

    /**
     * Push-safe soft trim for messaging apps (`SOFT_TRIM` tier).
     * Sends `trim-memory COMPLETE` strictly to non-push processes (`:push`/`:msf` skipped).
     * When [allowBackgroundKill] is true AND [userId] == 0 (primary user with OEM push channel),
     * also invokes `am kill --user 0 <pkg>` (which NEVER sets `FLAG_STOPPED` and preserves
     * OEM push wake-up on Android 15/16). Clone/dual-space profiles (`userId > 0`) strictly
     * NEVER invoke `am kill` because OEM push daemons only run in user 0.
     */
    fun softTrim(
        packageName: String,
        userId: Int = 0,
        allowBackgroundKill: Boolean = false,
    ): Boolean

    /**
     * Flushes remaining cached background processes via `am kill-all` (similar to system Recents "×").
     */
    fun killAllBackgroundProcesses(): Boolean = false

    fun applyRestriction(packageName: String, restriction: AppRestriction, userId: Int = 0): Boolean
    fun lastRestrictionError(): String? = null
    fun readRestriction(packageName: String, userId: Int = 0): Pair<AppRestriction, StandbyBucket>

    /** Active foreground Android user ID (`0` for primary owner, `10+` for secondary spaces). */
    fun getCurrentUserId(): Int = 0

    /** Lists all secondary Android users (`userId > 0`) with live running state and memory footprint. */
    fun listSecondaryUsers(): List<SecondaryUserInfo> = emptyList()

    /**
     * Stops an entire background secondary Android user via `am stop-user -w -f <userId>`.
     * MUST reject `userId <= 0` and the currently active foreground user.
     */
    fun stopUser(userId: Int): Boolean = false

    /** Best-effort one-time `pm grant` of `WRITE_SECURE_SETTINGS` to Hush for Wi-Fi auto-recovery. */
    fun grantSelfSecureSettings(): Boolean = false

    /** Compact diagnostic line describing `/proc/self/cgroup` and `/proc/self/oom_score_adj`. */
    fun readSelfDiagnosticsSummary(): String = ""
}
