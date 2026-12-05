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
import net.aikit.ossmaintainer.domain.SyncCheckRequest
import net.aikit.ossmaintainer.domain.UpstreamTriageRequest
import net.aikit.ossmaintainer.github.GitHubReadException
import net.aikit.ossmaintainer.github.GitHubRestReadPort
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.RateLimitExceeded
import net.aikit.ossmaintainer.triage.UpstreamTriageAgent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class GitHubRestReadPortTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val now = Instant.parse("2026-12-05T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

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

    @Test
    fun `openItems parses issues and pull requests with expected headers and optional token`() {
        val seenMethod = AtomicReference<String>()
        val seenQuery = AtomicReference<String>()
        val seenAuth = AtomicReference<String?>()
        val seenAccept = AtomicReference<String?>()
        server.createContext("/repos/embabel/embabel-agent/issues") { ex ->
            seenMethod.set(ex.requestMethod)
            seenQuery.set(ex.requestURI.rawQuery)
            seenAuth.set(ex.requestHeaders.getFirst("Authorization"))
            seenAccept.set(ex.requestHeaders.getFirst("Accept"))
            val body = """
                [
                  {
                    "number": 2315,
                    "title": "Bug in interceptor",
                    "body": null,
                    "labels": [{"name": "bug"}],
                    "updated_at": "2026-12-05T10:00:00Z",
                    "html_url": "https://github.com/embabel/embabel-agent/issues/2315"
                  },
                  {
                    "number": 2316,
                    "title": "A pull request",
                    "body": "PR body",
                    "labels": [],
                    "pull_request": {"url": "https://api.github.com/repos/embabel/embabel-agent/pulls/2316"},
                    "updated_at": "2026-12-05T11:00:00Z",
                    "html_url": "https://github.com/embabel/embabel-agent/pull/2316"
                  }
                ]
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val port = GitHubRestReadPort(
            baseUrl = baseUrl,
            env = { if (it == GitHubRestReadPort.READ_TOKEN_ENV) "ghp_1234567890abcdefghij123456" else null },
            clock = clock,
        )
        val items = port.openItems(RepoRef.UPSTREAM, 250)

        assertEquals("GET", seenMethod.get())
        assertEquals("state=open&per_page=100&sort=updated&direction=desc", seenQuery.get())
        assertEquals("Bearer ghp_1234567890abcdefghij123456", seenAuth.get())
        assertEquals("application/vnd.github+json", seenAccept.get())
        assertEquals(2, items.size)
        assertEquals(2315, items[0].number)
        assertEquals("", items[0].body)
        assertEquals(setOf("bug"), items[0].labels)
        assertFalse(items[0].isPullRequest)
        assertTrue(items[1].isPullRequest)
    }

    @Test
    fun `openItems omits Authorization header when no env token is configured`() {
        val seenAuth = AtomicReference<String?>("sentinel")
        server.createContext("/repos/embabel/embabel-agent/issues") { ex ->
            seenAuth.set(ex.requestHeaders.getFirst("Authorization"))
            val body = "[]".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val port = GitHubRestReadPort(baseUrl = baseUrl, env = { null }, clock = clock)
        assertTrue(port.openItems(RepoRef.UPSTREAM, 10).isEmpty())
        assertNull(seenAuth.get())
    }

    @Test
    fun `compare parses ahead_by and behind_by into SyncLag`() {
        server.createContext("/repos/AIKitLLC/embabel-agent/compare/embabel:main...AIKitLLC:main") { ex ->
            val body = """{"ahead_by": 5, "behind_by": 2, "status": "diverged"}"""
                .toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val port = GitHubRestReadPort(baseUrl = baseUrl, env = { null }, clock = clock)
        val lag = port.compare(RepoRef.FORK, RepoRef.UPSTREAM)

        assertEquals(5, lag.ahead)
        assertEquals(2, lag.behind)
        assertFalse(lag.inSync)
        assertEquals(now, lag.checkedAt)
    }

    @Test
    fun `rejects unsafe RepoRef segments before sending any HTTP request`() {
        val calls = AtomicInteger(0)
        server.createContext("/") { ex ->
            calls.incrementAndGet()
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.close()
        }

        val port = GitHubRestReadPort(baseUrl = baseUrl, env = { null }, clock = clock)
        assertThrows<IllegalArgumentException> { port.openItems(RepoRef("../evil", "repo"), 5) }
        assertThrows<IllegalArgumentException> { port.openItems(RepoRef("owner", "repo/extra"), 5) }
        assertThrows<IllegalArgumentException> { port.compare(RepoRef("..", "repo"), RepoRef.UPSTREAM) }
        assertEquals(0, calls.get())
    }

    @Test
    fun `error responses are redacted and never leak token-like values`() {
        server.createContext("/repos/embabel/embabel-agent/issues") { ex ->
            val body = "forbidden for ghp_SecretTokenValue1234567890abcdef".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(403, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val port = GitHubRestReadPort(baseUrl = baseUrl, env = { null }, clock = clock)
        val ex = assertThrows<GitHubReadException> { port.openItems(RepoRef.UPSTREAM, 5) }
        assertTrue(ex.message!!.contains("HTTP 403"))
        assertFalse(ex.message!!.contains("ghp_SecretTokenValue"))
        assertTrue(ex.message!!.contains("[REDACTED]"))
    }

    @Test
    fun `oversized responses are rejected cleanly`() {
        server.createContext("/repos/embabel/embabel-agent/issues") { ex ->
            val body = ("[" + " ".repeat(4096) + "]").toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val port = GitHubRestReadPort(baseUrl = baseUrl, env = { null }, clock = clock, maxResponseBytes = 1024)
        val ex = assertThrows<GitHubReadException> { port.openItems(RepoRef.UPSTREAM, 5) }
        assertTrue(ex.message!!.contains("exceeded max size"))
    }

    @Test
    fun `agent wraps GitHubRestReadPort in OutboundGate and enforces rate cap`() {
        val calls = AtomicInteger(0)
        server.createContext("/repos/AIKitLLC/embabel-agent/compare/embabel:main...AIKitLLC:main") { ex ->
            calls.incrementAndGet()
            val body = """{"ahead_by": 1, "behind_by": 0}""".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/repos/embabel/embabel-agent/issues") { ex ->
            calls.incrementAndGet()
            val body = "[]".toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val settings = OssMaintainerSettings(maxRequestsPerMinute = 1)
        val off = KillSwitch(settings, env = { null }, fileExists = { false })
        val gate = OutboundGate.from(settings, off, clock)
        val agent = UpstreamTriageAgent(
            github = GitHubRestReadPort(baseUrl = baseUrl, env = { null }, clock = clock),
            settings = settings,
            killSwitch = off,
            clock = clock,
            gate = gate,
        )

        assertTrue(agent.assessSync(SyncCheckRequest()).inSync)
        assertThrows<RateLimitExceeded> { agent.readBacklog(UpstreamTriageRequest()) }
        assertEquals(1, calls.get())
    }
}
