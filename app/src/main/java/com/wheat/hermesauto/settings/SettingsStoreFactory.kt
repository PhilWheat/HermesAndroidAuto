package com.wheat.hermesauto.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * The app's settings storage: EncryptedSharedPreferences so gateway
 * credentials never sit in plaintext. Migrates any values written by earlier
 * plain-prefs builds, then wipes them.
 */
object SettingsStoreFactory {

    private const val ENCRYPTED_PREFS = "hermes_auto_settings_encrypted"
    private const val LEGACY_PLAIN_PREFS = "hermes_auto_settings"

    fun create(context: Context): KeyValueStore {
        val encrypted = createEncrypted(context.applicationContext)
        migrateLegacyPlainPrefs(context.applicationContext, encrypted)
        return SharedPreferencesStore(encrypted)
    }

    private fun createEncrypted(appContext: Context): SharedPreferences = try {
        buildEncrypted(appContext)
    } catch (first: Exception) {
        // Known keystore failure mode: the pref file's key set is unreadable
        // (OS restore, keystore rotation). Settings are only a gateway address
        // and credentials the user can re-enter, so drop and recreate once.
        appContext.deleteSharedPreferences(ENCRYPTED_PREFS)
        try {
            buildEncrypted(appContext)
        } catch (second: Exception) {
            second.addSuppressed(first)
            throw second
        }
    }

    private fun buildEncrypted(appContext: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            appContext,
            ENCRYPTED_PREFS,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    private fun migrateLegacyPlainPrefs(appContext: Context, encrypted: SharedPreferences) {
        val plain = appContext.getSharedPreferences(LEGACY_PLAIN_PREFS, Context.MODE_PRIVATE)
        val keys = listOf(
            SettingsRepository.KEY_BASE_URL,
            SettingsRepository.KEY_USERNAME,
            SettingsRepository.KEY_PASSWORD,
            SettingsRepository.KEY_PROFILE,
        )
        var hadAny = false
        val editor = encrypted.edit()
        keys.forEach { key ->
            val value = plain.getString(key, null)
            if (value != null) {
                hadAny = true
                editor.putString(key, value)
            }
        }
        if (hadAny) {
            editor.apply()
            plain.edit().clear().apply()
        }
    }
}
