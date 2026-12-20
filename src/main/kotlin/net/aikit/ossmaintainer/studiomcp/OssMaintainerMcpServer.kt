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

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import net.aikit.ossmaintainer.dogfood.MaintainerConfig
import net.aikit.ossmaintainer.dogfood.RuntimeDriftDetector
import net.aikit.ossmaintainer.dogfood.SelfRebuildDogfoodOrchestrator
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.Redactor
import net.aikit.ossmaintainer.learning.CrossFrameworkLearningEngine
import net.aikit.ossmaintainer.learning.LearningConstants
import net.aikit.ossmaintainer.registry.PairRegistry
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Inbound MCP Server (`oss-maintainer-mcp`) exposing 6 deterministic tools to
 * AI Kit Studio (`POST /mcp-servers`), `aikit-bridge`, and coding agents over:
 * - Stdio JSON-RPC 2.0 (`serveStdio`)
 * - Streamable HTTP (`startHttpServer` / `serveHttp` at `POST /mcp`)
 */
class OssMaintainerMcpServer(
    private val repoRoot: Path = Path.of("."),
    private val orchestrator: SelfRebuildDogfoodOrchestrator = SelfRebuildDogfoodOrchestrator(),
    private val killSwitch: KillSwitch? = null,
    private val serverName: String = SERVER_NAME,
    private val serverVersion: String = SERVER_VERSION,
) {
    private val mapper: JsonMapper = JsonMapper.builder().build()

    class HttpServerHandle internal constructor(
        private val server: HttpServer,
        val host: String,
        val port: Int,
        val path: String,
    ) : AutoCloseable {
        val url: String = "http://$host:$port$path"
        override fun close() {
            server.stop(0)
        }
    }

    fun serveStdio(input: InputStream = System.`in`, output: OutputStream = System.out) {
        val reader = BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(output, StandardCharsets.UTF_8))
        while (true) {
            val line = reader.readLine() ?: break
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val responseJson = handleJsonRpcMessage(trimmed) ?: continue
            writer.write(responseJson)
            writer.newLine()
            writer.flush()
        }
    }

    fun startHttpServer(
        host: String = "127.0.0.1",
        port: Int = 8788,
        path: String = "/mcp",
        bearerToken: CharArray? = null,
    ): HttpServerHandle {
        val normalizedPath = if (path.startsWith('/')) path else "/$path"
        val expectedTokenBytes = bearerToken?.let { String(it).toByteArray(StandardCharsets.UTF_8) }
        val server = HttpServer.create(InetSocketAddress(host, port), 0)
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.createContext(normalizedPath) { exchange ->
            handleHttpExchange(exchange, expectedTokenBytes)
        }
        server.start()
        val actualPort = server.address.port
        return HttpServerHandle(server, host, actualPort, normalizedPath)
    }

    fun serveHttp(
        host: String = "127.0.0.1",
        port: Int = 8788,
        path: String = "/mcp",
        bearerToken: CharArray? = null,
    ) {
        startHttpServer(host, port, path, bearerToken).use { handle ->
            System.err.println("oss-maintainer-mcp listening on ${handle.url}")
            val shutdown = java.util.concurrent.CountDownLatch(1)
            Runtime.getRuntime().addShutdownHook(Thread { shutdown.countDown() })
            try {
                shutdown.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    internal fun handleJsonRpcMessage(rawJson: String): String? {
        val request = try {
            mapper.readTree(rawJson)
        } catch (_: Exception) {
            return errorResponse(null, -32700, "Parse error: invalid JSON")
        }
        if (!request.isObject) {
            return errorResponse(null, -32600, "Invalid Request: expected JSON object")
        }

        val idNode = request.get("id")
        val isNotification = idNode == null || idNode.isMissingNode || idNode.isNull
        val method = request.path("method").asString("")
        val params = request.get("params") ?: mapper.createObjectNode()

        if (isNotification) {
            return null
        }

        return when (method) {
            "initialize" -> {
                val requestedVersion = params.path("protocolVersion").asString("")
                val negotiated = negotiateProtocolVersion(requestedVersion)
                val result = linkedMapOf<String, Any?>(
                    "protocolVersion" to negotiated,
                    "capabilities" to linkedMapOf(
                        "tools" to linkedMapOf("listChanged" to false),
                    ),
                    "serverInfo" to linkedMapOf(
                        "name" to serverName,
                        "version" to serverVersion,
                    ),
                    "instructions" to "OSS Maintainer Polyglot Harness MCP server exposing 6 deterministic osm.* tools for the 7 registered upstream/fork pairs.",
                )
                successResponse(idNode, result)
            }

            "ping" -> successResponse(idNode, emptyMap<String, Any>())

            "tools/list" -> successResponse(idNode, linkedMapOf("tools" to toolDescriptors()))

            "tools/call" -> {
                val toolName = params.path("name").asString("").trim()
                val argsNode = params.get("arguments") ?: mapper.createObjectNode()
                if (toolName.isEmpty()) {
                    return errorResponse(idNode, -32602, "Invalid params: missing tool name")
                }
                if (toolName !in EXPOSED_TOOLS) {
                    return errorResponse(idNode, -32602, "Unknown tool '$toolName'")
                }
                val toolResult = try {
                    executeTool(toolName, argsNode)
                } catch (e: IllegalArgumentException) {
                    buildToolError(Redactor.excerpt(e.message ?: "invalid arguments", 240))
                } catch (e: Exception) {
                    buildToolError("Tool '$toolName' failed: ${Redactor.excerpt(e.message ?: e.javaClass.simpleName, 240)}")
                }
                successResponse(idNode, toolResult)
            }

            else -> errorResponse(idNode, -32601, "Method not found: $method")
        }
    }

    private fun handleHttpExchange(exchange: HttpExchange, expectedTokenBytes: ByteArray?) {
        try {
            exchange.responseHeaders.add("Cache-Control", "no-store")
            if (expectedTokenBytes != null && expectedTokenBytes.isNotEmpty()) {
                val authHeader = exchange.requestHeaders.getFirst("Authorization")?.trim().orEmpty()
                val provided = if (authHeader.startsWith("Bearer ", ignoreCase = true)) {
                    authHeader.substring(7).trim().toByteArray(StandardCharsets.UTF_8)
                } else {
                    ByteArray(0)
                }
                if (!MessageDigest.isEqual(expectedTokenBytes, provided)) {
                    writeHttpBytes(exchange, 401, "application/json", """{"error":"unauthorized"}""".toByteArray(StandardCharsets.UTF_8))
                    return
                }
            }

            when (exchange.requestMethod.uppercase()) {
                "DELETE" -> {
                    exchange.sendResponseHeaders(204, -1)
                }

                "POST" -> {
                    val bodyBytes = exchange.requestBody.readNBytes(MAX_HTTP_BODY_BYTES + 1)
                    if (bodyBytes.size > MAX_HTTP_BODY_BYTES) {
                        writeHttpBytes(exchange, 413, "application/json", """{"error":"payload_too_large"}""".toByteArray(StandardCharsets.UTF_8))
                        return
                    }
                    val body = String(bodyBytes, StandardCharsets.UTF_8)
                    val sessionId = exchange.requestHeaders.getFirst("Mcp-Session-Id")?.takeIf { it.isNotBlank() }
                        ?: UUID.randomUUID().toString()
                    exchange.responseHeaders.add("Mcp-Session-Id", sessionId)
                    exchange.responseHeaders.add("MCP-Protocol-Version", DEFAULT_PROTOCOL_VERSION)

                    val responseJson = handleJsonRpcMessage(body)
                    if (responseJson == null) {
                        exchange.sendResponseHeaders(202, -1)
                    } else {
                        writeHttpBytes(exchange, 200, "application/json", responseJson.toByteArray(StandardCharsets.UTF_8))
                    }
                }

                else -> {
                    exchange.responseHeaders.add("Allow", "POST, DELETE")
                    writeHttpBytes(exchange, 405, "application/json", """{"error":"method_not_allowed"}""".toByteArray(StandardCharsets.UTF_8))
                }
            }
        } finally {
            exchange.close()
        }
    }

    private fun writeHttpBytes(exchange: HttpExchange, status: Int, contentType: String, bytes: ByteArray) {
        exchange.responseHeaders.add("Content-Type", contentType)
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun executeTool(name: String, args: JsonNode): Map<String, Any?> {
        return when (name) {
            TOOL_LIST_PAIRS -> toolListPairs(args)
            TOOL_DETECT_DRIFT -> toolDetectDrift(args)
            TOOL_DOGFOOD_SELFCHECK -> toolRunDogfood(args, mode = SelfRebuildDogfoodOrchestrator.MODE_SELFCHECK)
            TOOL_SELF_REBUILD_RERUN -> toolRunDogfood(args, mode = SelfRebuildDogfoodOrchestrator.MODE_REBUILD_AND_RERUN)
            TOOL_CROSS_COMPARE -> toolCrossCompare(args)
            TOOL_QUERY_LESSONS -> toolQueryLessons(args)
            else -> throw IllegalArgumentException("Unsupported tool '$name'")
        }
    }

    private fun toolListPairs(args: JsonNode): Map<String, Any?> {
        val registry = PairRegistry.load(repoRoot.resolve("registry.yaml"))
        val projectFilter = args.path("project").asString("").trim()
        val selectedPairs = if (projectFilter.isEmpty() || projectFilter == "all") {
            registry.pairs
        } else {
            listOf(registry.pairById(projectFilter))
        }
        val pairDetails = selectedPairs.map { pair ->
            val cfg = MaintainerConfig.loadForProject(repoRoot, pair.id)
            val manifest = RuntimeDriftDetector.loadManifest(
                path = repoRoot.resolve(pair.runtimeManifest),
                project = pair.id,
                runtimeName = cfg.dogfood.runtimeName,
            )
            val adapter = registry.adapterFor(pair)
            linkedMapOf<String, Any?>(
                "id" to pair.id,
                "language" to pair.language,
                "lang_tag" to pair.langTag,
                "upstream_repo" to pair.upstreamRepo,
                "fork_repo" to pair.forkRepo,
                "guild" to pair.guild,
                "adapter" to linkedMapOf(
                    "build_test_cmd" to registry.effectiveBuildTestCmd(pair),
                    "lint_format_cmd" to registry.effectiveLintFormatCmd(pair),
                    "arcade_language" to adapter.arcadeLanguage,
                ),
                "custom_gates" to pair.customGates,
                "runtime_manifest" to linkedMapOf(
                    "status" to manifest.status,
                    "generation" to manifest.generation,
                    "installed_fork_sha" to manifest.installedForkSha,
                    "last_known_good_sha" to manifest.lastKnownGoodSha,
                    "last_known_good_generation" to manifest.lastKnownGoodGeneration,
                ),
            )
        }
        val totalCustomGates = registry.pairs.sumOf { it.customGates.size }
        val payload = linkedMapOf<String, Any?>(
            "schema_version" to registry.schemaVersion,
            "pair_count" to pairDetails.size,
            "vital_gates" to registry.vitalGates.allGateIds(),
            "extended_gates" to listOf(
                registry.extendedGates.publicApiCompat.id,
                registry.extendedGates.supplychainHygiene.id,
            ),
            "custom_gate_count" to totalCustomGates,
            "pairs" to pairDetails,
        )
        return buildToolSuccess(payload)
    }

    private fun toolDetectDrift(args: JsonNode): Map<String, Any?> {
        val projectFilter = args.path("project").asString("").trim()
        val forkDir = args.path("fork_dir").asString("").trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) }
        val targets = if (projectFilter.isEmpty() || projectFilter == "all") {
            MaintainerConfig.KNOWN_PROJECT_IDS.sorted()
        } else {
            require(projectFilter in MaintainerConfig.KNOWN_PROJECT_IDS) {
                "Unknown project '$projectFilter'. Expected one of ${MaintainerConfig.KNOWN_PROJECT_IDS}"
            }
            listOf(projectFilter)
        }
        val results = targets.map { project ->
            val cfg = MaintainerConfig.loadForProject(repoRoot, project)
            val report = orchestrator.execute(
                config = cfg,
                mode = SelfRebuildDogfoodOrchestrator.MODE_DETECT_DRIFT,
                repoRoot = repoRoot,
                forkDir = if (targets.size == 1) forkDir else null,
                dryRun = true,
            )
            linkedMapOf<String, Any?>(
                "project" to report.project,
                "runtime_name" to report.runtimeName,
                "has_drift" to report.drift.hasDrift,
                "primary_reason" to report.drift.primaryReason.name,
                "reasons" to report.drift.reasons.map { it.name },
                "current_generation" to report.drift.currentGeneration,
                "manifest_status" to report.manifestStatus,
                "installed_fork_sha" to report.drift.installedForkSha,
                "live_fork_sha" to report.drift.liveForkSha,
            )
        }
        return buildToolSuccess(
            linkedMapOf(
                "project_count" to results.size,
                "reports" to results,
            ),
        )
    }

    private fun toolRunDogfood(args: JsonNode, mode: String): Map<String, Any?> {
        killSwitch?.check()
        val project = args.path("project").asString("").trim()
        require(project.isNotEmpty()) { "Missing required parameter 'project'" }
        val forkDir = args.path("fork_dir").asString("").trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) }
        val dryRun = if (args.has("dry_run") && !args.path("dry_run").isNull) {
            args.path("dry_run").asBoolean(true)
        } else {
            true
        }
        val cfg = MaintainerConfig.loadForProject(repoRoot, project)
        val report = orchestrator.execute(
            config = cfg,
            mode = mode,
            repoRoot = repoRoot,
            forkDir = forkDir,
            dryRun = dryRun,
        )
        val structured = mapper.readTree(orchestrator.renderReportJson(report))
        return linkedMapOf(
            "content" to listOf(
                linkedMapOf("type" to "text", "text" to mapper.writeValueAsString(structured)),
            ),
            "structuredContent" to structured,
            "isError" to (!dryRun && !report.allBlockingGatesPassed),
        )
    }

    private fun toolCrossCompare(args: JsonNode): Map<String, Any?> {
        val projectFilter = args.path("project").asString("all").trim().ifEmpty { "all" }
        val report = CrossFrameworkLearningEngine.generateReport(repoRoot, projectFilter)
        val structured = mapper.readTree(CrossFrameworkLearningEngine.renderJson(report))
        return linkedMapOf(
            "content" to listOf(
                linkedMapOf("type" to "text", "text" to mapper.writeValueAsString(structured)),
            ),
            "structuredContent" to structured,
            "isError" to false,
        )
    }

    private fun toolQueryLessons(args: JsonNode): Map<String, Any?> {
        val projectFilter = args.path("project").asString("all").trim().ifEmpty { "all" }
        val langFamilyFilter = args.path("language_family").asString("").trim().uppercase()
        val problemFilter = args.path("problem_id").asString("").trim()
        val gateFilter = args.path("gate_id").asString("").trim()

        val state = CrossFrameworkLearningEngine.loadState(repoRoot, projectFilter)
        val sharedLessons = CrossFrameworkLearningEngine.buildSharedLessonIndex(
            lessonsByProject = state.lessonsByProject,
            xrefByProject = state.xrefByProject,
        )
        val filteredLessons = sharedLessons.filter { lesson ->
            val matchesLang = if (langFamilyFilter.isEmpty()) {
                true
            } else {
                lesson.sourceProjects.any { p ->
                    LearningConstants.PAIRS_BY_ID[p]?.languageFamily?.equals(langFamilyFilter, ignoreCase = true) == true
                } || lesson.applicableProjects.any { p ->
                    LearningConstants.PAIRS_BY_ID[p]?.languageFamily?.equals(langFamilyFilter, ignoreCase = true) == true
                }
            }
            val matchesProblem = problemFilter.isEmpty() || lesson.problemId.equals(problemFilter, ignoreCase = true)
            val matchesGate = gateFilter.isEmpty() || lesson.gateIds.any { it.equals(gateFilter, ignoreCase = true) }
            matchesLang && matchesProblem && matchesGate
        }

        val matchingXrefs = mutableListOf<Map<String, Any?>>()
        for ((proj, xrefFile) in state.xrefByProject.toSortedMap()) {
            if (langFamilyFilter.isNotEmpty() &&
                LearningConstants.PAIRS_BY_ID[proj]?.languageFamily?.equals(langFamilyFilter, ignoreCase = true) != true
            ) {
                continue
            }
            for (entry in xrefFile.entries) {
                val matchesProblem = problemFilter.isEmpty() || entry.problemIds.any { it.equals(problemFilter, ignoreCase = true) }
                val matchesGate = gateFilter.isEmpty() || entry.gateIds.any { it.equals(gateFilter, ignoreCase = true) }
                if (matchesProblem && matchesGate) {
                    matchingXrefs += linkedMapOf(
                        "project" to proj,
                        "xref_id" to entry.xrefId,
                        "upstream_issue" to entry.upstreamIssue,
                        "issue_state" to entry.issueState,
                        "status" to entry.status,
                        "problem_ids" to entry.problemIds,
                        "gate_ids" to entry.gateIds,
                        "lesson_ids" to entry.lessonIds,
                        "fork_prs" to entry.forkPrs,
                        "arcade_prs" to entry.arcadePrs,
                    )
                }
            }
        }

        val payload = linkedMapOf<String, Any?>(
            "filters" to linkedMapOf(
                "project" to projectFilter,
                "language_family" to langFamilyFilter.ifEmpty { null },
                "problem_id" to problemFilter.ifEmpty { null },
                "gate_id" to gateFilter.ifEmpty { null },
            ),
            "lesson_count" to filteredLessons.size,
            "xref_count" to matchingXrefs.size,
            "lessons" to filteredLessons.map { l ->
                linkedMapOf(
                    "lesson_id" to l.lessonId,
                    "problem_id" to l.problemId,
                    "scope" to l.scope,
                    "title" to l.title,
                    "invariant" to l.invariant,
                    "gate_ids" to l.gateIds,
                    "source_projects" to l.sourceProjects,
                    "applicable_projects" to l.applicableProjects,
                    "guild_channels" to l.guildChannels,
                    "linked_xref_ids" to l.linkedXrefIds,
                )
            },
            "xref_entries" to matchingXrefs,
        )
        return buildToolSuccess(payload)
    }

    private fun buildToolSuccess(payload: Any): Map<String, Any?> {
        val node = mapper.valueToTree<JsonNode>(payload)
        return linkedMapOf(
            "content" to listOf(
                linkedMapOf("type" to "text", "text" to mapper.writeValueAsString(node)),
            ),
            "structuredContent" to node,
            "isError" to false,
        )
    }

    private fun buildToolError(message: String): Map<String, Any?> {
        return linkedMapOf(
            "content" to listOf(
                linkedMapOf("type" to "text", "text" to message),
            ),
            "isError" to true,
        )
    }

    private fun successResponse(idNode: JsonNode, result: Any): String {
        val payload = linkedMapOf<String, Any?>(
            "jsonrpc" to "2.0",
            "id" to idNode,
            "result" to result,
        )
        return mapper.writeValueAsString(payload)
    }

    private fun errorResponse(idNode: JsonNode?, code: Int, message: String): String {
        val payload = linkedMapOf<String, Any?>(
            "jsonrpc" to "2.0",
            "id" to idNode,
            "error" to linkedMapOf(
                "code" to code,
                "message" to message,
            ),
        )
        return mapper.writeValueAsString(payload)
    }

    companion object {
        const val SERVER_NAME = "oss-maintainer-mcp"
        const val SERVER_VERSION = "0.1.0"
        const val DEFAULT_PROTOCOL_VERSION = "2025-06-18"
        val SUPPORTED_PROTOCOL_VERSIONS = listOf("2025-06-18", "2025-03-26", "2024-11-05")
        private const val MAX_HTTP_BODY_BYTES = 1_048_576

        const val TOOL_LIST_PAIRS = "osm.list_pairs"
        const val TOOL_DETECT_DRIFT = "osm.detect_drift"
        const val TOOL_DOGFOOD_SELFCHECK = "osm.run_dogfood_selfcheck"
        const val TOOL_SELF_REBUILD_RERUN = "osm.self_rebuild_rerun"
        const val TOOL_CROSS_COMPARE = "osm.cross_compare"
        const val TOOL_QUERY_LESSONS = "osm.query_lessons"

        val EXPOSED_TOOLS: List<String> = listOf(
            TOOL_LIST_PAIRS,
            TOOL_DETECT_DRIFT,
            TOOL_DOGFOOD_SELFCHECK,
            TOOL_SELF_REBUILD_RERUN,
            TOOL_CROSS_COMPARE,
            TOOL_QUERY_LESSONS,
        )

        fun negotiateProtocolVersion(requested: String): String {
            return if (requested in SUPPORTED_PROTOCOL_VERSIONS) requested else DEFAULT_PROTOCOL_VERSION
        }

        fun toolDescriptors(): List<Map<String, Any?>> = listOf(
            toolDescriptor(
                name = TOOL_LIST_PAIRS,
                description = "List registered upstream/fork pairs, language adapters, 12 Vital + 2 Extended + 17 Custom Gates, and runtime-manifest.json state.",
                properties = linkedMapOf(
                    "project" to linkedMapOf("type" to "string", "description" to "Optional pair ID or 'all'."),
                ),
                required = emptyList(),
                readOnly = true,
                destructive = false,
            ),
            toolDescriptor(
                name = TOOL_DETECT_DRIFT,
                description = "Run RuntimeDriftDetector across one or all 7 registered maintainer pairs.",
                properties = linkedMapOf(
                    "project" to linkedMapOf("type" to "string", "description" to "Optional pair ID or 'all'."),
                    "fork_dir" to linkedMapOf("type" to "string", "description" to "Optional fork checkout path when targeting a single project."),
                ),
                required = emptyList(),
                readOnly = true,
                destructive = false,
            ),
            toolDescriptor(
                name = TOOL_DOGFOOD_SELFCHECK,
                description = "Run SelfRebuildDogfoodOrchestrator selfcheck for a registered pair (dry_run defaults to true).",
                properties = linkedMapOf(
                    "project" to linkedMapOf("type" to "string", "description" to "Registered pair ID."),
                    "fork_dir" to linkedMapOf("type" to "string", "description" to "Optional fork checkout path."),
                    "dry_run" to linkedMapOf("type" to "boolean", "description" to "Simulate without mutating state (default true)."),
                ),
                required = listOf("project"),
                readOnly = false,
                destructive = false,
            ),
            toolDescriptor(
                name = TOOL_SELF_REBUILD_RERUN,
                description = "Run gen N -> N+1 self-rebuild and re-run state machine for a registered pair (dry_run defaults to true).",
                properties = linkedMapOf(
                    "project" to linkedMapOf("type" to "string", "description" to "Registered pair ID."),
                    "fork_dir" to linkedMapOf("type" to "string", "description" to "Optional fork checkout path."),
                    "dry_run" to linkedMapOf("type" to "boolean", "description" to "Simulate without mutating state (default true)."),
                ),
                required = listOf("project"),
                readOnly = false,
                destructive = true,
            ),
            toolDescriptor(
                name = TOOL_CROSS_COMPARE,
                description = "Run CrossFrameworkLearningEngine returning deterministic cross-language comparison and JVM+Cross / TS+Py+Cross Guild feeds.",
                properties = linkedMapOf(
                    "project" to linkedMapOf("type" to "string", "description" to "Optional pair ID or 'all'."),
                ),
                required = emptyList(),
                readOnly = true,
                destructive = false,
            ),
            toolDescriptor(
                name = TOOL_QUERY_LESSONS,
                description = "Filter transferable lessons and bidirectional xref-index.json entries across registered pairs.",
                properties = linkedMapOf(
                    "project" to linkedMapOf("type" to "string", "description" to "Optional pair ID or 'all'."),
                    "language_family" to linkedMapOf("type" to "string", "description" to "Optional language family: JVM, TS, or PY."),
                    "problem_id" to linkedMapOf("type" to "string", "description" to "Optional taxonomy problem ID (PROB-*)."),
                    "gate_id" to linkedMapOf("type" to "string", "description" to "Optional gate ID (GATE-*)."),
                ),
                required = emptyList(),
                readOnly = true,
                destructive = false,
            ),
        )

        private fun toolDescriptor(
            name: String,
            description: String,
            properties: Map<String, Any?>,
            required: List<String>,
            readOnly: Boolean,
            destructive: Boolean,
        ): Map<String, Any?> = linkedMapOf(
            "name" to name,
            "description" to description,
            "inputSchema" to linkedMapOf(
                "type" to "object",
                "properties" to properties,
                "required" to required,
                "additionalProperties" to false,
            ),
            "annotations" to linkedMapOf(
                "readOnlyHint" to readOnly,
                "destructiveHint" to destructive,
                "openWorldHint" to false,
            ),
        )
    }
}
