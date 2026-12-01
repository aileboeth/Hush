package com.aileboeth.hush.daemon

import com.aileboeth.hush.contract.AppConfigSnapshot
import com.aileboeth.hush.contract.AppGroup
import com.aileboeth.hush.contract.AppKey
import com.aileboeth.hush.contract.AppRestriction
import com.aileboeth.hush.contract.AppRuntimeSample
import com.aileboeth.hush.contract.AppTarget
import com.aileboeth.hush.contract.CleanupAction
import com.aileboeth.hush.contract.CleanupTrigger
import com.aileboeth.hush.contract.CustomAppGroup
import com.aileboeth.hush.contract.MemoryOverview
import com.aileboeth.hush.contract.PolicyConfig
import com.aileboeth.hush.contract.SecondaryUserInfo
import com.aileboeth.hush.contract.StandbyBucket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyEngineTest {

    private class FakeBridge : SystemBridge {
        var timeMs: Long = 1_700_000_000_000L
        var fgPkg: String? = "com.bbk.launcher2"
        var fgTarget: AppTarget? = null
        var awake: Boolean = true
        var activeAudio: Set<String> = emptySet()
        var audioTargetsOverride: Set<AppTarget>? = null
        var protectedActive: Set<AppTarget> = emptySet()
        var clonePackages: List<AppTarget> = emptyList()
        var memory: MemoryOverview = MemoryOverview(
            memTotalKb = 11_500_000L,
            memAvailableKb = 4_000_000L,
            memFreeKb = 600_000L,
            swapTotalKb = 12_000_000L,
            swapFreeKb = 6_000_000L,
        )
        val runningPss = LinkedHashMap<String, Long>()
        val forceStopped = ArrayList<String>()
        val softTrimmed = ArrayList<String>()
        val softTrimCalls = ArrayList<Pair<String, Boolean>>()
        val restrictions = LinkedHashMap<String, AppRestriction>()
        var activeUserId: Int = 0
        val secondaryUsers = ArrayList<SecondaryUserInfo>()
        val stoppedUsers = ArrayList<Int>()
        var sampleCalls: Int = 0
        var protectedActiveQueries: Int = 0
        var killAllCalls: Int = 0
        var killAllExtraFreedKb: Long = 0L
        var liveRawAvailable: Boolean = true
        var fgTargetsOverride: Set<AppTarget>? = null
        var onBeforeSampleBatch: (() -> Unit)? = null

        override fun nowMs(): Long = timeMs
        override fun currentPid(): Int = 4242
        override fun currentUid(): Int = 2000
        override fun getSelfApkPath(): String = "/data/app/com.aileboeth.hush/base.apk"
        override fun readMemoryOverview(): MemoryOverview = memory
        override fun getForegroundPackage(): String? = fgPkg
        override fun getForegroundTarget(): AppTarget? = fgTarget ?: super.getForegroundTarget()
        override fun getForegroundTargets(): Set<AppTarget> =
            fgTargetsOverride ?: super.getForegroundTargets()
        override fun isScreenAwake(): Boolean = awake
        override fun readLiveForegroundSnapshot(): LiveForegroundSnapshot =
            LiveForegroundSnapshot(
                isAwake = awake,
                foregroundTargets = getForegroundTargets(),
                rawAvailable = liveRawAvailable,
            )
        override fun getActiveAudioPackages(): Set<String> = activeAudio
        override fun getActiveAudioTargets(): Set<AppTarget> = audioTargetsOverride ?: super.getActiveAudioTargets()
        override fun getProtectedActiveTargets(): Set<AppTarget> {
            protectedActiveQueries++
            return protectedActive
        }
        override fun listUserPackages(): Set<String> = runningPss.keys.filter { '@' !in it }.toSet()
        override fun listClonePackages(): List<AppTarget> = clonePackages

        override fun sampleTargetsBatch(
            targets: List<AppTarget>,
            includeRestrictions: Boolean,
        ): Map<AppTarget, AppRuntimeSample> {
            onBeforeSampleBatch?.invoke()
            return super.sampleTargetsBatch(targets, includeRestrictions)
        }

        override fun samplePackage(packageName: String, userId: Int): AppRuntimeSample {
            sampleCalls++
            val key = AppKey.encode(packageName, userId)
            val pss = runningPss[key] ?: 0L
            return AppRuntimeSample(
                packageName = packageName,
                userId = userId,
                running = pss > 0L,
                totalPssKb = pss,
                swapPssKb = pss / 2,
                processCount = if (pss > 0L) 2 else 0,
                restriction = restrictions[key] ?: AppRestriction(),
                standbyBucket = if (restrictions[key]?.restrictedBucket == true) {
                    StandbyBucket.RESTRICTED
                } else {
                    StandbyBucket.ACTIVE
                },
            )
        }

        override fun forceStop(packageName: String, userId: Int): Boolean {
            val key = AppKey.encode(packageName, userId)
            forceStopped.add(key)
            runningPss.remove(key)
            return true
        }

        override fun softTrim(packageName: String, userId: Int, allowBackgroundKill: Boolean): Boolean {
            val key = AppKey.encode(packageName, userId)
            softTrimmed.add(key)
            softTrimCalls.add(key to allowBackgroundKill)
            val before = runningPss[key] ?: 0L
            runningPss[key] = (before * 60) / 100 // simulate 40% cache shed while staying alive
            return true
        }

        override fun killAllBackgroundProcesses(): Boolean {
            killAllCalls++
            if (killAllExtraFreedKb > 0L) {
                memory = memory.copy(memAvailableKb = memory.memAvailableKb + killAllExtraFreedKb)
            }
            return true
        }

        override fun applyRestriction(packageName: String, restriction: AppRestriction, userId: Int): Boolean {
            restrictions[AppKey.encode(packageName, userId)] = restriction
            return true
        }

        override fun readRestriction(packageName: String, userId: Int): Pair<AppRestriction, StandbyBucket> {
            val r = restrictions[AppKey.encode(packageName, userId)] ?: AppRestriction()
            val b = if (r.restrictedBucket) StandbyBucket.RESTRICTED else StandbyBucket.ACTIVE
            return r to b
        }

        override fun getCurrentUserId(): Int = activeUserId

        override fun listSecondaryUsers(): List<SecondaryUserInfo> =
            secondaryUsers.map { it.copy(isCurrent = it.userId == activeUserId) }

        override fun stopUser(userId: Int): Boolean {
            if (userId <= 0 || userId == activeUserId) return false
            stoppedUsers.add(userId)
            val idx = secondaryUsers.indexOfFirst { it.userId == userId }
            if (idx >= 0) {
                val u = secondaryUsers[idx]
                memory = memory.copy(memAvailableKb = memory.memAvailableKb + u.totalPssKb)
                secondaryUsers[idx] = u.copy(running = false, processCount = 0, totalPssKb = 0L, swapPssKb = 0L)
            }
            return true
        }
    }

    @Test
    fun backgroundTimeoutForceStopsManagedAndSoftTrimsMessagingWithoutKillingPush() {
        val bridge = FakeBridge()
        bridge.runningPss["com.example.video"] = 1_200_000L
        bridge.runningPss["com.example.chat"] = 700_000L
        bridge.runningPss["com.example.vault"] = 100_000L

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf(
                    "com.example.video" to AppGroup.FORCE_STOP,
                    "com.example.chat" to AppGroup.SOFT_TRIM,
                    "com.example.vault" to AppGroup.PROTECTED,
                ),
                policy = PolicyConfig(
                    backgroundTimeoutMinutes = 3,
                    memoryPressureEnabled = false,
                ),
            ),
        )

        // User opens video app then switches away
        bridge.fgPkg = "com.example.video"
        engine.tick()
        bridge.fgPkg = "com.example.chat"
        bridge.timeMs += 10_000L
        engine.tick()
        bridge.fgPkg = "com.bbk.launcher2"
        bridge.timeMs += 10_000L
        engine.tick()

        // Only 1 minute elapsed -> nothing killed yet
        bridge.timeMs += 60_000L
        engine.tick()
        assertTrue(bridge.forceStopped.isEmpty())
        assertTrue(bridge.softTrimmed.isEmpty())

        // 4 minutes elapsed -> video force-stopped, chat ONLY soft-trimmed, vault untouched
        bridge.timeMs += 3 * 60_000L
        engine.tick()
        assertEquals(listOf("com.example.video"), bridge.forceStopped)
        assertEquals(listOf("com.example.chat"), bridge.softTrimmed)
        assertTrue(bridge.runningPss.containsKey("com.example.chat")) // still alive for push!
        assertTrue(bridge.runningPss.containsKey("com.example.vault"))

        val logs = engine.getLogs()
        assertEquals(2, logs.size)
        assertTrue(logs.any { it.packageName == "com.example.video" && it.action == CleanupAction.FORCE_STOP })
        assertTrue(logs.any { it.packageName == "com.example.chat" && it.action == CleanupAction.SOFT_TRIM && it.freedKb > 0 })
    }

    @Test
    fun activeAudioExemptionProtectsAudiobookAppDuringScreenOff() {
        val bridge = FakeBridge()
        bridge.runningPss["com.example.reader"] = 650_000L
        bridge.runningPss["com.example.shop"] = 700_000L
        bridge.activeAudio = setOf("com.example.reader")

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf(
                    "com.example.reader" to AppGroup.FORCE_STOP,
                    "com.example.shop" to AppGroup.FORCE_STOP,
                ),
                policy = PolicyConfig(
                    exemptActiveAudio = true,
                    screenOffCleanupEnabled = true,
                    screenOffDelayMinutes = 2,
                    memoryPressureEnabled = false,
                ),
            ),
        )

        bridge.awake = false
        engine.tick()
        bridge.timeMs += 3 * 60_000L
        engine.tick()

        assertEquals(listOf("com.example.shop"), bridge.forceStopped)
        assertTrue(bridge.runningPss.containsKey("com.example.reader"))
        val skippedLog = engine.getLogs().firstOrNull { it.packageName == "com.example.reader" }
        assertTrue(skippedLog?.skippedReason != null)
        assertEquals(CleanupTrigger.SCREEN_OFF, skippedLog?.trigger)
    }

    @Test
    fun memoryPressureEvictsLeastRecentlyUsedManagedAppFirst() {
        val bridge = FakeBridge()
        bridge.runningPss["com.example.old"] = 800_000L
        bridge.runningPss["com.example.recent"] = 700_000L

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf(
                    "com.example.old" to AppGroup.FORCE_STOP,
                    "com.example.recent" to AppGroup.FORCE_STOP,
                ),
                policy = PolicyConfig(
                    backgroundTimeoutMinutes = 30, // high so timeout does not trigger
                    memoryPressureEnabled = true,
                    managedBudgetMb = 1000, // 1500MB total exceeds 1000MB budget
                ),
            ),
        )

        bridge.fgPkg = "com.example.old"
        engine.tick()
        bridge.timeMs += 10_000L
        bridge.fgPkg = "com.example.recent"
        engine.tick()
        bridge.timeMs += 10_000L
        bridge.fgPkg = "com.bbk.launcher2"
        engine.tick()

        // Within 60s minimum grace window -> neither app should be insta-killed
        assertTrue(bridge.forceStopped.isEmpty())

        // After 65s grace window -> evicting `old` (800MB) drops remaining managed PSS to 700MB <= 1000MB budget, so `recent` stays!
        bridge.timeMs += 65_000L
        engine.tick()
        assertEquals(listOf("com.example.old"), bridge.forceStopped)
        assertTrue(bridge.runningPss.containsKey("com.example.recent"))
    }

    @Test
    fun restrictionsBlockedForSoftTrimAndRestoredCleanlyForForceStop() {
        val bridge = FakeBridge()
        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf(
                    "com.example.chat" to AppGroup.SOFT_TRIM,
                    "com.example.shop" to AppGroup.FORCE_STOP,
                ),
            ),
        )

        val blocked = engine.setRestriction(
            "com.example.chat",
            AppRestriction(restrictBackground = true),
        )
        assertTrue(blocked.isFailure)

        val allowed = engine.setRestriction(
            "com.example.shop",
            AppRestriction(restrictBackground = true, restrictWakeLock = true, restrictedBucket = true, disableApp = true),
        )
        assertTrue(allowed.isSuccess)
        assertTrue(bridge.restrictions["com.example.shop"]?.hasAnyRestriction == true)
        assertTrue(bridge.restrictions["com.example.shop"]?.disableApp == true)

        // Critical installer package must always be blocked from disabling/restricting
        assertTrue(
            engine.setRestriction(
                "com.android.packageinstaller",
                AppRestriction(disableApp = true),
            ).isFailure,
        )

        val restored = engine.restoreAllRestrictions()
        assertEquals(1, restored.getOrThrow())
        assertFalse(bridge.restrictions["com.example.shop"]?.hasAnyRestriction == true)
        assertFalse(bridge.restrictions["com.example.shop"]?.disableApp == true)
    }

    @Test
    fun autoStopsFullSecondarySystemAfterLeaveDelayWhileProtectingActiveAndCloneUsers() {
        val bridge = FakeBridge()
        bridge.secondaryUsers.addAll(
            listOf(
                SecondaryUserInfo(
                    userId = 10,
                    name = "cys",
                    running = true,
                    processCount = 51,
                    totalPssKb = 840_000L,
                    swapPssKb = 600_000L,
                ),
                SecondaryUserInfo(
                    userId = 999,
                    name = "应用分身",
                    running = true,
                    processCount = 4,
                    totalPssKb = 180_000L,
                    isCloneProfile = true,
                ),
            ),
        )
        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                // Deliberately ZERO managed apps to prove secondary-user stop works standalone!
                appGroups = emptyMap(),
                policy = PolicyConfig(
                    enabled = true,
                    autoStopSecondaryUsers = true,
                    secondaryUserStopDelayMinutes = 2,
                    screenOffStopSecondaryUsers = true,
                ),
            ),
        )

        // While user is actively inside User 10 -> MUST NOT stop it
        bridge.activeUserId = 10
        engine.tick()
        bridge.timeMs += 5 * 60_000L
        engine.tick()
        assertTrue(bridge.stoppedUsers.isEmpty())
        assertTrue(engine.manualStopUser(10).isFailure)
        assertTrue(engine.manualStopUser(0).isFailure)

        // User switches back to primary (User 0) -> starts 2-minute countdown
        bridge.activeUserId = 0
        engine.tick()
        bridge.timeMs += 60_000L // only 1 minute -> still waiting
        engine.tick()
        assertTrue(bridge.stoppedUsers.isEmpty())

        // 2 minutes elapsed -> User 10 stopped cleanly, User 999 clone untouched!
        bridge.timeMs += 65_000L
        engine.tick()
        assertEquals(listOf(10), bridge.stoppedUsers)
        assertTrue(bridge.secondaryUsers.first { it.userId == 999 }.running)

        val log = engine.getLogs().firstOrNull()
        assertEquals(CleanupAction.STOP_USER, log?.action)
        assertEquals("第二系统 · cys", log?.appLabel)
        assertEquals(840_000L, log?.freedKb)
        val (todayCount, todayFreed) = engine.getTodayStats()
        assertEquals(1, todayCount)
        assertEquals(840_000L, todayFreed)
    }

    @Test
    fun customGroupBatchForceStopAndDualSpaceIsolationWorkCleanly() {
        val bridge = FakeBridge()
        bridge.runningPss["com.tencent.mm"] = 600_000L
        bridge.runningPss["com.tencent.mm@999"] = 450_000L
        bridge.runningPss["com.example.shop"] = 300_000L

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                customGroups = listOf(
                    CustomAppGroup(
                        id = "g1",
                        name = "强杀组A",
                        action = AppGroup.FORCE_STOP,
                        appKeys = listOf("com.tencent.mm@999", "com.example.shop", "com.android.systemui"),
                    ),
                ),
            ),
        )

        // Manual batch force-stop kills dual WeChat (999) + shop, skips systemui, leaves main WeChat (0) untouched!
        val res = engine.manualForceStopBatch(
            listOf(
                AppTarget("com.tencent.mm", 999),
                AppTarget("com.example.shop", 0),
                AppTarget("com.android.systemui", 0),
                AppTarget("com.example.stopped", 0),
            ),
        ).getOrThrow()

        assertEquals(2, res.affectedCount)
        assertEquals(1, res.skippedCount)
        assertEquals(750_000L, res.freedKb)
        assertTrue(bridge.runningPss.containsKey("com.tencent.mm"))
        assertFalse(bridge.runningPss.containsKey("com.tencent.mm@999"))
        assertFalse(bridge.runningPss.containsKey("com.example.shop"))

        // Batch soft-trim on main WeChat trims 40% while keeping it alive
        val trimRes = engine.manualSoftTrimBatch(listOf(AppTarget("com.tencent.mm", 0))).getOrThrow()
        assertEquals(1, trimRes.affectedCount)
        assertEquals(240_000L, trimRes.freedKb)
        assertTrue(bridge.runningPss.containsKey("com.tencent.mm"))
    }

    @Test
    fun entersLowPowerSleepAfterScreenOffCleanupAndResumesOnWake() {
        val bridge = FakeBridge()
        bridge.awake = false
        bridge.runningPss["com.example.shop"] = 300_000L
        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf("com.example.shop" to AppGroup.FORCE_STOP),
                policy = PolicyConfig(screenOffCleanupEnabled = true, screenOffDelayMinutes = 2, memoryPressureEnabled = false),
            ),
        )

        engine.tick() // starts screen-off timer
        bridge.timeMs += 3 * 60_000L
        engine.tick() // executes screen-off cleanup and enters sleep
        assertTrue(engine.isScreenOffSleeping)
        assertEquals(listOf("com.example.shop"), bridge.forceStopped)
        val callsAtSleep = bridge.sampleCalls

        // Subsequent screen-off ticks must NOT sample apps repeatedly
        bridge.timeMs += 5 * 60_000L
        engine.tick()
        bridge.timeMs += 5 * 60_000L
        engine.tick()
        assertEquals(callsAtSleep, bridge.sampleCalls)

        // Screen wakes up -> exits sleep cleanly
        bridge.awake = true
        bridge.timeMs += 60_000L
        engine.tick()
        assertFalse(engine.isScreenOffSleeping)
        assertTrue(bridge.sampleCalls > callsAtSleep)
    }

    @Test
    fun manualRunRulesNowRunsEvenWhenAutoPolicyDisabledAndHonorsSafetyGuardrails() {
        val bridge = FakeBridge()
        bridge.fgPkg = "com.example.fgapp"
        bridge.runningPss["com.example.fgapp"] = 500_000L
        bridge.runningPss["com.example.video"] = 1_200_000L
        bridge.runningPss["com.example.audio"] = 600_000L
        bridge.runningPss["com.example.chat"] = 700_000L
        bridge.runningPss["com.example.vault"] = 150_000L
        bridge.runningPss["com.example.unset"] = 250_000L
        bridge.runningPss["com.android.systemui"] = 400_000L
        // Stopped app listed in activeAudio must NOT be counted as skippedAudioCount
        bridge.activeAudio = setOf("com.example.audio", "com.example.stoppedaudio")
        bridge.secondaryUsers.addAll(
            listOf(
                SecondaryUserInfo(
                    userId = 10,
                    name = "第二空间",
                    running = true,
                    processCount = 42,
                    totalPssKb = 840_000L,
                ),
                SecondaryUserInfo(
                    userId = 999,
                    name = "应用分身",
                    running = true,
                    processCount = 5,
                    totalPssKb = 180_000L,
                    isCloneProfile = true,
                ),
                SecondaryUserInfo(
                    userId = 11,
                    name = "工作资料",
                    running = true,
                    processCount = 8,
                    totalPssKb = 220_000L,
                    isManagedProfile = true,
                ),
            ),
        )

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf(
                    "com.example.fgapp" to AppGroup.FORCE_STOP,
                    "com.example.video" to AppGroup.FORCE_STOP,
                    "com.example.audio" to AppGroup.FORCE_STOP,
                    "com.example.stoppedaudio" to AppGroup.FORCE_STOP,
                    "com.example.chat" to AppGroup.SOFT_TRIM,
                    "com.example.vault" to AppGroup.PROTECTED,
                    "com.example.unset" to AppGroup.UNSET,
                    "com.android.systemui" to AppGroup.FORCE_STOP,
                ),
                policy = PolicyConfig(
                    enabled = false, // Auto policy disabled; manual trigger MUST still run!
                    backgroundTimeoutMinutes = 30,
                    exemptActiveAudio = true,
                    autoStopSecondaryUsers = true,
                    screenOffStopSecondaryUsers = false,
                    quickCleanIncludeUnset = false, // Strict rules-only mode leaves UNSET untouched
                ),
            ),
        )

        // Pre-trim chat 5 seconds ago to prove manualRunRulesNow ignores soft-trim cooldown
        assertTrue(engine.manualSoftTrim("com.example.chat").isSuccess)
        // Remaining PSS of chat after 40% trim: 420_000 KB; next trim will shed 40% = 168_000 KB
        bridge.softTrimmed.clear()
        engine.clearLogs()
        bridge.timeMs += 5_000L

        val res = engine.manualRunRulesNow().getOrThrow()

        assertEquals(1, res.forceStoppedCount)
        assertEquals(1, res.softTrimmedCount)
        assertEquals(1, res.stoppedUsersCount)
        assertEquals(1, res.skippedAudioCount)
        assertEquals(3, res.totalAffectedCount)
        assertEquals(1_200_000L + 168_000L + 840_000L, res.freedKb)
        assertEquals(0, bridge.killAllCalls)
        assertEquals(
            listOf("com.example.video", "第二系统 · 第二空间", "com.example.chat"),
            res.cleanedLabels,
        )

        assertEquals(listOf("com.example.video"), bridge.forceStopped)
        assertEquals(listOf("com.example.chat"), bridge.softTrimmed)
        assertEquals(listOf(10), bridge.stoppedUsers)

        // Foreground, audio-playing, soft-trimmed, protected, unset, and systemui all survive
        assertTrue(bridge.runningPss.containsKey("com.example.fgapp"))
        assertTrue(bridge.runningPss.containsKey("com.example.audio"))
        assertTrue(bridge.runningPss.containsKey("com.example.chat"))
        assertTrue(bridge.runningPss.containsKey("com.example.vault"))
        assertTrue(bridge.runningPss.containsKey("com.example.unset"))
        assertTrue(bridge.runningPss.containsKey("com.android.systemui"))
        assertTrue(bridge.secondaryUsers.first { it.userId == 999 }.running)
        assertTrue(bridge.secondaryUsers.first { it.userId == 11 }.running)

        val logs = engine.getLogs()
        assertEquals(4, logs.size)
        assertTrue(logs.all { it.trigger == CleanupTrigger.MANUAL })
        assertTrue(logs.any { it.packageName == "com.example.video" && it.action == CleanupAction.FORCE_STOP && it.freedKb == 1_200_000L })
        assertTrue(logs.any { it.packageName == "com.example.chat" && it.action == CleanupAction.SOFT_TRIM && it.freedKb == 168_000L })
        assertTrue(logs.any { it.packageName == "com.example.audio" && it.action == CleanupAction.FORCE_STOP && it.skippedReason == "正在播放音频" && it.freedKb == 0L })
        assertTrue(logs.any { it.packageName == "user:10" && it.action == CleanupAction.STOP_USER && it.freedKb == 840_000L })

        val (todayCount, todayFreed) = engine.getTodayStats()
        assertEquals(3, todayCount)
        assertEquals(res.freedKb, todayFreed)
    }

    @Test
    fun manualRunRulesNowRespectsCloneInheritanceCustomGroupsAudioToggleAndSecondaryUserFlags() {
        val bridge = FakeBridge()
        bridge.fgTarget = AppTarget("com.example.dual", 999)
        bridge.runningPss["com.tencent.mm"] = 500_000L
        bridge.runningPss["com.tencent.mm@999"] = 400_000L
        bridge.runningPss["com.example.dual@999"] = 350_000L
        bridge.runningPss["com.example.customkill"] = 300_000L
        bridge.runningPss["com.example.audio"] = 200_000L
        bridge.activeAudio = setOf("com.example.audio")
        bridge.clonePackages = listOf(
            AppTarget("com.tencent.mm", 999),
            AppTarget("com.example.dual", 999),
        )
        bridge.secondaryUsers.add(
            SecondaryUserInfo(userId = 10, name = "副空间", running = true, processCount = 12, totalPssKb = 500_000L),
        )

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf(
                    "com.tencent.mm" to AppGroup.SOFT_TRIM,
                    "com.example.audio" to AppGroup.FORCE_STOP,
                ),
                customGroups = listOf(
                    CustomAppGroup(
                        id = "cg1",
                        name = "批量清理",
                        action = AppGroup.FORCE_STOP,
                        appKeys = listOf("com.example.customkill", "com.example.dual@999"),
                    ),
                ),
                policy = PolicyConfig(
                    enabled = false,
                    exemptActiveAudio = false, // Audio exemption off -> should kill audio app
                    softTrimIncludeDualSpace = true, // Clone inherits SOFT_TRIM from primary
                    autoStopSecondaryUsers = false,
                    screenOffStopSecondaryUsers = false, // Both secondary flags off -> user 10 untouched
                ),
            ),
        )

        val first = engine.manualRunRulesNow().getOrThrow()
        assertEquals(2, first.forceStoppedCount) // customkill + audio
        assertEquals(2, first.softTrimmedCount) // com.tencent.mm + com.tencent.mm@999
        assertEquals(0, first.stoppedUsersCount)
        assertEquals(0, first.skippedAudioCount)
        assertEquals(300_000L + 200_000L + 200_000L + 160_000L, first.freedKb)
        assertTrue(bridge.runningPss.containsKey("com.example.dual@999")) // live foreground dual app protected
        assertTrue(bridge.stoppedUsers.isEmpty())

        // Now enable screenOffStopSecondaryUsers only, while user 10 is CURRENT -> still protected!
        engine.updateConfig(
            engine.getConfig().copy(
                policy = engine.getConfig().policy.copy(screenOffStopSecondaryUsers = true),
            ),
        )
        bridge.activeUserId = 10
        val whileInSecondary = engine.manualRunRulesNow().getOrThrow()
        assertEquals(0, whileInSecondary.stoppedUsersCount)
        assertTrue(bridge.stoppedUsers.isEmpty())

        // Switch back to user 0 -> secondary user 10 is now stopped immediately
        bridge.activeUserId = 0
        val afterSwitchBack = engine.manualRunRulesNow().getOrThrow()
        assertEquals(1, afterSwitchBack.stoppedUsersCount)
        assertEquals(listOf(10), bridge.stoppedUsers)
    }

    @Test
    fun manualRunRulesNowQuickCleanIncludeUnsetStopsUnsetAppsAndFlushesCacheSafely() {
        val bridge = FakeBridge()
        bridge.fgPkg = "com.example.fg_unset"
        bridge.runningPss["com.example.fg_unset"] = 500_000L
        bridge.runningPss["com.example.video"] = 1_100_000L
        bridge.runningPss["com.example.unset_big"] = 900_000L
        bridge.runningPss["com.example.unset_music"] = 350_000L
        bridge.runningPss["com.mcp.server.violet"] = 280_000L
        bridge.runningPss["com.example.locked_app"] = 320_000L
        bridge.runningPss["com.example.unset_clone@999"] = 450_000L
        bridge.runningPss["com.tencent.mm"] = 600_000L
        bridge.runningPss["com.tencent.mm@999"] = 500_000L
        bridge.runningPss["com.example.vault"] = 200_000L
        bridge.runningPss["com.aileboeth.hush"] = 120_000L
        bridge.runningPss["com.android.systemui"] = 400_000L
        bridge.activeAudio = setOf("com.example.unset_music")
        // Foreground-service (Violet MCP) & Recents-locked apps MUST be auto-protected when UNSET!
        bridge.protectedActive = setOf(
            AppTarget("com.mcp.server.violet", 0),
            AppTarget("com.example.locked_app", 0),
            // Explicit FORCE_STOP app still respects user's explicit rule even if listed here
            AppTarget("com.example.video", 0),
        )
        bridge.clonePackages = listOf(
            AppTarget("com.tencent.mm", 999),
            AppTarget("com.example.unset_clone", 999),
        )
        bridge.secondaryUsers.add(
            SecondaryUserInfo(userId = 10, name = "工作空间", running = true, processCount = 30, totalPssKb = 750_000L),
        )

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf(
                    "com.example.video" to AppGroup.FORCE_STOP,
                    "com.tencent.mm" to AppGroup.SOFT_TRIM,
                    "com.example.vault" to AppGroup.PROTECTED,
                ),
                policy = PolicyConfig(
                    enabled = false,
                    exemptActiveAudio = true,
                    softTrimIncludeDualSpace = true,
                    autoStopSecondaryUsers = true,
                    quickCleanIncludeUnset = true,
                ),
            ),
        )

        val res = engine.manualRunRulesNow().getOrThrow()

        assertEquals(3, res.forceStoppedCount) // video + unset_big + unset_clone@999
        assertEquals(2, res.softTrimmedCount) // com.tencent.mm + com.tencent.mm@999
        assertEquals(1, res.stoppedUsersCount) // user 10
        assertEquals(1, res.skippedAudioCount) // unset_music
        // Global `am kill-all` must NEVER be called (would kill PROTECTED / locked / MCP workers!)
        assertEquals(0, bridge.killAllCalls)
        // 1_100_000 + 900_000 + 450_000 + 240_000 + 200_000 + 750_000 = 3_640_000
        assertEquals(3_640_000L, res.freedKb)

        assertEquals(
            listOf(
                "com.example.video",
                "com.example.unset_big",
                "第二系统 · 工作空间",
                "com.example.unset_clone@999",
                "com.tencent.mm",
                "com.tencent.mm@999",
            ),
            res.cleanedLabels,
        )

        assertTrue(bridge.forceStopped.containsAll(listOf("com.example.video", "com.example.unset_big", "com.example.unset_clone@999")))
        assertEquals(3, bridge.forceStopped.size)
        assertTrue(bridge.softTrimmed.containsAll(listOf("com.tencent.mm", "com.tencent.mm@999")))
        assertEquals(2, bridge.softTrimmed.size)

        // Strict safety: foreground, active audio, Violet MCP FGS, Recents-locked, PROTECTED, SOFT_TRIM, SELF_PACKAGE, systemui all survive
        assertTrue(bridge.runningPss.containsKey("com.example.fg_unset"))
        assertTrue(bridge.runningPss.containsKey("com.example.unset_music"))
        assertTrue(bridge.runningPss.containsKey("com.mcp.server.violet"))
        assertTrue(bridge.runningPss.containsKey("com.example.locked_app"))
        assertTrue(bridge.runningPss.containsKey("com.example.vault"))
        assertTrue(bridge.runningPss.containsKey("com.tencent.mm"))
        assertTrue(bridge.runningPss.containsKey("com.tencent.mm@999"))
        assertTrue(bridge.runningPss.containsKey("com.aileboeth.hush"))
        assertTrue(bridge.runningPss.containsKey("com.android.systemui"))

        val logs = engine.getLogs()
        assertTrue(logs.all { it.trigger == CleanupTrigger.MANUAL })
        assertTrue(logs.any { it.packageName == "com.example.unset_music" && it.skippedReason == "正在播放音频" })
    }

    @Test
    fun manualRunRulesNowQuickCleanUsesMaxRamDeltaAndCapsCleanedLabelsAtTwelve() {
        val bridge = FakeBridge()

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                policy = PolicyConfig(
                    enabled = false,
                    autoStopSecondaryUsers = false,
                    screenOffStopSecondaryUsers = false,
                    quickCleanIncludeUnset = true,
                ),
            ),
        )

        // 0 running apps -> no global kill-all and 0 freed RAM
        val idle = engine.manualRunRulesNow().getOrThrow()
        assertEquals(0, bridge.killAllCalls)
        assertEquals(0, idle.totalAffectedCount)
        assertEquals(0L, idle.freedKb)
        assertTrue(idle.cleanedLabels.isEmpty())

        // 15 running UNSET apps -> cleanedLabels sorted descending and capped at 12,
        // and deltaMemAvailableKb exceeding summedAppFreedKb wins via maxOf()
        for (i in 1..15) {
            bridge.runningPss["com.example.app$i"] = i * 10_000L
        }
        val baseMem = bridge.memory.memAvailableKb
        val bridgeWithDelta = object : SystemBridge by bridge {
            override fun forceStop(packageName: String, userId: Int): Boolean {
                val ok = bridge.forceStop(packageName, userId)
                if (ok) {
                    bridge.memory = bridge.memory.copy(memAvailableKb = baseMem + 2_000_000L)
                }
                return ok
            }
        }
        val deltaEngine = PolicyEngine(
            bridge = bridgeWithDelta,
            initialConfig = AppConfigSnapshot(
                policy = PolicyConfig(
                    enabled = false,
                    autoStopSecondaryUsers = false,
                    screenOffStopSecondaryUsers = false,
                    quickCleanIncludeUnset = true,
                ),
            ),
        )
        val many = deltaEngine.manualRunRulesNow().getOrThrow()
        assertEquals(0, bridge.killAllCalls)
        assertEquals(15, many.forceStoppedCount)
        assertEquals(2_000_000L, many.freedKb)
        assertEquals(12, many.cleanedLabels.size)
        assertEquals(
            (15 downTo 4).map { "com.example.app$it" },
            many.cleanedLabels,
        )
    }

    @Test
    fun forceStopClearsStaleForegroundTimestampSoFreshLaunchIsNeverInstaKilled() {
        val bridge = FakeBridge()
        val douyin = "com.ss.android.ugc.aweme"
        bridge.runningPss[douyin] = 900_000L

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf(douyin to AppGroup.FORCE_STOP),
                policy = PolicyConfig(
                    backgroundTimeoutMinutes = 3,
                    screenOffCleanupEnabled = true,
                    screenOffDelayMinutes = 2,
                    memoryPressureEnabled = false,
                ),
            ),
        )

        // 1. User watches Douyin, returns to launcher, then turns screen off -> screen-off cleanup kills Douyin
        bridge.fgPkg = douyin
        engine.tick()
        bridge.fgPkg = "com.bbk.launcher2"
        bridge.timeMs += 10_000L
        engine.tick()

        bridge.awake = false
        bridge.timeMs += 5_000L
        engine.tick()
        bridge.timeMs += 3 * 60_000L
        engine.tick()
        assertEquals(listOf(douyin), bridge.forceStopped)
        assertTrue(engine.isScreenOffSleeping)
        bridge.forceStopped.clear()

        // 2. One hour later, user wakes screen and taps Douyin icon:
        //    tick() starts while launcher is still foreground, and Douyin process spawns right as sampling runs.
        //    Because lastForegroundMs[douyin] was cleared on forceStop, Douyin MUST NOT inherit the 1h-old timestamp!
        bridge.awake = true
        bridge.timeMs += 60 * 60_000L
        bridge.fgPkg = "com.bbk.launcher2"
        bridge.onBeforeSampleBatch = {
            bridge.runningPss[douyin] = 450_000L
        }
        engine.tick()
        bridge.onBeforeSampleBatch = null

        assertTrue("Freshly launched app must NOT be insta-killed using stale pre-kill timestamp", bridge.forceStopped.isEmpty())
        assertTrue(bridge.runningPss.containsKey(douyin))
    }

    @Test
    fun liveForegroundRecheckAbortsToctouForceStopWhenUserOpensAppMidSampling() {
        val bridge = FakeBridge()
        val douyin = "com.ss.android.ugc.aweme"
        val shop = "com.example.shop"
        bridge.runningPss[douyin] = 1_100_000L
        bridge.runningPss[shop] = 500_000L

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf(
                    douyin to AppGroup.FORCE_STOP,
                    shop to AppGroup.FORCE_STOP,
                ),
                policy = PolicyConfig(
                    backgroundTimeoutMinutes = 3,
                    memoryPressureEnabled = true,
                    managedBudgetMb = 300,
                ),
            ),
        )

        // Both apps were used earlier and moved to background for 5 minutes
        bridge.fgPkg = douyin
        engine.tick()
        bridge.fgPkg = shop
        bridge.timeMs += 10_000L
        engine.tick()
        bridge.fgPkg = "com.bbk.launcher2"
        bridge.timeMs += 10_000L
        engine.tick()

        // 5 minutes later: tick() begins while launcher is foreground, then user taps Douyin during slow sampling!
        bridge.timeMs += 5 * 60_000L
        bridge.onBeforeSampleBatch = {
            bridge.fgPkg = douyin
        }
        engine.tick()
        bridge.onBeforeSampleBatch = null

        // Live pre-kill recheck MUST abort force-stop on Douyin while still cleaning idle shop!
        assertFalse("Douyin opened mid-sampling MUST NOT be killed", douyin in bridge.forceStopped)
        assertTrue(bridge.runningPss.containsKey(douyin))
        assertEquals(listOf(shop), bridge.forceStopped)
    }

    @Test
    fun screenOffCleanupAbortsEntireBatchIfScreenWakesUpDuringSampling() {
        val bridge = FakeBridge()
        val douyin = "com.ss.android.ugc.aweme"
        val shop = "com.example.shop"
        bridge.runningPss[douyin] = 950_000L
        bridge.runningPss[shop] = 400_000L

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf(
                    douyin to AppGroup.FORCE_STOP,
                    shop to AppGroup.FORCE_STOP,
                ),
                policy = PolicyConfig(
                    screenOffCleanupEnabled = true,
                    screenOffDelayMinutes = 2,
                    memoryPressureEnabled = false,
                ),
            ),
        )

        bridge.awake = false
        engine.tick()
        bridge.timeMs += 3 * 60_000L

        // Screen wakes up and user opens Douyin while screen-off tick is sampling!
        bridge.onBeforeSampleBatch = {
            bridge.awake = true
            bridge.fgPkg = douyin
        }
        engine.tick()
        bridge.onBeforeSampleBatch = null

        assertTrue("Screen-off batch must abort cleanly when user wakes screen", bridge.forceStopped.isEmpty())
        assertFalse("Engine must not enter screen-off sleep after aborted wake", engine.isScreenOffSleeping)
        assertTrue(bridge.runningPss.containsKey(douyin))
        assertTrue(bridge.runningPss.containsKey(shop))
    }

    @Test
    fun failSafeSkipsAutoForceStopWhenLiveForegroundUnknownWhileAwakeAndProtectsManualRunMidSwitch() {
        val bridge = FakeBridge()
        val douyin = "com.ss.android.ugc.aweme"
        bridge.runningPss[douyin] = 800_000L

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf(douyin to AppGroup.FORCE_STOP),
                policy = PolicyConfig(
                    backgroundTimeoutMinutes = 3,
                    memoryPressureEnabled = false,
                    quickCleanIncludeUnset = false,
                ),
            ),
        )

        bridge.fgPkg = douyin
        engine.tick()
        bridge.fgPkg = "com.bbk.launcher2"
        bridge.timeMs += 10_000L
        engine.tick()

        // 5 minutes later, during sampling, transition state yields empty live foreground while screen is awake
        bridge.timeMs += 5 * 60_000L
        bridge.onBeforeSampleBatch = {
            bridge.fgPkg = null
            bridge.fgTargetsOverride = emptySet()
        }
        engine.tick()
        bridge.onBeforeSampleBatch = null
        assertTrue("Auto policy must fail-safe skip when live foreground is empty while awake", bridge.forceStopped.isEmpty())

        // Manual run-rules-now also rechecks live foreground before force-stop: opening Douyin mid-clean protects it!
        bridge.fgTargetsOverride = null
        bridge.fgPkg = "com.bbk.launcher2"
        bridge.onBeforeSampleBatch = {
            bridge.fgPkg = douyin
        }
        val manualRes = engine.manualRunRulesNow().getOrThrow()
        bridge.onBeforeSampleBatch = null
        assertEquals(0, manualRes.forceStoppedCount)
        assertTrue(bridge.runningPss.containsKey(douyin))
    }

    @Test
    fun bootBaselineAutoCleansNonBaselineUnsetAppsWhileProtectingBaselineAndActiveServices() {
        val bridge = FakeBridge()
        bridge.fgPkg = "com.example.temp_fg"
        bridge.runningPss["com.example.temp_fg"] = 450_000L
        bridge.runningPss["com.tencent.mm"] = 500_000L
        bridge.runningPss["com.tencent.mm@999"] = 350_000L
        bridge.runningPss["com.hihonor.health"] = 180_000L
        bridge.runningPss["com.example.vault"] = 150_000L
        bridge.runningPss["com.example.temp_shop"] = 700_000L
        bridge.runningPss["com.example.temp_clone@999"] = 320_000L
        bridge.runningPss["com.mcp.server.violet"] = 240_000L
        bridge.runningPss["com.example.temp_music"] = 260_000L
        bridge.activeAudio = setOf("com.example.temp_music")
        bridge.protectedActive = setOf(AppTarget("com.mcp.server.violet", 0))
        bridge.clonePackages = listOf(
            AppTarget("com.tencent.mm", 999),
            AppTarget("com.example.temp_clone", 999),
        )

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf(
                    "com.tencent.mm" to AppGroup.SOFT_TRIM,
                    "com.example.vault" to AppGroup.PROTECTED,
                ),
                policy = PolicyConfig(
                    enabled = true,
                    backgroundTimeoutMinutes = 3,
                    exemptActiveAudio = true,
                    memoryPressureEnabled = false,
                    softTrimIncludeDualSpace = false,
                    softTrimAllowBackgroundKill = true,
                    baselineAutoCleanEnabled = true,
                    baselineAppKeys = listOf("com.tencent.mm", "com.tencent.mm@999", "com.hihonor.health"),
                    baselineCapturedAtMs = 1_700_000_000_000L,
                ),
            ),
        )

        // First tick records baseline timestamps for already-running background apps;
        // lazy getProtectedActiveTargets() MUST NOT be called when nothing is ready to be evicted!
        engine.tick()
        assertTrue(bridge.forceStopped.isEmpty())
        assertEquals(0, bridge.protectedActiveQueries)

        // 1 minute later -> still under 3-minute timeout, zero evictions, zero autoProtected shell calls
        bridge.timeMs += 60_000L
        engine.tick()
        assertTrue(bridge.forceStopped.isEmpty())
        assertEquals(0, bridge.protectedActiveQueries)

        // 4 minutes later -> non-baseline idle shop + clone killed; WeChat soft-trimmed with allowBackgroundKill=true;
        // baseline apps (WeChat@999, Honor Health), PROTECTED vault, active FGS Violet, audio & live foreground all survive!
        bridge.timeMs += 3 * 60_000L
        engine.tick()
        assertTrue(bridge.forceStopped.containsAll(listOf("com.example.temp_shop", "com.example.temp_clone@999")))
        assertEquals(2, bridge.forceStopped.size)
        assertEquals(listOf("com.tencent.mm" to true), bridge.softTrimCalls)
        assertEquals(1, bridge.protectedActiveQueries) // cached once per tick!

        assertTrue(bridge.runningPss.containsKey("com.tencent.mm"))
        assertTrue(bridge.runningPss.containsKey("com.tencent.mm@999"))
        assertTrue(bridge.runningPss.containsKey("com.hihonor.health"))
        assertTrue(bridge.runningPss.containsKey("com.example.vault"))
        assertTrue(bridge.runningPss.containsKey("com.mcp.server.violet"))
        assertTrue(bridge.runningPss.containsKey("com.example.temp_music"))
        assertTrue(bridge.runningPss.containsKey("com.example.temp_fg"))
    }

    @Test
    fun bootBaselineScreenOffAndMemoryPressureCleanNonBaselineAppsSafely() {
        val bridge = FakeBridge()
        bridge.runningPss["com.hihonor.health"] = 200_000L
        bridge.runningPss["com.mcp.server.violet"] = 600_000L
        bridge.runningPss["com.example.temp_heavy"] = 800_000L
        bridge.runningPss["com.example.temp_light"] = 300_000L
        bridge.protectedActive = setOf(AppTarget("com.mcp.server.violet", 0))

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                policy = PolicyConfig(
                    enabled = true,
                    backgroundTimeoutMinutes = 30,
                    screenOffCleanupEnabled = true,
                    screenOffDelayMinutes = 2,
                    memoryPressureEnabled = true,
                    managedBudgetMb = 500, // 800MB + 300MB = 1100MB > 500MB budget
                    baselineAutoCleanEnabled = true,
                    baselineAppKeys = listOf("com.hihonor.health"),
                ),
            ),
        )

        // Move temp_heavy and temp_light to background in order so temp_heavy is LRU
        bridge.fgPkg = "com.example.temp_heavy"
        engine.tick()
        bridge.timeMs += 10_000L
        bridge.fgPkg = "com.example.temp_light"
        engine.tick()
        bridge.timeMs += 10_000L
        bridge.fgPkg = "com.bbk.launcher2"
        engine.tick()

        // After 65s grace window -> memory pressure evicts LRU temp_heavy (800MB), dropping non-protected PSS to 300MB <= 500MB;
        // protectedActive Violet (600MB) is excluded from budget math and never evicted; temp_light & baseline survive!
        bridge.timeMs += 65_000L
        engine.tick()
        assertEquals(listOf("com.example.temp_heavy"), bridge.forceStopped)
        assertTrue(bridge.runningPss.containsKey("com.example.temp_light"))
        assertTrue(bridge.runningPss.containsKey("com.mcp.server.violet"))
        assertTrue(bridge.runningPss.containsKey("com.hihonor.health"))

        // Now turn screen off -> after 2 min delay, remaining non-baseline temp_light is cleaned while baseline & Violet survive
        bridge.awake = false
        engine.tick()
        bridge.timeMs += 3 * 60_000L
        engine.tick()
        assertEquals(listOf("com.example.temp_heavy", "com.example.temp_light"), bridge.forceStopped)
        assertTrue(bridge.runningPss.containsKey("com.mcp.server.violet"))
        assertTrue(bridge.runningPss.containsKey("com.hihonor.health"))
    }

    @Test
    fun manualRunRulesNowRespectsBootBaselineAndForwardsSoftTrimAllowBackgroundKill() {
        val bridge = FakeBridge()
        bridge.runningPss["com.tencent.mm"] = 600_000L
        bridge.runningPss["com.tencent.mm@999"] = 450_000L
        bridge.runningPss["com.hihonor.health"] = 200_000L
        bridge.runningPss["com.example.temp_shop"] = 500_000L
        bridge.clonePackages = listOf(AppTarget("com.tencent.mm", 999))

        val engine = PolicyEngine(
            bridge = bridge,
            initialConfig = AppConfigSnapshot(
                appGroups = mapOf("com.tencent.mm" to AppGroup.SOFT_TRIM),
                policy = PolicyConfig(
                    enabled = false,
                    quickCleanIncludeUnset = true,
                    softTrimAllowBackgroundKill = false,
                    softTrimIncludeDualSpace = false,
                    baselineAutoCleanEnabled = true,
                    baselineAppKeys = listOf("com.tencent.mm@999", "com.hihonor.health"),
                ),
            ),
        )

        val res = engine.manualRunRulesNow().getOrThrow()
        assertEquals(1, res.forceStoppedCount) // only temp_shop
        assertEquals(1, res.softTrimmedCount) // only com.tencent.mm
        assertEquals(listOf("com.example.temp_shop"), bridge.forceStopped)
        assertEquals(listOf("com.tencent.mm" to false), bridge.softTrimCalls)
        // Baseline apps (Honor Health + Clone WeChat) MUST stay untouched!
        assertTrue(bridge.runningPss.containsKey("com.hihonor.health"))
        assertTrue(bridge.runningPss.containsKey("com.tencent.mm@999"))

        // Flip softTrimAllowBackgroundKill = true and verify manualSoftTrim & manualSoftTrimBatch forward true
        engine.updateConfig(
            engine.getConfig().copy(
                policy = engine.getConfig().policy.copy(softTrimAllowBackgroundKill = true),
            ),
        )
        bridge.softTrimCalls.clear()
        assertTrue(engine.manualSoftTrim("com.tencent.mm", 0).isSuccess)
        assertTrue(engine.manualSoftTrimBatch(listOf(AppTarget("com.tencent.mm", 999))).isSuccess)
        assertEquals(
            listOf("com.tencent.mm" to true, "com.tencent.mm@999" to true),
            bridge.softTrimCalls,
        )
    }
}
