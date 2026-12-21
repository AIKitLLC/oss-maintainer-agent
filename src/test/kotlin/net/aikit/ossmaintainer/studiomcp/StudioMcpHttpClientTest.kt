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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors

class StudioMcpHttpClientTest {

    private val mapper = JsonMapper.builder().build()

    @Test
    fun `refuses plain http to non-loopback host`() {
        assertThrows(IllegalArgumentException::class.java) {
            StudioMcpHttpClient.forOrigin("http://studio-api.ai-kit.net", "/mcp/v2")
        }
        assertThrows(IllegalArgumentException::class.java) {
            StudioMcpHttpClient.forEndpoint("http://example.com/mcp/v2")
        }
    }

    @Test
    fun `enforces Main Brain initialize then studio_get_started before search and execute`() {
        val seenSessionIds = mutableListOf<String?>()
        val seenAccepts = mutableListOf<String?>()
        val seenProtocols = mutableListOf<String?>()
        val syntheticBearer = "br_" + "ram".repeat(6)
        val syntheticConfirm = "cfm_" + "once".repeat(4)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/mcp/v2") { ex ->
            assertEquals("Bearer $syntheticBearer", ex.requestHeaders.getFirst("Authorization"))
            seenAccepts += ex.requestHeaders.getFirst("Accept")
            seenProtocols += ex.requestHeaders.getFirst("MCP-Protocol-Version")
            seenSessionIds += ex.requestHeaders.getFirst("Mcp-Session-Id")
            val req = mapper.readTree(ex.requestBody.readAllBytes())
            val method = req.path("method").asString("")
            if (method == "notifications/initialized") {
                ex.sendResponseHeaders(202, -1)
                ex.close()
                return@createContext
            }
            val id = req.path("id").asLong()
            ex.responseHeaders.add("Mcp-Session-Id", "sess-abc-123")
            val toolName = req.path("params").path("name").asString("")
            when {
                method == "initialize" -> {
                    val body = mapper.writeValueAsBytes(
                        mapOf(
                            "jsonrpc" to "2.0",
                            "id" to id,
                            "result" to mapOf("protocolVersion" to "2025-06-18"),
                        ),
                    )
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }

                toolName == "studio_get_started" -> {
                    // Return SSE stream to verify text/event-stream parsing!
                    val rpcJson = mapper.writeValueAsString(
                        mapOf(
                            "jsonrpc" to "2.0",
                            "id" to id,
                            "result" to mapOf(
                                "structuredContent" to mapOf("orchestration" to "main-brain", "corePrinciples" to listOf("BP-M10")),
                                "isError" to false,
                            ),
                        ),
                    )
                    val sse = "event: message\ndata: $rpcJson\n\n".toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "text/event-stream")
                    ex.sendResponseHeaders(200, sse.size.toLong())
                    ex.responseBody.use { it.write(sse) }
                }

                toolName == "studio_search" -> {
                    val body = mapper.writeValueAsBytes(
                        mapOf(
                            "jsonrpc" to "2.0",
                            "id" to id,
                            "result" to mapOf(
                                "structuredContent" to mapOf("tools" to listOf("get_organizations")),
                                "isError" to false,
                            ),
                        ),
                    )
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }

                toolName == "studio_execute" -> {
                    val args = req.path("params").path("arguments")
                    val payload = if (args.has("calls")) {
                        mapOf(
                            "batchSize" to args.path("calls").size(),
                            "parallel" to args.path("parallel").asBoolean(false),
                            "compact" to args.path("compact").asBoolean(false),
                        )
                    } else {
                        mapOf(
                            "error" to "user_confirmation_required",
                            "requiresConfirmation" to true,
                            "action" to "register_agent",
                            "tool" to args.path("tool").asString(""),
                            "questionForUser" to "Register oss-maintainer-mcp as a Fleet agent?",
                            "confirmationToken" to syntheticConfirm,
                            "expiresAt" to "2026-12-20T18:00:00Z",
                            "nextStep" to "Retry with confirmationToken",
                        )
                    }
                    val body = mapper.writeValueAsBytes(
                        mapOf(
                            "jsonrpc" to "2.0",
                            "id" to id,
                            "result" to mapOf(
                                "content" to listOf(mapOf("type" to "text", "text" to mapper.writeValueAsString(payload))),
                                "isError" to false,
                            ),
                        ),
                    )
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
            }
        }
        server.start()

