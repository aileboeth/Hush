package com.aileboeth.hush.daemon

import com.aileboeth.hush.contract.AppConfigSnapshot
import com.aileboeth.hush.contract.AppGroup
import com.aileboeth.hush.contract.AppRestriction
import com.aileboeth.hush.contract.AppRuntimeSample
import com.aileboeth.hush.contract.AppTarget
import com.aileboeth.hush.contract.HushProtocol
import com.aileboeth.hush.contract.MemoryOverview
import com.aileboeth.hush.contract.MiniJson
import com.aileboeth.hush.contract.PolicyConfig
import com.aileboeth.hush.contract.SecondaryUserInfo
import com.aileboeth.hush.contract.StandbyBucket
import com.aileboeth.hush.contract.boolVal
import com.aileboeth.hush.contract.intVal
import com.aileboeth.hush.contract.listOfObj
import com.aileboeth.hush.contract.longVal
import com.aileboeth.hush.contract.obj
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Socket

class DaemonRpcServerTest {

    private val stubBridge = object : SystemBridge {
        override fun nowMs() = 1_700_000_000_000L
        override fun currentPid() = 9999
        override fun currentUid() = 2000
        override fun getSelfApkPath() = "/data/app/base.apk"
        override fun readMemoryOverview() = MemoryOverview(memTotalKb = 12_000_000L, memAvailableKb = 5_000_000L)
        override fun getForegroundPackage() = "com.bbk.launcher2"
        override fun isScreenAwake() = true
        override fun getActiveAudioPackages() = emptySet<String>()
        override fun listUserPackages() = emptySet<String>()
        override fun listClonePackages() = listOf(AppTarget("com.tencent.mm", 999))
        override fun samplePackage(packageName: String, userId: Int) = AppRuntimeSample(
            packageName = packageName,
            userId = userId,
            running = packageName == "com.tencent.mm",
            totalPssKb = if (userId == 999) 420_000L else 500_000L,
        )
        override fun forceStop(packageName: String, userId: Int) = true
        override fun softTrim(packageName: String, userId: Int, allowBackgroundKill: Boolean) = true
        override fun applyRestriction(packageName: String, restriction: AppRestriction, userId: Int) = true
        override fun readRestriction(packageName: String, userId: Int) = AppRestriction() to StandbyBucket.ACTIVE
        override fun listSecondaryUsers() = listOf(
            SecondaryUserInfo(userId = 10, name = "cys", running = true, processCount = 51, totalPssKb = 820_000L),
        )
        override fun stopUser(userId: Int) = userId == 10
    }

