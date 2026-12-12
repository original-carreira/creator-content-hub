package com.creatorcontenthub.application.dto

import kotlinx.serialization.Serializable

@Serializable
data class JobResponse(
    val status: String,
    val createdAt: Long,
    val startedAt: Long,
    val finishedAt: Long?,
    val transcription: String?,
    val summary: String?,
    val title: String? = null,
    val thumbnailUrl: String? = null,
    val audioAvailable: Boolean = false,
    val videoAvailable: Boolean = false,
    val videoWithoutAudio: Boolean = false,
    val id: String? = null,
    val stage: String? = null,
    val withoutSpeech: Boolean = false,
    val runtime: JobProgress? = null
)
