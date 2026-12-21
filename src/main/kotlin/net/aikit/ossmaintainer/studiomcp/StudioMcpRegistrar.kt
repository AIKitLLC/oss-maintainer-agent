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

import net.aikit.ossmaintainer.guard.Redactor
import net.aikit.ossmaintainer.registry.PairRegistry
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock

data class RegisteredPairRecord(
    val pairId: String,
    val upstreamRepo: String,
    val forkRepo: String,
    val guildChannels: List<String>,
    val synced: Boolean,
    val workItemIds: List<String>,
)

data class InboundMcpServerRecord(
    val name: String = OssMaintainerMcpServer.SERVER_NAME,
    val transport: String = "stdio",
    val registeredServerId: String? = null,
    val exposedTools: List<String> = OssMaintainerMcpServer.EXPOSED_TOOLS,
)

/**
 * Redacted registration receipt matching `schemas/studio-mcp-registration.json.schema.json`.
 * Never stores tokens, OAuth device codes, PKCE verifiers, or single-use HMAC confirmation tokens.
 */
data class StudioRegistrationReceipt(
    val schemaVersion: String = SCHEMA_VERSION,
    val status: String,
    val studioOrigin: String,
    val protocolVersion: String = StudioMcpHttpClient.PROTOCOL_VERSION,
    val authFlow: String,
    val organizationId: String?,
    val organizationSlug: String?,
    val projectId: String?,
    val projectName: String?,
    val inboundMcpServer: InboundMcpServerRecord,
    val registeredPairs: List<RegisteredPairRecord>,
    val guildChannelsSynced: List<String>,
    val pendingConfirmation: Map<String, Any?>?,
    val registeredAt: String?,
) {
    init {
        if (status == STATUS_REGISTERED) {
            require(!organizationId.isNullOrBlank() && !projectId.isNullOrBlank()) {
                "ADR-025 violation: status='registered' requires non-null organization_id and project_id"
            }
        }
    }

    companion object {
        const val SCHEMA_VERSION = "1.0"
        const val STATUS_UNREGISTERED = "unregistered"
        const val STATUS_PLANNED = "planned"
        const val STATUS_REGISTERED = "registered"
        const val STATUS_NEEDS_CONFIRMATION = "needs-confirmation"
        const val STATUS_FAILED = "failed"
    }
}

data class StudioRegistrationOptions(
    val repoRoot: Path = Path.of("."),
    val studioOrigin: String = StudioMcpHttpClient.DEFAULT_STUDIO_ORIGIN,
    val mcpPath: String = StudioMcpHttpClient.DEFAULT_MCP_V2_PATH,
    val orgFilter: String? = DEFAULT_ORG_SLUG,
    val studioProjectFilter: String? = null,
    val createProjectIfMissing: Boolean = false,
    val publicMcpUrl: String? = null,
    val registerFleetAgent: Boolean = false,
    val confirmationToken: String? = null,
    val authFlow: String = "dry-run",
    val transport: String = "stdio",
    val writeReceipt: Boolean = false,
    val receiptPath: Path = repoRoot.resolve(DEFAULT_RECEIPT_PATH),
    val ruliteBinaryPath: String = "~/.local/bin/rulite-mcp",
) {
    companion object {
        const val DEFAULT_ORG_SLUG = "AIKitLLC"
        const val DEFAULT_PROJECT_NAME = "OSS Maintainer Polyglot Harness"
        const val DEFAULT_RECEIPT_PATH = "triage-state/studio-mcp-registration.json"
    }
}

data class StudioRegistrationResult(
    val receipt: StudioRegistrationReceipt,
    val pendingConfirmationChallenge: FleetConfirmationChallenge? = null,
    val warnings: List<String> = emptyList(),
)

/**
 * Orchestrates registration and synchronization of all 7 OSS Maintainer pairs,
 * Guild channels, remote `oss-maintainer-mcp` server, and optional Fleet agent
 * against AI Kit Studio MCP v2 (`/mcp/v2`).
 */
