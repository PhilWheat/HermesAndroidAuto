package com.wheat.hermesauto.settings

/** Minimal key-value storage seam so the repository is JVM-testable. */
interface KeyValueStore {
    fun getString(key: String): String?

    fun putString(key: String, value: String?)
}

/** In-memory fake for tests. */
class MapKeyValueStore : KeyValueStore {
    private val map = mutableMapOf<String, String>()

    override fun getString(key: String): String? = map[key]

    override fun putString(key: String, value: String?) {
        if (value == null) map.remove(key) else map[key] = value
    }
}
