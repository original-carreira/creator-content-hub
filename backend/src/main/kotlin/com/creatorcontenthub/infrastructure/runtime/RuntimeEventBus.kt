package com.creatorcontenthub.infrastructure.runtime

import com.creatorcontenthub.application.dto.JobProgress

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter

class RuntimeEventBus {

    private val events = MutableSharedFlow<RuntimeEvent>(
        replay = 50,
        extraBufferCapacity = 256
    )

    fun publish(event: RuntimeEvent) {
        events.tryEmit(event)
    }

    fun progress(jobId: String, stage: String, queue: JobProgress?): JobProgress? {
        val start = queue?.attemptStartedAt ?: return queue
        if (queue.queueStatus != "PROCESSING") return queue
        // Never look past a failed attempt or a stage boundary for an older percentage.
        val latest = events.replayCache.lastOrNull { it.jobId == jobId } ?: return queue
        if (latest.timestamp < start) return queue
        val compatible = when (latest.event) {
            "stage_started", "job_failed" -> latest.stage == stage && latest.status == "PROCESSING"
            "download_progress" -> stage == "CREATED" && latest.stage == "DOWNLOADING" &&
                latest.progress != null && latest.progress in 0.0..100.0
            else -> false
        }
        return if (compatible) queue.copy(activity = latest) else queue
    }

    fun subscribe(jobId: String): Flow<RuntimeEvent> {
        return events
            .asSharedFlow()
            .filter { it.jobId == jobId }
    }
}
