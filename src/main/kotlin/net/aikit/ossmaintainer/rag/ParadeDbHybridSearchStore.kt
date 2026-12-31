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
package net.aikit.ossmaintainer.rag

import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.Redactor
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.sql.Timestamp
import java.time.Instant
import java.util.Locale

enum class HybridSearchMode {
    BM25_ONLY,
    HYBRID_RRF,
}

data class KnowledgeItem(
    val repo: String,
    val itemType: String,
    val externalId: String,
    val state: String,
    val updatedAt: Instant,
    val title: String,
    val content: String,
    val url: String = "",
    val embedding: FloatArray? = null,
)

data class KnowledgeSearchFilter(
    val repo: String? = null,
    val itemTypes: List<String> = emptyList(),
    val state: String? = null,
)

data class HybridSearchHit(
    val repo: String,
    val itemType: String,
    val externalId: String,
    val state: String,
    val title: String,
    val contentExcerpt: String,
    val url: String,
    val bm25Score: Double,
    val vectorDistance: Double? = null,
    val rrfScore: Double,
    val mode: HybridSearchMode,
)

/**
 * Read-only hybrid retrieval port consumed by `ForkWorkDeduplicator` and `FixPlanner` (Issue #22).
 * Supports `$0` BM25-only retrieval (default when `queryEmbedding == null`) and Hybrid BM25 + Vector RRF.
 */
interface HybridKnowledgeSearchPort {
    fun search(
        query: String,
        filter: KnowledgeSearchFilter = KnowledgeSearchFilter(),
        limit: Int = 5,
        queryEmbedding: FloatArray? = null,
    ): List<HybridSearchHit>
}

/**
 * PostgreSQL JDBC-backed ParadeDB (`pg_search` + `pgvector`) hybrid search store (Issue #22).
 *
 * Architectural & security invariants:
 * - Communicates strictly over standard PostgreSQL JDBC wire protocol with an external ParadeDB container
 *   (Apache-2.0 / AGPL-3.0 separation; zero AGPL code linked into this JVM artifact).
 * - Checks [KillSwitch] before every database operation.
 * - Redacts all titles/content via [Redactor] before persistence so tokens are never stored.
 * - Preserves `$0` BM25-only default mode (`queryEmbedding == null`) and degrades cleanly on plain Postgres
 *   where `pg_search` is unavailable (`initializeSchema()` returns `false`).
 */
