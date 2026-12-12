package com.creatorcontenthub.application.pipeline

import com.creatorcontenthub.application.dto.SummarizationResult
import com.creatorcontenthub.application.port.JobRepository
import com.creatorcontenthub.application.port.SummarizationPort
import com.creatorcontenthub.application.service.AssetRegistrationService
import com.creatorcontenthub.domain.model.AssetType
import com.creatorcontenthub.domain.model.JobStage
import com.creatorcontenthub.domain.model.JobState
import com.creatorcontenthub.domain.model.JobStatus
import com.creatorcontenthub.infrastructure.storage.FileStorageService

class SummaryStep(
    private val summarizationPort: SummarizationPort,
    private val jobRepository: JobRepository,
    private val fileStorageService: FileStorageService,
    private val assetRegistrationService: AssetRegistrationService
) : PipelineStep {

    override val supportedStage = JobStage.TRANSCRIBED

    override suspend fun execute(
        jobId: String,
        job: JobState
    ): JobState {

        // idempotência
        if (job.stage != JobStage.TRANSCRIBED) {
            return job
        }

        val transcription = requireNotNull(job.transcription) {
            "transcription is required for summary step"
        }

        check(transcription.isNotBlank()) { "Cannot summarize an empty transcription" }
        val result: SummarizationResult =
            summarizationPort.summarize(transcription)
        check(result.summary.isNotBlank()) { "Summarization returned an empty result" }

        val now = System.currentTimeMillis()

        val summaryPath = fileStorageService.saveSummary(
            jobId = jobId,
            content = result.summary
        )

        val updated = job.copy(
            status = JobStatus.PROCESSING,
            stage = JobStage.SUMMARIZED,
            summary = result.summary,
            summaryPath = summaryPath,
            summaryCompletedAt = now
        )

        assetRegistrationService.register(
            jobId = jobId,
            assetType = AssetType.SUMMARY,
            storagePath = summaryPath
        )
        jobRepository.update(jobId, updated)

        return updated
    }
}
