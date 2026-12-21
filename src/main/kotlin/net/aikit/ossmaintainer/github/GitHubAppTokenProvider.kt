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
package net.aikit.ossmaintainer.github

import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.OutboundKind
import net.aikit.ossmaintainer.guard.Redactor
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.RSAPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

class GitHubAppAuthException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Zero-dependency GitHub App authentication provider using JDK 21 RSA (`SHA256withRSA`).
 *
 * Security properties:
 * - Signs short-lived RS256 App JWTs (`exp <= 9m`, clock-skew `iat - 60s`).
 * - Exchanges App JWTs for ephemeral 1-hour installation access tokens (`ghs_...`)
 *   explicitly **downscoped** to the minimum repository list and permission set required
 *   for each operation (`issues:write` on `AGENT_REPO` only for status publishing; read-only
 *   permissions for triage/CI reads; `contents:write` + `pull_requests:write` on `FORK` only
 *   for CP3 fork PRs).
 * - Supports both PKCS#8 (`BEGIN PRIVATE KEY`) and GitHub's default PKCS#1
 *   (`BEGIN RSA PRIVATE KEY`) PEM formats, as well as base64-encoded PEM strings.
 * - Never logs private keys, JWTs, or installation tokens; every HTTP call passes [OutboundGate].
 */
