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
package net.aikit.ossmaintainer

import net.aikit.ossmaintainer.cli.CliOptions
import net.aikit.ossmaintainer.domain.RankedItem
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.domain.UpstreamItem
import net.aikit.ossmaintainer.domain.WorkKind
import net.aikit.ossmaintainer.triage.FixPlanner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class MultiForkOptionsTest {

    @Test
    fun `RepoRef parse accepts valid slugs and rejects unsafe values`() {
        assertEquals(RepoRef("google", "adk-java"), RepoRef.parse("google/adk-java"))
        assertEquals(RepoRef("AIKitLLC", "embabel-agent"), RepoRef.parse(" AIKitLLC/embabel-agent "))

        assertThrows(IllegalArgumentException::class.java) { RepoRef.parse("") }
        assertThrows(IllegalArgumentException::class.java) { RepoRef.parse("noslash") }
        assertThrows(IllegalArgumentException::class.java) { RepoRef.parse("owner/repo/extra") }
        assertThrows(IllegalArgumentException::class.java) { RepoRef.parse("../etc/passwd") }
        assertThrows(IllegalArgumentException::class.java) { RepoRef.parse("owner/repo?foo=bar") }
    }

    @Test
    fun `CliOptions resolves upstream and fork from env and CLI overrides`() {
        val defaults = CliOptions.resolve(emptyArray(), env = { null })
        assertEquals(RepoRef.UPSTREAM, defaults.upstream)
        assertEquals(RepoRef.FORK, defaults.fork)

        val envMap = mapOf(
            "OSM_UPSTREAM_REPO" to "apple/servicetalk",
            "OSM_FORK_REPO" to "tuannx/servicetalk",
        )
        val fromEnv = CliOptions.resolve(emptyArray(), env = envMap::get)
        assertEquals(RepoRef("apple", "servicetalk"), fromEnv.upstream)
        assertEquals(RepoRef("tuannx", "servicetalk"), fromEnv.fork)

        val overridden = CliOptions.resolve(
            arrayOf("--upstream=google/adk-java", "--fork=AIKitLLC/adk-java"),
            env = envMap::get,
        )
        assertEquals(RepoRef("google", "adk-java"), overridden.upstream)
        assertEquals(RepoRef("AIKitLLC", "adk-java"), overridden.fork)
    }

    @Test
    fun `FixPlanner propagates custom target fork into deterministic FixPlan`() {
        val customFork = RepoRef("AIKitLLC", "adk-java")
        val candidate = RankedItem(
            item = UpstreamItem(
                number = 42,
                title = "AgentRunner fails with NullPointerException on empty session",
                body = "Stack trace on empty session state",
                labels = setOf("bug"),
                isPullRequest = false,
                updatedAt = Instant.parse("2026-12-06T00:00:00Z"),
                url = "https://github.com/google/adk-java/issues/42",
            ),
            kind = WorkKind.BUG,
            score = 1.0,
            reasons = listOf("kind=BUG"),
            injectionSuspected = false,
        )

        val plan = FixPlanner(llm = null).planFix(candidate, targetRepo = customFork, dryRun = true)
        assertEquals(customFork, plan.targetRepo)
        assertTrue(plan.summary.contains("AIKitLLC/adk-java"))
        assertTrue(plan.riskNotes.any { it.contains("AIKitLLC/adk-java") })
    }

    @Test
    fun `CliOptions resolves paced 100-item batch options and enforces hard bounds`() {
        val envMap = mapOf(
            "OSM_TRIAGE_LIMIT" to "100",
            "OSM_FORK_PR_LIMIT" to "100",
            "OSM_MAX_LLM_CALLS_PER_DAY" to "100",
            "OSM_RATE_LIMIT_MAX_WAIT_SECONDS" to "60",
            "OSM_JSON_OUTPUT_PATH" to "target/triage-report.json",
        )
        val resolved = CliOptions.resolve(emptyArray(), env = envMap::get)
        assertEquals(100, resolved.limit)
        assertEquals(100, resolved.forkPrLimit)
        assertEquals(100, resolved.maxLlmCallsPerDay)
        assertEquals(60L, resolved.rateLimitMaxWaitSeconds)
        assertEquals("triage-report.json", resolved.jsonOutputPath?.fileName?.toString())

        assertThrows(IllegalArgumentException::class.java) {
            CliOptions.resolve(arrayOf("--rate-wait-seconds=61"), env = { null })
        }
        assertThrows(IllegalArgumentException::class.java) {
            CliOptions.resolve(arrayOf("--fork-pr-limit=101"), env = { null })
        }
    }
}
