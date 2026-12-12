package com.creatorcontenthub.application.pipeline

import com.creatorcontenthub.application.dto.TranscriptionResult
import com.creatorcontenthub.application.port.JobRepository
import com.creatorcontenthub.application.port.TranscriptionPort
import com.creatorcontenthub.application.service.AssetRegistrationService
import com.creatorcontenthub.domain.model.AssetType
import com.creatorcontenthub.domain.model.JobStage
import com.creatorcontenthub.domain.model.JobStatus
import com.creatorcontenthub.domain.model.JobState
import com.creatorcontenthub.domain.model.Transcript
import com.creatorcontenthub.infrastructure.storage.FileStorageService

class TranscriptionStep(
    private val transcriptionPort: TranscriptionPort,
    private val jobRepository: JobRepository,
    private val fileStorageService: FileStorageService,
    private val assetRegistrationService: AssetRegistrationService
) : PipelineStep {

    override val supportedStage = JobStage.AUDIO_GENERATED

    override suspend fun execute(
        jobId: String,
        job: JobState
    ): JobState {

        // idempotência
        if (job.stage != JobStage.AUDIO_GENERATED) {
            return job
        }

        val audioPath = requireNotNull(job.audioPath) {
            "audioPath is required for transcription step"
        }

        val result: TranscriptionResult =
            transcriptionPort.transcribe(audioPath, jobId)

        val now = System.currentTimeMillis()
        if (result.transcript?.hasNoSpeech == true && result.text.isBlank()) {
            val completed = job.copy(
                status = JobStatus.DONE, stage = JobStage.COMPLETED, finishedAt = now,
                transcript = result.transcript, transcription = null, transcriptionPath = null,
                transcriptionCompletedAt = null, summary = null, summaryPath = null, summaryCompletedAt = null,
                errorType = null, errorMessage = null
            )
            jobRepository.update(jobId, completed)
            return completed
        }
        check(result.text.isNotBlank()) { "No evidence of a valid transcription" }

        val transcript =
            result.transcript
                ?: Transcript(
                    text = result.text,
                    segments = emptyList()
                )

        check(transcript.text.isNotBlank()) { "Structured transcription is empty" }
        val transcriptionPath = fileStorageService.saveTranscription(
            jobId = jobId,
            content = transcript.text
        )

        val updated = job.copy(
            stage = JobStage.TRANSCRIBED,
            transcription = transcript.text,
            transcript = transcript,
            transcriptionPath = transcriptionPath,
            transcriptionCompletedAt = now
        )

        assetRegistrationService.register(
            jobId = jobId,
            assetType = AssetType.TRANSCRIPT,
            storagePath = transcriptionPath
        )
        jobRepository.update(jobId, updated)

        return updated
    }
}
