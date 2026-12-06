package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.application.port.AudioClipExportPort
import com.creatorcontenthub.application.usecase.AudioClipExportProcessingException
import com.creatorcontenthub.application.usecase.AudioClipOutsideSourceException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import com.creatorcontenthub.infrastructure.storage.ActiveFileLeases

class FFmpegAudioClipExportAdapter(
    private val tempDirectory: File,
    private val ffmpegCommand: String = "ffmpeg",
    private val ffprobeCommand: String = "ffprobe",
    private val processTimeoutSeconds: Long = 300
) : AudioClipExportPort {

    override suspend fun export(
        sourceAudio: File,
        startTime: Double,
        endTime: Double
    ): File = ActiveFileLeases.withLease(sourceAudio) { withContext(Dispatchers.IO) {
        if (!sourceAudio.isFile || !sourceAudio.canRead()) {
            throw AudioClipExportProcessingException("Audio source is not readable")
        }

        val duration = runProcess(
            listOf(
                ffprobeCommand, "-v", "error",
                "-show_entries", "format=duration",
                "-of", "default=noprint_wrappers=1:nokey=1",
                sourceAudio.absolutePath
            ),
            "ffprobe"
        ).trim().toDoubleOrNull()
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?: throw AudioClipExportProcessingException("Could not determine source audio duration")

        if (endTime > duration + DURATION_TOLERANCE_SECONDS) {
            throw AudioClipOutsideSourceException()
        }

        if (!tempDirectory.exists() && !tempDirectory.mkdirs()) {
            throw AudioClipExportProcessingException("Could not create the audio export temp directory")
        }

        val output = try {
            File.createTempFile("selection-audio-", ".mp3", tempDirectory)
        } catch (exception: IOException) {
            throw AudioClipExportProcessingException("Could not create the temporary MP3", exception)
        }
        output.deleteOnExit()
        val outputLease = ActiveFileLeases.acquire(output)
            ?: throw AudioClipExportProcessingException("Could not protect the temporary MP3")

        try {
            runProcess(
                listOf(
                    ffmpegCommand, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                    "-ss", startTime.toString(), "-i", sourceAudio.absolutePath,
                    "-t", (endTime - startTime).toString(),
                    "-map", "0:a:0", "-vn", "-c:a", "libmp3lame", "-q:a", "2",
                    "-f", "mp3", output.absolutePath
                ),
                "ffmpeg"
            )
            if (!output.isFile || output.length() == 0L) {
                throw AudioClipExportProcessingException("FFmpeg produced an empty MP3")
            }
            output
        } catch (exception: CancellationException) {
            output.delete()
            throw exception
        } catch (exception: Exception) {
            output.delete()
            throw exception
        } finally {
            outputLease.close()
        }
    } }

    private suspend fun runProcess(command: List<String>, processName: String): String {
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (exception: IOException) {
            throw AudioClipExportProcessingException("Could not start $processName", exception)
        }

        val capturedOutput = ByteArrayOutputStream()
        val outputReader = Thread {
            process.inputStream.use { it.copyTo(capturedOutput) }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(processTimeoutSeconds)
            while (process.isAlive) {
                currentCoroutineContext().ensureActive()
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0L) {
                    throw AudioClipExportProcessingException(
                        "$processName timed out after $processTimeoutSeconds seconds"
                    )
                }
                process.waitFor(
                    minOf(250L, TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)),
                    TimeUnit.MILLISECONDS
                )
            }
            outputReader.join(5_000)
            val output = capturedOutput.toString(Charsets.UTF_8)
            if (process.exitValue() != 0) {
                throw AudioClipExportProcessingException(
                    "$processName exited with code ${process.exitValue()}: ${output.takeLast(2_000)}"
                )
            }
            return output
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: AudioClipExportProcessingException) {
            throw exception
        } catch (exception: Exception) {
            throw AudioClipExportProcessingException("$processName failed", exception)
        } finally {
            if (process.isAlive) process.destroyForcibly()
            outputReader.interrupt()
        }
    }

    private companion object {
        const val DURATION_TOLERANCE_SECONDS = 0.001
    }
}
