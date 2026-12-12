package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.application.dto.JobProgress
import java.sql.ResultSet

// Read the Job and its current queue item in the same statement, without claiming it.
internal const val JOB_PROGRESS_JOIN = """
    LEFT JOIN LATERAL (
        SELECT q.status AS queue_status, q.created_at AS queued_at,
               q.started_at AS attempt_started_at, q.retry_at
        FROM job_queue q WHERE q.job_id = jobs.job_id AND jobs.status = 'PROCESSING'
        ORDER BY q.id DESC LIMIT 1
    ) progress ON TRUE
"""

internal fun ResultSet.jobProgress(): JobProgress? {
    val status = getString("queue_status") ?: return null
    return JobProgress(
        queueStatus = status,
        queuedAt = getLong("queued_at"),
        attemptStartedAt = getLong("attempt_started_at").takeUnless { wasNull() },
        retryAt = getLong("retry_at").takeUnless { wasNull() }
    )
}
