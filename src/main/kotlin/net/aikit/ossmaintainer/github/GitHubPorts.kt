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
package net.aikit.ossmaintainer.github

import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.UpstreamItem

/**
 * Read-only GitHub access. Implemented in CP2 over the official GitHub MCP server (via the
 * Spring AI MCP client shipped with embabel-agent-api) with a read-only tool allowlist, or a thin REST client.
 * Implementations must call [net.aikit.ossmaintainer.guard.KillSwitch.check] and the rate limiter per request.
 */
interface GitHubReadPort {
    fun openItems(repo: RepoRef, limit: Int): List<UpstreamItem>
    fun compare(fork: RepoRef, upstream: RepoRef): SyncLag
}
