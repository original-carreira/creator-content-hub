package com.creatorcontenthub.application.port

import com.creatorcontenthub.domain.exception.JobCurrentlyProcessingException

/** Performs an idle check, file staging callback, and DB deletion under row locks. */
interface JobDeletionCoordinator {
    @Throws(JobCurrentlyProcessingException::class)
    fun deleteIfIdle(jobId: String, stageFiles: () -> Unit)
}
