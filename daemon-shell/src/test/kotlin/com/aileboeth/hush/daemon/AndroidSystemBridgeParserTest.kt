package com.aileboeth.hush.daemon

import com.aileboeth.hush.contract.StandbyBucket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidSystemBridgeParserTest {

    @Test
    fun parsesOriginOsMeminfoSummaryWithSwapAndFrozenFlag() {
        val sample = """
            ** MEMINFO in pid 30079 [com.example.reader] **
             App Summary
                       TOTAL PSS:   396273            TOTAL RSS:   186040       TOTAL SWAP PSS:   387581
            ** APP: com.example.reader is frozen! **
            ** MEMINFO in pid 32024 [com.example.reader:push] **
                       TOTAL PSS:   131681            TOTAL RSS:   113892       TOTAL SWAP PSS:    90000
        """.trimIndent()

        val parsed = AndroidSystemBridge.parseMeminfoSummary("com.example.reader", 0, sample)
        assertTrue(parsed.running)
        assertTrue(parsed.isFrozen)
        assertEquals(2, parsed.processCount)
        assertEquals(396273L + 131681L, parsed.totalPssKb)
        assertEquals(387581L + 90000L, parsed.swapPssKb)
    }

    @Test
    fun parsesBatchMeminfoAggregatingSubprocessesAndFilteringDualUser() {
        val sample = """
            Total PSS by process:
              1,523,308K: com.example.video (pid 6000 / activities)                (  612,000K in swap)
                707,789K: com.example.chat (pid 23455 / activities)                (  200,000K in swap)
                643,705K: com.example.chat (pid 10472) (user 999)                  (  180,000K in swap)
                183,600K: com.example.chat:push (pid 12219)                        (   40,000K in swap)
                140,939K: com.example.video:sandboxed_process0 (pid 7422)          (   50,000K in swap)
            Total PSS by OOM adjustment:
        """.trimIndent()

        val user0 = AndroidSystemBridge.parseBatchMeminfo(sample, targetUserId = 0)
        assertEquals(1_523_308L + 140_939L, user0["com.example.video"]?.totalPssKb)
        assertEquals(612_000L + 50_000L, user0["com.example.video"]?.swapPssKb)
        assertEquals(2, user0["com.example.video"]?.processCount)

        // Must NOT merge (user 999) dual-space into user 0
        assertEquals(707_789L + 183_600L, user0["com.example.chat"]?.totalPssKb)
        assertEquals(2, user0["com.example.chat"]?.processCount)

        val user999 = AndroidSystemBridge.parseBatchMeminfo(sample, targetUserId = 999)
        assertEquals(643_705L, user999["com.example.chat"]?.totalPssKb)
        assertEquals(1, user999["com.example.chat"]?.processCount)
    }

    @Test
    fun parsesStandbyBucketsAndFrozenOomAndAudioState() {
        val buckets = AndroidSystemBridge.parseAllStandbyBuckets(
            """
            com.example.video: 45
            com.example.chat: 10
            com.example.shop: 40
            """.trimIndent()
        )
        assertEquals(StandbyBucket.RESTRICTED, buckets["com.example.video"])
        assertEquals(StandbyBucket.ACTIVE, buckets["com.example.chat"])
        assertEquals(StandbyBucket.RARE, buckets["com.example.shop"])

        val frozen = AndroidSystemBridge.parseFrozenPackagesFromProcesses(
            """
              *APP* UID 10315 ProcessRecord{730cc01 30079:com.example.reader/u0a315}
                hasPendingCompaction=false isFreezeExempt=false isPendingFreeze=false isFrozen=false
                isFrozen=true
              *APP* UID 99910326 ProcessRecord{f3874d0 10472:com.example.chat/u999a326}
                isFrozen=true
            """.trimIndent(),
            targetUserId = 0,
        )
        assertTrue("com.example.reader" in frozen)
        assertFalse("com.example.chat" in frozen)

        val actOut = "  ResumedActivity: ActivityRecord{70009256 u0 com.example.video/.MainActivity t6 d0}"
        assertEquals("com.example.video", AndroidSystemBridge.parseForegroundPackage(actOut))

        assertFalse(AndroidSystemBridge.parseScreenAwake("  mWakefulness=Asleep"))
        assertTrue(AndroidSystemBridge.parseScreenAwake("  mWakefulness=Awake"))

        val audioOut = """
            AudioPlaybackConfiguration piid:6687 deviceIds:[3] type:android.media.AudioTrack u/pid:10289/6000 state:paused attr:AudioAttributes: usage=USAGE_MEDIA mutedState:clientVolume
            AudioPlaybackConfiguration piid:6743 deviceIds:[3] type:android.media.AudioTrack u/pid:10315/30079 state:started attr:AudioAttributes: usage=USAGE_MEDIA mutedState:none
        """.trimIndent()
        assertEquals(setOf(10315), AndroidSystemBridge.parseStartedAudibleUids(audioOut))

        val mediaOut = """
              package=com.example.frozen
              active=true
              state=PlaybackState {state=PAUSED(2), position=1000}
              package=com.example.music
              active=true
              state=PlaybackState {state=PLAYING(3), position=2000}
        """.trimIndent()
        assertEquals(setOf("com.example.music"), AndroidSystemBridge.parsePlayingMediaSessions(mediaOut))

        assertTrue(AndroidSystemBridge.isPushProcess("com.example.chat:push"))
        assertTrue(AndroidSystemBridge.isPushProcess("com.example.chat:MSF"))
        assertFalse(AndroidSystemBridge.isPushProcess("com.example.chat:appbrand1"))
    }

    @Test
    fun parsesPmListUsersAndSecondaryUserMemoryTotals() {
        val pmOut = """
            Users:
            	UserInfo{0:机主:c13} running
            	UserInfo{10:cys:410} running
            	UserInfo{11:访客:414}
            	UserInfo{999:应用分身:1010} running
        """.trimIndent()
        val users = AndroidSystemBridge.parsePmListUsers(pmOut)
        assertEquals(4, users.size)
        assertEquals(0, users[0].userId)
        assertTrue(users[0].running)
        assertEquals(10, users[1].userId)
        assertEquals("cys", users[1].name)
        assertEquals(0x410, users[1].flags)
        assertTrue(users[1].running)
        assertEquals(11, users[2].userId)
        assertFalse(users[2].running)
        assertEquals(999, users[3].userId)

        val memOut = """
            Total PSS by process:
              500,000K: com.example.main (pid 1000)                         (  100,000K in swap)
              300,000K: com.bbk.launcher2 (pid 25145)                       (   80,000K in swap)
              250,000K: com.android.settings (pid 32666)                    (   40,000K in swap)
              180,000K: com.tencent.mm (pid 10472) (user 999)               (   30,000K in swap)
            Total PSS by OOM adjustment:
        """.trimIndent()
        val psOut = """
            USER           PID
            u0_a100       1000
            u10_a134     25145
            u10_system   32666
            u999_a210    10472
        """.trimIndent()
        val pidUsers = AndroidSystemBridge.parsePsPidUsers(psOut)
        assertFalse(pidUsers.containsKey(1000))
        assertEquals(10, pidUsers[25145])
        assertEquals(10, pidUsers[32666])
        assertEquals(999, pidUsers[10472])

        // OriginOS omits `(user 10)` in `dumpsys meminfo -S`: PID join resolves exact PSS + Swap!
        val memTotals = AndroidSystemBridge.parseMeminfoUserTotals(memOut, pidToUserId = pidUsers)
        assertFalse(memTotals.containsKey(0))
        assertEquals(550_000L, memTotals[10]?.totalPssKb)
        assertEquals(120_000L, memTotals[10]?.swapPssKb)
        assertEquals(2, memTotals[10]?.processCount)
        assertEquals(180_000L, memTotals[999]?.totalPssKb)

        // User 0 batch meminfo must ALSO exclude PID-joined user-10 processes!
        val user0Batch = AndroidSystemBridge.parseBatchMeminfo(memOut, targetUserId = 0, pidToUserId = pidUsers)
        assertEquals(500_000L, user0Batch["com.example.main"]?.totalPssKb)
        assertFalse(user0Batch.containsKey("com.bbk.launcher2"))
        assertFalse(user0Batch.containsKey("com.android.settings"))

        val disabled = AndroidSystemBridge.parsePmPackageLines(
            """
            package:com.vivo.magazine
            package:com.example.bloat
            """.trimIndent(),
        )
        assertEquals(setOf("com.vivo.magazine", "com.example.bloat"), disabled)
    }

    @Test
    fun detectsXspaceAsCloneAndIsolatesDualSpaceMeminfoAndForeground() {
        // Xspace User must ALWAYS be classified as clone profile (never full secondary system), even if userId != 999
        assertTrue(AndroidSystemBridge.isCloneUser(999, "Xspace User", 0x800010, isManaged = false))
        assertTrue(AndroidSystemBridge.isCloneUser(12, "Xspace User", 0x410, isManaged = false))
        assertTrue(AndroidSystemBridge.isCloneUser(999, "MultiApp", 0x4001010, isManaged = false))
        assertFalse(AndroidSystemBridge.isCloneUser(10, "cys", 0x410, isManaged = false))
        assertFalse(AndroidSystemBridge.isCloneUser(11, "Work", 0x1020, isManaged = true))

        // Foreground target preserves exact userId (u0 vs u999)
        val fgDual = AndroidSystemBridge.parseForegroundTarget(
            "  topResumedActivity=ActivityRecord{abc u999 com.tencent.mm/.ui.LauncherUI t88}",
        )
        assertEquals("com.tencent.mm", fgDual?.packageName)
        assertEquals(999, fgDual?.userId)

        // Single-package meminfo summary isolates user 0 vs user 999 blocks via PID join
        val dualMemOut = """
            ** MEMINFO in pid 1001 [com.tencent.mm] **
                       TOTAL PSS:   500000            TOTAL RSS:   300000       TOTAL SWAP PSS:   100000
            ** MEMINFO in pid 2002 [com.tencent.mm] **
                       TOTAL PSS:   320000            TOTAL RSS:   210000       TOTAL SWAP PSS:    80000
        """.trimIndent()
        val pidUsers = mapOf(2002 to 999)
        val u0 = AndroidSystemBridge.parseMeminfoSummary("com.tencent.mm", 0, dualMemOut, pidToUserId = pidUsers)
        val u999 = AndroidSystemBridge.parseMeminfoSummary("com.tencent.mm", 999, dualMemOut, pidToUserId = pidUsers)
        assertEquals(500_000L, u0.totalPssKb)
        assertEquals(1, u0.processCount)
        assertEquals(320_000L, u999.totalPssKb)
        assertEquals(1, u999.processCount)

        val psPkgs = AndroidSystemBridge.parsePsPackagesByUser(
            """
            USER           NAME
            u0_a120        com.tencent.mm
            u999_a120      com.tencent.mm
            u999_a120      com.tencent.mm:push
            u999_a155      com.taobao.taobao
            """.trimIndent(),
            targetUsers = setOf(999),
        )
        assertEquals(setOf("com.tencent.mm", "com.taobao.taobao"), psPkgs[999])
    }

    @Test
    fun parsesProtectedForegroundServicesDozeWhitelistAndRecentsLocks() {
        val procOut = """
          *APP* UID 10345 ProcessRecord{abc123 30079:com.mcp.server.violet/u0a345}
            oom: max=1001 curRaw=200 setRaw=200 cur=200 set=200
            state: cur=FGS  set=FGS
            hasForegroundServices=true
          *APP* UID 10390 ProcessRecord{def456 31000:com.taobao.taobao/u0a390}
            oom: max=1001 curRaw=900 setRaw=900 cur=900 set=900
            state: cur=CCH  set=CCH
          *APP* UID 10391 ProcessRecord{ghi789 31001:com.example.frozen_vis/u0a391}
            oom: max=1001 curRaw=100 setRaw=100 cur=100 set=100
            isFrozen=true
          Process LRU list (sorted by oom_adj):
            Proc # 0: fg   B/S/FGS  trm: 0 32000:com.github.kr328.clash/u0a350 (fg-service)
            Proc # 1: vis  T/A/VIS  trm: 0 32001:com.example.pip/u0a351 (visible)
            Proc # 2: svc  B/ /SVC  trm: 0 32002:com.ss.android.ugc.aweme/u0a352 (started-services)
            Proc # 3: cch  B/ /CE   trm: 0 32003:com.xingin.xhs/u0a353 (cch-empty)
        """.trimIndent()
        val procProtected = AndroidSystemBridge.parseProtectedTargetsFromProcesses(procOut)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.mcp.server.violet", 0) in procProtected)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.github.kr328.clash", 0) in procProtected)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.example.pip", 0) in procProtected)
        assertFalse(com.aileboeth.hush.contract.AppTarget("com.taobao.taobao", 0) in procProtected)
        assertFalse(com.aileboeth.hush.contract.AppTarget("com.ss.android.ugc.aweme", 0) in procProtected)
        assertFalse(com.aileboeth.hush.contract.AppTarget("com.xingin.xhs", 0) in procProtected)
        assertFalse(com.aileboeth.hush.contract.AppTarget("com.example.frozen_vis", 0) in procProtected)

        val svcOut = """
          * ServiceRecord{a1b2c3d u0 com.mcp.server.violet/.server.McpServerService}
            app=ProcessRecord{abc123 30079:com.mcp.server.violet/u0a345}
            isForeground=true foregroundId=1
          * ServiceRecord{e4f5a6b u0 com.example.vpn/.MyVpnService}
            permission=android.permission.BIND_VPN_SERVICE
            app=ProcessRecord{fff111 40000:com.example.vpn/u0a400}
          * ServiceRecord{deadbeef u0 com.example.stopped/.DeadVpn}
            permission=android.permission.BIND_VPN_SERVICE
            app=null
          * ServiceRecord{c0ffee u0 com.taobao.taobao/.IdleSyncService}
            app=ProcessRecord{bbb222 41000:com.taobao.taobao/u0a390}
            isForeground=false
        """.trimIndent()
        val svcProtected = AndroidSystemBridge.parseProtectedTargetsFromServices(svcOut)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.mcp.server.violet", 0) in svcProtected)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.example.vpn", 0) in svcProtected)
        assertFalse(com.aileboeth.hush.contract.AppTarget("com.example.stopped", 0) in svcProtected)
        assertFalse(com.aileboeth.hush.contract.AppTarget("com.taobao.taobao", 0) in svcProtected)

        val secureUtil = """
            com.example.gkd/.service.A11yService:com.example.auto/.AccService
            ---
            com.mcp.server.violet/.server.MediaListenerService
            ---
            com.tencent.wetype/.plugin.hld.WxImeService
            ---
            null
        """.trimIndent()
        val utilProtected = AndroidSystemBridge.parseSecureServicePackages(secureUtil)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.example.gkd", 0) in utilProtected)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.mcp.server.violet", 0) in utilProtected)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.tencent.wetype", 0) in utilProtected)

        val dozeOut = """
            system-excidle,com.android.providers.downloads,10001
            system,com.vivo.appstore,10055
            user,com.mcp.server.violet,10345
            user,com.tencent.mm,99910200
        """.trimIndent()
        val dozeProtected = AndroidSystemBridge.parseUserDozeWhitelist(dozeOut)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.mcp.server.violet", 0) in dozeProtected)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.tencent.mm", 999) in dozeProtected)
        assertFalse(com.aileboeth.hush.contract.AppTarget("com.vivo.appstore", 0) in dozeProtected)

        val recentsOut = """
          * Recent #0: Task{a1b2 #101 type=standard A=10345:com.mcp.server.violet U=0}
            userId=0 realActivity=com.mcp.server.violet/.MainActivity
            isLocked=true
          * Recent #1: Task{c3d4 #102 type=standard A=10390:com.taobao.taobao U=0}
            userId=0 realActivity=com.taobao.taobao/.MainActivity
            screenLocked=true isLocked=false
        """.trimIndent()
        val recentsLocked = AndroidSystemBridge.parseRecentsLockedTargets(recentsOut)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.mcp.server.violet", 0) in recentsLocked)
        assertFalse(com.aileboeth.hush.contract.AppTarget("com.taobao.taobao", 0) in recentsLocked)

        val settingsOut = """
            lock_screen_owner_info=com.example.notlocked
            speedup_white_list=com.mcp.server.violet;com.example.keepme
            vivo_recent_lock_apps=["com.example.locked2"]
        """.trimIndent()
        val settingsLocked = AndroidSystemBridge.parseSettingsRecentsLockPackages(settingsOut)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.mcp.server.violet", 0) in settingsLocked)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.example.keepme", 0) in settingsLocked)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.example.locked2", 0) in settingsLocked)
        assertFalse(com.aileboeth.hush.contract.AppTarget("com.example.notlocked", 0) in settingsLocked)
    }

    @Test
    fun parsesMultiWindowForegroundTargetsSplashScreenFocusAndLiveSnapshot() {
        val activitiesOut = """
            mResumedActivity: ActivityRecord{111 u0 com.bbk.launcher2/.Launcher t1}
            mResumedActivity: ActivityRecord{222 u999 com.tencent.mm/.ui.LauncherUI t88}
            topResumedActivity=ActivityRecord{333 u0 com.ss.android.ugc.aweme/.main.MainActivity t99}
        """.trimIndent()
        val windowOut = """
            mCurrentFocus=Window{444 u0 Splash Screen com.ss.android.ugc.aweme}
            mFocusedApp=ActivityRecord{555 u0 com.example.floatwin/.OverlayActivity t101}
        """.trimIndent()

        // topResumedActivity must be ordered first for single-target callers
        val primary = AndroidSystemBridge.parseForegroundTarget(activitiesOut)
        assertEquals(com.aileboeth.hush.contract.AppTarget("com.ss.android.ugc.aweme", 0), primary)

        val allTargets = AndroidSystemBridge.parseForegroundTargets(activitiesOut, windowOut)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.ss.android.ugc.aweme", 0) in allTargets)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.bbk.launcher2", 0) in allTargets)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.tencent.mm", 999) in allTargets)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.example.floatwin", 0) in allTargets)

        val awakeCombined = buildString {
            appendLine("  mWakefulness=Awake")
            appendLine(AndroidSystemBridge.LIVE_SNAP_WIN_MARKER)
            appendLine("  mCurrentFocus=Window{999 u0 Splash Screen com.ss.android.ugc.aweme}")
            appendLine(AndroidSystemBridge.LIVE_SNAP_ACT_MARKER)
            appendLine("  topResumedActivity=null")
        }
        val liveAwake = AndroidSystemBridge.parseLiveForegroundSnapshot(awakeCombined)
        assertTrue(liveAwake.rawAvailable)
        assertTrue(liveAwake.isAwake)
        assertTrue(com.aileboeth.hush.contract.AppTarget("com.ss.android.ugc.aweme", 0) in liveAwake.foregroundTargets)

        val asleepCombined = buildString {
            appendLine("  mWakefulness=Asleep")
            appendLine(AndroidSystemBridge.LIVE_SNAP_WIN_MARKER)
            appendLine(AndroidSystemBridge.LIVE_SNAP_ACT_MARKER)
        }
        val liveAsleep = AndroidSystemBridge.parseLiveForegroundSnapshot(asleepCombined)
        assertTrue(liveAsleep.rawAvailable)
        assertFalse(liveAsleep.isAwake)
        assertTrue(liveAsleep.foregroundTargets.isEmpty())

        val truncated = AndroidSystemBridge.parseLiveForegroundSnapshot("")
        assertFalse(truncated.rawAvailable)
        assertTrue(truncated.isAwake)
    }
}
