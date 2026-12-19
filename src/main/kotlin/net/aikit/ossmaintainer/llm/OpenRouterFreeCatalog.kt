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
package net.aikit.ossmaintainer.llm

import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * Ranked OpenRouter `$0` model candidate ordered by total token volume.
 */
data class OpenRouterFreeCandidate(
    val modelId: String,
    val totalVolumeTokens: Long,
    val contextLength: Int,
    val supportsJsonObject: Boolean,
) {
    init {
        require(modelId == LlmProviderEndpoint.OpenRouterFree.DEFAULT_MODEL || modelId.endsWith(":free")) {
            "OpenRouterFreeCandidate only allows 'openrouter/free' or ':free' models (got '$modelId')"
        }
    }

    fun toEndpoint(): LlmProviderEndpoint.OpenRouterFree =
        LlmProviderEndpoint.OpenRouterFree(
            model = modelId,
            supportsJsonObject = supportsJsonObject,
        )
}

/**
 * Discovers live OpenRouter `:free` models and ranks them strictly descending by total token
 * volume (`total_prompt_tokens + total_completion_tokens`) from `openrouter.ai/rankings?view=week`,
 * appending `openrouter/free` as the final unified fallback router.
 */
object OpenRouterFreeCatalog {
    const val MODELS_URL = "https://openrouter.ai/api/v1/models"
    const val RANKINGS_URL = "https://openrouter.ai/rankings?view=week"
    private const val MAX_FETCH_BYTES = 4 * 1024 * 1024
    private const val USER_AGENT = "oss-maintainer-agent/0.1.0"

    private val mapper: JsonMapper = JsonMapper.builder().build()
    private val MODEL_CHUNK_REGEX = Regex("""\{[^{}]*"model_permaslug":"[^"]*"[^{}]*\}""")
    private val TRAILING_DATE_REGEX = Regex("""-\d{8}$""")

    /**
     * Verified snapshot captured 2026-12-19 from `openrouter.ai/rankings?view=week` and
     * `openrouter.ai/api/v1/models` (tool-capable text/coding `:free` models only; excludes
     * audio/image-only models such as `lyria-*`). Used only when live discovery fails.
     */
    val VOLUME_ORDERED_FALLBACK_MODELS: List<OpenRouterFreeCandidate> = listOf(
        OpenRouterFreeCandidate("nvidia/nemotron-3-ultra-550b-a55b:free", 3_443_007_125_579L, 1_000_000, supportsJsonObject = false),
        OpenRouterFreeCandidate("nvidia/nemotron-3.5-super-vl:free", 2_904_117_535_891L, 1_000_000, supportsJsonObject = true),
        OpenRouterFreeCandidate("z-ai/glm-5.3:free", 2_433_078_517_054L, 1_048_576, supportsJsonObject = true),
        OpenRouterFreeCandidate("prime-intellect/intellect-4:free", 0L, 1_048_576, supportsJsonObject = true),
        OpenRouterFreeCandidate("recursive/flint-v1.1:free", 0L, 262_144, supportsJsonObject = true),
        OpenRouterFreeCandidate("google/gemma-4-31b-it:free", 0L, 262_144, supportsJsonObject = true),
        OpenRouterFreeCandidate("google/gemma-4-26b-a4b-it:free", 0L, 262_144, supportsJsonObject = true),
        OpenRouterFreeCandidate("nvidia/nemotron-3.5-lightning:free", 0L, 1_000_000, supportsJsonObject = false),
        OpenRouterFreeCandidate(LlmProviderEndpoint.OpenRouterFree.DEFAULT_MODEL, 0L, 200_000, supportsJsonObject = true),
    )

    private val FALLBACK_ORDER: Map<String, Int> =
        VOLUME_ORDERED_FALLBACK_MODELS.mapIndexed { idx, c -> c.modelId to idx }.toMap()

    fun discoverByTotalVolume(
        maxModels: Int = 8,
        httpClient: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build(),
        requestTimeout: Duration = Duration.ofSeconds(15),
    ): List<OpenRouterFreeCandidate> {
        val cap = maxModels.coerceIn(1, 20)
        val modelsJson = runCatching { fetchText(httpClient, MODELS_URL, requestTimeout) }.getOrNull()
        val rankingsHtml = runCatching { fetchText(httpClient, RANKINGS_URL, requestTimeout) }.getOrNull()
        if (modelsJson.isNullOrBlank()) {
            return withRouterLast(VOLUME_ORDERED_FALLBACK_MODELS, cap)
        }
        val ranked = runCatching {
            rankFromPayloads(modelsJson = modelsJson, rankingsHtml = rankingsHtml.orEmpty(), maxModels = cap)
        }.getOrNull()
        return if (ranked.isNullOrEmpty()) withRouterLast(VOLUME_ORDERED_FALLBACK_MODELS, cap) else ranked
    }

