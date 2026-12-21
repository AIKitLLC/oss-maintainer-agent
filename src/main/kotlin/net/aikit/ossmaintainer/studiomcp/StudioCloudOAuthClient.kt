/*
 * Copyright 2026 AI Kit LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.aikit.ossmaintainer.studiomcp

import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.Redactor
import tools.jackson.databind.json.JsonMapper
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64

class StudioCloudOAuthException(
    message: String,
    val errorCode: String? = null,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Ephemeral PKCE cloud verification session returned by `POST /oauth/cloud/start`.
 * Sensitive fields (`device_code`, `code_verifier`) stay encapsulated in `CharArray`s,
 * are never printed by [toString], and are zeroed by [wipe] / [close].
 */
class InMemoryPkceSession internal constructor(
    val studioOrigin: String,
    val clientId: String,
    val verificationUri: String,
    val expiresInSeconds: Long,
    val intervalSeconds: Int,
    val redirectUri: String? = null,
    val resource: String? = null,
    private val deviceCodeChars: CharArray,
    private val codeVerifierChars: CharArray,
) : AutoCloseable {
    @Volatile
    private var wiped: Boolean = false

    fun isWiped(): Boolean = wiped

    internal fun deviceCode(): String {
        check(!wiped) { "PKCE session has been wiped" }
        return String(deviceCodeChars)
    }

    internal fun codeVerifier(): String {
        check(!wiped) { "PKCE session has been wiped" }
        return String(codeVerifierChars)
    }

    fun wipe() {
        deviceCodeChars.fill('\u0000')
        codeVerifierChars.fill('\u0000')
        wiped = true
    }

    override fun close() = wipe()

    override fun toString(): String = "[REDACTED-PKCE-SESSION]"
}

/**
 * RAM-only OAuth bearer token backed by a wipeable [CharArray].
 * Never persisted to disk or emitted in logs / [toString].
 */
class InMemoryBearerToken(
    tokenChars: CharArray,
    val tokenType: String = "Bearer",
    val expiresInSeconds: Long? = null,
    val scope: String? = null,
) : AutoCloseable {
    private val rawChars: CharArray = tokenChars.copyOf()

    @Volatile
    private var wiped: Boolean = false

    fun isWiped(): Boolean = wiped

    internal fun <T> withAuthorizationHeader(block: (String) -> T): T {
        check(!wiped) { "Studio bearer token has been wiped" }
        val header = "$tokenType ${String(rawChars)}"
        return block(header)
    }

    fun wipe() {
        rawChars.fill('\u0000')
        wiped = true
    }

    override fun close() = wipe()

    override fun toString(): String = "[REDACTED-STUDIO-TOKEN]"
}

/**
 * Strict transport validator ensuring plain HTTP is permitted only for loopback hosts
 * (`127.0.0.1`, `localhost`, `::1`). Remote origins must use HTTPS.
 */
object StudioEndpointPolicy {
    fun validateOrigin(rawOrigin: String): URI {
        val uri = try {
            URI.create(rawOrigin.trim().removeSuffix("/"))
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid Studio origin URL: ${Redactor.excerpt(rawOrigin, 80)}", e)
        }
        val scheme = uri.scheme?.lowercase()
            ?: throw IllegalArgumentException("Studio origin must include scheme (https:// or loopback http://)")
        val host = uri.host?.lowercase()
            ?: throw IllegalArgumentException("Studio origin must include host")
        if (uri.rawUserInfo != null) {
            throw IllegalArgumentException("Studio origin must not contain embedded credentials")
        }
        if (uri.rawQuery != null || uri.rawFragment != null) {
            throw IllegalArgumentException("Studio origin must not contain query or fragment components")
        }
        when (scheme) {
            "https" -> Unit
            "http" -> require(isLoopbackHost(host)) {
                "Refusing insecure plain http:// to non-loopback host '$host'; use https://"
            }
            else -> throw IllegalArgumentException("Unsupported Studio origin scheme '$scheme'; expected https://")
        }
        return uri
    }

