package com.creatorcontenthub.infrastructure.http

import com.creatorcontenthub.domain.exception.TooManyRequestsException
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.path
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ClosedWriteChannelException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ClosedSendChannelException
import org.slf4j.LoggerFactory
import java.io.EOFException
import java.io.IOException
import java.nio.channels.ClosedChannelException

internal val sseJobId = AttributeKey<String>("creator-content-hub.sse.jobId")

private fun Throwable.isClosedSseTransport(): Boolean =
    this is ClosedChannelException || this is ClosedSendChannelException || this is EOFException ||
        this is ClosedWriteChannelException ||
        (this is IOException && listOf("connection reset", "socket closed", "broken pipe", "connection was aborted").any {
            message.orEmpty().contains(it, ignoreCase = true)
        })

fun Application.configureStatusPages() {

    val log = LoggerFactory.getLogger("StatusPages")

    install(StatusPages) {

        exception<IllegalArgumentException> { call, cause ->

            val requestId = call.requestId()

            log.error(
                "[requestId=$requestId] Validation error on ${call.request.path()}",
                cause
            )

            if (call.attributes.contains(sseJobId) && call.response.isCommitted) return@exception
            call.respondError(
                HttpStatusCode.BadRequest,
                cause.message ?: "Invalid request",
                "INVALID_REQUEST"
            )
        }

        /**
         * 🆕 BACKPRESSURE — rejeição controlada
         *
         * Mapeia saturação do sistema para HTTP 429.
         *
         * IMPORTANTE:
         * - não é erro interno → usar log.warn
         * - mantém contrato de resposta consistente
         */
        exception<TooManyRequestsException> { call, cause ->

            val requestId = call.requestId()

            log.warn(
                "[requestId=$requestId] Too many requests on ${call.request.path()}",
                cause
            )

            call.respondError(
                HttpStatusCode.TooManyRequests,
                cause.message ?: "Too many requests. Please try again later.",
                "TOO_MANY_REQUESTS"
            )
        }

        exception<Throwable> { call, cause ->

            val requestId = call.requestId()

            val jobId = call.attributes.getOrNull(sseJobId)
            if (jobId != null) {
                // Netty may report a failed flush outside the writer, wrapped in cancellation.
                val causes = generateSequence(cause) { it.cause }.take(16).toList()
                val timeout = causes.firstOrNull { it.javaClass.simpleName == "WriteTimeoutException" }
                when {
                    timeout != null ->
                        log.warn("event=sse_write_timeout jobId={} requestId={}", jobId, requestId)
                    causes.any { it.isClosedSseTransport() } ->
                        log.debug("event=sse_client_disconnected jobId={} requestId={}", jobId, requestId)
                    causes.all { it is CancellationException } ->
                        log.debug("event=sse_call_cancelled jobId={} requestId={}", jobId, requestId)
                    else -> {
                        log.error("event=sse_stream_failure jobId=$jobId requestId=$requestId", cause)
                        if (!call.response.isCommitted && cause !is CancellationException) {
                            call.respondError(HttpStatusCode.InternalServerError, "Internal Server Error", "INTERNAL_ERROR")
                        }
                    }
                }
                if (cause is CancellationException) throw cause
                return@exception
            }

            log.error(
                "[requestId=$requestId] Unhandled error on ${call.request.path()}",
                cause
            )

            call.respondError(
                HttpStatusCode.InternalServerError,
                "Internal Server Error",
                "INTERNAL_ERROR"
            )
        }
    }
}
