package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.application.port.AudioGenerationPort
import com.creatorcontenthub.infrastructure.storage.FileStorageService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class FFmpegAudioGenerationAdapter(
    private val fileStorageService: FileStorageService,
    private val tempDirectory: File? = null,
    private val processTimeoutSeconds: Long = 21_600L,
    private val processStarter: (List<String>) -> Process = { command ->
        ProcessBuilder(command).redirectErrorStream(true).start()
    }
) : AudioGenerationPort {
    private val logger = LoggerFactory.getLogger(javaClass)

    init {
        require(processTimeoutSeconds > 0) { "FFmpeg timeout must be greater than zero" }
    }

    override suspend fun generateAudio(
        videoPath: String,
        jobId: String
    ): String = withContext(Dispatchers.IO) {

        logger.info(
            "event=audio_generation_started jobId={} videoPath={}",
            jobId,
            videoPath
        )

        val sourceVideo = File(videoPath)

        require(sourceVideo.exists()) {
            "Video file not found: $videoPath"
        }

        val outputDirectory = tempDirectory?.apply {
            if (!exists() && !mkdirs()) throw IOException("Could not create audio temp directory")
        }
        val tempAudio = File.createTempFile("audio-$jobId", ".mp3", outputDirectory)

        logger.info(
            "event=audio_temp_created jobId={} tempAudio={}",
            jobId,
            tempAudio.absolutePath
        )

        logger.info(
            "event=ffmpeg_starting jobId={} source={}",
            jobId,
            sourceVideo.absolutePath
        )

        var process: Process? = null
        var readerJob: Job? = null
        try {
            val activeProcess = processStarter(listOf(
                "ffmpeg",
                "-y",
                "-i",
                sourceVideo.absolutePath,
                "-vn",
                "-acodec",
                "libmp3lame",
                tempAudio.absolutePath
            ))
            process = activeProcess
            logger.info("event=ffmpeg_waiting jobId={} timeoutSeconds={}", jobId, processTimeoutSeconds)

            // Drains FFmpeg output while the process runs so its pipe cannot fill and block it.
            val activeReaderJob = launch(Dispatchers.IO) {
                activeProcess.inputStream
                    .bufferedReader()
                    .useLines { lines ->
                        lines.forEach { line ->
                            logger.info("event=ffmpeg_output_line jobId={} line={}", jobId, line)
                        }
                    }
            }
            readerJob = activeReaderJob

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(processTimeoutSeconds)
            while (activeProcess.isAlive) {
                currentCoroutineContext().ensureActive()
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0L) {
                    logger.error("event=ffmpeg_timeout jobId={} timeoutSeconds={}", jobId, processTimeoutSeconds)
                    throw TimeoutException("FFmpeg audio generation timed out after $processTimeoutSeconds seconds")
                }
                val waitMillis = minOf(
                    250L,
                    TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
                )
                activeProcess.waitFor(waitMillis, TimeUnit.MILLISECONDS)
            }

            activeReaderJob.join()
            val exitCode = activeProcess.exitValue()
            logger.info("event=ffmpeg_finished jobId={} exitCode={}", jobId, exitCode)
            check(exitCode == 0) { "FFmpeg failed with exit code $exitCode" }

            logger.info("event=audio_asset_persisting jobId={} tempAudio={}", jobId, tempAudio.absolutePath)
            fileStorageService.saveAsset(
                jobId = jobId,
                assetType = "audio",
                sourcePath = tempAudio.absolutePath,
                fileName = "$jobId.mp3"
            )
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                process?.let { activeProcess ->
                    if (activeProcess.isAlive) {
                        activeProcess.destroy()
                        if (!activeProcess.waitFor(2, TimeUnit.SECONDS)) {
                            activeProcess.destroyForcibly()
                            activeProcess.waitFor(2, TimeUnit.SECONDS)
                        }
                    }
                    runCatching { activeProcess.inputStream.close() }
                    runCatching { activeProcess.errorStream.close() }
                    runCatching { activeProcess.outputStream.close() }
                }
                readerJob?.cancelAndJoin()
                if (tempAudio.exists() && !tempAudio.delete()) {
                    logger.warn("event=audio_temp_cleanup_failed jobId={} path={}", jobId, tempAudio.absolutePath)
                }
            }
        }
    }
}
