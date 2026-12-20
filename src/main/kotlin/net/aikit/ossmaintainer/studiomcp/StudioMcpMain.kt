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
import java.nio.file.Path
import kotlin.system.exitProcess

data class StudioMcpCliOptions(
    val mode: String = MODE_DRY_RUN_PLAN,
    val repoRoot: Path = Path.of("."),
    val studioOrigin: String = StudioMcpHttpClient.DEFAULT_STUDIO_ORIGIN,
    val mcpPath: String = StudioMcpHttpClient.DEFAULT_MCP_V2_PATH,
    val unixSocket: Path? = null,
    val orgFilter: String? = StudioRegistrationOptions.DEFAULT_ORG_SLUG,
    val studioProjectFilter: String? = null,
    val createProjectIfMissing: Boolean = false,
    val publicMcpUrl: String? = null,
    val registerFleetAgent: Boolean = false,
    val confirmationToken: String? = null,
    val writeReceipt: Boolean = false,
    val receiptPath: Path? = null,
    val emitMcpConfigPath: Path? = null,
    val host: String = "127.0.0.1",
    val port: Int = 8788,
    val httpPath: String = "/mcp",
    val bearerEnv: String? = null,
    val help: Boolean = false,
) {
    init {
        if (!help) {
            require(mode in VALID_MODES) {
                "Invalid --mode '$mode'. Expected one of $VALID_MODES"
            }
            require(port in 1..65535) { "Invalid --port '$port'" }
        }
    }

    fun toRegistrationOptions(authFlow: String): StudioRegistrationOptions =
        StudioRegistrationOptions(
            repoRoot = repoRoot,
            studioOrigin = studioOrigin,
            mcpPath = mcpPath,
            orgFilter = orgFilter,
            studioProjectFilter = studioProjectFilter,
            createProjectIfMissing = createProjectIfMissing,
            publicMcpUrl = publicMcpUrl,
            registerFleetAgent = registerFleetAgent,
            confirmationToken = confirmationToken,
            authFlow = authFlow,
            writeReceipt = writeReceipt,
            receiptPath = receiptPath ?: repoRoot.resolve(StudioRegistrationOptions.DEFAULT_RECEIPT_PATH),
        )

    companion object {
        const val MODE_OAUTH_LOGIN_AND_REGISTER = "oauth-login-and-register"
        const val MODE_REGISTER = "register"
        const val MODE_SERVE_STDIO = "serve-stdio"
        const val MODE_SERVE_HTTP = "serve-http"
        const val MODE_EMIT_MCP_CONFIG = "emit-mcp-config"
        const val MODE_DRY_RUN_PLAN = "dry-run-plan"

        val VALID_MODES: Set<String> = sortedSetOf(
            MODE_OAUTH_LOGIN_AND_REGISTER,
            MODE_REGISTER,
            MODE_SERVE_STDIO,
            MODE_SERVE_HTTP,
            MODE_EMIT_MCP_CONFIG,
            MODE_DRY_RUN_PLAN,
        )

        fun parse(args: Array<String>): StudioMcpCliOptions {
            var mode = MODE_DRY_RUN_PLAN
            var repoRoot = Path.of(".")
            var studioOrigin = StudioMcpHttpClient.DEFAULT_STUDIO_ORIGIN
            var mcpPath = StudioMcpHttpClient.DEFAULT_MCP_V2_PATH
            var unixSocket: Path? = null
            var orgFilter: String? = StudioRegistrationOptions.DEFAULT_ORG_SLUG
            var studioProjectFilter: String? = null
            var createProjectIfMissing = false
            var publicMcpUrl: String? = null
            var registerFleetAgent = false
            var confirmationToken: String? = null
            var writeReceipt = false
            var receiptPath: Path? = null
            var emitMcpConfigPath: Path? = null
            var host = "127.0.0.1"
            var port = 8788
            var httpPath = "/mcp"
            var bearerEnv: String? = null

            var i = 0
            while (i < args.size) {
                val token = args[i]
                if (token == "--help" || token == "-h") {
                    return StudioMcpCliOptions(help = true)
                }
                val (flag, inlineValue) = if (token.startsWith("--") && '=' in token) {
                    token.substringBefore('=') to token.substringAfter('=')
                } else {
                    token to null
                }
                fun nextValue(): String {
                    if (inlineValue != null) return inlineValue
                    if (i + 1 >= args.size) {
                        throw IllegalArgumentException("Missing value for flag '$flag'")
                    }
                    i++
                    return args[i]
                }
                fun parseBool(raw: String?): Boolean =
                    if (raw == null) true
                    else when (raw.trim().lowercase()) {
                        "true", "1", "yes" -> true
                        "false", "0", "no" -> false
                        else -> throw IllegalArgumentException("Invalid boolean '$raw' for '$flag'")
                    }

                when (flag) {
                    "--mode" -> {
                        mode = nextValue()
                        if (mode == MODE_EMIT_MCP_CONFIG && inlineValue == null &&
                            i + 1 < args.size && !args[i + 1].startsWith("--")
                        ) {
                            i++
                            emitMcpConfigPath = Path.of(args[i])
                        }
                    }

                    "--repo-root" -> repoRoot = Path.of(nextValue())
                    "--studio-origin" -> studioOrigin = nextValue()
                    "--mcp-path" -> mcpPath = nextValue()
                    "--unix-socket" -> unixSocket = Path.of(nextValue())
                    "--org" -> orgFilter = nextValue()
                    "--studio-project" -> studioProjectFilter = nextValue()
                    "--create-project-if-missing" -> createProjectIfMissing = parseBool(inlineValue)
                    "--public-mcp-url" -> publicMcpUrl = nextValue()
                    "--register-fleet-agent" -> registerFleetAgent = parseBool(inlineValue)
                    "--confirmation-token" -> confirmationToken = nextValue()
                    "--write-receipt" -> writeReceipt = parseBool(inlineValue)
                    "--receipt-path" -> receiptPath = Path.of(nextValue())
                    "--emit-mcp-config" -> emitMcpConfigPath = Path.of(nextValue())
                    "--host" -> host = nextValue()
                    "--port" -> port = nextValue().toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid integer for --port")
                    "--http-path" -> httpPath = nextValue()
                    "--bearer-env" -> bearerEnv = nextValue()
                    else -> throw IllegalArgumentException("Unknown flag '$flag'")
                }
                i++
            }

            return StudioMcpCliOptions(
                mode = mode,
                repoRoot = repoRoot,
                studioOrigin = studioOrigin,
                mcpPath = mcpPath,
                unixSocket = unixSocket,
                orgFilter = orgFilter,
                studioProjectFilter = studioProjectFilter,
                createProjectIfMissing = createProjectIfMissing,
                publicMcpUrl = publicMcpUrl,
                registerFleetAgent = registerFleetAgent,
                confirmationToken = confirmationToken,
                writeReceipt = writeReceipt,
                receiptPath = receiptPath,
                emitMcpConfigPath = emitMcpConfigPath,
                host = host,
                port = port,
                httpPath = httpPath,
                bearerEnv = bearerEnv,
            )
        }

        fun usage(): String = """
            Usage: StudioMcpMainKt [options]
              --mode <mode>                 oauth-login-and-register | register | serve-stdio | serve-http | emit-mcp-config | dry-run-plan
              --repo-root <dir>             Repository root containing registry.yaml (default: .)
              --studio-origin <url>         Studio API origin (default: https://studio-api.ai-kit.net)
              --mcp-path <path>             Studio MCP v2 path (default: /mcp/v2)
              --unix-socket <path>          Local 0600 AF_UNIX RAM proxy socket
              --org <slug|id>               Target Studio organization (default: AIKitLLC)
              --studio-project <id|name>    Target Studio project under org (ADR-025)
              --create-project-if-missing   Create 'OSS Maintainer Polyglot Harness' project if absent
              --public-mcp-url <https://..> Register remote oss-maintainer-mcp via POST /mcp-servers
              --register-fleet-agent        Initiate two-step Fleet agent registration
              --confirmation-token <tok>    Single-use Fleet confirmation token (only after human approval)
              --write-receipt               Persist redacted receipt JSON (default: triage-state/studio-mcp-registration.json)
              --receipt-path <path>         Override receipt output path
              --emit-mcp-config <path>      Generate .mcp.json descriptor
              --host <host>                 HTTP bind host for serve-http (default: 127.0.0.1)
              --port <port>                 HTTP bind port for serve-http (default: 8788)
              --http-path <path>            HTTP endpoint path for serve-http (default: /mcp)
              --bearer-env <ENV_VAR>        Env var name holding bearer token (never passed on CLI)
              --help                        Show this help
        """.trimIndent()
    }
}

