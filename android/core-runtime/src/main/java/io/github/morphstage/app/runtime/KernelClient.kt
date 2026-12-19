package io.github.morphstage.app.runtime

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class KernelEvent(
    val id: String,
    val type: String,
    val timestamp: Long,
    val sessionId: String? = null,
    val payload: JsonObject = JsonObject(),
)

data class KernelHealth(
    val ok: Boolean,
    val status: String,
    val version: String,
    val uptimeMs: Long,
    val pid: Long,
    val platform: String,
    val arch: String,
)

data class KernelGitStatus(
    val initialized: Boolean,
    val branch: String,
    val headCommit: String?,
    val clean: Boolean,
    val changedFiles: List<String> = emptyList(),
)

data class KernelCommitEntry(
    val hash: String,
    val shortHash: String,
    val message: String,
    val timestamp: String,
)

data class KernelCommitResult(val committed: Boolean, val hash: String?, val message: String)

data class KernelRollbackResult(val rolledBack: Boolean, val previousCommit: String?, val currentCommit: String?)

data class KernelShutdownResult(val ok: Boolean, val pid: Long, val shuttingDown: Boolean)

data class KernelCallResult<T>(
    val success: Boolean,
    val value: T? = null,
    val error: String? = null,
    val statusCode: Int = 0,
    val cookieHeader: String? = null,
)

enum class KernelConnectionState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

class KernelClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    authToken: String? = null,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build(),
    private val logger: DiagnosticsLogger? = null,
    private val gson: Gson = Gson(),
    private val webSocketClient: OkHttpClient = httpClient,
    private val reconnectBaseDelayMs: Long = 500,
    private val reconnectMaxDelayMs: Long = 10_000,
    private val scheduler: (Long, () -> Unit) -> Unit = { delay, block ->
        Thread {
            runCatching { Thread.sleep(delay) }
            block()
        }.apply { isDaemon = true; start() }
    },
    private val callTimeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS,
    private val allowRemote: Boolean = false,
) {
    private val normalizedBase: String = normalizeBaseUrl(baseUrl)
    private val wsUrl: String = normalizedBase.replaceFirst("http://", "ws://").replaceFirst("https://", "wss://") + "/ws"
    private val boundedHttpClient = httpClient.newBuilder()
        .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
        .build()
    private val boundedWebSocketClient = webSocketClient.newBuilder()
        .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
        .build()
    val token: String = authToken ?: generateToken()

    private val gsonParser = JsonParser()
    private val eventListeners = CopyOnWriteArrayList<(KernelEvent) -> Unit>()
    private val stateListeners = CopyOnWriteArrayList<(KernelConnectionState) -> Unit>()
    private val receivedIds = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
    private val connected = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val connecting = AtomicBoolean(false)
    private val reconnectScheduled = AtomicBoolean(false)
    private val reconnectAttempts = AtomicInteger(0)
    private val reconnectCounter = AtomicInteger(0)
    @Volatile private var socket: WebSocket? = null
    private val connectionLock = Any()
    private var socketGeneration = 0L
    private var reconnectScheduleGeneration = 0L
    private var activeConnection: SocketConnection? = null

    private class SocketConnection(val generation: Long) {
        var socket: WebSocket? = null
    }

    init {
        logger?.sanitizer?.registerSecret(token)
        require(callTimeoutMs > 0) { "Kernel call timeout must be positive" }
        require(Regex("^[0-9a-f]{64}$").matches(token)) { "Auth token must be 64 lowercase hex characters" }
        require(allowRemote || isLoopbackUrl(normalizedBase)) {
            "Stage 0 kernel client only binds loopback 127.0.0.1"
        }
    }

    fun healthUrl(): String = "$normalizedBase/api/v1/health"
    fun statusUrl(): String = "$normalizedBase/api/v1/status"
    fun wsEndpoint(): String = wsUrl
    fun authHeader(): String = "Bearer $token"
    fun reconnectAttemptCount(): Int = reconnectAttempts.get()
    fun isConnected(): Boolean = connected.get()

    fun addEventListener(listener: (KernelEvent) -> Unit) { eventListeners.add(listener) }
    fun removeEventListener(listener: (KernelEvent) -> Unit) { eventListeners.remove(listener) }
    fun addStateListener(listener: (KernelConnectionState) -> Unit) { stateListeners.add(listener) }

    private fun emitState(state: KernelConnectionState) { stateListeners.forEach { runCatching { it(state) } } }

    private fun authorizedRequest(path: String): Request.Builder = Request.Builder()
        .url(normalizedBase + path)
        .header("Authorization", "Bearer $token")

    private fun execute(request: Request, quiet: Boolean = false): KernelCallResult<JsonElement> {
        return try {
            boundedHttpClient.newCall(request).execute().use { response ->
                val body = readBodyBounded(response)
                if (!response.isSuccessful) {
                    if (!quiet) {
                        logger?.warn("kernel-http", "Kernel request rejected", mapOf(
                            "status" to response.code, "path" to request.url.encodedPath,
                        ))
                    }
                    return KernelCallResult(false, null, extractError(body, response.code), response.code)
                }
                val parsed = runCatching { gsonParser.parse(body) }.getOrNull()
                KernelCallResult(true, parsed, null, response.code, response.headers["Set-Cookie"])
            }
        } catch (t: Throwable) {
            if (!quiet) {
                logger?.warn("kernel-http", "Kernel request failed", mapOf(
                    "path" to request.url.encodedPath, "error" to (t.message ?: t.javaClass.simpleName),
                ))
            }
            KernelCallResult(false, null, t.message ?: t.javaClass.simpleName, 0)
        }
    }

    private fun extractError(body: String, code: Int): String {
        val parsed = runCatching { gsonParser.parse(body).asJsonObject }.getOrNull()
        val msg = parsed?.get("message")?.takeIf { it.isJsonPrimitive }?.asString
        return msg ?: "HTTP $code"
    }

    private fun readBodyBounded(response: Response): String {
        val body = response.body ?: return ""
        val output = ByteArrayOutputStream()
        val input = body.byteStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0
        while (true) {
            val count = input.read(buffer, 0, minOf(buffer.size, MAX_HTTP_RESPONSE_BYTES + 1 - total))
            if (count < 0) break
            total += count
            if (total > MAX_HTTP_RESPONSE_BYTES) {
                throw IOException("Kernel response exceeds the configured size limit")
            }
            output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8.name())
    }

    fun health(quiet: Boolean = false): KernelCallResult<KernelHealth> {
        val r = execute(authorizedRequest("/api/v1/health").get().build(), quiet)
        val obj = r.value?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return KernelCallResult(false, null, r.error ?: "Invalid health payload", r.statusCode)
        return KernelCallResult(true, KernelHealth(
            ok = obj.bool("ok"), status = obj.str("status"), version = obj.str("version"),
            uptimeMs = obj.long("uptimeMs"), pid = obj.long("pid"),
            platform = obj.str("platform"), arch = obj.str("arch"),
        ), null, r.statusCode)
    }

    fun status(): KernelCallResult<JsonObject> {
        val r = execute(authorizedRequest("/api/v1/status").get().build())
        val obj = r.value?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return KernelCallResult(false, null, r.error ?: "Invalid status payload", r.statusCode)
        return KernelCallResult(true, obj, null, r.statusCode)
    }

    fun gitStatus(): KernelCallResult<KernelGitStatus> {
        val r = execute(authorizedRequest("/api/v1/git/status").get().build())
        val obj = r.value?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return KernelCallResult(false, null, r.error ?: "Invalid git status payload", r.statusCode)
        val changed = obj.getAsJsonArray("changedFiles")?.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString } ?: emptyList()
        return KernelCallResult(true, KernelGitStatus(
            initialized = obj.bool("initialized"), branch = obj.str("branch"),
            headCommit = obj.strOrNull("headCommit"), clean = obj.bool("clean"), changedFiles = changed,
        ), null, r.statusCode)
    }

    fun gitLog(limit: Int = 20): KernelCallResult<List<KernelCommitEntry>> {
        val r = execute(authorizedRequest("/api/v1/git/log?limit=$limit").get().build())
        val obj = r.value?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return KernelCallResult(false, null, r.error ?: "Invalid git log payload", r.statusCode)
        val commits = obj.getAsJsonArray("commits")?.map { el ->
            val c = el.asJsonObject
            KernelCommitEntry(c.str("hash"), c.str("shortHash"), c.str("message"), c.str("timestamp"))
        } ?: emptyList()
        return KernelCallResult(true, commits, null, r.statusCode)
    }

    fun gitCommit(message: String): KernelCallResult<KernelCommitResult> {
        val payload = JsonObject().apply { addProperty("message", message) }
        val r = execute(authorizedRequest("/api/v1/git/commit")
            .post(gson.toJson(payload).toRequestBody(JSON_MEDIA)).build())
        val obj = r.value?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return KernelCallResult(false, null, r.error ?: "Invalid commit payload", r.statusCode)
        return KernelCallResult(true, KernelCommitResult(obj.bool("committed"), obj.strOrNull("hash"), obj.str("message")), null, r.statusCode)
    }

    fun gitRollback(target: String? = null): KernelCallResult<KernelRollbackResult> {
        val payload = JsonObject().apply { if (target != null) addProperty("target", target) }
        val r = execute(authorizedRequest("/api/v1/git/rollback")
            .post(gson.toJson(payload).toRequestBody(JSON_MEDIA)).build())
        val obj = r.value?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return KernelCallResult(false, null, r.error ?: "Invalid rollback payload", r.statusCode)
        return KernelCallResult(true, KernelRollbackResult(
            obj.bool("rolledBack"), obj.strOrNull("previousCommit"), obj.strOrNull("currentCommit"),
        ), null, r.statusCode)
    }

    fun diagnostics(limit: Int = 100): KernelCallResult<JsonObject> {
        val r = execute(authorizedRequest("/api/v1/diagnostics?limit=$limit").get().build())
        val obj = r.value?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return KernelCallResult(false, null, r.error ?: "Invalid diagnostics payload", r.statusCode)
        return KernelCallResult(true, obj, null, r.statusCode)
    }

    /** Requests graceful kernel shutdown via Bearer-only POST /api/v1/shutdown. */
    fun shutdown(): KernelCallResult<KernelShutdownResult> {
        val r = execute(authorizedRequest("/api/v1/shutdown")
            .post("{}".toRequestBody(JSON_MEDIA)).build(), quiet = true)
        val obj = r.value?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return KernelCallResult(false, null, r.error ?: "Invalid shutdown payload", r.statusCode)
        return KernelCallResult(true, KernelShutdownResult(
            ok = obj.bool("ok"), pid = obj.long("pid"), shuttingDown = obj.bool("shuttingDown"),
        ), null, r.statusCode)
    }

    /** Mints an HttpOnly stage session cookie so the WebView can load /stage/ with only the cookie. */
    fun createStageSession(): KernelCallResult<JsonObject> {
        val r = execute(authorizedRequest("/api/v1/stage/session")
            .post("{}".toRequestBody(JSON_MEDIA)).build())
        val obj = r.value?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return KernelCallResult(false, null, r.error ?: "Invalid stage session payload", r.statusCode)
        return KernelCallResult(true, obj, null, r.statusCode, r.cookieHeader)
    }

    fun stageUrl(): String = "$normalizedBase/stage/"

    /**
     * Opens the authenticated WebSocket. The Bearer token is sent in the handshake headers
     * and is never logged. Reconnect uses exponential backoff and stops after [close].
     */
    fun connect() {
        val connection = synchronized(connectionLock) {
            if (closed.get() || connected.get() || connecting.get()) return
            reconnectScheduleGeneration++
            reconnectScheduled.set(false)
            connecting.set(true)
            SocketConnection(++socketGeneration).also { activeConnection = it }
        }
        emitState(KernelConnectionState.CONNECTING)
        val request = Request.Builder()
            .url(wsUrl)
            .header("Authorization", "Bearer $token")
            .build()
        try {
            val created = boundedWebSocketClient.newWebSocket(request, object : WebSocketListener() {
                private fun isCurrent(webSocket: WebSocket? = null): Boolean = synchronized(connectionLock) {
                    if (activeConnection !== connection || connection.generation != socketGeneration || closed.get()) {
                        false
                    } else if (webSocket == null) {
                        true
                    } else {
                        // Before onOpen/assignment the connection has no socket reference yet;
                        // after that point every callback must belong to the exact current socket.
                        (connection.socket == null || connection.socket === webSocket) &&
                            (socket == null || socket === webSocket)
                    }
                }

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val accepted = synchronized(connectionLock) {
                        if (activeConnection !== connection ||
                            connection.generation != socketGeneration || closed.get()
                        ) {
                            false
                        } else {
                            connection.socket = webSocket
                            socket = webSocket
                            connecting.set(false)
                            reconnectScheduled.set(false)
                            connected.set(true)
                            reconnectAttempts.set(0)
                            true
                        }
                    }
                    if (!accepted) {
                        webSocket.close(1000, "stale connection")
                        return
                    }
                    emitState(KernelConnectionState.CONNECTED)
                    logger?.info("kernel-ws", "WebSocket connected")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (!isCurrent(webSocket)) return
                    if (text.length > MAX_WS_MESSAGE_CHARS) {
                        logger?.warn("kernel-ws", "WebSocket message exceeds the size limit", mapOf("characters" to text.length))
                        webSocket.close(1009, "message too large")
                        return
                    }
                    handleIncoming(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    // A stale socket from a previous generation must never close/take over the
                    // currently active connection.
                    if (!isCurrent(webSocket)) return
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!isCurrent(webSocket)) return
                    if (finishConnection(connection, webSocket)) {
                        scheduleReconnect("closed:$code", connection.generation)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!isCurrent(webSocket)) return
                    if (!finishConnection(connection, webSocket)) return
                    logger?.warn("kernel-ws", "WebSocket failure", mapOf(
                        "error" to (t.message ?: t.javaClass.simpleName),
                        "status" to (response?.code ?: 0),
                    ))
                    scheduleReconnect("failure:${t.javaClass.simpleName}", connection.generation)
                }
            })
            val accepted = synchronized(connectionLock) {
                if (activeConnection === connection && !closed.get()) {
                    connection.socket = created
                    socket = created
                    true
                } else {
                    false
                }
            }
            if (!accepted) created.cancel()
        } catch (t: Throwable) {
            val current = synchronized(connectionLock) {
                if (activeConnection !== connection || connection.generation != socketGeneration) false else {
                    activeConnection = null
                    socket = null
                    connecting.set(false)
                    connected.set(false)
                    true
                }
            }
            if (!current) return
            logger?.warn("kernel-ws", "WebSocket creation failed", mapOf(
                "error" to (t.message ?: t.javaClass.simpleName),
            ))
            scheduleReconnect("create:${t.javaClass.simpleName}", connection.generation)
        }
    }

    private fun finishConnection(connection: SocketConnection, webSocket: WebSocket): Boolean =
        synchronized(connectionLock) {
            if (activeConnection !== connection || connection.generation != socketGeneration ||
                (connection.socket != null && connection.socket !== webSocket) ||
                (socket != null && socket !== webSocket)
            ) return@synchronized false
            activeConnection = null
            if (socket === webSocket) socket = null
            connecting.set(false)
            connected.set(false)
            true
        }

    fun sendPing() {
        val envelope = JsonObject().apply {
            addProperty("id", UUID.randomUUID().toString())
            addProperty("type", "ping")
            addProperty("timestamp", System.currentTimeMillis())
            add("payload", JsonObject())
        }
        socket?.send(gson.toJson(envelope))
    }

    fun close() {
        val toClose = synchronized(connectionLock) {
            closed.set(true)
            socketGeneration++
            val current = socket ?: activeConnection?.socket
            activeConnection = null
            connected.set(false)
            connecting.set(false)
            reconnectScheduled.set(false)
            socket = null
            current
        }
        toClose?.close(1000, "client shutdown")
        emitState(KernelConnectionState.DISCONNECTED)
    }

    private fun scheduleReconnect(reason: String, failedGeneration: Long) {
        val scheduleGeneration: Long
        val attempt: Int
        synchronized(connectionLock) {
            if (closed.get() || socketGeneration != failedGeneration || activeConnection != null) return
            if (!reconnectScheduled.compareAndSet(false, true)) return
            scheduleGeneration = ++reconnectScheduleGeneration
            attempt = reconnectAttempts.incrementAndGet()
        }
        emitState(KernelConnectionState.RECONNECTING)
        val delay = (reconnectBaseDelayMs * (1L shl minOf(attempt - 1, 5))).coerceAtMost(reconnectMaxDelayMs)
        logger?.info("kernel-ws", "Scheduling WebSocket reconnect", mapOf("attempt" to attempt, "delayMs" to delay, "reason" to reason))
        scheduler(delay) {
            val shouldConnect = synchronized(connectionLock) {
                if (closed.get() || reconnectScheduleGeneration != scheduleGeneration ||
                    socketGeneration != failedGeneration || activeConnection != null
                ) {
                    false
                } else {
                    reconnectScheduled.set(false)
                    true
                }
            }
            if (shouldConnect) connect()
        }
    }

    /** Parses the unified JSON envelope {id,type,timestamp,sessionId?,payload}. */
    fun handleIncoming(text: String): KernelEvent? {
        val element = runCatching { gsonParser.parse(text) }.getOrNull()
        val obj = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val id = obj.strOrNull("id") ?: return null
        val type = obj.strOrNull("type") ?: return null
        val timestampElement = obj.get("timestamp")
        val timestamp = when {
            timestampElement == null || timestampElement.isJsonNull -> 0L
            timestampElement.isJsonPrimitive && timestampElement.asJsonPrimitive.isNumber -> timestampElement.asLong
            timestampElement.isJsonPrimitive && timestampElement.asJsonPrimitive.isString ->
                timestampElement.asString.toLongOrNull() ?: parseIsoMillis(timestampElement.asString)
            else -> 0L
        }
        val payload = obj.get("payload")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        val event = KernelEvent(id, type, timestamp, obj.strOrNull("sessionId"), payload)

        // Deduplicate redelivered events during reconnect replay.
        if (!receivedIds.add(id)) return event
        if (receivedIds.size > MAX_SEEN_IDS) {
            synchronized(receivedIds) {
                while (receivedIds.size > MAX_SEEN_IDS) receivedIds.remove(receivedIds.first())
            }
        }
        when (type) {
            "stage.reload" -> {
                val count = reconnectCounter.incrementAndGet()
                logger?.info("kernel-ws", "stage.reload received", mapOf("reloadCount" to count, "payload" to payload.toString()))
            }
            "ping" -> {
                val pong = JsonObject().apply {
                    addProperty("id", UUID.randomUUID().toString())
                    addProperty("type", "pong")
                    addProperty("timestamp", System.currentTimeMillis())
                    add("payload", JsonObject().apply { addProperty("replyTo", id) })
                }
                socket?.send(gson.toJson(pong))
            }
            "pong" -> logger?.debug("kernel-ws", "pong received")
            "kernel.status", "kernel.ready" -> logger?.info("kernel-ws", "kernel status event", mapOf("type" to type))
        }
        eventListeners.forEach { runCatching { it(event) } }
        return event
    }

    private fun parseIsoMillis(value: String): Long {
        return runCatching { java.time.Instant.parse(value).toEpochMilli() }.getOrElse {
            runCatching {
                val format = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
                format.timeZone = java.util.TimeZone.getTimeZone("UTC")
                format.parse(value)?.time ?: 0L
            }.getOrDefault(0L)
        }
    }

    private fun JsonObject.str(name: String): String =
        get(name)?.takeIf { it.isJsonPrimitive }?.asString ?: ""

    private fun JsonObject.strOrNull(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.bool(name: String): Boolean =
        runCatching { get(name)?.asBoolean ?: false }.getOrDefault(false)

    private fun JsonObject.long(name: String): Long =
        runCatching { get(name)?.asLong ?: 0L }.getOrDefault(0L)

    companion object {
        const val DEFAULT_PORT = 18765
        const val DEFAULT_BASE_URL = "http://127.0.0.1:$DEFAULT_PORT"
        private const val DEFAULT_CALL_TIMEOUT_MS = 30_000L
        private const val MAX_HTTP_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val MAX_WS_MESSAGE_CHARS = 1024 * 1024
        private const val MAX_SEEN_IDS = 500
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /** Random 64-character lowercase hex auth token (32 random bytes). */
        fun generateToken(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun normalizeBaseUrl(url: String): String {
            val trimmed = url.trim().trimEnd('/')
            require(trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                "Kernel base URL must be http(s)://"
            }
            return trimmed
        }

        fun isLoopbackUrl(url: String): Boolean {
            // URI.host keeps IPv6 brackets ("[::1]") on some JDK versions; normalize both forms.
            val host = runCatching { java.net.URI(url).host }.getOrNull()
                ?.trim()
                ?.trim('[', ']')
                ?: return false
            return host == "127.0.0.1" || host == "localhost" || host == "::1"
        }
    }
}
