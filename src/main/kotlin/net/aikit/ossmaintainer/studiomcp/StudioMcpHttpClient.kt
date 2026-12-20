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

import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.Redactor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.net.StandardProtocolFamily
import java.net.URI
import java.net.UnixDomainSocketAddress
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

class StudioMcpClientException(
    message: String,
    val statusCode: Int? = null,
    val rpcErrorCode: Int? = null,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

data class StudioBatchCall(
    val tool: String,
    val arguments: Map<String, Any?> = emptyMap(),
    val fields: List<String>? = null,
    val compact: Boolean? = null,
    val confirmationToken: String? = null,
)

/**
 * Preview-and-confirm challenge returned by AI Kit Studio Fleet triggers
 * (`user_confirmation_required`). Must be surfaced to a human; never auto-confirm.
 */
data class FleetConfirmationChallenge(
    val action: String?,
    val tool: String?,
    val summary: String?,
    val questionForUser: String,
    val confirmationToken: String,
    val expiresAt: String?,
    val nextStep: String?,
) {
    override fun toString(): String =
        "FleetConfirmationChallenge(action=$action, tool=$tool, summary=$summary, questionForUser=$questionForUser, confirmationToken=[REDACTED], expiresAt=$expiresAt)"
}

data class StudioToolResult(
    val rawResult: JsonNode,
    val payload: JsonNode,
    val isError: Boolean,
    val confirmationChallenge: FleetConfirmationChallenge? = null,
) {
    val requiresConfirmation: Boolean
        get() = confirmationChallenge != null
}

/**
 * Outbound Streamable HTTP MCP v2 client for AI Kit Studio.
 *
 * Supports:
 * - Remote HTTPS (`https://studio-api.ai-kit.net/mcp/v2`, `/mcp/v2/read`, `/mcp/v2/read/orgs/{orgId}`)
 * - Loopback HTTP (`http://127.0.0.1:*`, `http://localhost:*`, `http://[::1]:*`) — plain HTTP to non-loopback hosts is refused
 * - Local `0600` Unix domain socket proxy (`--unix-socket`) via JDK 21 [UnixDomainSocketAddress]
 *
 * Enforces the Studio Main Brain ordering invariant:
 * `initialize()` -> `studioGetStarted()` MUST run before `studioSearch` / `studioExecute` / `studioExecuteRead`.
 */
class StudioMcpHttpClient private constructor(
    private val endpointUri: URI?,
    private val unixSocketPath: Path?,
    private val unixRequestPath: String,
    private val bearerToken: InMemoryBearerToken?,
    private val httpClient: HttpClient,
    private val killSwitch: KillSwitch?,
    private val requestTimeout: Duration,
    private val requireOwnerOnlySocket: Boolean,
) : AutoCloseable {

    private val mapper: JsonMapper = JsonMapper.builder().build()
    private val nextId = AtomicLong(1L)

    @Volatile
    private var sessionId: String? = null

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var getStartedCalled: Boolean = false

    fun currentSessionId(): String? = sessionId
    fun isInitialized(): Boolean = initialized
    fun hasCalledGetStarted(): Boolean = getStartedCalled

    fun initialize(
        clientName: String = "oss-maintainer-agent",
        clientVersion: String = "0.1.0",
    ): JsonNode {
        val params = linkedMapOf<String, Any?>(
            "protocolVersion" to PROTOCOL_VERSION,
            "capabilities" to emptyMap<String, Any>(),
            "clientInfo" to linkedMapOf(
                "name" to clientName,
                "version" to clientVersion,
            ),
        )
        val result = rpc("initialize", params)
        sendNotification("notifications/initialized", emptyMap())
        initialized = true
        return result
    }

    fun studioGetStarted(): JsonNode {
        check(initialized) { "MCP initialize() must be called before studio_get_started" }
        val result = callRawTool("studio_get_started", emptyMap())
        if (result.isError) {
            throw StudioMcpClientException("studio_get_started failed: ${Redactor.excerpt(result.payload.toString(), 220)}")
        }
        getStartedCalled = true
        return result.payload
    }

    fun studioSearch(
        area: String? = null,
        query: String? = null,
        tool: String? = null,
        access: String? = null,
        includeSchema: Boolean? = null,
        limit: Int? = null,
    ): JsonNode {
        requireMainBrainReady("studio_search")
        val args = linkedMapOf<String, Any?>()
        if (!area.isNullOrBlank()) args["area"] = area
        if (!query.isNullOrBlank()) args["query"] = query
        if (!tool.isNullOrBlank()) args["tool"] = tool
        if (!access.isNullOrBlank()) args["access"] = access
        if (includeSchema != null) args["includeSchema"] = includeSchema
        if (limit != null) args["limit"] = limit
        val result = callRawTool("studio_search", args)
        if (result.isError) {
            throw StudioMcpClientException("studio_search failed: ${Redactor.excerpt(result.payload.toString(), 220)}")
        }
        return result.payload
    }

    fun studioExecute(
        tool: String,
        arguments: Map<String, Any?> = emptyMap(),
        fields: List<String>? = null,
        compact: Boolean? = null,
        confirmationToken: String? = null,
    ): StudioToolResult {
        requireMainBrainReady("studio_execute")
        require(tool.isNotBlank()) { "tool name must not be blank" }
        val args = linkedMapOf<String, Any?>(
            "tool" to tool,
            "arguments" to arguments,
        )
        if (!fields.isNullOrEmpty()) args["fields"] = fields
        if (compact != null) args["compact"] = compact
        if (!confirmationToken.isNullOrBlank()) args["confirmationToken"] = confirmationToken
        return callRawTool("studio_execute", args)
    }

    fun studioExecuteRead(
        tool: String,
        arguments: Map<String, Any?> = emptyMap(),
        fields: List<String>? = null,
        compact: Boolean? = null,
    ): StudioToolResult {
        requireMainBrainReady("studio_execute_read")
        require(tool.isNotBlank()) { "tool name must not be blank" }
        val args = linkedMapOf<String, Any?>(
            "tool" to tool,
            "arguments" to arguments,
        )
        if (!fields.isNullOrEmpty()) args["fields"] = fields
        if (compact != null) args["compact"] = compact
        return callRawTool("studio_execute_read", args)
    }

    fun studioExecuteBatch(
        calls: List<StudioBatchCall>,
        parallel: Boolean? = null,
        fields: List<String>? = null,
        compact: Boolean? = null,
        readOnly: Boolean = false,
    ): StudioToolResult {
        val metaTool = if (readOnly) "studio_execute_read" else "studio_execute"
        requireMainBrainReady(metaTool)
        require(calls.size in 1..MAX_BATCH_CALLS) {
            "Batch calls must contain 1..$MAX_BATCH_CALLS items, got ${calls.size}"
        }
        val serializedCalls = calls.map { call ->
            require(call.tool.isNotBlank()) { "Batch call tool name must not be blank" }
            linkedMapOf<String, Any?>().apply {
                put("tool", call.tool)
                put("arguments", call.arguments)
                if (!call.fields.isNullOrEmpty()) put("fields", call.fields)
                if (call.compact != null) put("compact", call.compact)
                if (!readOnly && !call.confirmationToken.isNullOrBlank()) {
                    put("confirmationToken", call.confirmationToken)
                }
            }
        }
        val args = linkedMapOf<String, Any?>("calls" to serializedCalls)
        if (parallel != null) args["parallel"] = parallel
        if (!fields.isNullOrEmpty()) args["fields"] = fields
        if (compact != null) args["compact"] = compact
        return callRawTool(metaTool, args)
    }

    private fun requireMainBrainReady(toolName: String) {
        check(initialized && getStartedCalled) {
            "AI Kit Studio Main Brain invariant violated: call initialize() then studioGetStarted() before $toolName"
        }
    }

    private fun callRawTool(toolName: String, arguments: Map<String, Any?>): StudioToolResult {
        val result = rpc(
            method = "tools/call",
            params = linkedMapOf(
                "name" to toolName,
                "arguments" to arguments,
            ),
        )
        val isError = result.path("isError").asBoolean(false)
        val payload = extractPayload(result)
        val challenge = detectConfirmationChallenge(payload)
        return StudioToolResult(
            rawResult = result,
            payload = payload,
            isError = isError,
            confirmationChallenge = challenge,
        )
    }

    private fun extractPayload(result: JsonNode): JsonNode {
        val structured = result.get("structuredContent")
        if (structured != null && !structured.isNull && !structured.isMissingNode) {
            return structured
        }
        val text = result.path("content").firstOrNull()?.path("text")?.asString("")
        if (!text.isNullOrBlank()) {
            return try {
                mapper.readTree(text)
            } catch (_: Exception) {
                mapper.createObjectNode().put("text", text)
            }
        }
        return result
    }

    private fun detectConfirmationChallenge(payload: JsonNode): FleetConfirmationChallenge? {
        if (!payload.isObject) return null
        val err = payload.path("error").asString("")
        val requires = payload.path("requiresConfirmation").asBoolean(false)
        val token = payload.path("confirmationToken").asString("")
        val question = payload.path("questionForUser").asString("")
        if (err != "user_confirmation_required" && !(requires && token.isNotBlank() && question.isNotBlank())) {
            return null
        }
        if (token.isBlank() || question.isBlank()) return null
        return FleetConfirmationChallenge(
            action = payload.path("action").asString("").takeIf { it.isNotBlank() },
            tool = payload.path("tool").asString("").takeIf { it.isNotBlank() },
            summary = payload.path("summary").asString("").takeIf { it.isNotBlank() },
            questionForUser = question,
            confirmationToken = token,
            expiresAt = payload.path("expiresAt").asString("").takeIf { it.isNotBlank() },
            nextStep = payload.path("nextStep").asString("").takeIf { it.isNotBlank() },
        )
    }

    private fun sendNotification(method: String, params: Map<String, Any?>) {
        val body = mapper.writeValueAsString(
            linkedMapOf(
                "jsonrpc" to "2.0",
                "method" to method,
                "params" to params,
            ),
        )
        runCatching { postJsonRpc(body, expectResponse = false) }
    }

    private fun rpc(method: String, params: Map<String, Any?>): JsonNode {
        val id = nextId.getAndIncrement()
        val body = mapper.writeValueAsString(
            linkedMapOf(
                "jsonrpc" to "2.0",
                "id" to id,
                "method" to method,
                "params" to params,
            ),
        )
        val response = postJsonRpc(body, expectResponse = true)
        if (response.statusCode !in 200..299) {
            throw StudioMcpClientException(
                "Studio MCP HTTP ${response.statusCode} on '$method': ${Redactor.excerpt(response.body, 220)}",
                statusCode = response.statusCode,
            )
        }
        val rpcJson = parseRpcResponseBody(response.contentType, response.body, id)
        val err = rpcJson.get("error")
        if (err != null && !err.isNull && !err.isMissingNode) {
            val code = err.path("code").asInt(-1)
            val msg = Redactor.excerpt(err.path("message").asString("unknown error"), 220)
            throw StudioMcpClientException(
                "Studio MCP JSON-RPC error ($code) on '$method': $msg",
                statusCode = response.statusCode,
                rpcErrorCode = code,
            )
        }
        return rpcJson.get("result") ?: mapper.createObjectNode()
    }

    private fun parseRpcResponseBody(contentType: String, body: String, expectedId: Long): JsonNode {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) {
            throw StudioMcpClientException("Studio MCP returned empty response body for id=$expectedId")
        }
        val isSse = contentType.contains("text/event-stream", ignoreCase = true) ||
            trimmed.startsWith("event:") || trimmed.startsWith("data:")
        if (!isSse) {
            return try {
                mapper.readTree(trimmed)
            } catch (e: Exception) {
                throw StudioMcpClientException("Studio MCP returned malformed JSON", cause = e)
            }
        }

        // Parse SSE frames (`data: {...}`), preferring the frame whose JSON-RPC id matches expectedId.
        var lastParsed: JsonNode? = null
        val dataBuffer = StringBuilder()
        fun flushEvent(): JsonNode? {
            if (dataBuffer.isEmpty()) return null
            val candidate = dataBuffer.toString().trim()
            dataBuffer.setLength(0)
            if (candidate.isEmpty() || candidate == "[DONE]") return null
            val parsed = runCatching { mapper.readTree(candidate) }.getOrNull() ?: return null
            lastParsed = parsed
            val idNode = parsed.get("id")
            if (idNode != null && !idNode.isNull && idNode.asLong(-1L) == expectedId) {
                return parsed
            }
            return null
        }

        for (line in trimmed.lineSequence()) {
            if (line.isBlank()) {
                val matched = flushEvent()
                if (matched != null) return matched
            } else if (line.startsWith("data:")) {
                if (dataBuffer.isNotEmpty()) dataBuffer.append('\n')
                dataBuffer.append(line.removePrefix("data:").trimStart())
            }
        }
        flushEvent()?.let { return it }
        return lastParsed ?: throw StudioMcpClientException("Studio MCP SSE stream contained no JSON-RPC payload")
    }

    private data class RawHttpResponse(
        val statusCode: Int,
        val contentType: String,
        val body: String,
    )

    private fun postJsonRpc(jsonBody: String, expectResponse: Boolean): RawHttpResponse {
        killSwitch?.check()
        return if (unixSocketPath != null) {
            postViaUnixSocket(jsonBody)
        } else {
            postViaHttp(jsonBody, expectResponse)
        }
    }

    private fun postViaHttp(jsonBody: String, expectResponse: Boolean): RawHttpResponse {
        val uri = checkNotNull(endpointUri)
        val builder = HttpRequest.newBuilder()
            .uri(uri)
            .timeout(requestTimeout)
            .header("Content-Type", "application/json")
            .header("Accept", ACCEPT_HEADER)
            .header("MCP-Protocol-Version", PROTOCOL_VERSION)
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))

        sessionId?.let { builder.header(SESSION_ID_HEADER, it) }

        val send = { req: HttpRequest ->
            val res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            res.headers().firstValue(SESSION_ID_HEADER).ifPresent { sid ->
                if (sid.isNotBlank()) sessionId = sid.trim()
            }
            val ct = res.headers().firstValue("Content-Type").orElse("application/json")
            RawHttpResponse(res.statusCode(), ct, if (!expectResponse && res.statusCode() == 202) "" else res.body())
        }

        return try {
            if (bearerToken != null) {
                bearerToken.withAuthorizationHeader { authHeader ->
                    builder.header("Authorization", authHeader)
                    send(builder.build())
                }
            } else {
                send(builder.build())
            }
        } catch (e: StudioMcpClientException) {
            throw e
        } catch (e: Exception) {
            throw StudioMcpClientException(
                "Studio MCP HTTP transport failed: ${Redactor.excerpt(e.message ?: e.javaClass.simpleName, 180)}",
                cause = e,
            )
        }
    }

    private fun postViaUnixSocket(jsonBody: String): RawHttpResponse {
        val sockPath = checkNotNull(unixSocketPath)
        if (!Files.exists(sockPath)) {
            throw StudioMcpClientException("Unix domain socket not found: $sockPath")
        }
        if (requireOwnerOnlySocket) {
            runCatching { Files.getPosixFilePermissions(sockPath) }.onSuccess { perms ->
                val forbidden = setOf(
                    PosixFilePermission.GROUP_READ,
                    PosixFilePermission.GROUP_WRITE,
                    PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ,
                    PosixFilePermission.OTHERS_WRITE,
                    PosixFilePermission.OTHERS_EXECUTE,
                )
                if (perms.any { it in forbidden }) {
                    throw StudioMcpClientException(
                        "Refusing Unix domain socket $sockPath with non-0600 permissions: $perms",
                    )
                }
            }
        }

        val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        val headerBuilder = StringBuilder()
        headerBuilder.append("POST ").append(unixRequestPath).append(" HTTP/1.1\r\n")
        headerBuilder.append("Host: localhost\r\n")
        headerBuilder.append("Content-Type: application/json\r\n")
        headerBuilder.append("Accept: ").append(ACCEPT_HEADER).append("\r\n")
        headerBuilder.append("MCP-Protocol-Version: ").append(PROTOCOL_VERSION).append("\r\n")
        sessionId?.let { headerBuilder.append(SESSION_ID_HEADER).append(": ").append(it).append("\r\n") }
        headerBuilder.append("Content-Length: ").append(bodyBytes.size).append("\r\n")
        headerBuilder.append("Connection: close\r\n")

        val rawResponseBytes = try {
            val address = UnixDomainSocketAddress.of(sockPath)
            SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                channel.connect(address)
                val fullRequest = if (bearerToken != null) {
                    bearerToken.withAuthorizationHeader { authHeader ->
                        headerBuilder.append("Authorization: ").append(authHeader).append("\r\n\r\n")
                        headerBuilder.toString().toByteArray(StandardCharsets.UTF_8) + bodyBytes
                    }
                } else {
                    headerBuilder.append("\r\n")
                    headerBuilder.toString().toByteArray(StandardCharsets.UTF_8) + bodyBytes
                }
                val writeBuf = ByteBuffer.wrap(fullRequest)
                while (writeBuf.hasRemaining()) {
                    channel.write(writeBuf)
                }
                val out = ByteArrayOutputStream()
                val readBuf = ByteBuffer.allocate(8192)
                while (true) {
                    readBuf.clear()
                    val n = channel.read(readBuf)
                    if (n < 0) break
                    if (n > 0) {
                        out.write(readBuf.array(), 0, n)
                    }
                }
                out.toByteArray()
            }
        } catch (e: StudioMcpClientException) {
            throw e
        } catch (e: Exception) {
            throw StudioMcpClientException(
                "Studio MCP Unix socket transport failed: ${Redactor.excerpt(e.message ?: e.javaClass.simpleName, 180)}",
                cause = e,
            )
        }

        return parseRawHttpResponse(rawResponseBytes)
    }

    private fun parseRawHttpResponse(bytes: ByteArray): RawHttpResponse {
        val text = String(bytes, StandardCharsets.UTF_8)
        val sepIdx = text.indexOf("\r\n\r\n")
        val sepLen = if (sepIdx >= 0) 4 else 2
        val headerSplit = if (sepIdx >= 0) sepIdx else text.indexOf("\n\n")
        if (headerSplit < 0) {
            throw StudioMcpClientException("Malformed HTTP response over Unix domain socket")
        }
        val headerBlock = text.substring(0, headerSplit)
        val rawBody = text.substring(headerSplit + sepLen)
        val headerLines = headerBlock.split(Regex("\r?\n"))
        val statusLine = headerLines.firstOrNull().orEmpty()
        val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
            ?: throw StudioMcpClientException("Invalid HTTP status line over Unix socket: ${Redactor.excerpt(statusLine, 60)}")

        val headers = linkedMapOf<String, String>()
        headerLines.drop(1).forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }
        headers[SESSION_ID_HEADER.lowercase()]?.takeIf { it.isNotBlank() }?.let { sessionId = it }
        val contentType = headers["content-type"] ?: "application/json"
        val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        val decodedBody = if (isChunked) decodeChunked(rawBody) else rawBody
        return RawHttpResponse(statusCode, contentType, decodedBody)
    }

    private fun decodeChunked(chunked: String): String {
        val out = StringBuilder()
        var pos = 0
        while (pos < chunked.length) {
            val lineEnd = chunked.indexOf("\r\n", pos)
            if (lineEnd < 0) break
            val sizeHex = chunked.substring(pos, lineEnd).substringBefore(';').trim()
            val size = sizeHex.toIntOrNull(16) ?: break
            if (size == 0) break
            val start = lineEnd + 2
            val end = (start + size).coerceAtMost(chunked.length)
            out.append(chunked, start, end)
            pos = end + 2
        }
        return out.toString()
    }

    override fun close() {
        sessionId = null
    }

    companion object {
        const val PROTOCOL_VERSION = "2025-06-18"
        const val ACCEPT_HEADER = "application/json, text/event-stream"
        const val SESSION_ID_HEADER = "Mcp-Session-Id"
        const val DEFAULT_STUDIO_ORIGIN = "https://studio-api.ai-kit.net"
        const val DEFAULT_MCP_V2_PATH = "/mcp/v2"
        const val DEFAULT_MCP_V2_READ_PATH = "/mcp/v2/read"
        const val MAX_BATCH_CALLS = 10

        fun forEndpoint(
            endpointUrl: String,
            bearerToken: InMemoryBearerToken? = null,
            httpClient: HttpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build(),
            killSwitch: KillSwitch? = null,
            requestTimeout: Duration = Duration.ofSeconds(30),
        ): StudioMcpHttpClient {
            val validated = StudioEndpointPolicy.validateEndpointUrl(endpointUrl)
            return StudioMcpHttpClient(
                endpointUri = validated,
                unixSocketPath = null,
                unixRequestPath = validated.rawPath.ifBlank { DEFAULT_MCP_V2_PATH },
                bearerToken = bearerToken,
                httpClient = httpClient,
                killSwitch = killSwitch,
                requestTimeout = requestTimeout,
                requireOwnerOnlySocket = false,
            )
        }

        fun forOrigin(
            studioOrigin: String = DEFAULT_STUDIO_ORIGIN,
            mcpPath: String = DEFAULT_MCP_V2_PATH,
            bearerToken: InMemoryBearerToken? = null,
            httpClient: HttpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build(),
            killSwitch: KillSwitch? = null,
            requestTimeout: Duration = Duration.ofSeconds(30),
        ): StudioMcpHttpClient {
            val originUri = StudioEndpointPolicy.validateOrigin(studioOrigin)
            val normalizedPath = if (mcpPath.startsWith('/')) mcpPath else "/$mcpPath"
            return forEndpoint(
                endpointUrl = originUri.toString().removeSuffix("/") + normalizedPath,
                bearerToken = bearerToken,
                httpClient = httpClient,
                killSwitch = killSwitch,
                requestTimeout = requestTimeout,
            )
        }

        fun forUnixSocket(
            socketPath: Path,
            mcpPath: String = DEFAULT_MCP_V2_PATH,
            bearerToken: InMemoryBearerToken? = null,
            killSwitch: KillSwitch? = null,
            requireOwnerOnlySocket: Boolean = true,
            requestTimeout: Duration = Duration.ofSeconds(30),
        ): StudioMcpHttpClient {
            val normalizedPath = if (mcpPath.startsWith('/')) mcpPath else "/$mcpPath"
            return StudioMcpHttpClient(
                endpointUri = null,
                unixSocketPath = socketPath,
                unixRequestPath = normalizedPath,
                bearerToken = bearerToken,
                httpClient = HttpClient.newHttpClient(),
                killSwitch = killSwitch,
                requestTimeout = requestTimeout,
                requireOwnerOnlySocket = requireOwnerOnlySocket,
            )
        }
    }
}
