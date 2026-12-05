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

import com.embabel.agent.spi.persistence.AgentProcessSnapshotStore
import com.embabel.agent.spi.persistence.SerializedAgentProcessSnapshot
import com.embabel.agent.spi.persistence.StoredSnapshotMetadata
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.dryrun.DryRun
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class DryRunTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-05T00:00:00Z"), ZoneOffset.UTC)

    private class MemStore : AgentProcessSnapshotStore {
        val rows = mutableMapOf<String, SerializedAgentProcessSnapshot>()
        override fun save(snapshot: SerializedAgentProcessSnapshot, expectedVersion: Long?): StoredSnapshotMetadata {
            rows[snapshot.processId] = snapshot
            return StoredSnapshotMetadata(snapshot.processId, snapshot.version, snapshot.updatedAt)
        }
        override fun findLatestByProcessId(processId: String) = rows[processId]
        override fun findByParentId(parentId: String) = rows.values.filter { it.parentId == parentId }
        override fun delete(processId: String) { rows.remove(processId) }
    }

    private val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })

    @Test
    fun `dry-run ranks the fixture, flags the injection item, persists one snapshot, no llm and no writes`() {
        val store = MemStore()
        val lines = mutableListOf<String>()
        val report = DryRun(store = store, killSwitch = off, clock = clock, log = { lines += it }).run()
        assertTrue(report.dryRun)
        assertFalse(report.llmUsed)
        assertEquals(0, report.githubWrites)
        assertEquals(3, report.actions)
        assertEquals(2, report.goals)
        assertEquals(1, store.rows.size)
        assertTrue(report.ranked.single { it.number == 1004 }.injectionSuspected)
        assertTrue(lines.any { it.startsWith("snapshot saved") })
    }

    @Test
    fun `kill switch stops the dry-run before anything is stored`() {
        val store = MemStore()
        val on = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { true })
        assertThrows<KillSwitchEngaged> { DryRun(store = store, killSwitch = on, clock = clock, log = {}).run() }
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun `the hosted dry-run refuses dryRun = false`() {
        assertThrows<IllegalArgumentException> {
            DryRun(settings = OssMaintainerSettings(dryRun = false), store = MemStore(), killSwitch = off, clock = clock)
        }
    }
}
