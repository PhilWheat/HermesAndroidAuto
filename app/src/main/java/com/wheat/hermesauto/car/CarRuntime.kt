package com.wheat.hermesauto.car

import android.content.Context
import android.util.Log
import com.wheat.hermesauto.gateway.HermesSocket
import com.wheat.hermesauto.hermes.HermesClient
import com.wheat.hermesauto.hermes.SessionFilter
import com.wheat.hermesauto.hermes.SessionMessages
import com.wheat.hermesauto.settings.SettingsRepository
import com.wheat.hermesauto.settings.SettingsStoreFactory
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Process-wide glue between the Hermes gateway and the car media surface:
 * loads settings, fetches the last five interactive sessions with their
 * recent transcripts, keeps the gateway WebSocket warm, and folds submit /
 * completion events into [CarUiState] via [CarStateReducer]. [HermesMediaService]
 * mirrors this state onto Android Auto's player card and browse tree.
 *
 * All transitions run on [executor] or OkHttp threads; [onStateChange] is
 * invoked from those threads and must be marshaled by the caller.
 */
class CarRuntime(context: Context) {

    private companion object {
        const val TAG = "HermesAuto"
    }

    private val appContext: Context = context.applicationContext

    @Volatile
    private var state: CarUiState = CarUiState.Loading

    @Volatile
    private var onStateChange: (() -> Unit)? = null

    /** True after stop(): late socket events must not touch the car surface. */
    @Volatile
    private var stopped = false

