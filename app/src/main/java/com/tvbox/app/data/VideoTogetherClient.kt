package com.tvbox.app.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Native client for the public VideoTogether room protocol.
 *
 * This client transports room state and the official HLS manifest/redirect metadata exchange.
 * HLS manifests are served from the local playback parser cache; media segments are never proxied.
 */
class VideoTogetherClient(
    private val serverBaseUrl: String = DEFAULT_SERVER_BASE_URL,
    private val language: String = "zh-CN",
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build(),
    private val strictHttpClient: OkHttpClient = httpClient,
    private var activeHttpClient: OkHttpClient = strictHttpClient,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    },
) {
    private val _connection = MutableStateFlow(VideoTogetherConnection.DISCONNECTED)
    val connection: StateFlow<VideoTogetherConnection> = _connection

    private val _events = MutableSharedFlow<VideoTogetherEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<VideoTogetherEvent> = _events

    private val tempUserId: String = UUID.randomUUID().toString()
    private val protocolScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Redirect resolution is metadata-only; bound it so a stalled segment server cannot
    // leave an official url_req unanswered indefinitely. The main playback client is untouched.
    private val redirectResolutionClient = activeHttpClient.newBuilder()
        .callTimeout(5, TimeUnit.SECONDS)
        .build()
    @Volatile
    private var socket: WebSocket? = null
    private var activeRoomName: String? = null
    private var activePassword: String? = null
    private var hostMode: Boolean = false
    @Volatile
    private var lastHostStateData: JsonObject? = null
    @Volatile
    private var lastMemberStateData: JsonObject? = null
    @Volatile
    private var lastRoomStateSentAtMs: Long = 0L
    @Volatile
    private var serverTimeOffsetSeconds: Double = 0.0
    private var roomKeepAliveJob: Job? = null

    /** Logs room ownership and background task state without changing the room session. */
    fun logLifecycleCheckpoint(stage: String) {
        runCatching {
            android.util.Log.w(
                "VideoTogether",
                "room_lifecycle_checkpoint stage=$stage client_id=${System.identityHashCode(this)} " +
                    "room_active=${!activeRoomName.isNullOrBlank()} host=$hostMode " +
                    "keepalive_active=${roomKeepAliveJob?.isActive == true} " +
                    "reconnect_active=${reconnectJob?.isActive == true} socket_active=${socket != null} " +
                    "closed_by_user=$closedByUser connection=${_connection.value}",
            )
        }
    }
    private var reconnectJob: Job? = null
    private var reconnectAttempt: Int = 0

    @Volatile
    private var closedByUser: Boolean = false

    /**
     * Creates/claims a room using the same HTTP endpoint as the official browser extension,
     * then opens its WebSocket and publishes the initial host state.
     */
    suspend fun createRoom(
        name: String,
        password: String,
        mediaUrl: String,
        title: String,
        currentTimeSeconds: Double = 0.0,
        durationSeconds: Double = 0.0,
        paused: Boolean = true,
        playbackRate: Double = 1.0,
    ): VideoTogetherRoom = withContext(Dispatchers.IO) {
        require(name.isNotBlank()) { "房间名称不能为空" }
        require(mediaUrl.isNotBlank()) { "当前视频地址不能为空" }
        activeRoomName = name
        activePassword = password
        hostMode = true
        closedByUser = false

        val localTimestamp = nowSeconds()
        val url = serverBaseUrl.toHttpUrl().newBuilder()
            .addPathSegments("room/update")
            .addQueryParameter("name", name)
            .addQueryParameter("password", password)
            .addQueryParameter("tempUser", tempUserId)
            .addQueryParameter("language", language)
            .addQueryParameter("playbackRate", playbackRate.toString())
            .addQueryParameter("currentTime", currentTimeSeconds.toString())
            .addQueryParameter("paused", paused.toString())
            .addQueryParameter("url", mediaUrl)
            .addQueryParameter("lastUpdateClientTime", localTimestamp.toString())
            .addQueryParameter("duration", durationSeconds.toString())
            .addQueryParameter("protected", (password.isNotEmpty()).toString())
            .addQueryParameter("videoTitle", title)
            .build()

        val request = Request.Builder().url(url).get().build()
        val response = try {
            val call = activeHttpClient.newCall(request)
            call.timeout().timeout(20, TimeUnit.SECONDS)
            call.execute()
        } catch (error: SSLHandshakeException) {
            // First attempt always uses normal platform certificate validation.
            // Only this VideoTogether endpoint may fall back after a certificate-chain failure.
            android.util.Log.w("VideoTogether", "strict_tls_failed; retrying room creation with certificate-chain checks disabled for this endpoint", error)
            activeHttpClient = buildEndpointFallbackClient()
            val retry = activeHttpClient.newCall(request)
            retry.timeout().timeout(20, TimeUnit.SECONDS)
            retry.execute()
        }
        val body = response.body?.string().orEmpty()
        if (!response.isSuccessful) {
            throw IOException("创建一起看房间失败：HTTP ${response.code} ${body.take(300)}")
        }
        val root = runCatching { json.parseToJsonElement(body) }.getOrElse {
            throw IOException("一起看服务器返回了无效数据", it)
        }
        val roomJson = root as? JsonObject ?: throw IOException("一起看服务器返回格式不正确")
        roomJson["errorMessage"]?.toString()?.trim('"')?.takeIf { it.isNotBlank() }?.let {
            throw IOException(it)
        }
        val room = runCatching { json.decodeFromString<VideoTogetherRoom>(roomJson.toString()) }
            .getOrElse { throw IOException("无法解析房间信息", it) }
        updateServerClock(room.timestamp)

        // Save the created room snapshot before opening the socket. If the socket
        // opens asynchronously (or the network is temporarily unavailable), onOpen
        // can still restore the host's room state without losing the room identity.
        val localTimestampForState = nowSeconds()
        lastHostStateData = buildJsonObject {
            put("tempUser", tempUserId)
            put("password", password)
            put("name", name)
            put("playbackRate", playbackRate)
            put("currentTime", currentTimeSeconds)
            put("paused", paused)
            put("url", mediaUrl)
            put("lastUpdateClientTime", localTimestampForState)
            put("duration", durationSeconds)
            put("protected", password.isNotEmpty())
            put("videoTitle", title)
            put("sendLocalTimestamp", localTimestampForState)
            put("m3u8Url", mediaUrl.takeIf { it.contains(".m3u8", ignoreCase = true) }.orEmpty())
        }
        lastRoomStateSentAtMs = System.currentTimeMillis()
        // Refresh immediately with the calibrated server clock. This prevents a device
        // whose system clock is skewed by several minutes from losing the room before
        // the first periodic heartbeat runs.
        lastHostStateData?.let(::refreshHostRoomOverHttp)
        startRoomKeepAlive()
        connectSocket()
        room
    }

    /** Connects to an existing room as a member. Join success arrives as a room/join event. */
    fun joinRoom(name: String, password: String) {
        require(name.isNotBlank()) { "房间名称不能为空" }
        activeRoomName = name
        activePassword = password
        hostMode = false
        closedByUser = false
        lastMemberStateData = null
        lastRoomStateSentAtMs = 0L
        startRoomKeepAlive()
        connectSocket()
        // The join request is sent from onOpen, so reconnects follow the same path.
    }

    /** Publishes host playback state. Call periodically and on play/pause/seek/speed changes. */
    fun sendHostState(
        mediaUrl: String,
        title: String,
        currentTimeSeconds: Double,
        durationSeconds: Double,
        paused: Boolean,
        playbackRate: Double,
        m3u8Url: String = "",
    ) {
        val name = activeRoomName ?: return
        val password = activePassword ?: return
        if (!hostMode) return
        val localTimestamp = nowSeconds()
        val data = buildJsonObject {
            put("tempUser", tempUserId)
            put("password", password)
            put("name", name)
            put("playbackRate", playbackRate)
            put("currentTime", currentTimeSeconds)
            put("paused", paused)
            put("url", mediaUrl)
            put("lastUpdateClientTime", localTimestamp)
            put("duration", durationSeconds)
            put("protected", password.isNotEmpty())
            put("videoTitle", title)
            put("sendLocalTimestamp", localTimestamp)
            put("m3u8Url", m3u8Url)
        }
        lastHostStateData = data
        lastRoomStateSentAtMs = System.currentTimeMillis()
        send("/room/update", data)
    }

    /** Reports member presence using the official protocol's intentionally misspelled field. */
    fun sendMemberState(mediaUrl: String, isLoading: Boolean = false) {
        val name = activeRoomName ?: return
        val password = activePassword ?: return
        if (hostMode) return
        val localTimestamp = nowSeconds()
        val data = buildJsonObject {
            put("roomName", name)
            put("password", password)
            put("sendLocalTimestamp", localTimestamp)
            put("userId", tempUserId)
            put("isLoadding", isLoading)
            put("currentUrl", mediaUrl)
        }
        lastMemberStateData = data
        lastRoomStateSentAtMs = System.currentTimeMillis()
        send("/room/update_member", data)
    }

    /**
     * Immediately renews a host room when leaving the player. The room session is owned
     * by this client, not by PlayerScreen, so navigation must not leave the server lease
     * waiting for the next periodic keep-alive tick.
     */
    fun preserveRoomAfterPlayerExit() {
        if (closedByUser || !hostMode || activeRoomName.isNullOrBlank()) return
        val previous = lastHostStateData ?: return
        val now = nowSeconds()
        val heartbeat = buildJsonObject {
            previous.forEach { (key, value) -> put(key, value) }
            put("paused", true)
            put("lastUpdateClientTime", now)
            put("sendLocalTimestamp", now)
        }
        lastHostStateData = heartbeat
        lastRoomStateSentAtMs = System.currentTimeMillis()
        runCatching {
            android.util.Log.i(
                "VideoTogether",
                "host_room_player_exit_refresh_scheduled client_id=${System.identityHashCode(this)}",
            )
        }
        protocolScope.launch {
            refreshHostRoomOverHttp(heartbeat)
        }
    }

    fun leaveRoom() {
        runCatching {
            android.util.Log.w(
                "VideoTogether",
                "leave_room invoked host=$hostMode room_active=${!activeRoomName.isNullOrBlank()}",
                Throwable("leaveRoom caller"),
            )
        }
        closedByUser = true
        roomKeepAliveJob?.cancel()
        roomKeepAliveJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        socket?.close(1000, "leave room")
        socket = null
        activeRoomName = null
        activePassword = null
        lastHostStateData = null
        lastMemberStateData = null
        lastRoomStateSentAtMs = 0L
        hostMode = false
        reconnectAttempt = 0
        _connection.value = VideoTogetherConnection.DISCONNECTED
    }

    /**
     * Keeps the server-side room alive independently of the PlayerScreen lifecycle.
     * While the player is visible its normal 1s/5s updates take precedence. Once the
     * user returns to Home and those UI updates stop, this sends a low-frequency
     * presence update; a host heartbeat marks playback paused at the last known position.
     */
    private fun startRoomKeepAlive() {
        roomKeepAliveJob?.cancel()
        android.util.Log.i(
            "VideoTogether",
            "room_keepalive_started client_id=${System.identityHashCode(this)} host=$hostMode room_active=${!activeRoomName.isNullOrBlank()}",
        )
        roomKeepAliveJob = protocolScope.launch {
            while (!closedByUser && !activeRoomName.isNullOrBlank()) {
                delay(15_000)
                if (closedByUser || activeRoomName.isNullOrBlank()) continue
                val nowMs = System.currentTimeMillis()
                android.util.Log.i(
                    "VideoTogether",
                    "room_keepalive_tick client_id=${System.identityHashCode(this)} host=$hostMode state_age_ms=${nowMs - lastRoomStateSentAtMs} host_state=${lastHostStateData != null} member_state=${lastMemberStateData != null}",
                )
                // PlayerScreen sends host state every second. Once it is no longer visible,
                // refresh the room directly through the official HTTP endpoint as well as WS.
                // The official server expires rooms from lastUpdateClientTime (3 minute TTL),
                // so relying only on a possibly disconnected WebSocket is not sufficient.
                if (nowMs - lastRoomStateSentAtMs < 4_000L) continue
                val now = nowSeconds()
                if (hostMode) {
                    val previous = lastHostStateData
                    if (previous == null) {
                        android.util.Log.e("VideoTogether", "host_room_keepalive_skipped reason=missing_host_state")
                        continue
                    }
                    val heartbeat = buildJsonObject {
                        previous.forEach { (key, value) -> put(key, value) }
                        put("paused", true)
                        put("lastUpdateClientTime", now)
                        put("sendLocalTimestamp", now)
                    }
                    lastHostStateData = heartbeat
                    lastRoomStateSentAtMs = nowMs
                    send("/room/update", heartbeat)
                    refreshHostRoomOverHttp(heartbeat)
                } else {
                    val previous = lastMemberStateData ?: continue
                    val heartbeat = buildJsonObject {
                        previous.forEach { (key, value) -> put(key, value) }
                        put("sendLocalTimestamp", now)
                        put("isLoadding", false)
                    }
                    lastMemberStateData = heartbeat
                    lastRoomStateSentAtMs = nowMs
                    if (socket != null) send("/room/update_member", heartbeat)
                }
            }
        }
    }

    /**
     * Refreshes the host lease using the same official HTTP endpoint used to create a room.
     * This works even while the WebSocket is reconnecting or temporarily unavailable.
     */
    private fun refreshHostRoomOverHttp(data: JsonObject) {
        val fields = listOf(
            "name", "password", "tempUser", "language", "playbackRate", "currentTime",
            "paused", "url", "lastUpdateClientTime", "duration", "protected", "videoTitle", "m3u8Url",
        )
        val urlBuilder = serverBaseUrl.toHttpUrl().newBuilder().addPathSegments("room/update")
        fields.forEach { key ->
            // Read the decoded primitive content rather than stripping JSON quotes.
            // toString() preserves JSON escaping, which can corrupt passwords, room names,
            // and signed media URLs when they contain quotes, backslashes, or Unicode escapes.
            val value = data[key]?.let { element ->
                (element as? JsonPrimitive)?.content ?: element.toString()
            } ?: when (key) {
                "language" -> language
                "m3u8Url" -> ""
                else -> null
            }
            if (value != null) urlBuilder.addQueryParameter(key, value)
        }
        runCatching {
            activeHttpClient.newCall(Request.Builder().url(urlBuilder.build()).get().build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException("房间保活失败：HTTP ${response.code} ${body.take(240)}")
                }
                val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
                    ?: throw IOException("房间保活响应格式错误：${body.take(240)}")
                val error = root["errorMessage"]?.toString()?.trim('"')
                if (!error.isNullOrBlank()) throw IOException("服务器拒绝房间保活：$error")
                val serverTimestamp = root["timestamp"]?.toString()?.toDoubleOrNull()
                if (serverTimestamp != null) {
                    updateServerClock(serverTimestamp)
                } else {
                    android.util.Log.w("VideoTogether", "host_room_keepalive_response_missing_timestamp")
                }
                android.util.Log.i(
                    "VideoTogether",
                    "host_room_keepalive_ok http=${response.code} client_time=${data["lastUpdateClientTime"]} server_time=$serverTimestamp",
                )
            }
        }.onFailure {
            android.util.Log.w("VideoTogether", "host_room_keepalive_failed", it)
            _events.tryEmit(VideoTogetherEvent.Failure(it.message ?: "房间保活请求失败"))
        }
    }

    private fun connectSocket() {
        if (socket != null || closedByUser) return
        val wsUrl = serverBaseUrl.toHttpUrl().newBuilder()
            .scheme(if (serverBaseUrl.startsWith("https://")) "https" else "http")
            .addPathSegments("ws")
            .addQueryParameter("language", language)
            .build()
        _connection.value = VideoTogetherConnection.CONNECTING
        val request = Request.Builder().url(wsUrl).build()
        socket = activeHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                socket = webSocket
                reconnectJob?.cancel()
                reconnectJob = null
                reconnectAttempt = 0
                _connection.value = VideoTogetherConnection.CONNECTED
                _events.tryEmit(VideoTogetherEvent.Connected)

                // Restore the previous role automatically after every successful reconnect.
                val roomName = activeRoomName ?: return
                val password = activePassword ?: return
                if (hostMode) {
                    lastHostStateData?.let { send("/room/update", it) }
                } else {
                    send("/room/join", buildJsonObject {
                        put("name", roomName)
                        put("password", password)
                    })
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (socket === webSocket) socket = null
                if (!closedByUser) {
                    _connection.value = VideoTogetherConnection.DISCONNECTED
                    _events.tryEmit(VideoTogetherEvent.Failure(t.message ?: "一起看连接失败"))
                    scheduleReconnect()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (socket === webSocket) socket = null
                if (!closedByUser) {
                    _connection.value = VideoTogetherConnection.DISCONNECTED
                    _events.tryEmit(VideoTogetherEvent.Failure("一起看连接已断开"))
                    scheduleReconnect()
                }
            }
        })
    }

    /** Retry the same room and role with capped exponential backoff. */
    private fun scheduleReconnect() {
        if (closedByUser || activeRoomName.isNullOrBlank() || reconnectJob?.isActive == true) return
        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(6)
        val delayMs = (1_000L shl (reconnectAttempt - 1)).coerceAtMost(30_000L)
        reconnectJob = protocolScope.launch {
            delay(delayMs)
            if (!closedByUser && activeRoomName != null && socket == null) {
                connectSocket()
            }
        }
    }

    private fun send(method: String, data: JsonObject) {
        val message = buildJsonObject {
            put("method", method)
            put("data", data)
        }
        val sent = socket?.send(message.toString()) ?: false
        if (!sent) _events.tryEmit(VideoTogetherEvent.Failure("一起看连接尚未就绪"))
    }

    private fun handleMessage(raw: String) {
        // The official server may coalesce multiple JSON messages into one text frame,
        // separated by newline characters.
        raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach(::handleSingleMessage)
    }

    private fun handleSingleMessage(raw: String) {
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return
        val method = root["method"]?.toString()?.trim('"') ?: return
        val error = root["errorMessage"]?.toString()?.trim('"')
        if (!error.isNullOrBlank()) {
            _events.tryEmit(VideoTogetherEvent.Failure(error))
            return
        }
        val data = root["data"] as? JsonObject ?: return
        when (method) {
            "/room/join", "/room/update", "/room/update_member" -> {
                val room = runCatching {
                    json.decodeFromString<VideoTogetherRoom>(data.toString())
                }.getOrNull() ?: return
                updateServerClock(room.timestamp)
                _events.tryEmit(VideoTogetherEvent.RoomUpdated(method, room))
            }
            "m3u8_req" -> {
                val playlistUrl = data["m3u8Url"]?.toString()?.trim('"').orEmpty()
                if (playlistUrl.isNotBlank()) {
                    val content = VideoTogetherHlsRegistry.content(playlistUrl).orEmpty()
                    send("m3u8_resp", buildJsonObject {
                        put("m3u8Url", playlistUrl)
                        put("content", content)
                    })
                }
            }
            "url_req" -> {
                val playlistUrl = data["m3u8Url"]?.toString()?.trim('"').orEmpty()
                val index = data["idx"]?.toString()?.toIntOrNull()
                val origin = data["origin"]?.toString()?.trim('"').orEmpty()
                if (playlistUrl.isNotBlank() && index != null && origin.isNotBlank()) {
                    protocolScope.launch {
                        val mediaUrl = VideoTogetherHlsRegistry.mediaUrl(playlistUrl, index)
                        val resolved = mediaUrl?.let(::resolveFinalMediaUrl)
                        if (!resolved.isNullOrBlank()) {
                            send("url_resp", buildJsonObject {
                                put("origin", origin)
                                put("real", resolved)
                            })
                        }
                    }
                }
            }
            "replay_timestamp" -> _events.tryEmit(VideoTogetherEvent.TimestampReply(data.toString()))
            else -> _events.tryEmit(VideoTogetherEvent.OtherMessage(method))
        }
    }

    /**
     * Mirrors the official extension's Fetch(url).url behavior: follow redirects and return
     * the final URL, then close the response without reading or relaying segment bytes.
     */
    private fun resolveFinalMediaUrl(url: String): String? = runCatching {
        val scheme = url.substringBefore(':', "").lowercase()
        if (scheme != "http" && scheme != "https") return@runCatching null
        val request = Request.Builder().url(url).get().build()
        redirectResolutionClient.newCall(request).execute().use { response ->
            response.request.url.toString()
        }
    }.getOrNull()


    /**
     * Emergency compatibility fallback for the legacy Android 7 certificate store.
     * Used only after strict TLS validation throws SSLHandshakeException, and only by
     * this client for the configured VideoTogether server. Hostname verification remains
     * enabled by OkHttp's default hostname verifier.
     */
    private fun buildEndpointFallbackClient(): OkHttpClient {
        val trustAllChain = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        }
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<TrustManager>(trustAllChain), SecureRandom())
        return strictHttpClient.newBuilder()
            .sslSocketFactory(sslContext.socketFactory, trustAllChain)
            // Intentionally do not override hostnameVerifier: host-name checks stay active.
            .build()
    }

    private fun updateServerClock(serverTimestamp: Double) {
        if (serverTimestamp > 0.0) {
            serverTimeOffsetSeconds = serverTimestamp - System.currentTimeMillis() / 1000.0
            android.util.Log.i(
                "VideoTogether",
                "server_clock_synced offset_seconds=${"%.3f".format(java.util.Locale.US, serverTimeOffsetSeconds)}",
            )
        }
    }

    private fun nowSeconds(): Double =
        System.currentTimeMillis() / 1000.0 + serverTimeOffsetSeconds

    companion object {
        const val DEFAULT_SERVER_BASE_URL = "https://vt.panghair.com:5000"
    }
}

enum class VideoTogetherConnection {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
}

sealed interface VideoTogetherEvent {
    data object Connected : VideoTogetherEvent
    data class RoomUpdated(val method: String, val room: VideoTogetherRoom) : VideoTogetherEvent
    data class Failure(val message: String) : VideoTogetherEvent
    data class TimestampReply(val payload: String) : VideoTogetherEvent
    data class OtherMessage(val method: String) : VideoTogetherEvent
}

@Serializable
data class VideoTogetherRoom(
    val name: String = "",
    val lastUpdateClientTime: Double = 0.0,
    val lastUpdateServerTime: Double = 0.0,
    val playbackRate: Double = 1.0,
    val currentTime: Double = 0.0,
    val paused: Boolean = true,
    val url: String = "",
    val duration: Double = 0.0,
    @SerialName("public") val isPublic: Boolean = false,
    @SerialName("protected") val isProtected: Boolean = false,
    val videoTitle: String = "",
    val backgroundUrl: String = "",
    val m3u8Url: String = "",
    val uuid: String = "",
    val waitForLoadding: Boolean = false,
    val memberCount: Int = 0,
    val timestamp: Double = 0.0,
)
