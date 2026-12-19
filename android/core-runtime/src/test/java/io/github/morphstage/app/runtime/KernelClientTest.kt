package io.github.morphstage.app.runtime

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class KernelClientTest {
    @get:Rule val tmp = TemporaryFolder()
    private val token = "0123456789abcdef".repeat(4) // 64 hex

    private val httpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .retryOnConnectionFailure(false)
        .build()

    private fun newClient(port: Int, tokenOverride: String = token, logger: DiagnosticsLogger? = null): KernelClient =
        KernelClient("http://127.0.0.1:$port", tokenOverride, httpClient, logger)

    @Test fun generatedTokenIs64LowercaseHexAndUnique() {
        val a = KernelClient.generateToken()
        val b = KernelClient.generateToken()
        assertTrue(Regex("^[0-9a-f]{64}$").matches(a))
        assertTrue(Regex("^[0-9a-f]{64}$").matches(b))
        assertTrue(a != b)
    }

    @Test fun sendsBearerHeaderOnHttpHealthAndParsesPayload() {
        TestHttpServer { req ->
            assertEquals("Bearer $token", req.headers["authorization"])
            TestHttpResponse(body = "{\"ok\":true,\"status\":\"ready\",\"version\":\"0.1.0-stage0\",\"uptimeMs\":5,\"pid\":7,\"platform\":\"linux\",\"arch\":\"arm64\"}".toByteArray())
        }.use { server ->
            val result = newClient(server.port).health()
            assertTrue(result.success)
            assertEquals("ready", result.value!!.status)
            assertEquals("0.1.0-stage0", result.value!!.version)
            assertEquals("/api/v1/health", server.requests.first().path)
        }
    }

    @Test fun unauthorizedResponseFailsAndTokenNotLogged() {
        val logger = DiagnosticsLogger(tmp.newFolder("diag"))
        TestHttpServer { TestHttpResponse(401, "Unauthorized", body = "{\"error\":\"UNAUTHORIZED\",\"message\":\"Missing or invalid auth token\"}".toByteArray()) }.use { server ->
            val result = newClient(server.port, logger = logger).status()
            assertFalse(result.success)
            assertEquals(401, result.statusCode)
            assertTrue(result.error!!.contains("Missing or invalid"))
            val logs = logger.recent(20).joinToString(" ") { it.message + it.meta }
            assertFalse(logs.contains(token))
            assertTrue(logger.sanitizer.sanitize("Bearer $token").contains(LogSanitizer.REDACTED))
        }
    }

    @Test fun quietHealthPollDoesNotFloodDiagnosticsWhileKernelStarts() {
        val logger = DiagnosticsLogger(tmp.newFolder("diag-quiet"))
        TestHttpServer { TestHttpResponse(503, "Unavailable") }.use { server ->
            val client = newClient(server.port, logger = logger)
            repeat(10) { assertFalse(client.health(quiet = true).success) }
            assertTrue(logger.recent(50).none { it.category == "kernel-http" })
        }
    }

    @Test fun httpCallHasTotalDeadlineEvenWhenServerKeepsRespondingSlowly() {
        TestHttpServer {
            Thread.sleep(1_000)
            TestHttpResponse(body = "{\"ok\":true}".toByteArray())
        }.use { server ->
            val client = KernelClient(
                "http://127.0.0.1:${server.port}", token, httpClient, callTimeoutMs = 100,
            )
            val result = client.health(quiet = true)
            assertFalse(result.success)
            assertEquals(0, result.statusCode)
        }
    }

    @Test fun oversizedHttpResponsesAreRejectedBeforeJsonParsing() {
        TestHttpServer {
            TestHttpResponse(body = ByteArray(2 * 1024 * 1024 + 1) { 'x'.code.toByte() })
        }.use { server ->
            val result = newClient(server.port).health(quiet = true)
            assertFalse(result.success)
            assertEquals(0, result.statusCode)
            assertTrue(result.error!!.contains("size limit"))
        }
    }

    @Test fun gitEndpointsUseExpectedPathsAndBodies() {
        TestHttpServer { req ->
            when (req.path) {
                "/api/v1/git/status" -> TestHttpResponse(body = "{\"initialized\":true,\"branch\":\"main\",\"headCommit\":\"abc\",\"clean\":true,\"changedFiles\":[]}".toByteArray())
                "/api/v1/git/log?limit=5" -> TestHttpResponse(body = "{\"commits\":[{\"hash\":\"abc\",\"shortHash\":\"abc\",\"message\":\"init\",\"timestamp\":\"2026-01-01T00:00:00Z\"}]}".toByteArray())
                "/api/v1/git/commit" -> TestHttpResponse(body = "{\"committed\":true,\"hash\":\"def\",\"message\":\"snapshot\"}".toByteArray())
                "/api/v1/git/rollback" -> TestHttpResponse(body = "{\"rolledBack\":true,\"previousCommit\":\"def\",\"currentCommit\":\"abc\"}".toByteArray())
                else -> TestHttpResponse(404, "Not Found")
            }
        }.use { server ->
            val client = newClient(server.port)
            assertTrue(client.gitStatus().value!!.initialized)
            assertEquals("init", client.gitLog(5).value!!.first().message)
            assertTrue(client.gitCommit("snapshot").value!!.committed)
            assertTrue(client.gitRollback("abc").value!!.rolledBack)
            assertEquals(4, server.requests.size)
            val commit = server.requests.first { it.path == "/api/v1/git/commit" }
            assertEquals("POST", commit.method)
            assertTrue(commit.body.contains("\"message\":\"snapshot\""))
            val rollback = server.requests.first { it.path == "/api/v1/git/rollback" }
            assertTrue(rollback.body.contains("\"target\":\"abc\""))
            assertTrue(server.requests.all { it.headers["authorization"] == "Bearer $token" })
        }
    }

    @Test fun stageSessionUsesPostAndCapturesSetCookie() {
        TestHttpServer { req ->
            assertEquals("POST", req.method)
            assertEquals("/api/v1/stage/session", req.path)
            TestHttpResponse(headers = mapOf("Set-Cookie" to "morphstage_stage_session=abc123; Path=/; HttpOnly; SameSite=Strict; Max-Age=43200"), body = "{\"ok\":true,\"expiresAt\":123}".toByteArray())
        }.use { server ->
            val result = newClient(server.port).createStageSession()
            assertTrue(result.success)
            assertTrue(result.cookieHeader!!.startsWith("morphstage_stage_session=abc123"))
            assertEquals("http://127.0.0.1:${server.port}/stage/", newClient(server.port).stageUrl())
        }
    }

    @Test fun shutdownUsesPostWithBearerHeader() {
        TestHttpServer { req ->
            assertEquals("POST", req.method)
            assertEquals("/api/v1/shutdown", req.path)
            assertEquals("Bearer $token", req.headers["authorization"])
            TestHttpResponse(body = "{\"ok\":true,\"pid\":1833,\"shuttingDown\":true}".toByteArray())
        }.use { server ->
            val result = newClient(server.port).shutdown()
            assertTrue(result.success)
            assertEquals(true, result.value!!.get("shuttingDown").asBoolean)
            assertEquals(1833L, result.value!!.get("pid").asLong)
        }
    }

    @Test fun parsesUnifiedEventEnvelopeAndHandlesStageReload() {
        val client = newClient(1)
        val events = mutableListOf<KernelEvent>()
        client.addEventListener { events.add(it) }
        val payload = "{\"id\":\"e1\",\"type\":\"stage.reload\",\"timestamp\":1700000000000,\"sessionId\":\"s1\",\"payload\":{\"reason\":\"change\",\"reloadCount\":2}}"
        val event = client.handleIncoming(payload)
        assertNotNull(event)
        assertEquals("e1", event!!.id)
        assertEquals("stage.reload", event.type)
        assertEquals(1700000000000L, event.timestamp)
        assertEquals("s1", event.sessionId)
        assertEquals(2, event.payload.get("reloadCount").asInt)
        assertEquals(1, events.size)
        // Duplicate delivery during reconnect replay is deduplicated for listeners.
        client.handleIncoming(payload)
        assertEquals(1, events.size)
        // ISO timestamps are accepted too.
        val iso = client.handleIncoming("{\"id\":\"e2\",\"type\":\"kernel.status\",\"timestamp\":\"2026-01-01T00:00:00Z\",\"payload\":{\"status\":\"ready\"}}")
        assertEquals(1767225600000L, iso!!.timestamp)
    }

    @Test fun malformedOrMissingIdEnvelopeIsIgnored() {
        val client = newClient(1)
        assertNull(client.handleIncoming("not json"))
        assertNull(client.handleIncoming("{\"type\":\"stage.reload\"}"))
        assertNull(client.handleIncoming("{\"id\":\"x\"}"))
    }

    @Test fun connectsWebSocketWithBearerTokenAndReceivesStageReload() {
        val frame = "{\"id\":\"evt1\",\"type\":\"stage.reload\",\"timestamp\":1700000000000,\"payload\":{\"reason\":\"hot\"}}"
        TestWebSocketServer(frame).use { server ->
            val client = newClient(server.port)
            val events = mutableListOf<KernelEvent>()
            val latch = CountDownLatch(1)
            client.addEventListener { events.add(it); if (it.type == "stage.reload") latch.countDown() }
            client.connect()
            assertTrue("Expected stage.reload WS event", latch.await(5, TimeUnit.SECONDS))
            assertEquals("stage.reload", events.first().type)
            assertEquals("/ws", server.requestLine.get()!!.split(" ")[1])
            assertEquals("Bearer $token", server.headers["authorization"])
            assertEquals("websocket", server.headers["upgrade"]?.lowercase())
            client.close()
        }
    }

    @Test fun wsHandshakeWithoutTokenIsRejectedByKernel() {
        TestHttpServer { TestHttpResponse(401, "Unauthorized", body = "{\"error\":\"UNAUTHORIZED\"}".toByteArray()) }.use { server ->
            val latch = CountDownLatch(1)
            val failedCode = AtomicReference<Int>()
            httpClient.newWebSocket(
                Request.Builder().url("ws://127.0.0.1:${server.port}/ws").build(),
                object : WebSocketListener() {
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                        failedCode.set(response?.code ?: -1); latch.countDown()
                    }
                },
            )
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            assertEquals(401, failedCode.get())
            assertEquals("/ws", server.requests.first().path)
        }
    }

    @Test fun repeatedConnectDoesNotOpenParallelWebSockets() {
        val frame = "{\"id\":\"evt1\",\"type\":\"kernel.status\",\"timestamp\":1700000000000,\"payload\":{}}"
        TestWebSocketServer(frame).use { server ->
            val client = newClient(server.port)
            val connectedLatch = CountDownLatch(1)
            client.addStateListener { if (it == KernelConnectionState.CONNECTED) connectedLatch.countDown() }
            client.connect()
            client.connect()
            client.connect()
            assertTrue(connectedLatch.await(5, TimeUnit.SECONDS))
            Thread.sleep(150)
            assertEquals(1, server.handshakeCount.get())
            assertTrue(client.isConnected())
            client.close()
        }
    }

    @Test fun connectGuardPreventsReconnectAfterClose() {
        val client = newClient(1)
        client.close()
        client.connect()
        assertFalse(client.isConnected())
        assertEquals(0, client.reconnectAttemptCount())
    }

    @Test fun rejectsNonHexTokenAndNonLoopbackUrl() {
        val badToken = runCatching { KernelClient("http://127.0.0.1:1", "not-a-token") }.exceptionOrNull()
        assertTrue(badToken is IllegalArgumentException)
        val badUrl = runCatching { KernelClient("http://192.168.1.5:18765", token) }.exceptionOrNull()
        assertTrue(badUrl is IllegalArgumentException)
    }

    @Test fun acceptsBracketedIpv6LoopbackAndRemoteWhenExplicitlyAllowed() {
        // java.net.URI keeps the IPv6 brackets; the loopback gate must normalize them.
        assertEquals("http://[::1]:18765/stage/", KernelClient("http://[::1]:18765", token).stageUrl())
        // Non-loopback hosts stay rejected by default but can be enabled for L4 remote kernels.
        val remote = KernelClient("http://192.168.1.5:18765", token, allowRemote = true)
        assertEquals("http://192.168.1.5:18765/stage/", remote.stageUrl())
    }
}
