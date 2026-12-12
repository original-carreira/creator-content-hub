package com.creatorcontenthub.application.dto

import com.creatorcontenthub.infrastructure.runtime.RuntimeEvent
import kotlinx.serialization.Serializable

@Serializable
data class JobProgress(
    val queueStatus: String,
    val queuedAt: Long,
    val attemptStartedAt: Long?,
    val retryAt: Long?,
    val activity: RuntimeEvent? = null
)
