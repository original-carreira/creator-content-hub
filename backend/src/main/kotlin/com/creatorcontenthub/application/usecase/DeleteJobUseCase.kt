package com.creatorcontenthub.application.usecase

import com.creatorcontenthub.application.port.AssetRepository
import com.creatorcontenthub.application.port.JobDeletionCoordinator
import com.creatorcontenthub.domain.exception.JobCurrentlyProcessingException
import com.creatorcontenthub.infrastructure.storage.FileStorageService

class DeleteJobUseCase(
    private val deletionCoordinator: JobDeletionCoordinator,
    private val fileStorageService: FileStorageService,
    private val assetRepository: AssetRepository
) {
    fun execute(jobId: String, deleteFiles: Boolean = false) {
        var stagedFiles: com.creatorcontenthub.infrastructure.storage.StagedJobFileDeletion? = null
        try {
            deletionCoordinator.deleteIfIdle(jobId) {
                if (deleteFiles) {
                    val assetIds = assetRepository.findByJobId(jobId).map { it.assetId }
                    stagedFiles = fileStorageService.stageJobFilesForDeletion(jobId, assetIds)
                }
            }
        } catch (exception: JobCurrentlyProcessingException) {
            throw JobDeletionException(jobId, "active", exception)
        } catch (exception: Exception) {
            try {
                stagedFiles?.rollback()
            } catch (rollbackException: Exception) {
                exception.addSuppressed(rollbackException)
                throw JobDeletionException(jobId, "recovery", exception)
            }
            val phase = if (deleteFiles && stagedFiles == null) "files" else "database"
            throw JobDeletionException(jobId, phase, exception)
        }

        if (stagedFiles?.commit() == false) {
            // DB deletion committed; startup recovery will purge the manifest and staged payload.
            org.slf4j.LoggerFactory.getLogger(javaClass).warn(
                "event=job_file_deletion_cleanup_deferred jobId={}", jobId
            )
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
