package com.creatorcontenthub.controller

import com.creatorcontenthub.application.dto.DeleteJobsRequest
import com.creatorcontenthub.application.usecase.DeleteJobUseCase
import com.creatorcontenthub.application.usecase.DeleteJobsUseCase
import com.creatorcontenthub.application.usecase.JobDeletionException
import com.creatorcontenthub.application.usecase.BatchJobDeletionException
import com.creatorcontenthub.infrastructure.http.respondError
import com.creatorcontenthub.infrastructure.http.respondSuccess
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*

fun Route.jobMutationRoutes(
    deleteJobUseCase: DeleteJobUseCase,
    deleteJobsUseCase: DeleteJobsUseCase
) {

    // 🔹 DELETE INDIVIDUAL
    delete("/jobs/{jobId}") {
        val jobId = call.parameters["jobId"]

        if (jobId.isNullOrBlank()) {
            call.respondError(HttpStatusCode.BadRequest, "jobId is required")
            return@delete
        }

        val deleteFiles = call.request.queryParameters["deleteFiles"]?.toBooleanStrictOrNull() ?: false
        try {
            deleteJobUseCase.execute(jobId, deleteFiles)
        } catch (exception: JobDeletionException) {
            val message = if (exception.failedPhase == "database") {
                "Files ${if (deleteFiles) "were removed" else "were preserved"}, but database records for Job $jobId were not deleted."
            } else {
                "Database records for Job $jobId were not deleted because local file removal failed."
            }
            call.respondError(HttpStatusCode.InternalServerError, message, "JOB_DELETE_PARTIAL")
            return@delete
        }

        call.respondSuccess(mapOf("deleted" to jobId))
    }

    // 🔹 DELETE MÚLTIPLOS
    post("/jobs/delete") {
        val request = call.receive<DeleteJobsRequest>()

        if (request.jobIds.isEmpty()) {
            call.respondError(HttpStatusCode.BadRequest, "jobIds cannot be empty")
            return@post
        }

        try {
            deleteJobsUseCase.execute(request.jobIds, request.deleteFiles)
        } catch (exception: BatchJobDeletionException) {
            val phaseMessage = if (exception.failedPhase == "database") {
                "Files may have been removed for Job ${exception.jobId}, but its database records remain."
            } else {
                "Local file removal failed for Job ${exception.jobId}; its database records remain."
            }
            call.respondError(
                HttpStatusCode.InternalServerError,
                "${exception.completedJobs} Job(s) were fully deleted before the failure. $phaseMessage",
                "JOB_DELETE_PARTIAL"
            )
            return@post
        } catch (exception: JobDeletionException) {
            val message = if (exception.failedPhase == "database") {
                "Local files may have been removed for Job ${exception.jobId}, but its database records remain."
            } else {
                "Could not remove local files for Job ${exception.jobId}; its database records remain."
            }
            call.respondError(HttpStatusCode.InternalServerError, message, "JOB_DELETE_PARTIAL")
            return@post
        }

        call.respondSuccess(mapOf("deletedCount" to request.jobIds.size))
    }
}
