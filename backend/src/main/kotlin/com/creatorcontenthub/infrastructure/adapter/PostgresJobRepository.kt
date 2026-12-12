package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.application.port.JobRepository
import com.creatorcontenthub.application.dto.JobProgress
import com.creatorcontenthub.application.port.JobDeletionCoordinator
import com.creatorcontenthub.domain.exception.JobCanceledException
import com.creatorcontenthub.domain.exception.JobCurrentlyProcessingException
import com.creatorcontenthub.domain.model.ErrorType
import com.creatorcontenthub.domain.model.JobStage
import com.creatorcontenthub.domain.model.JobState
import com.creatorcontenthub.domain.model.JobStatus
import com.creatorcontenthub.domain.model.JobSource
import com.creatorcontenthub.domain.model.Transcript
import org.slf4j.LoggerFactory
import java.sql.Types
import javax.sql.DataSource
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.decodeFromString

class PostgresJobRepository(
    private val dataSource: DataSource
) : JobRepository, JobDeletionCoordinator {
    private val logger = LoggerFactory.getLogger(PostgresJobRepository::class.java)

    private val json = Json

    override fun create(jobId: String, job: JobState) {

        // WRITE GUARD
        if (job.status.isFinal() && job.finishedAt == null) {
            logger.warn("event=write_guard_violation jobId={} status={}", jobId, job.status)
            throw IllegalStateException("Invalid state: final status without finishedAt")
        }

        val transcriptJson =
            job.transcript?.let {
                json.encodeToString(it)
            }

        val sql = """
            INSERT INTO jobs (
                job_id,
                status,
                stage,
                created_at,
                started_at,
                finished_at,
                video_id,
                source,
                title,
                transcription,
                transcript_json,
                transcription_completed_at,
                summary,
                summary_completed_at,
                transcription_path,
                summary_path,
                audio_path,
                video_path,
                thumbnail_url,
                error_type,
                error_message
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()

        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, jobId)
                stmt.setString(2, job.status.name)
                stmt.setString(3, job.stage.name)
                stmt.setLong(4, job.createdAt)
                stmt.setLong(5, job.startedAt)

                stmt.setLongOrNull(6, job.finishedAt)
                stmt.setString(7, job.videoId)
                stmt.setString(8, job.source.name)
                stmt.setString(9, job.title)

                stmt.setString(10, job.transcription)
                stmt.setString(11, transcriptJson)

                stmt.setLongOrNull(12, job.transcriptionCompletedAt)
                stmt.setString(13, job.summary)
                stmt.setLongOrNull(14, job.summaryCompletedAt)

                stmt.setString(15, job.transcriptionPath)
                stmt.setString(16, job.summaryPath)
                stmt.setString(17, job.audioPath)

                stmt.setString(18, job.videoPath)
                stmt.setString(19, job.thumbnailUrl)

                stmt.setString(20, job.errorType?.name)
                stmt.setString(21, job.errorMessage)

                stmt.executeUpdate()
            }
        }
    }

    override fun update(jobId: String, job: JobState) {

        // WRITE GUARD
        if (job.status.isFinal() && job.finishedAt == null) {
            logger.warn("event=write_guard_violation jobId={} status={}", jobId, job.status)
            throw IllegalStateException("Invalid state: final status without finishedAt")
        }

        val transcriptJson =
            job.transcript?.let {
                json.encodeToString(it)
            }

        val sql = """
            UPDATE jobs SET
                status = ?,
                stage = ?,
                video_id = ?,
                source = ?,
                finished_at = ?,
                transcription = ?,
                transcript_json = ?,
                transcription_completed_at = ?,
                summary = ?,
                summary_completed_at = ?,
                error_type = ?,
                error_message = ?,
                title = ?,
                thumbnail_url = ?,
                transcription_path = ?,
                summary_path = ?,
                audio_path = ?,
                video_path = ?
            WHERE job_id = ? AND status <> 'CANCELED'
        """.trimIndent()

        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, job.status.name)
                stmt.setString(2, job.stage.name)
                stmt.setString(3, job.videoId)
                stmt.setString(4, job.source.name)
                stmt.setLongOrNull(5, job.finishedAt)
                stmt.setString(6, job.transcription)
                stmt.setString(7, transcriptJson)
                stmt.setLongOrNull(8, job.transcriptionCompletedAt)
                stmt.setString(9, job.summary)
                stmt.setLongOrNull(10, job.summaryCompletedAt)
                stmt.setString(11, job.errorType?.name)
                stmt.setString(12, job.errorMessage)
                stmt.setString(13, job.title)

                stmt.setString(14, job.thumbnailUrl)

                stmt.setString(15, job.transcriptionPath)
                stmt.setString(16, job.summaryPath)
                stmt.setString(17, job.audioPath)
                stmt.setString(18, job.videoPath)

                stmt.setString(19, jobId)

                if (stmt.executeUpdate() == 0) {
                    val canceled = conn.prepareStatement("SELECT status FROM jobs WHERE job_id=?").use { lookup ->
                        lookup.setString(1, jobId)
                        lookup.executeQuery().use { it.next() && it.getString(1) == "CANCELED" }
                    }
                    if (canceled) throw JobCanceledException()
                    throw IllegalStateException("Job no longer available: $jobId")
                }
            }
        }
    }

    override fun delete(jobId: String) {
        deleteIfIdle(jobId) {}
    }

    override fun deleteIfIdle(jobId: String, stageFiles: () -> Unit) {
        dataSource.connection.use { conn ->
            val previousAutoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                conn.prepareStatement("SELECT job_id FROM jobs WHERE job_id = ? FOR UPDATE").use { stmt ->
                    stmt.setString(1, jobId)
                    stmt.executeQuery().use { it.next() }
                }
                val hasProcessingQueueItem = conn.prepareStatement(
                    "SELECT status FROM job_queue WHERE job_id = ? ORDER BY id FOR UPDATE"
                ).use { stmt ->
                    stmt.setString(1, jobId)
                    stmt.executeQuery().use { rs ->
                        var processing = false
                        while (rs.next()) if (rs.getString("status") == "PROCESSING") processing = true
                        processing
                    }
                }
                if (hasProcessingQueueItem) throw JobCurrentlyProcessingException(jobId)

                // The queue rows remain locked while local files are staged and records are deleted.
                stageFiles()
                conn.prepareStatement("DELETE FROM assets WHERE job_id = ?").use { stmt ->
                    stmt.setString(1, jobId)
                    stmt.executeUpdate()
                }
                conn.prepareStatement("DELETE FROM dead_letter_queue WHERE job_id = ?").use { stmt ->
                    stmt.setString(1, jobId)
                    stmt.executeUpdate()
                }
                conn.prepareStatement("DELETE FROM job_queue WHERE job_id = ?").use { stmt ->
                    stmt.setString(1, jobId)
                    stmt.executeUpdate()
                }
                conn.prepareStatement("DELETE FROM jobs WHERE job_id = ?").use { stmt ->
                    stmt.setString(1, jobId)
                    stmt.executeUpdate()
                }
                conn.commit()
            } catch (exception: Exception) {
                conn.rollback()
                throw exception
            } finally {
                conn.autoCommit = previousAutoCommit
            }
        }
    }

    override fun findById(jobId: String): JobState? = readJob(jobId, false)?.first

    override fun findWithProgress(jobId: String) = readJob(jobId, true)

    private fun readJob(jobId: String, withProgress: Boolean): Pair<JobState, JobProgress?>? {
        val join = if (withProgress) JOB_PROGRESS_JOIN else ""
        val sql = "SELECT * FROM jobs $join WHERE job_id = ?"

        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, jobId)

                stmt.executeQuery().use { rs ->
                    if (!rs.next()) return null

                    val createdAt = rs.getLong("created_at")
                    val startedAt = rs.getLong("started_at")

                    val finishedAtDb = (rs.getObject("finished_at") as? Number)?.toLong()
                    val transcriptionCompletedAtDb = (rs.getObject("transcription_completed_at") as? Number)?.toLong()
                    val summaryCompletedAtDb = (rs.getObject("summary_completed_at") as? Number)?.toLong()

                    val status = runCatching {
                        JobStatus.valueOf(rs.getString("status"))
                    }.getOrElse {
                        JobStatus.FAILED
                    }

                    // Regra de Correção Original mantida
                    var safeFinishedAt = finishedAtDb

                    if (status.isFinal() && safeFinishedAt == null) {
                        logger.warn("event=invalid_persisted_state jobId={} status={}", jobId, status)

                        // fallback seguro (legado)
                        safeFinishedAt = createdAt
                    }

                    val transcriptJson = rs.getString("transcript_json")

                    val transcript =
                        transcriptJson
                            ?.takeIf { it.isNotBlank() }
                            ?.let {
                                json.decodeFromString<Transcript>(it)
                            }

                    val safeTranscription = rs.transcriptionText(status, transcript)

                    val safeTranscriptionCompletedAt =
                        if (!safeTranscription.isNullOrBlank())
                            transcriptionCompletedAtDb ?: createdAt
                        else
                            null

                    val summaryDb = rs.getString("summary")
                    val safeSummaryCompletedAt =
                        if (!summaryDb.isNullOrBlank())
                            summaryCompletedAtDb ?: createdAt
                        else
                            null

                    val rawErrorType = rs.getString("error_type")
                    val safeErrorType =
                        if (status == JobStatus.FAILED) {
                            rawErrorType?.let {
                                runCatching { ErrorType.valueOf(it) }.getOrNull()
                            } ?: ErrorType.UNKNOWN
                        } else null

                    val errorMessage = rs.getString("error_message")

                    val state = JobState(
                        status = status,
                        stage = runCatching {
                            JobStage.valueOf(rs.getString("stage"))
                        }.getOrElse {
                            JobStage.UNKNOWN
                        },
                        createdAt = createdAt,
                        startedAt = startedAt,
                        videoId = rs.getString("video_id"),
                        source = runCatching { JobSource.valueOf(rs.getString("source")) }.getOrDefault(JobSource.YOUTUBE),
                        finishedAt = safeFinishedAt,
                        transcription = safeTranscription,
                        transcript = transcript,
                        transcriptionCompletedAt = safeTranscriptionCompletedAt,
                        summary = summaryDb,
                        summaryCompletedAt = safeSummaryCompletedAt,
                        errorType = safeErrorType,
                        errorMessage = errorMessage,
                        title = rs.getString("title"),
                        thumbnailUrl = rs.getString("thumbnail_url")?.takeIf { it.isNotBlank() },
                        transcriptionPath = rs.getString("transcription_path")?.takeIf { it.isNotBlank() },
                        summaryPath = rs.getString("summary_path")?.takeIf { it.isNotBlank() },
                        audioPath = rs.getString("audio_path")?.takeIf { it.isNotBlank() },
                        videoPath = rs.getString("video_path")?.takeIf { it.isNotBlank() }
                    )
                    return state to if (withProgress) rs.jobProgress() else null
                }
            }
        }
    }

    @Deprecated("Use update(job) com JobState consistente")
    override fun updateStatus(jobId: String, status: JobStatus) {

        // WRITE GUARD (versão adaptada)
        if (status.isFinal()) {
            // Aqui não temos job.finishedAt explícito, mas garantimos que será setado
            // então não bloqueamos, apenas seguimos
        }

        val sql = """
        UPDATE jobs 
        SET status = ?, finished_at = ?
        WHERE job_id = ?
    """

        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { stmt ->

                stmt.setString(1, status.name)

                if (status.isFinal()) {
                    stmt.setLong(2, System.currentTimeMillis())
                } else {
                    stmt.setNull(2, java.sql.Types.BIGINT)
                }

                stmt.setString(3, jobId)

                stmt.executeUpdate()
            }
        }
    }

    override fun isCanceled(jobId: String): Boolean {
        val sql = "SELECT status FROM jobs WHERE job_id = ?"

        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, jobId)

                stmt.executeQuery().use { rs ->
                    if (!rs.next()) return false
                    return rs.getString("status") == "CANCELED"
                }
            }
        }
    }

    override fun markCanceledIfNotFinal(jobId: String): Boolean {

        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                val now = System.currentTimeMillis()
                val changed = conn.prepareStatement(
                    "UPDATE jobs SET status='CANCELED', finished_at=? WHERE job_id=? AND status='PROCESSING'"
                ).use { stmt ->
                    stmt.setLong(1, now)
                    stmt.setString(2, jobId)
                    stmt.executeUpdate() == 1
                }
                if (changed) conn.prepareStatement(
                    """UPDATE job_queue SET status='COMPLETED', completed_at=?, retry_at=NULL,
                       last_heartbeat_at=NULL, claimed_by=NULL WHERE job_id=? AND status='PENDING'"""
                ).use { stmt ->
                    stmt.setLong(1, now)
                    stmt.setString(2, jobId)
                    stmt.executeUpdate()
                }
                conn.commit()
                return changed
            } catch (ex: Exception) {
                conn.rollback()
                throw ex
            }
        }
    }

    private fun java.sql.ResultSet.transcriptionText(status: JobStatus, transcript: Transcript?): String? {
        val text = getString("transcription")
        if (status != JobStatus.DONE || !text.isNullOrBlank()) return text
        val silentVideo = !getString("video_path").isNullOrBlank() &&
            getString("audio_path").isNullOrBlank()
        return if (silentVideo || transcript?.hasNoSpeech == true) null else "[transcription missing]"
    }

    private fun java.sql.PreparedStatement.setLongOrNull(index: Int, value: Long?) {
        if (value != null) this.setLong(index, value)
        else this.setNull(index, Types.BIGINT)
    }

    override fun findByVideoId(videoId: String): JobState? {
        val sql = "SELECT * FROM jobs WHERE video_id = ? LIMIT 1"

        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, videoId)

                stmt.executeQuery().use { rs ->
                    if (!rs.next()) return null

                    val createdAt = rs.getLong("created_at")
                    val startedAt = rs.getLong("started_at")

                    val finishedAtDb = (rs.getObject("finished_at") as? Number)?.toLong()
                    val transcriptionCompletedAtDb = (rs.getObject("transcription_completed_at") as? Number)?.toLong()
                    val summaryCompletedAtDb = (rs.getObject("summary_completed_at") as? Number)?.toLong()

                    val status = runCatching {
                        JobStatus.valueOf(rs.getString("status"))
                    }.getOrElse {
                        JobStatus.FAILED
                    }

                    var safeFinishedAt = finishedAtDb

                    if (status.isFinal() && safeFinishedAt == null) {
                        logger.warn("event=invalid_persisted_state videoId={} status={}", videoId, status)
                        safeFinishedAt = createdAt
                    }

                    val transcriptJson = rs.getString("transcript_json")
                    val transcript =
                        transcriptJson
                            ?.takeIf { it.isNotBlank() }
                            ?.let {
                                json.decodeFromString<Transcript>(it)
                            }

                    val safeTranscription = rs.transcriptionText(status, transcript)

                    val safeTranscriptionCompletedAt =
                        if (!safeTranscription.isNullOrBlank())
                            transcriptionCompletedAtDb ?: createdAt
                        else
                            null

                    val summaryDb = rs.getString("summary")
                    val safeSummaryCompletedAt =
                        if (!summaryDb.isNullOrBlank())
                            summaryCompletedAtDb ?: createdAt
                        else
                            null

                    val rawErrorType = rs.getString("error_type")
                    val safeErrorType =
                        if (status == JobStatus.FAILED) {
                            rawErrorType?.let {
                                runCatching { ErrorType.valueOf(it) }.getOrNull()
                            } ?: ErrorType.UNKNOWN
                        } else null

                    val errorMessage = rs.getString("error_message")

                    return JobState(
                        status = status,
                        stage = runCatching {
                            JobStage.valueOf(rs.getString("stage"))
                        }.getOrElse {
                            JobStage.UNKNOWN
                        },
                        createdAt = createdAt,
                        startedAt = startedAt,
                        videoId = rs.getString("video_id"),
                        source = runCatching { JobSource.valueOf(rs.getString("source")) }.getOrDefault(JobSource.YOUTUBE),
                        finishedAt = safeFinishedAt,
                        transcription = safeTranscription,
                        transcript = transcript,
                        transcriptionCompletedAt = safeTranscriptionCompletedAt,
                        summary = summaryDb,
                        summaryCompletedAt = safeSummaryCompletedAt,
                        errorType = safeErrorType,
                        errorMessage = errorMessage,
                        title = rs.getString("title"),
                        thumbnailUrl = rs.getString("thumbnail_url")?.takeIf { it.isNotBlank() },
                        transcriptionPath = rs.getString("transcription_path")?.takeIf { it.isNotBlank() },
                        summaryPath = rs.getString("summary_path")?.takeIf { it.isNotBlank() },
                        audioPath = rs.getString("audio_path")?.takeIf { it.isNotBlank() },
                        videoPath = rs.getString("video_path")?.takeIf { it.isNotBlank() }
                    )
                }
            }
        }
    }

    override fun findWithIdByVideoId(videoId: String): Pair<String, JobState>? {
        val sql = """
        SELECT job_id, status, stage, created_at, started_at, finished_at,
               error_type, error_message,
               transcription, transcript_json, transcription_completed_at,
               summary, summary_completed_at,
               video_id, source, title,
               transcription_path, summary_path, audio_path,
               video_path,
               thumbnail_url
        FROM jobs
        WHERE video_id = ?
        ORDER BY created_at DESC
        LIMIT 1
    """.trimIndent()

        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, videoId)

                val rs = stmt.executeQuery()

                if (rs.next()) {
                    val jobId = rs.getString("job_id")

                    val createdAt = rs.getLong("created_at")
                    val startedAt = rs.getLong("started_at")

                    val finishedAtDb = (rs.getObject("finished_at") as? Number)?.toLong()
                    val transcriptionCompletedAtDb = (rs.getObject("transcription_completed_at") as? Number)?.toLong()
                    val summaryCompletedAtDb = (rs.getObject("summary_completed_at") as? Number)?.toLong()

                    val status = runCatching {
                        JobStatus.valueOf(rs.getString("status"))
                    }.getOrElse {
                        JobStatus.FAILED
                    }

                    var safeFinishedAt = finishedAtDb

                    if (status.isFinal() && safeFinishedAt == null) {
                        logger.warn("event=invalid_persisted_state videoId={} status={}", videoId, status)
                        safeFinishedAt = createdAt
                    }

                    val transcriptJson = rs.getString("transcript_json")
                    val transcript =
                        transcriptJson
                            ?.takeIf { it.isNotBlank() }
                            ?.let {
                                json.decodeFromString<Transcript>(it)
                            }

                    val safeTranscription = rs.transcriptionText(status, transcript)

                    val safeTranscriptionCompletedAt =
                        if (!safeTranscription.isNullOrBlank())
                            transcriptionCompletedAtDb ?: createdAt
                        else
                            null

                    val summaryDb = rs.getString("summary")
                    val safeSummaryCompletedAt =
                        if (!summaryDb.isNullOrBlank())
                            summaryCompletedAtDb ?: createdAt
                        else
                            null

                    val rawErrorType = rs.getString("error_type")
                    val safeErrorType =
                        if (status == JobStatus.FAILED) {
                            rawErrorType?.let {
                                runCatching { ErrorType.valueOf(it) }.getOrNull()
                            } ?: ErrorType.UNKNOWN
                        } else null

                    val errorMessage = rs.getString("error_message")

                    val jobState = JobState(
                        status = status,
                        stage = runCatching {
                            JobStage.valueOf(rs.getString("stage"))
                        }.getOrElse {
                            JobStage.UNKNOWN
                        },
                        createdAt = createdAt,
                        startedAt = startedAt,
                        videoId = rs.getString("video_id"),
                        source = runCatching { JobSource.valueOf(rs.getString("source")) }.getOrDefault(JobSource.YOUTUBE),
                        finishedAt = safeFinishedAt,
                        transcription = safeTranscription,
                        transcript = transcript,
                        transcriptionCompletedAt = safeTranscriptionCompletedAt,
                        summary = summaryDb,
                        summaryCompletedAt = safeSummaryCompletedAt,
                        errorType = safeErrorType,
                        errorMessage = errorMessage,
                        title = rs.getString("title"),
                        thumbnailUrl = rs.getString("thumbnail_url")?.takeIf { it.isNotBlank() },
                        transcriptionPath = rs.getString("transcription_path")?.takeIf { it.isNotBlank() },
                        summaryPath = rs.getString("summary_path")?.takeIf { it.isNotBlank() },
                        audioPath = rs.getString("audio_path")?.takeIf { it.isNotBlank() },
                        videoPath = rs.getString("video_path")?.takeIf { it.isNotBlank() }
                    )

                    return jobId to jobState
                }
            }
        }

        return null
    }
}
