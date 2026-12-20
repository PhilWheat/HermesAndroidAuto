package com.wheat.hermesauto

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.wheat.hermesauto.hermes.HermesConfig
import com.wheat.hermesauto.settings.ConnectionTester
import com.wheat.hermesauto.settings.SettingsRepository
import com.wheat.hermesauto.settings.SettingsStoreFactory
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hermes-settings").apply { isDaemon = true }
    }

    private val settings: SettingsRepository by lazy {
        SettingsRepository(SettingsStoreFactory.create(this))
    }

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestMicPermissionIfNeeded()

        // Older builds pinned the newest conversation as an ongoing
        // notification for the car Messages hub. That approach is gone;
        // clear anything it left behind so the phone isn't cluttered.
        runCatching {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            nm.activeNotifications
                .filter { it.packageName == packageName }
                .forEach { nm.cancel(it.tag, it.id) }
        }

        val initial = settings.load()
        val initialVoice = settings.loadTtsVoice()

        setContent {
            MaterialTheme {
                var voiceNames by androidx.compose.runtime.remember {
                    androidx.compose.runtime.mutableStateOf(listOf<String>())
                }
                var selectedVoice by androidx.compose.runtime.remember {
                    androidx.compose.runtime.mutableStateOf(initialVoice)
                }
                androidx.compose.runtime.LaunchedEffect(Unit) {
                    listVoices { voiceNames = it }
                }
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    SettingsScreen(
                        modifier = Modifier.padding(innerPadding),
                        initial = initial,
                        onSave = { config -> settings.save(config) },
                        onTest = { config ->
                            executor.execute {
                                val verdict = ConnectionTester.test(config)
                                runOnUiThread {
                                    Toast.makeText(this, verdict, Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                        onSaved = {
                            Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
                        },
                        voiceNames = voiceNames,
                        selectedVoice = selectedVoice,
                        onVoiceSelected = { name ->
                            settings.saveTtsVoice(name)
                            selectedVoice = name
                        },
                        onPreviewVoice = { name -> previewVoice(name) },
                    )
                }
            }
        }
    }

    /** Enumerates the engine's voices off the UI thread. */
    private fun listVoices(callback: (List<String>) -> Unit) {
        executor.execute {
            val ready = java.util.concurrent.CountDownLatch(1)
            val engine = android.speech.tts.TextToSpeech(this) { ready.countDown() }
            ready.await(10, TimeUnit.SECONDS)
            val names = engine.voices.orEmpty()
                .map { it.name }
                .filter { it.isNotBlank() }
                .sorted()
            engine.shutdown()
            runOnUiThread { callback(names) }
        }
    }

    private var previewEngine: android.speech.tts.TextToSpeech? = null

    @Volatile
    private var previewEngineReady = false

    private var previewFocus: android.media.AudioFocusRequest? = null

    /** Speaks a sample line in the chosen voice (system default when null),
     *  on the same assistant audio channel — and with the same audio focus —
     *  as the car replies, so the preview matches what the car will do. */
    private fun previewVoice(voiceName: String?) {
        executor.execute {
            var engine = previewEngine
            if (engine == null) {
                val ready = java.util.concurrent.CountDownLatch(1)
                var initStatus = Int.MIN_VALUE
                engine = android.speech.tts.TextToSpeech(this) { status ->
                    initStatus = status
                    previewEngineReady = status == android.speech.tts.TextToSpeech.SUCCESS
                    ready.countDown()
                }
                previewEngine = engine
                ready.await(10, TimeUnit.SECONDS)
                if (initStatus != android.speech.tts.TextToSpeech.SUCCESS) {
                    runOnUiThread {
                        Toast.makeText(this, "TTS engine failed to initialize ($initStatus)", Toast.LENGTH_LONG).show()
                    }
                    return@execute
                }
            }
            val attributes = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            engine.setAudioAttributes(attributes)
            if (voiceName == null) {
                engine.language = java.util.Locale.US
            } else {
                engine.voices.firstOrNull { it.name == voiceName }?.let { engine.setVoice(it) }
            }
            engine.setOnUtteranceProgressListener(
                object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}

                    override fun onDone(utteranceId: String?) {
                        abandonPreviewFocus()
                    }

                    override fun onError(utteranceId: String?) {
                        abandonPreviewFocus()
                    }
                },
            )
            // The engine suppresses speech that plays without focus (Android
            // Auto holds it during projection) — request it like the car path.
            val audioManager = getSystemService(android.media.AudioManager::class.java)
            if (audioManager != null) {
                val request = android.media.AudioFocusRequest.Builder(
                    android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                )
                    .setAudioAttributes(attributes)
                    .build()
                previewFocus = request
                audioManager.requestAudioFocus(request)
            }
            val result = engine.speak(
                "This is how Hermes will sound when it replies from your car.",
                android.speech.tts.TextToSpeech.QUEUE_FLUSH,
                null,
                "voice_preview",
            )
            if (result == android.speech.tts.TextToSpeech.ERROR) {
                abandonPreviewFocus()
                runOnUiThread {
                    Toast.makeText(this, "Preview failed: the engine refused to speak.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun abandonPreviewFocus() {
        val request = previewFocus ?: return
        previewFocus = null
        getSystemService(android.media.AudioManager::class.java)?.abandonAudioFocusRequest(request)
    }

    override fun onDestroy() {
        previewEngine?.shutdown()
        previewEngine = null
        super.onDestroy()
    }

    /** Dictation needs the phone's microphone; ask once, on the settings screen. */
    private fun requestMicPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val permission = Manifest.permission.RECORD_AUDIO
        val granted = ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            micPermissionLauncher.launch(permission)
        }
    }
}

@Composable
private fun VoiceRow(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        androidx.compose.material3.RadioButton(selected = selected, onClick = onSelect)
        Text(
            label,
            modifier = Modifier
                .padding(start = 8.dp)
                .weight(1f),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun SettingsScreen(
    modifier: Modifier,
    initial: HermesConfig?,
    onSave: (HermesConfig) -> Unit,
    onTest: (HermesConfig) -> Unit,
    onSaved: () -> Unit,
    voiceNames: List<String>,
    selectedVoice: String?,
    onVoiceSelected: (String?) -> Unit,
    onPreviewVoice: (String?) -> Unit,
) {
    var baseUrl by remember { mutableStateOf(initial?.baseUrl ?: "") }
    var username by remember { mutableStateOf(initial?.username ?: "") }
    var password by remember { mutableStateOf(initial?.password ?: "") }
    var profile by remember { mutableStateOf(initial?.profileName ?: "default") }
    var error by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Hermes Auto", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Your last five Hermes sessions appear on Android Auto. " +
                "Use the Tailscale address of your gateway.",
            style = MaterialTheme.typography.bodySmall,
        )

        OutlinedTextField(
            value = baseUrl,
            onValueChange = { baseUrl = it; error = null },
            label = { Text("Gateway address") },
            placeholder = { Text("http://100.x.y.z:9119") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = username,
            onValueChange = { username = it; error = null },
            label = { Text("Username") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it; error = null },
            label = { Text("Password") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = profile,
            onValueChange = { profile = it; error = null },
            label = { Text("Profile") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = {
                    val normalized = SettingsRepository.normalizeBaseUrl(baseUrl)
                    if (normalized == null) {
                        error = "That gateway address does not look right."
                        return@Button
                    }
                    if (username.isBlank() || password.isBlank()) {
                        error = "Username and password are required."
                        return@Button
                    }
                    val config = HermesConfig(
                        baseUrl = normalized,
                        username = username.trim(),
                        password = password,
                        profileName = profile.trim().ifEmpty { "default" },
                    )
                    onSave(config)
                    baseUrl = normalized
                    onSaved()
                },
            ) { Text("Save") }
            OutlinedButton(
                onClick = {
                    val normalized = SettingsRepository.normalizeBaseUrl(baseUrl) ?: run {
                        error = "That gateway address does not look right."
                        return@OutlinedButton
                    }
                    val config = HermesConfig(
                        baseUrl = normalized,
                        username = username.trim(),
                        password = password,
                        profileName = profile.trim().ifEmpty { "default" },
                    )
                    onTest(config)
                },
            ) { Text("Test connection") }
        }

        Spacer(Modifier.height(8.dp))

        var voiceDialogOpen by remember { mutableStateOf(false) }
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedButton(
                onClick = { voiceDialogOpen = true },
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    if (selectedVoice == null) {
                        "Spoken voice: system default"
                    } else {
                        "Spoken voice: $selectedVoice"
                    },
                    maxLines = 2,
                )
            }
            OutlinedButton(onClick = { onPreviewVoice(selectedVoice) }) {
                Text("Preview")
            }
        }
        if (voiceDialogOpen) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { voiceDialogOpen = false },
                title = { Text("Choose spoken voice") },
                text = {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        VoiceRow(
                            label = "System default",
                            selected = selectedVoice == null,
                        ) {
                            onVoiceSelected(null)
                            voiceDialogOpen = false
                        }
                        voiceNames.forEach { name ->
                            VoiceRow(
                                label = name,
                                selected = selectedVoice == name,
                            ) {
                                onVoiceSelected(name)
                                voiceDialogOpen = false
                            }
                        }
                        if (voiceNames.isEmpty()) {
                            Text(
                                "No extra voices found on this engine.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                },
                confirmButton = {
                    androidx.compose.material3.TextButton(
                        onClick = { voiceDialogOpen = false },
                    ) { Text("Close") }
                },
            )
        }

        Spacer(Modifier.height(8.dp))
        Text(
            "For Android Auto: Hermes Auto appears in the media section. If it " +
                "does not, allow \"Unknown sources\" in the Android Auto " +
                "developer settings (sideloaded media apps need it). Dictation " +
                "uses your phone's microphone — allow it when Android asks.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
