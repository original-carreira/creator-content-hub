package com.creatorcontenthub.application.usecase

import com.creatorcontenthub.application.dto.ResumeJobResponse
import com.creatorcontenthub.application.port.JobQueueRepository
import com.creatorcontenthub.application.port.JobRepository
import com.creatorcontenthub.domain.model.JobStage

class ResumeJobUseCase(
    private val repository: JobRepository,
    private val queueRepository: JobQueueRepository
) {

    suspend fun execute(jobId: String): ResumeJobResponse {

        val job = repository.findById(jobId)
            ?: throw IllegalArgumentException("Job not found")

        // COMPLETED = NO-OP
        if (job.stage == JobStage.COMPLETED) {

            return ResumeJobResponse(
                jobId = jobId,
                status = job.status.name,
                stage = job.stage.name,
                resumed = false,
                message = "already completed"
            )
        }

        // UNKNOWN = inválido
        if (job.stage == JobStage.UNKNOWN) {

            return ResumeJobResponse(
                jobId = jobId,
                status = job.status.name,
                stage = job.stage.name,
                resumed = false,
                message = "unknown job stage"
            )
        }

        val enqueued = queueRepository.enqueueForResume(jobId, System.currentTimeMillis())
        val current = repository.findById(jobId)
            ?: throw IllegalArgumentException("Job not found")

        if (current.stage == JobStage.COMPLETED) {
            return ResumeJobResponse(
                jobId = jobId,
                status = current.status.name,
                stage = current.stage.name,
                resumed = false,
                message = "already completed"
            )
        }
        if (current.stage == JobStage.UNKNOWN) {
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
                "resumed from transcription stage"

            JobStage.TRANSCRIBED ->
                "resumed from summary stage"

            JobStage.SUMMARIZED ->
                "resumed successfully"

            JobStage.FAILED ->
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
