package com.wheat.hermesauto.car

import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.browse.MediaBrowser.MediaItem
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.media.MediaBrowserService
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.graphics.drawable.toBitmap
import com.wheat.hermesauto.R
import com.wheat.hermesauto.hermes.MessageRole

/**
 * "Hermes Auto" in Android Auto's media section — the Snipd mechanism: a
 * media browser service plus a media session, because Android Auto accepts
 * sideloaded media apps with its "Unknown sources" developer setting
 * (Car App Library templates require Google Play, which a personal app
 * never uses).
 *
 * The browse tree carries the session list and transcripts; the player card
 * carries the listening/working state; "Talk to Hermes" (a list item, the
 * play button, or the steering-wheel play/pause) dictates through the
 * phone's microphone. Patterned on Claude Voice's ClaudeMediaService,
 * including its guard against Android Auto's automatic drive-start play.
 */
class HermesMediaService : MediaBrowserService() {

    private lateinit var session: MediaSession

    private val runtime by lazy { CarRuntimeHolder.ensure(this) }

    private val main = Handler(Looper.getMainLooper())

    /** When this service started; a play right after it may be Android Auto's automatic play. */
    private val createdAt = SystemClock.elapsedRealtime()

    private lateinit var dictation: DictationController

    /** Live partial dictation text, shown on the card while listening. */
    @Volatile
    private var partial = ""

    /** A one-shot message (autoplay set-aside, dictation failure) shown on the idle card. */
    @Volatile
    private var notice: String? = null

    /** The drive-start play was set aside once; the next press always talks. */
    private var autoplaySetAside = false

    /** Steering-wheel presses closer together than this (a double press) count as one. */
    private var lastKeyAt = 0L

    private val art: Bitmap by lazy {
        ContextCompat.getDrawable(this, R.drawable.ic_launcher_foreground)!!
            .toBitmap(ART_SIZE, ART_SIZE)
    }

    override fun onCreate() {
        super.onCreate()
        session = MediaSession(this, "HermesAuto").apply {
            setCallback(callback)
            isActive = true
        }
        sessionToken = session.sessionToken

        dictation = DictationController(
            this,
            onPartial = { text -> main.post { partial = text; refreshSurface() } },
            onFinal = { text ->
                main.post {
                    partial = ""
                    notice = null
                    refreshSurface()
                    runtime.submit(text)
                }
            },
            onError = { message ->
                main.post {
                    partial = ""
                    notice = message
                    refreshSurface()
                }
            },
        )

        runtime.start(onStateChange = { main.post { refreshSurface() } })
        refreshSurface()
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot? {
        // Only the Android Auto host (real car or Desktop Head Unit) may browse.
        if (clientPackageName != AA_PACKAGE) {
            Log.i(TAG, "Refusing media browser connection from $clientPackageName")
            return null
        }
        // System media resumption connects with EXTRA_RECENT and then presses play,
        // which must not start dictation by itself. There is nothing to resume.
        if (rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) == true) return null

        // Follow the host's root hints: playable items at the top level when it
        // allows them (one tap to talk), otherwise one folder holding them.
        val rootFlags = rootHints?.getInt(KEY_ROOT_CHILDREN_SUPPORTED_FLAGS, 0) ?: 0
        val playableAtRoot = (rootFlags and MediaItem.FLAG_PLAYABLE) != 0
        return BrowserRoot(if (playableAtRoot) ROOT_FLAT_ID else ROOT_ID, null)
    }

    override fun onLoadChildren(parentId: String, result: Result<List<MediaItem>>) {
        val items: List<MediaItem> = when {
            parentId == ROOT_ID -> listOf(folderItem())
            parentId == ROOT_FLAT_ID || parentId == FOLDER_ID ->
                listOf(talkItem(), newItem()) + sessionItems()
            parentId.startsWith(SESSION_PREFIX) -> {
                val sessionId = parentId.removePrefix(SESSION_PREFIX)
                // Opening a session makes it the dictation target.
                runtime.focusSession(sessionId)
                transcriptItems(sessionId)
            }
            else -> emptyList()
        }
        result.sendResult(items)
    }

    // ── browse items ────────────────────────────────────────────────────────────────────────────

    private fun folderItem() = MediaItem(
        MediaDescription.Builder()
            .setMediaId(FOLDER_ID)
            .setTitle(getString(R.string.app_name))
            .setIconBitmap(art)
            .build(),
        MediaItem.FLAG_BROWSABLE,
    )

    private fun talkItem() = MediaItem(
        MediaDescription.Builder()
            .setMediaId(TALK_ID)
            .setTitle(getString(R.string.talk_title))
            .setSubtitle(getString(R.string.talk_subtitle))
            .setIconBitmap(art)
            .build(),
        MediaItem.FLAG_PLAYABLE,
    )

