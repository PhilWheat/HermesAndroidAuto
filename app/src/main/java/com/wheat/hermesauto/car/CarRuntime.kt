package com.wheat.hermesauto.car

import android.content.Context
import android.util.Log
import com.wheat.hermesauto.gateway.HermesSocket
import com.wheat.hermesauto.hermes.HermesClient
import com.wheat.hermesauto.hermes.SessionFilter
import com.wheat.hermesauto.hermes.SessionMessages
import com.wheat.hermesauto.notifications.NotificationCenter
import com.wheat.hermesauto.settings.SettingsRepository
import com.wheat.hermesauto.settings.SettingsStoreFactory
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Process-wide glue between the Hermes gateway and the head-unit screens:
 * loads settings, fetches the last five interactive sessions with their
 * recent transcripts, keeps the gateway WebSocket warm, and folds submit /
 * completion events into [CarUiState] via [CarStateReducer].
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

    /** True after stop(): late socket events must not touch screens or post notifications. */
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

    private val notifications by lazy { NotificationCenter(appContext) }

    // Constructed eagerly so the platform TTS engine is warm long before the
    // first reply arrives (init is asynchronous). The spoken voice comes from
    // settings; null means the system default.
    private val speaker = CarSpeaker(appContext) { settings.loadTtsVoice() }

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
                maybePin(rows)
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

    /** Re-fetches sessions on screen resume; keeps the current state on failure. */
    fun refresh() {
        val config = settings.load() ?: return
        executor.execute {
            val hermes = clientFor(config)
            // clientFor may have closed the socket (config changed): redial.
            if (socket == null) {
                socket = HermesSocket(hermes).also { it.connect() }
            }
            try {
                val rows = fetchRows(hermes, config)
                Log.i(TAG, "refresh: fetched ${rows.size} rows")
                maybePin(rows)
                setState(CarStateReducer.onSessionsLoaded(rows))
            } catch (e: Exception) {
                Log.i(TAG, "refresh: failed (keeping current state): ${e.javaClass.simpleName}")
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

    /** Pins the newest conversation so older cars' Messages hub has an entry. */
    private fun maybePin(rows: List<SessionRow>) {
        if (!settings.loadCarNotification()) return
        val pin = com.wheat.hermesauto.notifications.PinSelection.from(rows) ?: return
        Log.i(TAG, "pinning newest conversation ${pin.row.summary.id.take(20)}")
        runCatching { notifications.pinConversation(pin.row, pin.latestText) }
    }

    /** Submits the user's spoken reply; [onSubmitted] fires once accepted for a toast. */
    fun submit(sessionId: String, text: String, onSubmitted: () -> Unit = {}) {
        onSubmitted()
        executor.execute {
            setState(CarStateReducer.onSubmit(currentState(), sessionId, text))
            socket?.submit(
                sessionId,
                text,
                onComplete = { reply ->
                    executor.execute {
                        val newState = CarStateReducer.onComplete(
                            currentState(),
                            sessionId,
                            reply.text,
                            reply.failed,
                        )
                        setState(newState)
                        maybeNotify(newState, sessionId, reply.text)
                    }
                },
            )
        }
    }

    fun markRead(sessionId: String) {
        executor.execute {
            setState(CarStateReducer.onMarkRead(currentState(), sessionId))
            notifications.cancel(sessionId)
        }
    }

    /** Creates a new conversation; it appears on top, the oldest row rolls off. */
    fun createSession(onCreated: () -> Unit = {}, onFailed: () -> Unit = {}) {
        executor.execute {
            socket?.createSession(
                onCreated = { sessionId ->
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
                    onCreated()
                },
                onError = { onFailed() },
            ) ?: onFailed()
        }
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

    private fun maybeNotify(state: CarUiState, sessionId: String, replyText: String) {
        if (stopped) return
        val row = (state as? CarUiState.Ready)?.rows?.firstOrNull { it.summary.id == sessionId }
            ?: return
        // The driver asked a question out loud — always read the answer back.
        // (AA's own notification readout proved unreliable; this is ours.)
        runCatching { speaker.speak(replyText) }
        // The notification companion carries the reply to every other surface.
        runCatching { notifications.postReply(row, replyText) }
    }
}

/** Holds the one [CarRuntime] instance across car sessions and notifications. */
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
