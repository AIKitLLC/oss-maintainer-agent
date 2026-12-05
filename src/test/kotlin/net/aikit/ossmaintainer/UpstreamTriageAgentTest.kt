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

import com.embabel.agent.api.annotation.support.AgentMetadataReader
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.domain.SyncCheckRequest
import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.UpstreamItem
import net.aikit.ossmaintainer.domain.UpstreamTriageRequest
import net.aikit.ossmaintainer.github.GitHubReadPort
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import net.aikit.ossmaintainer.triage.UpstreamTriageAgent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class UpstreamTriageAgentTest {

    private val now = Instant.parse("2026-12-05T00:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    private val fake = object : GitHubReadPort {
        override fun openItems(repo: RepoRef, limit: Int) = listOf(
            UpstreamItem(10, "NPE in planner", "", setOf("bug"), false, now, "https://example.invalid/10"),
            UpstreamItem(11, "Improve docs", "", setOf("documentation"), false, now, "https://example.invalid/11"),
        )

        override fun compare(fork: RepoRef, upstream: RepoRef) = SyncLag(ahead = 5, behind = 0, checkedAt = now)
    }

    private val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })

    @Test
    fun `dry-run triage produces a ranked list and no writes`() {
        val agent = UpstreamTriageAgent(fake, killSwitch = off, clock = clock)
        val ranking = agent.rank(agent.readBacklog(UpstreamTriageRequest()))
        assertTrue(ranking.dryRun)
        assertEquals(listOf(10, 11), ranking.items.map { it.item.number })
    }

    @Test
    fun `sync check reports lag`() {
        val lag = UpstreamTriageAgent(fake, killSwitch = off, clock = clock).assessSync(SyncCheckRequest())
        assertTrue(lag.inSync)
    }

    @Test
    fun `kill switch stops reads`() {
        val on = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { true })
        assertThrows<KillSwitchEngaged> { UpstreamTriageAgent(fake, killSwitch = on, clock = clock).readBacklog(UpstreamTriageRequest()) }
    }

    @Test
    fun `Embabel reads it as a GOAP agent with 3 actions and 2 goals`() {
        val scope = AgentMetadataReader().createAgentMetadata(UpstreamTriageAgent(fake, killSwitch = off, clock = clock))
        assertNotNull(scope)
        assertEquals(3, scope!!.actions.size)
        assertEquals(2, scope.goals.size)
    }
}
