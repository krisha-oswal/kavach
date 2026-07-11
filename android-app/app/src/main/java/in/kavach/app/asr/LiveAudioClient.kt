package `in`.kavach.app.asr

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Resilient WebSocket transport for raw phone-microphone PCM and live guardian events.
 *
 * Audio frames are never retained by this client. If the socket cannot keep up, it is
 * deliberately recycled so the service can switch to bounded utterance HTTP fallback
 * instead of accumulating stale call audio in memory.
 */
class LiveAudioClient(
    baseUrl: String,
    private val listener: Listener,
) : Closeable {
    enum class ConnectionState {
        IDLE,
        CONNECTING,
        STREAMING,
        UNAVAILABLE,
        CLOSED,
    }

    interface Listener {
        fun onConnectionChanged(state: ConnectionState, detail: String? = null) = Unit
        fun onMessage(message: LiveServerMessage) = Unit
        fun onAudio(pcm16Mono24Khz: ByteArray) = Unit
    }

    private val endpoint = LiveProtocol.webSocketUrl(baseUrl)
    private val client = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val reconnectExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "kavach-live-reconnect").apply { isDaemon = true }
    }
    private val lock = Any()

    @Volatile
    private var connectionState = ConnectionState.IDLE
    private var socket: WebSocket? = null
    private var reconnectTask: ScheduledFuture<*>? = null
    private var reconnectAttempt = 0
    private var closed = false

    val isStreaming: Boolean
        get() = connectionState == ConnectionState.STREAMING

    fun connect() {
        val shouldConnect = synchronized(lock) {
            if (closed || connectionState == ConnectionState.CONNECTING ||
                connectionState == ConnectionState.STREAMING
            ) {
                false
            } else {
                reconnectTask?.cancel(false)
                reconnectTask = null
                connectionState = ConnectionState.CONNECTING
                true
            }
        }
        if (!shouldConnect) return

        notifyConnection(ConnectionState.CONNECTING, "Connecting to $endpoint")
        val request = Request.Builder().url(endpoint).build()
        val newSocket = client.newWebSocket(request, SocketListener())
        synchronized(lock) {
            if (closed) {
                newSocket.cancel()
            } else {
                socket = newSocket
            }
        }
    }

    /** Returns false whenever the service should use its utterance fallback path. */
    fun sendPcm(samples: ShortArray): Boolean {
        val activeSocket = synchronized(lock) {
            socket?.takeIf { connectionState == ConnectionState.STREAMING && !closed }
        } ?: return false

        if (activeSocket.queueSize() >= MAX_QUEUED_AUDIO_BYTES) {
            makeUnavailable(activeSocket, "Live audio queue is congested; reconnecting.")
            activeSocket.cancel()
            return false
        }

        val accepted = activeSocket.send(LiveProtocol.pcm16LittleEndian(samples).toByteString())
        if (!accepted) {
            makeUnavailable(activeSocket, "Live audio socket stopped accepting frames.")
            activeSocket.cancel()
        }
        return accepted
    }

    override fun close() {
        val activeSocket: WebSocket?
        synchronized(lock) {
            if (closed) return
            closed = true
            reconnectTask?.cancel(false)
            reconnectTask = null
            activeSocket = socket
            socket = null
            connectionState = ConnectionState.CLOSED
        }
        activeSocket?.close(NORMAL_CLOSE_CODE, "Guardian stopped")
        reconnectExecutor.shutdownNow()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        notifyConnection(ConnectionState.CLOSED, null)
    }

    private inner class SocketListener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val current = synchronized(lock) { !closed && socket === webSocket }
            if (!current) {
                webSocket.close(NORMAL_CLOSE_CODE, "Superseded connection")
                return
            }
            if (!webSocket.send(LiveProtocol.START_MESSAGE)) {
                makeUnavailable(webSocket, "Could not start the live audio session.")
                webSocket.cancel()
                return
            }

            val becameStreaming = synchronized(lock) {
                if (closed || socket !== webSocket) {
                    false
                } else {
                    reconnectAttempt = 0
                    connectionState = ConnectionState.STREAMING
                    true
                }
            }
            if (becameStreaming) notifyConnection(ConnectionState.STREAMING, null)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrent(webSocket)) return
            val event = runCatching { LiveProtocol.parse(text) }.getOrElse { error ->
                LiveServerMessage.Error(
                    message = "Invalid live companion message: ${error.message ?: "unknown format"}",
                    recoverable = true,
                    code = "protocol_error",
                )
            }
            runCatching { listener.onMessage(event) }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!isCurrent(webSocket) || bytes.size == 0) return
            runCatching { listener.onAudio(bytes.toByteArray()) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (isCurrent(webSocket)) webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            makeUnavailable(
                webSocket,
                "Live companion closed the connection ($code${reason.takeIf(String::isNotBlank)?.let { ": $it" }.orEmpty()}).",
            )
        }

        override fun onFailure(webSocket: WebSocket, throwable: Throwable, response: Response?) {
            makeUnavailable(
                webSocket,
                throwable.message?.let { "Live companion unavailable: $it" }
                    ?: "Live companion unavailable.",
            )
        }
    }

    private fun isCurrent(candidate: WebSocket): Boolean = synchronized(lock) {
        !closed && socket === candidate
    }

    private fun makeUnavailable(failedSocket: WebSocket, detail: String) {
        val retryDelaySeconds: Long
        synchronized(lock) {
            if (closed || socket !== failedSocket) return
            socket = null
            connectionState = ConnectionState.UNAVAILABLE
            val exponent = reconnectAttempt.coerceAtMost(MAX_RECONNECT_EXPONENT)
            retryDelaySeconds = 1L shl exponent
            reconnectAttempt += 1
            reconnectTask?.cancel(false)
            reconnectTask = reconnectExecutor.schedule(
                { connect() },
                retryDelaySeconds,
                TimeUnit.SECONDS,
            )
        }
        notifyConnection(
            ConnectionState.UNAVAILABLE,
            "$detail Retrying in ${retryDelaySeconds}s.",
        )
    }

    private fun notifyConnection(state: ConnectionState, detail: String?) {
        runCatching { listener.onConnectionChanged(state, detail) }
    }

    private companion object {
        const val CONNECT_TIMEOUT_SECONDS = 6L
        const val PING_INTERVAL_SECONDS = 15L
        const val MAX_QUEUED_AUDIO_BYTES = 256L * 1024L
        const val MAX_RECONNECT_EXPONENT = 4
        const val NORMAL_CLOSE_CODE = 1000
    }
}
