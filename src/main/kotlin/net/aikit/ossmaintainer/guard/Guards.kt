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
 * Every write the agent can ever ask for. Upstream writes, close, label, and direct push-to-main
 * do not exist as operations, so no code path can request them.
 */
enum class WriteOp {
    /** Create a fix branch in the fork (CP3+). Target must be [RepoRef.FORK]. */
    CREATE_FORK_BRANCH,

    /** Open a PR inside the fork, base = fork main (CP3+). Target must be [RepoRef.FORK]. */
    OPEN_FORK_PR,

    /** Post an automated audit review on an eligible fork PR. Target must be [RepoRef.FORK]. */
    REVIEW_FORK_PR,

    /** Convert an audited draft fork PR to ready-for-review. Target must be [RepoRef.FORK]. */
    MARK_FORK_PR_READY,

    /** Squash-merge an audited, 4/4-CI-green automated fork PR and clean up its branch. Target must be [RepoRef.FORK]. */
    MERGE_FORK_PR,

    /** Close a stale blocked automated fork PR after TTL so it cannot deadlock module optimization. Target must be in `allowedPrRepos`. */
    CLOSE_STALE_FORK_PR,

    /** Update the single status dashboard issue on [RepoRef.AGENT_REPO] only. */
    UPDATE_AGENT_STATUS_ISSUE,

    /** Post a concise run-digest comment on the status dashboard issue on [RepoRef.AGENT_REPO] only. */
    POST_AGENT_STATUS_COMMENT,

    /** Persist redacted triage cache and run history on the dedicated `triage-state` branch of [RepoRef.AGENT_REPO] only. */
    UPDATE_AGENT_STATE_BRANCH,
}

class WriteBlocked(message: String) : RuntimeException(message)