    // Every state transition runs on this single thread, so read-transform-write
    // of `state` is atomic across the main thread, the WS reader, and fetches.
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hermes-car-runtime").apply { isDaemon = true }
    }

    private val settings: SettingsRepository = SettingsRepository(
        SettingsStoreFactory.create(context),
    )

    // Constructed eagerly so the platform TTS engine is warm long before the
    // first reply arrives (init is asynchronous). The spoken voice comes from
    // settings; null means the system default.
    private val speaker = CarSpeaker(appContext) { settings.loadTtsVoice() }

    /** The session dictation and search target; set when a session is opened or created. */
    @Volatile
    private var focusedSessionId: String? = null

    @Volatile
    private var socket: HermesSocket? = null

    @Volatile
    private var client: HermesClient? = null

    @Volatile
    private var clientConfig: com.wheat.hermesauto.hermes.HermesConfig? = null

    fun currentState(): CarUiState = state

    /** Loads config, sessions and transcripts, then keeps the socket connected. */
    fun start(onStateChange: () -> Unit) {
        this.onStateChange = onStateChange
        stopped = false

        val config = settings.load()
        if (config == null) {
            Log.i(TAG, "start: no config saved yet")
            setState(
                CarStateReducer.onLoadFailed(
                    "Open Hermes Auto on your phone to set the gateway address and sign in.",
                ),
            )
            return
        }

        executor.execute {
            try {
                Log.i(TAG, "start: fetching sessions")
                val hermes = clientFor(config)
                val rows = fetchRows(hermes, config)
                Log.i(TAG, "start: fetched ${rows.size} rows")
                setState(CarStateReducer.onSessionsLoaded(rows))

                // Each car connection owns one socket; drop any survivor.
                socket?.close()
                val ws = HermesSocket(hermes)
                socket = ws
                ws.connect()
                Log.i(TAG, "start: websocket connecting")
            } catch (e: Exception) {
                Log.i(TAG, "start: fetch failed: ${e.javaClass.simpleName}: ${e.message}")
                setState(CarStateReducer.onLoadFailed(e.message ?: "Gateway unreachable."))
            }
        }
    }

    /**
     * The client for [config]: rebuilt when the user changed the gateway
     * address, credentials, or profile on the phone (the old client — and
     * the socket speaking through it — pointed at the old gateway).
     */
    private fun clientFor(config: com.wheat.hermesauto.hermes.HermesConfig): HermesClient {
        val existing = client
        if (existing != null && clientConfig == config) return existing
        socket?.close()
        socket = null
        return HermesClient(config).also {
            client = it
            clientConfig = config
        }
    }

    private fun fetchRows(hermes: HermesClient, config: com.wheat.hermesauto.hermes.HermesConfig): List<SessionRow> {
        val summaries = SessionFilter.selectInteractive(
            hermes.sessions(limit = 20),
            count = 5,
            profile = config.profileName,
        )
        return summaries.map { summary ->
            val transcript = runCatching { hermes.sessionMessages(summary.id, limit = 3) }
                .getOrDefault(SessionMessages(summary.id, emptyList()))
            SessionRow(summary, transcript.messages)
        }
    }

    /** The session dictation and search target (set when a session is opened or created). */
    fun focusSession(sessionId: String) {
        focusedSessionId = sessionId
    }

    /** The focused session row, or the newest one when nothing was opened. */
    fun focusedRow(): SessionRow? {
        val rows = (state as? CarUiState.Ready)?.rows ?: return null
        val focused = focusedSessionId
        if (focused != null) {
            rows.firstOrNull { it.summary.id == focused }?.let { return it }
        }
        return rows.firstOrNull()
    }

    /**
     * Submits one spoken or typed turn. Targets the focused session, else the
     * newest; with no sessions at all, creates one first so the very first
     * drive needs no setup. The reply is always spoken back by [CarSpeaker].
     */
    fun submit(text: String) {
        val target = focusedRow()?.summary?.id
        if (target != null) {
            submitTo(target, text)
            return
        }
        executor.execute {
            socket?.createSession(
                onCreated = { sessionId ->
                    focusedSessionId = sessionId
                    addCreatedRow(sessionId)
                    submitTo(sessionId, text)
                },
                onError = { message ->
                    setState(CarStateReducer.onLoadFailed(message))
                },
            ) ?: setState(CarStateReducer.onLoadFailed("Not connected to the Hermes gateway."))
        }
    }

    private fun submitTo(sessionId: String, text: String) {
        executor.execute {
            setState(CarStateReducer.onSubmit(currentState(), sessionId, text))
            socket?.submit(
                sessionId,
                text,
                onComplete = { reply ->
                    executor.execute {
                        setState(
                            CarStateReducer.onComplete(
                                currentState(),
                                sessionId,
                                reply.text,
                                reply.failed,
                            ),
                        )
                        maybeSpeak(reply.text)
                    }
                },
            )
        }
    }

    /** Creates a new conversation; it appears on top, the oldest row rolls off, and it becomes the focus. */
    fun createSession(onCreated: () -> Unit = {}, onFailed: () -> Unit = {}) {
        executor.execute {
            socket?.createSession(
                onCreated = { sessionId ->
                    focusedSessionId = sessionId
                    addCreatedRow(sessionId)
                    onCreated()
                },
                onError = { onFailed() },
            ) ?: onFailed()
        }
    }

    private fun addCreatedRow(sessionId: String) {
        val now = System.currentTimeMillis()
        val row = SessionRow(
            summary = com.wheat.hermesauto.hermes.SessionSummary(
                id = sessionId,
                title = "New conversation",
                preview = null,
                lastActiveMs = now,
                unread = true,
                pinned = false,
                model = null,
                source = "local",
                archived = false,
                hidden = false,
                profile = settings.load()?.profileName ?: "default",
            ),
            messages = emptyList(),
        )
        setState(CarStateReducer.onSessionCreated(currentState(), row))
    }

    fun stop() {
        stopped = true
        socket?.close()
        socket = null
        speaker.stop()
        // A destroyed session's screen must not receive late completions.
        onStateChange = null
    }

    private fun setState(newState: CarUiState) {
        state = newState
        onStateChange?.invoke()
    }

    private fun maybeSpeak(replyText: String) {
        if (stopped) return
        // The driver asked a question out loud — always read the answer back.
        // (AA's own notification readout proved unreliable; this is ours.)
        runCatching { speaker.speak(replyText) }
    }
}

/** Holds the one [CarRuntime] instance across car connections. */
object CarRuntimeHolder {

    private const val TAG = "HermesAuto"

    @Volatile
    var runtime: CarRuntime? = null
        private set

    fun ensure(context: Context): CarRuntime =
        runtime ?: synchronized(this) {
            runtime ?: CarRuntime(context.applicationContext).also {
                Log.i(TAG, "runtime created")
                runtime = it
            }
        }
}
