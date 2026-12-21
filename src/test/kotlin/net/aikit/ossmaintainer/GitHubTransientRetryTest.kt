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
import net.aikit.ossmaintainer.github.GitHubAppAuthException
import net.aikit.ossmaintainer.github.GitHubAppTokenProvider
import net.aikit.ossmaintainer.github.GitHubForkPrException
import net.aikit.ossmaintainer.github.GitHubReadException
import net.aikit.ossmaintainer.github.GitHubRestForkPrPort
import net.aikit.ossmaintainer.github.GitHubRestReadPort
import net.aikit.ossmaintainer.github.GitHubStateBranchException
import net.aikit.ossmaintainer.github.GitHubStateBranchStore
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.WriteGuard
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class GitHubTransientRetryTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val fixedNow = Instant.parse("2026-12-21T00:30:00Z")
    private val fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC)
    private val readSettings = OssMaintainerSettings(dryRun = true)
    private val writeSettings = OssMaintainerSettings(dryRun = false)
    private val killOff = KillSwitch(readSettings, env = { null }, fileExists = { false })
    private val writeKillOff = KillSwitch(writeSettings, env = { null }, fileExists = { false })
    private val dummyReadValue = listOf("read", "fixture", "value").joinToString("-")
    private val dummyWriteValue = listOf("write", "fixture", "value").joinToString("-")
    private val dummyMintedValue = listOf("minted", "fixture", "value").joinToString("-")

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @AfterEach
    fun stopServer() {
        server.stop(0)
    }

    private fun respond(exchange: com.sun.net.httpserver.HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun generatePkcs8Pem(): String {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val encoded = Base64.getMimeEncoder(64, "\n".toByteArray(StandardCharsets.UTF_8))
            .encodeToString(keyPair.private.encoded)
        val label = listOf("PRIVATE", "KEY").joinToString(" ")
        return "-----BEGIN $label-----\n$encoded\n-----END $label-----\n"
    }

    @Test
    fun `GitHubRestForkPrPort retries GET on 500 and 502, fails fast on 404 and non-idempotent POST, and caps persistent 503`() {
        val gate = OutboundGate.from(writeSettings, writeKillOff, fixedClock)
        val writeGuard = WriteGuard(writeSettings, writeKillOff, allowedPrRepos = setOf(RepoRef.FORK))
        val sleeps = mutableListOf<Long>()

        val attempts = AtomicInteger(0)
        server.createContext("/repos/${RepoRef.FORK.owner}/${RepoRef.FORK.name}/pulls") { ex ->
            when (ex.requestMethod) {
                "GET" -> when (attempts.incrementAndGet()) {
                    1 -> respond(ex, 500, """{"message":"Server Error"}""")
                    2 -> respond(ex, 502, """{"message":"Bad Gateway"}""")
                    else -> respond(
                        ex,
                        200,
                        """[{"number":66,"node_id":"PR_66","title":"opt","body":"","draft":false,"state":"open","head":{"ref":"auto/arcade-1","sha":"abc1234","repo":{"full_name":"${RepoRef.FORK.fullName}"}},"base":{"ref":"main"},"user":{"login":"bot"},"mergeable":true,"mergeable_state":"clean","html_url":"https://github.com/${RepoRef.FORK.fullName}/pull/66","updated_at":"2026-12-21T00:00:00Z"}]""",
                    )
                }
                else -> {
                    attempts.incrementAndGet()
                    respond(ex, 500, """{"message":"Server Error"}""")
                }
            }
        }
        server.createContext("/repos/${RepoRef.FORK.owner}/${RepoRef.FORK.name}/pulls/404") { ex ->
            attempts.incrementAndGet()
            respond(ex, 404, """{"message":"Not Found"}""")
        }
        server.createContext("/repos/${RepoRef.FORK.owner}/${RepoRef.FORK.name}/pulls/503") { ex ->
            attempts.incrementAndGet()
            respond(ex, 503, """{"message":"Service Unavailable"}""")
        }

        val port = GitHubRestForkPrPort(
            writeGuard = writeGuard,
            gate = gate,
            readTokenProvider = { dummyReadValue },
            forkWriteTokenProvider = { dummyWriteValue },
            baseUrl = baseUrl,
            sleepFn = { sleeps += it },
        )

        val prs = port.listOpenPullRequests(RepoRef.FORK)
        assertEquals(1, prs.size)
        assertEquals(66, prs.single().number)
        assertEquals(3, attempts.get())
        assertEquals(listOf(500L, 1_500L), sleeps)

        // 404 fails immediately on attempt 1
        attempts.set(0)
        sleeps.clear()
        assertThrows<GitHubForkPrException> { port.pullRequestDetail(RepoRef.FORK, 404) }
        assertEquals(1, attempts.get())
        assertTrue(sleeps.isEmpty())

        // Non-idempotent POST review must NEVER retry on 500
        attempts.set(0)
        sleeps.clear()
        assertThrows<GitHubForkPrException> {
            port.postPrReview(RepoRef.FORK, 66, "abc1234", "review body", approve = false)
        }
        assertEquals(1, attempts.get())
        assertTrue(sleeps.isEmpty())

        // Persistent 503 stops after 3 attempts
        attempts.set(0)
        sleeps.clear()
        val ex503 = assertThrows<GitHubForkPrException> { port.pullRequestDetail(RepoRef.FORK, 503) }
        assertEquals(3, attempts.get())
        assertEquals(listOf(500L, 1_500L), sleeps)
        assertTrue(ex503.message!!.contains("HTTP 503"))
    }

    @Test
    fun `GitHubRestReadPort retries GET on 500 and 502, fails fast on 422, and caps persistent 503`() {
        val sleeps = mutableListOf<Long>()
        val attempts = AtomicInteger(0)
        server.createContext("/repos/${RepoRef.UPSTREAM.owner}/${RepoRef.UPSTREAM.name}/issues") { ex ->
            when (attempts.incrementAndGet()) {
                1 -> respond(ex, 500, """{"message":"Server Error"}""")
                2 -> respond(ex, 502, """{"message":"Bad Gateway"}""")
                else -> respond(
                    ex,
                    200,
                    """[{"number":10,"title":"bug","body":"","labels":[],"updated_at":"2026-12-21T00:00:00Z","html_url":"https://github.com/embabel/embabel-agent/issues/10","comments":0}]""",
                )
            }
        }
        server.createContext("/repos/bad/repo/issues") { ex ->
            attempts.incrementAndGet()
            respond(ex, 422, """{"message":"Unprocessable Entity"}""")
        }
        server.createContext("/repos/down/repo/issues") { ex ->
            attempts.incrementAndGet()
            respond(ex, 503, """{"message":"Service Unavailable"}""")
        }

        val port = GitHubRestReadPort(
            baseUrl = baseUrl,
            env = { null },
            clock = fixedClock,
            tokenProvider = { dummyReadValue },
            sleepFn = { sleeps += it },
        )

        val items = port.openItems(RepoRef.UPSTREAM, 10)
        assertEquals(1, items.size)
        assertEquals(3, attempts.get())
        assertEquals(listOf(500L, 1_500L), sleeps)

        attempts.set(0)
        sleeps.clear()
        assertThrows<GitHubReadException> { port.openItems(RepoRef("bad", "repo"), 10) }
        assertEquals(1, attempts.get())
        assertTrue(sleeps.isEmpty())

        attempts.set(0)
        sleeps.clear()
        val ex503 = assertThrows<GitHubReadException> { port.openItems(RepoRef("down", "repo"), 10) }
        assertEquals(3, attempts.get())
        assertEquals(listOf(500L, 1_500L), sleeps)
        assertTrue(ex503.message!!.contains("HTTP 503"))
    }

    @Test
    fun `GitHubStateBranchStore retries GET on 500 and 502, returns null on 404 without retry, and caps persistent 503`() {
        val gate = OutboundGate.from(readSettings, killOff, fixedClock)
        val writeGuard = WriteGuard(readSettings, killOff)
        val sleeps = mutableListOf<Long>()
        val attempts = AtomicInteger(0)
        val encoded = Base64.getEncoder().encodeToString("{\"ok\":true}".toByteArray(StandardCharsets.UTF_8))
        val prefix = "/repos/${RepoRef.AGENT_REPO.owner}/${RepoRef.AGENT_REPO.name}/contents"

        server.createContext("$prefix/cache/ok.json") { ex ->
            when (attempts.incrementAndGet()) {
                1 -> respond(ex, 500, """{"message":"Server Error"}""")
                2 -> respond(ex, 502, """{"message":"Bad Gateway"}""")
                else -> respond(ex, 200, """{"sha":"abc123","content":"$encoded"}""")
            }
        }
        server.createContext("$prefix/cache/missing.json") { ex ->
            attempts.incrementAndGet()
            respond(ex, 404, """{"message":"Not Found"}""")
        }
        server.createContext("$prefix/cache/down.json") { ex ->
            attempts.incrementAndGet()
            respond(ex, 503, """{"message":"Service Unavailable"}""")
        }

        val store = GitHubStateBranchStore(
            writeGuard = writeGuard,
            gate = gate,
            baseUrl = baseUrl,
            readTokenProvider = { dummyReadValue },
            sleepFn = { sleeps += it },
        )

        val file = store.readFile(RepoRef.AGENT_REPO, "cache/ok.json")
        assertNotNull(file)
        assertEquals("{\"ok\":true}", file!!.content)
        assertEquals(3, attempts.get())
        assertEquals(listOf(500L, 1_500L), sleeps)

        attempts.set(0)
        sleeps.clear()
        assertNull(store.readFile(RepoRef.AGENT_REPO, "cache/missing.json"))
        assertEquals(1, attempts.get())
        assertTrue(sleeps.isEmpty())

        attempts.set(0)
        sleeps.clear()
        val ex503 = assertThrows<GitHubStateBranchException> { store.readFile(RepoRef.AGENT_REPO, "cache/down.json") }
        assertEquals(3, attempts.get())
        assertEquals(listOf(500L, 1_500L), sleeps)
        assertTrue(ex503.message!!.contains("HTTP 503"))
    }

    @Test
    fun `GitHubAppTokenProvider retries idempotent token exchange on 500 and 502, fails fast on 401, and caps persistent 503`() {
        val gate = OutboundGate.from(readSettings, killOff, fixedClock)
        val pem = generatePkcs8Pem()
        val sleeps = mutableListOf<Long>()
        val attempts = AtomicInteger(0)

        server.createContext("/app/installations/100/access_tokens") { ex ->
            when (attempts.incrementAndGet()) {
                1 -> respond(ex, 500, """{"message":"Server Error"}""")
                2 -> respond(ex, 502, """{"message":"Bad Gateway"}""")
                else -> respond(ex, 201, """{"token":"$dummyMintedValue","expires_at":"2026-12-21T01:30:00Z"}""")
            }
        }
        server.createContext("/app/installations/401/access_tokens") { ex ->
            attempts.incrementAndGet()
            respond(ex, 401, """{"message":"Bad credentials"}""")
        }
        server.createContext("/app/installations/503/access_tokens") { ex ->
            attempts.incrementAndGet()
            respond(ex, 503, """{"message":"Service Unavailable"}""")
        }

        val okProvider = GitHubAppTokenProvider("12345", "100", pem, gate, baseUrl = baseUrl, clock = fixedClock, sleepFn = { sleeps += it })
        assertEquals(dummyMintedValue, okProvider.tokenForRead())
        assertEquals(3, attempts.get())
        assertEquals(listOf(500L, 1_500L), sleeps)

        attempts.set(0)
        sleeps.clear()
        val unauthProvider = GitHubAppTokenProvider("12345", "401", pem, gate, baseUrl = baseUrl, clock = fixedClock, sleepFn = { sleeps += it })
        assertThrows<GitHubAppAuthException> { unauthProvider.tokenForRead() }
        assertEquals(1, attempts.get())
        assertTrue(sleeps.isEmpty())

        attempts.set(0)
        sleeps.clear()
        val downProvider = GitHubAppTokenProvider("12345", "503", pem, gate, baseUrl = baseUrl, clock = fixedClock, sleepFn = { sleeps += it })
        val ex503 = assertThrows<GitHubAppAuthException> { downProvider.tokenForRead() }
        assertEquals(3, attempts.get())
        assertEquals(listOf(500L, 1_500L), sleeps)
        assertTrue(ex503.message!!.contains("HTTP 503"))
    }
}
