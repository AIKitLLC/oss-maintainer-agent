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
package net.aikit.ossmaintainer.dryrun

import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.core.AgentProcessStatusCode
import com.embabel.agent.spi.persistence.AgentProcessSnapshotStore
import com.embabel.agent.spi.persistence.SerializedAgentProcessSnapshot
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.SyncCheckRequest
import net.aikit.ossmaintainer.domain.UpstreamTriageRequest
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.Redactor
import net.aikit.ossmaintainer.triage.UpstreamTriageAgent
import org.springframework.http.MediaType
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.util.UUID

/** Compact, redacted result of one dry-run; this is what is persisted. Never contains untrusted bodies. */
data class DryRunReport(
    val processId: String,
    val agentName: String,
    val dryRun: Boolean,
    val llmUsed: Boolean,
    val githubWrites: Int,
    val actions: Int,
    val goals: Int,
    val forkInSync: Boolean,
    val ranked: List<RankedLine>,
)

data class RankedLine(val number: Int, val kind: String, val score: Double, val injectionSuspected: Boolean, val titleExcerpt: String)

/**
 * One hosted dry-run of the triage agent: kill switch first, then the read-only actions over an offline fixture port,
 * then the result is persisted through the Embabel [AgentProcessSnapshotStore] (embabel-agent-jdbc in CI) and read back.
 * There is no LLM call and no GitHub client in this path, so there is nothing that can write outside the database.
 */
class DryRun(
    private val settings: OssMaintainerSettings = OssMaintainerSettings(),
    private val killSwitch: KillSwitch = KillSwitch(settings),
    private val store: AgentProcessSnapshotStore,
    private val clock: Clock = Clock.systemUTC(),
    private val log: (String) -> Unit = ::println,
) {
    init {
        require(settings.dryRun) { "the hosted dry-run only runs with dryRun = true" }
    }

    fun run(): DryRunReport {
        killSwitch.check()
        val now = clock.instant()
        val agent = UpstreamTriageAgent(FixtureGitHubReadPort(now), settings, killSwitch, clock)
        val metadata = AgentMetadataReader().createAgentMetadata(agent)
        log("agent=${metadata?.name} actions=${metadata?.actions?.size} goals=${metadata?.goals?.size} dryRun=${settings.dryRun} llm=none github=fixture")

        val lag = agent.assessSync(SyncCheckRequest())
        log("sync ahead=${lag.ahead} behind=${lag.behind} inSync=${lag.inSync}")
        val ranking = agent.rank(agent.readBacklog(UpstreamTriageRequest()))
        val ranked = ranking.items.map {
            RankedLine(it.item.number, it.kind.name, it.score, it.injectionSuspected, Redactor.excerpt(it.item.title, 80))
        }
        ranked.forEach { log("rank #${it.number} ${it.kind} score=${it.score} injectionSuspected=${it.injectionSuspected} :: ${it.titleExcerpt}") }

        val report = DryRunReport(
            processId = UUID.randomUUID().toString(),
            agentName = metadata?.name ?: "OssMaintainerUpstreamTriage",
            dryRun = ranking.dryRun,
            llmUsed = false,
            githubWrites = 0,
            actions = metadata?.actions?.size ?: 0,
            goals = metadata?.goals?.size ?: 0,
            forkInSync = lag.inSync,
            ranked = ranked,
        )
        killSwitch.check()
        val payload = MAPPER.writeValueAsBytes(report)
        val saved = store.save(
            SerializedAgentProcessSnapshot(
                processId = report.processId,
                parentId = null,
                agentName = report.agentName,
                status = AgentProcessStatusCode.COMPLETED,
                version = 1,
                contentType = MediaType.APPLICATION_JSON,
                payload = payload,
                createdAt = now,
                updatedAt = now,
            ),
            null,
        )
        val back = store.findLatestByProcessId(report.processId)
        check(back != null && back.payload.contentEquals(payload)) { "snapshot read-back mismatch" }
        log("snapshot saved processId=${saved.processId} version=${saved.version} bytes=${payload.size} readBack=ok")
        return report
    }

    companion object {
        private val MAPPER: JsonMapper = JsonMapper.builder().build()
    }
}
