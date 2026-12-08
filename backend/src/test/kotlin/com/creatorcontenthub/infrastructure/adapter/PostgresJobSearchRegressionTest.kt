package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.application.usecase.SearchJobsUseCase
import com.creatorcontenthub.application.usecase.SearchResult
import com.creatorcontenthub.infrastructure.metrics.SearchMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PostgresJobSearchRegressionTest {
    @Test
    fun `search returns the persisted title and all matches in the scored snippet`() {
        val url = System.getenv("CCH_TEST_DATABASE_URL")
        assumeTrue("Set CCH_TEST_DATABASE_URL to run the PostgreSQL integration test", !url.isNullOrBlank())
        val db = PGSimpleDataSource().apply {
            setURL(url)
            user = System.getenv("CCH_TEST_DATABASE_USER") ?: "user"
            password = System.getenv("CCH_TEST_DATABASE_PASSWORD") ?: "password"
        }
        val id = UUID.randomUUID().toString()
        val term = "inventario" + id.take(8)
        val title = "Relatório <img src=x> $term"
        val summary = "O registro $term foi conferido. O registro $term continua disponível."
        val timestamp = System.currentTimeMillis()
        val repository = PostgresJobSearchRepository(db, 0.7, 0.3, 1.1, 0.8, 1.0, 2.0, 7.0)
        val registry = SimpleMeterRegistry()
        try {
            val search = SearchJobsUseCase(repository, SearchMetrics(registry), analyticsEnabled = false)
            try {
                db.connection.use { conn ->
                    conn.prepareStatement(
                        """
                        INSERT INTO jobs (job_id, status, stage, created_at, started_at, title, summary)
                        VALUES (?, 'PROCESSING', 'CREATED', ?, ?, ?, ?)
                        """.trimIndent()
                    ).use {
                        it.setString(1, id)
                        it.setLong(2, timestamp)
                        it.setLong(3, timestamp)
                        it.setString(4, title)
                        it.setString(5, summary)
                        it.executeUpdate()
                    }
                }
                val result = search.execute(term, null, null, null, null, null, false)
                assertEquals(1L, result.total)
                val item = result.items.single()
                val wireItem = Json.encodeToJsonElement(SearchResult.serializer(), result)
                    .jsonObject.getValue("items").jsonArray.single().jsonObject

                assertEquals(id, item.jobId)
                assertEquals(title, wireItem["title"]?.jsonPrimitive?.content)
                assertEquals(2, Regex("<span class=\"highlight\">$term</span>").findAll(item.snippet).count())
                assertTrue(item.finalScore?.let { it.isFinite() && it > 0 } == true)
                val empty = search.execute("ausente$term", null, null, null, null, null, false)
                assertEquals(0L, empty.total)
                assertTrue(empty.items.isEmpty())
            } finally {
                db.connection.use { conn ->
                    conn.prepareStatement("DELETE FROM jobs WHERE job_id = ?").use {
                        it.setString(1, id)
                        it.executeUpdate()
                    }
                }
            }
        } finally {
            registry.close()
        }
    }
}
