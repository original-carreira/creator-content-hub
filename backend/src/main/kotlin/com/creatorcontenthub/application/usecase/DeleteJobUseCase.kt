package com.creatorcontenthub.application.usecase

import com.creatorcontenthub.application.port.JobRepository
import com.creatorcontenthub.application.port.AssetRepository
import com.creatorcontenthub.infrastructure.storage.FileStorageService

class DeleteJobUseCase(
    private val repository: JobRepository,
    private val fileStorageService: FileStorageService,
    private val assetRepository: AssetRepository
) {
    fun execute(jobId: String, deleteFiles: Boolean = false) {
        if (deleteFiles) {
            try {
                val assetIds = assetRepository.findByJobId(jobId).map { it.assetId }
                fileStorageService.deleteJobFiles(jobId, assetIds)
            } catch (exception: Exception) {
                throw JobDeletionException(jobId, "files", exception)
            }
        }
        try {
            repository.delete(jobId)
        } catch (exception: Exception) {
            throw JobDeletionException(jobId, "database", exception)
        }
    }
}

open class JobDeletionException(val jobId: String, val failedPhase: String, cause: Throwable) :
    RuntimeException("Job $jobId: $failedPhase deletion failed", cause)

class BatchJobDeletionException(
    val completedJobs: Int,
    jobId: String,
    failedPhase: String,
    cause: Throwable
) : JobDeletionException(jobId, failedPhase, cause)
