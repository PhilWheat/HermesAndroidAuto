package com.wheat.hermesauto.settings

import android.content.SharedPreferences

/** SharedPreferences-backed [KeyValueStore]. */
class SharedPreferencesStore(private val prefs: SharedPreferences) : KeyValueStore {

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String?) {
        prefs.edit()
            .apply {
                if (value == null) remove(key) else putString(key, value)
            }
            .apply()
    }
}
