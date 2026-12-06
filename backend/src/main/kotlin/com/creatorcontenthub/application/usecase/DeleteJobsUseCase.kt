package com.creatorcontenthub.application.usecase

import com.creatorcontenthub.application.port.AssetRepository
import com.creatorcontenthub.application.port.JobDeletionCoordinator
import com.creatorcontenthub.infrastructure.storage.FileStorageService

class DeleteJobsUseCase(
    private val deletionCoordinator: JobDeletionCoordinator,
    private val fileStorageService: FileStorageService,
    private val assetRepository: AssetRepository
) {
    fun execute(jobIds: List<String>, deleteFiles: Boolean = false) {
        var completed = 0
        jobIds.forEach { jobId ->
            try {
                DeleteJobUseCase(deletionCoordinator, fileStorageService, assetRepository).execute(jobId, deleteFiles)
                completed++
            } catch (exception: JobDeletionException) {
                throw BatchJobDeletionException(completed, exception.jobId, exception.failedPhase, exception)
            }
        }
    }
}
