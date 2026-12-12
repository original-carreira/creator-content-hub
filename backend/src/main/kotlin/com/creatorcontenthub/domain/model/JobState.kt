package com.creatorcontenthub.domain.model

import com.creatorcontenthub.domain.model.JobStage

data class JobState(
    val status: JobStatus,
    val stage: JobStage,
    val createdAt: Long,
    val startedAt: Long,
    val videoId: String? = null,
    val source: JobSource = JobSource.YOUTUBE,
    val finishedAt: Long? = null,

    val errorType: ErrorType? = null,
    val errorMessage: String? = null,
    val transcription: String? = null,
    val transcript: Transcript? = null,
    val transcriptionCompletedAt: Long? = null,
    val summary: String? = null,
    val summaryCompletedAt: Long? = null,
    val title: String? = null,
    val thumbnailUrl: String? = null,

    val transcriptionPath: String? = null,
    val summaryPath: String? = null,
    val audioPath: String? = null,
    val videoPath: String? = null
) {

    val completedWithoutAudio: Boolean get() =
        status == JobStatus.DONE && stage == JobStage.COMPLETED &&
            !videoPath.isNullOrBlank() && audioPath.isNullOrBlank() && transcript == null &&
            transcription == null && summary == null && transcriptionPath == null && summaryPath == null

    val completedWithoutSpeech: Boolean get() =
        status == JobStatus.DONE && stage == JobStage.COMPLETED && !audioPath.isNullOrBlank() &&
            transcript?.hasNoSpeech == true && transcription == null && summary == null &&
            transcriptionPath == null && summaryPath == null

    init {

        if (status == JobStatus.FAILED) {
            require(errorType != null) {
                "FAILED state must contain errorType"
            }
        }

        if (status == JobStatus.DONE) {
            require(errorType == null) {
                "DONE state cannot contain errorType"
            }
        }

        require(startedAt >= createdAt) {
            "startedAt must be >= createdAt"
        }

        if (finishedAt != null) {
            require(finishedAt >= startedAt) {
                "finishedAt must be >= startedAt"
            }
        }

        if (status.isFinal()) {
            require(finishedAt != null) {
                "Final states must contain finishedAt"
            }
        }

        if (!status.isFinal()) {
            require(finishedAt == null) {
                "Non-final states cannot contain finishedAt"
            }
        }

        // COMPLETED consistency
        if (stage == JobStage.COMPLETED) {

            require(status == JobStatus.DONE) {
                "COMPLETED stage requires DONE status"
            }

            if (!completedWithoutAudio && !completedWithoutSpeech) {
                require(!transcription.isNullOrBlank()) {
                    "COMPLETED stage requires transcription"
                }

                require(!summary.isNullOrBlank()) {
                    "COMPLETED stage requires summary"
                }

                require(!transcriptionPath.isNullOrBlank()) {
                    "COMPLETED stage requires transcriptionPath"
                }

                require(!summaryPath.isNullOrBlank()) {
                    "COMPLETED stage requires summaryPath"
                }
            }
        }

        // transcription timing
        if (transcription != null) {
            val completedAt = transcriptionCompletedAt

            require(completedAt != null) {
                "transcriptionCompletedAt must be present when transcription exists"
            }

            require(completedAt >= startedAt) {
                "transcriptionCompletedAt must be >= startedAt"
            }
        }

        if (transcription == null) {
            require(transcriptionCompletedAt == null) {
                "transcriptionCompletedAt cannot exist without transcription"
            }
        }

        // summary timing
        if (summary != null) {
            val completedAt = summaryCompletedAt

            require(completedAt != null) {
                "summaryCompletedAt must be present when summary exists"
            }

            require(completedAt >= startedAt) {
                "summaryCompletedAt must be >= startedAt"
            }

            if (finishedAt != null) {
                require(completedAt <= finishedAt) {
                    "summaryCompletedAt must be <= finishedAt"
                }
            }
        }

        if (summary == null) {
            require(summaryCompletedAt == null) {
                "summaryCompletedAt cannot exist without summary"
            }
        }

    }

    companion object {

        fun started(now: Long, videoId: String?): JobState {
            return JobState(
                status = JobStatus.PROCESSING,
                stage = JobStage.CREATED,
                createdAt = now,
                startedAt = now,
                videoId = videoId,
                finishedAt = null,
                errorType = null,
                errorMessage = null,
                transcription = null,
                transcriptionCompletedAt = null,
                summary = null,
                summaryCompletedAt = null,
                title = null,
                thumbnailUrl = null,
                transcriptionPath = null,
                summaryPath = null,
                audioPath = null
            )
        }
    }

    fun markDone(
        transcription: String,
        summary: String,
        finishedAt: Long
    ): JobState {
        return copy(
            status = JobStatus.DONE,
            transcription = transcription,
            transcriptionCompletedAt = finishedAt,
            summary = summary,
            summaryCompletedAt = finishedAt,
            finishedAt = finishedAt,
            errorType = null,
            errorMessage = null
        )
    }

    fun markFailed(
        errorType: ErrorType,
        errorMessage: String,
        finishedAt: Long
    ): JobState {
        return copy(
            status = JobStatus.FAILED,
            errorType = errorType,
            errorMessage = errorMessage,
            finishedAt = finishedAt,
            transcription = null,
            transcriptionCompletedAt = null,
            summary = null,
            summaryCompletedAt = null
        )
    }

    fun markCanceled(finishedAt: Long): JobState {
        return copy(
            status = JobStatus.CANCELED,
            finishedAt = finishedAt,
            errorType = null,
            errorMessage = "Canceled by user",
            transcription = null,
            transcriptionCompletedAt = null,
            summary = null,
            summaryCompletedAt = null
        )
    }
}
