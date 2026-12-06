package com.creatorcontenthub.controller

import com.creatorcontenthub.application.dto.DeleteJobsRequest
import com.creatorcontenthub.application.usecase.DeleteJobUseCase
import com.creatorcontenthub.application.usecase.DeleteJobsUseCase
import com.creatorcontenthub.application.usecase.JobDeletionException
import com.creatorcontenthub.application.usecase.BatchJobDeletionException
import com.creatorcontenthub.infrastructure.http.respondError
import com.creatorcontenthub.infrastructure.http.respondSuccess
import com.creatorcontenthub.infrastructure.storage.FileInUseException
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
            var cause: Throwable? = exception
            var busy = false
            while (cause != null) {
                if (cause is FileInUseException) { busy = true; break }
                cause = cause.cause
            }
            val status = if (exception.failedPhase == "active" || busy) HttpStatusCode.Conflict else HttpStatusCode.InternalServerError
            val message = deletionMessage(exception, busy)
            call.respondError(status, message, "JOB_DELETE_PARTIAL")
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
            val busy = hasActiveFileLease(exception)
            val status = if (exception.failedPhase == "active" || busy) HttpStatusCode.Conflict else HttpStatusCode.InternalServerError
            val phaseMessage = deletionMessage(exception, busy)
            call.respondError(
                status,
                "${exception.completedJobs} Job(s) foram excluídos antes da falha. $phaseMessage",
                "JOB_DELETE_PARTIAL"
            )
            return@post
        } catch (exception: JobDeletionException) {
            val busy = hasActiveFileLease(exception)
            val status = if (exception.failedPhase == "active" || busy) HttpStatusCode.Conflict else HttpStatusCode.InternalServerError
            call.respondError(status, deletionMessage(exception, busy), "JOB_DELETE_PARTIAL")
            return@post
        }

        call.respondSuccess(mapOf("deletedCount" to request.jobIds.size))
    }
}

private fun hasActiveFileLease(exception: Throwable): Boolean {
    var cause: Throwable? = exception
    while (cause != null) {
        if (cause is FileInUseException) return true
        cause = cause.cause
    }
    return false
}

private fun deletionMessage(exception: JobDeletionException, busy: Boolean): String = when {
    exception.failedPhase == "active" -> "O Job ${exception.jobId} está em processamento. Aguarde sua conclusão e tente novamente."
    busy -> "Os arquivos do Job ${exception.jobId} estão em uso por uma transmissão ou conversão. Aguarde o término e tente novamente."
    exception.failedPhase == "files" -> "Não foi possível preparar os arquivos locais do Job ${exception.jobId}; os registros do banco foram preservados."
    exception.failedPhase == "database" -> "Não foi possível excluir o Job ${exception.jobId} do banco. Os arquivos foram restaurados."
    exception.failedPhase == "recovery" -> "A exclusão do Job ${exception.jobId} falhou e a restauração dos arquivos ficou pendente. Os dados foram mantidos para recuperação automática."
    else -> "Não foi possível concluir a exclusão do Job ${exception.jobId}. Os dados foram preservados."
}
