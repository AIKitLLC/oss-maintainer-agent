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
import net.aikit.ossmaintainer.guard.WriteBlocked
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.guard.WriteOp
import net.aikit.ossmaintainer.harness.OptimizerRunDeltaReport
import net.aikit.ossmaintainer.harness.SelfUpdateAction
import net.aikit.ossmaintainer.harness.SelfUpdateFallbackMain
import net.aikit.ossmaintainer.harness.SelfUpdateFallbackPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class SelfUpdateFallbackTest {

    @Test
    fun `skips self-update fallback when target run already opened one or more PRs`() {
        val decision = SelfUpdateFallbackPolicy.evaluate(
            targetRepo = "AIKitLLC/embabel-agent",
            targetOpenedPrs = 1,
        )
        assertEquals(SelfUpdateAction.SKIP, decision.action)
        assertEquals("target_updated", decision.code)
    }

    @Test
    fun `triggers self-update fallback when target opened zero PRs and all guards pass`() {
        val decision = SelfUpdateFallbackPolicy.evaluate(
            targetRepo = "AIKitLLC/embabel-agent",
            targetOpenedPrs = 0,
            targetNoOpReason = "0 eligible arcade task(s) (cooldown=3, smellSwapCooldown=1)",
        )
        assertEquals(SelfUpdateAction.TRIGGER, decision.action)
        assertEquals("target_zero_prs", decision.code)
        assertTrue(decision.reason.contains("AIKitLLC/oss-maintainer-agent"))
        assertTrue(decision.reason.contains("cooldown=3"))
    }

    @Test
    fun `anti-loop and safety guards skip self-update on self-target, nested fallback, open PR cap, kill switch, and dry-run`() {
        val selfTarget = SelfUpdateFallbackPolicy.evaluate(
            targetRepo = "AIKitLLC/oss-maintainer-agent",
            targetOpenedPrs = 0,
        )
        assertEquals(SelfUpdateAction.SKIP, selfTarget.action)
        assertEquals("already_targeting_self", selfTarget.code)

        val nestedFallback = SelfUpdateFallbackPolicy.evaluate(
            targetRepo = "AIKitLLC/embabel-agent",
            targetOpenedPrs = 0,
            isAlreadySelfFallback = true,
        )
        assertEquals(SelfUpdateAction.SKIP, nestedFallback.action)
        assertEquals("already_self_fallback", nestedFallback.code)

        val openPrCap = SelfUpdateFallbackPolicy.evaluate(
            targetRepo = "AIKitLLC/embabel-agent",
            targetOpenedPrs = 0,
            openSelfPrCount = 1,
            maxOpenSelfPrs = 1,
        )
        assertEquals(SelfUpdateAction.SKIP, openPrCap.action)
        assertEquals("open_self_pr_cap", openPrCap.code)

        val killed = SelfUpdateFallbackPolicy.evaluate(
            targetRepo = "AIKitLLC/embabel-agent",
            targetOpenedPrs = 0,
            killSwitchEngaged = true,
        )
        assertEquals(SelfUpdateAction.SKIP, killed.action)
        assertEquals("kill_switch", killed.code)

        val dryRun = SelfUpdateFallbackPolicy.evaluate(
            targetRepo = "AIKitLLC/embabel-agent",
            targetOpenedPrs = 0,
            dryRun = true,
        )
        assertEquals(SelfUpdateAction.DRY_RUN, dryRun.action)
        assertEquals("dry_run", dryRun.code)
    }

    @Test
    fun `WriteGuard authorizes self-repo PR creation only when explicitly allowlisted and still prohibits upstream`() {
        val liveSettings = OssMaintainerSettings(dryRun = false)
        val killOff = KillSwitch(liveSettings, env = { null }, fileExists = { false })

        val defaultGuard = WriteGuard(liveSettings, killOff)
        assertThrows<WriteBlocked> { defaultGuard.authorize(WriteOp.OPEN_FORK_PR, RepoRef.AGENT_REPO) }

        val selfGuard = WriteGuard(liveSettings, killOff, allowedPrRepos = setOf(RepoRef.AGENT_REPO))
        selfGuard.authorize(WriteOp.CREATE_FORK_BRANCH, RepoRef.AGENT_REPO)
        selfGuard.authorize(WriteOp.OPEN_FORK_PR, RepoRef.AGENT_REPO)
        assertThrows<WriteBlocked> { selfGuard.authorize(WriteOp.OPEN_FORK_PR, RepoRef.UPSTREAM) }
    }

    @Test
    fun `OptimizerRunDeltaReport extracts run 52821905709 cooldown reason, cache telemetry, and formats Issue #91 comment`() {
        val targetLog = """
            Baseline ARCADE (AIKitLLC/embabel-agent@9abd7d927): cycles=2, high=38, total=73, specErrors=0
            Discovered 0 eligible arcade task(s) (openBranches=0, blockedModules=0, cooldown=3, smellSwapCooldown=1): []
        """.trimIndent()
        val selfLog = """
            OPENED PR: https://github.com/AIKitLLC/oss-maintainer-agent/pull/121
            - **Prompt Cache Hit Rate:** `82.5%` (`hit=16500`, `miss=3500`, `prompt=20000`, `completion=1200`)
        """.trimIndent()

        val noOpReason = OptimizerRunDeltaReport.extractTargetNoOpReason(targetLog)
        assertTrue(noOpReason.contains("0 eligible arcade task(s)"))
        assertTrue(noOpReason.contains("cooldown=3"))

        val selfPrs = OptimizerRunDeltaReport.extractOpenedPrUrls(selfLog)
        assertEquals(listOf("https://github.com/AIKitLLC/oss-maintainer-agent/pull/121"), selfPrs)

        val cacheFromSelf = OptimizerRunDeltaReport.extractPromptCacheLine(targetLog, selfLog)
        assertTrue(cacheFromSelf.contains("82.5%"))
        assertTrue(cacheFromSelf.contains("self-update fallback"))

        val cacheZeroCalls = OptimizerRunDeltaReport.extractPromptCacheLine(targetLog, "")
        assertTrue(cacheZeroCalls.contains("0 LLM calls"))
        assertFalse(cacheZeroCalls.contains("unavailable"))

        val md = OptimizerRunDeltaReport.renderIssue91Comment(
            runId = "52821905709",
            runUrl = "https://github.com/AIKitLLC/oss-maintainer-agent/actions/runs/52821905709",
            targetRepo = "AIKitLLC/embabel-agent",
            targetOpenedPrs = 0,
            targetNoOpReason = noOpReason,
            selfUpdateStatus = "triggered",
            selfUpdateReason = "Target opened 0 PRs; ran self-update on AIKitLLC/oss-maintainer-agent",
            selfOpenedPrUrls = selfPrs,
            promptCacheLine = cacheFromSelf,
        )
        assertTrue(md.contains("### Optimizer Run Delta — run `52821905709`"))
        assertTrue(md.contains("**Target Repo:** `AIKitLLC/embabel-agent`"))
        assertTrue(md.contains("**Target Note:**"))
        assertTrue(md.contains("**Self-Update Fallback:** `triggered`"))
        assertTrue(md.contains("https://github.com/AIKitLLC/oss-maintainer-agent/pull/121"))
        assertTrue(md.contains("82.5%"))
    }

    @Test
    fun `SelfUpdateFallbackMain CLI writes GITHUB_OUTPUT and renders Issue #91 report`(@TempDir tmp: Path) {
        val primaryLog = tmp.resolve("primary.log")
        Files.writeString(
            primaryLog,
            "Discovered 0 eligible arcade task(s) (cooldown=3): []\n",
            StandardCharsets.UTF_8,
        )
        val ghOut = tmp.resolve("gh-out.txt")
        val rc1 = SelfUpdateFallbackMain.run(
            args = arrayOf(
                "--mode=decide",
                "--target-repo=AIKitLLC/embabel-agent",
                "--target-opened-prs=0",
                "--primary-log=$primaryLog",
                "--github-output=$ghOut",
            ),
            env = { null },
        )
        assertEquals(0, rc1)
        val outText = Files.readString(ghOut, StandardCharsets.UTF_8)
        assertTrue(outText.contains("action=trigger"))
        assertTrue(outText.contains("code=target_zero_prs"))

        val reportOut = tmp.resolve("comment.md")
        val rc2 = SelfUpdateFallbackMain.run(
            args = arrayOf(
                "--mode=render-report",
                "--run-id=52821905709",
                "--run-url=https://github.com/AIKitLLC/oss-maintainer-agent/actions/runs/52821905709",
                "--target-repo=AIKitLLC/embabel-agent",
                "--target-opened-prs=0",
                "--primary-log=$primaryLog",
                "--self-status=skipped",
                "--self-reason=1 open self-update PR already exists",
                "--out=$reportOut",
            ),
        )
        assertEquals(0, rc2)
        val report = Files.readString(reportOut, StandardCharsets.UTF_8)
        assertTrue(report.contains("Self-Update Fallback"))
        assertTrue(report.contains("0 LLM calls"))
    }

    @Test
    fun `arcade-optimizer workflow wires self-update fallback and anti-loop guards`() {
        val wf = Files.readString(Path.of(".github/workflows/arcade-optimizer.yml"), StandardCharsets.UTF_8)
        assertTrue(wf.contains("SelfUpdateFallbackMain"), "arcade-optimizer.yml must invoke SelfUpdateFallbackMain")
        assertTrue(wf.contains("is_self_fallback"), "arcade-optimizer.yml must declare is_self_fallback anti-loop input")
        assertTrue(wf.contains("OSM_KILL"), "arcade-optimizer.yml must honor OSM_KILL in self-update fallback")
        assertTrue(wf.contains("--mode=render-report"), "arcade-optimizer.yml must render Issue #91 delta via SelfUpdateFallbackMain")
    }
}
