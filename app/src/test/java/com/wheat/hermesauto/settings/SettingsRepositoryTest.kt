package com.wheat.hermesauto.settings

import com.wheat.hermesauto.hermes.HermesConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsRepositoryTest {

    @Test
    fun `normalizeBaseUrl adds http scheme when missing`() {
        assertEquals(
            "http://192.168.1.20:9119",
            SettingsRepository.normalizeBaseUrl("192.168.1.20:9119"),
        )
    }

    @Test
    fun `normalizeBaseUrl strips trailing slashes and keeps https`() {
        assertEquals(
            "https://hermes.tailnet.ts.net",
            SettingsRepository.normalizeBaseUrl("https://hermes.tailnet.ts.net/"),
        )
    }

    @Test
    fun `normalizeBaseUrl trims whitespace`() {
        assertEquals(
            "http://192.168.1.20:9119",
            SettingsRepository.normalizeBaseUrl("  http://192.168.1.20:9119  "),
        )
    }

    @Test
    fun `normalizeBaseUrl rejects blanks and urls without a host`() {
        assertNull(SettingsRepository.normalizeBaseUrl(""))
        assertNull(SettingsRepository.normalizeBaseUrl("   "))
        assertNull(SettingsRepository.normalizeBaseUrl("http://"))
        assertNull(SettingsRepository.normalizeBaseUrl("not a url"))
    }

    @Test
    fun `save then load round-trips a complete config`() {
        val store = MapKeyValueStore()
        val repo = SettingsRepository(store)

        repo.save(
            HermesConfig(
                baseUrl = "http://192.168.1.20:9119",
                username = "testuser",
                password = "testpass",
                profileName = "alpha",
            ),
        )

        val loaded = repo.load()!!
        assertEquals("http://192.168.1.20:9119", loaded.baseUrl)
        assertEquals("testuser", loaded.username)
        assertEquals("testpass", loaded.password)
        assertEquals("alpha", loaded.profileName)
    }

    @Test
    fun `save normalizes the base url`() {
        val store = MapKeyValueStore()
        val repo = SettingsRepository(store)

        repo.save(HermesConfig("192.168.1.20:9119/", "testuser", "testpass"))

        assertEquals("http://192.168.1.20:9119", repo.load()!!.baseUrl)
    }

    @Test
    fun `load returns null until every credential field is present`() {
        val store = MapKeyValueStore()
        store.putString(SettingsRepository.KEY_BASE_URL, "http://192.168.1.20:9119")
        assertNull(SettingsRepository(store).load())

        store.putString(SettingsRepository.KEY_USERNAME, "testuser")
        assertNull(SettingsRepository(store).load())

        store.putString(SettingsRepository.KEY_PASSWORD, "testpass")
        assertEquals("default", SettingsRepository(store).load()!!.profileName)
    }

    @Test
    fun `tts voice is unset by default and round-trips when chosen`() {
        val store = MapKeyValueStore()
        val repo = SettingsRepository(store)

        assertNull(repo.loadTtsVoice())

        repo.saveTtsVoice("en-us-x-iom-local")
        assertEquals("en-us-x-iom-local", repo.loadTtsVoice())

        // Clearing returns to the system default.
        repo.saveTtsVoice(null)
        assertNull(repo.loadTtsVoice())
    }

    @Test
    fun `car notification is on by default and round-trips`() {
        val store = MapKeyValueStore()
        val repo = SettingsRepository(store)

        // Default on: older cars reach the app only through the Messages hub,
        // which needs a pinned conversation notification to show anything.
        assertEquals(true, repo.loadCarNotification())

        repo.saveCarNotification(false)
        assertEquals(false, repo.loadCarNotification())

        repo.saveCarNotification(true)
        assertEquals(true, repo.loadCarNotification())
    }
}
