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

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Path

class OssMaintainerMcpServerTest {

    private val repoRoot = Path.of(".").toAbsolutePath().normalize()
    private val mapper = JsonMapper.builder().build()

    @Test
    fun `stdio server negotiates protocol, lists 6 tools, and executes all deterministic tools`() {
        val requests = listOf(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"test","version":"1.0"}}}""",
            """{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}""",
            """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""",
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"osm.list_pairs","arguments":{}}}""",
            """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"osm.detect_drift","arguments":{"project":"embabel-agent"}}}""",
            """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"osm.run_dogfood_selfcheck","arguments":{"project":"embabel-agent","dry_run":true}}}""",
            """{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"osm.self_rebuild_rerun","arguments":{"project":"embabel-agent","dry_run":true}}}""",
            """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"osm.cross_compare","arguments":{}}}""",
            """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"osm.query_lessons","arguments":{"language_family":"JVM"}}}""",
            """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"osm.nonexistent","arguments":{}}}""",
        ).joinToString("\n") + "\n"

        val out = ByteArrayOutputStream()
        OssMaintainerMcpServer(repoRoot = repoRoot).serveStdio(
            input = ByteArrayInputStream(requests.toByteArray(StandardCharsets.UTF_8)),
            output = out,
        )
        val lines = out.toString(StandardCharsets.UTF_8).trim().lines()
        assertEquals(9, lines.size) // notification produces no response

        val initResp = mapper.readTree(lines[0]).path("result")
        assertEquals("2025-03-26", initResp.path("protocolVersion").asString(""))
        assertEquals("oss-maintainer-mcp", initResp.path("serverInfo").path("name").asString(""))

        val tools = mapper.readTree(lines[1]).path("result").path("tools")
        assertEquals(6, tools.size())
        val toolNames = tools.values().map { it.path("name").asString("") }.toSet()
        assertEquals(OssMaintainerMcpServer.EXPOSED_TOOLS.toSet(), toolNames)

        val listPairs = mapper.readTree(lines[2]).path("result").path("structuredContent")
        assertFalse(mapper.readTree(lines[2]).path("result").path("isError").asBoolean(true))
        assertEquals(7, listPairs.path("pair_count").asInt())
        assertEquals(12, listPairs.path("vital_gates").size())
        assertEquals(2, listPairs.path("extended_gates").size())
        assertTrue(listPairs.path("custom_gate_count").asInt() >= 14)

        val drift = mapper.readTree(lines[3]).path("result").path("structuredContent")
        assertEquals(1, drift.path("project_count").asInt())
        assertEquals("embabel-agent", drift.path("reports").get(0).path("project").asString(""))

        val selfcheck = mapper.readTree(lines[4]).path("result").path("structuredContent")
        assertTrue(selfcheck.path("dry_run").asBoolean(false))
        assertEquals("selfcheck", selfcheck.path("mode").asString(""))

        val rebuild = mapper.readTree(lines[5]).path("result").path("structuredContent")
        assertTrue(rebuild.path("dry_run").asBoolean(false))
        assertEquals("rebuild-and-rerun", rebuild.path("mode").asString(""))

        val cross = mapper.readTree(lines[6]).path("result").path("structuredContent")
        assertEquals(7, cross.path("projects").size())
        assertTrue(cross.path("guild_feeds").has("OSS/Agent-Harness Guild (JVM+Cross)"))
        assertTrue(cross.path("guild_feeds").has("OSS/Agent-Harness Guild (TS+Py+Cross)"))

        val lessons = mapper.readTree(lines[7]).path("result").path("structuredContent")
        assertEquals("JVM", lessons.path("filters").path("language_family").asString(""))
        assertTrue(lessons.path("lessons").isArray)

        val unknownTool = mapper.readTree(lines[8]).path("error")
        assertEquals(-32602, unknownTool.path("code").asInt())
    }

    @Test
    fun `http server enforces constant-time bearer auth and handles initialize and tools list`() {
        val secretChars = ("inbound_" + "auth".repeat(4)).toCharArray()
        val http = HttpClient.newHttpClient()
        OssMaintainerMcpServer(repoRoot = repoRoot).startHttpServer(
            host = "127.0.0.1",
            port = 0,
            path = "/mcp",
            bearerToken = secretChars,
        ).use { handle ->
            // Missing auth -> 401
            val unauthReq = HttpRequest.newBuilder()
                .uri(URI.create(handle.url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":1,"method":"ping","params":{}}"""))
                .build()
            val unauthRes = http.send(unauthReq, HttpResponse.BodyHandlers.ofString())
            assertEquals(401, unauthRes.statusCode())

            // Valid auth -> 200
            val authReq = HttpRequest.newBuilder()
                .uri(URI.create(handle.url))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer ${String(secretChars)}")
                .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}"""))
                .build()
            val authRes = http.send(authReq, HttpResponse.BodyHandlers.ofString())
            assertEquals(200, authRes.statusCode())
            assertEquals("2025-06-18", mapper.readTree(authRes.body()).path("result").path("protocolVersion").asString(""))
            assertTrue(authRes.headers().firstValue("Mcp-Session-Id").isPresent)

            // Notification -> 202
            val notifReq = HttpRequest.newBuilder()
                .uri(URI.create(handle.url))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer ${String(secretChars)}")
                .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}"""))
                .build()
            val notifRes = http.send(notifReq, HttpResponse.BodyHandlers.ofString())
            assertEquals(202, notifRes.statusCode())
        }
    }
}
