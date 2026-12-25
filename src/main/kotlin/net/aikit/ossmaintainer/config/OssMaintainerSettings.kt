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
package net.aikit.ossmaintainer.config

import java.nio.file.Path
import java.time.Duration

/**
 * Provider-neutral prompt caching settings for `OssMaintainerSettings`, `registry.yaml`,
 * and `maintainers/<project>/maintainer.yaml`.
 */
data class PromptCachingSettings(
    val enabled: Boolean = true,
    val promptCacheRetention: String? = null,
    val promptCacheKeyPrefix: String = DEFAULT_KEY_PREFIX,
) {
    /** Returns the retention policy only when prompt caching is enabled, else `null`. */
    fun effectiveRetention(): String? = if (enabled) promptCacheRetention else null

    /**
     * Builds a bounded, deterministic `cacheRoutingKey` for the given repository slug/name
     * and optional goal, or `null` when prompt caching is disabled or the repo name is blank.
     */
    fun routingKeyFor(repoSlugOrName: String, goal: String? = null): String? {
        if (!enabled) return null
        val repoName = repoSlugOrName.trim().substringAfterLast('/').takeIf { it.isNotBlank() } ?: return null
        val normalizedGoal = goal?.trim()?.takeIf { it.isNotBlank() }
        val raw = if (normalizedGoal != null) {
            "$promptCacheKeyPrefix-$normalizedGoal-$repoName"
        } else {
            "$promptCacheKeyPrefix-$repoName"
        }
        return raw.take(MAX_ROUTING_KEY_LENGTH)
    }

    /** Returns validation error messages prefixed with [prefix] (empty when valid). */
    fun validate(prefix: String = "prompt_caching"): List<String> {
        val errors = mutableListOf<String>()
        if (promptCacheRetention != null && promptCacheRetention !in ALLOWED_RETENTIONS) {
            errors += "$prefix.prompt_cache_retention must be one of $ALLOWED_RETENTIONS or null (got '$promptCacheRetention')"
        }
        if (promptCacheKeyPrefix.isBlank() ||
            promptCacheKeyPrefix.length > MAX_KEY_PREFIX_LENGTH ||
            !KEY_PREFIX_PATTERN.matches(promptCacheKeyPrefix)
        ) {
            errors += "$prefix.prompt_cache_key_prefix must be 1..$MAX_KEY_PREFIX_LENGTH chars matching ${KEY_PREFIX_PATTERN.pattern} (got '$promptCacheKeyPrefix')"
        }
        return errors
    }

    fun requireValid(prefix: String = "prompt_caching"): PromptCachingSettings {
        val errors = validate(prefix)
        require(errors.isEmpty()) { errors.joinToString("; ") }
        return this
    }

    /** Applies `OSM_PROMPT_CACHE_*` environment overrides on top of this instance. */
    fun withEnvOverrides(env: (String) -> String? = System::getenv): PromptCachingSettings {
        var next = this
        env(ENV_ENABLED)?.takeIf { it.isNotBlank() }?.let { raw ->
            next = next.copy(enabled = parseBoolSetting(raw, "env $ENV_ENABLED"))
        }
        env(ENV_RETENTION)?.takeIf { it.isNotBlank() }?.let { raw ->
            next = next.copy(promptCacheRetention = parseRetentionOverride(raw, "env $ENV_RETENTION"))
        }
        env(ENV_KEY_PREFIX)?.takeIf { it.isNotBlank() }?.let { raw ->
            next = next.copy(promptCacheKeyPrefix = raw.trim())
        }
        return next
    }

    companion object {
        const val DEFAULT_KEY_PREFIX = "osm"
        const val MAX_KEY_PREFIX_LENGTH = 64
        const val MAX_ROUTING_KEY_LENGTH = 128
        const val RETENTION_IN_MEMORY = "in_memory"
        const val RETENTION_24H = "24h"
        val ALLOWED_RETENTIONS: Set<String> = linkedSetOf(RETENTION_IN_MEMORY, RETENTION_24H)
        val KEY_PREFIX_PATTERN = Regex("^[A-Za-z0-9._-]+$")

        const val ENV_ENABLED = "OSM_PROMPT_CACHE_ENABLED"
        const val ENV_RETENTION = "OSM_PROMPT_CACHE_RETENTION"
        const val ENV_KEY_PREFIX = "OSM_PROMPT_CACHE_KEY_PREFIX"

        fun fromEnv(env: (String) -> String? = System::getenv): PromptCachingSettings =
            PromptCachingSettings().withEnvOverrides(env).requireValid()

        fun parseRetentionOverride(raw: String, source: String): String? {
            val normalized = raw.trim().lowercase()
            return when (normalized) {
                "none", "default", "unset" -> null
                in ALLOWED_RETENTIONS -> normalized
                else -> throw IllegalArgumentException(
                    "Invalid retention for $source: '$raw' (expected one of $ALLOWED_RETENTIONS or none/default)",
                )
            }
        }

        fun fromYamlMap(map: Map<String, Any?>, ctx: String): PromptCachingSettings {
            val enabledRaw = map["enabled"]
                ?: throw IllegalArgumentException("Missing required boolean 'enabled' at $ctx")
            require(enabledRaw is Boolean) {
                "Expected boolean for 'enabled' at $ctx, got ${enabledRaw::class.simpleName}"
            }
            val retention = map["prompt_cache_retention"]?.toString()
            val keyPrefixRaw = map["prompt_cache_key_prefix"]
                ?: throw IllegalArgumentException("Missing required string 'prompt_cache_key_prefix' at $ctx")
            return PromptCachingSettings(
                enabled = enabledRaw,
                promptCacheRetention = retention,
                promptCacheKeyPrefix = keyPrefixRaw.toString(),
            )
        }
    }
}

