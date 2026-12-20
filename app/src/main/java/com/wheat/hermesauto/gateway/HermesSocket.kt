package com.wheat.hermesauto.gateway

import com.wheat.hermesauto.hermes.HermesClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Hermes' answer to one submitted turn; [failed] is true when the turn errored. */
data class HermesReply(val text: String, val failed: Boolean)

/**
 * JSON-RPC `hermes-gateway-v1` WebSocket client for the gateway Webapp
 * (`/api/ws`, cookie-authenticated via the [HermesClient] OkHttp cookie store).
 *
 * Frame shapes follow NousResearch/hermes-agent `tui_gateway/contracts`:
 *  - client request: `{"jsonrpc":"2.0","id":..,"method":"prompt.submit","params":{session_id, profile, text}}`
 *  - event: `{"jsonrpc":"2.0","method":"event","params":{type, session_id?, payload}}`
 *    with `gateway.ready` first, `message.delta` chunks, and terminal `message.complete`.
 *
 * Callbacks fire on OkHttp threads; callers marshal to their own thread.
 */
class HermesSocket(
    private val hermes: HermesClient,
    private val reconnectFirstDelayMs: Long = 1_000,
    private val reconnectMaxDelayMs: Long = 30_000,
) {

    private val json = Json { ignoreUnknownKeys = true }

    private val ids = AtomicLong(0)

    private val lock = Any()

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var ready = false

    @Volatile
    private var closedByUser = false

    private var userOnReady: (() -> Unit)? = null

    private var userOnClosed: (() -> Unit)? = null

    private var reconnectAttempt = 0

    /** In-flight client requests by correlation id: (result, error). */
    private val pendingRpc = mutableMapOf<String, (JsonObject?, JsonObject?) -> Unit>()

    /** Session -> completion callback for the turn currently working. */
    private val working = mutableMapOf<String, (HermesReply) -> Unit>()

    /** Session -> streamed deltas, used when `message.complete` carries no text. */
    private val deltas = mutableMapOf<String, StringBuilder>()

    /** Sessions this connection has attached via `session.resume`/`session.create`. */
    private val attachedSessions = mutableSetOf<String>()

    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "hermes-socket-reconnect").apply { isDaemon = true }
        }

    /** Opens the gateway WebSocket; [onReady] fires when `gateway.ready` arrives. */
    fun connect(onReady: () -> Unit = {}, onClosed: () -> Unit = {}) {
        synchronized(lock) {
            userOnReady = onReady
            userOnClosed = onClosed
            closedByUser = false
        }
        openSocket()
    }

    val isConnected: Boolean get() = ready

    /**
     * Submits one user turn to [sessionId]. Attaches the connection to the
     * session first (`session.resume` — the canonical authority refuses
     * prompt.submit without it); the resume happens once per session per
     * connection. [onWorking] fires when the gateway accepts the turn;
     * [onComplete] fires with the final reply when `message.complete` for
     * the session arrives, or with a failure when the gateway rejects it.
     */
    fun submit(
        sessionId: String,
        text: String,
        onWorking: () -> Unit = {},
        onComplete: (HermesReply) -> Unit,
    ) {
        val id = "r${ids.incrementAndGet()}"
        val frame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "prompt.submit")
            put(
                "params",
                buildJsonObject {
                    put("session_id", sessionId)
                    put("profile", hermes.config.profileName)
                    put("text", text)
                },
            )
        }

        // One working turn per session: a second submit fails fast instead of
        // silently dropping one of the two answers.
        val alreadyWorking = synchronized(lock) {
            if (working.containsKey(sessionId)) {
                true
            } else {
                working[sessionId] = onComplete
                deltas.remove(sessionId)
                false
            }
        }
        if (alreadyWorking) {
            onComplete(
                HermesReply("Hermes is still answering — try again in a moment.", failed = true),
            )
            return
        }

        val ws = socket
        if (ws == null || closedByUser) {
            settleWorking(sessionId, HermesReply("Not connected to the Hermes gateway.", failed = true))
            return
        }

        synchronized(lock) {
            pendingRpc[id] = { result, error ->
                if (error != null) {
                    settleWorking(
                        sessionId,
                        HermesReply(
                            error.stringOf("message") ?: "Hermes refused the turn.",
                            failed = true,
                        ),
                    )
                } else {
                    // streaming / queued / steered / redirected: the turn is accepted.
                    onWorking()
                }
                result // (result unused; kept for clarity of the callback shape)
            }
        }

        val attached = synchronized(lock) { attachedSessions.contains(sessionId) }
        if (attached) {
            sendSubmitFrame(ws, id, frame)
            return
        }

        // Attach first: session.resume must precede prompt.submit on this
        // connection or the authority refuses the turn ("resume required").
        val resumeId = "r${ids.incrementAndGet()}"
        synchronized(lock) {
            pendingRpc[resumeId] = { _, error ->
                if (error != null) {
                    synchronized(lock) { pendingRpc.remove(id) }
                    settleWorking(
                        sessionId,
                        HermesReply(
                            "The gateway refused the session: ${error.stringOf("message") ?: "resume failed"}",
                            failed = true,
                        ),
                    )
                } else {
                    synchronized(lock) { attachedSessions.add(sessionId) }
                    sendSubmitFrame(ws, id, frame)
                }
            }
        }
        val resumeFrame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", resumeId)
            put("method", "session.resume")
            put(
                "params",
                buildJsonObject {
                    put("session_id", sessionId)
                    put("profile", hermes.config.profileName)
                    put("omit_messages", true)
                },
            )
        }
        if (!ws.send(resumeFrame.toString())) {
            synchronized(lock) {
                pendingRpc.remove(resumeId)
                pendingRpc.remove(id)
            }
            settleWorking(sessionId, HermesReply("The gateway connection is closed.", failed = true))
        }
    }

    /**
     * Creates a new conversation on the gateway (`session.create`) and hands
     * its session id back; the new session is already attached to this
     * connection.
     */
    fun createSession(
        onCreated: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        val ws = socket
        if (ws == null || closedByUser) {
            onError("Not connected to the Hermes gateway.")
            return
        }

        val id = "r${ids.incrementAndGet()}"
        synchronized(lock) {
            pendingRpc[id] = { result, error ->
                val sessionId = if (error == null) result?.stringOf("session_id") else null
                if (sessionId == null) {
                    val message = when {
                        error != null -> error.stringOf("message") ?: "Hermes refused the new session."
                        else -> "The gateway did not name the new session."
                    }
                    onError(message)
                } else {
                    synchronized(lock) { attachedSessions.add(sessionId) }
                    onCreated(sessionId)
                }
            }
        }

        val frame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "session.create")
            put(
                "params",
                buildJsonObject {
                    put("profile", hermes.config.profileName)
                    put("source", "gui")
                    put("title", "New conversation")
                },
            )
        }
        if (!ws.send(frame.toString())) {
            synchronized(lock) { pendingRpc.remove(id) }
            onError("The gateway connection is closed.")
        }
    }

    private fun sendSubmitFrame(ws: WebSocket, id: String, frame: JsonObject) {
        if (!ws.send(frame.toString())) {
            synchronized(lock) { pendingRpc.remove(id) }
            // The registered working callback's session id is unknown here, so
            // settle through the frame's own params.
            val sessionId = frame["params"]?.jsonObject?.stringOf("session_id") ?: return
            settleWorking(sessionId, HermesReply("The gateway connection is closed.", failed = true))
        }
    }

    /** Stops the socket and cancels reconnection attempts. */
    fun close() {
        synchronized(lock) {
            closedByUser = true
            ready = false
            socket?.close(1000, "client closed")
            socket = null
        }
    }

    // ── transport ──────────────────────────────────────────────────────────────────────────────

    private fun openSocket() {
        // A reconnect scheduled before close() must never dial.
        if (synchronized(lock) { closedByUser }) return

        val base = hermes.config.baseUrl.trimEnd('/')

        // Gated mode: every dial needs a fresh single-use ticket.
        val ticket = try {
            hermes.wsTicket()
        } catch (_: Exception) {
            null
        }
        if (ticket == null) {
            scheduleReconnect()
            return
        }
        // The ticket mint can outlast a close(): re-check before dialing.
        if (synchronized(lock) { closedByUser }) return

        val request = Request.Builder().url("$base/api/ws?ticket=$ticket").build()
        hermes.okHttp.newWebSocket(request, GatewayListener())
    }

    private inner class GatewayListener : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleFrame(text)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            handleDisconnect()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            handleDisconnect()
            userOnClosed?.invoke()
        }
    }

    private fun handleDisconnect() {
        socket = null
        ready = false

        // Any turn in flight died with the connection: settle it now instead
        // of leaving the UI stuck on "working" forever. Attachments died with
        // the socket too — the next connection must resume again.
        val lost = synchronized(lock) {
            val entries = working.toMap()
            working.clear()
            deltas.clear()
            pendingRpc.clear()
            attachedSessions.clear()
            entries
        }
        lost.forEach { (_, callback) ->
            callback(HermesReply("Connection to Hermes was lost.", failed = true))
        }

        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        val reconnect = synchronized(lock) {
            if (closedByUser) {
                false
            } else {
                reconnectAttempt += 1
                true
            }
        }
        if (!reconnect) return

        val growth = (reconnectAttempt - 1).coerceAtMost(5)
        val delay = minOf(reconnectFirstDelayMs shl growth, reconnectMaxDelayMs)
        scheduler.schedule({ openSocket() }, delay, TimeUnit.MILLISECONDS)
    }

    // ── frames ────────────────────────────────────────────────────────────────────────────────

    private fun handleFrame(raw: String) {
        val frame = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return

        val method = frame.stringOf("method")
        when {
            method == "event" -> frame["params"]?.jsonObject?.let(::handleEvent)
            frame.containsKey("id") -> handleResponse(frame)
        }
    }

    private fun handleEvent(params: JsonObject) {
        when (params.stringOf("type")) {
            "gateway.ready" -> {
                synchronized(lock) {
                    ready = true
                    reconnectAttempt = 0
                }
                userOnReady?.invoke()
            }

            "message.delta" -> {
                val sessionId = params.stringOf("session_id") ?: return
                val chunk = params["payload"]?.jsonObject?.stringOf("text") ?: return
                synchronized(lock) {
                    deltas.getOrPut(sessionId) { StringBuilder() }.append(chunk)
                }
            }

            "message.complete" -> {
                val sessionId = params.stringOf("session_id") ?: return
                val payload = params["payload"]?.jsonObject
                val error = payload?.stringOf("error") ?: payload?.stringOf("failure_reason")
                val failed = error != null

                val body = if (failed) {
                    error ?: "Hermes turn failed."
                } else {
                    payload?.stringOf("text")?.takeIf { it.isNotEmpty() }
                        ?: synchronized(lock) { deltas.remove(sessionId)?.toString() }
                        ?: ""
                }
                settleWorking(sessionId, HermesReply(body, failed))
            }
        }
    }

    private fun handleResponse(frame: JsonObject) {
        val id = frame.stringOf("id") ?: return
        val handler = synchronized(lock) { pendingRpc.remove(id) } ?: return

        val result = frame["result"] as? JsonObject
        val error = frame["error"] as? JsonObject
        handler(result, error)
    }

    private fun settleWorking(sessionId: String, reply: HermesReply) {
        val callback = synchronized(lock) { working.remove(sessionId) } ?: return
        synchronized(lock) { deltas.remove(sessionId) }
        callback(reply)
    }

    private fun JsonObject.stringOf(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
}
