package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.domain.model.JobQueueItem
import com.creatorcontenthub.domain.model.QueueStatus
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PostgresJobResumeRegressionTest {
    private val db = PGSimpleDataSource()
    private val queue = PostgresJobQueueRepository(db)
    private val jobId = "resume-${UUID.randomUUID()}"

    private fun withCanceledJob(queueStatus: QueueStatus, runTest: () -> Unit) {
        val url = System.getenv("CCH_TEST_DATABASE_URL")
        assumeTrue("Requires PostgreSQL test database", !url.isNullOrBlank())
        db.setURL(url)
        db.user = System.getenv("CCH_TEST_DATABASE_USER") ?: "user"
        db.password = System.getenv("CCH_TEST_DATABASE_PASSWORD") ?: "password"
        db.connection.use { conn ->
            try {
                conn.prepareStatement(
                    """INSERT INTO jobs(job_id, status, stage, created_at, started_at, finished_at, error_message)
                       VALUES (?, 'CANCELED', 'AUDIO_GENERATED', 1, 2, 3, 'cancel fixture')"""
                ).use { stmt ->
                    stmt.setString(1, jobId)
                    stmt.executeUpdate()
                }
                queue.enqueue(JobQueueItem(jobId = jobId, status = queueStatus, createdAt = 1))
                runTest()
            } finally {
                for (table in listOf("job_queue", "jobs")) {
                    conn.prepareStatement("DELETE FROM $table WHERE job_id = ?").use { stmt ->
                        stmt.setString(1, jobId)
                        stmt.executeUpdate()
                    }
                }
            }
        }
    }

    private fun rows(sql: String): List<String> = db.connection.use { conn ->
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, jobId)
            stmt.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

    @Test
    fun `active queue refuses resume without changing either persisted row`() {
        for (status in listOf(QueueStatus.PROCESSING, QueueStatus.PENDING)) {
            withCanceledJob(status) {
                val job = "SELECT row_to_json(j)::text FROM jobs j WHERE job_id = ?"
                val item = "SELECT row_to_json(q)::text FROM job_queue q WHERE job_id = ?"
                val originalJob = rows(job).single()
                val originalItem = rows(item).single()
                assertFalse(queue.enqueueForResume(jobId, 10))
                assertEquals(listOf(originalJob), rows(job))
                assertEquals(listOf(originalItem), rows(item))
            }
        }
    }

    @Test
    fun `resume reuses finalized queue item and clears the final timestamp`() {
        withCanceledJob(QueueStatus.COMPLETED) {
            val id = rows("SELECT id FROM job_queue WHERE job_id = ?").single()
            assertTrue(queue.enqueueForResume(jobId, 10))
            assertEquals(listOf(id), rows("SELECT id FROM job_queue WHERE job_id = ? AND status = 'PENDING'"))
            assertEquals(listOf("PROCESSING"), rows("SELECT status FROM jobs WHERE job_id = ? AND finished_at IS NULL"))
        }
    }

    @Test
    fun `concurrent resumes admit one execution`() {
        withCanceledJob(QueueStatus.COMPLETED) {
            val threads = Executors.newFixedThreadPool(2)
            val start = CyclicBarrier(2)
            try {
                val calls = List(2) {
                    threads.submit(Callable {
                        start.await(10, TimeUnit.SECONDS)
                        queue.enqueueForResume(jobId, 10)
                    })
                }
                assertEquals(1, calls.count { it.get(15, TimeUnit.SECONDS) })
                assertEquals(listOf("PENDING"), rows("SELECT status FROM job_queue WHERE job_id = ?"))
            } finally {
                threads.shutdownNow()
                threads.awaitTermination(15, TimeUnit.SECONDS)
            }
        }
    }
}
