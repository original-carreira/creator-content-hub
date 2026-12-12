package com.creatorcontenthub.controller

import com.creatorcontenthub.infrastructure.http.sseJobId
import com.creatorcontenthub.infrastructure.runtime.RuntimeEvent
import com.creatorcontenthub.infrastructure.runtime.RuntimeEventBus
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val SSE_IDLE_PING_MS = 5_000L

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.coroutines.FlowPreview::class)
fun Route.jobEventsRoutes(runtimeEventBus: RuntimeEventBus) {
    val json = Json { encodeDefaults = true }

    get("/jobs/{jobId}/events") {
        val jobId = call.parameters["jobId"]
        if (jobId.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest, "jobId is required")
            return@get
        }

        call.attributes.put(sseJobId, jobId)
        call.response.cacheControl(CacheControl.NoCache(null))
        call.response.header(HttpHeaders.Connection, "keep-alive")
        call.response.header("X-Accel-Buffering", "no")

        val subscribedAt = System.currentTimeMillis()
        val liveOnly = call.request.queryParameters["live"] == "true"
        val events = runtimeEventBus.subscribe(jobId).filter { !liveOnly || it.timestamp >= subscribedAt }
        val log = application.log

        call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
            val output = this
            coroutineScope {
                val incoming = events.produceIn(this)
                try {
                    output.writeStringUtf8(": connected\n\n")
                    output.flush()
                    log.info("event=sse_client_connected jobId={}", jobId)

                    // One writer, even when a pipeline event and the idle deadline coincide.
                    while (isActive && !output.isClosedForWrite) {
                        val event = select<RuntimeEvent?> {
                            incoming.onReceive { it }
                            onTimeout(SSE_IDLE_PING_MS) { null }
                        }
                        if (event == null) {
                            output.writeStringUtf8(": ping\n\n")
                            output.flush()
                            continue
                        }

                        val terminal = event.event == "job_completed" ||
                            (event.timestamp >= subscribedAt && (event.event == "dlq_transition" ||
                                (event.event == "job_failed" && event.status == "FAILED")))
                        output.writeStringUtf8("event: ${event.event}\ndata: ${json.encodeToString(event)}\n\n")
                        if (terminal) output.writeStringUtf8("event: stream_completed\ndata: {}\n\n")
                        output.flush()
                        if (terminal) break
                    }
                } finally {
                    incoming.cancel()
                    log.info("event=sse_stream_closed jobId={}", jobId)
                }
            }
        }
    }
}
