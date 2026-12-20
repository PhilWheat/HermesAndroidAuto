package com.wheat.hermesauto.hermes

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class HermesClientTest {

    private lateinit var server: MockWebServer

    private val sessionsBody: String =
        javaClass.classLoader!!.getResourceAsStream("sessions.json")!!
            .readBytes().decodeToString()

    private val statusBody: String =
        javaClass.classLoader!!.getResourceAsStream("status.json")!!
            .readBytes().decodeToString()

    private fun newClient() = HermesClient(
        HermesConfig(
            baseUrl = server.url("/").toString().trimEnd('/'),
            username = "testuser",
            password = "testpass",
        ),
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `login posts basic provider credentials and captures the session cookie`() {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Set-Cookie", "hermes_session_at=token-123; Path=/")
                .body("""{"ok":true,"next":"/"}""")
                .build(),
        )
        server.enqueue(MockResponse.Builder().code(200).body(sessionsBody).build())

        val client = newClient()
        client.login()
        val sessions = client.sessions(limit = 9)

        val loginRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/auth/password-login", loginRequest.target)
        val loginBody = loginRequest.body!!.utf8()
        assertTrue(loginBody.contains("\"provider\":\"basic\""))
        assertTrue(loginBody.contains("\"username\":\"testuser\""))
        assertTrue(loginBody.contains("\"password\":\"testpass\""))

        val sessionsRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(sessionsRequest.target.startsWith("/api/sessions"))
        val cookie = sessionsRequest.headers["Cookie"]
        assertNotNull(cookie)
        assertTrue(cookie!!.contains("hermes_session_at=token-123"))

        assertEquals(9, sessions.size)
        val first = sessions.first()
        assertEquals("local-aaa1", first.id)
        assertEquals("Quarterly budget review", first.title)
        assertEquals(1797706103717L, first.lastActiveMs)
    }

    @Test
    fun `sessions re-login once on 401 and then succeed`() {
        // First /api/sessions attempt has no valid cookie -> 401.
        server.enqueue(
            MockResponse.Builder().code(401).body("""{"error":"unauthenticated"}""").build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Set-Cookie", "hermes_session_at=token-456; Path=/")
                .body("""{"ok":true,"next":"/"}""")
                .build(),
        )
        server.enqueue(MockResponse.Builder().code(200).body(sessionsBody).build())

        val client = newClient()
        val sessions = client.sessions(limit = 9)

        assertEquals(9, sessions.size)

        val first = server.takeRequest(5, TimeUnit.SECONDS)!! // /api/sessions (401)
        assertTrue(first.target.startsWith("/api/sessions"))
        val login = server.takeRequest(5, TimeUnit.SECONDS)!! // re-login
        assertEquals("/auth/password-login", login.target)
        val retry = server.takeRequest(5, TimeUnit.SECONDS)!! // /api/sessions again
        assertTrue(retry.headers["Cookie"]!!.contains("hermes_session_at=token-456"))
    }

    @Test
    fun `login with rejected credentials throws HermesAuthException`() {
        server.enqueue(
            MockResponse.Builder().code(401).body("""{"detail":"Invalid credentials"}""").build(),
        )

        val client = newClient()
        try {
            client.login()
            fail("expected HermesAuthException")
        } catch (e: HermesAuthException) {
            assertNotNull(e.message)
        }
    }

    @Test
    fun `status parses gateway health`() {
        server.enqueue(MockResponse.Builder().code(200).body(statusBody).build())

        val status = newClient().status()

        assertEquals("ok", status.overall)
        assertTrue(status.gatewayRunning)
        assertEquals(listOf("default", "alpha", "beta"), status.profiles)
    }

    @Test
    fun `wsTicket posts to the ticket endpoint and returns the ticket`() {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("""{"ticket":"tkt-abc-123","ttl_seconds":30}""")
                .build(),
        )

        val ticket = newClient().wsTicket()

        assertEquals("tkt-abc-123", ticket)
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/auth/ws-ticket", request.target)
        assertEquals("POST", request.method)
    }

    @Test
    fun `wsTicket re-login once on 401 and then succeeds`() {
        server.enqueue(MockResponse.Builder().code(401).body("""{"error":"unauthenticated"}""").build())
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Set-Cookie", "hermes_session_at=token-789; Path=/")
                .body("""{"ok":true,"next":"/"}""")
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("""{"ticket":"tkt-after-relogin","ttl_seconds":30}""")
                .build(),
        )

        val ticket = newClient().wsTicket()

        assertEquals("tkt-after-relogin", ticket)
        server.takeRequest(5, TimeUnit.SECONDS)!! // first ws-ticket attempt (401)
        val login = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/auth/password-login", login.target)
    }

    @Test
    fun `sessions maps titles with null title to a fallback`() {
        val body = """
            {"sessions":[{"id":"local-x","title":null,"preview":"Preview text here",
            "last_active":1797700000.0,"source":"local","archived":false,"hidden":0,
            "unread":false,"pinned":false,"model":null,"profile":"default"}],
            "total":1,"limit":1,"offset":0}
        """.trimIndent()
        server.enqueue(MockResponse.Builder().code(200).body(body).build())

        val sessions = newClient().sessions(limit = 1)

        assertEquals(1, sessions.size)
        assertEquals("Preview text here", sessions[0].title)
    }
}