        InMemoryBearerToken(syntheticBearer.toCharArray()).use { token ->
            StudioMcpHttpClient.forOrigin("http://127.0.0.1:${server.address.port}", "/mcp/v2", bearerToken = token).use { client ->
                try {
                    assertThrows(IllegalStateException::class.java) { client.studioSearch(query = "org") }
                    assertThrows(IllegalStateException::class.java) { client.studioExecute("get_organizations") }

                    client.initialize()
                    assertThrows(IllegalStateException::class.java) { client.studioSearch(query = "org") }

                    val started = client.studioGetStarted()
                    assertEquals("main-brain", started.path("orchestration").asString(""))
                    assertEquals("sess-abc-123", client.currentSessionId())

                    val search = client.studioSearch(query = "org")
                    assertEquals("get_organizations", search.path("tools").get(0).asString(""))

                    val batch = client.studioExecuteBatch(
                        calls = listOf(
                            StudioBatchCall("get_organizations"),
                            StudioBatchCall("get_projects"),
                        ),
                        parallel = true,
                        fields = listOf("id"),
                        compact = true,
                    )
                    assertEquals(2, batch.payload.path("batchSize").asInt())
                    assertTrue(batch.payload.path("parallel").asBoolean())
                    assertTrue(batch.payload.path("compact").asBoolean())

                    val fleetRes = client.studioExecute("post_fleet_organizations_organizationid_agents", mapOf("organizationId" to "org-1"))
                    assertTrue(fleetRes.requiresConfirmation)
                    val ch = fleetRes.confirmationChallenge
                    assertNotNull(ch)
                    assertEquals("register_agent", ch!!.action)
                    assertEquals("Register oss-maintainer-mcp as a Fleet agent?", ch.questionForUser)
                    assertEquals(syntheticConfirm, ch.confirmationToken)
                    assertFalse(ch.toString().contains(syntheticConfirm))

                    assertTrue(seenAccepts.all { it == StudioMcpHttpClient.ACCEPT_HEADER })
                    assertTrue(seenProtocols.all { it == StudioMcpHttpClient.PROTOCOL_VERSION })
                    assertTrue(seenSessionIds.drop(1).all { it == "sess-abc-123" })
                } finally {
                    server.stop(0)
                }
            }
        }
    }

    @Test
    fun `supports local 0600 Unix domain socket proxy and rejects world-readable socket`(@TempDir tempDir: Path) {
        val sockPath = tempDir.resolve("osm-studio-ram.sock")
        val addr = UnixDomainSocketAddress.of(sockPath)
        val executor = Executors.newSingleThreadExecutor()
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { serverChannel ->
            serverChannel.bind(addr)
            Files.setPosixFilePermissions(sockPath, PosixFilePermissions.fromString("rw-------"))

            val serverTask = executor.submit {
                repeat(3) {
                    serverChannel.accept().use { clientCh ->
                        val buf = ByteBuffer.allocate(8192)
                        val n = clientCh.read(buf)
                        val raw = if (n > 0) String(buf.array(), 0, n, StandardCharsets.UTF_8) else ""
                        val bodyPart = raw.substringAfter("\r\n\r\n")
                        val req = mapper.readTree(bodyPart)
                        val method = req.path("method").asString("")
                        val responseBytes = if (method == "notifications/initialized") {
                            "HTTP/1.1 202 Accepted\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .toByteArray(StandardCharsets.UTF_8)
                        } else {
                            val id = req.path("id").asLong()
                            val json = mapper.writeValueAsString(
                                mapOf(
                                    "jsonrpc" to "2.0",
                                    "id" to id,
                                    "result" to mapOf(
                                        "structuredContent" to mapOf("via" to "unix-socket"),
                                        "isError" to false,
                                    ),
                                ),
                            )
                            val jb = json.toByteArray(StandardCharsets.UTF_8)
                            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nMcp-Session-Id: u-sess-1\r\n" +
                                "Content-Length: ${jb.size}\r\nConnection: close\r\n\r\n$json")
                                .toByteArray(StandardCharsets.UTF_8)
                        }
                        clientCh.write(ByteBuffer.wrap(responseBytes))
                    }
                }
            }

            try {
                StudioMcpHttpClient.forUnixSocket(sockPath, "/mcp/v2").use { client ->
                    client.initialize()
                    val started = client.studioGetStarted()
                    assertEquals("unix-socket", started.path("via").asString(""))
                    assertEquals("u-sess-1", client.currentSessionId())
                }
                serverTask.get()

                // Relaxing permissions must be refused.
                Files.setPosixFilePermissions(sockPath, PosixFilePermissions.fromString("rw-r--r--"))
                StudioMcpHttpClient.forUnixSocket(sockPath, "/mcp/v2").use { client ->
                    assertThrows(StudioMcpClientException::class.java) { client.initialize() }
                }
            } finally {
                executor.shutdownNow()
            }
        }
    }
}