/**
 * Bounded KV-prefix-stable epoch context auto-compaction settings for
 * `OssMaintainerSettings`, `registry.yaml`, and `maintainers/<project>/maintainer.yaml`.
 */
data class ContextCompactionSettings(
    val enabled: Boolean = true,
    val maxHistoryChars: Int = DEFAULT_MAX_HISTORY_CHARS,
    val keepRecentTurns: Int = DEFAULT_KEEP_RECENT_TURNS,
) {
    /** Returns validation error messages prefixed with [prefix] (empty when valid). */
    fun validate(prefix: String = "context_compaction"): List<String> {
        val errors = mutableListOf<String>()
        if (maxHistoryChars !in MIN_MAX_HISTORY_CHARS..HARD_MAX_HISTORY_CHARS) {
            errors += "$prefix.max_history_chars must be $MIN_MAX_HISTORY_CHARS..$HARD_MAX_HISTORY_CHARS (got $maxHistoryChars)"
        }
        if (keepRecentTurns !in MIN_KEEP_RECENT_TURNS..HARD_MAX_KEEP_RECENT_TURNS) {
            errors += "$prefix.keep_recent_turns must be $MIN_KEEP_RECENT_TURNS..$HARD_MAX_KEEP_RECENT_TURNS (got $keepRecentTurns)"
        }
        return errors
    }

    fun requireValid(prefix: String = "context_compaction"): ContextCompactionSettings {
        val errors = validate(prefix)
        require(errors.isEmpty()) { errors.joinToString("; ") }
        return this
    }

    /** Applies `OSM_CONTEXT_COMPACT_*` environment overrides on top of this instance. */
    fun withEnvOverrides(env: (String) -> String? = System::getenv): ContextCompactionSettings {
        var next = this
        env(ENV_ENABLED)?.takeIf { it.isNotBlank() }?.let { raw ->
            next = next.copy(enabled = parseBoolSetting(raw, "env $ENV_ENABLED"))
        }
        env(ENV_MAX_CHARS)?.takeIf { it.isNotBlank() }?.let { raw ->
            next = next.copy(maxHistoryChars = parseIntSetting(raw, "env $ENV_MAX_CHARS"))
        }
        env(ENV_KEEP_RECENT)?.takeIf { it.isNotBlank() }?.let { raw ->
            next = next.copy(keepRecentTurns = parseIntSetting(raw, "env $ENV_KEEP_RECENT"))
        }
        return next
    }

    companion object {
        const val DEFAULT_MAX_HISTORY_CHARS = 240_000
        const val MIN_MAX_HISTORY_CHARS = 256
        const val HARD_MAX_HISTORY_CHARS = 1_000_000
        const val DEFAULT_KEEP_RECENT_TURNS = 4
        const val MIN_KEEP_RECENT_TURNS = 1
        const val HARD_MAX_KEEP_RECENT_TURNS = 50

        const val ENV_ENABLED = "OSM_CONTEXT_COMPACT_ENABLED"
        const val ENV_MAX_CHARS = "OSM_CONTEXT_COMPACT_MAX_CHARS"
        const val ENV_KEEP_RECENT = "OSM_CONTEXT_COMPACT_KEEP_RECENT"

        fun fromEnv(env: (String) -> String? = System::getenv): ContextCompactionSettings =
            ContextCompactionSettings().withEnvOverrides(env).requireValid()

        fun fromYamlMap(map: Map<String, Any?>, ctx: String): ContextCompactionSettings {
            val enabledRaw = map["enabled"]
                ?: throw IllegalArgumentException("Missing required boolean 'enabled' at $ctx")
            require(enabledRaw is Boolean) {
                "Expected boolean for 'enabled' at $ctx, got ${enabledRaw::class.simpleName}"
            }
            val maxCharsRaw = map["max_history_chars"]
                ?: throw IllegalArgumentException("Missing required integer 'max_history_chars' at $ctx")
            require(maxCharsRaw is Number && maxCharsRaw.toDouble() % 1.0 == 0.0) {
                "Expected integer for 'max_history_chars' at $ctx, got $maxCharsRaw"
            }
            val keepRecentRaw = map["keep_recent_turns"]
                ?: throw IllegalArgumentException("Missing required integer 'keep_recent_turns' at $ctx")
            require(keepRecentRaw is Number && keepRecentRaw.toDouble() % 1.0 == 0.0) {
                "Expected integer for 'keep_recent_turns' at $ctx, got $keepRecentRaw"
            }
            return ContextCompactionSettings(
                enabled = enabledRaw,
                maxHistoryChars = maxCharsRaw.toInt(),
                keepRecentTurns = keepRecentRaw.toInt(),
            )
        }
    }
}