    private fun newItem() = MediaItem(
        MediaDescription.Builder()
            .setMediaId(NEW_ID)
            .setTitle(getString(R.string.new_title))
            .setSubtitle(getString(R.string.new_subtitle))
            .setIconBitmap(art)
            .build(),
        MediaItem.FLAG_PLAYABLE,
    )

    private fun sessionItems(): List<MediaItem> {
        val rows = (runtime.currentState() as? CarUiState.Ready)?.rows ?: return emptyList()
        return rows.map { row ->
            val subtitle = when {
                row.working -> getString(R.string.session_working)
                row.summary.preview != null -> row.summary.preview!!
                else -> getString(R.string.session_open)
            }
            MediaItem(
                MediaDescription.Builder()
                    .setMediaId(SESSION_PREFIX + row.summary.id)
                    .setTitle(row.summary.title)
                    .setSubtitle(subtitle)
                    .setIconBitmap(art)
                    .build(),
                MediaItem.FLAG_BROWSABLE,
            )
        }
    }

    /** Display-only transcript rows: text to read, not things to play. */
    private fun transcriptItems(sessionId: String): List<MediaItem> {
        val row = (runtime.currentState() as? CarUiState.Ready)?.rows
            ?.firstOrNull { it.summary.id == sessionId }
            ?: return emptyList()
        return row.messages.mapIndexed { index, message ->
            MediaItem(
                MediaDescription.Builder()
                    .setMediaId("$sessionId#$index")
                    .setTitle(message.body.replace('\n', ' ').take(TITLE_LIMIT))
                    .setSubtitle(
                        getString(
                            if (message.role == MessageRole.USER) {
                                R.string.transcript_you
                            } else {
                                R.string.transcript_hermes
                            },
                        ),
                    )
                    .build(),
                0,
            )
        }
    }

    // ── session commands ────────────────────────────────────────────────────────────────────────

    private val callback = object : MediaSession.Callback() {

        // Choosing an item always acts at once — never set aside like a drive-start play.
        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            when (mediaId) {
                TALK_ID -> toggleDictation()
                NEW_ID -> createNewSession()
            }
        }

        // Android Auto forwards search terms (voice search, the drive keyboard)
        // here: the query is the message to send Hermes.
        override fun onPlayFromSearch(query: String?, extras: Bundle?) {
            val text = query?.trim().takeIf { !it.isNullOrEmpty() } ?: return
            notice = null
            refreshSurface()
            runtime.submit(text)
        }

        // ▶ starts dictation (with the drive-start guard); ■ cancels a listening turn.
        override fun onPlay() = pressPlay()

        override fun onPause() = pressStop()

        override fun onStop() = pressStop()

        override fun onPrepare() = Unit

        override fun onPrepareFromMediaId(mediaId: String?, extras: Bundle?) = Unit

        override fun onPrepareFromSearch(query: String?, extras: Bundle?) = Unit

