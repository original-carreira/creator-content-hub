package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.application.port.AssetRepository
import com.creatorcontenthub.application.usecase.DeleteJobUseCase
import com.creatorcontenthub.application.usecase.JobDeletionException
import com.creatorcontenthub.domain.model.*
import com.creatorcontenthub.infrastructure.storage.FileStorageService
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.postgresql.ds.PGSimpleDataSource
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Runs against an explicitly selected PostgreSQL test database; all fixture rows use random IDs and are removed. */
class PostgresJobDeletionRegressionTest {
    @Test
    fun `completed job can be deleted while another job holds the global worker lock`() {
        val db = testDataSource() ?: return
        val jobs = PostgresJobRepository(db)
        val queue = PostgresJobQueueRepository(db)
        val completedId = "delete-regression-${UUID.randomUUID()}"
        val activeId = "delete-regression-${UUID.randomUUID()}"
        val workerLock = queue.tryAcquireGlobalExecutionLock()
        try {
            assertTrue(workerLock != null, "the regression scenario must hold the global worker lock")
            insertJob(jobs, queue, completedId, JobStatus.DONE, JobStage.COMPLETED, QueueStatus.COMPLETED)
            insertJob(jobs, queue, activeId, JobStatus.PROCESSING, JobStage.DOWNLOADED, QueueStatus.PROCESSING)
            val temp = Files.createTempDirectory("delete-regression").toFile()
            try {
                DeleteJobUseCase(jobs, FileStorageService(File(temp, "jobs").absolutePath), emptyAssets())
                    .execute(completedId, deleteFiles = false)
                assertEquals(null, jobs.findById(completedId))
                assertEquals(QueueStatus.PROCESSING, findQueueStatus(db, activeId))
            } finally { temp.deleteRecursively() }
        } finally {
            workerLock?.close()
            removeFixture(db, completedId)
            removeFixture(db, activeId)
        }
    }

    @Test
    fun `completed job with files is deleted and active job files remain untouched`() {
        val db = testDataSource() ?: return
        val jobs = PostgresJobRepository(db)
        val queue = PostgresJobQueueRepository(db)
        val completedId = "delete-regression-${UUID.randomUUID()}"
        val activeId = "delete-regression-${UUID.randomUUID()}"
        val root = Files.createTempDirectory("delete-regression-files").toFile()
        try {
            insertJob(jobs, queue, completedId, JobStatus.DONE, JobStage.COMPLETED, QueueStatus.COMPLETED)
            insertJob(jobs, queue, activeId, JobStatus.PROCESSING, JobStage.DOWNLOADED, QueueStatus.PROCESSING)
            val completedFile = File(root, "jobs/$completedId/source.mkv").apply { parentFile.mkdirs(); writeText("completed") }
            val activeFile = File(root, "jobs/$activeId/source.mkv").apply { parentFile.mkdirs(); writeText("active") }
            val useCase = DeleteJobUseCase(jobs, FileStorageService(File(root, "jobs").absolutePath), emptyAssets())

            useCase.execute(completedId, deleteFiles = true)
            assertEquals(null, jobs.findById(completedId))
            assertFalse(completedFile.exists())

            val failure = runCatching { useCase.execute(activeId, deleteFiles = true) }.exceptionOrNull()
            assertTrue(failure is JobDeletionException)
            assertEquals("active", failure.failedPhase)
            assertTrue(activeFile.isFile && activeFile.readText() == "active")
            assertEquals(QueueStatus.PROCESSING, findQueueStatus(db, activeId))
        } finally {
            removeFixture(db, completedId)
            removeFixture(db, activeId)
            root.deleteRecursively()
        }
    }

    private fun testDataSource(): PGSimpleDataSource? {
        val url = System.getenv("CCH_TEST_DATABASE_URL")
        assumeTrue("Set CCH_TEST_DATABASE_URL to run the PostgreSQL integration test", !url.isNullOrBlank())
        return PGSimpleDataSource().apply {
            setURL(url)
            user = System.getenv("CCH_TEST_DATABASE_USER") ?: "user"
            password = System.getenv("CCH_TEST_DATABASE_PASSWORD") ?: "password"
        }
    }

    private fun insertJob(
        jobs: PostgresJobRepository,
        queue: PostgresJobQueueRepository,
        jobId: String,
        status: JobStatus,
        stage: JobStage,
        queueStatus: QueueStatus
    ) {
        val now = System.currentTimeMillis()
        jobs.create(jobId, JobState(
            status = status,
            stage = stage,
            createdAt = now,
            startedAt = now,
            source = JobSource.LOCAL,
            videoPath = if (stage == JobStage.COMPLETED) "fixture-silent-video.mkv" else null,
            finishedAt = if (status.isFinal()) now else null,
            errorType = if (status == JobStatus.FAILED) ErrorType.PROCESS_ERROR else null,
            title = "PostgreSQL deletion regression fixture"
        ))
        queue.enqueue(JobQueueItem(
            jobId = jobId,
            status = queueStatus,
            createdAt = now,
            startedAt = if (queueStatus == QueueStatus.PROCESSING) now else null,
            completedAt = if (queueStatus == QueueStatus.COMPLETED) now else null
        ))
    }

    private fun emptyAssets() = object : AssetRepository {
        override fun create(asset: Asset) = Unit
        override fun update(asset: Asset) = Unit
        override fun delete(assetId: String) = Unit
        override fun findById(assetId: String): Asset? = null
        override fun findByJobId(jobId: String): List<Asset> = emptyList()
        override fun findByStoragePath(storagePath: String): Asset? = null
    }

    private fun findQueueStatus(db: PGSimpleDataSource, jobId: String): QueueStatus? =
        db.connection.use { conn ->
            conn.prepareStatement("SELECT status FROM job_queue WHERE job_id=? ORDER BY id DESC LIMIT 1").use { stmt ->
                stmt.setString(1, jobId)
                stmt.executeQuery().use { rs -> if (rs.next()) QueueStatus.valueOf(rs.getString(1)) else null }
            }
        }

    private fun removeFixture(db: PGSimpleDataSource, jobId: String) {
        db.connection.use { conn ->
            conn.prepareStatement("DELETE FROM assets WHERE job_id=?").use { it.setString(1, jobId); it.executeUpdate() }
            conn.prepareStatement("DELETE FROM dead_letter_queue WHERE job_id=?").use { it.setString(1, jobId); it.executeUpdate() }
            conn.prepareStatement("DELETE FROM job_queue WHERE job_id=?").use { it.setString(1, jobId); it.executeUpdate() }
            conn.prepareStatement("DELETE FROM jobs WHERE job_id=?").use { it.setString(1, jobId); it.executeUpdate() }
        }
    }
}
