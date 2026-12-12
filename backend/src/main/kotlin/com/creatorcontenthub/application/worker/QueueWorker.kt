package com.creatorcontenthub.application.worker

import com.creatorcontenthub.application.pipeline.JobProcessor
import com.creatorcontenthub.application.port.JobQueueRepository
import com.creatorcontenthub.application.port.JobRepository
import com.creatorcontenthub.domain.exception.JobCanceledException
import com.creatorcontenthub.domain.model.RetryDecision
import com.creatorcontenthub.infrastructure.runtime.RuntimeEvent
import com.creatorcontenthub.infrastructure.runtime.RuntimeEventBus
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import java.util.UUID
import com.creatorcontenthub.infrastructure.metrics.IngestionMetrics
import com.creatorcontenthub.infrastructure.metrics.IngestionMicrometerMetrics
import com.creatorcontenthub.domain.model.ErrorType

class QueueWorker(
    private val queueRepository: JobQueueRepository,
    private val jobRepository: JobRepository,
    private val jobProcessor: JobProcessor,
    private val retryPolicy: RetryPolicy,
    private val retryDecisionResolver: RetryDecisionResolver,
    private val runtimeEventBus: RuntimeEventBus,
    private val ingestionMetrics: IngestionMetrics = IngestionMetrics(),
    private val micrometerMetrics: IngestionMicrometerMetrics = IngestionMicrometerMetrics()
) {

    private val logger = LoggerFactory.getLogger(javaClass)
    private val workerId = UUID.randomUUID().toString()
    private val heartbeatIntervalMs = 15_000L

    suspend fun start(stopRequested: () -> Boolean = { false }) {

        logger.info(
            "event=worker_started workerId={}",
            workerId
        )

        while (!stopRequested()) {

            var executionLock: AutoCloseable? = null
            var queueId: Long? = null
            var item: com.creatorcontenthub.domain.model.JobQueueItem? = null

            try {

                executionLock = queueRepository.tryAcquireGlobalExecutionLock()
                if (executionLock == null) {
                    delay(2000)
                    continue
                }

                val startedAt = System.currentTimeMillis()

                logger.debug(
                    "event=queue_claim_attempt workerId={}",
                    workerId
                )

                item = queueRepository.claimNextPending(
                    workerId = workerId,
                    startedAt = startedAt
                )

                if (item == null) {

                    logger.debug(
                        "event=queue_claim_empty workerId={}",
                        workerId
                    )

                    executionLock.close()
                    executionLock = null
                    delay(2000)
                    continue
                }

                queueId = item.id
                    ?: throw IllegalStateException(
                        "Queue item without id"
                    )

                logger.debug(
                    "event=queue_claim_success workerId={} queueId={} jobId={} attempts={}",
                    workerId,
                    queueId,
                    item.jobId,
                    item.attempts
                )

                val state = jobRepository.findById(item.jobId)
                    ?: throw IllegalStateException(
                        "Job not found: ${item.jobId}"
                    )
                if (state.status.isFinal()) {
                    queueRepository.markCompleted(queueId, System.currentTimeMillis())
                    continue
                }
                val processingStartedAt = System.currentTimeMillis()

                val result = coroutineScope {

                    val heartbeatJob: Job = launch {

                        while (isActive) {

                            delay(heartbeatIntervalMs)

                            val updated = queueRepository.updateHeartbeat(
                                queueId = queueId,
                                workerId = workerId,
                                heartbeatAt = System.currentTimeMillis()
                            )

                            if (!updated) {

                                logger.warn(
                                    "event=heartbeat_rejected workerId={} queueId={} jobId={}",
                                    workerId,
                                    queueId,
                                    item.jobId
                                )

                                runtimeEventBus.publish(
                                    RuntimeEvent(
                                        jobId = item.jobId,
                                        event = "heartbeat_timeout",
                                        message = "Worker heartbeat rejected"
                                    )
                                )

                                break
                            }

                            logger.debug(
                                "event=heartbeat_updated workerId={} queueId={} jobId={}",
                                workerId,
                                queueId,
                                item.jobId
                            )
                        }
                    }

                    try {

                        jobProcessor.process(
                            jobId = item.jobId,
                            initialState = state
                        )

                    } finally {

                        heartbeatJob.cancelAndJoin()
                    }
                }

                val completedAt = System.currentTimeMillis()

                queueRepository.markCompleted(
                    queueId = queueId,
                    completedAt = completedAt
                )
                ingestionMetrics.incrementSucceeded()
                ingestionMetrics.addProcessingTime(System.currentTimeMillis() - processingStartedAt)
                micrometerMetrics.incrementSucceeded()
                micrometerMetrics.recordTotal(System.currentTimeMillis() - processingStartedAt)

                logger.info(
                    "event=worker_completed_job workerId={} queueId={} jobId={} stage={}",
                    workerId,
                    queueId,
                    item.jobId,
                    result.stage
                )


            } catch (ex: JobCanceledException) {
                ingestionMetrics.incrementCanceled()
                micrometerMetrics.incrementCanceled()

                logger.info(
                    "event=worker_job_canceled workerId={} queueId={} jobId={}",
                    workerId,
                    item?.id,
                    item?.jobId
                )

                if (item != null) {

                    queueRepository.markCompleted(
                        item.id!!,
                        System.currentTimeMillis()
                    )
                }

                continue
            } catch (ex: Exception) {
                // Shutdown leaves the last checkpoint for recovery under the global lock.
                currentCoroutineContext().ensureActive()

                logger.error(
                    "event=worker_failed_job workerId={} queueId={} message={}",
                    workerId,
                    queueId,
                    ex.message,
                    ex
                )

                queueId?.let {

                    val currentItem = item ?: return@let

                    val retryDecision = retryDecisionResolver.resolve(
                        attempts = currentItem.attempts,
                        exception = ex
                    )

                    when (retryDecision) {

                        RetryDecision.RETRYABLE -> {

                            val delayMillis = retryPolicy.calculateDelayMillis(
                                currentItem.attempts
                            )

                            val retryAt = System.currentTimeMillis() + delayMillis

                            val scheduled = queueRepository.scheduleRetry(
                                queueId = it,
                                retryAt = retryAt,
                                errorMessage = ex.message
                            )

                            if (!scheduled) return@let

                            logger.warn(
                                "event=retry_scheduled workerId={} queueId={} jobId={} retryAt={} delayMillis={} attempts={}",
                                workerId,
                                it,
                                currentItem.jobId,
                                retryAt,
                                delayMillis,
                                currentItem.attempts
                            )

                            runtimeEventBus.publish(
                                RuntimeEvent(
                                    jobId = currentItem.jobId,
                                    event = "retry_scheduled",
                                    message = "Retry scheduled"
                                )
                            )
                        }

                        RetryDecision.TERMINAL -> {

                            val failed = queueRepository.markFailed(
                                queueId = it,
                                completedAt = System.currentTimeMillis(),
                                errorMessage = ex.message
                            )
                            if (!failed) return@let
                            ingestionMetrics.incrementFailed(ErrorType.PROCESS_ERROR)
                            micrometerMetrics.incrementFailed(ErrorType.PROCESS_ERROR)
                            micrometerMetrics.recordTotal((System.currentTimeMillis() - (currentItem.startedAt ?: currentItem.createdAt)).coerceAtLeast(0))

                            logger.error(
                                "event=terminal_failure workerId={} queueId={} jobId={} attempts={}",
                                workerId,
                                it,
                                currentItem.jobId,
                                currentItem.attempts
                            )

                            runtimeEventBus.publish(
                                RuntimeEvent(
                                    jobId = currentItem.jobId,
                                    event = "job_failed",
                                    status = "FAILED",
                                    message = "Terminal job failure"
                                )
                            )
                        }

                        RetryDecision.DLQ -> {

                            val failed = queueRepository.markAsDeadLetter(
                                queueId = it,
                                completedAt = System.currentTimeMillis(),
                                errorMessage = ex.message,
                                diagnostic = ex.stackTraceToString()
                            )
                            if (!failed) return@let
                            ingestionMetrics.incrementFailed(ErrorType.PROCESS_ERROR)
                            micrometerMetrics.incrementFailed(ErrorType.PROCESS_ERROR)

                            logger.error(
                                "event=job_sent_to_dlq workerId={} queueId={} jobId={} attempts={}",
                                workerId,
                                it,
                                currentItem.jobId,
                                currentItem.attempts
                            )

                            runtimeEventBus.publish(
                                RuntimeEvent(
                                    jobId = currentItem.jobId,
                                    event = "dlq_transition",
                                    message = "Job moved to dead letter queue"
                                )
                            )
                        }
                    }
                }
            } finally {
                executionLock?.close()
            }

            delay(2000)
            }
        }
    }
