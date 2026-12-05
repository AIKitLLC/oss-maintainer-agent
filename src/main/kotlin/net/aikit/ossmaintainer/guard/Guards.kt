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
package net.aikit.ossmaintainer.guard

import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.RepoRef
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Every write the agent can ever ask for. Comment, close, merge, label-on-upstream, push-to-main
 * and anything on upstream do not exist as operations, so no code path can request them.
 */
enum class WriteOp {
    /** Create a fix branch in the fork (CP3+). */
    CREATE_FORK_BRANCH,

    /** Open a PR inside the fork, base = fork main (CP3+). Merge stays human. */
    OPEN_FORK_PR,
}

class WriteBlocked(message: String) : RuntimeException(message)

/** Single choke point for writes: dry-run, target and kill switch are checked here. */
class WriteGuard(private val settings: OssMaintainerSettings, private val killSwitch: KillSwitch) {
    fun authorize(op: WriteOp, target: RepoRef) {
        killSwitch.check()
        if (settings.dryRun) throw WriteBlocked("dry-run: $op on $target not executed")
        if (target != RepoRef.FORK) throw WriteBlocked("$op is only allowed on ${RepoRef.FORK}, not $target")
    }
}

class KillSwitchEngaged : RuntimeException("kill switch engaged")

/** Stops the agent if the kill file exists or the kill env var is set. Checked before every request. */
class KillSwitch(
    private val settings: OssMaintainerSettings,
    private val env: (String) -> String? = System::getenv,
    private val fileExists: (String) -> Boolean = { File(it).exists() },
) {
    fun engaged(): Boolean =
        fileExists(settings.killSwitchFile) ||
            env(settings.killSwitchEnv)?.lowercase() in setOf("1", "true", "yes")

    fun check() {
        if (engaged()) throw KillSwitchEngaged()
    }
}

/** Sliding one-minute window. [tryAcquire] returns false instead of exceeding the cap. */
class RateLimiter(private val maxPerMinute: Int, private val clock: Clock = Clock.systemUTC()) {
    private val window = ArrayDeque<Instant>()

    @Synchronized
    fun tryAcquire(): Boolean {
        val now = clock.instant()
        while (window.isNotEmpty() && Duration.between(window.first(), now) >= Duration.ofMinutes(1)) {
            window.removeFirst()
        }
        if (window.size >= maxPerMinute) return false
        window.addLast(now)
        return true
    }
}

/** Redacts token-like strings before anything is logged or written to a draft. */
object Redactor {
    private val patterns = listOf(
        Regex("gh[pousr]_[A-Za-z0-9]{20,}"),
        Regex("github_pat_[A-Za-z0-9_]{20,}"),
        Regex("(?i)(authorization:\\s*)(bearer|token)\\s+\\S+"),
        Regex("sk-[A-Za-z0-9_-]{20,}"),
    )

    fun redact(text: String): String = patterns.fold(text) { acc, p ->
        p.replace(acc) { m -> if (m.groupValues.size > 2) "${m.groupValues[1]}[REDACTED]" else "[REDACTED]" }
    }

    /** Redacted, single-line, length-capped excerpt of untrusted text for logs. */
    fun excerpt(text: String, max: Int = 120): String =
        redact(text).replace(Regex("\\s+"), " ").take(max)
}
