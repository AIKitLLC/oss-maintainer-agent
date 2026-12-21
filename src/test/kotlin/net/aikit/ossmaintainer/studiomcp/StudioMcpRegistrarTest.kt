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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class StudioMcpRegistrarTest {

    private val repoRoot = Path.of(".").toAbsolutePath().normalize()
    private val mapper = JsonMapper.builder().build()
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-20T17:30:00Z"), ZoneOffset.UTC)

    @Test
    fun `dry-run plan produces ADR-025 compliant planned receipt for all 7 pairs`() {
        val registrar = StudioMcpRegistrar(fixedClock)
        val plan = registrar.buildDryRunPlan(
            StudioRegistrationOptions(
                repoRoot = repoRoot,
                orgFilter = "AIKitLLC",
            ),
        )
        assertEquals("planned", plan.status)
        assertEquals("dry-run", plan.authFlow)
        assertNull(plan.organizationId)
        assertNull(plan.projectId)
        assertEquals(7, plan.registeredPairs.size)
        assertTrue(plan.registeredPairs.all { !it.synced })
        assertEquals(6, plan.inboundMcpServer.exposedTools.size)
    }

    @Test
    fun `register resolves org and project, registers remote MCP, handles Fleet confirmation without storing token`(@TempDir tempDir: Path) {
        val syntheticConfirm = "cfm_" + "guard".repeat(3)
        var capturedMcpServerUrl: String? = null
        var fleetCalls = 0

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/mcp/v2") { ex ->
            val req = mapper.readTree(ex.requestBody.readAllBytes())
            val method = req.path("method").asString("")
            if (method == "notifications/initialized") {
                ex.sendResponseHeaders(202, -1)
                ex.close()
                return@createContext
            }
            val id = req.path("id").asLong()
            val toolName = req.path("params").path("name").asString("")
            val args = req.path("params").path("arguments")

            val resultPayload: Any = when {
                method == "initialize" -> mapOf("protocolVersion" to "2025-06-18")
                toolName == "studio_get_started" -> mapOf("orchestration" to "main-brain")
                toolName == "studio_search" -> mapOf("tools" to listOf("get_organizations", "get_projects", "post_mcp_servers"))
                toolName == "studio_execute" -> {
                    when (args.path("tool").asString("")) {
                        "get_organizations" -> mapOf(
                            "organizations" to listOf(
                                mapOf("id" to "org-aikit-1", "slug" to "AIKitLLC", "name" to "AI Kit LLC"),
                            ),
                        )
                        "get_projects" -> mapOf("projects" to emptyList<Map<String, Any>>())
                        "post_projects" -> mapOf(
                            "project" to mapOf(
                                "publicId" to "proj-osm-1",
                                "title" to "OSS Maintainer Polyglot Harness",
                            ),
                        )
                        "get_work_items" -> mapOf(
                            "workItems" to listOf(
                                mapOf("id" to "wi-emb-1", "title" to "Sync embabel-agent upstream"),
                            ),
                        )
                        "get_projects_publicid_repositories" -> mapOf("repositories" to emptyList<Map<String, Any>>())
                        "post_mcp_servers" -> {
                            capturedMcpServerUrl = args.path("arguments").path("body").path("url").asString("")
                            mapOf("id" to "mcp-srv-42")
                        }
                        "post_fleet_organizations_organizationid_agents" -> {
                            fleetCalls++
                            mapOf(
                                "error" to "user_confirmation_required",
                                "requiresConfirmation" to true,
                                "action" to "register_agent",
                                "tool" to "post_fleet_organizations_organizationid_agents",
                                "questionForUser" to "Approve registering oss-maintainer-mcp?",
                                "confirmationToken" to syntheticConfirm,
                                "expiresAt" to "2026-12-20T18:00:00Z",
                                "nextStep" to "Re-run with confirmationToken",
                            )
                        }
                        else -> mapOf("ok" to true)
                    }
                }
                else -> mapOf("ok" to true)
            }
            val resp = if (method == "initialize") {
                mapOf("jsonrpc" to "2.0", "id" to id, "result" to resultPayload)
            } else {
                mapOf(
                    "jsonrpc" to "2.0",
                    "id" to id,
                    "result" to mapOf("structuredContent" to resultPayload, "isError" to false),
                )
            }
            val bytes = mapper.writeValueAsBytes(resp)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()

        val receiptPath = tempDir.resolve("studio-mcp-registration.json")
        try {
            val registrar = StudioMcpRegistrar(fixedClock)
            StudioMcpHttpClient.forOrigin("http://127.0.0.1:${server.address.port}", "/mcp/v2").use { client ->
                val result = registrar.register(
                    client = client,
                    options = StudioRegistrationOptions(
                        repoRoot = repoRoot,
                        studioOrigin = "http://127.0.0.1:${server.address.port}",
                        orgFilter = "AIKitLLC",
                        createProjectIfMissing = true,
                        publicMcpUrl = "https://osm-mcp.example.com/mcp",
                        registerFleetAgent = true,
                        authFlow = "cloud-oauth-1click-pkce",
                        writeReceipt = true,
                        receiptPath = receiptPath,
                    ),
                )
                assertEquals("needs-confirmation", result.receipt.status)
                assertEquals("org-aikit-1", result.receipt.organizationId)
                assertEquals("proj-osm-1", result.receipt.projectId)
                assertEquals("mcp-srv-42", result.receipt.inboundMcpServer.registeredServerId)
                assertEquals("https://osm-mcp.example.com/mcp", capturedMcpServerUrl)
                assertEquals(1, fleetCalls)
                assertNotNull(result.pendingConfirmationChallenge)
                assertEquals(7, result.receipt.registeredPairs.size)
                assertTrue(result.receipt.registeredPairs.all { it.synced })
                assertEquals(
                    listOf("wi-emb-1"),
                    result.receipt.registeredPairs.first { it.pairId == "embabel-agent" }.workItemIds,
                )

                val persisted = Files.readString(receiptPath)
                assertFalse(persisted.contains(syntheticConfirm))
                assertTrue(persisted.contains("Approve registering oss-maintainer-mcp?"))
                assertTrue(persisted.contains("\"organization_id\" : \"org-aikit-1\""))
                assertTrue(persisted.contains("\"project_id\" : \"proj-osm-1\""))
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `emitMcpConfig writes oss-maintainer-mcp, rul-codegraph-mcp, and aikit-studio`(@TempDir tempDir: Path) {
        val outPath = tempDir.resolve(".mcp.json")
        val content = StudioMcpRegistrar(fixedClock).emitMcpConfig(outPath, repoRoot)
        val parsed = mapper.readTree(content)
        val servers = parsed.path("mcpServers")
        assertTrue(servers.has("oss-maintainer-mcp"))
        assertTrue(servers.has("rul-codegraph-mcp"))
        assertTrue(servers.has("aikit-studio"))
        assertEquals("https://studio-api.ai-kit.net/mcp/v2", servers.path("aikit-studio").path("url").asString(""))
        assertEquals("~/.local/bin/rulite-mcp", servers.path("rul-codegraph-mcp").path("command").asString(""))
        assertEquals(listOf("--rows", "0"), servers.path("rul-codegraph-mcp").path("args").values().map { it.asString("") })
    }
}
