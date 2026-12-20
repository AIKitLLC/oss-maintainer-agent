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
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.Redactor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile

enum class CodegraphIngestMode(val wireName: String) {
    NATIVE_GRAPH_INGEST("native_graph_ingest"),
    DOC_SQL_FALLBACK("doc_sql_fallback"),
}

data class PolyglotCodegraphHandle(
    val mode: CodegraphIngestMode,
    val language: String,
    val ingestLang: String,
    val handle: String,
    val nodesTable: String? = null,
    val edgesTable: String? = null,
    val ingestedNodes: Int,
    val ingestedEdges: Int,
    val nodeCount: Int = ingestedNodes,
)

data class CodegraphSummary(
    val nodes: Int,
    val edges: Int,
    val sccCount: Int,
    val largestSccSize: Int,
    val topHubs: List<RuliteCodeHint>,
)

data class CodegraphDelta(
    val nodesDelta: Int,
    val edgesDelta: Int,
    val sccCountDelta: Int,
    val largestSccSizeDelta: Int,
    val hubFanoutDelta: Int,
)

data class CodegraphGatePolicy(
    val minCodegraphCalls: Int = 2,
    val mandatoryTurn1BlastRadius: Boolean = true,
    val maxBlastRadiusNodes: Int? = null,
    val maxHubFanoutDelta: Int = 0,
)

/**
 * Deterministic receipt for `GATE-RUL-CODEGRAPH`, matching `schemas/codegraph-receipt.json.schema.json`
 * (`additionalProperties: false`).
 */
data class CodegraphReceipt(
    val schemaVersion: String = "1.0",
    val project: String,
    val language: String,
    val mcpBinaryVersion: String,
    val ingestedNodes: Int,
    val ingestedEdges: Int,
    val codegraphCalls: Int,
    val blastRadiusCalls: Int,
    val lookupCalls: Int,
    val maxAffectedNodes: Int,
    val hubFanoutDelta: Int,
    val passed: Boolean,
    val timestamp: String,
    val ingestMode: String? = null,
    val notes: String? = null,
)

/**
 * Polyglot facade over [RuliteMcpClient] and [RuliteKnowledgeEngine] supporting all 4 runtime
 * language modes (`jvm-kotlin`, `jvm-java`, `typescript`, `python`).
 *
 * Uses native `rulite-mcp` `graph_ingest` whenever supported by the installed binary (`ts`, `jvm`,
 * `python` in `rulite-mcp 0.2.0+335377d1`). If a pinned binary rejects a language, transparently
 * extracts real symbol declarations & import edges (1-based lines) into `doc_ingest` + `rulite-sql`
 * (`codegraph_nodes` / `codegraph_edges`) for real MCP-backed lookup, 2-hop BFS blast-radius, and
 * hub fan-out deltas.
 */