internal fun parseBoolSetting(value: String, source: String): Boolean =
    when (value.trim().lowercase()) {
        "true", "1", "yes" -> true
        "false", "0", "no" -> false
        else -> throw IllegalArgumentException("Expected boolean for $source, got '$value'")
    }

internal fun parseIntSetting(value: String, source: String): Int =
    value.trim().toIntOrNull()
        ?: throw IllegalArgumentException("Expected integer for $source, got '$value'")

/**
 * Safe defaults. There is deliberately no token field: credentials come from the runtime
 * environment managed by the deployment and are never logged.
 */
data class OssMaintainerSettings(
    /** Dry-run: read-only, writes nothing anywhere. Default true. */
    val dryRun: Boolean = true,
    /** GitHub API requests per minute. Far below GitHub's 80 content-writes/min secondary limit. */
    val maxRequestsPerMinute: Int = 20,
    /**
     * How long an outbound call may wait for a free rate-limit slot before it is blocked.
     * Default zero = fail closed immediately. Hard maximum [HARD_MAX_RATE_WAIT].
     */
    val rateLimitMaxWait: Duration = Duration.ZERO,
    /**
     * Absolute path of the kill-switch file; if it exists the agent stops before any further request.
     * Never resolved against the working directory. Default: `OSM_KILL_FILE` or `~/.osm-kill`.
     */
    val killSwitchFile: String = defaultKillSwitchFile(),
    /** Env var that, when "1"/"true", also stops the agent. */
    val killSwitchEnv: String = "OSM_KILL",
    /** Prompt caching policy and routing/retention settings. */
    val promptCaching: PromptCachingSettings = PromptCachingSettings(),
    /** KV-prefix-stable epoch context auto-compaction settings. */
    val contextCompaction: ContextCompactionSettings = ContextCompactionSettings(),
) {
    init {
        require(maxRequestsPerMinute in 1..HARD_MAX_REQUESTS_PER_MINUTE) {
            "maxRequestsPerMinute must be 1..$HARD_MAX_REQUESTS_PER_MINUTE"
        }
        require(!rateLimitMaxWait.isNegative && rateLimitMaxWait <= HARD_MAX_RATE_WAIT) {
            "rateLimitMaxWait must be between 0 and $HARD_MAX_RATE_WAIT"
        }
        require(Path.of(killSwitchFile).isAbsolute) {
            "killSwitchFile must be an absolute path (it is never resolved against the working directory)"
        }
        promptCaching.requireValid()
        contextCompaction.requireValid()
    }

    companion object {
        /** Hard ceiling, not configurable upward. */
        const val HARD_MAX_REQUESTS_PER_MINUTE = 30

        /** Longest an outbound call may wait for a rate-limit slot. */
        val HARD_MAX_RATE_WAIT: Duration = Duration.ofSeconds(60)

        /** `OSM_KILL_FILE` if set to an absolute path, otherwise `.osm-kill` in the user's home directory. */
        fun defaultKillSwitchFile(
            env: (String) -> String? = System::getenv,
            home: String = System.getProperty("user.home"),
        ): String {
            val configured = env("OSM_KILL_FILE")?.takeIf { it.isNotBlank() }
            if (configured != null) return Path.of(configured).also {
                require(it.isAbsolute) { "OSM_KILL_FILE must be an absolute path" }
            }.normalize().toString()
            return Path.of(home, ".osm-kill").toAbsolutePath().normalize().toString()
        }

        /** Builds settings with `OSM_PROMPT_CACHE_*`, `OSM_CONTEXT_COMPACT_*`, and `OSM_KILL_FILE` env overrides. */
        fun fromEnv(
            env: (String) -> String? = System::getenv,
            home: String = System.getProperty("user.home"),
            dryRun: Boolean = true,
            maxRequestsPerMinute: Int = 20,
            rateLimitMaxWait: Duration = Duration.ZERO,
        ): OssMaintainerSettings = OssMaintainerSettings(
            dryRun = dryRun,
            maxRequestsPerMinute = maxRequestsPerMinute,
            rateLimitMaxWait = rateLimitMaxWait,
            killSwitchFile = defaultKillSwitchFile(env = env, home = home),
            promptCaching = PromptCachingSettings.fromEnv(env),
            contextCompaction = ContextCompactionSettings.fromEnv(env),
        )
    }
}