class StudioMcpRegistrar(
    private val clock: Clock = Clock.systemUTC(),
) {
    private val mapper: JsonMapper = JsonMapper.builder().build()

    fun buildDryRunPlan(options: StudioRegistrationOptions): StudioRegistrationReceipt {
        val originUri = StudioEndpointPolicy.validateOrigin(options.studioOrigin)
        val registry = PairRegistry.load(options.repoRoot.resolve("registry.yaml"))
        val transport = if (!options.publicMcpUrl.isNullOrBlank()) "streamable-http" else options.transport
        return StudioRegistrationReceipt(
            status = StudioRegistrationReceipt.STATUS_PLANNED,
            studioOrigin = originUri.toString().removeSuffix("/"),
            authFlow = "dry-run",
            organizationId = null,
            organizationSlug = options.orgFilter,
            projectId = null,
            projectName = options.studioProjectFilter?.takeIf { it.isNotBlank() }
                ?: StudioRegistrationOptions.DEFAULT_PROJECT_NAME,
            inboundMcpServer = InboundMcpServerRecord(
                name = OssMaintainerMcpServer.SERVER_NAME,
                transport = transport,
                registeredServerId = null,
                exposedTools = OssMaintainerMcpServer.EXPOSED_TOOLS,
            ),
            registeredPairs = registry.pairs.map { pair ->
                RegisteredPairRecord(
                    pairId = pair.id,
                    upstreamRepo = pair.upstreamRepo,
                    forkRepo = pair.forkRepo,
                    guildChannels = pair.guild,
                    synced = false,
                    workItemIds = emptyList(),
                )
            },
            guildChannelsSynced = emptyList(),
            pendingConfirmation = null,
            registeredAt = null,
        )
    }

    fun register(
        client: StudioMcpHttpClient,
        options: StudioRegistrationOptions,
    ): StudioRegistrationResult {
        val normalizedOrigin = StudioEndpointPolicy.validateOrigin(options.studioOrigin).toString().removeSuffix("/")
        val registry = PairRegistry.load(options.repoRoot.resolve("registry.yaml"))
        val warnings = mutableListOf<String>()

        if (!client.isInitialized()) {
            client.initialize()
        }
        if (!client.hasCalledGetStarted()) {
            client.studioGetStarted()
        }

        // Discover operations via Main Brain directory before invoking Studio tools.
        runCatching { client.studioSearch(query = "organizations") }
            .onFailure { warnings += "studio_search organizations skipped: ${Redactor.excerpt(it.message ?: "error", 100)}" }

        val orgsResult = client.studioExecute("get_organizations")
        if (orgsResult.isError) {
            return failedResult(registry, normalizedOrigin, options, "get_organizations failed: ${Redactor.excerpt(orgsResult.payload.toString(), 160)}", warnings)
        }
        val resolvedOrg = resolveOrganization(orgsResult.payload, options.orgFilter)
            ?: return failedResult(
                registry,
                normalizedOrigin,
                options,
                "ADR-025 fail-closed: no matching organization found for '${options.orgFilter ?: "<default>"}'",
                warnings,
            )

        val (orgId, orgSlug) = resolvedOrg

        val projectsResult = client.studioExecute(
            tool = "get_projects",
            arguments = mapOf("query" to mapOf("organizationId" to orgId)),
        )
        var resolvedProject = if (!projectsResult.isError) {
            resolveProject(projectsResult.payload, options.studioProjectFilter)
        } else {
            warnings += "get_projects returned error: ${Redactor.excerpt(projectsResult.payload.toString(), 120)}"
            null
        }

        if (resolvedProject == null && options.createProjectIfMissing) {
            val title = options.studioProjectFilter?.takeIf { it.isNotBlank() }
                ?: StudioRegistrationOptions.DEFAULT_PROJECT_NAME
            val created = client.studioExecute(
                tool = "post_projects",
                arguments = mapOf(
                    "body" to mapOf(
                        "title" to title,
                        "organizationId" to orgId,
                        "description" to "Polyglot OSS Maintainer Harness managing 7 upstream/fork pairs with 12 Vital Gates and bidirectional Studio MCP v2.",
                        "instruction" to "Honor ADR-025 (orgId, projectId) scoping, upstream read-only lock, and BP-M10 non-friction OAuth.",
                    ),
                ),
            )
            if (!created.isError) {
                resolvedProject = extractSingleProject(created.payload)
            } else {
                warnings += "post_projects failed: ${Redactor.excerpt(created.payload.toString(), 140)}"
            }
        }

        if (resolvedProject == null) {
            return failedResult(
                registry,
                normalizedOrigin,
                options,
                "ADR-025 fail-closed: no matching project resolved under org '$orgId' (pass --create-project-if-missing or --studio-project)",
                warnings,
                organizationId = orgId,
                organizationSlug = orgSlug,
            )
        }

        val (projectId, projectName) = resolvedProject

        // Best-effort read of linked repos and work items inside (orgId, projectId).
        val workItemIdsByPair = mutableMapOf<String, MutableList<String>>()
        runCatching {
            val wiRes = client.studioExecute(
                tool = "get_work_items",
                arguments = mapOf("query" to mapOf("project" to projectId, "limit" to 100)),
            )
            if (!wiRes.isError) {
                extractList(wiRes.payload, "workItems", "items", "data").forEach { item ->
                    val wiId = item.path("id").asString("").ifBlank { item.path("publicId").asString("") }
                    val title = item.path("title").asString("")
                    if (wiId.isNotBlank()) {
                        registry.pairs.forEach { pair ->
                            if (title.contains(pair.id, ignoreCase = true) || title.contains(pair.forkRepo, ignoreCase = true)) {
                                workItemIdsByPair.getOrPut(pair.id) { mutableListOf() }.add(wiId)
                            }
                        }
                    }
                }
            }
        }.onFailure { warnings += "get_work_items skipped: ${Redactor.excerpt(it.message ?: "error", 100)}" }

        runCatching {
            client.studioExecute(
                tool = "get_projects_publicid_repositories",
                arguments = mapOf("publicId" to projectId),
            )
        }.onFailure { warnings += "get_projects_publicid_repositories skipped: ${Redactor.excerpt(it.message ?: "error", 100)}" }

        // Optional remote MCP server registration (`POST /mcp-servers`).
        var registeredServerId: String? = null
        val transport = if (!options.publicMcpUrl.isNullOrBlank()) "streamable-http" else options.transport
        if (!options.publicMcpUrl.isNullOrBlank()) {
            val mcpUri = StudioEndpointPolicy.validateEndpointUrl(options.publicMcpUrl)
            val mcpRes = client.studioExecute(
                tool = "post_mcp_servers",
                arguments = mapOf(
                    "body" to mapOf(
                        "url" to mcpUri.toString(),
                        "name" to OssMaintainerMcpServer.SERVER_NAME,
                        "transportType" to "streamable-http",
                        "authentication" to "none",
                        "scope" to "project",
                        "projectIds" to listOf(projectId),
                        "organizationId" to orgId,
                    ),
                ),
            )
            if (mcpRes.isError) {
                warnings += "post_mcp_servers failed: ${Redactor.excerpt(mcpRes.payload.toString(), 140)}"
            } else {
                registeredServerId = extractId(mcpRes.payload)
            }
        }

        // Optional two-step Fleet agent registration — never auto-confirm!
        var pendingChallenge: FleetConfirmationChallenge? = null
        var pendingConfirmationMap: Map<String, Any?>? = null
        if (options.registerFleetAgent) {
            val fleetArgs = mapOf(
                "organizationId" to orgId,
                "body" to mapOf(
                    "name" to OssMaintainerMcpServer.SERVER_NAME,
                    "projectId" to projectId,
                    "capabilities" to OssMaintainerMcpServer.EXPOSED_TOOLS,
                ),
            )
            val fleetRes = client.studioExecute(
                tool = "post_fleet_organizations_organizationid_agents",
                arguments = fleetArgs,
                confirmationToken = options.confirmationToken,
            )
            if (fleetRes.requiresConfirmation) {
                val challenge = checkNotNull(fleetRes.confirmationChallenge)
                pendingChallenge = challenge
                // Persist only non-secret confirmation metadata in receipt (omit raw confirmationToken).
                pendingConfirmationMap = linkedMapOf(
                    "requiresConfirmation" to true,
                    "action" to challenge.action,
                    "tool" to challenge.tool,
                    "summary" to challenge.summary,
                    "questionForUser" to challenge.questionForUser,
                    "expiresAt" to challenge.expiresAt,
                    "nextStep" to challenge.nextStep,
                )
            } else if (fleetRes.isError) {
                warnings += "Fleet agent registration returned error: ${Redactor.excerpt(fleetRes.payload.toString(), 140)}"
            }
        }

        val status = if (pendingChallenge != null) {
            StudioRegistrationReceipt.STATUS_NEEDS_CONFIRMATION
        } else {
            StudioRegistrationReceipt.STATUS_REGISTERED
        }

        val guildsSynced = registry.guildChannels.map { it.name }.distinct().sorted()
        val receipt = StudioRegistrationReceipt(
            status = status,
            studioOrigin = normalizedOrigin,
            authFlow = options.authFlow,
            organizationId = orgId,
            organizationSlug = orgSlug,
            projectId = projectId,
            projectName = projectName,
            inboundMcpServer = InboundMcpServerRecord(
                name = OssMaintainerMcpServer.SERVER_NAME,
                transport = transport,
                registeredServerId = registeredServerId,
                exposedTools = OssMaintainerMcpServer.EXPOSED_TOOLS,
            ),
            registeredPairs = registry.pairs.map { pair ->
                RegisteredPairRecord(
                    pairId = pair.id,
                    upstreamRepo = pair.upstreamRepo,
                    forkRepo = pair.forkRepo,
                    guildChannels = pair.guild,
                    synced = true,
                    workItemIds = workItemIdsByPair[pair.id].orEmpty().distinct().sorted(),
                )
            },
            guildChannelsSynced = guildsSynced,
            pendingConfirmation = pendingConfirmationMap,
            registeredAt = clock.instant().toString(),
        )

        if (options.writeReceipt) {
            writeReceipt(options.receiptPath, receipt)
        }

        return StudioRegistrationResult(
            receipt = receipt,
            pendingConfirmationChallenge = pendingChallenge,
            warnings = warnings,
        )
    }

    fun renderReceiptJson(receipt: StudioRegistrationReceipt): String {
        val map = linkedMapOf<String, Any?>(
            "schema_version" to receipt.schemaVersion,
            "status" to receipt.status,
            "studio_origin" to receipt.studioOrigin,
            "protocol_version" to receipt.protocolVersion,
            "auth_flow" to receipt.authFlow,
            "organization_id" to receipt.organizationId,
            "organization_slug" to receipt.organizationSlug,
            "project_id" to receipt.projectId,
            "project_name" to receipt.projectName,
            "inbound_mcp_server" to linkedMapOf(
                "name" to receipt.inboundMcpServer.name,
                "transport" to receipt.inboundMcpServer.transport,
                "registered_server_id" to receipt.inboundMcpServer.registeredServerId,
                "exposed_tools" to receipt.inboundMcpServer.exposedTools,
            ),
            "registered_pairs" to receipt.registeredPairs.map { pair ->
                linkedMapOf(
                    "pair_id" to pair.pairId,
                    "upstream_repo" to pair.upstreamRepo,
                    "fork_repo" to pair.forkRepo,
                    "guild_channels" to pair.guildChannels,
                    "synced" to pair.synced,
                    "work_item_ids" to pair.workItemIds,
                )
            },
            "guild_channels_synced" to receipt.guildChannelsSynced,
            "pending_confirmation" to receipt.pendingConfirmation,
            "registered_at" to receipt.registeredAt,
        )
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(map).replace("\r\n", "\n") + "\n"
    }

    fun writeReceipt(path: Path, receipt: StudioRegistrationReceipt) {
        val abs = path.toAbsolutePath()
        abs.parent?.let { Files.createDirectories(it) }
        val tmp = abs.resolveSibling("${abs.fileName}.tmp")
        Files.writeString(tmp, renderReceiptJson(receipt), StandardCharsets.UTF_8)
        try {
            Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun buildMcpConfigJson(
        repoRoot: Path,
        studioOrigin: String = StudioMcpHttpClient.DEFAULT_STUDIO_ORIGIN,
        ruliteBinaryPath: String = "~/.local/bin/rulite-mcp",
    ): String {
        val validatedOrigin = StudioEndpointPolicy.validateOrigin(studioOrigin).toString().removeSuffix("/")
        val scriptPath = repoRoot.toAbsolutePath().normalize().resolve("scripts/register-studio-mcp.sh").toString()
        val config = linkedMapOf<String, Any?>(
            "mcpServers" to linkedMapOf(
                OssMaintainerMcpServer.SERVER_NAME to linkedMapOf(
                    "command" to "bash",
                    "args" to listOf(
                        scriptPath,
                        "--mode",
                        "serve-stdio",
                        "--repo-root",
                        repoRoot.toAbsolutePath().normalize().toString(),
                    ),
                ),
                "rul-codegraph-mcp" to linkedMapOf(
                    "command" to ruliteBinaryPath,
                    "args" to listOf("--rows", "0"),
                ),
                "aikit-studio" to linkedMapOf(
                    "type" to "http",
                    "url" to "$validatedOrigin${StudioMcpHttpClient.DEFAULT_MCP_V2_PATH}",
                ),
            ),
        )
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(config).replace("\r\n", "\n") + "\n"
    }

    fun emitMcpConfig(
        targetPath: Path,
        repoRoot: Path,
        studioOrigin: String = StudioMcpHttpClient.DEFAULT_STUDIO_ORIGIN,
        ruliteBinaryPath: String = "~/.local/bin/rulite-mcp",
    ): String {
        val content = buildMcpConfigJson(repoRoot, studioOrigin, ruliteBinaryPath)
        val abs = targetPath.toAbsolutePath()
        abs.parent?.let { Files.createDirectories(it) }
        Files.writeString(abs, content, StandardCharsets.UTF_8)
        return content
    }

    private fun failedResult(
        registry: PairRegistry,
        studioOrigin: String,
        options: StudioRegistrationOptions,
        reason: String,
        warnings: MutableList<String>,
        organizationId: String? = null,
        organizationSlug: String? = options.orgFilter,
    ): StudioRegistrationResult {
        warnings += reason
        val receipt = StudioRegistrationReceipt(
            status = StudioRegistrationReceipt.STATUS_FAILED,
            studioOrigin = studioOrigin,
            authFlow = options.authFlow,
            organizationId = organizationId,
            organizationSlug = organizationSlug,
            projectId = null,
            projectName = options.studioProjectFilter,
            inboundMcpServer = InboundMcpServerRecord(
                name = OssMaintainerMcpServer.SERVER_NAME,
                transport = options.transport,
                registeredServerId = null,
                exposedTools = OssMaintainerMcpServer.EXPOSED_TOOLS,
            ),
            registeredPairs = registry.pairs.map { pair ->
                RegisteredPairRecord(
                    pairId = pair.id,
                    upstreamRepo = pair.upstreamRepo,
                    forkRepo = pair.forkRepo,
                    guildChannels = pair.guild,
                    synced = false,
                    workItemIds = emptyList(),
                )
            },
            guildChannelsSynced = emptyList(),
            pendingConfirmation = null,
            registeredAt = null,
        )
        if (options.writeReceipt) {
            writeReceipt(options.receiptPath, receipt)
        }
        return StudioRegistrationResult(receipt = receipt, warnings = warnings)
    }

    private fun resolveOrganization(payload: JsonNode, filter: String?): Pair<String, String?>? {
        val orgs = extractList(payload, "organizations", "data", "items")
        if (orgs.isEmpty()) return null
        val target = filter?.trim()?.takeIf { it.isNotEmpty() }
        val chosen = if (target != null) {
            orgs.firstOrNull { node ->
                node.path("slug").asString("").equals(target, ignoreCase = true) ||
                    node.path("publicId").asString("").equals(target, ignoreCase = true) ||
                    node.path("id").asString("").equals(target, ignoreCase = true) ||
                    node.path("name").asString("").equals(target, ignoreCase = true)
            }
        } else {
            orgs.firstOrNull { node ->
                node.path("slug").asString("").equals(StudioRegistrationOptions.DEFAULT_ORG_SLUG, ignoreCase = true)
            } ?: orgs.first()
        } ?: return null
        val id = extractId(chosen) ?: return null
        val slug = chosen.path("slug").asString("").takeIf { it.isNotBlank() }
            ?: chosen.path("name").asString("").takeIf { it.isNotBlank() }
        return id to slug
    }

    private fun resolveProject(payload: JsonNode, filter: String?): Pair<String, String?>? {
        val projects = extractList(payload, "projects", "data", "items")
        if (projects.isEmpty()) return null
        val target = filter?.trim()?.takeIf { it.isNotEmpty() }
        val chosen = if (target != null) {
            projects.firstOrNull { node ->
                node.path("publicId").asString("").equals(target, ignoreCase = true) ||
                    node.path("id").asString("").equals(target, ignoreCase = true) ||
                    node.path("title").asString("").equals(target, ignoreCase = true) ||
                    node.path("name").asString("").equals(target, ignoreCase = true)
            }
        } else {
            projects.firstOrNull { node ->
                node.path("title").asString("").equals(StudioRegistrationOptions.DEFAULT_PROJECT_NAME, ignoreCase = true) ||
                    node.path("name").asString("").equals(StudioRegistrationOptions.DEFAULT_PROJECT_NAME, ignoreCase = true)
            } ?: projects.firstOrNull { node ->
                node.path("type").asString("").equals("DEFAULT", ignoreCase = true) ||
                    node.path("isDefault").asBoolean(false)
            }
        } ?: return null
        return extractSingleProject(chosen)
    }

    private fun extractSingleProject(node: JsonNode): Pair<String, String?>? {
        val candidate = when {
            node.has("project") && node.path("project").isObject -> node.path("project")
            node.has("data") && node.path("data").isObject -> node.path("data")
            else -> node
        }
        val id = extractId(candidate) ?: return null
        val name = candidate.path("title").asString("").takeIf { it.isNotBlank() }
            ?: candidate.path("name").asString("").takeIf { it.isNotBlank() }
        return id to name
    }

    private fun extractId(node: JsonNode): String? {
        val candidate = when {
            node.has("data") && node.path("data").isObject -> node.path("data")
            node.has("server") && node.path("server").isObject -> node.path("server")
            else -> node
        }
        return candidate.path("publicId").asString("").takeIf { it.isNotBlank() }
            ?: candidate.path("id").asString("").takeIf { it.isNotBlank() }
    }

    private fun extractList(payload: JsonNode, vararg keys: String): List<JsonNode> {
        if (payload.isArray) return payload.toList()
        for (key in keys) {
            val child = payload.get(key)
            if (child != null && child.isArray) return child.toList()
        }
        val nested = payload.get("data")
        if (nested != null && nested.isObject) {
            for (key in keys) {
                val child = nested.get(key)
                if (child != null && child.isArray) return child.toList()
            }
        }
        return emptyList()
    }
}
