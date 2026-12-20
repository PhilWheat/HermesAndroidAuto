package com.wheat.hermesauto.hermes

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Gateway health as reported by `GET /api/status`. */
data class GatewayStatus(
    val overall: String?,
    val gatewayRunning: Boolean,
    val profiles: List<String>,
)

class HermesAuthException(message: String) : Exception(message)

class HermesHttpException(val code: Int, message: String = "HTTP $code") : Exception(message)

@Serializable
private data class LoginRequestDto(
    val provider: String,
    val username: String,
    val password: String,
)

@Serializable
private data class LoginResponseDto(val ok: Boolean = false)

@Serializable
private data class StatusDto(
    val overall: String? = null,
    @SerialName("gateway_running") val gatewayRunning: Boolean = false,
    val profiles: List<String> = emptyList(),
)

@Serializable
private data class SessionDto(
    val id: String,
    val title: String? = null,
    val preview: String? = null,
    @SerialName("last_active") val lastActive: Double? = null,
    val source: String? = null,
    val archived: Boolean = false,
    @SerialName("auto_archived") val autoArchived: Int = 0,
    val hidden: Int = 0,
    val unread: Boolean = false,
    val pinned: Boolean = false,
    val model: String? = null,
    val profile: String? = null,
)

@Serializable
private data class SessionsResponseDto(
    val sessions: List<SessionDto> = emptyList(),
    val total: Long = 0,
)

@Serializable
private data class MessageRowDto(
    val id: Long? = null,
    val role: String? = null,
    val content: String? = null,
    val timestamp: Double? = null,
    val compacted: Int = 0,
    val active: Int = 1,
)

@Serializable
private data class MessagesResponseDto(
    @SerialName("session_id") val sessionId: String? = null,
    val messages: List<MessageRowDto> = emptyList(),
)

@Serializable
private data class WsTicketDto(
    val ticket: String,
    @SerialName("ttl_seconds") val ttlSeconds: Int? = null,
)

/** Simple in-memory cookie store; shared with the gateway WebSocket client. */
class InMemoryCookieJar : CookieJar {

    private val byHost = mutableMapOf<String, List<Cookie>>()

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val existing = byHost[url.host].orEmpty()
        val names = cookies.map { it.name }
        byHost[url.host] = existing.filter { it.name !in names } + cookies
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> =
        byHost[url.host].orEmpty().filter { it.matches(url) }
}

/**
 * REST client for the Hermes gateway Webapp: basic-auth login that keeps the
 * session cookie, session listing, and gateway status.
 */
class HermesClient(val config: HermesConfig, baseClient: OkHttpClient? = null) {

    val cookieJar = InMemoryCookieJar()

    val okHttp: OkHttpClient = (baseClient?.newBuilder() ?: OkHttpClient.Builder())
        .cookieJar(cookieJar)
        // WebSocket keepalive: detects half-open connections while driving
        // (Wi-Fi/cell handovers) instead of silently buffering into a dead socket.
        .pingInterval(30, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    private val base: String = config.baseUrl.trimEnd('/')

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /** Signs in with the configured basic-auth credentials, keeping the session cookie. */
    @Throws(IOException::class, HermesAuthException::class)
    fun login() {
        val body = json.encodeToString(
            LoginRequestDto(provider = "basic", username = config.username, password = config.password),
        )
        val request = Request.Builder()
            .url("$base/auth/password-login")
            .post(body.toRequestBody(jsonMediaType))
            .build()

        okHttp.newCall(request).execute().use { response ->
            if (response.code == 401 || response.code == 403) {
                throw HermesAuthException("Gateway rejected the credentials (HTTP ${response.code}).")
            }
            if (!response.isSuccessful) {
                throw HermesHttpException(response.code)
            }
            response.body.use { it?.string() }
        }
    }

    /**
     * Lists recent sessions. Transparently performs a single re-login when the
     * gateway answers 401 (the 12h access cookie may have expired).
     */
    @Throws(IOException::class, HermesAuthException::class, HermesHttpException::class)
    fun sessions(limit: Int = 20): List<SessionSummary> {
        var response = executeSessions(limit)
        if (response.code == 401) {
            login()
            response = executeSessions(limit)
        }
        if (!response.isSuccessful) throw HermesHttpException(response.code)

        val payload = response.body.use { it?.string() } ?: throw HermesHttpException(response.code)
        return json.decodeFromString<SessionsResponseDto>(payload).sessions.map { it.toSummary() }
    }

    /** Checks gateway health. */
    @Throws(IOException::class, HermesHttpException::class)
    fun status(): GatewayStatus {
        val request = Request.Builder().url("$base/api/status").get().build()
        okHttp.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HermesHttpException(response.code)
            val payload = response.body.use { it?.string() } ?: throw HermesHttpException(response.code)
            val dto = json.decodeFromString<StatusDto>(payload)
            return GatewayStatus(
                overall = dto.overall,
                gatewayRunning = dto.gatewayRunning,
                profiles = dto.profiles,
            )
        }
    }