class GitHubAppTokenProvider(
    private val appId: String,
    private val installationId: String,
    privateKeyPem: String,
    private val gate: OutboundGate,
    private val baseUrl: String = GitHubRestReadPort.DEFAULT_BASE_URL,
    private val clock: Clock = Clock.systemUTC(),
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
    private val requestTimeout: Duration = Duration.ofSeconds(15),
    private val sleepFn: (Long) -> Unit = Thread::sleep,
) {
    private val mapper: JsonMapper = JsonMapper.builder().build()
    private val normalizedBaseUrl: String = baseUrl.trimEnd('/')
    private val privateKey: RSAPrivateKey
    private val tokenCache = HashMap<TokenScope, CachedToken>()

    private data class TokenScope(
        val repositories: List<String>,
        val permissions: Map<String, String>,
    )

    private data class CachedToken(
        val token: String,
        val expiresAt: Instant,
    )

    init {
        require(APP_ID_PATTERN.matches(appId)) { "Invalid GitHub App ID format" }
        require(INSTALLATION_ID_PATTERN.matches(installationId)) { "Invalid GitHub App installation ID" }
        val uri = URI.create(normalizedBaseUrl)
        require(uri.scheme == "https" || uri.scheme == "http") { "baseUrl must use http or https scheme" }
        privateKey = parseRsaPrivateKey(privateKeyPem)
    }

    /** Ephemeral read-only installation token (raises GitHub API limit from 60/hr to 5,000/hr). */
    fun tokenForRead(): String = getOrMintToken(
        TokenScope(
            repositories = emptyList(),
            permissions = READ_ONLY_PERMISSIONS,
        ),
    )

    /** Ephemeral installation token downscoped strictly to `issues:write` on [target] (`AGENT_REPO`). */
    fun tokenForStatusIssue(target: RepoRef): String = getOrMintToken(
        TokenScope(
            repositories = listOf(target.name),
            permissions = STATUS_ISSUE_PERMISSIONS,
        ),
    )

    /** Ephemeral installation token downscoped strictly to `contents:write` on [target] (`AGENT_REPO` state branch). */
    fun tokenForStateBranch(target: RepoRef): String = getOrMintToken(
        TokenScope(
            repositories = listOf(target.name),
            permissions = STATE_BRANCH_PERMISSIONS,
        ),
    )

    /** Ephemeral installation token downscoped strictly to branch + PR creation on [target] (`FORK`). */
    fun tokenForForkPr(target: RepoRef): String = getOrMintToken(
        TokenScope(
            repositories = listOf(target.name),
            permissions = FORK_PR_PERMISSIONS,
        ),
    )

    /**
     * Read-only least-privilege audit of the GitHub App installation (`GET /app/installations/{id}`).
     * Returns `"selected"` or `"all"` (or `null` if unavailable) without ever mutating state.
     */
    fun inspectInstallationScope(): String? {
        val uri = URI.create("$normalizedBaseUrl/app/installations/$installationId")
        return gate.call(OutboundKind.GITHUB) {
            val jwt = createAppJwt()
            val request = HttpRequest.newBuilder(uri)
                .GET()
                .timeout(requestTimeout)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", GitHubRestReadPort.API_VERSION)
                .header("User-Agent", GitHubRestReadPort.USER_AGENT)
                .header("Authorization", "Bearer $jwt")
                .build()
            val response = try {
                httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            } catch (_: Exception) {
                return@call null
            }
            if (response.statusCode() !in 200..299) return@call null
            try {
                mapper.readTree(response.body())
                    .path("repository_selection")
                    .asString("")
                    .trim()
                    .lowercase()
                    .takeIf { it.isNotEmpty() }
            } catch (_: Exception) {
                null
            }
        }
    }

    @Synchronized
    private fun getOrMintToken(scope: TokenScope): String {
        val now = clock.instant()
        val cached = tokenCache[scope]
        if (cached != null && now.plus(REFRESH_BUFFER).isBefore(cached.expiresAt)) {
            return cached.token
        }
        val minted = mintInstallationToken(scope)
        tokenCache[scope] = minted
        return minted.token
    }

    internal fun createAppJwt(): String {
        val nowSeconds = clock.instant().epochSecond
        val headerJson = """{"alg":"RS256","typ":"JWT"}"""
        val payloadJson = """{"iat":${nowSeconds - 60},"exp":${nowSeconds + JWT_LIFETIME_SECONDS},"iss":"$appId"}"""
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val signingInput =
            encoder.encodeToString(headerJson.toByteArray(StandardCharsets.UTF_8)) + "." +
                encoder.encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(privateKey)
            update(signingInput.toByteArray(StandardCharsets.UTF_8))
        }.sign()
        return "$signingInput.${encoder.encodeToString(signature)}"
    }

    private fun mintInstallationToken(scope: TokenScope): CachedToken {
        val uri = URI.create("$normalizedBaseUrl/app/installations/$installationId/access_tokens")
        val payload = linkedMapOf<String, Any>("permissions" to scope.permissions)
        if (scope.repositories.isNotEmpty()) {
            payload["repositories"] = scope.repositories
        }
        val bodyBytes = mapper.writeValueAsString(payload).toByteArray(StandardCharsets.UTF_8)

        return gate.call(OutboundKind.GITHUB) {
            val jwt = createAppJwt()
            val request = HttpRequest.newBuilder(uri)
                .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes))
                .timeout(requestTimeout)
                .header("Accept", "application/vnd.github+json")
                .header("Content-Type", "application/json")
                .header("X-GitHub-Api-Version", GitHubRestReadPort.API_VERSION)
                .header("User-Agent", GitHubRestReadPort.USER_AGENT)
                .header("Authorization", "Bearer $jwt")
                .build()

            val response = try {
                sendWithTransient5xxRetry(
                    statusOf = { it.statusCode() },
                    sleepFn = sleepFn,
                ) {
                    httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                }
            } catch (e: Exception) {
                throw GitHubAppAuthException(
                    "GitHub App token exchange failed: ${Redactor.redact(e.message ?: e.javaClass.simpleName)}",
                    e,
                )
            }
            if (response.statusCode() !in 200..299) {
                throw GitHubAppAuthException(
                    "GitHub App token exchange returned HTTP ${response.statusCode()}: ${Redactor.excerpt(response.body(), 160)}",
                )
            }
            val root = try {
                mapper.readTree(response.body())
            } catch (e: Exception) {
                throw GitHubAppAuthException("Invalid JSON from GitHub App token exchange", e)
            }
            val token = root.path("token").asString("").takeIf { it.isNotBlank() }
                ?: throw GitHubAppAuthException("GitHub App token exchange response missing token")
            val expiresAtRaw = root.path("expires_at").asString("")
            val expiresAt = try {
                if (expiresAtRaw.isNotBlank()) Instant.parse(expiresAtRaw) else clock.instant().plus(Duration.ofMinutes(55))
            } catch (_: Exception) {
                clock.instant().plus(Duration.ofMinutes(55))
            }
            CachedToken(token = token, expiresAt = expiresAt)
        }
    }

    companion object {
        const val APP_ID_ENV = "OSM_GITHUB_APP_ID"
        const val INSTALLATION_ID_ENV = "OSM_GITHUB_APP_INSTALLATION_ID"
        const val PRIVATE_KEY_ENV = "OSM_GITHUB_APP_PRIVATE_KEY"

        private const val JWT_LIFETIME_SECONDS = 540L // 9 minutes (GitHub max is 10m)
        private val REFRESH_BUFFER: Duration = Duration.ofMinutes(5)
        private val APP_ID_PATTERN = Regex("^[A-Za-z0-9._-]{1,64}$")
        private val INSTALLATION_ID_PATTERN = Regex("^[0-9]{1,20}$")

        private val READ_ONLY_PERMISSIONS = linkedMapOf(
            "metadata" to "read",
            "issues" to "read",
            "pull_requests" to "read",
            "actions" to "read",
            "contents" to "read",
        )
        private val STATUS_ISSUE_PERMISSIONS = linkedMapOf(
            "metadata" to "read",
            "issues" to "write",
        )
        private val STATE_BRANCH_PERMISSIONS = linkedMapOf(
            "metadata" to "read",
            "contents" to "write",
        )
        private val FORK_PR_PERMISSIONS = linkedMapOf(
            "metadata" to "read",
            "contents" to "write",
            "pull_requests" to "write",
        )

        // RFC 5208 AlgorithmIdentifier for rsaEncryption (1.2.840.113549.1.1.1) + NULL params
        private val RSA_ALGORITHM_ID = byteArrayOf(
            0x30, 0x0d,
            0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01,
            0x05, 0x00,
        )

        /**
         * Builds a [GitHubAppTokenProvider] from environment variables if configured.
         * Returns `null` when none of the three `OSM_GITHUB_APP_*` variables are set.
         * Fails closed with [GitHubAppAuthException] if only a partial subset is set.
         */
        fun fromEnv(
            gate: OutboundGate,
            env: (String) -> String? = System::getenv,
            baseUrl: String = GitHubRestReadPort.DEFAULT_BASE_URL,
            clock: Clock = Clock.systemUTC(),
            httpClient: HttpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build(),
        ): GitHubAppTokenProvider? {
            val appId = env(APP_ID_ENV)?.trim()?.takeIf { it.isNotEmpty() }
            val installationId = env(INSTALLATION_ID_ENV)?.trim()?.takeIf { it.isNotEmpty() }
            val privateKey = env(PRIVATE_KEY_ENV)?.trim()?.takeIf { it.isNotEmpty() }
            if (appId == null && installationId == null && privateKey == null) {
                return null
            }
            if (appId == null || installationId == null || privateKey == null) {
                throw GitHubAppAuthException(
                    "Incomplete GitHub App configuration: $APP_ID_ENV, $INSTALLATION_ID_ENV, and $PRIVATE_KEY_ENV must all be set together",
                )
            }
            return GitHubAppTokenProvider(
                appId = appId,
                installationId = installationId,
                privateKeyPem = privateKey,
                gate = gate,
                baseUrl = baseUrl,
                clock = clock,
                httpClient = httpClient,
            )
        }

        internal fun parseRsaPrivateKey(rawInput: String): RSAPrivateKey {
            val normalized = normalizePemInput(rawInput)
            val isPkcs1 = normalized.contains("BEGIN RSA PRIVATE KEY")
            val isPkcs8 = normalized.contains("BEGIN PRIVATE KEY")
            if (!isPkcs1 && !isPkcs8) {
                throw GitHubAppAuthException("Unsupported private key format; expected PKCS#1 or PKCS#8 PEM")
            }
            val base64Body = normalized
                .replace(Regex("-----BEGIN [A-Z ]+-----"), "")
                .replace(Regex("-----END [A-Z ]+-----"), "")
                .replace(Regex("\\s+"), "")
            val derBytes = try {
                Base64.getDecoder().decode(base64Body)
            } catch (e: Exception) {
                throw GitHubAppAuthException("Invalid base64 encoding in GitHub App private key", e)
            }
            val pkcs8Bytes = if (isPkcs1) wrapPkcs1InPkcs8(derBytes) else derBytes
            return try {
                KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8Bytes)) as RSAPrivateKey
            } catch (e: Exception) {
                throw GitHubAppAuthException("Failed to parse RSA private key for GitHub App", e)
            }
        }

        private fun normalizePemInput(raw: String): String {
            val unescaped = raw.trim().replace("\\n", "\n")
            if (unescaped.contains("-----BEGIN ")) return unescaped
            return try {
                val decoded = String(Base64.getDecoder().decode(unescaped.replace(Regex("\\s+"), "")), StandardCharsets.UTF_8)
                if (decoded.contains("-----BEGIN ")) decoded else unescaped
            } catch (_: Exception) {
                unescaped
            }
        }

        internal fun wrapPkcs1InPkcs8(pkcs1Bytes: ByteArray): ByteArray {
            val octetString = ByteArrayOutputStream().apply {
                write(0x04)
                write(encodeDerLength(pkcs1Bytes.size))
                write(pkcs1Bytes)
            }.toByteArray()

            val inner = ByteArrayOutputStream().apply {
                write(byteArrayOf(0x02, 0x01, 0x00)) // version = 0
                write(RSA_ALGORITHM_ID)
                write(octetString)
            }.toByteArray()

            return ByteArrayOutputStream().apply {
                write(0x30)
                write(encodeDerLength(inner.size))
                write(inner)
            }.toByteArray()
        }

        private fun encodeDerLength(length: Int): ByteArray = when {
            length < 0x80 -> byteArrayOf(length.toByte())
            length < 0x100 -> byteArrayOf(0x81.toByte(), length.toByte())
            length < 0x10000 -> byteArrayOf(0x82.toByte(), (length shr 8).toByte(), length.toByte())
            else -> byteArrayOf(0x83.toByte(), (length shr 16).toByte(), (length shr 8).toByte(), length.toByte())
        }
    }
}
