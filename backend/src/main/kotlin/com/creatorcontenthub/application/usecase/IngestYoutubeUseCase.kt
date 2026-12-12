package com.creatorcontenthub.application.usecase

import com.creatorcontenthub.application.dto.IngestYoutubeRequest
import com.creatorcontenthub.application.dto.IngestYoutubeResponse
import com.creatorcontenthub.application.port.*
import com.creatorcontenthub.domain.exception.*
import com.creatorcontenthub.domain.model.*
import com.creatorcontenthub.infrastructure.exception.ProcessExecutionException
import com.creatorcontenthub.application.service.ExistingJobResolver
import com.creatorcontenthub.application.port.JobQueueRepository
import com.creatorcontenthub.domain.model.JobQueueItem
import com.creatorcontenthub.domain.model.QueueStatus
import com.creatorcontenthub.domain.util.YoutubeUrlUtils.extractVideoId
import com.creatorcontenthub.infrastructure.logging.StructuredLogger
import com.creatorcontenthub.infrastructure.metrics.IngestionMetrics
import com.creatorcontenthub.infrastructure.metrics.IngestionMicrometerMetrics
import com.creatorcontenthub.infrastructure.storage.FileStorageService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.postgresql.util.PSQLException
import java.io.File
import java.util.UUID

class JobSubmissionConflictException(message: String) : IllegalStateException(message)

