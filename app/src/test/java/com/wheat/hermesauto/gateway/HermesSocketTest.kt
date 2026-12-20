package com.wheat.hermesauto.gateway

import com.wheat.hermesauto.hermes.HermesClient
import com.wheat.hermesauto.hermes.HermesConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Acts as the Hermes gateway over a MockWebServer WebSocket upgrade: speaks
 * the canonical `hermes-gateway-v1` frame shapes recorded from
 * NousResearch/hermes-agent `tui_gateway/contracts`.
 */
private class FakeGateway : WebSocketListener() {

    private val json = Json { ignoreUnknownKeys = true }

    /** Every client frame, in order. */
    val clientFrames = LinkedBlockingQueue<String>()

    /** Only prompt.submit frames, in order. */
    val submitFrames = LinkedBlockingQueue<String>()

    /** Number of session.resume frames received. */
    @Volatile
    var resumeCount = 0

    /** When set, the next session.resume answers with an error. */
    @Volatile
    var failNextResume = false

    @Volatile
    var serverSocket: WebSocket? = null

    /** Closes the server side, dropping the connection. */
    fun dropClient() {
        serverSocket?.close(1011, "server drop")
    }

    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
        serverSocket = webSocket
        // First frame of a connection, per contracts/events.py GatewayReadyPayload.
        webSocket.send(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready",""" +
                """"payload":{"skin":{"name":"default"},"change_events":true,"replay_epoch":"e1"}}}""",
        )
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        clientFrames.add(text)
        // Protocol-aware behavior of the canonical authority: resumes are
        // answered (or refused when failNextResume is armed), creates mint a
        // fresh session id; prompt.submit is left for the test to script.
        val frame = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        val method = (frame["method"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return
        val id = frame["id"]?.toString() ?: "1"
        when (method) {
            "session.resume" -> {
                resumeCount += 1
                if (failNextResume) {
                    failNextResume = false
                    webSocket.send(
                        """{"jsonrpc":"2.0","id":$id,"error":{"code":4001,"message":"permission_denied"}}""",
                    )
                } else {
                    val sessionId =
                        (frame["params"]?.jsonObject?.get("session_id") as? kotlinx.serialization.json.JsonPrimitive)
                            ?.content ?: "local-x"
                    webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":{"session_id":"$sessionId"}}""")
                }
            }

            "session.create" -> {
                webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":{"session_id":"local-created-1"}}""")
            }

            "prompt.submit" -> {
                submitFrames.add(text)
            }
        }
    }
}

/**
 * A transparent TCP proxy in front of MockWebServer whose connections can be
 * hard-killed mid-stream, so a live WebSocket genuinely dies (client EOF ->
 * onFailure) without depending on mockwebserver3's flaky server-side WS
 * close/cancel behavior.
 */
private class KillableProxy(private val upstreamHost: String, private val upstreamPort: Int) : AutoCloseable {

    private val serverSocket = java.net.ServerSocket(0)
    private val accepted = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
    @Volatile
    private var closed = false

    val port: Int get() = serverSocket.localPort

    init {
        Thread({
            while (!closed) {
                val client = try {
                    serverSocket.accept()
                } catch (_: java.io.IOException) {
                    break
                }
                accepted.add(client)
                Thread({ pump(client) }, "proxy-conn").apply { isDaemon = true }.start()
            }
        }, "proxy-accept").apply { isDaemon = true }.start()
    }

    private fun pump(client: java.net.Socket) {
        val upstream = try {
            java.net.Socket(upstreamHost, upstreamPort)
        } catch (_: java.io.IOException) {
            client.close()
            return
        }
        accepted.add(upstream)
        val copier = Thread({
            copy(client.getInputStream(), upstream.getOutputStream())
            runCatching { upstream.close() }
            runCatching { client.close() }
        }, "proxy-up").apply { isDaemon = true }
        copier.start()
        copy(upstream.getInputStream(), client.getOutputStream())
        runCatching { copier.join(2000) }
        runCatching { upstream.close() }
        runCatching { client.close() }
    }

