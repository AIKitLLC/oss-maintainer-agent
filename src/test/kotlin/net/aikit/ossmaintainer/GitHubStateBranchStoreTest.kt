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
import net.aikit.ossmaintainer.cli.CliOptions
import net.aikit.ossmaintainer.cli.TriageReportFormatter
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.RankedItem
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.domain.RunTelemetry
import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.TriageRanking
import net.aikit.ossmaintainer.domain.UpstreamItem
import net.aikit.ossmaintainer.domain.WorkKind
import net.aikit.ossmaintainer.github.GitHubStateBranchException
import net.aikit.ossmaintainer.github.GitHubStateBranchStore
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.WriteBlocked
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.llm.FreeLlmPort
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmCompletionResponse
import net.aikit.ossmaintainer.triage.SemanticTriageClassifier
import net.aikit.ossmaintainer.triage.TriageClassificationCache
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class GitHubStateBranchStoreTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val mapper = JsonMapper.builder().build()
    private val now = Instant.parse("2026-12-07T21:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })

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
    fun `store locks strictly to triage-state branch, allowed paths, dryRun, and AGENT_REPO`() {
        val liveSettings = OssMaintainerSettings(dryRun = false)
        val drySettings = OssMaintainerSettings(dryRun = true)

        assertThrows<IllegalArgumentException> {
            GitHubStateBranchStore(
                writeGuard = WriteGuard(liveSettings, off),
                gate = OutboundGate.from(liveSettings, off, clock),
                branch = "main",
                baseUrl = baseUrl,
            )
        }

        val liveStore = GitHubStateBranchStore(
            writeGuard = WriteGuard(liveSettings, off),
            gate = OutboundGate.from(liveSettings, off, clock),
            baseUrl = baseUrl,
            writeTokenProvider = { "ghs_testtoken12345678901234567890" },
        )
        assertThrows<IllegalArgumentException> { liveStore.writeFile(RepoRef.AGENT_REPO, "README.md", "hi", "msg") }
        assertThrows<IllegalArgumentException> { liveStore.writeFile(RepoRef.AGENT_REPO, "cache/../main.kt", "hi", "msg") }
        assertThrows<IllegalArgumentException> { liveStore.writeFile(RepoRef.AGENT_REPO, ".github/workflows/ci.yml", "hi", "msg") }
        assertThrows<WriteBlocked> { liveStore.writeFile(RepoRef.UPSTREAM, "cache/classifications.json", "{}", "msg") }
        assertThrows<WriteBlocked> { liveStore.writeFile(RepoRef.FORK, "cache/classifications.json", "{}", "msg") }

        val dryStore = GitHubStateBranchStore(
            writeGuard = WriteGuard(drySettings, off),
            gate = OutboundGate.from(drySettings, off, clock),
            baseUrl = baseUrl,
            writeTokenProvider = { "ghs_testtoken12345678901234567890" },
        )
        assertThrows<WriteBlocked> { dryStore.writeFile(RepoRef.AGENT_REPO, "cache/classifications.json", "{}", "msg") }

        val noTokenStore = GitHubStateBranchStore(
            writeGuard = WriteGuard(liveSettings, off),
            gate = OutboundGate.from(liveSettings, off, clock),
            baseUrl = baseUrl,
            env = { null },
        )
        assertThrows<GitHubStateBranchException> {
            noTokenStore.writeFile(RepoRef.AGENT_REPO, "cache/classifications.json", "{}", "msg")
        }
    }

    @Test
    fun `cold read 404, write with redaction, 409 SHA refresh retry, and bounded JSONL append`() {
        val files = ConcurrentHashMap<String, Pair<String, String>>() // path -> (sha, decodedContent)
        val versionCounter = AtomicInteger(0)
        val conflictOnce = AtomicInteger(0)

        server.createContext("/repos/AIKitLLC/oss-maintainer-agent/contents/") { ex ->
            val relPath = ex.requestURI.path.removePrefix("/repos/AIKitLLC/oss-maintainer-agent/contents/")
            when (ex.requestMethod) {
                "GET" -> {
                    val existing = files[relPath]
                    if (existing == null) {
                        val body = """{"message":"Not Found"}""".toByteArray(StandardCharsets.UTF_8)
                        ex.sendResponseHeaders(404, body.size.toLong())
                        ex.responseBody.use { it.write(body) }
                    } else {
                        val b64 = Base64.getEncoder().encodeToString(existing.second.toByteArray(StandardCharsets.UTF_8))
                        val resp = mapper.writeValueAsString(mapOf("sha" to existing.first, "content" to b64))
                            .toByteArray(StandardCharsets.UTF_8)
                        ex.sendResponseHeaders(200, resp.size.toLong())
                        ex.responseBody.use { it.write(resp) }
                    }
                }
                "PUT" -> {
                    val req = mapper.readTree(ex.requestBody.readBytes().toString(StandardCharsets.UTF_8))
                    assertEquals("triage-state", req.path("branch").asString(""))
                    val incomingSha = req.path("sha").asString("").takeIf { it.isNotBlank() }
                    val existing = files[relPath]
                    if (existing != null && incomingSha != existing.first) {
                        conflictOnce.incrementAndGet()
                        val body = """{"message":"sha mismatch"}""".toByteArray(StandardCharsets.UTF_8)
                        ex.sendResponseHeaders(409, body.size.toLong())
                        ex.responseBody.use { it.write(body) }
                    } else {
                        val decoded = String(Base64.getDecoder().decode(req.path("content").asString("")), StandardCharsets.UTF_8)
                        val newSha = "sha-${versionCounter.incrementAndGet()}"
                        files[relPath] = newSha to decoded
                        val resp = mapper.writeValueAsString(mapOf("content" to mapOf("sha" to newSha)))
                            .toByteArray(StandardCharsets.UTF_8)
                        ex.sendResponseHeaders(200, resp.size.toLong())
                        ex.responseBody.use { it.write(resp) }
                    }
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }

        val liveSettings = OssMaintainerSettings(dryRun = false, maxRequestsPerMinute = 30)
        val store = GitHubStateBranchStore(
            writeGuard = WriteGuard(liveSettings, off),
            gate = OutboundGate.from(liveSettings, off, clock),
            baseUrl = baseUrl,
            readTokenProvider = { "ghs_readtoken12345678901234567890" },
            writeTokenProvider = { "ghs_writetoken1234567890123456789" },
        )

        // 1. Cold start -> 404 returns null
        assertNull(store.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.CACHE_FILE_PATH))

        // 2. Write redacts secrets before upload
        val secretPayload = """{"k":"value with ghp_1234567890abcdefghijklmnop and AIzaSyA12345678901234567890123456789012"}"""
        val sha1 = store.writeFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.CACHE_FILE_PATH, secretPayload, "seed cache")
        assertEquals("sha-1", sha1)

        val readBack = store.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.CACHE_FILE_PATH)
        assertNotNull(readBack)
        assertFalse(readBack!!.content.contains("ghp_1234567890"))
        assertFalse(readBack.content.contains("AIzaSyA"))
        assertTrue(readBack.content.contains("[REDACTED]"))

        // 3. Stale SHA triggers 409 -> automatic refresh + retry succeeds
        val sha2 = store.writeFile(
            RepoRef.AGENT_REPO,
            GitHubStateBranchStore.CACHE_FILE_PATH,
            """{"updated":true}""",
            "update with stale sha",
            existingSha = "stale-sha",
        )
        assertEquals("sha-2", sha2)
        assertEquals(1, conflictOnce.get())

        // 4. Bounded JSONL append retains only last maxLines
        store.appendJsonLine(RepoRef.AGENT_REPO, GitHubStateBranchStore.RUNS_HISTORY_PATH, """{"run":1}""", "run 1", maxLines = 2)
        store.appendJsonLine(RepoRef.AGENT_REPO, GitHubStateBranchStore.RUNS_HISTORY_PATH, """{"run":2}""", "run 2", maxLines = 2)
        store.appendJsonLine(RepoRef.AGENT_REPO, GitHubStateBranchStore.RUNS_HISTORY_PATH, """{"run":3}""", "run 3", maxLines = 2)
        val lines = store.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.RUNS_HISTORY_PATH)!!.content
            .lines()
            .filter { it.isNotBlank() }
        assertEquals(listOf("""{"run":2}""", """{"run":3}"""), lines)
    }

    @Test
    fun `classification cache JSON round-trip delivers 100 percent hits and zero LLM calls on warm run`() {
        val llmCalls = AtomicInteger(0)
        val fakeLlm = object : FreeLlmPort {
            override val providerName: String = "fake-free"
            override val modelName: String = "test-model"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
                llmCalls.incrementAndGet()
                return LlmCompletionResponse(
                    text = """{"kind":"BUG","confidence":0.95,"rationale":"Crash on null input"}""",
                    provider = "fake-free",
                    model = "test-model",
                )
            }
        }
        val items = listOf(
            UpstreamItem(101, "NPE on restore", "stacktrace", emptySet(), false, now, "https://example.invalid/101"),
            UpstreamItem(102, "Memory leak in cache", "oom", emptySet(), false, now, "https://example.invalid/102"),
        )

        // Cold run #1: 2 misses, 2 LLM calls, cache becomes dirty
        val coldCache = TriageClassificationCache()
        val coldClassifier = SemanticTriageClassifier(fakeLlm, coldCache)
        val coldRes = coldClassifier.classifyUnlabeled(RepoRef.UPSTREAM, items)
        assertEquals(2, coldRes.size)
        assertEquals(2, llmCalls.get())
        assertEquals(0, coldCache.hits())
        assertEquals(2, coldCache.misses())
        assertTrue(coldCache.isDirty())
        val exportedJson = coldCache.exportToJson()

        // Warm run #2 (new container hydrating from triage-state JSON): 2 hits, 0 misses, 0 LLM calls, clean!
        val warmCache = TriageClassificationCache()
        assertEquals(2, warmCache.loadFromJson(exportedJson))
        assertFalse(warmCache.isDirty())
        val warmClassifier = SemanticTriageClassifier(fakeLlm, warmCache)
        val warmRes = warmClassifier.classifyUnlabeled(RepoRef.UPSTREAM, items)
        assertEquals(2, warmRes.size)
        assertEquals(2, llmCalls.get()) // unchanged -> 0 new LLM calls!
        assertEquals(2, warmCache.hits())
        assertEquals(0, warmCache.misses())
        assertFalse(warmCache.isDirty())
    }

    @Test
    fun `formatter includes M-OPS-EFFICIENCY in markdown, json, digest, and single-line history`() {
        val syncLag = SyncLag(ahead = 30, behind = 0, checkedAt = now)
        val ranking = TriageRanking(
            repo = RepoRef.UPSTREAM,
            items = listOf(
                RankedItem(
                    UpstreamItem(2320, "Fix timeout", "", setOf("bug"), false, now, "https://example.invalid/2320"),
                    WorkKind.BUG,
                    1.0,
                    listOf("kind=BUG"),
                    injectionSuspected = false,
                ),
            ),
            dryRun = false,
        )
        val telemetry = RunTelemetry(
            completedAt = now,
            durationMs = 12_450L,
            cacheHits = 54,
            cacheMisses = 1,
            cacheEntries = 55,
            llmCallsUsed = 2,
            maxLlmCallsPerDay = 100,
            authMode = "github-app",
            stateBranch = "triage-state",
        )

        val md = TriageReportFormatter.toMarkdown(ranking, syncLag, telemetry = telemetry)
        assertTrue(md.contains("M-OPS-EFFICIENCY"))
        assertTrue(md.contains("12.45s"))
        assertTrue(md.contains("54` hits / `55` lookups"))
        assertTrue(md.contains("triage-state"))

        val digest = TriageReportFormatter.toCompactDigestComment(ranking, telemetry = telemetry)
        assertTrue(digest.contains("M-OPS-EFFICIENCY"))
        assertTrue(digest.contains("12.45s"))

        val json = mapper.readTree(TriageReportFormatter.toJson(ranking, syncLag, telemetry = telemetry))
        assertEquals(12_450L, json.path("telemetry").path("durationMs").asLong())
        assertEquals(54, json.path("telemetry").path("cacheHits").asInt())
        assertEquals("github-app", json.path("telemetry").path("authMode").asString())

        val line = TriageReportFormatter.toHistoryJsonLine(ranking, syncLag, telemetry = telemetry)
        assertFalse(line.contains("\n"))
        val parsedLine = mapper.readTree(line)
        assertEquals(12_450L, parsedLine.path("durationMs").asLong())
        assertEquals(1, parsedLine.path("triagedCount").asInt())
        assertEquals(2320, parsedLine.path("topIssues").get(0).path("number").asInt())
    }

    @Test
    fun `CliOptions validates persist-state and state-branch lock`() {
        val ok = CliOptions.resolve(arrayOf("--persist-state")) { null }
        assertTrue(ok.persistState)
        assertEquals("triage-state", ok.effectiveStateBranch)

        assertThrows<IllegalArgumentException> {
            CliOptions.resolve(arrayOf("--persist-state", "--state-branch=main")) { null }
        }
    }
}
