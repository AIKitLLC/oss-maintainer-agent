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
package net.aikit.ossmaintainer.rulite

import net.aikit.ossmaintainer.domain.RuliteCodeHint
import net.aikit.ossmaintainer.domain.RuliteRetrievedHit
import net.aikit.ossmaintainer.domain.RuliteSidecarTelemetry
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import net.aikit.ossmaintainer.guard.Redactor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

data class RuliteDoc(
    val id: String,
    val kind: String,
    val title: String,
    val body: String = "",
    val meta: String = "",
)

data class BlastRadiusResult(
    val seedCount: Int,
    val affectedNodeCount: Int,
    val nodes: List<RuliteCodeHint>,
)

data class SqlRunsVerification(
    val runCount: Int,
    val avgDurationMs: Double,
    val totalLlmCallsUsed: Int,
)

/**
 * High-level facade over [RuliteMcpClient] providing $0 local F9 FTS + Rul BM25 + exact F2
 * vector retrieval, JVM (`Kotlin`/`Java`) codegraph + blast-radius analysis, and L3 SQL verification.
 */
class RuliteKnowledgeEngine(
    private val client: RuliteMcpClient,
    private val binaryPath: Path,
) : AutoCloseable {

    private val mapper: JsonMapper = JsonMapper.builder().build()
    private var indexedDocs: Int = 0
    private var codeGraphNodes: Int = 0
    private var codeGraphEdges: Int = 0
    private var queryCount: Int = 0
    private var totalQueryMs: Long = 0L
    private var hybridDedupMatches: Int = 0
    private var sqlVerifiedRuns: Int? = null
    private var sqlTableSeq: Int = 0

    @Synchronized
    fun describe(): JsonNode = timedCall {
        client.execute("describe")
    }

    @Synchronized
    fun ingestDocs(docs: List<RuliteDoc>): String {
        require(docs.isNotEmpty()) { "docs must not be empty" }
        val payload = docs.map { d ->
            linkedMapOf<String, Any?>(
                "id" to d.id,
                "kind" to d.kind,
                "title" to Redactor.excerpt(d.title, 512),
                "body" to Redactor.excerpt(d.body, 8_192),
                "meta" to Redactor.excerpt(d.meta, 512),
            )
        }
        val res = timedCall {
            client.execute("doc_ingest", mapOf("docs" to payload))
        }
        indexedDocs += res.path("docs").asInt(docs.size)
        return res.path("handle").asString("")
            .ifBlank { throw RuliteMcpException("doc_ingest returned empty handle") }
    }

    @Synchronized
    fun searchDocs(
        handle: String,
        query: String,
        k: Int = 5,
        mode: String = "hybrid",
        kinds: List<String>? = null,
    ): List<RuliteRetrievedHit> {
        if (query.isBlank() || k <= 0) return emptyList()
        val args = linkedMapOf<String, Any?>(
            "handle" to handle,
            "query" to Redactor.excerpt(query, 1_024),
            "k" to k.coerceIn(1, 100),
            "mode" to mode,
        )
        if (kinds != null) {
            args["kind"] = kinds
        }
        val res = timedCall { client.execute("doc_search", args) }
        return mapArray(res.path("hits")) { h ->
            RuliteRetrievedHit(
                id = h.path("id").asString(""),
                kind = h.path("kind").asString("doc"),
                title = h.path("title").asString(""),
                score = h.path("score").asDouble(0.0),
                bm25Score = h.path("bm25_score").asDouble(0.0),
                vectorDistance = h.path("vector_distance").asDouble(1.0),
                ftsMatched = h.path("fts_matched").asBoolean(false),
            )
        }
    }

    @Synchronized
    fun ingestJvmCodeGraph(repoDir: Path): Pair<String, Pair<Int, Int>> {
        val absPath = repoDir.toAbsolutePath().normalize()
        require(Files.isDirectory(absPath)) { "Codegraph root must be a directory: $absPath" }
        val res = timedCall {
            client.execute(
                "graph_ingest",
                mapOf(
                    "path" to absPath.toString(),
                    "lang" to "jvm",
                ),
            )
        }
        val handle = res.path("handle").asString("")
            .ifBlank { throw RuliteMcpException("graph_ingest returned empty handle") }
        val nodes = res.path("nodes").asInt(0)
        val edges = res.path("edges").asInt(0)
        codeGraphNodes = maxOf(codeGraphNodes, nodes)
        codeGraphEdges = maxOf(codeGraphEdges, edges)
        return handle to (nodes to edges)
    }

    @Synchronized
    fun lookupSymbols(handle: String, name: String, exact: Boolean = false): List<RuliteCodeHint> {
        if (name.isBlank()) return emptyList()
        val res = timedCall {
            client.execute(
                "graph_lookup",
                mapOf(
                    "handle" to handle,
                    "name" to name.trim(),
                    "exact" to exact,
                ),
            )
        }
        return mapArray(res.path("nodes"), ::parseCodeHint)
    }

    @Synchronized
    fun semanticCodeSearch(
        handle: String,
        queryText: String,
        k: Int = 8,
        kinds: List<String>? = null,
    ): List<RuliteCodeHint> {
        if (queryText.isBlank()) return emptyList()
        val args = linkedMapOf<String, Any?>(
            "handle" to handle,
            "query_text" to Redactor.excerpt(queryText, 512),
            "k" to k.coerceIn(1, 100),
            "metric" to "cosine",
        )
        if (kinds != null) {
            args["kind"] = kinds
        }
        val res = timedCall { client.execute("vector_search", args) }
        return mapArray(res.path("neighbors"), ::parseCodeHint)
    }

    @Synchronized
    fun blastRadius(
        handle: String,
        queryText: String,
        k: Int = 5,
        hops: Int = 2,
    ): BlastRadiusResult {
        if (queryText.isBlank()) return BlastRadiusResult(0, 0, emptyList())
        val safeK = k.coerceIn(1, 100)
        val safeHops = hops.coerceIn(0, 16)
        val res = timedCall {
            client.execute(
                "graph_blast_radius",
                mapOf(
                    "handle" to handle,
                    "query_text" to Redactor.excerpt(queryText, 512),
                    "k" to safeK,
                    "hops" to safeHops,
                ),
            )
        }
        val seeds = mapArray(res.path("seeds"), ::parseCodeHint)
        val seedIds = mapArray(res.path("seeds")) { it.get("id")?.asInt() }.filterNotNull().take(5)
        val totalAffected = res.path("node_count").asInt(seeds.size)
        val mergedNodes = if (seedIds.isNotEmpty() && safeHops > 0 && totalAffected > seeds.size) {
            val expRes = timedCall {
                client.execute(
                    "graph_expand",
                    mapOf(
                        "handle" to handle,
                        "seeds" to seedIds,
                        "hops" to safeHops.coerceAtMost(2),
                    ),
                )
            }
            val expanded = mapArray(expRes.path("nodes"), ::parseCodeHint)
            (seeds + expanded)
                .distinctBy { "${it.path}:${it.name}" }
                .take(40)
        } else {
            seeds
        }
        return BlastRadiusResult(
            seedCount = seeds.size,
            affectedNodeCount = totalAffected,
            nodes = mergedNodes,
        )
    }

    @Synchronized
    fun arcadeSummaryJson(handle: String): JsonNode = timedCall {
        val raw = client.execute(
            "arcade_report",
            mapOf(
                "handle" to handle,
                "mode" to "summary",
            ),
        )
        val reportJson = raw.path("report_json").asString("")
        if (reportJson.isNotBlank()) {
            mapper.readTree(reportJson)
        } else {
            raw
        }
    }

    /**
     * Loads numerical telemetry from `triage-state/history/runs.jsonl` into `rulite-sql`'s L3
     * column engine (`CREATE TABLE` + chunked `INSERT` + exact `COUNT/AVG/SUM` aggregate).
     */
    @Synchronized
    fun verifyRunsWithSql(runsJsonl: String?): SqlRunsVerification? {
        if (runsJsonl.isNullOrBlank()) return null
        val rows = runsJsonl.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapIndexedNotNull { idx, line ->
                runCatching {
                    val node = mapper.readTree(line)
                    val durationMs = node.path("durationMs").asLong(-1L)
                    val llmCalls = node.path("llmCallsUsed").asInt(0)
                    if (durationMs >= 0L) Triple(idx + 1, durationMs, llmCalls) else null
                }.getOrNull()
            }
            .toList()
        if (rows.isEmpty()) return null

        val tableName = "osm_runs_${++sqlTableSeq}"
        return timedCall {
            client.execute(
                "sql_query",
                mapOf("sql" to "CREATE TABLE $tableName (run_id INTEGER, duration_ms INTEGER, llm_calls INTEGER)"),
            )
            for (chunk in rows.chunked(200)) {
                val valuesSql = chunk.joinToString(",") { (id, dur, llm) -> "($id,$dur,$llm)" }
                client.execute(
                    "sql_query",
                    mapOf("sql" to "INSERT INTO $tableName VALUES $valuesSql"),
                )
            }
            val agg = client.execute(
                "sql_query",
                mapOf("sql" to "SELECT COUNT(run_id), AVG(duration_ms), SUM(llm_calls) FROM $tableName"),
            )
            val firstRow = agg.path("rows").firstOrNull() ?: return@timedCall null
            val verified = SqlRunsVerification(
                runCount = firstRow.get(0)?.asInt(0) ?: 0,
                avgDurationMs = firstRow.get(1)?.asDouble(0.0) ?: 0.0,
                totalLlmCallsUsed = firstRow.get(2)?.asInt(0) ?: 0,
            )
            sqlVerifiedRuns = verified.runCount
            verified
        }
    }

    @Synchronized
    fun recordHybridDedupMatches(count: Int) {
        if (count > 0) {
            hybridDedupMatches += count
        }
    }

    @Synchronized
    fun telemetrySnapshot(): RuliteSidecarTelemetry = RuliteSidecarTelemetry(
        enabled = true,
        binaryPath = binaryPath.fileName?.toString() ?: "rulite-mcp",
        indexedDocs = indexedDocs,
        codeGraphNodes = codeGraphNodes,
        codeGraphEdges = codeGraphEdges,
        queryCount = queryCount,
        totalQueryMs = totalQueryMs,
        hybridDedupMatches = hybridDedupMatches,
        sqlVerifiedRuns = sqlVerifiedRuns,
    )

    override fun close() {
        client.close()
    }

    private inline fun <T> mapArray(arrayNode: JsonNode, transform: (JsonNode) -> T): List<T> = buildList {
        if (arrayNode.isArray) {
            for (el in arrayNode) {
                add(transform(el))
            }
        }
    }

    private fun parseCodeHint(node: JsonNode): RuliteCodeHint = RuliteCodeHint(
        name = node.path("name").asString(""),
        kind = node.path("kind").asString(""),
        path = node.path("path").asString(""),
        line = node.path("line").asInt(0),
        fanIn = node.path("fan_in").asInt(0),
        fanOut = node.path("fan_out").asInt(0),
    )

    private inline fun <T> timedCall(block: () -> T): T {
        val startNs = System.nanoTime()
        return try {
            block()
        } finally {
            queryCount++
            totalQueryMs += ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        }
    }

    companion object {
        const val BIN_ENV = "OSM_RULITE_MCP_BIN"
        const val MODE_ENV = "OSM_RULITE_MODE"
        const val TARGET_REPO_DIR_ENV = "OSM_TARGET_REPO_DIR"

        fun resolveBinaryPath(
            explicitPath: Path? = null,
            env: (String) -> String? = System::getenv,
        ): Path? {
            if (explicitPath != null) {
                return explicitPath.takeIf { Files.isRegularFile(it) && Files.isExecutable(it) }
            }
            val fromEnv = env(BIN_ENV)?.trim()?.takeIf { it.isNotEmpty() }?.let { Path.of(it) }
            if (fromEnv != null) {
                return fromEnv.takeIf { Files.isRegularFile(it) && Files.isExecutable(it) }
            }
            val homeBin = env("HOME")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { Path.of(it, ".local", "bin", "rulite-mcp") }
            if (homeBin != null && Files.isRegularFile(homeBin) && Files.isExecutable(homeBin)) {
                return homeBin
            }
            val pathDirs = env("PATH")?.split(java.io.File.pathSeparatorChar).orEmpty()
            for (dir in pathDirs) {
                if (dir.isBlank()) continue
                val candidate = runCatching { Path.of(dir, "rulite-mcp") }.getOrNull() ?: continue
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate
                }
            }
            return null
        }

        fun openIfAvailable(
            explicitPath: Path? = null,
            killSwitch: KillSwitch,
            enabled: Boolean = true,
            timeout: Duration = Duration.ofSeconds(15),
            env: (String) -> String? = System::getenv,
        ): Pair<RuliteKnowledgeEngine?, RuliteSidecarTelemetry> {
            if (!enabled) {
                return null to RuliteSidecarTelemetry(enabled = false, fallbackReason = "disabled (--rulite=off)")
            }
            val resolved = resolveBinaryPath(explicitPath, env)
                ?: return null to RuliteSidecarTelemetry(
                    enabled = false,
                    fallbackReason = "rulite-mcp binary not found (set $BIN_ENV or run scripts/build-rulite-mcp.sh)",
                )
            var client: RuliteMcpClient? = null
            return try {
                client = RuliteMcpClient.start(resolved, killSwitch = killSwitch, timeout = timeout, rows = 0)
                val engine = RuliteKnowledgeEngine(client, resolved)
                engine.describe()
                engine to engine.telemetrySnapshot()
            } catch (e: KillSwitchEngaged) {
                runCatching { client?.close() }
                throw e
            } catch (e: Exception) {
                runCatching { client?.close() }
                null to RuliteSidecarTelemetry(
                    enabled = false,
                    binaryPath = resolved.fileName?.toString(),
                    fallbackReason = Redactor.excerpt(e.message ?: e.javaClass.simpleName, 140),
                )
            }
        }
    }
}