    private fun copy(input: java.io.InputStream, output: java.io.OutputStream) {
        try {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                output.flush()
            }
        } catch (_: java.io.IOException) {
            // killed or closed
        } finally {
            runCatching { output.close() }
        }
    }

    /** Kills every live connection (the client sees EOF -> onFailure). */
    fun killConnections() {
        accepted.forEach { runCatching { it.close() } }
        accepted.clear()
    }

    override fun close() {
        closed = true
        killConnections()
        runCatching { serverSocket.close() }
    }
}

class HermesSocketTest {

    private lateinit var server: MockWebServer
    private val gateways = mutableListOf<FakeGateway>()
    private val json = Json { ignoreUnknownKeys = true }

    private fun newSocket(firstDelayMs: Long = 1_000): HermesSocket {
        val client = HermesClient(
            HermesConfig(
                baseUrl = server.url("/").toString().trimEnd('/'),
                username = "testuser",
                password = "testpass",
            ),
        )
        return HermesSocket(client, reconnectFirstDelayMs = firstDelayMs)
    }

    /** Gated mode: every dial is preceded by a single-use ws-ticket mint. */
    private fun enqueueWsTicket() {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("""{"ticket":"tkt-1","ttl_seconds":30}""")
                .build(),
        )
    }

    private fun enqueueGateway(): FakeGateway {
        val gateway = FakeGateway()
        gateways.add(gateway)
        enqueueWsTicket()
        server.enqueue(MockResponse.Builder().webSocketUpgrade(gateway).build())
        return gateway
    }

    private fun awaitReady(socket: HermesSocket): CountDownLatch {
        val ready = CountDownLatch(1)
        socket.connect(onReady = { ready.countDown() })
        assertTrue("gateway.ready not observed in time", ready.await(5, TimeUnit.SECONDS))
        return ready
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        gateways.forEach { gateway ->
            runCatching { gateway.serverSocket?.close(1000, "teardown") }
                .onFailure { runCatching { gateway.serverSocket?.cancel() } }
        }
        runCatching { server.close() }
    }

    @Test
    fun `prompt submit frame is valid JSON-RPC with session profile and text`() {
        val gateway = enqueueGateway()
        val socket = newSocket()
        awaitReady(socket)

        socket.submit(
            sessionId = "local-abc",
            text = "Summarize the repo status.",
        ) { }
        val frame = gateway.submitFrames.poll(5, TimeUnit.SECONDS)!!
        val obj = json.parseToJsonElement(frame).jsonObject

        assertEquals("2.0", obj["jsonrpc"]!!.toString().trim('"'))
        assertEquals("prompt.submit", obj["method"]!!.toString().trim('"'))
        assertNotNull(obj["id"])
        val params = obj["params"]!!.jsonObject
        assertEquals("local-abc", params["session_id"]!!.toString().trim('"'))
        assertEquals("default", params["profile"]!!.toString().trim('"'))
        assertEquals("Summarize the repo status.", params["text"]!!.toString().trim('"'))
        socket.close()
    }

    @Test
    fun `submit ids are unique across calls`() {
        val gateway = enqueueGateway()
        val socket = newSocket()
        awaitReady(socket)

        // Two sessions, one in-flight turn each.
        socket.submit("local-abc", "turn one") { }
        socket.submit("local-xyz", "turn two") { }

        val first = json.parseToJsonElement(gateway.submitFrames.poll(5, TimeUnit.SECONDS)!!).jsonObject
        val second = json.parseToJsonElement(gateway.submitFrames.poll(5, TimeUnit.SECONDS)!!).jsonObject
        assertTrue(first["id"]!!.toString() != second["id"]!!.toString())
        socket.close()
    }

    @Test
    fun `accepted submit reports working and completion event resolves reply`() {
        val gateway = enqueueGateway()
        val socket = newSocket()
        awaitReady(socket)

        val working = CountDownLatch(1)
        val replyText = LinkedBlockingQueue<HermesReply>()
        socket.submit(
            sessionId = "local-abc",
            text = "What changed?",
            onWorking = { working.countDown() },
            onComplete = { replyText.add(it) },
        )

        // Wait for the client's prompt.submit frame, then act like the gateway:
        val submitFrame = gateway.submitFrames.poll(5, TimeUnit.SECONDS)!!
        val id = json.parseToJsonElement(submitFrame).jsonObject["id"]!!.toString()
        val ws = gateway.serverSocket!!

        // Admission result: the turn was accepted and is streaming (contracts/prompt_voice.py).
        ws.send("""{"jsonrpc":"2.0","id":$id,"result":{"status":"streaming","admission_id":"adm-1"}}""")
        assertTrue("onWorking not fired after acceptance", working.await(5, TimeUnit.SECONDS))

        // A streamed chunk (contracts/events.py message.delta) — ignored for completion.
        ws.send(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta",""" +
                """"session_id":"local-abc","payload":{"text":"partial..."}}}""",
        )
        // Terminal event with the final reply (contracts/events.py message.complete).
        ws.send(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete",""" +
                """"session_id":"local-abc","payload":{"text":"Here is the summary.","status":"completed"}}}""",
        )

        val reply = replyText.poll(5, TimeUnit.SECONDS)!!
        assertEquals("Here is the summary.", reply.text)
        assertFalse(reply.failed)
        socket.close()
    }

    @Test
    fun `unrecognized frames are ignored without breaking the stream`() {
        val gateway = enqueueGateway()
        val socket = newSocket()
        awaitReady(socket)

        val replyText = LinkedBlockingQueue<HermesReply>()
        socket.submit("local-abc", "Hello?") { replyText.add(it) }

        val submitFrame = gateway.submitFrames.poll(5, TimeUnit.SECONDS)!!
        val id = json.parseToJsonElement(submitFrame).jsonObject["id"]!!.toString()
        val ws = gateway.serverSocket!!

        ws.send("""{"jsonrpc":"2.0","id":$id,"result":{"status":"queued"}}""")
        // Noise the client must tolerate: unknown event, uncorrelated error, junk method.
        ws.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"pet.mood","payload":{}}}""")
        ws.send("""{"jsonrpc":"2.0","id":"not-ours","error":{"code":-32000,"message":"junk"}}""")
        ws.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"session.usage","session_id":"other","payload":{}}}""")

        ws.send(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete",""" +
                """"session_id":"local-abc","payload":{"text":"Done.","status":"completed"}}}""",
        )

        val reply = replyText.poll(5, TimeUnit.SECONDS)!!
        assertEquals("Done.", reply.text)
        assertFalse(reply.failed)
        socket.close()
    }

    @Test
    fun `submit error response resolves the callback as failed`() {
        val gateway = enqueueGateway()
        val socket = newSocket()
        awaitReady(socket)

        val replyText = LinkedBlockingQueue<HermesReply>()
        socket.submit("local-abc", "Hello?") { replyText.add(it) }

        val submitFrame = gateway.submitFrames.poll(5, TimeUnit.SECONDS)!!
        val id = json.parseToJsonElement(submitFrame).jsonObject["id"]!!.toString()
        gateway.serverSocket!!.send(
            """{"jsonrpc":"2.0","id":$id,"error":{"code":-32000,"message":"permission_denied"}}""",
        )

        val reply = replyText.poll(5, TimeUnit.SECONDS)!!
        assertTrue(reply.failed)
        socket.close()
    }

    @Test
    fun `dial uses a single-use ws ticket from the ticket endpoint`() {
        val gateway = enqueueGateway()
        val socket = newSocket()
        awaitReady(socket)

        val ticketRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/auth/ws-ticket", ticketRequest.target)
        val dialRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue("dial missing ticket query: ${dialRequest.target}", dialRequest.target.startsWith("/api/ws?ticket="))
        socket.close()
    }

    @Test
    fun `connection loss schedules a reconnect`() {
        // First attempt fails at the HTTP layer (e.g. the gateway is briefly down):
        // OkHttp reports onFailure, and the socket must schedule a retry.
        enqueueWsTicket()
        server.enqueue(MockResponse.Builder().code(500).body("boom").build())

        // The scheduled reconnect mints a fresh ticket and gets a working upgrade.
        val gateway2 = FakeGateway()
        gateways.add(gateway2)
        enqueueWsTicket()
        server.enqueue(MockResponse.Builder().webSocketUpgrade(gateway2).build())

        val socket = newSocket(firstDelayMs = 50)
        val ready = CountDownLatch(1)
        socket.connect(onReady = { ready.countDown() })

        assertTrue("client did not reconnect in time", ready.await(5, TimeUnit.SECONDS))
        socket.close()
    }

    @Test
    fun `mid-turn disconnect settles the in-flight reply as failed`() {
        val proxy = KillableProxy(server.hostName, server.port)
        val gateway = enqueueGateway()

        // The client dials through the proxy so the test can kill the live
        // connection deterministically (real EOF -> onFailure).
        val client = HermesClient(
            HermesConfig(
                baseUrl = "http://127.0.0.1:${proxy.port}",
                username = "testuser",
                password = "testpass",
            ),
        )
        val socket = HermesSocket(client)
        val ready = CountDownLatch(1)
        socket.connect(onReady = { ready.countDown() })
        assertTrue(ready.await(5, TimeUnit.SECONDS))

        val replies = LinkedBlockingQueue<HermesReply>()
        socket.submit("local-abc", "What changed?") { replies.add(it) }
        val submitFrame = gateway.submitFrames.poll(5, TimeUnit.SECONDS)!!
        val id = json.parseToJsonElement(submitFrame).jsonObject["id"]!!.toString()
        gateway.serverSocket!!.send("""{"jsonrpc":"2.0","id":$id,"result":{"status":"streaming"}}""")

        // The connection dies mid-turn (network loss driving away, gateway crash).
        proxy.killConnections()

        val reply = replies.poll(5, TimeUnit.SECONDS)
        assertNotNull("working callback was never settled after disconnect", reply)
        assertTrue(reply!!.failed)
        socket.close()
        proxy.close()
    }

    @Test
    fun `second submit while a turn is in flight fails fast`() {
        val gateway = enqueueGateway()
        val socket = newSocket()
        awaitReady(socket)

        val first = LinkedBlockingQueue<HermesReply>()
        socket.submit("local-abc", "first question") { first.add(it) }
        val submitFrame = gateway.submitFrames.poll(5, TimeUnit.SECONDS)!!
        val id = json.parseToJsonElement(submitFrame).jsonObject["id"]!!.toString()
        gateway.serverSocket!!.send("""{"jsonrpc":"2.0","id":$id,"result":{"status":"streaming"}}""")

        // While that turn is still working, a second submit must fail fast…
        val second = LinkedBlockingQueue<HermesReply>()
        socket.submit("local-abc", "second question") { second.add(it) }
        val secondReply = second.poll(5, TimeUnit.SECONDS)!!
        assertTrue(secondReply.failed)
        // …and must not send a second prompt to the gateway.
        assertTrue(gateway.submitFrames.poll(300, TimeUnit.MILLISECONDS) == null)

        // The first turn still completes normally.
        gateway.serverSocket!!.send(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete",""" +
                """"session_id":"local-abc","payload":{"text":"First answer.","status":"completed"}}}""",
        )
        val firstReply = first.poll(5, TimeUnit.SECONDS)!!
        assertEquals("First answer.", firstReply.text)
        assertFalse(firstReply.failed)
        socket.close()
    }

    @Test
    fun `close prevents an already scheduled reconnect from dialing`() {
        // First dial fails; a reconnect is scheduled but the user closes first.
        enqueueWsTicket()
        server.enqueue(MockResponse.Builder().code(500).body("boom").build())
        val gateway2 = FakeGateway()
        gateways.add(gateway2)
        enqueueWsTicket()
        server.enqueue(MockResponse.Builder().webSocketUpgrade(gateway2).build())

        val socket = newSocket(firstDelayMs = 200)
        socket.connect()

        // Wait for the first dial's failure to land and schedule the retry.
        var waited = 0
        while (server.requestCount < 2 && waited < 5_000) {
            Thread.sleep(10)
            waited += 10
        }
        Thread.sleep(100)
        socket.close()

        // The scheduled dial must never happen.
        Thread.sleep(700)
        assertNull("reconnect dialed after close", gateway2.serverSocket)
    }

    @Test
    fun `submit resumes the session before the prompt leaves`() {
        val gateway = enqueueGateway()
        val socket = newSocket()
        awaitReady(socket)

        val replies = LinkedBlockingQueue<HermesReply>()
        socket.submit("local-abc", "What changed?") { replies.add(it) }

        // Frame order on the wire: the attach must precede the prompt.
        val resumeFrame = json.parseToJsonElement(gateway.clientFrames.poll(5, TimeUnit.SECONDS)!!).jsonObject
        assertEquals("session.resume", resumeFrame["method"]!!.toString().trim('"'))
        assertEquals(
            "local-abc",
            resumeFrame["params"]!!.jsonObject["session_id"]!!.toString().trim('"'),
        )
        val promptFrame = json.parseToJsonElement(gateway.clientFrames.poll(5, TimeUnit.SECONDS)!!).jsonObject
        assertEquals("prompt.submit", promptFrame["method"]!!.toString().trim('"'))

        // Complete the turn: the reply resolves as usual.
        gateway.serverSocket!!.send(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete",""" +
                """"session_id":"local-abc","payload":{"text":"Answer.","status":"completed"}}}""",
        )
        assertEquals("Answer.", replies.poll(5, TimeUnit.SECONDS)!!.text)
        socket.close()
    }

    @Test
    fun `a refused resume settles the submit as failed and no prompt leaves`() {
        val gateway = enqueueGateway()
        gateway.failNextResume = true
        val socket = newSocket()
        awaitReady(socket)

        val replies = LinkedBlockingQueue<HermesReply>()
        socket.submit("local-abc", "What changed?") { replies.add(it) }

        val reply = replies.poll(5, TimeUnit.SECONDS)!!
        assertTrue(reply.failed)
        assertTrue("no prompt should leave after a refused resume", reply.text.isNotBlank())
        assertTrue(gateway.submitFrames.poll(300, TimeUnit.MILLISECONDS) == null)
        socket.close()
    }

    @Test
    fun `second submit to an attached session skips a second resume`() {
        val gateway = enqueueGateway()
        val socket = newSocket()
        awaitReady(socket)

        val first = LinkedBlockingQueue<HermesReply>()
        socket.submit("local-abc", "first") { first.add(it) }
        gateway.submitFrames.poll(5, TimeUnit.SECONDS)!!
        gateway.serverSocket!!.send(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete",""" +
                """"session_id":"local-abc","payload":{"text":"first answer","status":"completed"}}}""",
        )
        first.poll(5, TimeUnit.SECONDS)!!

        val second = LinkedBlockingQueue<HermesReply>()
        socket.submit("local-abc", "second") { second.add(it) }
        gateway.submitFrames.poll(5, TimeUnit.SECONDS)!!
        gateway.serverSocket!!.send(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete",""" +
                """"session_id":"local-abc","payload":{"text":"second answer","status":"completed"}}}""",
        )
        second.poll(5, TimeUnit.SECONDS)!!

        assertEquals("only the first submit should attach", 1, gateway.resumeCount)
        socket.close()
    }

    @Test
    fun `createSession returns the newly created session id`() {
        val gateway = enqueueGateway()
        val socket = newSocket()
        awaitReady(socket)

        val created = LinkedBlockingQueue<String>()
        val failures = LinkedBlockingQueue<String>()
        socket.createSession(
            onCreated = { created.add(it) },
            onError = { failures.add(it) },
        )

        assertEquals("local-created-1", created.poll(5, TimeUnit.SECONDS)!!)
        socket.close()
    }
}
