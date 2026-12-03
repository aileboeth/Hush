package com.aileboeth.hush.engine

import com.aileboeth.hush.contract.HushLog
import com.aileboeth.hush.contract.HushProtocol
import com.aileboeth.hush.contract.MiniJson
import com.aileboeth.hush.contract.boolVal
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DaemonClientTest {

    @Test
    fun transparentlyReconnectsOnceWhenServerClosedIdleSocket() = runBlocking {
        val accepted = AtomicInteger(0)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val token = "0123456789abcdef0123456789abcdef"

        val serverThread = Thread {
            try {
                // Connection 1: authenticate, reply once, then immediately close (simulating idle timeout)
                server.accept().use { sock ->
                    accepted.incrementAndGet()
                    val r = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
                    val w = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8))
                    r.readLine() // handshake
                    w.write(MiniJson.stringify(mapOf("ok" to true, "protocol" to 1)))
                    w.newLine(); w.flush()
                    // Close immediately right after handshake so the next RPC sees a stale half-closed socket
                }
                // Connection 2: transparent retry must authenticate again and serve ping
                server.accept().use { sock ->
                    accepted.incrementAndGet()
                    val r = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
                    val w = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8))
                    r.readLine() // handshake
                    w.write(MiniJson.stringify(mapOf("ok" to true, "protocol" to 1)))
                    w.newLine(); w.flush()
                    r.readLine() // ping
                    w.write(MiniJson.stringify(mapOf("ok" to true, "pong" to true)))
                    w.newLine(); w.flush()
                }
            } catch (_: Throwable) {
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            val client = DaemonClient()
            assertTrue(client.connect(port, token).isSuccess)
            // Small pause so server closes connection 1 before ping
            Thread.sleep(80)
            val ping = client.call(HushProtocol.METHOD_PING)
            assertTrue("Expected transparent retry to succeed, got: ${ping.exceptionOrNull()}", ping.isSuccess)
            assertTrue(ping.getOrThrow().boolVal("pong"))
            assertTrue(accepted.get() >= 2)
            client.disconnect()
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun translatesConnectionRefusedToFriendlyChineseMessage() {
        val translated = DaemonClient.friendlyError(
            ConnectException("failed to connect to /127.0.0.1 (port 40205): ECONNREFUSED"),
            port = 40205,
        )
        assertTrue(translated.message.orEmpty().contains("守护进程已停止"))
        assertTrue(translated.message.orEmpty().contains("40205"))
    }

    @Test
    fun dropsSessionWhenDaemonDiesMidSampleApps() = runBlocking {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val token = "fedcba9876543210fedcba9876543210"

        val serverThread = Thread {
            try {
                server.accept().use { sock ->
                    val r = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
                    val w = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8))
                    r.readLine() // handshake
                    w.write(MiniJson.stringify(mapOf("ok" to true, "protocol" to 1)))
                    w.newLine(); w.flush()
                    r.readLine() // get_status succeeds
                    w.write(MiniJson.stringify(mapOf("ok" to true, "data" to mapOf("pid" to 100))))
                    w.newLine(); w.flush()
                    r.readLine() // sample_apps -> daemon dies and closes listener!
                    runCatching { server.close() }
                }
            } catch (_: Throwable) {
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            val client = DaemonClient()
            assertTrue(client.connect(port, token).isSuccess)
            assertTrue(client.call(HushProtocol.METHOD_STATUS).isSuccess)
            val sampleRes = client.call(HushProtocol.METHOD_SAMPLE_APPS)
            assertTrue("Expected sample_apps to fail after daemon death", sampleRes.isFailure)
            assertTrue("Expected currentSession to be cleared on disconnect", client.currentSession == null)
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun proactivelyRecyclesIdleSocketWithoutNoisyStaleRetryLog() = runBlocking {
        val accepted = AtomicInteger(0)
        val fakeClock = AtomicLong(1_000_000_000L)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val token = "11223344556677889900aabbccddeeff"

        val serverThread = Thread {
            try {
                // Connection 1: handshake only, stays idle until client proactively closes it
                val sock1 = server.accept()
                accepted.incrementAndGet()
                val r1 = BufferedReader(InputStreamReader(sock1.getInputStream(), StandardCharsets.UTF_8))
                val w1 = BufferedWriter(OutputStreamWriter(sock1.getOutputStream(), StandardCharsets.UTF_8))
                r1.readLine()
                w1.write(MiniJson.stringify(mapOf("ok" to true, "protocol" to 1)))
                w1.newLine(); w1.flush()

                // Connection 2: fresh connection opened proactively after idle threshold
                server.accept().use { sock2 ->
                    accepted.incrementAndGet()
                    val r2 = BufferedReader(InputStreamReader(sock2.getInputStream(), StandardCharsets.UTF_8))
                    val w2 = BufferedWriter(OutputStreamWriter(sock2.getOutputStream(), StandardCharsets.UTF_8))
                    r2.readLine() // handshake
                    w2.write(MiniJson.stringify(mapOf("ok" to true, "protocol" to 1)))
                    w2.newLine(); w2.flush()
                    r2.readLine() // ping
                    w2.write(MiniJson.stringify(mapOf("ok" to true, "pong" to true)))
                    w2.newLine(); w2.flush()
                }
                runCatching { sock1.close() }
            } catch (_: Throwable) {
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            HushLog.clear()
            val client = DaemonClient(nanoTimeProvider = { fakeClock.get() })
            assertTrue(client.connect(port, token).isSuccess)
            // Advance past the 110s proactive idle recycle threshold
            fakeClock.addAndGet(DaemonClient.IDLE_REOPEN_THRESHOLD_NANOS + 1_000_000L)
            val ping = client.call(HushProtocol.METHOD_PING)
            assertTrue("Expected proactive reconnect to succeed, got: ${ping.exceptionOrNull()}", ping.isSuccess)
            assertTrue(ping.getOrThrow().boolVal("pong"))
            assertTrue(accepted.get() == 2)
            assertFalse(
                "Proactive idle recycle must not spam 'Stale loopback socket' logs",
                HushLog.snapshot().any { it.message.contains("Stale loopback socket") },
            )
            client.disconnect()
        } finally {
            runCatching { server.close() }
        }
    }
}