/** Single choke point for writes: dry-run, per-operation target lock, and kill switch are checked here. */
class WriteGuard(
    private val settings: OssMaintainerSettings,
    private val killSwitch: KillSwitch,
    private val allowedPrRepos: Set<RepoRef> = setOf(RepoRef.FORK),
) {
    init {
        require(allowedPrRepos.isNotEmpty()) { "allowedPrRepos must not be empty" }
        require(allowedPrRepos.none { it == RepoRef.UPSTREAM }) {
            "Upstream repository ${RepoRef.UPSTREAM} is permanently prohibited from write allowlists"
        }
        require(allowedPrRepos.all { it.owner.equals(RepoRef.FORK.owner, ignoreCase = true) }) {
            "All allowedPrRepos must belong to org '${RepoRef.FORK.owner}'"
        }
    }

    fun authorize(op: WriteOp, target: RepoRef) {
        killSwitch.check()
        if (settings.dryRun) throw WriteBlocked("dry-run: $op on $target not executed")
        when (op) {
            WriteOp.CREATE_FORK_BRANCH,
            WriteOp.OPEN_FORK_PR,
            -> if (target != RepoRef.FORK) {
                throw WriteBlocked("$op is only allowed on ${RepoRef.FORK}, not $target")
            }
            WriteOp.REVIEW_FORK_PR,
            WriteOp.MARK_FORK_PR_READY,
            WriteOp.MERGE_FORK_PR,
            WriteOp.CLOSE_STALE_FORK_PR,
            -> if (target !in allowedPrRepos) {
                throw WriteBlocked("$op is only allowed on $allowedPrRepos, not $target")
            }
            WriteOp.UPDATE_AGENT_STATUS_ISSUE,
            WriteOp.POST_AGENT_STATUS_COMMENT,
            WriteOp.UPDATE_AGENT_STATE_BRANCH,
            -> if (target != RepoRef.AGENT_REPO) {
                throw WriteBlocked("$op is only allowed on ${RepoRef.AGENT_REPO}, not $target")
            }
        }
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
open class RateLimiter(private val maxPerMinute: Int, private val clock: Clock = Clock.systemUTC()) {
    private val window = ArrayDeque<Instant>()

    @Synchronized
    open fun tryAcquire(): Boolean {
        val now = clock.instant()
        while (window.isNotEmpty() && Duration.between(window.first(), now) >= Duration.ofMinutes(1)) {
            window.removeFirst()
        }
        if (window.size >= maxPerMinute) return false
        window.addLast(now)
        return true
    }

    /** Time until a slot frees up; [Duration.ZERO] if one is free now. Does not take a slot. */
    @Synchronized
    open fun retryAfter(): Duration {
        val now = clock.instant()
        while (window.isNotEmpty() && Duration.between(window.first(), now) >= Duration.ofMinutes(1)) {
            window.removeFirst()
        }
        if (window.size < maxPerMinute) return Duration.ZERO
        return Duration.ofMinutes(1).minus(Duration.between(window.first(), now))
    }
}

/** Which kind of outbound call is being made. Both kinds share one budget. */
enum class OutboundKind { GITHUB, LLM }

/** Thrown when an outbound call is not allowed to proceed because the rate cap is reached (or the limiter failed). */
class RateLimitExceeded(message: String) : RuntimeException(message)

/**
 * Single choke point for every outbound call (GitHub and LLM): kill switch first, then the rate cap.
 * Fail-closed: if no slot is free within [maxWait] (default zero), or the limiter itself fails, the call
 * is never made and [RateLimitExceeded] is thrown. The wrapped block runs only after a slot is taken.
 */
class OutboundGate(
    private val killSwitch: KillSwitch,
    private val limiter: RateLimiter,
    private val maxWait: Duration = Duration.ZERO,
    private val clock: Clock = Clock.systemUTC(),
    private val sleeper: (Duration) -> Unit = { Thread.sleep(it.toMillis().coerceAtLeast(1)) },
) {
    init {
        require(!maxWait.isNegative && maxWait <= OssMaintainerSettings.HARD_MAX_RATE_WAIT) {
            "maxWait must be between 0 and ${OssMaintainerSettings.HARD_MAX_RATE_WAIT}"
        }
    }

    fun <T> call(kind: OutboundKind, block: () -> T): T {
        killSwitch.check()
        val deadline = clock.instant().plus(maxWait)
        while (true) {
            val acquired = try {
                limiter.tryAcquire()
            } catch (e: Exception) {
                throw RateLimitExceeded("$kind call blocked: rate limiter failed (${e.javaClass.simpleName})")
            }
            if (acquired) break
            val wait = try {
                limiter.retryAfter()
            } catch (e: Exception) {
                throw RateLimitExceeded("$kind call blocked: rate limiter failed (${e.javaClass.simpleName})")
            }
            if (clock.instant().plus(wait).isAfter(deadline)) {
                throw RateLimitExceeded("$kind call blocked: rate cap reached, retry in ${wait.toMillis()} ms")
            }
            sleeper(wait)
            killSwitch.check()
        }
        return block()
    }

    companion object {
        fun from(settings: OssMaintainerSettings, killSwitch: KillSwitch, clock: Clock = Clock.systemUTC()) =
            OutboundGate(killSwitch, RateLimiter(settings.maxRequestsPerMinute, clock), settings.rateLimitMaxWait, clock)
    }
}

/** Redacts token-like strings before anything is logged or written to a draft. */
object Redactor {
    private val patterns = listOf(
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"),
        Regex("eyJ[A-Za-z0-9_-]{10,}\\.eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}"),
        Regex("gh[pousr]_[A-Za-z0-9]{20,}"),
        Regex("github_pat_[A-Za-z0-9_]{20,}"),
        Regex("(?i)(authorization:\\s*)(bearer|token)\\s+\\S+"),
        Regex("(?i)(x-goog-api-key:\\s*)\\S+"),
        Regex("(?i)([?&]key=)[^&\\s]+"),
        Regex("AIza[0-9A-Za-z_-]{35}"),
        Regex("nvapi-[A-Za-z0-9_-]{20,}"),
        Regex("sk-or-v1-[A-Za-z0-9]{20,}"),
        Regex("gsk_[A-Za-z0-9]{20,}"),
        Regex("sk-[A-Za-z0-9_-]{20,}"),
    )

    fun redact(text: String): String = patterns.fold(text) { acc, p ->
        p.replace(acc) { m ->
            when {
                m.groupValues.size > 2 -> "${m.groupValues[1]}[REDACTED]"
                m.groupValues.size == 2 -> "${m.groupValues[1]}[REDACTED]"
                else -> "[REDACTED]"
            }
        }
    }

    /** Redacted, single-line, length-capped excerpt of untrusted text for logs. */
    fun excerpt(text: String, max: Int = 120): String =
        redact(text).replace(Regex("\\s+"), " ").take(max)

    /**
     * Redacted, single-line excerpt that keeps both ends when [text] exceeds [max].
     *
     * Provider fallback errors list the primary failure first and the last-resort provider last;
     * a plain head-only excerpt hides precisely the fallback diagnostics needed to explain a run.
     * The result is always at most [max] characters.
     */
    fun excerptHeadTail(text: String, max: Int = 120): String {
        require(max >= 0) { "max must be >= 0" }
        val normalized = redact(text).replace(Regex("\\s+"), " ")
        if (normalized.length <= max) return normalized
        val separator = " ... "
        if (max <= separator.length) return normalized.take(max)
        val remaining = max - separator.length
        val headLength = (remaining * 3 + 4) / 5
        val tailLength = remaining - headLength
        return normalized.take(headLength) + separator + normalized.takeLast(tailLength)
    }
}