    @Test
    fun rejectsBadTokenAndServesAuthenticatedRpcOverLoopback() {
        val token = "0123456789abcdef0123456789abcdef"
        val server = DaemonRpcServer(
            engine = PolicyEngine(stubBridge),
            bridge = stubBridge,
            authToken = token,
            versionCode = 1,
            preferredPort = 0,
        )
        val port = server.start()
        try {
            // 1. Bad token must be rejected
            Socket("127.0.0.1", port).use { sock ->
                val w = BufferedWriter(OutputStreamWriter(sock.getOutputStream()))
                val r = BufferedReader(InputStreamReader(sock.getInputStream()))
                w.write(MiniJson.stringify(mapOf("token" to "wrong-token", "protocol" to 1)))
                w.newLine(); w.flush()
                val reply = MiniJson.parseObject(r.readLine())
                assertFalse(reply.boolVal("ok"))
            }

            // 2. Valid token authenticates and serves ping + status
            Socket("127.0.0.1", port).use { sock ->
                val w = BufferedWriter(OutputStreamWriter(sock.getOutputStream()))
                val r = BufferedReader(InputStreamReader(sock.getInputStream()))
                w.write(MiniJson.stringify(mapOf("token" to token, "protocol" to 1)))
                w.newLine(); w.flush()
                val authReply = MiniJson.parseObject(r.readLine())
                assertTrue(authReply.boolVal("ok"))

                w.write(MiniJson.stringify(mapOf("method" to HushProtocol.METHOD_STATUS)))
                w.newLine(); w.flush()
                val statusReply = MiniJson.parseObject(r.readLine())
                assertTrue(statusReply.boolVal("ok"))
                assertEquals(2000, statusReply.obj("data")?.intVal("uid"))
                assertEquals(9999, statusReply.obj("data")?.intVal("pid"))

                w.write(MiniJson.stringify(mapOf("method" to HushProtocol.METHOD_GET_SECONDARY_USERS)))
                w.newLine(); w.flush()
                val usersReply = MiniJson.parseObject(r.readLine())
                assertTrue(usersReply.boolVal("ok"))
                assertEquals(1, usersReply.obj("data")?.listOfObj("users")?.size)

                w.write(MiniJson.stringify(mapOf("method" to HushProtocol.METHOD_STOP_USER, "params" to mapOf("userId" to 10))))
                w.newLine(); w.flush()
                val stopReply = MiniJson.parseObject(r.readLine())
                assertTrue(stopReply.boolVal("ok"))
                assertEquals(820_000L, stopReply.obj("data")?.longVal("freedKb"))

                w.write(MiniJson.stringify(mapOf("method" to HushProtocol.METHOD_GET_DIAGNOSTICS)))
                w.newLine(); w.flush()
                val diagReply = MiniJson.parseObject(r.readLine())
                assertTrue(diagReply.boolVal("ok"))
                assertTrue((diagReply.obj("data")?.listOfObj("entries")?.size ?: 0) >= 1)

                w.write(MiniJson.stringify(mapOf("method" to HushProtocol.METHOD_GET_CLONE_PACKAGES)))
                w.newLine(); w.flush()
                val cloneReply = MiniJson.parseObject(r.readLine())
                assertTrue(cloneReply.boolVal("ok"))
                assertEquals(1, cloneReply.obj("data")?.listOfObj("packages")?.size)
                assertEquals(999, cloneReply.obj("data")?.listOfObj("packages")?.first()?.intVal("userId"))

                w.write(
                    MiniJson.stringify(
                        mapOf(
                            "method" to HushProtocol.METHOD_FORCE_STOP_BATCH,
                            "params" to mapOf(
                                "targets" to listOf(
                                    mapOf("packageName" to "com.tencent.mm", "userId" to 999),
                                ),
                            ),
                        ),
                    ),
                )
                w.newLine(); w.flush()
                val batchReply = MiniJson.parseObject(r.readLine())
                assertTrue(batchReply.boolVal("ok"))
                assertEquals(1, batchReply.obj("data")?.intVal("affectedCount"))
                assertEquals(420_000L, batchReply.obj("data")?.longVal("freedKb"))
            }

            // 3. Abrupt client disconnect mid-stream must NOT crash server; next connection still succeeds
            Socket("127.0.0.1", port).use { abrupt ->
                abrupt.getOutputStream().write("{\"token\":\"$token\",\"protocol\":1}\n".toByteArray())
                abrupt.getOutputStream().flush()
            }
            Socket("127.0.0.1", port).use { sock ->
                val w = BufferedWriter(OutputStreamWriter(sock.getOutputStream()))
                val r = BufferedReader(InputStreamReader(sock.getInputStream()))
                w.write(MiniJson.stringify(mapOf("token" to token, "protocol" to 1)))
                w.newLine(); w.flush()
                assertTrue(MiniJson.parseObject(r.readLine()).boolVal("ok"))
                w.write(MiniJson.stringify(mapOf("method" to HushProtocol.METHOD_PING)))
                w.newLine(); w.flush()
                assertTrue(MiniJson.parseObject(r.readLine()).boolVal("ok"))
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun servesRunRulesNowRpcAndEncodesRuleCleanupResult() {
        val runningPss = linkedMapOf(
            "com.example.shop" to 500_000L,
            "com.example.unset_news" to 750_000L,
            "com.mcp.server.violet" to 260_000L,
            "com.example.audio" to 300_000L,
            "com.tencent.mm" to 600_000L,
            "com.example.vault" to 180_000L,
            "com.example.fg" to 400_000L,
        )
        var user10Running = true
        var memAvail = 5_000_000L
        var killAllCalls = 0
        val bridge = object : SystemBridge {
            override fun nowMs() = 1_700_000_000_000L
            override fun currentPid() = 9999
            override fun currentUid() = 2000
            override fun getSelfApkPath() = "/data/app/base.apk"
            override fun readMemoryOverview() = MemoryOverview(memTotalKb = 12_000_000L, memAvailableKb = memAvail)
            override fun getForegroundPackage() = "com.example.fg"
            override fun isScreenAwake() = true
            override fun getActiveAudioPackages() = setOf("com.example.audio")
            override fun getProtectedActiveTargets() = setOf(com.aileboeth.hush.contract.AppTarget("com.mcp.server.violet", 0))
            override fun listUserPackages() = runningPss.keys.toSet()
            override fun samplePackage(packageName: String, userId: Int): AppRuntimeSample {
                val pss = if (userId == 0) runningPss[packageName] ?: 0L else 0L
                return AppRuntimeSample(packageName = packageName, userId = userId, running = pss > 0L, totalPssKb = pss)
            }
            override fun forceStop(packageName: String, userId: Int): Boolean {
                runningPss.remove(packageName)
                return true
            }
            override fun softTrim(packageName: String, userId: Int, allowBackgroundKill: Boolean): Boolean {
                val before = runningPss[packageName] ?: 0L
                runningPss[packageName] = (before * 60) / 100
                return true
            }
            override fun killAllBackgroundProcesses(): Boolean {
                killAllCalls++
                return true
            }
            override fun applyRestriction(packageName: String, restriction: AppRestriction, userId: Int) = true
            override fun readRestriction(packageName: String, userId: Int) = AppRestriction() to StandbyBucket.ACTIVE
            override fun listSecondaryUsers() = listOf(
                SecondaryUserInfo(userId = 10, name = "cys", running = user10Running, processCount = 40, totalPssKb = 820_000L),
            )
            override fun stopUser(userId: Int): Boolean {
                if (userId != 10) return false
                user10Running = false
                memAvail += 820_000L
                return true
            }
        }

        val token = "fedcba9876543210fedcba9876543210"
        val server = DaemonRpcServer(
            engine = PolicyEngine(bridge),
            bridge = bridge,
            authToken = token,
            versionCode = 9,
            preferredPort = 0,
        )
        val port = server.start()
        try {
            Socket("127.0.0.1", port).use { sock ->
                val w = BufferedWriter(OutputStreamWriter(sock.getOutputStream()))
                val r = BufferedReader(InputStreamReader(sock.getInputStream()))
                w.write(MiniJson.stringify(mapOf("token" to token, "protocol" to 1)))
                w.newLine(); w.flush()
                assertTrue(MiniJson.parseObject(r.readLine()).boolVal("ok"))

                val cfg = AppConfigSnapshot(
                    appGroups = mapOf(
                        "com.example.shop" to AppGroup.FORCE_STOP,
                        "com.example.audio" to AppGroup.FORCE_STOP,
                        "com.example.fg" to AppGroup.FORCE_STOP,
                        "com.tencent.mm" to AppGroup.SOFT_TRIM,
                        "com.example.vault" to AppGroup.PROTECTED,
                    ),
                    policy = PolicyConfig(
                        enabled = false,
                        exemptActiveAudio = true,
                        autoStopSecondaryUsers = true,
                        quickCleanIncludeUnset = true,
                    ),
                )
                w.write(
                    MiniJson.stringify(
                        mapOf(
                            "method" to HushProtocol.METHOD_SYNC_CONFIG,
                            "params" to HushProtocol.encodeConfigSnapshot(cfg),
                        ),
                    ),
                )
                w.newLine(); w.flush()
                assertTrue(MiniJson.parseObject(r.readLine()).boolVal("ok"))

                w.write(MiniJson.stringify(mapOf("method" to HushProtocol.METHOD_RUN_RULES_NOW)))
                w.newLine(); w.flush()
                val reply = MiniJson.parseObject(r.readLine())
                assertTrue(reply.boolVal("ok"))

                val data = reply.obj("data")!!
                assertEquals(2, data.intVal("forceStoppedCount")) // shop + unset_news
                assertEquals(1, data.intVal("softTrimmedCount")) // tencent.mm
                assertEquals(1, data.intVal("stoppedUsersCount")) // user 10
                assertEquals(1, data.intVal("skippedAudioCount")) // audio
                assertEquals(500_000L + 750_000L + 240_000L + 820_000L, data.longVal("freedKb"))
                assertEquals(0, killAllCalls)
                assertTrue(runningPss.containsKey("com.mcp.server.violet"))
                assertTrue(runningPss.containsKey("com.example.vault"))
                assertTrue(runningPss.containsKey("com.example.fg"))

                val decoded = HushProtocol.decodeRuleCleanupResult(data)
                assertEquals(4, decoded.totalAffectedCount)
                assertEquals(1, decoded.skippedAudioCount)
                assertEquals(2_310_000L, decoded.freedKb)
                assertEquals(
                    listOf(
                        "第二系统 · cys",
                        "com.example.unset_news",
                        "com.example.shop",
                        "com.tencent.mm",
                    ),
                    decoded.cleanedLabels,
                )

                w.write(MiniJson.stringify(mapOf("method" to HushProtocol.METHOD_GET_LOGS)))
                w.newLine(); w.flush()
                val logsReply = MiniJson.parseObject(r.readLine())
                assertTrue(logsReply.boolVal("ok"))
                val logs = logsReply.obj("data")?.listOfObj("logs").orEmpty()
                assertEquals(5, logs.size)

                // Sync quickCleanIncludeUnset = false -> UNSET app must stay untouched and kill-all NOT invoked
                runningPss["com.example.unset_later"] = 620_000L
                val strictCfg = cfg.copy(
                    policy = cfg.policy.copy(
                        quickCleanIncludeUnset = false,
                        autoStopSecondaryUsers = false,
                        screenOffStopSecondaryUsers = false,
                    ),
                )
                w.write(
                    MiniJson.stringify(
                        mapOf(
                            "method" to HushProtocol.METHOD_SYNC_CONFIG,
                            "params" to HushProtocol.encodeConfigSnapshot(strictCfg),
                        ),
                    ),
                )
                w.newLine(); w.flush()
                assertTrue(MiniJson.parseObject(r.readLine()).boolVal("ok"))

                w.write(MiniJson.stringify(mapOf("method" to HushProtocol.METHOD_RUN_RULES_NOW)))
                w.newLine(); w.flush()
                val strictReply = MiniJson.parseObject(r.readLine())
                assertTrue(strictReply.boolVal("ok"))
                val strictDecoded = HushProtocol.decodeRuleCleanupResult(strictReply.obj("data")!!)
                assertEquals(0, strictDecoded.forceStoppedCount)
                assertEquals(1, strictDecoded.softTrimmedCount) // tencent.mm trimmed again
                assertTrue(runningPss.containsKey("com.example.unset_later"))
                assertEquals(0, killAllCalls)
            }
        } finally {
            server.stop()
        }
    }
}
