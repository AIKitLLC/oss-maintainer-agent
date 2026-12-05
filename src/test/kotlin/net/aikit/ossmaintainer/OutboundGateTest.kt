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
import net.aikit.ossmaintainer.domain.SyncCheckRequest
import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.UpstreamItem
import net.aikit.ossmaintainer.domain.UpstreamTriageRequest
import net.aikit.ossmaintainer.github.GitHubReadPort
import net.aikit.ossmaintainer.github.GuardedGitHubReadPort
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.OutboundKind
import net.aikit.ossmaintainer.guard.RateLimitExceeded
import net.aikit.ossmaintainer.guard.RateLimiter
import net.aikit.ossmaintainer.guard.WriteBlocked
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.guard.WriteOp
import net.aikit.ossmaintainer.triage.UpstreamTriageAgent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.fail
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class OutboundGateTest {

    /** Clock the test advances by hand; the gate's sleeper advances it instead of really sleeping. */
    private class TestClock(private var now: Instant = Instant.parse("2026-12-05T00:00:00Z")) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = now
        fun advance(d: Duration) { now = now.plus(d) }
    }

    private val off = KillSwitch(OssMaintainerSettings(), env = { null }, fileExists = { false })
    private val t0 = Instant.parse("2026-12-05T00:00:00Z")

    private fun countingPort(counter: IntArray) = object : GitHubReadPort {
        override fun openItems(repo: RepoRef, limit: Int): List<UpstreamItem> {
            counter[0]++
            return listOf(UpstreamItem(1, "t", "", emptySet(), false, t0, "https://example.invalid/1"))
        }

        override fun compare(fork: RepoRef, upstream: RepoRef): SyncLag {
            counter[0]++
            return SyncLag(ahead = 0, behind = 0, checkedAt = t0)
        }
    }

    @Test
    fun `default settings are 20 per minute, zero wait, dry-run and an absolute kill file`() {
        val s = OssMaintainerSettings()
        assertEquals(20, s.maxRequestsPerMinute)
        assertEquals(Duration.ZERO, s.rateLimitMaxWait)
        assertTrue(s.dryRun)
        assertTrue(java.nio.file.Path.of(s.killSwitchFile).isAbsolute)
    }

    @Test
    fun `calls beyond the limit are blocked and never reach the delegate`() {
        val clock = TestClock()
        val calls = IntArray(1)
        val gate = OutboundGate(off, RateLimiter(3, clock), Duration.ZERO, clock)
        val port = GuardedGitHubReadPort(countingPort(calls), gate)
        repeat(3) { port.openItems(RepoRef.UPSTREAM, 10) }
        assertThrows<RateLimitExceeded> { port.openItems(RepoRef.UPSTREAM, 10) }
        assertThrows<RateLimitExceeded> { port.compare(RepoRef.FORK, RepoRef.UPSTREAM) }
        assertEquals(3, calls[0])
    }

    @Test
    fun `default limit of 20 per minute blocks the 21st call and frees up after a minute`() {
        val clock = TestClock()
        val calls = IntArray(1)
        val gate = OutboundGate.from(OssMaintainerSettings(), off, clock)
        val port = GuardedGitHubReadPort(countingPort(calls), gate)
        repeat(20) { port.compare(RepoRef.FORK, RepoRef.UPSTREAM) }
        assertThrows<RateLimitExceeded> { port.compare(RepoRef.FORK, RepoRef.UPSTREAM) }
        assertEquals(20, calls[0])
        clock.advance(Duration.ofMinutes(1))
        port.compare(RepoRef.FORK, RepoRef.UPSTREAM)
        assertEquals(21, calls[0])
    }

    @Test
    fun `with a bounded wait the call is delayed until a slot frees, not dropped`() {
        val clock = TestClock()
        val slept = mutableListOf<Duration>()
        val gate = OutboundGate(off, RateLimiter(1, clock), Duration.ofSeconds(60), clock) { d -> slept += d; clock.advance(d) }
        assertEquals("a", gate.call(OutboundKind.GITHUB) { "a" })
        clock.advance(Duration.ofSeconds(10))
        assertEquals("b", gate.call(OutboundKind.GITHUB) { "b" })
        assertEquals(listOf(Duration.ofSeconds(50)), slept)
    }

    @Test
    fun `a wait longer than the allowed maximum is blocked, not delayed`() {
        val clock = TestClock()
        val slept = mutableListOf<Duration>()
        val gate = OutboundGate(off, RateLimiter(1, clock), Duration.ofSeconds(5), clock) { d -> slept += d; clock.advance(d) }
        gate.call(OutboundKind.LLM) { }
        assertThrows<RateLimitExceeded> { gate.call(OutboundKind.LLM) { fail("must not run") } }
        assertTrue(slept.isEmpty())
    }

    @Test
    fun `GitHub and LLM calls share one budget`() {
        val clock = TestClock()
        val gate = OutboundGate(off, RateLimiter(2, clock), Duration.ZERO, clock)
        gate.call(OutboundKind.GITHUB) { }
        gate.call(OutboundKind.LLM) { }
        assertThrows<RateLimitExceeded> { gate.call(OutboundKind.GITHUB) { } }
        assertThrows<RateLimitExceeded> { gate.call(OutboundKind.LLM) { } }
    }

    @Test
    fun `fail-closed when the limiter itself throws`() {
        val broken = object : RateLimiter(5) {
            override fun tryAcquire(): Boolean = throw IllegalStateException("boom")
        }
        val gate = OutboundGate(off, broken)
        assertThrows<RateLimitExceeded> { gate.call(OutboundKind.GITHUB) { fail("must not run") } }
    }

    @Test
    fun `kill switch is checked before a slot is taken`() {
        val clock = TestClock()
        val limiter = RateLimiter(1, clock)
        val on = KillSwitch(OssMaintainerSettings(), env = { "1" }, fileExists = { false })
        assertThrows<KillSwitchEngaged> { OutboundGate(on, limiter, Duration.ZERO, clock).call(OutboundKind.GITHUB) { } }
        assertTrue(limiter.tryAcquire())
    }

    @Test
    fun `the triage agent cannot bypass the gate`() {
        val clock = TestClock()
        val calls = IntArray(1)
        val settings = OssMaintainerSettings(maxRequestsPerMinute = 2)
        val agent = UpstreamTriageAgent(countingPort(calls), settings, off, clock, OutboundGate.from(settings, off, clock))
        agent.assessSync(SyncCheckRequest())
        agent.readBacklog(UpstreamTriageRequest())
        assertThrows<RateLimitExceeded> { agent.assessSync(SyncCheckRequest()) }
        assertThrows<RateLimitExceeded> { agent.readBacklog(UpstreamTriageRequest()) }
        assertEquals(2, calls[0])
    }

    @Test
    fun `dry-run stays the default after wiring and still blocks every write`() {
        assertTrue(OssMaintainerSettings().dryRun)
        val guard = WriteGuard(OssMaintainerSettings(), off)
        WriteOp.values().forEach { op -> assertThrows<WriteBlocked> { guard.authorize(op, RepoRef.FORK) } }
        val clock = TestClock()
        val settings = OssMaintainerSettings()
        val agent = UpstreamTriageAgent(countingPort(IntArray(1)), settings, off, clock, OutboundGate.from(settings, off, clock))
        assertTrue(agent.rank(agent.readBacklog(UpstreamTriageRequest())).dryRun)
    }

    @Test
    fun `kill file must be an absolute path and is not resolved against the working directory`() {
        assertThrows<IllegalArgumentException> { OssMaintainerSettings(killSwitchFile = ".osm-kill") }
        assertEquals("/etc/osm/kill", OssMaintainerSettings(killSwitchFile = "/etc/osm/kill").killSwitchFile)
        assertEquals("/srv/osm/kill", OssMaintainerSettings.defaultKillSwitchFile(env = { if (it == "OSM_KILL_FILE") "/srv/osm/../osm/kill" else null }, home = "/home/x"))
        assertEquals("/home/x/.osm-kill", OssMaintainerSettings.defaultKillSwitchFile(env = { null }, home = "/home/x"))
        assertThrows<IllegalArgumentException> { OssMaintainerSettings.defaultKillSwitchFile(env = { "relative/kill" }, home = "/home/x") }
        val seen = mutableListOf<String>()
        val ks = KillSwitch(OssMaintainerSettings(killSwitchFile = "/etc/osm/kill"), env = { null }, fileExists = { seen += it; false })
        assertFalse(ks.engaged())
        assertEquals(listOf("/etc/osm/kill"), seen)
    }

    @Test
    fun `negative or oversized wait is rejected`() {
        assertThrows<IllegalArgumentException> { OssMaintainerSettings(rateLimitMaxWait = Duration.ofSeconds(-1)) }
        assertThrows<IllegalArgumentException> { OssMaintainerSettings(rateLimitMaxWait = Duration.ofSeconds(61)) }
    }
}
