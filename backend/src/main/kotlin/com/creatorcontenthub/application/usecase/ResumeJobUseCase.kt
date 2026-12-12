package com.creatorcontenthub.application.usecase

import com.creatorcontenthub.application.dto.ResumeJobResponse
import com.creatorcontenthub.application.port.JobQueueRepository
import com.creatorcontenthub.application.port.JobRepository
import com.creatorcontenthub.domain.model.JobStage
import com.creatorcontenthub.domain.model.JobStatus

class ResumeJobUseCase(
    private val repository: JobRepository,
    private val queueRepository: JobQueueRepository
) {

    suspend fun execute(jobId: String): ResumeJobResponse {

        val job = repository.findById(jobId)
            ?: throw IllegalArgumentException("Job not found")

        // COMPLETED = NO-OP
        if (job.stage == JobStage.COMPLETED || job.status == JobStatus.DONE) {

            return ResumeJobResponse(
                jobId = jobId,
                status = job.status.name,
                stage = job.stage.name,
                resumed = false,
                message = "already completed"
            )
        }

        if (!job.stage.resumable) {

            return ResumeJobResponse(
                jobId = jobId,
                status = job.status.name,
                stage = job.stage.name,
                resumed = false,
                message = "unknown job stage"
            )
        }

        val enqueued = queueRepository.enqueueForResume(jobId, System.currentTimeMillis(), expectedJob = job)
        val current = repository.findById(jobId)
            ?: throw IllegalArgumentException("Job not found")

        if (current.stage == JobStage.COMPLETED || current.status == JobStatus.DONE) {
            return ResumeJobResponse(
                jobId = jobId,
                status = current.status.name,
                stage = current.stage.name,
                resumed = false,
                message = "already completed"
            )
        }
        if (!current.stage.resumable) {
            return ResumeJobResponse(
                jobId = jobId,
                status = current.status.name,
                stage = current.stage.name,
                resumed = false,
                message = "unknown job stage"
            )
        }

        val message = when (current.stage) {

            JobStage.CREATED ->
                "resumed successfully"

            JobStage.DOWNLOADED ->
                "resumed from audio generation stage"

            JobStage.AUDIO_GENERATED ->
                "resumed from transcription stage"

            JobStage.TRANSCRIBED ->
                "resumed from summary stage"

            JobStage.SUMMARIZED ->
                "resumed successfully"

            else ->
                "resumed successfully"
        }

        return ResumeJobResponse(
            jobId = jobId,
            status = current.status.name,
            stage = current.stage.name,
            resumed = enqueued,
            message = if (enqueued) message else "resume already queued or processing"
        )
    }
}