class ParadeDbHybridSearchStore(
    private val jdbc: JdbcTemplate,
    private val killSwitch: KillSwitch,
    private val rrfK: Int = DEFAULT_RRF_K,
) : HybridKnowledgeSearchPort {

    init {
        require(rrfK > 0) { "rrfK must be positive" }
    }

    /**
     * Initializes `pg_search`, `vector`, `osm_knowledge_items`, and the `USING paradedb` index idempotently.
     * Returns `true` when ParadeDB (`pg_search`) is available and initialized, or `false` on plain PostgreSQL.
     */
    fun initializeSchema(): Boolean {
        killSwitch.check()
        val available = jdbc.queryForObject(
            "SELECT COUNT(*) FROM pg_available_extensions WHERE name = 'pg_search'",
            Int::class.java,
        ) ?: 0
        if (available == 0) {
            return false
        }
        val sql = checkNotNull(
            ParadeDbHybridSearchStore::class.java.classLoader.getResource(SCHEMA_RESOURCE_PATH),
        ) { "Missing schema resource: $SCHEMA_RESOURCE_PATH" }.readText()
        for (statement in splitSqlStatements(sql)) {
            jdbc.execute(statement)
        }
        return true
    }

    /** Persists or updates a redacted knowledge item (never stores raw secrets/tokens). */
    fun upsert(item: KnowledgeItem) {
        killSwitch.check()
        val safeTitle = Redactor.redact(item.title).take(500)
        val safeContent = Redactor.redact(item.content).take(16_000)
        val safeUrl = Redactor.redact(item.url).take(300)
        val vectorLiteral = item.embedding?.let { formatVectorLiteral(it) }
        jdbc.update(
            """
            INSERT INTO osm_knowledge_items (repo, item_type, external_id, state, updated_at, title, content, url, embedding)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS vector))
            ON CONFLICT (repo, item_type, external_id) DO UPDATE SET
                state = EXCLUDED.state,
                updated_at = EXCLUDED.updated_at,
                title = EXCLUDED.title,
                content = EXCLUDED.content,
                url = EXCLUDED.url,
                embedding = COALESCE(EXCLUDED.embedding, osm_knowledge_items.embedding)
            """.trimIndent(),
            item.repo,
            item.itemType,
            item.externalId,
            item.state,
            Timestamp.from(item.updatedAt),
            safeTitle,
            safeContent,
            safeUrl,
            vectorLiteral,
        )
    }

    override fun search(
        query: String,
        filter: KnowledgeSearchFilter,
        limit: Int,
        queryEmbedding: FloatArray?,
    ): List<HybridSearchHit> {
        killSwitch.check()
        val cappedLimit = limit.coerceIn(1, MAX_LIMIT)
        val sanitizedQuery = sanitizeBm25Query(query)
        if (sanitizedQuery.isBlank() && queryEmbedding == null) {
            return emptyList()
        }
        return if (queryEmbedding == null) {
            searchBm25Only(sanitizedQuery, filter, cappedLimit)
        } else {
            searchHybridRrf(sanitizedQuery, filter, cappedLimit, queryEmbedding)
        }
    }

    private fun searchBm25Only(
        sanitizedQuery: String,
        filter: KnowledgeSearchFilter,
        limit: Int,
    ): List<HybridSearchHit> {
        if (sanitizedQuery.isBlank()) return emptyList()
        val params = mutableListOf<Any>(sanitizedQuery, sanitizedQuery)
        val filterClause = buildFilterClause(filter, params, tableAlias = "")
        params += limit
        val sql = """
            SELECT repo, item_type, external_id, state, title, content, url, pdb.score(id) AS bm25_score
            FROM osm_knowledge_items
            WHERE (title @@@ ? OR content @@@ ?) $filterClause
            ORDER BY bm25_score DESC, id ASC
            LIMIT ?
        """.trimIndent()
        return jdbc.query(sql, { rs, _ ->
            val bm25 = rs.getDouble("bm25_score")
            HybridSearchHit(
                repo = rs.getString("repo"),
                itemType = rs.getString("item_type"),
                externalId = rs.getString("external_id"),
                state = rs.getString("state"),
                title = Redactor.excerpt(rs.getString("title") ?: "", 160),
                contentExcerpt = Redactor.excerpt(rs.getString("content") ?: "", 240),
                url = rs.getString("url") ?: "",
                bm25Score = bm25,
                vectorDistance = null,
                rrfScore = bm25,
                mode = HybridSearchMode.BM25_ONLY,
            )
        }, *params.toTypedArray())
    }

    private fun searchHybridRrf(
        sanitizedQuery: String,
        filter: KnowledgeSearchFilter,
        limit: Int,
        queryEmbedding: FloatArray,
    ): List<HybridSearchHit> {
        val candidatePool = (limit * 4).coerceIn(20, 100)
        val vectorLiteral = formatVectorLiteral(queryEmbedding)
        val params = mutableListOf<Any>()

        val bm25Cte = if (sanitizedQuery.isNotBlank()) {
            params += sanitizedQuery
            params += sanitizedQuery
            val bm25Filter = buildFilterClause(filter, params, tableAlias = "")
            params += candidatePool
            """
            SELECT id,
                   pdb.score(id) AS bm25_score,
                   ROW_NUMBER() OVER (ORDER BY pdb.score(id) DESC, id ASC) AS bm25_rank
            FROM osm_knowledge_items
            WHERE (title @@@ ? OR content @@@ ?) $bm25Filter
            ORDER BY bm25_score DESC, id ASC
            LIMIT ?
            """.trimIndent()
        } else {
            "SELECT NULL::bigint AS id, 0.0::double precision AS bm25_score, NULL::bigint AS bm25_rank WHERE FALSE"
        }

        params += vectorLiteral
        params += vectorLiteral
        val vecFilter = buildFilterClause(filter, params, tableAlias = "")
        params += vectorLiteral
        params += candidatePool
        params += rrfK
        params += rrfK
        params += limit

        val sql = """
            WITH bm25_ranked AS (
                $bm25Cte
            ),
            vec_ranked AS (
                SELECT id,
                       (embedding <=> CAST(? AS vector)) AS vec_distance,
                       ROW_NUMBER() OVER (ORDER BY (embedding <=> CAST(? AS vector)) ASC, id ASC) AS vec_rank
                FROM osm_knowledge_items
                WHERE embedding IS NOT NULL $vecFilter
                ORDER BY (embedding <=> CAST(? AS vector)) ASC, id ASC
                LIMIT ?
            )
            SELECT k.repo,
                   k.item_type,
                   k.external_id,
                   k.state,
                   k.title,
                   k.content,
                   k.url,
                   COALESCE(b.bm25_score, 0.0) AS bm25_score,
                   v.vec_distance AS vec_distance,
                   (COALESCE(1.0 / (? + b.bm25_rank), 0.0) + COALESCE(1.0 / (? + v.vec_rank), 0.0)) AS rrf_score
            FROM osm_knowledge_items k
            LEFT JOIN bm25_ranked b ON b.id = k.id
            LEFT JOIN vec_ranked v ON v.id = k.id
            WHERE b.id IS NOT NULL OR v.id IS NOT NULL
            ORDER BY rrf_score DESC, k.id ASC
            LIMIT ?
        """.trimIndent()

        return jdbc.query(sql, { rs, _ ->
            val rawDist = rs.getObject("vec_distance")
            HybridSearchHit(
                repo = rs.getString("repo"),
                itemType = rs.getString("item_type"),
                externalId = rs.getString("external_id"),
                state = rs.getString("state"),
                title = Redactor.excerpt(rs.getString("title") ?: "", 160),
                contentExcerpt = Redactor.excerpt(rs.getString("content") ?: "", 240),
                url = rs.getString("url") ?: "",
                bm25Score = rs.getDouble("bm25_score"),
                vectorDistance = (rawDist as? Number)?.toDouble(),
                rrfScore = rs.getDouble("rrf_score"),
                mode = HybridSearchMode.HYBRID_RRF,
            )
        }, *params.toTypedArray())
    }

    private fun buildFilterClause(
        filter: KnowledgeSearchFilter,
        params: MutableList<Any>,
        tableAlias: String,
    ): String = buildString {
        val prefix = if (tableAlias.isBlank()) "" else "$tableAlias."
        if (!filter.repo.isNullOrBlank()) {
            append(" AND ${prefix}repo = ?")
            params += filter.repo
        }
        if (filter.itemTypes.isNotEmpty()) {
            val cleanTypes = filter.itemTypes.filter { it.isNotBlank() }
            if (cleanTypes.isNotEmpty()) {
                val placeholders = cleanTypes.joinToString(",") { "?" }
                append(" AND ${prefix}item_type IN ($placeholders)")
                params.addAll(cleanTypes)
            }
        }
        if (!filter.state.isNullOrBlank()) {
            append(" AND ${prefix}state = ?")
            params += filter.state
        }
    }

    companion object {
        const val SCHEMA_RESOURCE_PATH = "net/aikit/ossmaintainer/rag/paradedb-hybrid-rag-schema.sql"
        const val URL_ENV = "OSM_PARADEDB_URL"
        const val USER_ENV = "OSM_PARADEDB_USER"
        const val PASSWORD_ENV = "OSM_PARADEDB_PASSWORD"
        const val DEFAULT_RRF_K = 60
        const val MAX_LIMIT = 50
        private val TOKEN_REGEX = Regex("[A-Za-z0-9_]{2,}")

        /**
         * Opens and initializes the store configured by [URL_ENV]. Returns `null` when it is unset or the
         * database is plain PostgreSQL without `pg_search`. Connection failures are thrown to the caller.
         */
        fun openIfConfigured(killSwitch: KillSwitch, env: (String) -> String? = System::getenv): ParadeDbHybridSearchStore? {
            val url = env(URL_ENV)?.takeIf { it.isNotBlank() } ?: return null
            killSwitch.check()
            val dataSource = DriverManagerDataSource(url, env(USER_ENV).orEmpty(), env(PASSWORD_ENV).orEmpty())
            return ParadeDbHybridSearchStore(JdbcTemplate(dataSource), killSwitch).takeIf { it.initializeSchema() }
        }

        /** Extracts safe alphanumeric search tokens so untrusted GitHub text cannot break ParadeDB query syntax. */
        internal fun sanitizeBm25Query(raw: String): String =
            TOKEN_REGEX.findAll(Redactor.redact(raw))
                .map { it.value }
                .distinct()
                .take(24)
                .joinToString(" ")

        internal fun formatVectorLiteral(embedding: FloatArray): String {
            require(embedding.isNotEmpty()) { "embedding must not be empty" }
            return embedding.joinToString(prefix = "[", postfix = "]", separator = ",") { v ->
                require(v.isFinite()) { "embedding contains non-finite value" }
                String.format(Locale.US, "%.6f", v)
            }
        }

        internal fun splitSqlStatements(sql: String): List<String> =
            sql.lineSequence()
                .filterNot { it.trimStart().startsWith("--") }
                .joinToString("\n")
                .split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
    }
}