class PolyglotCodegraphEngine(
    val client: RuliteMcpClient,
    val knowledge: RuliteKnowledgeEngine,
    private val binaryPath: Path,
) : AutoCloseable {

    private val mapper: JsonMapper = JsonMapper.builder().build()
    private var cachedBinaryVersion: String? = null
    private var tableSeq: Int = 0

    private var codegraphCalls: Int = 0
    private var blastRadiusCalls: Int = 0
    private var lookupCalls: Int = 0
    private var maxAffectedNodes: Int = 0

    @Synchronized
    fun binaryVersion(): String {
        cachedBinaryVersion?.let { return it }
        val desc = knowledge.describe()
        val version = desc.path("build").path("version").asString("").trim()
            .ifBlank { desc.path("version").asString("unknown") }
        cachedBinaryVersion = version
        return version
    }

    @Synchronized
    fun resetSessionMetrics() {
        codegraphCalls = 0
        blastRadiusCalls = 0
        lookupCalls = 0
        maxAffectedNodes = 0
    }

    @Synchronized
    fun ingest(
        repoDir: Path,
        language: String,
        forceDocSqlFallback: Boolean = false,
    ): PolyglotCodegraphHandle {
        val absDir = repoDir.toAbsolutePath().normalize()
        require(Files.isDirectory(absDir)) { "Codegraph root must be a directory: $absDir" }
        val normalizedLang = normalizeLanguage(language)
        val ingestLang = toNativeIngestLang(normalizedLang)

        if (!forceDocSqlFallback) {
            try {
                val res = client.execute(
                    "graph_ingest",
                    mapOf("path" to absDir.toString(), "lang" to ingestLang),
                )
                val handle = res.path("handle").asString("")
                    .ifBlank { throw RuliteMcpException("graph_ingest returned empty handle") }
                return PolyglotCodegraphHandle(
                    mode = CodegraphIngestMode.NATIVE_GRAPH_INGEST,
                    language = normalizedLang,
                    ingestLang = ingestLang,
                    handle = handle,
                    ingestedNodes = res.path("nodes").asInt(0),
                    ingestedEdges = res.path("edges").asInt(0),
                )
            } catch (e: RuliteMcpException) {
                if (!e.message.orEmpty().contains("unknown lang", ignoreCase = true)) {
                    throw e
                }
            }
        }
        return ingestDocSqlFallback(absDir, normalizedLang, ingestLang)
    }

    @Synchronized
    fun lookupSymbols(
        handle: PolyglotCodegraphHandle,
        name: String,
        exact: Boolean = false,
    ): List<RuliteCodeHint> {
        if (name.isBlank()) return emptyList()
        codegraphCalls++
        lookupCalls++
        return when (handle.mode) {
            CodegraphIngestMode.NATIVE_GRAPH_INGEST -> knowledge.lookupSymbols(handle.handle, name, exact)
            CodegraphIngestMode.DOC_SQL_FALLBACK -> lookupSqlSymbols(handle, name.trim(), exact)
        }
    }

    @Synchronized
    fun semanticSearch(
        handle: PolyglotCodegraphHandle,
        queryText: String,
        k: Int = 8,
        kinds: List<String>? = null,
    ): List<RuliteCodeHint> {
        if (queryText.isBlank() || k <= 0) return emptyList()
        codegraphCalls++
        return when (handle.mode) {
            CodegraphIngestMode.NATIVE_GRAPH_INGEST -> knowledge.semanticCodeSearch(handle.handle, queryText, k, kinds)
            CodegraphIngestMode.DOC_SQL_FALLBACK -> {
                val hits = knowledge.searchDocs(handle.handle, queryText, k = k, mode = "hybrid", kinds = kinds)
                hits.mapNotNull { hit -> lookupSqlById(handle, hit.id) }
            }
        }
    }

    @Synchronized
    fun blastRadius(
        handle: PolyglotCodegraphHandle,
        queryText: String,
        k: Int = 5,
        hops: Int = 2,
    ): BlastRadiusResult {
        if (queryText.isBlank()) return BlastRadiusResult(0, 0, emptyList())
        codegraphCalls++
        blastRadiusCalls++
        val result = when (handle.mode) {
            CodegraphIngestMode.NATIVE_GRAPH_INGEST -> knowledge.blastRadius(handle.handle, queryText, k, hops)
            CodegraphIngestMode.DOC_SQL_FALLBACK -> blastRadiusDocSql(handle, queryText, k, hops)
        }
        maxAffectedNodes = maxOf(maxAffectedNodes, result.affectedNodeCount)
        return result
    }

    @Synchronized
    fun summarize(handle: PolyglotCodegraphHandle): CodegraphSummary = when (handle.mode) {
        CodegraphIngestMode.NATIVE_GRAPH_INGEST -> {
            val report = knowledge.arcadeSummaryJson(handle.handle)
            val summary = report.path("summary")
            val topHubs = buildList {
                val arr = report.path("top_fans")
                if (arr.isArray) {
                    for (el in arr) {
                        add(
                            RuliteCodeHint(
                                name = el.path("name").asString(""),
                                kind = el.path("kind").asString(""),
                                path = el.path("path").asString(""),
                                line = el.path("line").asInt(0),
                                fanIn = el.path("fan_in").asInt(0),
                                fanOut = el.path("fan_out").asInt(0),
                            ),
                        )
                    }
                }
            }
            CodegraphSummary(
                nodes = summary.path("nodes").asInt(handle.ingestedNodes),
                edges = summary.path("edges").asInt(handle.ingestedEdges),
                sccCount = summary.path("scc_count").asInt(0),
                largestSccSize = summary.path("largest_scc_size").asInt(0),
                topHubs = topHubs,
            )
        }
        CodegraphIngestMode.DOC_SQL_FALLBACK -> summarizeSqlGraph(handle)
    }

    fun diffSnapshots(
        before: CodegraphSummary,
        after: CodegraphSummary,
        protectedHubPatterns: List<String> = emptyList(),
    ): CodegraphDelta {
        val beforeMaxFanOut = maxHubFanOut(before.topHubs, protectedHubPatterns)
        val afterMaxFanOut = maxHubFanOut(after.topHubs, protectedHubPatterns)
        return CodegraphDelta(
            nodesDelta = after.nodes - before.nodes,
            edgesDelta = after.edges - before.edges,
            sccCountDelta = after.sccCount - before.sccCount,
            largestSccSizeDelta = after.largestSccSize - before.largestSccSize,
            hubFanoutDelta = afterMaxFanOut - beforeMaxFanOut,
        )
    }

    @Synchronized
    fun buildReceipt(
        project: String,
        handle: PolyglotCodegraphHandle,
        hubFanoutDelta: Int,
        policy: CodegraphGatePolicy = CodegraphGatePolicy(),
        timestamp: Instant = Instant.now(),
        notes: String? = null,
    ): CodegraphReceipt {
        val failures = mutableListOf<String>()
        if (handle.ingestedNodes <= 0) failures += "ingested_nodes must be > 0"
        if (codegraphCalls < policy.minCodegraphCalls) {
            failures += "codegraph_calls=$codegraphCalls < min_codegraph_calls=${policy.minCodegraphCalls}"
        }
        if (policy.mandatoryTurn1BlastRadius && blastRadiusCalls < 1) {
            failures += "blast_radius_calls=$blastRadiusCalls < 1 (mandatory Turn 1)"
        }
        if (policy.maxBlastRadiusNodes != null && maxAffectedNodes > policy.maxBlastRadiusNodes) {
            failures += "max_affected_nodes=$maxAffectedNodes > max_blast_radius_nodes=${policy.maxBlastRadiusNodes}"
        }
        if (hubFanoutDelta > policy.maxHubFanoutDelta) {
            failures += "hub_fanout_delta=$hubFanoutDelta > max_hub_fanout_delta=${policy.maxHubFanoutDelta}"
        }
        val combinedNotes = buildList {
            if (!notes.isNullOrBlank()) add(Redactor.excerpt(notes.trim(), 240))
            if (failures.isNotEmpty()) add("violations: ${failures.joinToString("; ")}")
        }.joinToString(" | ").ifBlank { null }

        return CodegraphReceipt(
            schemaVersion = "1.0",
            project = project,
            language = handle.language,
            mcpBinaryVersion = binaryVersion(),
            ingestedNodes = handle.ingestedNodes,
            ingestedEdges = handle.ingestedEdges,
            codegraphCalls = codegraphCalls,
            blastRadiusCalls = blastRadiusCalls,
            lookupCalls = lookupCalls,
            maxAffectedNodes = maxAffectedNodes,
            hubFanoutDelta = hubFanoutDelta,
            passed = failures.isEmpty(),
            timestamp = timestamp.toString(),
            ingestMode = handle.mode.wireName,
            notes = combinedNotes,
        )
    }

    fun serializeReceipt(receipt: CodegraphReceipt): String {
        val node = linkedMapOf<String, Any?>(
            "schema_version" to receipt.schemaVersion,
            "project" to receipt.project,
            "language" to receipt.language,
            "mcp_binary_version" to receipt.mcpBinaryVersion,
            "ingested_nodes" to receipt.ingestedNodes,
            "ingested_edges" to receipt.ingestedEdges,
            "codegraph_calls" to receipt.codegraphCalls,
            "blast_radius_calls" to receipt.blastRadiusCalls,
            "lookup_calls" to receipt.lookupCalls,
            "max_affected_nodes" to receipt.maxAffectedNodes,
            "hub_fanout_delta" to receipt.hubFanoutDelta,
            "passed" to receipt.passed,
            "timestamp" to receipt.timestamp,
        )
        if (receipt.ingestMode != null) node["ingest_mode"] = receipt.ingestMode
        if (receipt.notes != null) node["notes"] = receipt.notes
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(node) + "\n"
    }

    fun writeReceipt(outputPath: Path, receipt: CodegraphReceipt): Path {
        val abs = outputPath.toAbsolutePath().normalize()
        abs.parent?.let { Files.createDirectories(it) }
        Files.writeString(abs, serializeReceipt(receipt))
        return abs
    }

    override fun close() {
        knowledge.close()
    }

    // ---- Doc + rulite-sql fallback for older binaries missing native parser support ----

    private data class ExtractedNode(val id: Int, val name: String, val kind: String, val path: String, val line: Int)
    private data class ExtractedEdge(val src: Int, val dst: Int, val kind: String)

    private fun ingestDocSqlFallback(
        root: Path,
        language: String,
        ingestLang: String,
    ): PolyglotCodegraphHandle {
        val (nodes, edges) = extractSourceGraph(root, language)
        val seq = ++tableSeq
        val nodesTable = "codegraph_nodes_$seq"
        val edgesTable = "codegraph_edges_$seq"

        client.execute(
            "sql_query",
            mapOf("sql" to "CREATE TABLE $nodesTable (id INTEGER, name TEXT, kind TEXT, path TEXT, line INTEGER)"),
        )
        client.execute(
            "sql_query",
            mapOf("sql" to "CREATE TABLE $edgesTable (src INTEGER, dst INTEGER, kind TEXT)"),
        )
        for (chunk in nodes.chunked(100)) {
            val vals = chunk.joinToString(",") { n ->
                "(${n.id}, '${sqlEscape(n.name)}', '${sqlEscape(n.kind)}', '${sqlEscape(n.path)}', ${n.line})"
            }
            client.execute("sql_query", mapOf("sql" to "INSERT INTO $nodesTable VALUES $vals"))
        }
        for (chunk in edges.chunked(150)) {
            val vals = chunk.joinToString(",") { e -> "(${e.src}, ${e.dst}, '${sqlEscape(e.kind)}')" }
            client.execute("sql_query", mapOf("sql" to "INSERT INTO $edgesTable VALUES $vals"))
        }

        val docs = if (nodes.isEmpty()) {
            listOf(RuliteDoc(id = "0", kind = "file", title = "empty", body = ""))
        } else {
            nodes.map { n ->
                RuliteDoc(
                    id = n.id.toString(),
                    kind = n.kind,
                    title = "${n.name} (${n.path})",
                    body = "${n.kind} ${n.name} declared in ${n.path}:${n.line}",
                    meta = n.path,
                )
            }
        }
        val docHandle = knowledge.ingestDocs(docs)
        return PolyglotCodegraphHandle(
            mode = CodegraphIngestMode.DOC_SQL_FALLBACK,
            language = language,
            ingestLang = ingestLang,
            handle = docHandle,
            nodesTable = nodesTable,
            edgesTable = edgesTable,
            ingestedNodes = nodes.size,
            ingestedEdges = edges.size,
        )
    }

    private fun lookupSqlSymbols(
        handle: PolyglotCodegraphHandle,
        query: String,
        exact: Boolean,
    ): List<RuliteCodeHint> {
        val nTable = handle.nodesTable ?: return emptyList()
        val eTable = handle.edgesTable ?: return emptyList()
        val allNodes = querySqlRows("SELECT id, name, kind, path, line FROM $nTable")
        val allEdges = querySqlRows("SELECT src, dst, kind FROM $eTable")
        val fanIn = mutableMapOf<Int, Int>()
        val fanOut = mutableMapOf<Int, Int>()
        for (e in allEdges) {
            val src = e.get(0)?.asInt() ?: continue
            val dst = e.get(1)?.asInt() ?: continue
            fanOut[src] = (fanOut[src] ?: 0) + 1
            fanIn[dst] = (fanIn[dst] ?: 0) + 1
        }
        val lower = query.lowercase()
        return allNodes.mapNotNull { row ->
            val id = row.get(0)?.asInt() ?: return@mapNotNull null
            val name = row.get(1)?.asString("") ?: return@mapNotNull null
            val matches = if (exact) name.equals(query, ignoreCase = false) else name.lowercase().contains(lower)
            if (!matches) return@mapNotNull null
            RuliteCodeHint(
                name = name,
                kind = row.get(2)?.asString("") ?: "",
                path = row.get(3)?.asString("") ?: "",
                line = row.get(4)?.asInt(0) ?: 0,
                fanIn = fanIn[id] ?: 0,
                fanOut = fanOut[id] ?: 0,
            )
        }.take(100)
    }

    private fun lookupSqlById(handle: PolyglotCodegraphHandle, idStr: String): RuliteCodeHint? {
        val id = idStr.toIntOrNull() ?: return null
        val nTable = handle.nodesTable ?: return null
        val row = querySqlRows("SELECT id, name, kind, path, line FROM $nTable WHERE id = $id").firstOrNull()
            ?: return null
        return RuliteCodeHint(
            name = row.get(1)?.asString("") ?: "",
            kind = row.get(2)?.asString("") ?: "",
            path = row.get(3)?.asString("") ?: "",
            line = row.get(4)?.asInt(0) ?: 0,
        )
    }

    private fun blastRadiusDocSql(
        handle: PolyglotCodegraphHandle,
        queryText: String,
        k: Int,
        hops: Int,
    ): BlastRadiusResult {
        val nTable = handle.nodesTable ?: return BlastRadiusResult(0, 0, emptyList())
        val eTable = handle.edgesTable ?: return BlastRadiusResult(0, 0, emptyList())
        val seedIds = knowledge.searchDocs(handle.handle, queryText, k = k.coerceIn(1, 100), mode = "hybrid")
            .mapNotNull { it.id.toIntOrNull() }
            .distinct()
        if (seedIds.isEmpty()) return BlastRadiusResult(0, 0, emptyList())

        val visited = linkedSetOf<Int>()
        var frontier = seedIds.toSet()
        visited.addAll(frontier)
        val safeHops = hops.coerceIn(0, 16)
        repeat(safeHops) {
            if (frontier.isEmpty()) return@repeat
            val next = linkedSetOf<Int>()
            for (nid in frontier) {
                // Separate queries because rulite-sql L3 subset supports AND-only WHERE (no OR).
                for (row in querySqlRows("SELECT dst FROM $eTable WHERE src = $nid")) {
                    val dst = row.get(0)?.asInt() ?: continue
                    if (visited.add(dst)) next.add(dst)
                }
                for (row in querySqlRows("SELECT src FROM $eTable WHERE dst = $nid")) {
                    val src = row.get(0)?.asInt() ?: continue
                    if (visited.add(src)) next.add(src)
                }
            }
            frontier = next
        }

        val allNodes = querySqlRows("SELECT id, name, kind, path, line FROM $nTable")
        val allEdges = querySqlRows("SELECT src, dst FROM $eTable")
        val fanIn = mutableMapOf<Int, Int>()
        val fanOut = mutableMapOf<Int, Int>()
        for (e in allEdges) {
            val s = e.get(0)?.asInt() ?: continue
            val d = e.get(1)?.asInt() ?: continue
            fanOut[s] = (fanOut[s] ?: 0) + 1
            fanIn[d] = (fanIn[d] ?: 0) + 1
        }
        val byId = allNodes.associateBy { it.get(0)?.asInt(-1) ?: -1 }
        val hints = visited.mapNotNull { id ->
            val row = byId[id] ?: return@mapNotNull null
            RuliteCodeHint(
                name = row.get(1)?.asString("") ?: "",
                kind = row.get(2)?.asString("") ?: "",
                path = row.get(3)?.asString("") ?: "",
                line = row.get(4)?.asInt(0) ?: 0,
                fanIn = fanIn[id] ?: 0,
                fanOut = fanOut[id] ?: 0,
            )
        }.take(40)
        return BlastRadiusResult(seedCount = seedIds.size, affectedNodeCount = visited.size, nodes = hints)
    }

    private fun summarizeSqlGraph(handle: PolyglotCodegraphHandle): CodegraphSummary {
        val nTable = handle.nodesTable ?: return CodegraphSummary(0, 0, 0, 0, emptyList())
        val eTable = handle.edgesTable ?: return CodegraphSummary(0, 0, 0, 0, emptyList())
        val nodeRows = querySqlRows("SELECT id, name, kind, path, line FROM $nTable")
        val edgeRows = querySqlRows("SELECT src, dst FROM $eTable")

        val adj = mutableMapOf<Int, MutableSet<Int>>()
        val fanIn = mutableMapOf<Int, Int>()
        val fanOut = mutableMapOf<Int, Int>()
        val allIds = mutableSetOf<Int>()
        for (r in nodeRows) {
            val id = r.get(0)?.asInt() ?: continue
            allIds.add(id)
        }
        for (e in edgeRows) {
            val s = e.get(0)?.asInt() ?: continue
            val d = e.get(1)?.asInt() ?: continue
            adj.getOrPut(s) { mutableSetOf() }.add(d)
            fanOut[s] = (fanOut[s] ?: 0) + 1
            fanIn[d] = (fanIn[d] ?: 0) + 1
        }
        val sccs = tarjanSccs(allIds, adj).filter { it.size > 1 }
        val largest = sccs.maxOfOrNull { it.size } ?: 0
        val hubs = nodeRows.mapNotNull { r ->
            val id = r.get(0)?.asInt() ?: return@mapNotNull null
            RuliteCodeHint(
                name = r.get(1)?.asString("") ?: "",
                kind = r.get(2)?.asString("") ?: "",
                path = r.get(3)?.asString("") ?: "",
                line = r.get(4)?.asInt(0) ?: 0,
                fanIn = fanIn[id] ?: 0,
                fanOut = fanOut[id] ?: 0,
            )
        }.sortedByDescending { it.fanIn + it.fanOut }.take(50)
        return CodegraphSummary(
            nodes = nodeRows.size,
            edges = edgeRows.size,
            sccCount = sccs.size,
            largestSccSize = largest,
            topHubs = hubs,
        )
    }

    private fun querySqlRows(sql: String): List<JsonNode> {
        val res = client.execute("sql_query", mapOf("sql" to sql))
        val rows = res.path("rows")
        return buildList {
            if (rows.isArray) {
                for (r in rows) add(r)
            }
        }
    }

    private fun extractSourceGraph(root: Path, language: String): Pair<List<ExtractedNode>, List<ExtractedEdge>> {
        val allowedExts = when (language) {
            "jvm-kotlin" -> setOf("kt", "java")
            "jvm-java" -> setOf("java", "kt")
            "typescript" -> setOf("ts", "tsx", "js", "jsx")
            "python" -> setOf("py")
            else -> setOf("kt", "java", "ts", "tsx", "py")
        }
        val files = buildList {
            Files.walk(root).use { stream ->
                stream.filter { p ->
                    p.isRegularFile() &&
                        p.extension.lowercase() in allowedExts &&
                        !isIgnoredPath(root.relativize(p).toString())
                }.sorted().forEach { add(it) }
            }
        }

        val nodes = mutableListOf<ExtractedNode>()
        val fileNodeIds = mutableMapOf<String, Int>()
        val rawImports = mutableListOf<Pair<Int, String>>()
        val stemIndex = mutableMapOf<String, MutableList<Int>>()
        var nextId = 1

        for (file in files) {
            val rel = root.relativize(file).toString().replace('\\', '/')
            val fileId = nextId++
            nodes += ExtractedNode(fileId, file.fileName.toString(), "file", rel, 1)
            fileNodeIds[rel] = fileId
            val stem = rel.substringBeforeLast('.').substringAfterLast('/')
            stemIndex.getOrPut(stem) { mutableListOf() }.add(fileId)
            val dotted = rel.substringBeforeLast('.').replace('/', '.')
            stemIndex.getOrPut(dotted) { mutableListOf() }.add(fileId)

            val content = runCatching { Files.readString(file) }.getOrDefault("")
            val lines = content.lines()
            var inTypeChecking = false
            for ((idx, rawLine) in lines.withIndex()) {
                val lineNo = idx + 1
                val line = rawLine.trim()
                if (language == "python") {
                    if (TYPE_CHECKING_IF_REGEX.matches(line)) {
                        inTypeChecking = true
                        continue
                    } else if (inTypeChecking && rawLine.isNotBlank() && !rawLine.first().isWhitespace()) {
                        inTypeChecking = false
                    }
                }
                extractSymbol(file.extension.lowercase(), line)?.let { (kind, name) ->
                    val symId = nextId++
                    nodes += ExtractedNode(symId, name, kind, rel, lineNo)
                    rawImports += symId to "__contains__:$fileId"
                }
                if (!(language == "python" && inTypeChecking)) {
                    extractImportTarget(file.extension.lowercase(), line)?.let { target ->
                        rawImports += fileId to target
                    }
                }
            }
        }

        val edges = mutableListOf<ExtractedEdge>()
        val seenEdges = mutableSetOf<Triple<Int, Int, String>>()
        for ((src, target) in rawImports) {
            if (target.startsWith("__contains__:")) {
                val fileId = target.removePrefix("__contains__:").toInt()
                val edge = Triple(fileId, src, "uses")
                if (seenEdges.add(edge)) edges += ExtractedEdge(edge.first, edge.second, edge.third)
                continue
            }
            val cleaned = target.removePrefix("./").removePrefix("../")
                .removeSuffix(".js").removeSuffix(".ts").removeSuffix(".tsx").removeSuffix(".py")
            val candidateStem = cleaned.substringAfterLast('/').substringAfterLast('.')
            val dstIds = stemIndex[cleaned.replace('/', '.')]
                ?: stemIndex[candidateStem]
                ?: emptyList()
            for (dst in dstIds) {
                if (dst != src) {
                    val edge = Triple(src, dst, "imports")
                    if (seenEdges.add(edge)) edges += ExtractedEdge(edge.first, edge.second, edge.third)
                }
            }
        }
        return nodes to edges
    }

    private fun extractSymbol(ext: String, line: String): Pair<String, String>? = when (ext) {
        "ts", "tsx", "js", "jsx" -> {
            TS_TYPE_REGEX.find(line)?.let { "type" to it.groupValues[1] }
                ?: TS_FN_REGEX.find(line)?.let { "function" to it.groupValues[1] }
        }
        "py" -> {
            PY_CLASS_REGEX.find(line)?.let { "type" to it.groupValues[1] }
                ?: PY_DEF_REGEX.find(line)?.let { "function" to it.groupValues[1] }
        }
        "kt", "java" -> {
            JVM_TYPE_REGEX.find(line)?.let { "type" to it.groupValues[1] }
                ?: JVM_FN_REGEX.find(line)?.let { m ->
                    val fnName = m.groupValues[1].ifBlank { m.groupValues[2] }
                    if (fnName.isNotBlank() && fnName !in JVM_CONTROL_KEYWORDS) "function" to fnName else null
                }
        }
        else -> null
    }

    private fun extractImportTarget(ext: String, line: String): String? = when (ext) {
        "ts", "tsx", "js", "jsx" -> TS_IMPORT_REGEX.find(line)?.groupValues?.getOrNull(1)
        "py" -> PY_IMPORT_FROM_REGEX.find(line)?.groupValues?.getOrNull(1)
            ?: PY_IMPORT_REGEX.find(line)?.groupValues?.getOrNull(1)
        "kt", "java" -> JVM_IMPORT_REGEX.find(line)?.groupValues?.getOrNull(1)
        else -> null
    }

    private fun isIgnoredPath(rel: String): Boolean {
        val parts = rel.replace('\\', '/').split('/')
        return parts.any { it in IGNORED_DIRS }
    }

    private fun sqlEscape(value: String): String =
        value.replace("'", "''").replace("\n", " ").replace("\r", " ")

    private fun maxHubFanOut(hubs: List<RuliteCodeHint>, protectedPatterns: List<String>): Int {
        if (hubs.isEmpty()) return 0
        if (protectedPatterns.isEmpty()) return hubs.maxOf { it.fanOut }
        val filtered = hubs.filter { h ->
            protectedPatterns.any { pat -> h.name.contains(pat, ignoreCase = true) || h.path.contains(pat, ignoreCase = true) }
        }
        return (if (filtered.isNotEmpty()) filtered else hubs).maxOf { it.fanOut }
    }

    private fun tarjanSccs(nodes: Set<Int>, adj: Map<Int, Set<Int>>): List<List<Int>> {
        var index = 0
        val indices = mutableMapOf<Int, Int>()
        val lowlink = mutableMapOf<Int, Int>()
        val onStack = mutableSetOf<Int>()
        val stack = ArrayDeque<Int>()
        val result = mutableListOf<List<Int>>()

        fun strongConnect(v: Int) {
            indices[v] = index
            lowlink[v] = index
            index++
            stack.addLast(v)
            onStack.add(v)
            for (w in adj[v].orEmpty()) {
                if (w !in indices) {
                    strongConnect(w)
                    lowlink[v] = minOf(lowlink[v]!!, lowlink[w]!!)
                } else if (w in onStack) {
                    lowlink[v] = minOf(lowlink[v]!!, indices[w]!!)
                }
            }
            if (lowlink[v] == indices[v]) {
                val scc = mutableListOf<Int>()
                do {
                    val w = stack.removeLast()
                    onStack.remove(w)
                    scc.add(w)
                } while (w != v)
                result.add(scc)
            }
        }

        for (v in nodes) {
            if (v !in indices) strongConnect(v)
        }
        return result
    }

    companion object {
        private val IGNORED_DIRS = setOf(".git", "target", "node_modules", "__pycache__", ".pytest_cache", ".dogfood-venv", "dist", "build")
        private val TS_TYPE_REGEX = Regex("^(?:export\\s+)?(?:abstract\\s+)?(?:class|interface|type|enum)\\s+([A-Za-z_][A-Za-z0-9_]*)")
        private val TS_FN_REGEX = Regex("^(?:export\\s+)?(?:async\\s+)?function\\s+([A-Za-z_][A-Za-z0-9_]*)")
        private val TS_IMPORT_REGEX = Regex("""^(?:import|export)\s+(?:type\s+)?(?:.*?from\s+)?["']([^"']+)["']""")
        private val PY_CLASS_REGEX = Regex("^class\\s+([A-Za-z_][A-Za-z0-9_]*)")
        private val PY_DEF_REGEX = Regex("^(?:async\\s+)?def\\s+([A-Za-z_][A-Za-z0-9_]*)")
        private val PY_IMPORT_FROM_REGEX = Regex("^from\\s+(\\.?[A-Za-z0-9_.]+)\\s+import\\s+")
        private val PY_IMPORT_REGEX = Regex("^import\\s+([A-Za-z0-9_.]+)")
        private val TYPE_CHECKING_IF_REGEX = Regex("^if\\s+TYPE_CHECKING\\s*:")
        private val JVM_TYPE_REGEX = Regex("^(?:public|private|protected|internal|abstract|sealed|data|final|open|\\s)*(?:class|interface|enum|record|object)\\s+([A-Za-z_][A-Za-z0-9_]*)")
        private val JVM_FN_REGEX = Regex("^(?:public|private|protected|internal|suspend|override|static|final|\\s)*(?:fun\\s+([A-Za-z_][A-Za-z0-9_]*)|[A-Za-z0-9_<>\\[\\],?]+\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\()")
        private val JVM_IMPORT_REGEX = Regex("^import\\s+(?:static\\s+)?([A-Za-z0-9_.]+)")
        private val JVM_CONTROL_KEYWORDS = setOf("if", "for", "while", "switch", "catch", "return", "throw", "new", "super", "this")

        fun normalizeLanguage(raw: String): String = when (raw.trim().lowercase()) {
            "jvm-kotlin", "kotlin", "kt" -> "jvm-kotlin"
            "jvm-java", "java", "jvm" -> "jvm-java"
            "typescript", "ts" -> "typescript"
            "python", "py" -> "python"
            else -> throw IllegalArgumentException(
                "Unsupported runtime language '$raw' (expected jvm-kotlin, jvm-java, typescript, or python)",
            )
        }

        /** Maps canonical runtime language mode to live `rulite-mcp` `graph_ingest` `lang` arg. */
        fun toNativeIngestLang(raw: String): String = when (normalizeLanguage(raw)) {
            "jvm-kotlin", "jvm-java" -> "jvm"
            "typescript" -> "ts"
            "python" -> "python"
            else -> error("unreachable")
        }

        fun open(
            explicitPath: Path? = null,
            killSwitch: KillSwitch,
            timeout: Duration = Duration.ofSeconds(15),
            env: (String) -> String? = System::getenv,
        ): PolyglotCodegraphEngine {
            val resolved = RuliteKnowledgeEngine.resolveBinaryPath(explicitPath, env)
                ?: throw RuliteMcpException(
                    "rulite-mcp binary not found (set ${RuliteKnowledgeEngine.BIN_ENV} or run scripts/build-rulite-mcp.sh)",
                )
            val client = RuliteMcpClient.start(resolved, killSwitch = killSwitch, timeout = timeout, rows = 0)
            return try {
                val knowledge = RuliteKnowledgeEngine(client, resolved)
                val engine = PolyglotCodegraphEngine(client, knowledge, resolved)
                engine.binaryVersion()
                engine
            } catch (e: Exception) {
                runCatching { client.close() }
                throw e
            }
        }
    }
}