    fun validateEndpointUrl(rawUrl: String): URI {
        val uri = try {
            URI.create(rawUrl.trim())
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid MCP endpoint URL: ${Redactor.excerpt(rawUrl, 80)}", e)
        }
        val scheme = uri.scheme?.lowercase()
            ?: throw IllegalArgumentException("Endpoint URL must include scheme")
        val host = uri.host?.lowercase()
            ?: throw IllegalArgumentException("Endpoint URL must include host")
        if (uri.rawUserInfo != null) {
            throw IllegalArgumentException("Endpoint URL must not contain embedded credentials")
        }
        when (scheme) {
            "https" -> Unit
            "http" -> require(isLoopbackHost(host)) {
                "Refusing insecure plain http:// to non-loopback host '$host'; use https://"
            }
            else -> throw IllegalArgumentException("Unsupported endpoint URL scheme '$scheme'; expected https://")
        }
        return uri
    }

    fun isLoopbackHost(host: String): Boolean {
        val normalized = host.trim().lowercase().removePrefix("[").removeSuffix("]")
        if (normalized == "localhost" || normalized == "127.0.0.1" || normalized == "::1") {
            return true
        }
        return runCatching { InetAddress.getByName(normalized).isLoopbackAddress }.getOrDefault(false)
    }
}

data class PkcePair(
    val verifier: CharArray,
    val challenge: String,
    val method: String = "S256",
) : AutoCloseable {
    fun wipe() {
        verifier.fill('\u0000')
    }

    override fun close() = wipe()

    override fun toString(): String = "[REDACTED-PKCE-PAIR]"
}

/**
 * Non-Friction 1-Click Cloud OAuth client (`BP-M10`) matching `lumilink-be`:
 * - `POST <studioOrigin>/oauth/cloud/start`
 * - `GET <studioOrigin>/oauth/verify/<id>` (returned to user for 1-click browser consent)
 * - `POST <studioOrigin>/oauth/cloud/poll`
 */
