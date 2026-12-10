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
package net.aikit.ossmaintainer

import com.sun.net.httpserver.HttpServer
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.domain.UpstreamItem
import net.aikit.ossmaintainer.domain.UpstreamTriageRequest
import net.aikit.ossmaintainer.github.GitHubAppAuthException
import net.aikit.ossmaintainer.github.GitHubAppTokenProvider
import net.aikit.ossmaintainer.github.GitHubReadPort
import net.aikit.ossmaintainer.github.GitHubRestReadPort
import net.aikit.ossmaintainer.github.GitHubStatusIssuePublisher
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.Redactor
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.triage.UpstreamTriageAgent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class GitHubAppTokenProviderTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private lateinit var keyPair: KeyPair
    private val mapper = JsonMapper.builder().build()
    private val fixedNow = Instant.parse("2026-12-07T20:00:00Z")
    private val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })

    @BeforeEach
    fun setUp() {
        keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `supports PKCS8, PKCS1 (GitHub default), and base64-encoded PEM keys and verifies RS256 JWT`() {
        val pkcs8Pem = toPem("PRIVATE KEY", keyPair.private.encoded)
        val pkcs1Der = extractPkcs1FromPkcs8(keyPair.private.encoded)
        val pkcs1Pem = toPem("RSA PRIVATE KEY", pkcs1Der)
        val base64Pkcs1 = Base64.getEncoder().encodeToString(pkcs1Pem.toByteArray(StandardCharsets.UTF_8))

        val gate = OutboundGate.from(OssMaintainerSettings(), off, Clock.fixed(fixedNow, ZoneOffset.UTC))

        for (pem in listOf(pkcs8Pem, pkcs1Pem, base64Pkcs1)) {
            val provider = GitHubAppTokenProvider(
                appId = "123456",
                installationId = "987654321",
                privateKeyPem = pem,
                gate = gate,
                baseUrl = baseUrl,
                clock = Clock.fixed(fixedNow, ZoneOffset.UTC),
            )
            val jwt = provider.createAppJwt()
            val parts = jwt.split(".")
            assertEquals(3, parts.size)

            val payload = mapper.readTree(Base64.getUrlDecoder().decode(parts[1]))
            assertEquals("123456", payload.path("iss").asString())
            assertEquals(fixedNow.epochSecond - 60, payload.path("iat").asLong())
            assertEquals(fixedNow.epochSecond + 540, payload.path("exp").asLong())

            val verifier = Signature.getInstance("SHA256withRSA").apply {
                initVerify(keyPair.public)
                update("${parts[0]}.${parts[1]}".toByteArray(StandardCharsets.UTF_8))
            }
            assertTrue(verifier.verify(Base64.getUrlDecoder().decode(parts[2])))
        }
    }

    @Test
    fun `exchanges JWT for downscoped installation tokens, caches until refresh window, and wires into publisher & reader`() {
        val exchangeCalls = AtomicInteger(0)
        val lastAuthHeader = AtomicReference<String>()
        val lastRequestBody = AtomicReference<String>()
        val lastIssueAuthHeader = AtomicReference<String>()
        val currentNow = AtomicReference(fixedNow)
        val mutableClock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = currentNow.get()
        }

        server.createContext("/app/installations/987654321/access_tokens") { ex ->
            val count = exchangeCalls.incrementAndGet()
            lastAuthHeader.set(ex.requestHeaders.getFirst("Authorization"))
            lastRequestBody.set(ex.requestBody.readBytes().toString(StandardCharsets.UTF_8))
            val expires = currentNow.get().plusSeconds(3600)
            val body = """{"token":"ghs_ephemeralToken00000000000000000$count","expires_at":"$expires"}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(201, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/repos/AIKitLLC/oss-maintainer-agent/issues/13") { ex ->
            lastIssueAuthHeader.set(ex.requestHeaders.getFirst("Authorization"))
            val body = """{"id":13}""".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/repos/embabel/embabel-agent/issues") { ex ->
            lastIssueAuthHeader.set(ex.requestHeaders.getFirst("Authorization"))
            val body = "[]".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val liveSettings = OssMaintainerSettings(dryRun = false, maxRequestsPerMinute = 30)
        val gate = OutboundGate.from(liveSettings, off, mutableClock)
        val provider = GitHubAppTokenProvider(
            appId = "123456",
            installationId = "987654321",
            privateKeyPem = toPem("PRIVATE KEY", keyPair.private.encoded),
            gate = gate,
            baseUrl = baseUrl,
            clock = mutableClock,
        )

        // Status publisher gets strictly downscoped oss-maintainer-agent + issues:write token
        val publisher = GitHubStatusIssuePublisher(
            writeGuard = WriteGuard(liveSettings, off),
            gate = gate,
            baseUrl = baseUrl,
            env = { null },
            tokenProvider = { target -> provider.tokenForStatusIssue(target) },
        )
        publisher.updateStatusIssue(RepoRef.AGENT_REPO, 13, "hello")
        assertEquals(1, exchangeCalls.get())
        assertTrue(lastAuthHeader.get().startsWith("Bearer eyJ"))
        val reqJson = mapper.readTree(lastRequestBody.get())
        assertEquals("oss-maintainer-agent", reqJson.path("repositories").get(0).asString())
        assertEquals("write", reqJson.path("permissions").path("issues").asString())
        assertEquals("read", reqJson.path("permissions").path("metadata").asString())
        assertEquals("Bearer ghs_ephemeralToken000000000000000001", lastIssueAuthHeader.get())

        // Second call within cache window reuses cached token (0 extra exchanges)
        publisher.updateStatusIssue(RepoRef.AGENT_REPO, 13, "hello again")
        assertEquals(1, exchangeCalls.get())

        // Advance past refresh buffer (56m > 55m) -> refreshes token
        currentNow.set(fixedNow.plusSeconds(56 * 60))
        publisher.updateStatusIssue(RepoRef.AGENT_REPO, 13, "refreshed")
        assertEquals(2, exchangeCalls.get())
        assertEquals("Bearer ghs_ephemeralToken000000000000000002", lastIssueAuthHeader.get())

        // Read port gets separate read-only installation token (no write permissions)
        val reader = GitHubRestReadPort(
            baseUrl = baseUrl,
            env = { null },
            clock = mutableClock,
            tokenProvider = { provider.tokenForRead() },
        )
        reader.openItems(RepoRef.UPSTREAM, 10)
        assertEquals(3, exchangeCalls.get())
        val readReqJson = mapper.readTree(lastRequestBody.get())
        assertEquals("read", readReqJson.path("permissions").path("issues").asString())
        assertEquals("read", readReqJson.path("permissions").path("contents").asString())
        assertTrue(readReqJson.path("repositories").isMissingNode)
        assertEquals("Bearer ghs_ephemeralToken000000000000000003", lastIssueAuthHeader.get())

        // State branch token is strictly downscoped to contents:write + metadata:read on AGENT_REPO only
        val stateToken = provider.tokenForStateBranch(RepoRef.AGENT_REPO)
        assertEquals("ghs_ephemeralToken000000000000000004", stateToken)
        assertEquals(4, exchangeCalls.get())
        val stateReqJson = mapper.readTree(lastRequestBody.get())
        assertEquals("oss-maintainer-agent", stateReqJson.path("repositories").get(0).asString())
        assertEquals("write", stateReqJson.path("permissions").path("contents").asString())
        assertEquals("read", stateReqJson.path("permissions").path("metadata").asString())
        assertTrue(stateReqJson.path("permissions").path("issues").isMissingNode)
    }

    @Test
    fun `fromEnv returns null when unset and fails closed when partially configured`() {
        val gate = OutboundGate.from(OssMaintainerSettings(), off, Clock.fixed(fixedNow, ZoneOffset.UTC))
        assertNull(GitHubAppTokenProvider.fromEnv(gate = gate, env = { null }))
        assertThrows<GitHubAppAuthException> {
            GitHubAppTokenProvider.fromEnv(
                gate = gate,
                env = { if (it == GitHubAppTokenProvider.APP_ID_ENV) "123456" else null },
            )
        }
    }

    @Test
    fun `Redactor strips RSA PEM private keys and JWTs`() {
        val pem = toPem("RSA PRIVATE KEY", extractPkcs1FromPkcs8(keyPair.private.encoded))
        val redactedPem = Redactor.redact("leak:\n$pem\ndone")
        assertFalse(redactedPem.contains("PRIVATE KEY"))
        assertTrue(redactedPem.contains("[REDACTED]"))

        val jwt = "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.eyJpYXQiOjE3MDAwMDAwMDAsImlzcyI6IjEyMyJ9.signaturePart1234567890"
        val redactedJwt = Redactor.redact("token=$jwt")
        assertFalse(redactedJwt.contains("eyJhbGci"))
        assertTrue(redactedJwt.contains("[REDACTED]"))
    }

    @Test
    fun `UpstreamTriageAgent honors request limit above 25 instead of truncating`() {
        val items = (1..60).map { i ->
            UpstreamItem(
                number = i,
                title = "Crash on request $i",
                body = "repro",
                labels = setOf("bug"),
                isPullRequest = false,
                updatedAt = fixedNow,
                url = "https://github.com/embabel/embabel-agent/issues/$i",
            )
        }
        val fakePort = object : GitHubReadPort {
            override fun openItems(repo: RepoRef, limit: Int): List<UpstreamItem> = items.take(limit)
            override fun compare(fork: RepoRef, upstream: RepoRef) = error("unused")
        }
        val agent = UpstreamTriageAgent(
            github = fakePort,
            settings = OssMaintainerSettings(dryRun = true),
            killSwitch = off,
            clock = Clock.fixed(fixedNow, ZoneOffset.UTC),
        )
        val backlog = agent.readBacklog(UpstreamTriageRequest(RepoRef.UPSTREAM, limit = 100))
        val ranking = agent.rank(backlog)
        assertEquals(60, ranking.items.size)
    }

    private fun toPem(label: String, der: ByteArray): String {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray(StandardCharsets.US_ASCII)).encodeToString(der)
        return "-----BEGIN $label-----\n$b64\n-----END $label-----"
    }

    /** Extracts the inner PKCS#1 RSAPrivateKey OCTET STRING from JDK's PKCS#8 PrivateKeyInfo DER. */
    private fun extractPkcs1FromPkcs8(pkcs8: ByteArray): ByteArray {
        var pos = 0
        require(pkcs8[pos++] == 0x30.toByte())
        pos += derLengthSize(pkcs8, pos)
        // version INTEGER 0
        require(pkcs8[pos++] == 0x02.toByte())
        val verLen = derLength(pkcs8, pos)
        pos += derLengthSize(pkcs8, pos) + verLen
        // AlgorithmIdentifier SEQUENCE
        require(pkcs8[pos++] == 0x30.toByte())
        val algLen = derLength(pkcs8, pos)
        pos += derLengthSize(pkcs8, pos) + algLen
        // privateKey OCTET STRING
        require(pkcs8[pos++] == 0x04.toByte())
        val keyLen = derLength(pkcs8, pos)
        pos += derLengthSize(pkcs8, pos)
        return pkcs8.copyOfRange(pos, pos + keyLen)
    }

    private fun derLengthSize(bytes: ByteArray, offset: Int): Int {
        val first = bytes[offset].toInt() and 0xFF
        return if (first < 0x80) 1 else 1 + (first and 0x7F)
    }

    private fun derLength(bytes: ByteArray, offset: Int): Int {
        val first = bytes[offset].toInt() and 0xFF
        if (first < 0x80) return first
        val count = first and 0x7F
        var value = 0
        for (i in 1..count) {
            value = (value shl 8) or (bytes[offset + i].toInt() and 0xFF)
        }
        return value
    }
}
