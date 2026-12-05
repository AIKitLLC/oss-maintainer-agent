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

import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import net.aikit.ossmaintainer.guard.RateLimiter
import net.aikit.ossmaintainer.guard.Redactor
import net.aikit.ossmaintainer.guard.WriteBlocked
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.guard.WriteOp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class GuardsTest {

    private val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })

    @Test
    fun `dry-run is the default and blocks every write`() {
        assertTrue(OssMaintainerSettings().dryRun)
        assertThrows<WriteBlocked> { WriteGuard(OssMaintainerSettings(), off).authorize(WriteOp.OPEN_FORK_PR, RepoRef.FORK) }
    }

    @Test
    fun `live writes only target the fork, never upstream`() {
        val guard = WriteGuard(OssMaintainerSettings(dryRun = false), off)
        assertThrows<WriteBlocked> { guard.authorize(WriteOp.CREATE_FORK_BRANCH, RepoRef.UPSTREAM) }
        assertDoesNotThrow { guard.authorize(WriteOp.CREATE_FORK_BRANCH, RepoRef.FORK) }
    }

    @Test
    fun `kill switch stops writes even when live`() {
        val on = KillSwitch(OssMaintainerSettings(), env = { if (it == "OSM_KILL") "1" else null }, fileExists = { false })
        assertThrows<KillSwitchEngaged> { WriteGuard(OssMaintainerSettings(dryRun = false), on).authorize(WriteOp.OPEN_FORK_PR, RepoRef.FORK) }
    }

    @Test
    fun `rate limiter caps requests per minute`() {
        val clock = Clock.fixed(Instant.parse("2026-12-05T00:00:00Z"), ZoneOffset.UTC)
        val rl = RateLimiter(3, clock)
        assertEquals(listOf(true, true, true, false), List(4) { rl.tryAcquire() })
    }

    @Test
    fun `rate cap cannot be configured above the hard maximum`() {
        assertThrows<IllegalArgumentException> { OssMaintainerSettings(maxRequestsPerMinute = 80) }
    }

    @Test
    fun `token-like strings are redacted from logs`() {
        val fake = "ghp_" + "a".repeat(36)
        val out = Redactor.excerpt("token=$fake\nAuthorization: Bearer abc.def")
        assertFalse(out.contains(fake))
        assertFalse(out.contains("abc.def"))
        assertTrue(out.contains("[REDACTED]"))
    }
}
