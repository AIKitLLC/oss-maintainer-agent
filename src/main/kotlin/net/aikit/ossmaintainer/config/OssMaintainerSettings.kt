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

/**
 * Safe defaults. There is deliberately no token field: credentials come from the runtime
 * environment managed by the deployment and are never logged.
 */
data class OssMaintainerSettings(
    /** Dry-run: read-only, writes nothing anywhere. Default true. */
    val dryRun: Boolean = true,
    /** GitHub API requests per minute. Far below GitHub's 80 content-writes/min secondary limit. */
    val maxRequestsPerMinute: Int = 20,
    /** Path of the kill-switch file; if it exists the agent stops before any further request. */
    val killSwitchFile: String = ".osm-kill",
    /** Env var that, when "1"/"true", also stops the agent. */
    val killSwitchEnv: String = "OSM_KILL",
) {
    init {
        require(maxRequestsPerMinute in 1..HARD_MAX_REQUESTS_PER_MINUTE) {
            "maxRequestsPerMinute must be 1..$HARD_MAX_REQUESTS_PER_MINUTE"
        }
    }

    companion object {
        /** Hard ceiling, not configurable upward. */
        const val HARD_MAX_REQUESTS_PER_MINUTE = 30
    }
}