        // The steering-wheel buttons, handled here so a press acts at once; presses
        // close together count as one, so a double press can't toggle twice.
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            val event = IntentCompat.getParcelableExtra(
                mediaButtonIntent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java,
            )
            if (event == null || event.keyCode !in HANDLED_KEYS) {
                return super.onMediaButtonEvent(mediaButtonIntent)
            }
            if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return true
            val now = SystemClock.elapsedRealtime()
            if (now - lastKeyAt < KEY_GUARD_MS) return true
            lastKeyAt = now
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY -> pressPlay()
                KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> pressStop()
                // Play/pause: whichever the card offers now — talk, or stop listening.
                else -> if (dictation.isListening) pressStop() else pressPlay()
            }
            return true
        }
    }

    /**
     * The play button or steering-wheel play: talk. Android Auto (its "Start
     * music automatically" setting) or the car can press play by itself as a
     * drive starts, so the first play in the first seconds after this service
     * starts is set aside once, and the card asks for another press, which
     * then always works. Choosing "Talk to Hermes" from the list is never
     * set aside. (A process started mid-drive can't tell when the car
     * connected, so it treats its own start as the connection.)
     */
    private fun pressPlay() {
        if (!autoplaySetAside && SystemClock.elapsedRealtime() - createdAt < AUTOPLAY_GRACE_MS) {
            autoplaySetAside = true
            notice = getString(R.string.media_play_again)
            refreshSurface()
            Log.i(TAG, "Setting aside a play right after the service started (it may be automatic)")
            return
        }
        notice = null
        toggleDictation()
    }

    private fun pressStop() {
        if (dictation.isListening) {
            dictation.cancel()
            partial = ""
            refreshSurface()
        }
    }

    private fun toggleDictation() {
        if (dictation.isListening) {
            dictation.cancel()
            partial = ""
            refreshSurface()
        } else {
            dictation.start()
            // start() posts its work to the main looper (the platform requires
            // the main thread); refresh once more after that has run so the
            // card shows "Listening…" without waiting for the first partial.
            main.post { refreshSurface() }
        }
    }

    private fun createNewSession() {
        runtime.createSession(
            onCreated = { main.post { notice = null; refreshSurface() } },
            onFailed = { main.post { notice = getString(R.string.create_failed); refreshSurface() } },
        )
    }

    // ── state mirroring ─────────────────────────────────────────────────────────────────────────

    /** Mirrors runtime + dictation state onto Android Auto's player card and browse tree. */
    private fun refreshSurface() {
        val ui = runtime.currentState()
        val phase = MediaSurfaceState.compute(ui, dictation.isListening)

        val title: String
        val subtitle: String
        when (phase) {
            MediaSurfaceState.Phase.LISTENING -> {
                title = getString(R.string.listening_title)
                subtitle = partial.ifBlank { getString(R.string.listening_hint) }
            }

            MediaSurfaceState.Phase.WORKING -> {
                title = getString(R.string.working_title)
                subtitle = workingQuestion(ui) ?: getString(R.string.working_hint)
            }

            MediaSurfaceState.Phase.ERROR -> {
                title = getString(R.string.app_name)
                subtitle = (ui as CarUiState.Error).message
            }

            MediaSurfaceState.Phase.IDLE -> {
                title = getString(R.string.app_name)
                subtitle = notice
                    ?: when (ui) {
                        is CarUiState.Loading -> getString(R.string.loading_sessions)
                        is CarUiState.Ready ->
                            runtime.focusedRow()?.summary?.title ?: getString(R.string.idle_hint)
                        is CarUiState.Error -> ui.message
                    }
            }
        }

        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, TALK_ID)
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                .build(),
        )

        var actions = PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or PlaybackState.ACTION_PLAY_FROM_SEARCH
        when (phase) {
            // ▶ means "talk" while idle.
            MediaSurfaceState.Phase.IDLE -> actions = actions or PlaybackState.ACTION_PLAY
            // While listening the main button is ■ (cancel): never offering pause
            // makes the card's button a stop button.
            MediaSurfaceState.Phase.LISTENING -> actions = actions or PlaybackState.ACTION_STOP
            // WORKING: the spinner is the feedback. ERROR: the resolution button fixes it.
            else -> Unit
        }

        val state = PlaybackState.Builder().setActions(actions)
        when (phase) {
            MediaSurfaceState.Phase.IDLE -> state.setState(PlaybackState.STATE_PAUSED, 0, 0f)
            MediaSurfaceState.Phase.LISTENING ->
                state.setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
            MediaSurfaceState.Phase.WORKING ->
                state.setState(PlaybackState.STATE_CONNECTING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
            MediaSurfaceState.Phase.ERROR -> state
                .setState(PlaybackState.STATE_ERROR, 0, 0f)
                .setErrorMessage((runtime.currentState() as? CarUiState.Error)?.message)
            // No ERROR_RESOLUTION extras here on purpose: the AA host crashed
            // ("No matching component") when clicking a resolution intent into
            // this app, so the card carries the message only.
        }
        session.setPlaybackState(state.build())

        // Keep open browse levels fresh (session list, working row, transcript).
        notifyChildrenChanged(ROOT_ID)
        notifyChildrenChanged(ROOT_FLAT_ID)
        notifyChildrenChanged(FOLDER_ID)
        (runtime.currentState() as? CarUiState.Ready)?.rows
            ?.firstOrNull { it.working }
            ?.let { notifyChildrenChanged(SESSION_PREFIX + it.summary.id) }
    }

    /** The question currently being answered, so the driver can check what was heard. */
    private fun workingQuestion(ui: CarUiState): String? {
        val row = (ui as? CarUiState.Ready)?.rows?.firstOrNull { it.working } ?: return null
        return row.messages.lastOrNull { it.role == MessageRole.USER }?.body?.take(QUESTION_LIMIT)
    }

    override fun onDestroy() {
        dictation.release()
        session.release()
        runtime.stop()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "HermesAuto"

        /** The only host that may browse or command this session (car, or DHU). */
        const val AA_PACKAGE = "com.google.android.projection.gearhead"

        const val ROOT_ID = "root"
        const val ROOT_FLAT_ID = "root_flat"
        const val FOLDER_ID = "hermes"
        const val TALK_ID = "talk_to_hermes"
        const val NEW_ID = "new_session"
        const val SESSION_PREFIX = "session:"

        const val ART_SIZE = 256
        const val TITLE_LIMIT = 160
        const val QUESTION_LIMIT = 120

        /** Android Auto's automatic play at the start of a drive comes within this of connecting. */
        const val AUTOPLAY_GRACE_MS = 5_000L

        /** Steering-wheel presses closer together than this (a double press) count as one. */
        const val KEY_GUARD_MS = 1_500L

        val HANDLED_KEYS = setOf(
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_STOP,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK,
        )

        // Keys shared with Android Auto (androidx.media.utils.MediaConstants values),
        // used as literals because this service is framework-only.
        const val KEY_ROOT_CHILDREN_SUPPORTED_FLAGS =
            "androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_SUPPORTED_FLAGS"
    }
}