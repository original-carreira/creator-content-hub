package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.application.dto.TranscriptionResult
import com.creatorcontenthub.application.port.JobRepository
import com.creatorcontenthub.application.port.TranscriptionPort
import com.creatorcontenthub.domain.exception.JobCanceledException
import com.creatorcontenthub.domain.exception.TranscriptionTimeoutException
import com.creatorcontenthub.domain.model.JobStatus
import com.creatorcontenthub.domain.model.JobSource
import com.creatorcontenthub.infrastructure.logging.StructuredLogger
import com.creatorcontenthub.infrastructure.resilience.WhisperConcurrencyLimiter
import org.slf4j.LoggerFactory
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Collections
import java.util.concurrent.TimeUnit

class WhisperTranscriptionAdapter(
    private val configuredPath: String? = null,
    private val timeoutMinutes: Long = 10,
    private val jobRepository: JobRepository,
    private val localTimeoutMinutes: Long = 15,
    private val transcriptionRoot: File? = null
) : TranscriptionPort {

    companion object {
        private const val MAX_OUTPUT_LINES = 300
    }

    private val logger = LoggerFactory.getLogger(javaClass)

    private val whisperTranscriptParser = WhisperTranscriptParser()

    override fun transcribe(audioPath: String, jobId: String): TranscriptionResult {
        return WhisperConcurrencyLimiter.withPermitBlocking {

            val start = System.currentTimeMillis()

            val audioFile = File(audioPath)
            if (!audioFile.exists()) {
                logger.error("event=transcription_file_missing jobId={} path={}", jobId, audioPath)
                throw RuntimeException("Audio file not found: $audioPath")
            }

            require(jobId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid jobId" }
            val legacyBaseDir = audioFile.parentFile?.parentFile ?: audioFile.parentFile
            val outputDir = File(transcriptionRoot ?: File(legacyBaseDir, "transcription"), jobId).apply {
                if (!exists() && !mkdirs()) {
                    throw RuntimeException("Failed to create transcription directory")
                }
            }

            cleanupPreviousTranscriptions(outputDir, audioFile.nameWithoutExtension)

            val command = mutableListOf(
                resolveCommand(),
                audioPath,
                "--output_format", "all",
                "--output_dir", outputDir.absolutePath,
                "--fp16", "False"
            )
            val isLocalJob = jobRepository.findById(jobId)?.source == JobSource.LOCAL
            if (isLocalJob) {
                command.addAll(listOf("--condition_on_previous_text", "False"))
            }
            val effectiveTimeoutMinutes =
                if (isLocalJob) localTimeoutMinutes else timeoutMinutes

            logger.info(
                "event=transcription_start jobId={} path={} command={}",
                jobId,
                audioPath,
                command.joinToString(" ")
            )

            var process: Process? = null

            try {
                process = ProcessBuilder(command)
                    .apply {
                        // Match the UTF-8 reader even when Windows redirects the CLI to a pipe.
                        environment()["PYTHONIOENCODING"] = "UTF-8"
                        environment()["PYTHONUTF8"] = "1"
                    }
                    .redirectErrorStream(true)
                    .start()

                val activeProcess = process

                val outputLines = Collections.synchronizedList(mutableListOf<String>())

                val readerThread = Thread {
                    try {
                        BufferedReader(InputStreamReader(activeProcess.inputStream, Charsets.UTF_8)).use { reader ->
                            var line: String?

                            while (reader.readLine().also { line = it } != null) {
                                val currentLine = line ?: break

                                if (outputLines.size >= MAX_OUTPUT_LINES) outputLines.removeAt(0)
                                outputLines.add(currentLine)
                            }
                        }
                    } catch (e: Exception) {
                        logger.error(
                            "event=whisper_reader_error jobId={} message={}",
                            jobId,
                            e.message,
                            e
                        )
                    }
                }

                readerThread.start()

                val timeoutMs = TimeUnit.MINUTES.toMillis(effectiveTimeoutMinutes)

                while (true) {

                    val finished = activeProcess.waitFor(1, TimeUnit.SECONDS)
                    if (finished) break

                    val job = jobRepository.findById(jobId)

                    if (job?.status == JobStatus.CANCELED) {

                        StructuredLogger.log(
                            logger = logger,
                            event = "job_cancel_detected",
                            jobId = jobId,
                            requestId = "internal",
                            status = "CANCELED",
                            extra = mapOf("stage" to "transcription")
                        )

                        activeProcess.destroyForcibly()
                        readerThread?.interrupt()

                        StructuredLogger.log(
                            logger = logger,
                            event = "process_killed",
                            jobId = jobId,
                            requestId = "internal",
                            status = "CANCELED",
                            extra = mapOf(
                                "stage" to "transcription",
                                "process" to "whisper"
                            )
                        )

                        throw JobCanceledException()
                    }

                    val elapsed = System.currentTimeMillis() - start

                    if (elapsed > timeoutMs) {
                        activeProcess.destroyForcibly()
                        readerThread?.interrupt()

                        logger.error(
                            "event=transcription_timeout jobId={} timeoutMinutes={}",
                            jobId,
                            effectiveTimeoutMinutes
                        )

                        throw TranscriptionTimeoutException(
                            "Transcription timed out after $effectiveTimeoutMinutes minutes"
                        )
                    }
                }

                readerThread.join(5_000)

                if (readerThread.isAlive) {
                    logger.warn("event=whisper_reader_thread_stuck jobId={}", jobId)
                    readerThread.interrupt()
                }

                logger.info(
                    "event=whisper_full_output jobId={} output={}",
                    jobId,
                    outputLines.joinToString("\n")
                )

                val exitCode = activeProcess.exitValue()

                if (exitCode != 0) {
                    val error = outputLines.joinToString("\n")

                    logger.error(
                        "event=transcription_failed jobId={} exitCode={} fullOutput={}",
                        jobId,
                        exitCode,
                        error
                    )

                    throw RuntimeException("Whisper failed (code=$exitCode): $error")
                }

                val stem = audioFile.nameWithoutExtension
                val jsonFile = File(outputDir, "$stem.json")
                val txtFile = File(outputDir, "$stem.txt")
                if (!jsonFile.isFile) {
                    val detail = synchronized(outputLines) {
                        outputLines.lastOrNull { it.contains("Skipping ") } ?: outputLines.lastOrNull { it.isNotBlank() }
                    }
                    throw IllegalStateException("Whisper exited successfully without ${jsonFile.name}: ${detail ?: "no diagnostic"}")
                }
                val transcript = whisperTranscriptParser.parse(jsonFile.readText(Charsets.UTF_8))
                val txt = if (txtFile.isFile) txtFile.readText(Charsets.UTF_8).trim() else ""
                val text = when {
                    transcript.hasNoSpeech && txt.isEmpty() -> {
                        logger.info("event=transcription_no_speech jobId={}", jobId)
                        ""
                    }
                    transcript.text.isBlank() -> throw IllegalStateException("Whisper JSON and text are inconsistent")
                    txt.isNotEmpty() -> txt
                    transcript.segments.any { it.text.isNotBlank() } && transcript.segments.all {
                        it.start.isFinite() && it.end.isFinite() && it.start >= 0 && it.end >= it.start
                    } -> {
                        logger.warn("event=transcription_text_from_json jobId={}", jobId)
                        transcript.text
                    }
                    else -> throw IllegalStateException("Whisper produced no corroborated transcription text")
                }

                val totalDuration = System.currentTimeMillis() - start

                logger.info(
                    "event=transcription_success jobId={} durationMs={}",
                    jobId,
                    totalDuration
                )

                TranscriptionResult(
                    text = text,
                    transcript = transcript,
                    durationMs = totalDuration
                )

            } finally {
                if (process?.isAlive == true) {
                    process.destroyForcibly()

                    logger.warn(
                        "event=process_force_killed jobId={} stage=transcription",
                        jobId
                    )
                }
            }
        }
    }

    private fun resolveCommand(): String {
        if (!configuredPath.isNullOrBlank()) {
            val file = File(configuredPath)
            if (file.exists()) return file.absolutePath

            logger.warn("Configured whisper path not found: {}. Using system PATH.", configuredPath)
        }
        return "whisper"
    }

    private fun cleanupPreviousTranscriptions(directory: File, audioStem: String) {
        for (extension in listOf("txt", "json", "srt", "vtt", "tsv")) {
            java.nio.file.Files.deleteIfExists(File(directory, "$audioStem.$extension").toPath())
        }
    }
}
