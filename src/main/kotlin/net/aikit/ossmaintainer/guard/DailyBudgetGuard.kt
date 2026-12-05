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

import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset

/** Thrown when the hard daily LLM request budget is exhausted. */
class DailyBudgetExceeded(message: String) : RuntimeException(message)

/**
 * Hard UTC-day request cap for LLM calls. Fail-closed: prevents runaway loops from exhausting
 * free-tier RPD quotas or incurring unexpected usage on credit-backed Vertex AI projects.
 */
class DailyBudgetGuard(
    val maxCallsPerDay: Int = DEFAULT_MAX_LLM_CALLS_PER_DAY,
    private val clock: Clock = Clock.systemUTC(),
) {
    init {
        require(maxCallsPerDay in 1..HARD_MAX_LLM_CALLS_PER_DAY) {
            "maxCallsPerDay must be 1..$HARD_MAX_LLM_CALLS_PER_DAY"
        }
    }

    private var currentDay: LocalDate = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)
    private var count: Int = 0

    @Synchronized
    fun acquire() {
        val today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)
        if (today != currentDay) {
            currentDay = today
            count = 0
        }
        if (count >= maxCallsPerDay) {
            throw DailyBudgetExceeded("daily LLM budget exhausted ($count/$maxCallsPerDay calls on $today UTC)")
        }
        count++
    }

    @Synchronized
    fun usedToday(): Int {
        val today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)
        return if (today == currentDay) count else 0
    }

    companion object {
        const val DEFAULT_MAX_LLM_CALLS_PER_DAY = 50
        const val HARD_MAX_LLM_CALLS_PER_DAY = 200
    }
}
