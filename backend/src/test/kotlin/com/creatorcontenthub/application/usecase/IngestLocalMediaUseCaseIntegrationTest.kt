package com.creatorcontenthub.application.usecase

import com.creatorcontenthub.application.dto.IngestYoutubeResponse
import com.creatorcontenthub.application.port.*
import com.creatorcontenthub.application.service.AssetRegistrationService
import com.creatorcontenthub.domain.model.*
import com.creatorcontenthub.infrastructure.adapter.FFmpegThumbnailGenerator
import com.creatorcontenthub.infrastructure.adapter.FFprobeLocalMediaInspector
import com.creatorcontenthub.infrastructure.storage.FileStorageService
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IngestLocalMediaUseCaseIntegrationTest {

    @Test
    fun `ingests silent and audio video as queued local video assets`() {
        assumeTrue(commandWorks("ffmpeg", "-version") && commandWorks("ffprobe", "-version"))
        val root = Files.createTempDirectory("cch-local-ingest-test").toFile()
        try {
            val silent = File(root, "silent.avi")
            val withAudio = File(root, "with-audio.mp4")
            runCommand(
                "ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                "color=c=black:s=128x72:r=10", "-t", "2", "-an", "-c:v", "mpeg4", silent.absolutePath
            )
            runCommand(
                "ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                "color=c=black:s=128x72:r=10", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100",
                "-t", "2", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest",
                withAudio.absolutePath
            )

            val jobRepository = Jobs()
            val assetRepository = Assets()
            val queue = Queue()
            val storage = FileStorageService(File(root, "jobs").absolutePath)
            val useCase = IngestLocalMediaUseCase(
                jobs = jobRepository,
                queue = queue,
                storage = storage,
                assets = AssetRegistrationService(assetRepository),
                assetRepository = assetRepository,
                thumbnailGenerator = FFmpegThumbnailGenerator(storage),
                mediaInspector = FFprobeLocalMediaInspector()
            )

            val silentResponse = useCase.execute(FileInputStream(silent), "silent.avi")
            val audioResponse = useCase.execute(FileInputStream(withAudio), "with-audio.mp4")

            assertEquals("QUEUED", silentResponse.status)
            assertEquals("QUEUED", audioResponse.status)
            assertEquals(2, queue.items.size)
            assertEquals(2, jobRepository.created.size)
            assertTrue(jobRepository.created.values.all { it.source == JobSource.LOCAL && it.stage == JobStage.DOWNLOADED })
            assertEquals(2, assetRepository.created.size)
            assertTrue(assetRepository.created.all { it.assetType == AssetType.VIDEO })
            assertTrue(jobRepository.created.values.all { File(it.videoPath!!).isFile })
            assertTrue(silent.isFile && withAudio.isFile, "ingestion must preserve both source samples")
        } finally {
            root.deleteRecursively()
        }
    }

    private fun commandWorks(vararg command: String): Boolean = runCatching {
        ProcessBuilder(command.toList()).redirectErrorStream(true).start().waitFor(10, TimeUnit.SECONDS)
    }.getOrDefault(false)

    private fun runCommand(vararg command: String) {
        val process = ProcessBuilder(command.toList()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) {
            "${command.first()} failed: $output"
        }
    }

    private class Jobs : JobRepository {
        val created = mutableMapOf<String, JobState>()
        override fun create(jobId: String, job: JobState) { created[jobId] = job }
        override fun update(jobId: String, job: JobState) { created[jobId] = job }
        override fun delete(jobId: String) { created.remove(jobId) }
        override fun findById(jobId: String) = created[jobId]
        override fun updateStatus(jobId: String, status: JobStatus) = Unit
        override fun isCanceled(jobId: String) = false
        override fun markCanceledIfNotFinal(jobId: String) = false
        override fun findByVideoId(videoId: String): JobState? = null
        override fun findWithIdByVideoId(videoId: String): Pair<String, JobState>? = null
    }

    private class Assets : AssetRepository {
        val created = mutableListOf<Asset>()
        override fun create(asset: Asset) { created += asset }
        override fun update(asset: Asset) = Unit
        override fun delete(assetId: String) { created.removeAll { it.assetId == assetId } }
        override fun findById(assetId: String) = created.find { it.assetId == assetId }
        override fun findByJobId(jobId: String) = created.filter { it.jobId == jobId }
        override fun findByStoragePath(storagePath: String) = created.find { it.storagePath == storagePath }
    }

    private class Queue : JobQueueRepository {
        val items = mutableListOf<JobQueueItem>()
        override fun tryAcquireGlobalExecutionLock(): AutoCloseable? = null
        override fun enqueue(item: JobQueueItem) { items += item }
        override fun enqueueForResume(jobId: String, createdAt: Long) = false
        override fun claimNextPending(workerId: String, startedAt: Long): JobQueueItem? = null
        override fun updateHeartbeat(queueId: Long, workerId: String, heartbeatAt: Long) = false
        override fun findExpiredProcessingJobs(heartbeatTimeoutBefore: Long) = emptyList<JobQueueItem>()
        override fun requeueOrphanedJob(queueId: Long) = false
        override fun markFailedMaxAttempts(queueId: Long, completedAt: Long, errorMessage: String?) = false
        override fun scheduleRetry(queueId: Long, retryAt: Long, errorMessage: String?) = false
        override fun markAsDeadLetter(queueId: Long, completedAt: Long, errorMessage: String?, diagnostic: String?) = false
        override fun markCompleted(queueId: Long, completedAt: Long) = Unit
        override fun markFailed(queueId: Long, completedAt: Long, errorMessage: String?) = false
    }
}
