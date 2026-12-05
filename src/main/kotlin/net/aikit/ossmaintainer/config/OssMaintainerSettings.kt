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
    }
}