    /**
     * Mints the single-use WebSocket upgrade ticket (gated mode): dial
     * `/api/ws?ticket=…` within 30 s. Re-login once on 401.
     */
    @Throws(IOException::class, HermesAuthException::class, HermesHttpException::class)
    fun wsTicket(): String {
        var response = executeWsTicket()
        if (response.code == 401) {
            response.close()
            login()
            response = executeWsTicket()
        }
        response.use {
            if (!it.isSuccessful) throw HermesHttpException(it.code)
            val payload = it.body.use { b -> b?.string() } ?: throw HermesHttpException(it.code)
            return json.decodeFromString<WsTicketDto>(payload).ticket
        }
    }

    private fun executeWsTicket(): okhttp3.Response {
        val request = Request.Builder()
            .url("$base/api/auth/ws-ticket")
            .post("{}".toRequestBody(jsonMediaType))
            .build()
        return okHttp.newCall(request).execute()
    }

    /** Recent transcript rows for a session: user/assistant only, oldest first. */
    @Throws(IOException::class, HermesAuthException::class, HermesHttpException::class)
    fun sessionMessages(sessionId: String, limit: Int? = null): SessionMessages {
        val request = Request.Builder()
            .url("$base/api/sessions/$sessionId/messages?inline_images=false")
            .get()
            .build()

        var response = okHttp.newCall(request).execute()
        if (response.code == 401) {
            response.close()
            login()
            response = okHttp.newCall(request).execute()
        }

        response.use {
            if (!it.isSuccessful) throw HermesHttpException(it.code)
            val payload = it.body.use { b -> b?.string() } ?: throw HermesHttpException(it.code)
            val dto = json.decodeFromString<MessagesResponseDto>(payload)

            val rows = dto.messages
                .filter { it.compacted == 0 }
                .filter { it.role == "user" || it.role == "assistant" }
                .mapNotNull { row ->
                    val body = cleanBody(row.content ?: "")
                    if (body.isEmpty()) return@mapNotNull null
                    ChatMessage(
                        role = if (row.role == "user") MessageRole.USER else MessageRole.ASSISTANT,
                        body = body,
                        receivedAtMs = ((row.timestamp ?: 0.0) * 1000).toLong(),
                    )
                }
                .sortedBy { it.receivedAtMs }

            return SessionMessages(
                sessionId = dto.sessionId ?: sessionId,
                messages = if (limit != null) rows.takeLast(limit) else rows,
            )
        }
    }

    /** Removes `[image]` placeholders and tidies spacing without touching newlines. */
    private fun cleanBody(raw: String): String =
        raw.replace("[image]", " ")
            .replace(Regex("[ \\t]{2,}"), " ")
            .trim()

    private fun executeSessions(limit: Int): okhttp3.Response {
        val request = Request.Builder()
            .url("$base/api/sessions?limit=$limit")
            .get()
            .build()
        return okHttp.newCall(request).execute()
    }

    private fun SessionDto.toSummary(): SessionSummary {
        val fallbackTitle = preview
            ?.replace('\n', ' ')
            ?.trim()
            ?.take(80)
            ?.takeIf { it.isNotEmpty() }
        return SessionSummary(
            id = id,
            title = title?.takeIf { it.isNotBlank() } ?: fallbackTitle ?: "Untitled session",
            preview = preview,
            lastActiveMs = ((lastActive ?: 0.0) * 1000).toLong(),
            unread = unread,
            pinned = pinned,
            model = model,
            source = source,
            archived = archived || autoArchived > 0,
            hidden = hidden != 0,
            profile = profile,
        )
    }
}
