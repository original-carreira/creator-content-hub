package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.application.port.JobQueueRepository
import com.creatorcontenthub.domain.model.JobQueueItem
import com.creatorcontenthub.domain.model.JobStage
import com.creatorcontenthub.domain.model.JobState
import com.creatorcontenthub.domain.model.QueueStatus
import java.sql.Connection
import javax.sql.DataSource

class PostgresJobQueueRepository(
    private val dataSource: DataSource
) : JobQueueRepository {

    override fun tryAcquireGlobalExecutionLock(): AutoCloseable? {
        val conn = dataSource.connection
        try {
            conn.prepareStatement("SELECT pg_try_advisory_lock(734921806214)").use { stmt ->
                stmt.executeQuery().use { rs ->
                    if (!rs.next() || !rs.getBoolean(1)) {
                        conn.close()
                        return null
                    }
                }
            }
            return AutoCloseable {
                try {
                    conn.prepareStatement("SELECT pg_advisory_unlock(734921806214)").use { stmt ->
                        stmt.executeQuery().use { it.next() }
                    }
                } finally {
                    conn.close()
                }
            }
        } catch (ex: Exception) {
            conn.close()
            throw ex
        }
    }

    override fun enqueueForResume(jobId: String, createdAt: Long): Boolean =
        enqueueForResume(jobId, createdAt, null)

    override fun enqueueForResume(jobId: String, createdAt: Long, expectedJob: JobState?): Boolean {
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                conn.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))").use { stmt ->
                    stmt.setString(1, jobId)
                    stmt.executeQuery().use { it.next() }
                }

                val resumable = conn.prepareStatement(
                    "SELECT status, stage, finished_at FROM jobs WHERE job_id = ? FOR UPDATE"
                ).use { stmt ->
                    stmt.setString(1, jobId)
                    stmt.executeQuery().use { rs ->
                        require(rs.next()) { "Job not found: $jobId" }
                        val storedStage = rs.getString("stage")
                        val stage = JobStage.values().firstOrNull { it.name == storedStage }
                        val status = rs.getString("status")
                        val sameAttempt = expectedJob == null ||
                            (status == expectedJob.status.name && stage == expectedJob.stage &&
                                (rs.getObject("finished_at") as? Number)?.toLong() == expectedJob.finishedAt)
                        sameAttempt && status != "DONE" && stage?.resumable == true
                    }
                }

                if (!resumable) {
                    conn.commit()
                    return false
                }

                val latest = conn.prepareStatement(
                    "SELECT id, status FROM job_queue WHERE job_id = ? ORDER BY id DESC LIMIT 1 FOR UPDATE"
                ).use { stmt ->
                    stmt.setString(1, jobId)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) rs.getLong("id") to rs.getString("status") else null
                    }
                }

                if (latest?.second == "PROCESSING" || latest?.second == "PENDING") {
                    conn.commit()
                    return false
                }

                val updatedJobCount = conn.prepareStatement(
                    "UPDATE jobs SET status = 'PROCESSING', finished_at = NULL, error_type = NULL, error_message = NULL WHERE job_id = ?"
                ).use { stmt ->
                    stmt.setString(1, jobId)
                    stmt.executeUpdate()
                }
                check(updatedJobCount == 1) { "Job disappeared while it was being resumed: $jobId" }

                if (latest != null) {
                    conn.prepareStatement(
                        """
                        UPDATE job_queue SET status = 'PENDING', created_at = ?, started_at = NULL,
                            completed_at = NULL, attempts = 0, error_message = NULL, claimed_by = NULL,
                            last_heartbeat_at = NULL, retry_at = NULL WHERE id = ?
                        """.trimIndent()
                    ).use { stmt ->
                        stmt.setLong(1, createdAt)
                        stmt.setLong(2, latest.first)
                        stmt.executeUpdate()
                    }
                } else {
                    conn.prepareStatement(
                        "INSERT INTO job_queue (job_id, status, created_at, attempts) VALUES (?, 'PENDING', ?, 0)"
                    ).use { stmt ->
                        stmt.setString(1, jobId)
                        stmt.setLong(2, createdAt)
                        stmt.executeUpdate()
                    }
                }

                conn.commit()
                return true
            } catch (ex: Exception) {
                conn.rollback()
                throw ex
            }
        }
    }

    override fun enqueue(item: JobQueueItem) {

        val sql = """
            INSERT INTO job_queue (
                job_id,
                status,
                created_at,
                started_at,
                completed_at,
                attempts,
                error_message,
                retry_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()

        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { stmt ->

                stmt.setString(1, item.jobId)
                stmt.setString(2, item.status.name)
                stmt.setLong(3, item.createdAt)

                stmt.setObject(4, item.startedAt)
                stmt.setObject(5, item.completedAt)

                stmt.setInt(6, item.attempts)
                stmt.setString(7, item.errorMessage)
                stmt.setObject(8, item.retryAt)

                stmt.executeUpdate()
            }
        }
    }

    override fun claimNextPending(
        workerId: String,
        startedAt: Long
    ): JobQueueItem? {

        val sql = """
            UPDATE job_queue
            SET
                status = 'PROCESSING',
                started_at = ?,
                claimed_by = ?,
                last_heartbeat_at = ?,
                retry_at = NULL,
                attempts = attempts + 1
            WHERE id = (
                SELECT id
                FROM job_queue
                WHERE status = 'PENDING'
                    AND (
                        retry_at IS NULL
                        OR retry_at <= ?
                    )
                ORDER BY created_at ASC
                LIMIT 1
                FOR UPDATE SKIP LOCKED
            )
            RETURNING *
        """.trimIndent()

        dataSource.connection.use { conn ->

            conn.autoCommit = false

            try {

                conn.prepareStatement(sql).use { stmt ->

                    stmt.setLong(1, startedAt)
                    stmt.setString(2, workerId)
                    stmt.setLong(3, startedAt)
                    stmt.setLong(4, startedAt)

                    stmt.executeQuery().use { rs ->

                        if (!rs.next()) {
                            conn.commit()
                            return null
                        }

                        val item = JobQueueItem(
                            id = rs.getLong("id"),
                            jobId = rs.getString("job_id"),
                            status = QueueStatus.valueOf(
                                rs.getString("status")
                            ),
                            createdAt = rs.getLong("created_at"),
                            startedAt = rs.getLong("started_at")
                                .takeIf { !rs.wasNull() },
                            completedAt = rs.getLong("completed_at")
                                .takeIf { !rs.wasNull() },
                            attempts = rs.getInt("attempts"),
                            errorMessage = rs.getString("error_message"),
                            claimedBy = rs.getString("claimed_by"),
                            lastHeartbeatAt = rs.getLong("last_heartbeat_at")
                                .takeIf { !rs.wasNull() },
                            retryAt = rs.getLong("retry_at")
                                .takeIf { !rs.wasNull() }

                        )

                        conn.commit()

                        return item
                    }
                }

            } catch (ex: Exception) {

                conn.rollback()
                throw ex
            }
        }
    }

    override fun updateHeartbeat(
        queueId: Long,
        workerId: String,
        heartbeatAt: Long
    ): Boolean {

        val sql = """
            UPDATE job_queue
            SET last_heartbeat_at = ?
            WHERE id = ?
              AND claimed_by = ?
              AND status = 'PROCESSING'
        """.trimIndent()

        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { stmt ->

                stmt.setLong(1, heartbeatAt)
                stmt.setLong(2, queueId)
                stmt.setString(3, workerId)

                return stmt.executeUpdate() > 0
            }
        }
    }

    override fun findExpiredProcessingJobs(
        heartbeatTimeoutBefore: Long
    ): List<JobQueueItem> {

        val sql = """
        SELECT *
        FROM job_queue
        WHERE status = 'PROCESSING'
          AND last_heartbeat_at IS NOT NULL
          AND last_heartbeat_at < ?
        ORDER BY last_heartbeat_at ASC
    """.trimIndent()

        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { stmt ->

                stmt.setLong(1, heartbeatTimeoutBefore)

                stmt.executeQuery().use { rs ->

                    val items = mutableListOf<JobQueueItem>()

                    while (rs.next()) {

                        items.add(
                            JobQueueItem(
                                id = rs.getLong("id"),
                                jobId = rs.getString("job_id"),
                                status = QueueStatus.valueOf(
                                    rs.getString("status")
                                ),
                                createdAt = rs.getLong("created_at"),
                                startedAt = rs.getLong("started_at")
                                    .takeIf { !rs.wasNull() },
                                completedAt = rs.getLong("completed_at")
                                    .takeIf { !rs.wasNull() },
                                attempts = rs.getInt("attempts"),
                                errorMessage = rs.getString("error_message"),
                                claimedBy = rs.getString("claimed_by"),
                                lastHeartbeatAt = rs.getLong("last_heartbeat_at")
                                    .takeIf { !rs.wasNull() },
                                retryAt = rs.getLong("retry_at")
                                    .takeIf { !rs.wasNull() }
                            )
                        )
                    }

                    return items
                }
            }
        }
    }

    // Resume and cancellation also lock the Job first. Recheck the queue after waiting for it.
    private fun transitionProcessing(queueId: Long, change: (Connection, String) -> Unit): Boolean {
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                val job = conn.prepareStatement(
                    """SELECT q.job_id, (SELECT j.status FROM jobs j WHERE j.job_id=q.job_id FOR UPDATE)
                       FROM job_queue q WHERE q.id=?"""
                ).use { stmt ->
                    stmt.setLong(1, queueId)
                    stmt.executeQuery().use { rs -> if (rs.next()) rs.getString(1) to rs.getString(2) else null }
                }
                val processing = conn.prepareStatement(
                    "SELECT status FROM job_queue WHERE id=? FOR UPDATE"
                ).use { stmt ->
                    stmt.setLong(1, queueId)
                    stmt.executeQuery().use { it.next() && it.getString(1) == "PROCESSING" }
                }
                // A missing Job follows the existing bounded failure policy for its queue item.
                val eligible = processing && job != null && (job.second == null || job.second == "PROCESSING")
                if (eligible) {
                    change(conn, requireNotNull(job).first)
                } else if (processing && job != null) {
                    conn.prepareStatement(
                        """UPDATE job_queue SET status='COMPLETED', completed_at=?, retry_at=NULL,
                           claimed_by=NULL, last_heartbeat_at=NULL WHERE id=?"""
                    ).use { stmt ->
                        stmt.setLong(1, System.currentTimeMillis())
                        stmt.setLong(2, queueId)
                        stmt.executeUpdate()
                    }
                }
                conn.commit()
                return eligible
            } catch (ex: Exception) {
                conn.rollback()
                throw ex
            }
        }
    }

    override fun requeueOrphanedJob(queueId: Long): Boolean =
        requeue(queueId, null, null)

    override fun scheduleRetry(queueId: Long, retryAt: Long, errorMessage: String?): Boolean =
        requeue(queueId, retryAt, errorMessage)

    private fun requeue(queueId: Long, retryAt: Long?, error: String?) =
        transitionProcessing(queueId) { conn, _ ->
            conn.prepareStatement(
                """UPDATE job_queue SET status='PENDING', retry_at=?, error_message=COALESCE(?, error_message),
                   claimed_by=NULL, last_heartbeat_at=NULL, started_at=NULL WHERE id=?"""
            ).use { stmt ->
                stmt.setObject(1, retryAt, java.sql.Types.BIGINT)
                stmt.setString(2, error)
                stmt.setLong(3, queueId)
                stmt.executeUpdate()
            }
        }

    override fun markFailedMaxAttempts(queueId: Long, completedAt: Long, errorMessage: String?): Boolean =
        markFailed(queueId, completedAt, errorMessage)

    override fun markAsDeadLetter(queueId: Long, completedAt: Long, errorMessage: String?, diagnostic: String?): Boolean =
        finishFailure(queueId, completedAt, errorMessage, diagnostic ?: "Maximum attempts reached")

    override fun markCompleted(
        queueId: Long,
        completedAt: Long
    ) {

        val sql = """
            UPDATE job_queue
            SET status = 'COMPLETED',
                completed_at = ?,
                claimed_by = NULL,
                last_heartbeat_at = NULL,
                error_message = NULL,
                retry_at = NULL
            WHERE id = ? AND status = 'PROCESSING'
        """.trimIndent()

        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { stmt ->

                stmt.setLong(1, completedAt)
                stmt.setLong(2, queueId)

                stmt.executeUpdate()
            }
        }
    }

    override fun markFailed(queueId: Long, completedAt: Long, errorMessage: String?): Boolean =
        finishFailure(queueId, completedAt, errorMessage, null)

    private fun finishFailure(queueId: Long, completedAt: Long, error: String?, deadLetter: String?) =
        transitionProcessing(queueId) { conn, jobId ->
            if (deadLetter != null) {
                conn.prepareStatement(
                    """INSERT INTO dead_letter_queue (job_id,queue_id,stage,error_message,failed_at,attempts,worker_id)
                       SELECT job_id,id,'QUEUE_WORKER',?,?,attempts,claimed_by FROM job_queue WHERE id=?"""
                ).use { stmt ->
                    stmt.setString(1, deadLetter)
                    stmt.setLong(2, completedAt)
                    stmt.setLong(3, queueId)
                    stmt.executeUpdate()
                }
            }
            conn.prepareStatement(
                """UPDATE job_queue SET status='FAILED', completed_at=?, error_message=?, claimed_by=NULL,
                   last_heartbeat_at=NULL, retry_at=NULL WHERE id=?"""
            ).use { stmt ->
                stmt.setLong(1, completedAt)
                stmt.setString(2, error)
                stmt.setLong(3, queueId)
                stmt.executeUpdate()
            }
            conn.prepareStatement(
                "UPDATE jobs SET status='FAILED', finished_at=?, error_type='PROCESS_ERROR', error_message=? WHERE job_id=?"
            ).use { stmt ->
                stmt.setLong(1, completedAt)
                stmt.setString(2, error)
                stmt.setString(3, jobId)
                stmt.executeUpdate()
            }
        }
}
