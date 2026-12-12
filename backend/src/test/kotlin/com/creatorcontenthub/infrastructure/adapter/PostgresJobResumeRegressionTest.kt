package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.domain.model.JobQueueItem
import com.creatorcontenthub.domain.model.JobStage
import com.creatorcontenthub.domain.model.JobStatus
import com.creatorcontenthub.domain.model.Transcript
import com.creatorcontenthub.domain.exception.JobCanceledException
import com.creatorcontenthub.application.port.JobQueueRepository
import com.creatorcontenthub.application.usecase.ResumeJobUseCase
import com.creatorcontenthub.application.worker.OrphanRecoveryWorker
import kotlinx.coroutines.runBlocking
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
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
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

    @Test
    fun `cancel while pending closes the scheduled item`() {
        withCanceledJob(QueueStatus.COMPLETED) {
            assertTrue(queue.enqueueForResume(jobId, 101))
            assertTrue(PostgresJobRepository(db).markCanceledIfNotFinal(jobId))
            assertEquals(listOf("COMPLETED"), rows("SELECT status FROM job_queue WHERE job_id=? AND retry_at IS NULL"))
            assertEquals(listOf("CANCELED"), rows("SELECT status FROM jobs WHERE job_id=? AND finished_at IS NOT NULL"))
        }
    }

    private fun rows(sql: String): List<String> = db.connection.use { conn ->
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, jobId)
            stmt.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

    @Test
    fun `retry after cancellation closes processing item without clearing cancellation`() {
        withCanceledJob(QueueStatus.PROCESSING) {
            val id = rows("SELECT id FROM job_queue WHERE job_id=?").single().toLong()
            assertFalse(queue.scheduleRetry(id, 100, "missing transcript"))
            assertEquals(listOf("COMPLETED"), rows("SELECT status FROM job_queue WHERE job_id=? AND retry_at IS NULL"))
            assertEquals(listOf("3"), rows("SELECT finished_at FROM jobs WHERE job_id=? AND status='CANCELED'"))
            assertTrue(queue.enqueueForResume(jobId, 101))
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
    fun `expired processing recovers once under the global lock and preserves the checkpoint`() {
        withCanceledJob(QueueStatus.COMPLETED) {
            val jobs = PostgresJobRepository(db)
            val resume = ResumeJobUseCase(jobs, queue)
            val resumed = runBlocking { resume.execute(jobId) }
            assertTrue(resumed.resumed)
            assertEquals("resumed from transcription stage", resumed.message)
            val checkpoint = requireNotNull(jobs.findById(jobId)).copy(
                videoPath = "source.webm", audioPath = "audio.mp3"
            )
            jobs.update(jobId, checkpoint)
            val id = rows("""UPDATE job_queue SET status='PROCESSING', started_at=10, last_heartbeat_at=10,
                claimed_by='stopped', attempts=1 WHERE job_id=? RETURNING id""").single().toLong()
            val scoped = object : JobQueueRepository by queue {
                override fun findExpiredProcessingJobs(heartbeatTimeoutBefore: Long) =
                    queue.findExpiredProcessingJobs(heartbeatTimeoutBefore).filter { it.id == id }
            }
            val recovery = OrphanRecoveryWorker(scoped, jobs)
            requireNotNull(queue.tryAcquireGlobalExecutionLock()).use {
                recovery.recoverOnce()
                assertEquals(listOf("PROCESSING"), rows("SELECT status FROM job_queue WHERE job_id=?"))
            }
            recovery.recoverOnce()
            assertEquals(listOf("PENDING"), rows("""SELECT status FROM job_queue WHERE job_id=? AND attempts=1
                AND claimed_by IS NULL AND retry_at IS NULL AND last_heartbeat_at IS NULL"""))
            assertFalse(queue.enqueueForResume(jobId, 20))
            assertEquals(checkpoint, jobs.findById(jobId))

            rows("UPDATE job_queue SET status='PROCESSING', last_heartbeat_at=20 WHERE job_id=? RETURNING id")
            assertTrue(jobs.markCanceledIfNotFinal(jobId))
            val canceled = requireNotNull(jobs.findById(jobId))
            assertFailsWith<JobCanceledException> { jobs.update(jobId, checkpoint) }
            recovery.recoverOnce()
            assertEquals(listOf("COMPLETED"), rows("SELECT status FROM job_queue WHERE job_id=?"))
            assertEquals(JobStatus.CANCELED, canceled.status)
            assertEquals(canceled, jobs.findById(jobId))
            assertTrue(queue.enqueueForResume(jobId, System.currentTimeMillis()))
            queue.markCompleted(id, System.currentTimeMillis())
            assertEquals(listOf("PENDING"), rows("SELECT status FROM job_queue WHERE job_id=?"))
            assertEquals(checkpoint, jobs.findById(jobId))
        }
    }

    @Test
    fun `completed video without audio and verified no speech survive lookup and reuse`() {
        for (audio in listOf(null, "audio.mp3")) {
            withCanceledJob(QueueStatus.COMPLETED) {
                val jobs = PostgresJobRepository(db)
                assertTrue(queue.enqueueForResume(jobId, 10))
                val id = rows("UPDATE job_queue SET status='PROCESSING' WHERE job_id=? RETURNING id").single().toLong()
                val videoId = UUID.randomUUID().toString().take(11)
                val completed = requireNotNull(jobs.findById(jobId)).copy(
                    status = JobStatus.DONE, stage = JobStage.COMPLETED, finishedAt = 50,
                    videoId = videoId, videoPath = "video.webm", audioPath = audio,
                    transcript = audio?.let { Transcript("", emptyList()) }
                )
                jobs.update(jobId, completed)
                assertFalse(queue.requeueOrphanedJob(id))
                assertFalse(queue.enqueueForResume(jobId, 100))
                assertEquals(listOf("COMPLETED"), rows("SELECT status FROM job_queue WHERE job_id=?"))
                for (state in listOf(jobs.findById(jobId), jobs.findByVideoId(videoId),
                    jobs.findWithIdByVideoId(videoId)?.second)) {
                    requireNotNull(state)
                    assertEquals(completed, state)
                    assertEquals(audio == null, state.completedWithoutAudio)
                    assertEquals(audio != null, state.completedWithoutSpeech)
                    assertNull(state.transcription)
                }
            }
        }
    }

    @Test
    fun `failed technical attempt preserves the checkpoint for explicit resume only`() {
        withCanceledJob(QueueStatus.COMPLETED) {
            val jobs = PostgresJobRepository(db)
            assertTrue(queue.enqueueForResume(jobId, 10))
            val id = rows("UPDATE job_queue SET status='PROCESSING' WHERE job_id=? RETURNING id").single().toLong()
            assertTrue(queue.markFailed(id, 15, "Missing output"))
            val failed = requireNotNull(jobs.findById(jobId))
            assertEquals(JobStatus.FAILED, failed.status)
            assertEquals(JobStage.AUDIO_GENERATED, failed.stage)
            assertFalse(queue.scheduleRetry(id, 20, "late retry"))
            assertEquals(listOf("FAILED"), rows("SELECT status FROM job_queue WHERE job_id=?"))
            assertTrue(queue.enqueueForResume(jobId, 21))
            assertEquals(JobStage.AUDIO_GENERATED, jobs.findById(jobId)?.stage)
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
