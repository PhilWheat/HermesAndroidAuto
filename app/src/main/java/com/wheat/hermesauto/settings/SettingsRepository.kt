package com.wheat.hermesauto.settings

import com.wheat.hermesauto.hermes.HermesConfig

/**
 * Persists the Hermes gateway connection settings behind a [KeyValueStore]
 * seam (SharedPreferences in the app, an in-memory fake in tests).
 */
class SettingsRepository(private val store: KeyValueStore) {

    /** The saved config, or null while any required field is missing/invalid. */
    fun load(): HermesConfig? {
        val base = normalizeBaseUrl(store.getString(KEY_BASE_URL) ?: "") ?: return null
        val username = (store.getString(KEY_USERNAME) ?: "").trim()
        val password = store.getString(KEY_PASSWORD) ?: ""
        if (username.isEmpty() || password.isEmpty()) return null
        val profile = store.getString(KEY_PROFILE)?.trim()
            ?.takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_PROFILE
        return HermesConfig(
            baseUrl = base,
            username = username,
            password = password,
            profileName = profile,
        )
    }

    fun save(config: HermesConfig) {
        store.putString(KEY_BASE_URL, normalizeBaseUrl(config.baseUrl) ?: config.baseUrl)
        store.putString(KEY_USERNAME, config.username.trim())
        store.putString(KEY_PASSWORD, config.password)
        store.putString(KEY_PROFILE, config.profileName.trim().ifEmpty { DEFAULT_PROFILE })
    }

    /** The chosen spoken-reply voice, or null for the system default. */
    fun loadTtsVoice(): String? =
        store.getString(KEY_TTS_VOICE)?.takeUnless { it.isBlank() }

    fun saveTtsVoice(voiceName: String?) {
        store.putString(KEY_TTS_VOICE, voiceName)
    }

    /**
     * Whether the newest conversation stays pinned as a notification so older
     * cars (pre-templated-messaging receivers) can reach it from the
     * Messages hub. Default on.
     */
    fun loadCarNotification(): Boolean =
        store.getString(KEY_CAR_NOTIFICATION)?.toBooleanStrictOrNull() ?: true

    fun saveCarNotification(enabled: Boolean) {
        store.putString(KEY_CAR_NOTIFICATION, enabled.toString())
    }

    companion object {
        const val KEY_BASE_URL = "hermes_base_url"
        const val KEY_USERNAME = "hermes_username"
        const val KEY_PASSWORD = "hermes_password"
        const val KEY_PROFILE = "hermes_profile"
        const val KEY_TTS_VOICE = "hermes_tts_voice"
        const val KEY_CAR_NOTIFICATION = "hermes_car_notification"
        const val DEFAULT_PROFILE = "default"

        /**
         * Normalizes a user-entered origin: trims, adds `http://` when the
         * scheme is missing, drops trailing slashes. Returns null for blanks
         * or inputs with no usable host.
         */
        fun normalizeBaseUrl(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val withScheme = if (
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "http://$trimmed"
            }
            val normalized = withScheme.trimEnd('/')
            if (!normalized.contains("://")) return null
            val host = normalized.substringAfter("://").substringBefore('/')
            if (host.isBlank() || host.contains(' ')) return null
            return normalized
        }
    }
}
