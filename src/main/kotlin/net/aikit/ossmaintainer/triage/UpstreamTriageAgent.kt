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
package net.aikit.ossmaintainer.triage

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.SyncCheckRequest
import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.TriageRanking
import net.aikit.ossmaintainer.domain.UpstreamBacklog
import net.aikit.ossmaintainer.domain.UpstreamTriageRequest
import net.aikit.ossmaintainer.github.GitHubReadPort
import net.aikit.ossmaintainer.github.GuardedGitHubReadPort
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.OutboundGate
import java.time.Clock

/**
 * P0 + P1 maintainer goals. All actions here are read-only.
 * - `ForkSyncAssessed`: SyncCheckRequest -> SyncLag
 * - `UpstreamTriaged`:  UpstreamTriageRequest -> UpstreamBacklog -> TriageRanking
 */
@Agent(
    name = "OssMaintainerUpstreamTriage",
    description = "Assess fork sync lag and rank open upstream embabel-agent issues (read-only, dry-run)",
)
class UpstreamTriageAgent(
    github: GitHubReadPort,
    private val settings: OssMaintainerSettings = OssMaintainerSettings(),
    private val killSwitch: KillSwitch = KillSwitch(settings),
    private val clock: Clock = Clock.systemUTC(),
    gate: OutboundGate = OutboundGate.from(settings, killSwitch, clock),
    private val semanticClassifier: SemanticTriageClassifier? = null,
) {
    /** Every GitHub call goes through the rate-capped, kill-switch-checked gate. */
    private val github: GitHubReadPort =
        if (github is GuardedGitHubReadPort) github else GuardedGitHubReadPort(github, gate)

    @AchievesGoal(description = "ForkSyncAssessed: ahead/behind of the fork versus upstream is known")
    @Action(description = "Compare fork and upstream main", readOnly = true)
    fun assessSync(request: SyncCheckRequest): SyncLag {
        killSwitch.check()
        return github.compare(request.fork, request.upstream)
    }

    @Action(description = "Read open upstream issues (untrusted input)", readOnly = true)
    fun readBacklog(request: UpstreamTriageRequest): UpstreamBacklog {
        killSwitch.check()
        return UpstreamBacklog(request.upstream, github.openItems(request.upstream, request.limit), request.limit)
    }

    @AchievesGoal(description = "UpstreamTriaged: a ranked list of upstream work exists as a local draft")
    @Action(description = "Rank backlog with deterministic rules and optional free-tier LLM classification", readOnly = true)
    fun rank(backlog: UpstreamBacklog): TriageRanking {
        val semanticOverrides = semanticClassifier?.classifyUnlabeled(backlog.repo, backlog.items).orEmpty()
        return TriageRanking(
            backlog.repo,
            UpstreamTriageRules.rank(
                backlog.items,
                clock.instant(),
                limit = backlog.limit,
                semanticOverrides = semanticOverrides,
            ),
            settings.dryRun,
        )
    }
}
