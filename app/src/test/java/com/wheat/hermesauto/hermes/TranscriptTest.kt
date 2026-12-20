package com.wheat.hermesauto.hermes

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class TranscriptTest {

    private lateinit var server: MockWebServer

    private val transcriptBody: String =
        javaClass.classLoader!!.getResourceAsStream("session-messages.json")!!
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

    private fun enqueueTranscript() {
        server.enqueue(MockResponse.Builder().code(200).body(transcriptBody).build())
    }

    @Test
    fun `parses user and assistant rows oldest first`() {
        enqueueTranscript()

        val result = newClient().sessionMessages("local-42730")

        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(request.target.startsWith("/api/sessions/local-42730/messages"))
        assertTrue(request.target.contains("inline_images=false"))

        assertEquals(
            listOf(MessageRole.USER, MessageRole.USER, MessageRole.ASSISTANT, MessageRole.ASSISTANT),
            result.messages.map { it.role },
        )
        assertEquals(
            1797703661924L,
            result.messages.first().receivedAtMs,
        )
        assertEquals(
            "What's the weather forecast for tomorrow?",
            result.messages.first().body,
        )
    }

    @Test
    fun `skips tool rows, blank assistant turns and compacted rows`() {
        enqueueTranscript()

        val result = newClient().sessionMessages("local-42730")

        assertEquals(4, result.messages.size)
        assertTrue(result.messages.none { it.body.isBlank() })
        assertTrue(result.messages.none { it.body.contains("compacted old row") })
        assertTrue(result.messages.none { it.body.contains("Search results") })
    }

    @Test
    fun `strips image placeholders from message bodies`() {
        enqueueTranscript()

        val result = newClient().sessionMessages("local-42730")

        val imageMessage = result.messages.first { it.role == MessageRole.USER && it.receivedAtMs == 1797703757556L }
        assertEquals("Look at this picture", imageMessage.body)
    }

    @Test
    fun `limit keeps only the newest rows`() {
        enqueueTranscript()

        val result = newClient().sessionMessages("local-42730", limit = 2)

        assertEquals(2, result.messages.size)
        assertEquals(1797706100200L, result.messages.last().receivedAtMs)
        assertEquals(1797703800500L, result.messages.first().receivedAtMs)
    }

    @Test
    fun `empty transcript yields empty messages`() {
        val body = """{"session_id":"local-empty","profile":"default","messages":[]}"""
        server.enqueue(MockResponse.Builder().code(200).body(body).build())

        val result = newClient().sessionMessages("local-empty")

        assertTrue(result.messages.isEmpty())
        assertEquals("local-empty", result.sessionId)
    }
}