object StudioMcpCli {
    fun run(args: Array<String>, env: Map<String, String> = System.getenv()): Int {
        val options = try {
            StudioMcpCliOptions.parse(args)
        } catch (e: IllegalArgumentException) {
            System.err.println("ERROR: ${e.message}")
            return 2
        }

        if (options.help) {
            println(StudioMcpCliOptions.usage())
            return 0
        }

        val registrar = StudioMcpRegistrar()
        return when (options.mode) {
            StudioMcpCliOptions.MODE_DRY_RUN_PLAN -> {
                val receipt = registrar.buildDryRunPlan(options.toRegistrationOptions("dry-run"))
                if (options.writeReceipt) {
                    registrar.writeReceipt(
                        options.receiptPath ?: options.repoRoot.resolve(StudioRegistrationOptions.DEFAULT_RECEIPT_PATH),
                        receipt,
                    )
                }
                print(registrar.renderReceiptJson(receipt))
                0
            }

            StudioMcpCliOptions.MODE_EMIT_MCP_CONFIG -> {
                val target = options.emitMcpConfigPath
                if (target == null) {
                    print(registrar.buildMcpConfigJson(options.repoRoot, options.studioOrigin))
                } else {
                    registrar.emitMcpConfig(target, options.repoRoot, options.studioOrigin)
                    println("Wrote MCP config to $target")
                }
                0
            }

            StudioMcpCliOptions.MODE_SERVE_STDIO -> {
                OssMaintainerMcpServer(repoRoot = options.repoRoot).serveStdio()
                0
            }

            StudioMcpCliOptions.MODE_SERVE_HTTP -> {
                val bearerChars = options.bearerEnv?.let { envName ->
                    env[envName]?.takeIf { it.isNotBlank() }?.toCharArray()
                }
                try {
                    OssMaintainerMcpServer(repoRoot = options.repoRoot).serveHttp(
                        host = options.host,
                        port = options.port,
                        path = options.httpPath,
                        bearerToken = bearerChars,
                    )
                    0
                } finally {
                    bearerChars?.fill('\u0000')
                }
            }

            StudioMcpCliOptions.MODE_OAUTH_LOGIN_AND_REGISTER -> {
                val oauthClient = StudioCloudOAuthClient()
                val session = try {
                    oauthClient.startSession(studioOrigin = options.studioOrigin)
                } catch (e: Exception) {
                    System.err.println("ERROR: ${Redactor.excerpt(e.message ?: "oauth start failed", 240)}")
                    return 1
                }
                System.err.println("1-Click Studio OAuth approval link (BP-M10, RAM-only token):")
                System.err.println("  ${session.verificationUri}")
                System.err.println("Waiting for approval (expires in ${session.expiresInSeconds}s)...")
                val token = try {
                    oauthClient.pollForToken(session)
                } catch (e: Exception) {
                    session.wipe()
                    System.err.println("ERROR: ${Redactor.excerpt(e.message ?: "oauth poll failed", 240)}")
                    return 1
                }
                token.use { bearer ->
                    StudioMcpHttpClient.forOrigin(
                        studioOrigin = options.studioOrigin,
                        mcpPath = options.mcpPath,
                        bearerToken = bearer,
                    ).use { client ->
                        executeRegister(registrar, client, options.toRegistrationOptions("cloud-oauth-1click-pkce"))
                    }
                }
            }

            StudioMcpCliOptions.MODE_REGISTER -> {
                if (options.unixSocket != null) {
                    StudioMcpHttpClient.forUnixSocket(
                        socketPath = options.unixSocket,
                        mcpPath = options.mcpPath,
                    ).use { client ->
                        executeRegister(registrar, client, options.toRegistrationOptions("unix-socket-ram-proxy"))
                    }
                } else {
                    val envName = options.bearerEnv ?: "STUDIO_MCP_BEARER_TOKEN"
                    val raw = env[envName]?.takeIf { it.isNotBlank() }
                    if (raw == null) {
                        System.err.println(
                            "ERROR: No --unix-socket provided and env '$envName' is unset. " +
                                "Prefer --mode oauth-login-and-register (BP-M10 1-click OAuth) or --mode dry-run-plan.",
                        )
                        return 2
                    }
                    InMemoryBearerToken(raw.toCharArray()).use { bearer ->
                        StudioMcpHttpClient.forOrigin(
                            studioOrigin = options.studioOrigin,
                            mcpPath = options.mcpPath,
                            bearerToken = bearer,
                        ).use { client ->
                            executeRegister(registrar, client, options.toRegistrationOptions("bearer-env"))
                        }
                    }
                }
            }

            else -> 2
        }
    }

    private fun executeRegister(
        registrar: StudioMcpRegistrar,
        client: StudioMcpHttpClient,
        options: StudioRegistrationOptions,
    ): Int {
        val result = registrar.register(client, options)
        print(registrar.renderReceiptJson(result.receipt))
        result.warnings.forEach { System.err.println("WARN: $it") }
        result.pendingConfirmationChallenge?.let { ch ->
            System.err.println("ACTION REQUIRED (Fleet two-step confirmation): ${ch.questionForUser}")
        }
        return when (result.receipt.status) {
            StudioRegistrationReceipt.STATUS_REGISTERED,
            StudioRegistrationReceipt.STATUS_NEEDS_CONFIRMATION,
            -> 0
            else -> 1
        }
    }
}

fun main(args: Array<String>) {
    exitProcess(StudioMcpCli.run(args))
}
