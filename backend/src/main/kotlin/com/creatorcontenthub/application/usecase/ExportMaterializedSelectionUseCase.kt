package com.creatorcontenthub.application.usecase

import com.creatorcontenthub.application.port.AssetRepository
import com.creatorcontenthub.application.port.AudioClipExportPort
import com.creatorcontenthub.application.port.JobRepository
import com.creatorcontenthub.application.port.VideoClipExportPort
import com.creatorcontenthub.domain.model.AssetType
import java.io.File

class ExportMaterializedSelectionUseCase(
    private val jobRepository: JobRepository,
    private val assetRepository: AssetRepository,
    private val videoClipExportPort: VideoClipExportPort,
    private val audioClipExportPort: AudioClipExportPort
) {

    suspend fun execute(
        jobId: String,
        assetId: String,
        startTime: Double,
        endTime: Double
    ): ExportedMaterializedSelection {

        if (
            !startTime.isFinite() ||
            !endTime.isFinite() ||
            startTime < 0.0 ||
            endTime <= startTime
        ) {
            throw InvalidVideoClipRangeException()
        }

        if (jobRepository.findById(jobId) == null) {
            throw ExportJobNotFoundException()
        }

        val asset =
            assetRepository.findById(assetId)
                ?: throw ExportVideoAssetNotFoundException()

        if (asset.jobId != jobId) {
            throw ExportVideoAssetNotFoundException()
        }

        if (asset.assetType != AssetType.VIDEO && asset.assetType != AssetType.AUDIO) {
            throw ExportAssetIsNotMediaException()
        }

        val sourceVideo = File(asset.storagePath)

        if (
            !sourceVideo.isFile ||
            !sourceVideo.canRead()
        ) {
            throw ExportVideoSourceUnavailableException()
        }

        return when (asset.assetType) {
            AssetType.VIDEO -> ExportedMaterializedSelection(
                file = videoClipExportPort.export(sourceVideo, startTime, endTime),
                assetType = AssetType.VIDEO
            )
            AssetType.AUDIO -> ExportedMaterializedSelection(
                file = audioClipExportPort.export(sourceVideo, startTime, endTime),
                assetType = AssetType.AUDIO
            )
            else -> throw ExportAssetIsNotMediaException()
        }
    }
}

data class ExportedMaterializedSelection(
    val file: File,
    val assetType: AssetType
)

class ExportJobNotFoundException : RuntimeException()

class ExportVideoAssetNotFoundException : RuntimeException()

class ExportAssetIsNotMediaException : RuntimeException()

class ExportVideoSourceUnavailableException : RuntimeException()

class InvalidVideoClipRangeException : RuntimeException()

class VideoClipOutsideSourceException : RuntimeException()

class VideoClipExportProcessingException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

class AudioClipOutsideSourceException : RuntimeException()

class AudioClipExportProcessingException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)
