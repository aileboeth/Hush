package com.aileboeth.hush.daemon

import com.aileboeth.hush.contract.AppConfigSnapshot
import com.aileboeth.hush.contract.AppGroup
import com.aileboeth.hush.contract.AppKey
import com.aileboeth.hush.contract.AppRestriction
import com.aileboeth.hush.contract.AppRuntimeSample
import com.aileboeth.hush.contract.AppTarget
import com.aileboeth.hush.contract.BatchActionResult
import com.aileboeth.hush.contract.CleanupAction
import com.aileboeth.hush.contract.CleanupEvent
import com.aileboeth.hush.contract.CleanupTrigger
import com.aileboeth.hush.contract.HushLog
import com.aileboeth.hush.contract.MemoryOverview
import com.aileboeth.hush.contract.PolicyConfig
import com.aileboeth.hush.contract.RuleCleanupResult
import com.aileboeth.hush.contract.SafetyGuardrails
import com.aileboeth.hush.contract.SecondaryUserInfo
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * In-daemon automated policy engine running at `uid=2000`.
 * Supports primary (`user 0`), clone/dual-space (`user 999`, etc.), built-in tiers,
 * custom app groups, batch group actions, and secondary Android user whole-space stop.
 */
class PolicyEngine(
    private val bridge: SystemBridge,
    initialConfig: AppConfigSnapshot = AppConfigSnapshot(),
) {
    private val lock = Any()
    private val eventIdGen = AtomicLong(1L)

    @Volatile
    private var config: AppConfigSnapshot = initialConfig

    @Volatile
    private var currentForeground: AppTarget? = null
    @Volatile
    private var currentForegroundTargets: Set<AppTarget> = emptySet()
    private var lastObservedUserId: Int = 0
    private val secondaryUserLeftMs = ConcurrentHashMap<Int, Long>()
    private val lastForegroundMs = ConcurrentHashMap<AppTarget, Long>()
    private val lastSoftTrimMs = ConcurrentHashMap<AppTarget, Long>()
    @Volatile
    private var screenOffSinceMs: Long? = null
    @Volatile
    private var screenOffCleanupExecuted: Boolean = false

    val isScreenOffSleeping: Boolean
        get() = screenOffSinceMs != null && screenOffCleanupExecuted

    private val eventLog = ArrayDeque<CleanupEvent>(MAX_LOG_ENTRIES)
    private val restrictionLedger = ConcurrentHashMap<AppTarget, AppRestriction>()
    private var cachedUserPackages: Set<String> = emptySet()
    private var cachedClonePackages: List<AppTarget> = emptyList()
    private var cachedPackagesAtMs: Long = 0L

    init {
        initialConfig.appliedRestrictions.forEach { (rawKey, r) ->
            restrictionLedger[AppKey.decode(rawKey)] = r
        }
    }

    fun updateConfig(newConfig: AppConfigSnapshot) {
        synchronized(lock) {
            config = newConfig
            cachedPackagesAtMs = 0L
            restrictionLedger.clear()
            newConfig.appliedRestrictions.forEach { (rawKey, r) ->
                restrictionLedger[AppKey.decode(rawKey)] = r
            }
        }
    }

    fun getConfig(): AppConfigSnapshot = config

    fun getLogs(): List<CleanupEvent> = synchronized(lock) { eventLog.toList().reversed() }

    fun clearLogs() = synchronized(lock) { eventLog.clear() }

    fun getTodayStats(): Pair<Int, Long> = synchronized(lock) {
        val dayStart = startOfDayMs(bridge.nowMs())
        var count = 0
        var freedKb = 0L
        for (e in eventLog) {
            if (e.timestampMs >= dayStart &&
                (e.action == CleanupAction.FORCE_STOP ||
                    e.action == CleanupAction.SOFT_TRIM ||
                    e.action == CleanupAction.STOP_USER) &&
                e.skippedReason == null
            ) {
                count++
                freedKb += e.freedKb
            }
        }
        count to freedKb
    }

    fun tick() {
        val snap = config
        val now = bridge.nowMs()
        val initialLive = bridge.readLiveForegroundSnapshot()
        val awake = initialLive.isAwake

        if (!awake) {
            if (screenOffSinceMs == null) {
                screenOffSinceMs = now
                screenOffCleanupExecuted = false
            } else if (screenOffCleanupExecuted) {
                // Ultra-low-power screen-off sleep: once screen-off cleanup & secondary user stop
                // have run, avoid hammering dumpsys meminfo / audio / appops all night long.
                return
            }
        } else {
            screenOffSinceMs = null
            screenOffCleanupExecuted = false
        }

        val currentUser = bridge.getCurrentUserId()

        if (currentUser != lastObservedUserId) {
            if (lastObservedUserId > 0) {
                secondaryUserLeftMs[lastObservedUserId] = now
            }
            if (currentUser > 0) {
                secondaryUserLeftMs.remove(currentUser)
            }
            lastObservedUserId = currentUser
        }

        if (awake && initialLive.foregroundTargets.isNotEmpty()) {
            recordObservedForeground(initialLive.foregroundTargets, now)
        }

        if (!snap.policy.enabled) return

        // Always evaluate secondary Android user auto-stop even when zero apps are tagged
        evaluateSecondaryUsers(snap.policy, currentUser, awake, now)

        val offSince = screenOffSinceMs
        val screenOffReady = !awake &&
            offSince != null &&
            (now - offSince) >= snap.policy.screenOffDelayMinutes * 60_000L

        val baselineActive = snap.policy.baselineAutoCleanEnabled && snap.policy.baselineAppKeys.isNotEmpty()
        val clonePackagesForTick: List<AppTarget>? = if (baselineActive) {
            refreshPackageCacheIfNeeded(now, forceRefresh = screenOffReady)
            cachedClonePackages
        } else {
            null
        }
        val effectiveGroups = resolveEffectiveGroupsWithClones(snap, clonePackagesForTick)

        val managedEntries = LinkedHashMap<AppTarget, AppGroup>()
        for ((target, group) in effectiveGroups) {
            if (group == AppGroup.FORCE_STOP || group == AppGroup.SOFT_TRIM) {
                managedEntries[target] = group
            }
        }

        val baselineExtraTargets = HashSet<AppTarget>()
        if (baselineActive) {
            val baselineTargets = snap.policy.baselineAppKeys
                .asSequence()
                .filter { it.isNotBlank() }
                .map { AppKey.decode(it) }
                .toHashSet()
            for (pkg in cachedUserPackages) {
                if (pkg.isBlank() || '@' in pkg) continue
                if (pkg == SafetyGuardrails.SELF_PACKAGE || SafetyGuardrails.isSystemProtected(pkg)) continue
                val target = AppTarget(pkg, 0)
                if (target !in effectiveGroups && target !in baselineTargets) {
                    managedEntries[target] = AppGroup.FORCE_STOP
                    baselineExtraTargets.add(target)
                }
            }
            for (clone in cachedClonePackages) {
                if (clone.packageName.isBlank()) continue
                if (clone.packageName == SafetyGuardrails.SELF_PACKAGE || SafetyGuardrails.isSystemProtected(clone.packageName)) {
                    continue
                }
                if (clone !in effectiveGroups && clone !in baselineTargets) {
                    managedEntries[clone] = AppGroup.FORCE_STOP
                    baselineExtraTargets.add(clone)
                }
            }
        }

        if (managedEntries.isEmpty()) {
            if (screenOffReady) {
                screenOffCleanupExecuted = true
            }
            return
        }

        val activeAudio = if (snap.policy.exemptActiveAudio) {
            bridge.getActiveAudioTargets()
        } else {
            emptySet()
        }

        // Single multi-user O(1) lightweight batch snapshot (skips 5 UI-only restriction queries)
        val batchSamples = bridge.sampleTargetsBatch(
            targets = managedEntries.keys.toList(),
            includeRestrictions = false,
        )

        // Lazy per-tick active-protection query: only hits shell when a non-baseline unclassified
        // target is actually running and ready to be cleaned, keeping idle ticks zero-overhead.
        var autoProtectedCache: Set<AppTarget>? = null
        val isAutoProtectedBaselineTarget: (AppTarget) -> Boolean = { target ->
            if (target !in baselineExtraTargets) {
                false
            } else {
                val protectedSet = autoProtectedCache
                    ?: bridge.getProtectedActiveTargets().also { autoProtectedCache = it }
                target in protectedSet
            }
        }

        // 1. Screen-off batch cleanup (runs once after screenOffDelayMinutes, then enters deep sleep).
        //    Re-verifies live wakefulness right after sampling so waking the phone mid-tick never kills foreground apps.
        if (screenOffReady && !screenOffCleanupExecuted) {
            val preCheck = bridge.readLiveForegroundSnapshot()
            if (!preCheck.rawAvailable) {
                HushLog.w("Policy", "Deferred SCREEN_OFF cleanup: live power/foreground state unavailable")
                return
            }
            if (preCheck.isAwake) {
                screenOffSinceMs = null
                screenOffCleanupExecuted = false
                if (preCheck.foregroundTargets.isNotEmpty()) {
                    recordObservedForeground(preCheck.foregroundTargets, bridge.nowMs())
                }
                HushLog.i(
                    "Policy",
                    "Aborted SCREEN_OFF cleanup: screen woke up during sampling (liveFg=${formatTargets(preCheck.foregroundTargets)})",
                )
                return
            }
            val completedNormally = if (snap.policy.screenOffCleanupEnabled) {
                runBatchCleanup(
                    targets = managedEntries,
                    samples = batchSamples,
                    activeAudio = activeAudio,
                    trigger = CleanupTrigger.SCREEN_OFF,
                    policy = snap.policy,
                    now = now,
                    ignoreForeground = true,
                    isAutoProtected = isAutoProtectedBaselineTarget,
                )
            } else {
                true
            }
            if (completedNormally) {
                screenOffCleanupExecuted = true
            } else {
                screenOffSinceMs = null
                screenOffCleanupExecuted = false
            }
            return
        }

        // 2. Per-app background timeout cleanup
        val timeoutMs = snap.policy.backgroundTimeoutMinutes * 60_000L
        val evictedThisTick = HashSet<AppTarget>()
        for ((target, group) in managedEntries) {
            if (isCurrentlyForeground(target)) continue
            if (SafetyGuardrails.isSystemProtected(target.packageName)) continue

            val sample = batchSamples[target]
            if (sample == null || !sample.running) {
                lastForegroundMs.remove(target)
                continue
            }

            val lastFg = lastForegroundMs[target]
            if (lastFg == null) {
                lastForegroundMs[target] = now
                continue
            }
            if ((now - lastFg) < timeoutMs) continue

            if (group == AppGroup.SOFT_TRIM) {
                val lastTrim = lastSoftTrimMs[target] ?: 0L
                if (now - lastTrim < timeoutMs) continue
            }

            if (snap.policy.exemptActiveAudio && target in activeAudio) {
                continue
            }

            if (group == AppGroup.FORCE_STOP && isAutoProtectedBaselineTarget(target)) {
                continue
            }

            when (group) {
                AppGroup.FORCE_STOP -> {
                    val outcome = executeForceStop(
                        target = target,
                        beforePssKb = sample.totalPssKb,
                        trigger = CleanupTrigger.BACKGROUND_TIMEOUT,
                        now = now,
                        ignoreForegroundWhenAsleep = false,
                    )
                    if (outcome == ForceStopOutcome.STOPPED) {
                        evictedThisTick.add(target)
                    }
                }
                AppGroup.SOFT_TRIM -> executeSoftTrim(
                    target = target,
                    beforePssKb = sample.totalPssKb,
                    trigger = CleanupTrigger.BACKGROUND_TIMEOUT,
                    now = now,
                    allowBackgroundKill = snap.policy.softTrimAllowBackgroundKill,
                )
                else -> Unit
            }
        }

        // 3. Memory pressure watchdog (respects minimum grace period & stops once RAM recovers)
        if (snap.policy.memoryPressureEnabled) {
            evaluateMemoryPressure(
                targets = managedEntries,
                samples = batchSamples,
                alreadyEvicted = evictedThisTick,
                activeAudio = activeAudio,
                policy = snap.policy,
                now = now,
                baselineExtraTargets = baselineExtraTargets,
                isAutoProtected = isAutoProtectedBaselineTarget,
            )
        }
    }

    private fun refreshPackageCacheIfNeeded(now: Long, forceRefresh: Boolean) {
        if (!forceRefresh &&
            cachedPackagesAtMs > 0L &&
            now >= cachedPackagesAtMs &&
            (now - cachedPackagesAtMs) < PACKAGE_CACHE_TTL_MS
        ) {
            return
        }
        cachedUserPackages = bridge.listUserPackages()
        cachedClonePackages = bridge.listClonePackages()
        cachedPackagesAtMs = now
    }

    fun manualForceStop(packageName: String, userId: Int = 0): Result<Long> {
        if (SafetyGuardrails.isSystemProtected(packageName)) {
            return Result.failure(SecurityException("系统关键组件受保护，不能强杀"))
        }
        val target = AppTarget(packageName, userId)
        val before = bridge.samplePackage(packageName, userId = userId)
        val ok = bridge.forceStop(packageName, userId = userId)
        if (!ok) return Result.failure(IllegalStateException("强杀 $packageName 失败"))
        lastForegroundMs.remove(target)
        lastSoftTrimMs.remove(target)
        val freed = before.totalPssKb.coerceAtLeast(0L)
        recordTargetEvent(
            target = target,
            action = CleanupAction.FORCE_STOP,
            trigger = CleanupTrigger.MANUAL,
            freedKb = freed,
        )
        return Result.success(freed)
    }

    fun manualForceStopBatch(targets: List<AppTarget>): Result<BatchActionResult> {
        val unique = targets.distinct()
        if (unique.isEmpty()) return Result.success(BatchActionResult())
        val batchSamples = bridge.sampleTargetsBatch(unique, includeRestrictions = false)
        var affected = 0
        var skipped = 0
        var freedTotal = 0L
        val now = bridge.nowMs()
        for (target in unique) {
            if (SafetyGuardrails.isSystemProtected(target.packageName)) {
                skipped++
                continue
            }
            val sample = batchSamples[target]
            if (sample == null || !sample.running) continue
            if (bridge.forceStop(target.packageName, userId = target.userId)) {
                lastForegroundMs.remove(target)
                lastSoftTrimMs.remove(target)
                val freed = sample.totalPssKb.coerceAtLeast(0L)
                affected++
                freedTotal += freed
                recordTargetEvent(
                    target = target,
                    action = CleanupAction.FORCE_STOP,
                    trigger = CleanupTrigger.MANUAL,
                    freedKb = freed,
                    timestampMs = now,
                )
            } else {
                skipped++
            }
        }
        HushLog.i("Policy", "Batch force-stop count=$affected skipped=$skipped freedKb=$freedTotal")
        return Result.success(BatchActionResult(affectedCount = affected, skippedCount = skipped, freedKb = freedTotal))
    }

    fun manualSoftTrim(packageName: String, userId: Int = 0): Result<Long> {
        if (SafetyGuardrails.isSystemProtected(packageName)) {
            return Result.failure(SecurityException("系统关键组件受保护，不能操作"))
        }
        val target = AppTarget(packageName, userId)
        val before = bridge.samplePackage(packageName, userId = userId)
        val ok = bridge.softTrim(
            packageName = packageName,
            userId = userId,
            allowBackgroundKill = config.policy.softTrimAllowBackgroundKill,
        )
        if (!ok) return Result.failure(IllegalStateException("为 $packageName 温和瘦身失败"))
        val after = bridge.samplePackage(packageName, userId = userId)
        val freed = (before.totalPssKb - after.totalPssKb).coerceAtLeast(0L)
        lastSoftTrimMs[target] = bridge.nowMs()
        recordTargetEvent(
            target = target,
            action = CleanupAction.SOFT_TRIM,
            trigger = CleanupTrigger.MANUAL,
            freedKb = freed,
        )
        return Result.success(freed)
    }

    fun manualSoftTrimBatch(targets: List<AppTarget>): Result<BatchActionResult> {
        val unique = targets.distinct()
        if (unique.isEmpty()) return Result.success(BatchActionResult())
        val batchSamples = bridge.sampleTargetsBatch(unique, includeRestrictions = false)
        val allowBgKill = config.policy.softTrimAllowBackgroundKill
        var affected = 0
        var skipped = 0
        var freedTotal = 0L
        val now = bridge.nowMs()
        for (target in unique) {
            if (SafetyGuardrails.isSystemProtected(target.packageName)) {
                skipped++
                continue
            }
            val before = batchSamples[target]
            if (before == null || !before.running) continue
            if (bridge.softTrim(target.packageName, userId = target.userId, allowBackgroundKill = allowBgKill)) {
                lastSoftTrimMs[target] = now
                val after = bridge.samplePackage(target.packageName, userId = target.userId)
                val freed = (before.totalPssKb - after.totalPssKb).coerceAtLeast(0L)
                affected++
                freedTotal += freed
                recordTargetEvent(
                    target = target,
                    action = CleanupAction.SOFT_TRIM,
                    trigger = CleanupTrigger.MANUAL,
                    freedKb = freed,
                    timestampMs = now,
                )
            } else {
                skipped++
            }
        }
        HushLog.i("Policy", "Batch soft-trim count=$affected skipped=$skipped freedKb=$freedTotal")
        return Result.success(BatchActionResult(affectedCount = affected, skippedCount = skipped, freedKb = freedTotal))
    }

    /**
     * Immediately executes all configured cleanup rules (FORCE_STOP, SOFT_TRIM, and full secondary users)
     * regardless of [PolicyConfig.enabled], background timeouts, or soft-trim cooldowns.
     *
     * When [PolicyConfig.quickCleanIncludeUnset] is true, also force-stops idle running unclassified
     * (`UNSET`) third-party primary & clone apps while strictly protecting the live foreground app,
     * system-protected packages, [SafetyGuardrails.SELF_PACKAGE], `PROTECTED` tier, `SOFT_TRIM` tier
     * (trimmed only, never force-stopped), active audio apps when [PolicyConfig.exemptActiveAudio] is
     * enabled, and active foreground-service / VPN / Accessibility / NotificationListener / IME /
     * battery-unrestricted / system Recents-locked apps (never invoking global `am kill-all`).
     */
    fun manualRunRulesNow(): Result<RuleCleanupResult> {
        val snap = config
        val policy = snap.policy
        val now = bridge.nowMs()
        val initialLive = bridge.readLiveForegroundSnapshot()
        val initialFgs = initialLive.foregroundTargets
        if (initialLive.isAwake && initialFgs.isNotEmpty()) {
            recordObservedForeground(initialFgs, now)
        }
        val baselineActive = policy.baselineAutoCleanEnabled && policy.baselineAppKeys.isNotEmpty()
        val includeUnset = policy.quickCleanIncludeUnset || baselineActive
        val memBeforeApps = if (includeUnset) bridge.readMemoryOverview() else null

        val clonePackages = if (policy.softTrimIncludeDualSpace || includeUnset) {
            bridge.listClonePackages()
        } else {
            emptyList()
        }
        val effectiveGroups = resolveEffectiveGroupsWithClones(snap, clonePackages)
        val candidates = LinkedHashMap<AppTarget, AppGroup>()
        for ((target, group) in effectiveGroups) {
            if (group != AppGroup.FORCE_STOP && group != AppGroup.SOFT_TRIM) continue
            if (target.packageName == SafetyGuardrails.SELF_PACKAGE || SafetyGuardrails.isSystemProtected(target.packageName)) {
                continue
            }
            candidates[target] = group
        }

        var skippedAutoProtectedCount = 0
        if (includeUnset) {
            val autoProtected = bridge.getProtectedActiveTargets()
            val baselineTargets = if (baselineActive) {
                policy.baselineAppKeys
                    .asSequence()
                    .filter { it.isNotBlank() }
                    .map { AppKey.decode(it) }
                    .toHashSet()
            } else {
                emptySet()
            }
            for (pkg in bridge.listUserPackages()) {
                if (pkg.isBlank() || '@' in pkg) continue
                if (pkg == SafetyGuardrails.SELF_PACKAGE || SafetyGuardrails.isSystemProtected(pkg)) continue
                val target = AppTarget(pkg, 0)
                if (target !in effectiveGroups) {
                    if (target in baselineTargets || target in autoProtected) {
                        skippedAutoProtectedCount++
                        continue
                    }
                    candidates[target] = AppGroup.FORCE_STOP
                }
            }
            for (clone in clonePackages) {
                if (clone.packageName.isBlank()) continue
                if (clone.packageName == SafetyGuardrails.SELF_PACKAGE || SafetyGuardrails.isSystemProtected(clone.packageName)) {
                    continue
                }
                if (clone !in effectiveGroups) {
                    if (clone in baselineTargets || clone in autoProtected) {
                        skippedAutoProtectedCount++
                        continue
                    }
                    candidates[clone] = AppGroup.FORCE_STOP
                }
            }
        }

        var forceStoppedCount = 0
        var softTrimmedCount = 0
        var stoppedUsersCount = 0
        var skippedAudioCount = 0
        var summedAppFreedKb = 0L
        val cleanedEntries = ArrayList<Pair<String, Long>>()

        if (candidates.isNotEmpty()) {
            val activeAudio = if (policy.exemptActiveAudio) {
                bridge.getActiveAudioTargets()
            } else {
                emptySet()
            }
            val batchSamples = bridge.sampleTargetsBatch(
                targets = candidates.keys.toList(),
                includeRestrictions = false,
            )

            for ((target, group) in candidates) {
                if (target in initialFgs) continue
                if (target.packageName == SafetyGuardrails.SELF_PACKAGE || SafetyGuardrails.isSystemProtected(target.packageName)) {
                    continue
                }
                if (effectiveGroups[target] == AppGroup.PROTECTED) continue

                val sample = batchSamples[target]
                if (sample == null || !sample.running) continue

                if (policy.exemptActiveAudio && target in activeAudio) {
                    skippedAudioCount++
                    recordTargetEvent(
                        target = target,
                        action = groupToAction(group),
                        trigger = CleanupTrigger.MANUAL,
                        freedKb = 0L,
                        skippedReason = "正在播放音频",
                        timestampMs = now,
                    )
                    continue
                }

                when (group) {
                    AppGroup.FORCE_STOP -> {
                        if (effectiveGroups[target] == AppGroup.SOFT_TRIM) continue
                        val guard = checkLiveForceStopGuard(
                            target = target,
                            trigger = CleanupTrigger.MANUAL,
                            ignoreForegroundWhenAsleep = false,
                        )
                        if (guard !is LiveGuardDecision.Allow) {
                            continue
                        }
                        if (bridge.forceStop(target.packageName, userId = target.userId)) {
                            val freed = sample.totalPssKb.coerceAtLeast(0L)
                            forceStoppedCount++
                            summedAppFreedKb += freed
                            cleanedEntries.add(target.key to freed)
                            lastForegroundMs.remove(target)
                            lastSoftTrimMs.remove(target)
                            recordTargetEvent(
                                target = target,
                                action = CleanupAction.FORCE_STOP,
                                trigger = CleanupTrigger.MANUAL,
                                freedKb = freed,
                                timestampMs = now,
                            )
                        }
                    }
                    AppGroup.SOFT_TRIM -> {
                        if (bridge.softTrim(
                                packageName = target.packageName,
                                userId = target.userId,
                                allowBackgroundKill = policy.softTrimAllowBackgroundKill,
                            )
                        ) {
                            lastSoftTrimMs[target] = now
                            val after = bridge.samplePackage(target.packageName, userId = target.userId)
                            val freed = (sample.totalPssKb - after.totalPssKb).coerceAtLeast(0L)
                            softTrimmedCount++
                            summedAppFreedKb += freed
                            cleanedEntries.add(target.key to freed)
                            recordTargetEvent(
                                target = target,
                                action = CleanupAction.SOFT_TRIM,
                                trigger = CleanupTrigger.MANUAL,
                                freedKb = freed,
                                timestampMs = now,
                            )
                        }
                    }
                    else -> Unit
                }
            }
        }

        var freedKb = summedAppFreedKb
        if (includeUnset && (forceStoppedCount > 0 || softTrimmedCount > 0)) {
            val memAfterApps = bridge.readMemoryOverview()
            val deltaMemAvailableKb = if (memBeforeApps != null) {
                (memAfterApps.memAvailableKb - memBeforeApps.memAvailableKb).coerceAtLeast(0L)
            } else {
                0L
            }
            freedKb = maxOf(summedAppFreedKb, deltaMemAvailableKb)
        }

        if (policy.autoStopSecondaryUsers || policy.screenOffStopSecondaryUsers) {
            val currentUser = bridge.getCurrentUserId()
            val users = bridge.listSecondaryUsers()
            for (u in users) {
                if (!u.running) {
                    secondaryUserLeftMs.remove(u.userId)
                    continue
                }
                if (!u.isFullSecondarySystem || !u.canStop || u.userId == currentUser) continue
                val memBefore = bridge.readMemoryOverview()
                if (!bridge.stopUser(u.userId)) continue
                secondaryUserLeftMs.remove(u.userId)
                val memAfter = bridge.readMemoryOverview()
                val deltaAvail = (memAfter.memAvailableKb - memBefore.memAvailableKb).coerceAtLeast(0L)
                val freed = maxOf(deltaAvail, u.totalPssKb.coerceAtLeast(0L))
                stoppedUsersCount++
                freedKb += freed
                val displayName = u.name.ifBlank { "User ${u.userId}" }
                val userLabel = "第二系统 · $displayName"
                cleanedEntries.add(userLabel to freed)
                HushLog.i("Policy", "Manual-rules stopped secondary user=${u.userId} ($displayName) freedKb=$freed")
                recordEvent(
                    packageName = "user:${u.userId}",
                    appLabel = userLabel,
                    action = CleanupAction.STOP_USER,
                    trigger = CleanupTrigger.MANUAL,
                    freedKb = freed,
                    timestampMs = now,
                )
            }
        }

        val cleanedLabels = cleanedEntries
            .sortedByDescending { it.second }
            .map { it.first }
            .distinct()
            .take(MAX_CLEANED_LABELS)

        HushLog.i(
            "Policy",
            "Manual run-rules-now includeUnset=${policy.quickCleanIncludeUnset} " +
                "forceStopped=$forceStoppedCount softTrimmed=$softTrimmedCount " +
                "stoppedUsers=$stoppedUsersCount skippedAudio=$skippedAudioCount " +
                "skippedAutoProtected=$skippedAutoProtectedCount freedKb=$freedKb",
        )
        return Result.success(
            RuleCleanupResult(
                forceStoppedCount = forceStoppedCount,
                softTrimmedCount = softTrimmedCount,
                stoppedUsersCount = stoppedUsersCount,
                skippedAudioCount = skippedAudioCount,
                freedKb = freedKb,
                cleanedLabels = cleanedLabels,
            ),
        )
    }

    private fun resolveEffectiveGroupsWithClones(
        snap: AppConfigSnapshot,
        clones: List<AppTarget>? = null,
    ): Map<AppTarget, AppGroup> {
        val effectiveGroups = snap.resolveEffectiveGroups().toMutableMap()
        if (snap.policy.softTrimIncludeDualSpace) {
            val cloneList = clones ?: bridge.listClonePackages()
            for (clone in cloneList) {
                if (clone !in effectiveGroups && effectiveGroups[AppTarget(clone.packageName, 0)] == AppGroup.SOFT_TRIM) {
                    effectiveGroups[clone] = AppGroup.SOFT_TRIM
                }
            }
        }
        return effectiveGroups
    }

    fun setRestriction(packageName: String, restriction: AppRestriction, userId: Int = 0): Result<Unit> {
        val target = AppTarget(packageName, userId)
        val group = config.resolveEffectiveGroups()[target] ?: AppGroup.UNSET
        if (restriction.hasAnyRestriction && SafetyGuardrails.isRestrictionBlocked(packageName, group)) {
            return Result.failure(SecurityException("保消息瘦身档与保护档不允许限制后台，以防漏消息"))
        }
        val ok = bridge.applyRestriction(packageName, restriction, userId = userId)
        if (!ok) {
            val reason = bridge.lastRestrictionError() ?: "修改 $packageName 的后台限制失败"
            return Result.failure(IllegalStateException(reason))
        }

        if (restriction.hasAnyRestriction) {
            restrictionLedger[target] = restriction
        } else {
            restrictionLedger.remove(target)
        }
        recordTargetEvent(
            target = target,
            action = CleanupAction.RESTRICT_CHANGED,
            trigger = CleanupTrigger.MANUAL,
            freedKb = 0L,
        )
        return Result.success(Unit)
    }

    fun restoreAllRestrictions(): Result<Int> {
        val targets = restrictionLedger.keys.toList()
        var restored = 0
        for (target in targets) {
            if (bridge.applyRestriction(target.packageName, AppRestriction(), userId = target.userId)) {
                restrictionLedger.remove(target)
                restored++
            }
        }
        recordEvent(
            packageName = SafetyGuardrails.SELF_PACKAGE,
            action = CleanupAction.RESTORE_ALL,
            trigger = CleanupTrigger.MANUAL,
            freedKb = 0L,
        )
        return Result.success(restored)
    }

    fun samplePackages(packages: List<String>): List<AppRuntimeSample> =
        sampleTargets(packages.map { AppTarget(it, 0) })

    fun sampleTargets(targets: List<AppTarget>): List<AppRuntimeSample> {
        if (targets.isEmpty()) return emptyList()
        val activeAudio = bridge.getActiveAudioTargets()
        val batch = bridge.sampleTargetsBatch(targets)
        return targets.map { target ->
            val sample = batch[target] ?: AppRuntimeSample(packageName = target.packageName, userId = target.userId)
            sample.copy(
                isPlayingAudio = target in activeAudio,
                lastForegroundMs = lastForegroundMs[target] ?: 0L,
            )
        }
    }

    fun listClonePackages(): List<AppTarget> = bridge.listClonePackages()

    fun readMemory(): MemoryOverview = bridge.readMemoryOverview()

    fun listSecondaryUsers(): List<SecondaryUserInfo> = bridge.listSecondaryUsers()

    fun manualStopUser(userId: Int): Result<Long> {
        if (userId <= 0) {
            return Result.failure(SecurityException("主系统用户受保护，不能停机"))
        }
        if (bridge.getCurrentUserId() == userId) {
            return Result.failure(IllegalStateException("当前正处于该空间中，请先切回主系统"))
        }
        val target = bridge.listSecondaryUsers().firstOrNull { it.userId == userId }
        if (target != null && !target.running) {
            secondaryUserLeftMs.remove(userId)
            return Result.success(0L)
        }
        val memBefore = bridge.readMemoryOverview()
        val ok = bridge.stopUser(userId)
        if (!ok) {
            HushLog.w("Policy", "manualStopUser($userId) failed")
            return Result.failure(IllegalStateException("停机第二系统 (User $userId) 失败"))
        }
        secondaryUserLeftMs.remove(userId)
        val memAfter = bridge.readMemoryOverview()
        val deltaAvail = (memAfter.memAvailableKb - memBefore.memAvailableKb).coerceAtLeast(0L)
        val freedKb = maxOf(deltaAvail, target?.totalPssKb ?: 0L)
        val displayName = target?.name?.ifBlank { "User $userId" } ?: "User $userId"
        HushLog.i("Policy", "Stopped secondary user=$userId ($displayName) freedKb=$freedKb trigger=MANUAL")
        recordEvent(
            packageName = "user:$userId",
            appLabel = "第二系统 · $displayName",
            action = CleanupAction.STOP_USER,
            trigger = CleanupTrigger.MANUAL,
            freedKb = freedKb,
        )
        return Result.success(freedKb)
    }

    private fun evaluateSecondaryUsers(
        policy: PolicyConfig,
        currentUser: Int,
        awake: Boolean,
        now: Long,
    ) {
        if (!policy.autoStopSecondaryUsers && !policy.screenOffStopSecondaryUsers) return
        val users = bridge.listSecondaryUsers()
        if (users.isEmpty()) {
            secondaryUserLeftMs.clear()
            return
        }
        val offSince = screenOffSinceMs
        for (u in users) {
            if (!u.running) {
                secondaryUserLeftMs.remove(u.userId)
                continue
            }
            // Auto-stop strictly targets full secondary systems, never user 0, active user, clone/Xspace, or Work Profile
            if (!u.canStop || u.userId == currentUser || !u.isFullSecondarySystem) continue

            if (!awake &&
                policy.screenOffStopSecondaryUsers &&
                offSince != null &&
                (now - offSince) >= policy.screenOffDelayMinutes * 60_000L
            ) {
                executeAutoStopUser(u, CleanupTrigger.SCREEN_OFF, now)
                continue
            }

            if (policy.autoStopSecondaryUsers) {
                val leftAt = secondaryUserLeftMs.putIfAbsent(u.userId, now) ?: now
                val delayMs = policy.secondaryUserStopDelayMinutes * 60_000L
                if (now - leftAt >= delayMs) {
                    executeAutoStopUser(u, CleanupTrigger.BACKGROUND_TIMEOUT, now)
                }
            }
        }
    }

    private fun executeAutoStopUser(user: SecondaryUserInfo, trigger: CleanupTrigger, now: Long) {
        val memBefore = bridge.readMemoryOverview()
        if (!bridge.stopUser(user.userId)) return
        secondaryUserLeftMs.remove(user.userId)
        val memAfter = bridge.readMemoryOverview()
        val deltaAvail = (memAfter.memAvailableKb - memBefore.memAvailableKb).coerceAtLeast(0L)
        val freedKb = maxOf(deltaAvail, user.totalPssKb)
        val displayName = user.name.ifBlank { "User ${user.userId}" }
        HushLog.i("Policy", "Auto-stopped secondary user=${user.userId} ($displayName) freedKb=$freedKb trigger=$trigger")
        recordEvent(
            packageName = "user:${user.userId}",
            appLabel = "第二系统 · $displayName",
            action = CleanupAction.STOP_USER,
            trigger = trigger,
            freedKb = freedKb,
            timestampMs = now,
        )
    }

    private fun runBatchCleanup(
        targets: Map<AppTarget, AppGroup>,
        samples: Map<AppTarget, AppRuntimeSample>,
        activeAudio: Set<AppTarget>,
        trigger: CleanupTrigger,
        policy: PolicyConfig,
        now: Long,
        ignoreForeground: Boolean,
        isAutoProtected: (AppTarget) -> Boolean = { false },
    ): Boolean {
        for ((target, group) in targets) {
            if (!ignoreForeground && isCurrentlyForeground(target)) continue
            if (SafetyGuardrails.isSystemProtected(target.packageName)) continue
            if (policy.exemptActiveAudio && target in activeAudio) {
                recordTargetEvent(target, groupToAction(group), trigger, 0L, skippedReason = "正在播放音频", timestampMs = now)
                continue
            }
            val sample = samples[target] ?: continue
            if (!sample.running) continue
            if (group == AppGroup.FORCE_STOP && isAutoProtected(target)) continue

            when (group) {
                AppGroup.FORCE_STOP -> {
                    val outcome = executeForceStop(
                        target = target,
                        beforePssKb = sample.totalPssKb,
                        trigger = trigger,
                        now = now,
                        ignoreForegroundWhenAsleep = ignoreForeground,
                    )
                    if (outcome == ForceStopOutcome.ABORT_BATCH_WOKEN) {
                        return false
                    }
                }
                AppGroup.SOFT_TRIM -> {
                    if (trigger == CleanupTrigger.SCREEN_OFF && ignoreForeground) {
                        val live = bridge.readLiveForegroundSnapshot()
                        if (!live.rawAvailable || live.isAwake) {
                            if (live.isAwake && live.foregroundTargets.isNotEmpty()) {
                                recordObservedForeground(live.foregroundTargets, bridge.nowMs())
                            }
                            HushLog.i(
                                "Policy",
                                "Aborted SCREEN_OFF batch before soft-trim ${target.key}: awake=${live.isAwake} liveFg=${formatTargets(live.foregroundTargets)}",
                            )
                            return false
                        }
                    }
                    executeSoftTrim(
                        target = target,
                        beforePssKb = sample.totalPssKb,
                        trigger = trigger,
                        now = now,
                        allowBackgroundKill = policy.softTrimAllowBackgroundKill,
                    )
                }
                else -> Unit
            }
        }
        return true
    }

    private fun evaluateMemoryPressure(
        targets: Map<AppTarget, AppGroup>,
        samples: Map<AppTarget, AppRuntimeSample>,
        alreadyEvicted: Set<AppTarget>,
        activeAudio: Set<AppTarget>,
        policy: PolicyConfig,
        now: Long,
        baselineExtraTargets: Set<AppTarget> = emptySet(),
        isAutoProtected: (AppTarget) -> Boolean = { false },
    ) {
        val mem = bridge.readMemoryOverview()
        val minAvailKb = policy.minAvailableRamMb * 1024L
        var lowAvailableRam = mem.memAvailableKb > 0L && mem.memAvailableKb < minAvailKb

        val allRunningForceStop = ArrayList<Pair<AppTarget, AppRuntimeSample>>()
        var managedPssTotalKb = 0L
        var hasRunningBaselineTarget = false
        for ((target, group) in targets) {
            if (group != AppGroup.FORCE_STOP) continue
            if (target in alreadyEvicted || isCurrentlyForeground(target)) continue
            if (SafetyGuardrails.isSystemProtected(target.packageName)) continue
            if (policy.exemptActiveAudio && target in activeAudio) continue
            val sample = samples[target] ?: continue
            if (!sample.running) continue

            managedPssTotalKb += sample.totalPssKb
            if (target in baselineExtraTargets) {
                hasRunningBaselineTarget = true
            }
            allRunningForceStop.add(target to sample)
        }

        val budgetKb = policy.managedBudgetMb * 1024L
        if (!lowAvailableRam && managedPssTotalKb <= budgetKb) return

        val runningForceStop = ArrayList<Pair<AppTarget, AppRuntimeSample>>(allRunningForceStop.size)
        if (hasRunningBaselineTarget) {
            managedPssTotalKb = 0L
            for (pair in allRunningForceStop) {
                val (target, sample) = pair
                if (target in baselineExtraTargets && isAutoProtected(target)) continue
                managedPssTotalKb += sample.totalPssKb
                val lastFg = lastForegroundMs[target] ?: now
                if (now - lastFg >= MIN_PRESSURE_GRACE_MS) {
                    runningForceStop.add(pair)
                }
            }
            if (!lowAvailableRam && managedPssTotalKb <= budgetKb) return
        } else {
            for (pair in allRunningForceStop) {
                val (target, _) = pair
                val lastFg = lastForegroundMs[target] ?: now
                if (now - lastFg >= MIN_PRESSURE_GRACE_MS) {
                    runningForceStop.add(pair)
                }
            }
        }

        runningForceStop.sortBy { (target, _) -> lastForegroundMs[target] ?: 0L }
        var remainingKb = managedPssTotalKb
        for ((target, sample) in runningForceStop) {
            val outcome = executeForceStop(
                target = target,
                beforePssKb = sample.totalPssKb,
                trigger = CleanupTrigger.MEMORY_PRESSURE,
                now = now,
                ignoreForegroundWhenAsleep = false,
            )
            if (outcome != ForceStopOutcome.STOPPED) continue
            remainingKb = (remainingKb - sample.totalPssKb).coerceAtLeast(0L)
            if (lowAvailableRam) {
                val updatedMem = bridge.readMemoryOverview()
                lowAvailableRam = updatedMem.memAvailableKb > 0L && updatedMem.memAvailableKb < minAvailKb
            }
            if (!lowAvailableRam && remainingKb <= budgetKb) break
        }

        if (lowAvailableRam) {
            val cooldownMs = policy.backgroundTimeoutMinutes * 60_000L
            for ((target, group) in targets) {
                if (group != AppGroup.SOFT_TRIM) continue
                if (isCurrentlyForeground(target)) continue
                if (policy.exemptActiveAudio && target in activeAudio) continue
                val lastFg = lastForegroundMs[target] ?: now
                if (now - lastFg < MIN_PRESSURE_GRACE_MS) continue
                val lastTrim = lastSoftTrimMs[target] ?: 0L
                if (now - lastTrim < cooldownMs) continue
                val sample = samples[target] ?: continue
                if (sample.running) {
                    executeSoftTrim(
                        target = target,
                        beforePssKb = sample.totalPssKb,
                        trigger = CleanupTrigger.MEMORY_PRESSURE,
                        now = now,
                        allowBackgroundKill = policy.softTrimAllowBackgroundKill,
                    )
                }
            }
        }
    }

    private enum class ForceStopOutcome {
        STOPPED,
        SKIPPED,
        ABORT_BATCH_WOKEN,
    }

    private sealed interface LiveGuardDecision {
        data class Allow(val liveAwake: Boolean, val liveFg: Set<AppTarget>) : LiveGuardDecision
        data class AbortTarget(val reason: String, val liveAwake: Boolean, val liveFg: Set<AppTarget>) : LiveGuardDecision
        data class AbortScreenOffBatch(val reason: String, val liveFg: Set<AppTarget>) : LiveGuardDecision
    }

    private fun recordObservedForeground(liveFgs: Set<AppTarget>, now: Long) {
        if (liveFgs.isEmpty()) return
        val prevSet = currentForegroundTargets
        for (prev in prevSet) {
            if (prev !in liveFgs) {
                lastForegroundMs[prev] = now
            }
        }
        val prevSingle = currentForeground
        if (prevSingle != null && prevSingle !in liveFgs) {
            lastForegroundMs[prevSingle] = now
        }
        for (fg in liveFgs) {
            lastForegroundMs[fg] = now
        }
        currentForegroundTargets = liveFgs
        currentForeground = liveFgs.first()
    }

    private fun isCurrentlyForeground(target: AppTarget): Boolean =
        target == currentForeground || target in currentForegroundTargets

    private fun checkLiveForceStopGuard(
        target: AppTarget,
        trigger: CleanupTrigger,
        ignoreForegroundWhenAsleep: Boolean,
    ): LiveGuardDecision {
        val live = bridge.readLiveForegroundSnapshot()
        val liveNow = bridge.nowMs()
        if (live.isAwake && live.foregroundTargets.isNotEmpty()) {
            recordObservedForeground(live.foregroundTargets, liveNow)
        }

        if (trigger == CleanupTrigger.SCREEN_OFF && ignoreForegroundWhenAsleep) {
            if (!live.rawAvailable) {
                HushLog.w(
                    "Policy",
                    "Aborted SCREEN_OFF force-stop (live guard) ${target.key}: live power/foreground state unavailable",
                )
                return LiveGuardDecision.AbortScreenOffBatch("实时亮屏状态不可用", live.foregroundTargets)
            }
            if (live.isAwake) {
                HushLog.i(
                    "Policy",
                    "Aborted SCREEN_OFF batch (live guard) before ${target.key}: screen woke up liveFg=${formatTargets(live.foregroundTargets)}",
                )
                return LiveGuardDecision.AbortScreenOffBatch("息屏清理中途检测到亮屏", live.foregroundTargets)
            }
            return LiveGuardDecision.Allow(liveAwake = false, liveFg = live.foregroundTargets)
        }

        if (!live.rawAvailable) {
            HushLog.w(
                "Policy",
                "Aborted force-stop (live guard) ${target.key} trigger=$trigger reason=live-snapshot-unavailable",
            )
            return LiveGuardDecision.AbortTarget("实时前台采样不可用", live.isAwake, live.foregroundTargets)
        }

        if (target in live.foregroundTargets) {
            lastForegroundMs[target] = liveNow
            HushLog.i(
                "Policy",
                "Aborted force-stop (live guard) ${target.key} trigger=$trigger reason=live-foreground liveAwake=${live.isAwake} liveFg=${formatTargets(live.foregroundTargets)}",
            )
            return LiveGuardDecision.AbortTarget("目标正在前台/焦点窗口", live.isAwake, live.foregroundTargets)
        }

        if (trigger != CleanupTrigger.MANUAL && live.isAwake && live.foregroundTargets.isEmpty()) {
            // Fail-safe during app-launch/app-switch transitions where no activity/window has settled yet.
            HushLog.i(
                "Policy",
                "Aborted force-stop (live guard) ${target.key} trigger=$trigger reason=empty-foreground-while-awake",
            )
            return LiveGuardDecision.AbortTarget("亮屏切换过渡期前台未知", true, emptySet())
        }

        return LiveGuardDecision.Allow(liveAwake = live.isAwake, liveFg = live.foregroundTargets)
    }

    private fun executeForceStop(
        target: AppTarget,
        beforePssKb: Long,
        trigger: CleanupTrigger,
        now: Long,
        ignoreForegroundWhenAsleep: Boolean = false,
    ): ForceStopOutcome {
        val guard = checkLiveForceStopGuard(target, trigger, ignoreForegroundWhenAsleep)
        when (guard) {
            is LiveGuardDecision.AbortScreenOffBatch -> return ForceStopOutcome.ABORT_BATCH_WOKEN
            is LiveGuardDecision.AbortTarget -> return ForceStopOutcome.SKIPPED
            is LiveGuardDecision.Allow -> Unit
        }
        val bgAgeSec = lastForegroundMs[target]?.let { ((now - it) / 1000L).coerceAtLeast(0L) } ?: -1L
        if (bridge.forceStop(target.packageName, userId = target.userId)) {
            // Clear stale foreground timestamp immediately so a future cold launch can NEVER
            // inherit an hours-old timestamp and get insta-killed before the timeout window!
            lastForegroundMs.remove(target)
            lastSoftTrimMs.remove(target)
            HushLog.i(
                "Policy",
                "Force-stopped ${target.key} trigger=$trigger pssKb=${beforePssKb.coerceAtLeast(0L)} " +
                    "bgAgeSec=$bgAgeSec liveAwake=${guard.liveAwake} liveFg=${formatTargets(guard.liveFg)}",
            )
            recordTargetEvent(
                target = target,
                action = CleanupAction.FORCE_STOP,
                trigger = trigger,
                freedKb = beforePssKb.coerceAtLeast(0L),
                timestampMs = now,
            )
            return ForceStopOutcome.STOPPED
        }
        return ForceStopOutcome.SKIPPED
    }

    private fun executeSoftTrim(
        target: AppTarget,
        beforePssKb: Long,
        trigger: CleanupTrigger,
        now: Long,
        allowBackgroundKill: Boolean,
    ) {
        if (trigger != CleanupTrigger.SCREEN_OFF) {
            val live = bridge.readLiveForegroundSnapshot()
            if (live.isAwake && live.foregroundTargets.isNotEmpty()) {
                recordObservedForeground(live.foregroundTargets, bridge.nowMs())
            }
            if (target in live.foregroundTargets) {
                HushLog.i(
                    "Policy",
                    "Aborted soft-trim (live guard) ${target.key} trigger=$trigger liveFg=${formatTargets(live.foregroundTargets)}",
                )
                return
            }
        }
        if (bridge.softTrim(target.packageName, userId = target.userId, allowBackgroundKill = allowBackgroundKill)) {
            lastSoftTrimMs[target] = now
            val after = bridge.samplePackage(target.packageName, userId = target.userId)
            val freed = (beforePssKb - after.totalPssKb).coerceAtLeast(0L)
            recordTargetEvent(
                target = target,
                action = CleanupAction.SOFT_TRIM,
                trigger = trigger,
                freedKb = freed,
                timestampMs = now,
            )
        }
    }

    private fun formatTargets(targets: Set<AppTarget>): String =
        if (targets.isEmpty()) "[]" else targets.joinToString(prefix = "[", postfix = "]") { it.key }

    private fun groupToAction(group: AppGroup): CleanupAction =
        if (group == AppGroup.SOFT_TRIM) CleanupAction.SOFT_TRIM else CleanupAction.FORCE_STOP

    private fun recordTargetEvent(
        target: AppTarget,
        action: CleanupAction,
        trigger: CleanupTrigger,
        freedKb: Long,
        skippedReason: String? = null,
        timestampMs: Long = bridge.nowMs(),
    ) {
        val defaultLabel = if (target.isDualSpace) "${target.packageName} (双开)" else target.packageName
        recordEvent(
            packageName = target.key,
            appLabel = defaultLabel,
            action = action,
            trigger = trigger,
            freedKb = freedKb,
            skippedReason = skippedReason,
            timestampMs = timestampMs,
        )
    }

    private fun recordEvent(
        packageName: String,
        action: CleanupAction,
        trigger: CleanupTrigger,
        freedKb: Long,
        skippedReason: String? = null,
        timestampMs: Long = bridge.nowMs(),
        appLabel: String = packageName,
    ) {
        synchronized(lock) {
            if (eventLog.size >= MAX_LOG_ENTRIES) {
                eventLog.removeFirst()
            }
            eventLog.addLast(
                CleanupEvent(
                    id = eventIdGen.getAndIncrement(),
                    timestampMs = timestampMs,
                    packageName = packageName,
                    appLabel = appLabel,
                    action = action,
                    trigger = trigger,
                    freedKb = freedKb,
                    skippedReason = skippedReason,
                )
            )
        }
    }

    private fun startOfDayMs(nowMs: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = nowMs
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    companion object {
        const val MAX_LOG_ENTRIES = 200
        const val MIN_PRESSURE_GRACE_MS = 60_000L
        const val PACKAGE_CACHE_TTL_MS = 45_000L
        const val MAX_CLEANED_LABELS = 12
    }
}
