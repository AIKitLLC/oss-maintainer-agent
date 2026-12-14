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

import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.Redactor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class RuliteMcpException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Bounded, fail-closed stdio JSON-RPC 2.0 client for `AIKitLLC/rul-sqlite`'s `rulite-mcp`
 * meta-tool surface (`rulite.search` / `rulite.execute`).
 *
 * Security & resource invariants:
 * - Scrubs credentials/tokens/keys from child environment before spawning.
 * - Enforces [KillSwitch] and per-call [timeout] (kills hung child process cleanly).
 * - Uses `--rows 0` so no synthetic demo table allocates unnecessary RAM on 512Mi Cloud Run Jobs.
 */
class RuliteMcpClient private constructor(
    private val process: Process,
    private val stdin: BufferedWriter,
    private val stdout: BufferedReader,
    private val killSwitch: KillSwitch,
    private val timeout: Duration,
) : AutoCloseable {

    private val mapper: JsonMapper = JsonMapper.builder().build()
    private var nextId: Long = 1L

    @Synchronized
    fun searchCatalog(query: String = "", channel: String? = null, limit: Int = 32): JsonNode {
        val args = linkedMapOf<String, Any?>(
            "query" to query,
            "limit" to limit,
        )
        if (!channel.isNullOrBlank()) {
            args["channel"] = channel
        }
        return callTool("rulite.search", args)
    }

    @Synchronized
    fun execute(op: String, arguments: Map<String, Any?> = emptyMap()): JsonNode {
        val args = linkedMapOf<String, Any?>(
            "op" to op,
            "arguments" to arguments,
        )
        return callTool("rulite.execute", args)
    }

    private fun initialize() {
        val params = mapOf(
            "protocolVersion" to PROTOCOL_VERSION,
            "capabilities" to emptyMap<String, Any>(),
            "clientInfo" to mapOf("name" to "oss-maintainer-agent", "version" to "0.1.0"),
        )
        rpc("initialize", params)
        sendNotification("notifications/initialized", emptyMap())
    }

    private fun callTool(toolName: String, arguments: Map<String, Any?>): JsonNode {
        val result = rpc(
            method = "tools/call",
            params = mapOf(
                "name" to toolName,
                "arguments" to arguments,
            ),
        )
        val isError = result.path("isError").asBoolean(false)
        if (isError) {
            val text = result.path("content").firstOrNull()?.path("text")?.asString("") ?: "unknown tool error"
            throw RuliteMcpException("rulite-mcp tool error ($toolName): ${Redactor.excerpt(text, 220)}")
        }
        val structured = result.get("structuredContent")
        if (structured != null && !structured.isNull) {
            return structured
        }
        val textPayload = result.path("content").firstOrNull()?.path("text")?.asString("")
        if (!textPayload.isNullOrBlank()) {
            return try {
                mapper.readTree(textPayload)
            } catch (_: Exception) {
                mapper.createObjectNode().put("text", textPayload)
            }
        }
        return mapper.createObjectNode()
    }

    private fun sendNotification(method: String, params: Map<String, Any?>) {
        killSwitch.check()
        val payload = mapper.writeValueAsString(
            linkedMapOf(
                "jsonrpc" to "2.0",
                "method" to method,
                "params" to params,
            ),
        )
        stdin.write(payload)
        stdin.newLine()
        stdin.flush()
    }

    private fun rpc(method: String, params: Map<String, Any?>): JsonNode {
        killSwitch.check()
        val id = nextId++
        val payload = mapper.writeValueAsString(
            linkedMapOf(
                "jsonrpc" to "2.0",
                "id" to id,
                "method" to method,
                "params" to params,
            ),
        )
        val line = try {
            CompletableFuture.supplyAsync {
                stdin.write(payload)
                stdin.newLine()
                stdin.flush()
                stdout.readLine()
            }.get(timeout.toMillis().coerceAtLeast(100L), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            close(force = true)
            throw RuliteMcpException("rulite-mcp RPC '$method' timed out after ${timeout.toMillis()}ms", e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            close(force = true)
            throw RuliteMcpException("rulite-mcp RPC '$method' interrupted", e)
        } catch (e: ExecutionException) {
            throw RuliteMcpException("rulite-mcp RPC '$method' failed: ${Redactor.excerpt(e.cause?.message ?: "io", 180)}", e.cause)
        } catch (e: Exception) {
            throw RuliteMcpException("rulite-mcp RPC '$method' failed: ${Redactor.excerpt(e.message ?: "error", 180)}", e)
        }

        if (line == null) {
            throw RuliteMcpException("rulite-mcp closed stdout unexpectedly on '$method'")
        }
        val root = try {
            mapper.readTree(line)
        } catch (e: Exception) {
            throw RuliteMcpException("rulite-mcp returned malformed JSON on '$method'", e)
        }
        val err = root.get("error")
        if (err != null && !err.isNull) {
            val code = err.path("code").asInt(-1)
            val msg = Redactor.excerpt(err.path("message").asString("unknown error"), 200)
            throw RuliteMcpException("rulite-mcp JSON-RPC error ($code) on '$method': $msg")
        }
        return root.get("result") ?: mapper.createObjectNode()
    }

    override fun close() {
        close(force = false)
    }

    private fun close(force: Boolean) {
        if (force) {
            // Destroy descendants + child first (JDK 21 ProcessHandle) so any inherited pipes
            // close without waiting on a blocked BufferedWriter/BufferedReader monitor lock.
            runCatching {
                process.descendants().forEach { handle -> runCatching { handle.destroyForcibly() } }
            }
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(1000, TimeUnit.MILLISECONDS) }
            return
        }
        runCatching { stdin.close() }
        runCatching {
            if (!process.waitFor(1500, TimeUnit.MILLISECONDS)) {
                process.descendants().forEach { handle -> runCatching { handle.destroyForcibly() } }
                process.destroyForcibly()
                process.waitFor(500, TimeUnit.MILLISECONDS)
            }
        }
        runCatching { stdout.close() }
    }

    companion object {
        private const val PROTOCOL_VERSION = "2024-11-05"
        private val SECRET_ENV_PATTERN = Regex(
            "(TOKEN|KEY|SECRET|PASS|AUTH|CREDENTIAL|JDBC|DATABASE_URL|DSN|COOKIE|PRIVATE)",
            RegexOption.IGNORE_CASE,
        )

        /** Filter parent environment before passing to child subprocesses. */
        internal fun scrubEnvironment(env: MutableMap<String, String>) {
            val toRemove = env.keys.filter { key -> SECRET_ENV_PATTERN.containsMatchIn(key) }
            toRemove.forEach { env.remove(it) }
        }

        fun start(
            binaryPath: Path,
            killSwitch: KillSwitch,
            timeout: Duration = Duration.ofSeconds(15),
            rows: Int = 0,
        ): RuliteMcpClient {
            require(rows >= 0) { "rows must be non-negative" }
            killSwitch.check()
            val pb = ProcessBuilder(listOf(binaryPath.toString(), "--rows", rows.toString()))
            pb.redirectError(ProcessBuilder.Redirect.DISCARD)
            scrubEnvironment(pb.environment())
            val proc = try {
                pb.start()
            } catch (e: Exception) {
                throw RuliteMcpException("Failed to start rulite-mcp at '$binaryPath': ${Redactor.excerpt(e.message ?: "exec", 160)}", e)
            }
            val writer = BufferedWriter(OutputStreamWriter(proc.outputStream, StandardCharsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8))
            val client = RuliteMcpClient(proc, writer, reader, killSwitch, timeout)
            try {
                client.initialize()
            } catch (e: Exception) {
                client.close()
                throw e
            }
            return client
        }
    }
}
