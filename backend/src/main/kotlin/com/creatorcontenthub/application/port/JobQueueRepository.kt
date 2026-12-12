package com.creatorcontenthub.application.port

import com.creatorcontenthub.domain.model.JobQueueItem
import com.creatorcontenthub.domain.model.JobState

interface JobQueueRepository {

    fun tryAcquireGlobalExecutionLock(): AutoCloseable?

    fun enqueue(item: JobQueueItem)

    fun enqueueForResume(jobId: String, createdAt: Long): Boolean

    // Never drop an attempt precondition on a repository that cannot check it atomically.
    fun enqueueForResume(jobId: String, createdAt: Long, expectedJob: JobState?): Boolean =
        expectedJob == null && enqueueForResume(jobId, createdAt)

    fun claimNextPending(
        workerId: String,
        startedAt: Long
    ): JobQueueItem?

    fun updateHeartbeat(
        queueId: Long,
        workerId: String,
        heartbeatAt: Long
    ): Boolean

    fun findExpiredProcessingJobs(
        heartbeatTimeoutBefore: Long
    ): List<JobQueueItem>

    fun requeueOrphanedJob(
        queueId: Long
    ): Boolean

    fun markFailedMaxAttempts(
        queueId: Long,
        completedAt: Long,
        errorMessage: String?
    ): Boolean

    fun scheduleRetry(
        queueId: Long,
        retryAt: Long,
        errorMessage: String?
    ): Boolean

    fun markAsDeadLetter(
        queueId: Long,
        completedAt: Long,
        errorMessage: String?,
        diagnostic: String? = errorMessage
    ): Boolean

    fun markCompleted(queueId: Long, completedAt: Long)

    fun markFailed(
        queueId: Long,
        completedAt: Long,
        errorMessage: String?
    ): Boolean

}
