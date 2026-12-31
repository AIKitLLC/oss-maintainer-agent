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

import com.embabel.agent.jdbc.JdbcAgentProcessSnapshotStore
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import kotlin.system.exitProcess

/**
 * Entry point of the hosted dry-run (GitHub Actions workflow `osm-dryrun`). Always dry-run, no LLM, no GitHub client.
 * Env: OSM_JDBC_URL (required), OSM_JDBC_USER, OSM_JDBC_PASSWORD, OSM_KILL / OSM_KILL_FILE (kill switch).
 * Exit codes: 0 ok, 3 kill switch engaged (stopped before any work), 1 error.
 */
fun main() {
    val url = System.getenv("OSM_JDBC_URL")?.takeIf { it.isNotBlank() }
    if (url == null) {
        System.err.println("OSM_JDBC_URL is required")
        exitProcess(1)
    }
    val settings = OssMaintainerSettings() // dryRun = true by default; DryRun refuses anything else
    val killSwitch = KillSwitch(settings)
    try {
        // Check the kill switch before even opening the database connection.
        killSwitch.check()
        val ds = DriverManagerDataSource(url, System.getenv("OSM_JDBC_USER"), System.getenv("OSM_JDBC_PASSWORD"))
        val jdbc = JdbcTemplate(ds)
        val schema = checkNotNull(DryRun::class.java.classLoader.getResource("com/embabel/agent/jdbc/schema.sql")) {
            "embabel-agent-jdbc schema.sql not on classpath"
        }.readText()
        jdbc.execute(schema)
        val paradeDbInitialized = net.aikit.ossmaintainer.rag.ParadeDbHybridSearchStore(jdbc, killSwitch).initializeSchema()
        println("paradedb hybrid-rag schema initialized=$paradeDbInitialized")
        DryRun(settings = settings, killSwitch = killSwitch, store = JdbcAgentProcessSnapshotStore(jdbc)).run()
        println("dry-run finished ok")
    } catch (e: KillSwitchEngaged) {
        println("kill switch engaged: stopped before any work")
        exitProcess(3)
    } catch (e: Exception) {
        System.err.println("dry-run failed: ${e::class.simpleName}: ${e.message}")
        exitProcess(1)
    }
}