class IngestYoutubeUseCase(
    private val videoIngestionPort: VideoIngestionPort,
    private val transcriptionPort: TranscriptionPort,
    private val summarizationPort: SummarizationPort,
    private val jobRepository: JobRepository,
    private val metrics: IngestionMetrics,
    private val micrometer: IngestionMicrometerMetrics,
    private val fileStorageService: FileStorageService,
    private val jobProcessor: com.creatorcontenthub.application.pipeline.JobProcessor,
    private val existingJobResolver: ExistingJobResolver,
    private val jobQueueRepository: JobQueueRepository,
) {

    private val logger = StructuredLogger.logger(javaClass)

    fun execute(request: IngestYoutubeRequest, requestId: String): IngestYoutubeResponse {

        require(request.url.isNotBlank()) { "URL must not be blank" }

        try {
            val now = System.currentTimeMillis()

            val videoId = extractVideoId(request.url)

            logger.info(
                "event=video_id_extracted requestId={} videoId={}",
                requestId,
                videoId
            )

            if (videoId == null) {

                logger.warn(
                    "event=invalid_youtube_url requestId={} url={}",
                    requestId,
                    request.url
                )

                throw IllegalArgumentException(
                    "Invalid YouTube URL"
                )
            }

            val existing = jobRepository.findWithIdByVideoId(videoId)
            if (existing != null) {
                resolveSubmission(existing.first, existing.second, now, requestId)?.let { return it }
            }

            val jobId = UUID.randomUUID().toString()
            val thumbnailUrl =
                "https://img.youtube.com/vi/$videoId/hqdefault.jpg"

            val initialJob = JobState.started(now, videoId).copy(
                videoId = videoId,
                thumbnailUrl = thumbnailUrl
            )

            try {
                jobRepository.create(jobId, initialJob)
            } catch (ex: PSQLException) {
                if (ex.sqlState != "23505") throw ex
                val concurrent = jobRepository.findWithIdByVideoId(videoId) ?: throw ex
                return resolveSubmission(concurrent.first, concurrent.second, now, requestId) ?: throw ex
            }

            StructuredLogger.log(
                logger,
                event = "job_created",
                jobId = jobId,
                requestId = requestId,
                status = "CREATED"
            )

            jobQueueRepository.enqueue(
                JobQueueItem(
                    jobId = jobId,
                    status = QueueStatus.PENDING,
                    createdAt = System.currentTimeMillis()
                )
            )
            metrics.incrementStarted()
            micrometer.incrementStarted()

            logger.info(
                "event=job_enqueued jobId={} stage={}",
                jobId,
                JobStage.CREATED
            )

            return IngestYoutubeResponse(
                jobId = jobId,
                status = "QUEUED",
                stage = JobStage.CREATED.name,
                reused = false,
                resumeAvailable = false
            )

        } catch (ex: Exception) {
            throw ex
        }
    }

    private fun resolveSubmission(
        jobId: String, observed: JobState, requestedAt: Long, requestId: String
    ): IngestYoutubeResponse? {
        val decision = existingJobResolver.resolve(observed)
        logger.info(
            "event=existing_job_detected requestId={} jobId={} videoId={} status={} stage={} decision={}",
            requestId, jobId, observed.videoId, observed.status, observed.stage, decision
        )
        if (decision == ExistingJobDecision.CREATE_NEW) return null

        // Only an explicit submission after this failure or cancellation can start another attempt.
        val finishedAt = observed.finishedAt
        val resumed = decision == ExistingJobDecision.ALLOW_RESUME && observed.stage.resumable &&
            finishedAt != null && finishedAt <= requestedAt &&
            jobQueueRepository.enqueueForResume(jobId, System.currentTimeMillis(), expectedJob = observed)

        val (current, queue) = jobRepository.findWithProgress(jobId)
            ?: throw JobSubmissionConflictException("O Job não está mais disponível. Envie a URL novamente.")
        if (current.status == JobStatus.CANCELED) {
            logger.info("event=job_resume_refused requestId={} jobId={} stage={}", requestId, jobId, current.stage)
            throw JobSubmissionConflictException(
                if (current.stage.resumable) "Job $jobId cancelado. Aguarde o encerramento e envie a URL novamente."
                else "Job $jobId cancelado sem etapa válida para retomada."
            )
        }
        if (current.status == JobStatus.PROCESSING &&
            queue?.queueStatus != "PENDING" && queue?.queueStatus != "PROCESSING") {
            throw JobSubmissionConflictException("Job $jobId sem execução confirmada na fila. Envie a URL novamente.")
        }
        if (resumed) {
            logger.info("event=job_resume_enqueued requestId={} jobId={} stage={} queueStatus={}",
                requestId, jobId, current.stage, queue?.queueStatus)
        }
        return IngestYoutubeResponse(
            jobId = jobId,
            status = if (resumed && current.status == JobStatus.PROCESSING) "QUEUED" else current.status.name,
            stage = current.stage.name,
            reused = true,
            resumeAvailable = current.status == JobStatus.FAILED && current.stage.resumable
        )
    }

    private fun checkCanceled(jobId: String, stage: String, requestId: String, jobStartTime: Long) {
        if (jobRepository.isCanceled(jobId)) {
            throw JobCanceledException()
        }
    }

    private fun validateAudioFile(path: String?): File {
        val file = File(path ?: throw RuntimeException("Audio path is null"))

        repeat(5) {
            if (file.exists() && file.length() > 0) return file
            Thread.sleep(300)
        }

        throw RuntimeException("Invalid audio file")
    }

    private fun prepareTextForSummarization(text: String): String {
        val maxChars = 100_000
        if (text.length <= maxChars) return text
        val cut = text.take(maxChars)
        val lastSpace = cut.lastIndexOf(' ')
        return if (lastSpace > 0) cut.substring(0, lastSpace) else cut
    }

    private fun recordStepSuccess(stage: String, jobId: String, requestId: String, duration: Long) {
        StructuredLogger.log(
            logger = logger,
            event = "stage_end",
            jobId = jobId,
            requestId = requestId,
            status = "SUCCESS",
            durationMs = duration,
            extra = mapOf("stage" to stage)
        )
    }

    private fun logStageStart(stage: String, jobId: String, requestId: String) {
        StructuredLogger.log(
            logger = logger,
            event = "stage_start",
            jobId = jobId,
            requestId = requestId,
            status = "RUNNING",
            extra = mapOf("stage" to stage)
        )
    }

    private fun unwrap(e: Throwable): Throwable {
        var current = e
        while (current.cause != null) current = current.cause!!
        return current
    }

    private fun extractExitCode(e: Throwable): Int? {
        return if (e is ProcessExecutionException) e.exitCode else null
    }
}
