package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.application.dto.JobProgress
import com.creatorcontenthub.application.usecase.ListJobsUseCase
import com.creatorcontenthub.domain.model.JobQueueItem
import com.creatorcontenthub.domain.model.JobState
import com.creatorcontenthub.domain.model.QueueStatus
import com.creatorcontenthub.infrastructure.runtime.RuntimeEvent
import com.creatorcontenthub.infrastructure.runtime.RuntimeEventBus
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

class JobProgressTest {
    @Test
    fun `download percent requires an actual download measurement`() {
        assertEquals(0.0, measuredDownloadPercent("[download]   0.0% of 12MiB"))
        assertEquals(53.4, measuredDownloadPercent("[download]  53.4% of 12MiB"))
        assertEquals(100.0, measuredDownloadPercent("[download] 100% of 12MiB"))
        assertNull(measuredDownloadPercent("[download] 105.5%"))
        assertNull(measuredDownloadPercent("[download] Destination: title 75.5%.mp4"))
        assertNull(measuredDownloadPercent("[Merger] 99.0%"))
    }

    @Test
    fun `snapshot excludes other Jobs attempts and stale measurements after stage boundaries`() {
        val bus = RuntimeEventBus()
        val queue = JobProgress("PROCESSING", 10, 20, null)
        fun activity(stage: String = "CREATED") = bus.progress("a", stage, queue)?.activity
        val download = RuntimeEvent("a", "download_progress", "PROCESSING", "DOWNLOADING",
            progress = 95.0, timestamp = 19)
        bus.publish(download)
        assertNull(activity())
        bus.publish(download.copy(timestamp = 21))
        bus.publish(download.copy(jobId = "b", timestamp = 22, progress = 10.0))
        assertEquals(95.0, activity()?.progress)
        assertNull(activity("DOWNLOADED"))
        bus.publish(RuntimeEvent("a", "job_failed", "PROCESSING", "CREATED", timestamp = 23))
        assertEquals("job_failed", activity()?.event)
        assertNull(activity()?.progress)
        bus.publish(RuntimeEvent("a", "retry_scheduled", timestamp = 24))
        assertNull(activity())
        bus.publish(RuntimeEvent("a", "stage_started", "PROCESSING", "AUDIO_GENERATED", timestamp = 25))
        assertEquals("stage_started", activity("AUDIO_GENERATED")?.event)
        repeat(50) { bus.publish(download.copy(jobId = "b")) }
        assertNull(activity("AUDIO_GENERATED"))
    }

    @Test
    fun `PostgreSQL list and details agree during wait retry execution and cancellation`() {
        val url = System.getenv("CCH_TEST_DATABASE_URL")
        assumeTrue("Requires PostgreSQL test database", !url.isNullOrBlank())
        val db = PGSimpleDataSource().apply {
            setURL(url)
            user = System.getenv("CCH_TEST_DATABASE_USER") ?: "user"
            password = System.getenv("CCH_TEST_DATABASE_PASSWORD") ?: "password"
        }
        val jobs = PostgresJobRepository(db)
        val bus = RuntimeEventBus()
        val list = ListJobsUseCase(PostgresJobQueryRepository(db), bus)
        val id = "progress-${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        fun checkSnapshot(expected: JobProgress?) {
            val (job, queue) = requireNotNull(jobs.findWithProgress(id))
            val item = list.execute(null, now, now, null, null, 20, 0).items.single { it.jobId == id }
            assertEquals(job.stage.name, item.stage)
            assertEquals(job.status.name, item.status)
            assertEquals(job.startedAt, item.startedAt)
            assertEquals(job.finishedAt, item.finishedAt)
            assertEquals(expected, item.runtime)
            assertEquals(expected, bus.progress(id, job.stage.name, queue))
        }
        fun fixtureUpdate(sql: String) {
            db.connection.use { connection ->
                connection.prepareStatement("UPDATE job_queue SET $sql WHERE job_id=?").use {
                    it.setString(1, id)
                    assertEquals(1, it.executeUpdate())
                }
            }
        }
        jobs.create(id, JobState.started(now, null))
        try {
            PostgresJobQueueRepository(db).enqueue(JobQueueItem(jobId = id, status = QueueStatus.PENDING, createdAt = now))
            checkSnapshot(JobProgress("PENDING", now, null, null))
            fixtureUpdate("status='PROCESSING', started_at=$now")
            checkSnapshot(JobProgress("PROCESSING", now, now, null))
            val start = RuntimeEvent(id, "stage_started", "PROCESSING", "CREATED")
            bus.publish(start)
            checkSnapshot(JobProgress("PROCESSING", now, now, null, start))
            fixtureUpdate("status='PENDING', started_at=NULL, retry_at=${now + 10000}")
            checkSnapshot(JobProgress("PENDING", now, null, now + 10000))
            jobs.markCanceledIfNotFinal(id)
            checkSnapshot(null)
        } finally {
            fixtureUpdate("status='COMPLETED'")
            jobs.delete(id)
        }
    }
}