class StudioCloudOAuthClient(
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build(),
    private val killSwitch: KillSwitch? = null,
    private val minPollIntervalSeconds: Int = DEFAULT_MIN_POLL_INTERVAL_SECONDS,
    private val maxPollAttempts: Int = DEFAULT_MAX_POLL_ATTEMPTS,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val requestTimeout: Duration = Duration.ofSeconds(15),
    private val secureRandom: SecureRandom = SecureRandom(),
) {
    private val mapper: JsonMapper = JsonMapper.builder().build()

    init {
        require(minPollIntervalSeconds >= 1) { "minPollIntervalSeconds must be >= 1" }
        require(maxPollAttempts >= 1) { "maxPollAttempts must be >= 1" }
    }

    fun generatePkcePair(): PkcePair {
        val verifierBytes = ByteArray(PKCE_VERIFIER_BYTES)
        secureRandom.nextBytes(verifierBytes)
        val verifierStr = Base64.getUrlEncoder().withoutPadding().encodeToString(verifierBytes)
        verifierBytes.fill(0)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifierStr.toByteArray(StandardCharsets.US_ASCII))
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        return PkcePair(verifier = verifierStr.toCharArray(), challenge = challenge)
    }

    fun startSession(
        studioOrigin: String,
        clientName: String = DEFAULT_CLIENT_NAME,
        scope: String = DEFAULT_SCOPE,
        resource: String? = null,
        redirectUri: String? = null,
    ): InMemoryPkceSession {
        val originUri = StudioEndpointPolicy.validateOrigin(studioOrigin)
        val normalizedOrigin = originUri.toString().removeSuffix("/")
        killSwitch?.check()

        val pkce = generatePkcePair()
        val bodyMap = linkedMapOf<String, Any?>(
            "code_challenge" to pkce.challenge,
            "code_challenge_method" to pkce.method,
            "client_name" to clientName.ifBlank { DEFAULT_CLIENT_NAME },
            "scope" to scope.ifBlank { DEFAULT_SCOPE },
        )
        if (!resource.isNullOrBlank()) bodyMap["resource"] = resource
        if (!redirectUri.isNullOrBlank()) bodyMap["redirect_uri"] = redirectUri

        val payload = mapper.writeValueAsString(bodyMap)
        val req = HttpRequest.newBuilder()
            .uri(URI.create("$normalizedOrigin$START_PATH"))
            .timeout(requestTimeout)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
            .build()

        var res: HttpResponse<String>? = null
        for (attempt in 0..START_503_RETRY_DELAYS_MS.size) {
            killSwitch?.check()
            res = try {
                httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            } catch (e: Exception) {
                pkce.wipe()
                throw StudioCloudOAuthException(
                    "Cloud OAuth start request failed: ${Redactor.excerpt(e.message ?: e.javaClass.simpleName, 160)}",
                    cause = e,
                )
            }
            if (res.statusCode() == 503 && attempt < START_503_RETRY_DELAYS_MS.size) {
                sleeper(START_503_RETRY_DELAYS_MS[attempt])
                continue
            }
            break
        }
        val finalRes = checkNotNull(res)

        if (finalRes.statusCode() !in 200..299) {
            pkce.wipe()
            val (code, desc) = parseOAuthError(finalRes.body())
            throw StudioCloudOAuthException(
                "Cloud OAuth start failed (HTTP ${finalRes.statusCode()}, error=${code ?: "unknown"}): ${Redactor.excerpt(desc, 160)}",
                errorCode = code,
            )
        }

        val json = try {
            mapper.readTree(finalRes.body())
        } catch (e: Exception) {
            pkce.wipe()
            throw StudioCloudOAuthException("Cloud OAuth start returned invalid JSON", cause = e)
        }

        val deviceCode = json.path("device_code").asString("").trim()
        val verificationUri = json.path("verification_uri_complete").asString("").trim()
            .ifEmpty { json.path("verification_uri").asString("").trim() }
        val clientId = json.path("client_id").asString("").trim()
        val expiresIn = json.path("expires_in").asLong(600L).coerceAtLeast(1L)
        val interval = json.path("interval").asInt(minPollIntervalSeconds).coerceAtLeast(1)
        val resolvedRedirect = json.path("redirect_uri").asString("").takeIf { it.isNotBlank() }

        if (deviceCode.isEmpty() || verificationUri.isEmpty()) {
            pkce.wipe()
            throw StudioCloudOAuthException("Cloud OAuth start response missing device_code or verification_uri")
        }

        return InMemoryPkceSession(
            studioOrigin = normalizedOrigin,
            clientId = clientId,
            verificationUri = verificationUri,
            expiresInSeconds = expiresIn,
            intervalSeconds = interval,
            redirectUri = resolvedRedirect,
            resource = resource,
            deviceCodeChars = deviceCode.toCharArray(),
            codeVerifierChars = pkce.verifier.copyOf(),
        ).also { pkce.wipe() }
    }

    fun pollForToken(session: InMemoryPkceSession): InMemoryBearerToken {
        val baseIntervalSeconds = maxOf(session.intervalSeconds, minPollIntervalSeconds)
        try {
            for (attempt in 1..maxPollAttempts) {
                killSwitch?.check()
                val reqBody = mapper.writeValueAsString(
                    linkedMapOf(
                        "device_code" to session.deviceCode(),
                        "code_verifier" to session.codeVerifier(),
                    ),
                )
                val req = HttpRequest.newBuilder()
                    .uri(URI.create("${session.studioOrigin}$POLL_PATH"))
                    .timeout(requestTimeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(reqBody, StandardCharsets.UTF_8))
                    .build()

                val res = try {
                    httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                } catch (e: Exception) {
                    throw StudioCloudOAuthException(
                        "Cloud OAuth poll request failed: ${Redactor.excerpt(e.message ?: e.javaClass.simpleName, 160)}",
                        cause = e,
                    )
                }

                when (res.statusCode()) {
                    200 -> {
                        val json = try {
                            mapper.readTree(res.body())
                        } catch (e: Exception) {
                            throw StudioCloudOAuthException("Cloud OAuth poll returned invalid JSON", cause = e)
                        }
                        val accessToken = json.path("access_token").asString("").trim()
                        if (accessToken.isEmpty()) {
                            throw StudioCloudOAuthException("Cloud OAuth poll 200 response missing access_token")
                        }
                        val tokenType = json.path("token_type").asString("Bearer").ifBlank { "Bearer" }
                        val expiresIn = if (json.has("expires_in") && !json.path("expires_in").isNull) {
                            json.path("expires_in").asLong()
                        } else {
                            null
                        }
                        val scope = if (json.has("scope") && !json.path("scope").isNull) {
                            json.path("scope").asString("").takeIf { it.isNotBlank() }
                        } else {
                            null
                        }
                        return InMemoryBearerToken(
                            tokenChars = accessToken.toCharArray(),
                            tokenType = tokenType,
                            expiresInSeconds = expiresIn,
                            scope = scope,
                        )
                    }

                    429 -> {
                        val retryAfterSeconds = parseRetryAfterSeconds(
                            res.headers().firstValue("Retry-After").orElse(null),
                            fallback = baseIntervalSeconds,
                        )
                        if (attempt == maxPollAttempts) {
                            throw StudioCloudOAuthException(
                                "Cloud OAuth poll rate-limited after $attempt attempts",
                                errorCode = "slow_down",
                            )
                        }
                        sleeper(retryAfterSeconds * 1000L)
                    }

                    else -> {
                        val (errorCode, desc) = parseOAuthError(res.body())
                        if (errorCode == "authorization_pending") {
                            if (attempt == maxPollAttempts) {
                                throw StudioCloudOAuthException(
                                    "Cloud OAuth timed out waiting for user approval after $attempt attempts",
                                    errorCode = "expired_token",
                                )
                            }
                            sleeper(baseIntervalSeconds * 1000L)
                        } else {
                            throw StudioCloudOAuthException(
                                "Cloud OAuth poll failed closed (HTTP ${res.statusCode()}, error=${errorCode ?: "unknown"}): ${Redactor.excerpt(desc, 160)}",
                                errorCode = errorCode ?: "oauth_failed",
                            )
                        }
                    }
                }
            }
            throw StudioCloudOAuthException("Cloud OAuth poll exhausted max attempts", errorCode = "expired_token")
        } finally {
            session.wipe()
        }
    }

    private fun parseOAuthError(body: String): Pair<String?, String> {
        return try {
            val node = mapper.readTree(body)
            val err = node.path("error").asString("").takeIf { it.isNotBlank() }
            val desc = node.path("error_description").asString("")
                .ifBlank { node.path("message").asString(body) }
            err to desc
        } catch (_: Exception) {
            null to body
        }
    }

    private fun parseRetryAfterSeconds(raw: String?, fallback: Int): Long {
        val parsed = raw?.trim()?.toLongOrNull()
        return when {
            parsed == null || parsed <= 0L -> fallback.toLong()
            else -> maxOf(parsed, 1L).coerceAtMost(MAX_RETRY_AFTER_SECONDS)
        }
    }

    companion object {
        const val START_PATH = "/oauth/cloud/start"
        const val POLL_PATH = "/oauth/cloud/poll"
        const val DEFAULT_CLIENT_NAME = "oss-maintainer-agent"
        const val DEFAULT_SCOPE = "mcp"
        const val PKCE_VERIFIER_BYTES = 64
        const val DEFAULT_MIN_POLL_INTERVAL_SECONDS = 5
        const val DEFAULT_MAX_POLL_ATTEMPTS = 120
        private const val MAX_RETRY_AFTER_SECONDS = 120L
        private val START_503_RETRY_DELAYS_MS = longArrayOf(1500L, 3000L)
    }
}