    internal fun rankFromPayloads(
        modelsJson: String,
        rankingsHtml: String,
        maxModels: Int = 8,
    ): List<OpenRouterFreeCandidate> {
        val cap = maxModels.coerceIn(1, 20)
        val volumeByBaseSlug = parseRankingVolumes(rankingsHtml)
        val root = mapper.readTree(modelsJson)
        val dataNode = root.path("data")
        if (!dataNode.isArray) return emptyList()

        val candidates = mutableListOf<OpenRouterFreeCandidate>()
        for (node in dataNode) {
            val id = node.path("id").asString("").trim()
            if (id.isEmpty() || !id.endsWith(":free") || id.startsWith("~")) continue
            val params = node.path("supported_parameters")
            val supportedParams: Set<String> = buildSet {
                if (params.isArray) {
                    for (entry in params) {
                        val value = entry.asString("").trim()
                        if (value.isNotEmpty()) {
                            add(value.lowercase(java.util.Locale.ROOT))
                        }
                    }
                }
            }
            if ("tools" !in supportedParams) continue
            val supportsJson = "response_format" in supportedParams || "structured_outputs" in supportedParams
            val ctx = node.path("context_length").asInt(0)
            val canonical = node.path("canonical_slug").asString("").trim()
            val volume = resolveVolume(id = id, canonicalSlug = canonical, volumes = volumeByBaseSlug)
            candidates += OpenRouterFreeCandidate(
                modelId = id,
                totalVolumeTokens = volume,
                contextLength = ctx,
                supportsJsonObject = supportsJson,
            )
        }

        val sorted = candidates
            .distinctBy { it.modelId }
            .sortedWith(
                compareByDescending<OpenRouterFreeCandidate> { it.totalVolumeTokens }
                    .thenBy { FALLBACK_ORDER[it.modelId] ?: Int.MAX_VALUE }
                    .thenByDescending { it.contextLength }
                    .thenBy { it.modelId },
            )
        return withRouterLast(sorted, cap)
    }

    internal fun parseRankingVolumes(rankingsHtml: String): Map<String, Long> {
        if (rankingsHtml.isBlank()) return emptyMap()
        val unescaped = rankingsHtml.replace("\\\"", "\"").replace("\\\\", "\\")
        val volumes = mutableMapOf<String, Long>()
        for (m in MODEL_CHUNK_REGEX.findAll(unescaped)) {
            val node = try {
                mapper.readTree(m.value)
            } catch (_: Exception) {
                continue
            }
            val slug = node.path("model_permaslug").asString("").trim().removeSuffix(":free")
            if (slug.isEmpty()) continue
            val total = node.path("total_prompt_tokens").asLong(0L) +
                node.path("total_completion_tokens").asLong(0L)
            if (total <= 0L) continue
            volumes[slug] = maxOf(volumes[slug] ?: 0L, total)
            val nodate = slug.replace(TRAILING_DATE_REGEX, "")
            if (nodate.isNotEmpty()) {
                volumes[nodate] = maxOf(volumes[nodate] ?: 0L, total)
            }
        }
        return volumes
    }

    fun parseExplicitModels(raw: String): List<OpenRouterFreeCandidate> {
        val knownJson = VOLUME_ORDERED_FALLBACK_MODELS.associateBy { it.modelId }
        val models = raw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .map { modelId ->
                val known = knownJson[modelId]
                OpenRouterFreeCandidate(
                    modelId = modelId,
                    totalVolumeTokens = known?.totalVolumeTokens ?: 0L,
                    contextLength = known?.contextLength ?: 0,
                    supportsJsonObject = known?.supportsJsonObject ?: false,
                )
            }
        return models
    }

    private fun resolveVolume(
        id: String,
        canonicalSlug: String,
        volumes: Map<String, Long>,
    ): Long {
        val baseId = id.removeSuffix(":free")
        val baseCanon = canonicalSlug.removeSuffix(":free")
        val nodateCanon = baseCanon.replace(TRAILING_DATE_REGEX, "")
        return maxOf(
            volumes[baseCanon] ?: 0L,
            volumes[baseId] ?: 0L,
            volumes[nodateCanon] ?: 0L,
        )
    }

    private fun withRouterLast(candidates: List<OpenRouterFreeCandidate>, maxModels: Int): List<OpenRouterFreeCandidate> {
        val nonRouter = candidates
            .filter { it.modelId != LlmProviderEndpoint.OpenRouterFree.DEFAULT_MODEL }
            .distinctBy { it.modelId }
        val router = OpenRouterFreeCandidate(
            modelId = LlmProviderEndpoint.OpenRouterFree.DEFAULT_MODEL,
            totalVolumeTokens = 0L,
            contextLength = 200_000,
            supportsJsonObject = true,
        )
        return if (maxModels <= 1) {
            listOf(router)
        } else {
            nonRouter.take(maxModels - 1) + router
        }
    }

    private fun fetchText(httpClient: HttpClient, url: String, timeout: Duration): String {
        val req = HttpRequest.newBuilder(URI.create(url))
            .GET()
            .timeout(timeout)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json,text/html")
            .build()
        val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream())
        if (resp.statusCode() !in 200..299) {
            error("HTTP ${resp.statusCode()} fetching $url")
        }
        return resp.body().use { input ->
            val buf = ByteArray(8192)
            val out = java.io.ByteArrayOutputStream()
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > MAX_FETCH_BYTES) break
                out.write(buf, 0, read)
            }
            out.toString(StandardCharsets.UTF_8)
        }
    }
}
