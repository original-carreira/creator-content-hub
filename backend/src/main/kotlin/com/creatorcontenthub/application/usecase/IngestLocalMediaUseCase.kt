package com.creatorcontenthub.application.usecase

import com.creatorcontenthub.application.dto.IngestYoutubeResponse
import com.creatorcontenthub.application.port.AssetRepository
import com.creatorcontenthub.application.port.JobQueueRepository
import com.creatorcontenthub.application.port.JobRepository
import com.creatorcontenthub.application.service.AssetRegistrationService
import com.creatorcontenthub.domain.model.*
import com.creatorcontenthub.infrastructure.storage.FileStorageService
import com.creatorcontenthub.infrastructure.adapter.FFmpegThumbnailGenerator
import com.creatorcontenthub.infrastructure.adapter.FFprobeLocalMediaInspector
import java.io.InputStream
import java.io.File
import java.util.UUID
import org.slf4j.LoggerFactory
import com.creatorcontenthub.infrastructure.metrics.IngestionMetrics
import com.creatorcontenthub.infrastructure.metrics.IngestionMicrometerMetrics

class IngestLocalMediaUseCase(
    private val jobs: JobRepository,
    private val queue: JobQueueRepository,
    private val storage: FileStorageService,
    private val assets: AssetRegistrationService,
    private val assetRepository: AssetRepository,
    private val thumbnailGenerator: FFmpegThumbnailGenerator,
    private val mediaInspector: FFprobeLocalMediaInspector,
    private val metrics: IngestionMetrics = IngestionMetrics(),
    private val micrometer: IngestionMicrometerMetrics = IngestionMicrometerMetrics()
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun execute(input: InputStream, fileName: String): IngestYoutubeResponse {
        val jobId = UUID.randomUUID().toString()
        var persisted = false
        var assetId: String? = null
        val startedAt = System.currentTimeMillis()
        var queued = false
        try {
            val path = storage.saveUploadedMedia(jobId, input, fileName)
            val mediaInfo = mediaInspector.inspect(File(path))
            logger.info(
                "event=local_media_identified jobId={} container={} containerDescription={} containerBrands={} videoCodecs={} audioCodecs={} audioSampleDecodable={}",
                jobId,
                mediaInfo.container,
                mediaInfo.containerDescription,
                mediaInfo.containerBrands,
                mediaInfo.videoCodecs,
                mediaInfo.audioCodecs,
                mediaInfo.audioDecodeSamplePassed
            )
            val assetType =
                if (mediaInfo.hasVisualVideo) AssetType.VIDEO else AssetType.AUDIO
            val thumbnailUrl =
                if (mediaInfo.hasVisualVideo && thumbnailGenerator.generate(path, jobId)) {
                    "/jobs/$jobId/thumbnail"
                } else {
                    null
                }
            val now = System.currentTimeMillis()
            val job = JobState.started(now, null).copy(
                source = JobSource.LOCAL,
                stage = JobStage.DOWNLOADED,
                title = fileName,
                videoPath = path,
                thumbnailUrl = thumbnailUrl
            )
            jobs.create(jobId, job)
            persisted = true
            assetId = assets.register(jobId, assetType, path).assetId
            queue.enqueue(
                JobQueueItem(
                    jobId = jobId,
                    status = QueueStatus.PENDING,
                    createdAt = System.currentTimeMillis()
                )
            )
            queued = true
            metrics.incrementStarted()
            micrometer.incrementStarted()
            return IngestYoutubeResponse(jobId, "QUEUED", JobStage.DOWNLOADED.name)
        } catch (ex: Exception) {
            assetId?.let { runCatching { assetRepository.delete(it) } }
            if (persisted) runCatching { jobs.delete(jobId) }
            runCatching { storage.deleteJobFiles(jobId) }
            throw ex
        } finally {
            micrometer.recordLocalIngestion(
                if (queued) "queued" else "failed",
                System.currentTimeMillis() - startedAt
            )
        }
    }
}
