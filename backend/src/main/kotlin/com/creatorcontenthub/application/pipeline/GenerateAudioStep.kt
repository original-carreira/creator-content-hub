package com.creatorcontenthub.application.pipeline

import com.creatorcontenthub.application.port.AudioGenerationPort
import com.creatorcontenthub.application.port.JobRepository
import com.creatorcontenthub.application.port.LocalMediaAudioTrackInspector
import com.creatorcontenthub.application.service.AssetRegistrationService
import com.creatorcontenthub.domain.model.AssetType
import com.creatorcontenthub.domain.model.JobStage
import com.creatorcontenthub.domain.model.JobState
import com.creatorcontenthub.domain.model.JobStatus

class GenerateAudioStep(
    private val audioGenerationPort: AudioGenerationPort,
    private val jobRepository: JobRepository,
    private val assetRegistrationService: AssetRegistrationService,
    private val localMediaAudioTrackInspector: LocalMediaAudioTrackInspector
) : PipelineStep {

    override val supportedStage = JobStage.DOWNLOADED

    override suspend fun execute(
        jobId: String,
        job: JobState
    ): JobState {

        // idempotência
        if (job.stage != JobStage.DOWNLOADED) {
            return job
        }

        val videoPath = requireNotNull(job.videoPath) {
            "videoPath is required for audio generation step"
        }

        if (!localMediaAudioTrackInspector.hasAudioTrack(java.io.File(videoPath))) {
            val completed = job.copy(
                status = JobStatus.DONE,
                stage = JobStage.COMPLETED,
                finishedAt = System.currentTimeMillis(),
                errorType = null,
                errorMessage = null
            )
            jobRepository.update(jobId, completed)
            return completed
        }

        val audioPath = audioGenerationPort.generateAudio(
            videoPath = videoPath,
            jobId = jobId
        )

        val updated = job.copy(
            stage = JobStage.AUDIO_GENERATED,
            audioPath = audioPath
        )

        assetRegistrationService.register(
            jobId = jobId,
            assetType = AssetType.AUDIO,
            storagePath = audioPath
        )
        jobRepository.update(jobId, updated)

        return updated
    }
}
