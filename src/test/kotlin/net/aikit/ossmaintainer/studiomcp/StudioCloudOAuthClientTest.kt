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

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class StudioCloudOAuthClientTest {

    private val mapper = JsonMapper.builder().build()

    @Test
    fun `PKCE pair uses 64-byte cryptographic verifier and valid S256 challenge`() {
        val client = StudioCloudOAuthClient()
        val pair = client.generatePkcePair()
        try {
            val verifier = String(pair.verifier)
            assertEquals(86, verifier.length)
            val expectedChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.US_ASCII)),
            )
            assertEquals(expectedChallenge, pair.challenge)
            assertEquals("S256", pair.method)
            assertTrue(Regex("^[A-Za-z0-9_-]{43,128}$").matches(pair.challenge))
            assertEquals("[REDACTED-PKCE-PAIR]", pair.toString())
        } finally {
            pair.wipe()
        }
        assertTrue(pair.verifier.all { it == '\u0000' })
    }

    @Test
    fun `refuses plain http to non-loopback host`() {
        val client = StudioCloudOAuthClient()
        assertThrows(IllegalArgumentException::class.java) {
            client.startSession("http://studio-api.ai-kit.net")
        }
    }

    @Test
    fun `start and poll honor pending, 429 retry-after, minimum 5s interval, and wipe memory`() {
        val pollCount = AtomicInteger(0)
        val syntheticDevice = "dev_" + "code".repeat(4)
        val syntheticAccess = "acc_" + "val".repeat(6)
        var capturedChallenge = ""
        var capturedVerifier = ""

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/oauth/cloud/start") { ex ->
            val req = mapper.readTree(ex.requestBody.readAllBytes())
            capturedChallenge = req.path("code_challenge").asString("")
            assertEquals("S256", req.path("code_challenge_method").asString(""))
            val resp = mapper.writeValueAsBytes(
                mapOf(
                    "client_id" to "cli-test-1",
                    "device_code" to syntheticDevice,
                    "verification_uri" to "http://127.0.0.1:${server.address.port}/oauth/verify/v1",
                    "verification_uri_complete" to "http://127.0.0.1:${server.address.port}/oauth/verify/v1",
                    "expires_in" to 600,
                    "interval" to 2, // Server suggests 2s; client must enforce >= 5s!
                ),
            )
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(201, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/oauth/cloud/poll") { ex ->
            val req = mapper.readTree(ex.requestBody.readAllBytes())
            assertEquals(syntheticDevice, req.path("device_code").asString(""))
            capturedVerifier = req.path("code_verifier").asString("")
            val attempt = pollCount.incrementAndGet()
            val (status, headers, body) = when (attempt) {
                1 -> Triple(400, emptyMap<String, String>(), mapOf("error" to "authorization_pending", "error_description" to "waiting"))
                2 -> Triple(429, mapOf("Retry-After" to "7"), mapOf("error" to "slow_down"))
                else -> Triple(200, emptyMap(), mapOf("access_token" to syntheticAccess, "token_type" to "Bearer", "expires_in" to 3600, "scope" to "mcp"))
            }
            val bytes = mapper.writeValueAsBytes(body)
            ex.responseHeaders.add("Content-Type", "application/json")
            headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()

        try {
            val sleeps = mutableListOf<Long>()
            val client = StudioCloudOAuthClient(
                minPollIntervalSeconds = 5,
                maxPollAttempts = 5,
                sleeper = { sleeps += it },
            )
            val origin = "http://127.0.0.1:${server.address.port}"
            val session = client.startSession(origin, clientName = "osm-test")
            assertEquals("[REDACTED-PKCE-SESSION]", session.toString())
            assertFalse(session.toString().contains(syntheticDevice))
            assertTrue(session.verificationUri.contains("/oauth/verify/v1"))

            val token = client.pollForToken(session)
            assertTrue(session.isWiped())
            assertEquals(listOf(5000L, 7000L), sleeps)
            assertEquals(3, pollCount.get())

            // Verify PKCE S256 round-trip consistency.
            val recomputed = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(capturedVerifier.toByteArray(StandardCharsets.US_ASCII)),
            )
            assertEquals(capturedChallenge, recomputed)

            assertEquals("[REDACTED-STUDIO-TOKEN]", token.toString())
            assertFalse(token.toString().contains(syntheticAccess))
            token.withAuthorizationHeader { header ->
                assertEquals("Bearer $syntheticAccess", header)
            }
            assertFalse(token.isWiped())
            token.wipe()
            assertTrue(token.isWiped())
            assertThrows(IllegalStateException::class.java) {
                token.withAuthorizationHeader { it }
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `poll fails closed on access_denied and expired_token without leaking device code`() {
        val syntheticDevice = "dev_" + "deny".repeat(4)
        for (errorCode in listOf("access_denied", "expired_token")) {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/oauth/cloud/start") { ex ->
                val bytes = mapper.writeValueAsBytes(
                    mapOf(
                        "client_id" to "cli-test",
                        "device_code" to syntheticDevice,
                        "verification_uri" to "http://127.0.0.1:${server.address.port}/oauth/verify/x",
                        "interval" to 5,
                        "expires_in" to 60,
                    ),
                )
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(201, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            server.createContext("/oauth/cloud/poll") { ex ->
                val bytes = mapper.writeValueAsBytes(
                    mapOf("error" to errorCode, "error_description" to "Denied/expired"),
                )
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(400, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            server.start()
            try {
                val client = StudioCloudOAuthClient(sleeper = { })
                val session = client.startSession("http://127.0.0.1:${server.address.port}")
                val ex = assertThrows(StudioCloudOAuthException::class.java) {
                    client.pollForToken(session)
                }
                assertEquals(errorCode, ex.errorCode)
                assertNotEquals(true, ex.message?.contains(syntheticDevice))
                assertTrue(session.isWiped())
            } finally {
                server.stop(0)
            }
        }
    }

    @Test
    fun `startSession retries HTTP 503 with 1500ms and 3000ms backoff before succeeding`() {
        val attempts = AtomicInteger(0)
        val syntheticDevice = "dev_" + "warm".repeat(4)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/oauth/cloud/start") { ex ->
            val attempt = attempts.incrementAndGet()
            val (status, body) = if (attempt <= 2) {
                503 to mapOf("error" to "temporarily_unavailable", "error_description" to "RegistrationGate cold start")
            } else {
                201 to mapOf(
                    "client_id" to "cli-warm-1",
                    "device_code" to syntheticDevice,
                    "verification_uri" to "http://127.0.0.1:${server.address.port}/oauth/verify/warm1",
                    "interval" to 5,
                    "expires_in" to 600,
                )
            }
            val bytes = mapper.writeValueAsBytes(body)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val sleeps = mutableListOf<Long>()
            val client = StudioCloudOAuthClient(sleeper = { sleeps += it })
            val session = client.startSession("http://127.0.0.1:${server.address.port}")
            assertEquals(3, attempts.get())
            assertEquals(listOf(1500L, 3000L), sleeps)
            assertTrue(session.verificationUri.endsWith("/oauth/verify/warm1"))
            session.wipe()
            assertTrue(session.isWiped())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `startSession fails closed after exhausting bounded 503 retries`() {
        val attempts = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/oauth/cloud/start") { ex ->
            attempts.incrementAndGet()
            val bytes = mapper.writeValueAsBytes(
                mapOf("error" to "temporarily_unavailable", "error_description" to "DO unavailable"),
            )
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(503, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val sleeps = mutableListOf<Long>()
            val client = StudioCloudOAuthClient(sleeper = { sleeps += it })
            val ex = assertThrows(StudioCloudOAuthException::class.java) {
                client.startSession("http://127.0.0.1:${server.address.port}")
            }
            assertEquals(3, attempts.get())
            assertEquals(listOf(1500L, 3000L), sleeps)
            assertEquals("temporarily_unavailable", ex.errorCode)
        } finally {
            server.stop(0)
        }
    }
}
