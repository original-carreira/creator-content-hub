package com.creatorcontenthub.infrastructure.adapter

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory
import com.creatorcontenthub.infrastructure.storage.ActiveFileLeases

/** Creates a browser-compatible playback copy only for known local AVI/MPEG inputs. */
class BrowserPlaybackCompatibilityAdapter(
    private val tempDirectory: File,
    private val ffmpegCommand: String = "ffmpeg",
    private val ffprobeCommand: String = "ffprobe",
    private val processTimeoutSeconds: Long = 900
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val conversionLock = Mutex()
    private val probeCache = ConcurrentHashMap<String, CachedPlaybackProbe>()

    suspend fun resolvePlaybackFile(source: File, assetId: String): File = withContext(Dispatchers.IO) {
        if (!source.isFile || !source.canRead()) {
            throw BrowserPlaybackPreparationException("Media source is unavailable")
        }

        val sourceLength = source.length()
        val sourceModifiedAt = source.lastModified()
        val probe = probeCache[assetId]
            ?.takeIf {
                it.sourceLength == sourceLength && it.sourceModifiedAt == sourceModifiedAt
            }
            ?.probe
            ?: inspect(source).also {
                probeCache[assetId] = CachedPlaybackProbe(sourceLength, sourceModifiedAt, it)
            }
        val aviContainer = probe.containers.any { it == "avi" }
        val unsupportedMpegVideo =
            probe.containers.any { it == "mpeg" || it == "mpegts" } &&
                probe.videoCodecs.any { it == "mpeg1video" || it == "mpeg2video" }

        if (!aviContainer && !unsupportedMpegVideo) return@withContext source

        if (!tempDirectory.exists() && !tempDirectory.mkdirs()) {
            throw BrowserPlaybackPreparationException("Could not create the playback cache directory")
        }

        val safeAssetId = assetId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val cachedFile = File(
            tempDirectory,
            "browser-playback-$safeAssetId-${source.length()}-${source.lastModified()}.mp4"
        )

        conversionLock.withLock {
            if (cachedFile.isFile && cachedFile.length() > 0L) {
                logger.info(
                    "event=browser_playback_variant_cache_hit assetId={} container={} videoCodecs={}",
                    assetId,
                    probe.containers,
                    probe.videoCodecs
                )
                return@withLock cachedFile
            }

            cachedFile.delete()
            val stagingFile = try {
                File.createTempFile("browser-playback-$safeAssetId-", ".mp4", tempDirectory)
            } catch (exception: IOException) {
                throw BrowserPlaybackPreparationException("Could not create a playback variant", exception)
            }
            val stagingLease = ActiveFileLeases.acquire(stagingFile)
                ?: throw BrowserPlaybackPreparationException("Could not protect the playback variant while it is being created")

            try {
                runProcess(
                    listOf(
                        ffmpegCommand, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                        "-i", source.absolutePath,
                        "-map", "0:v:0", "-map", "0:a:0?", "-sn", "-dn",
                        "-c:v", "libx264", "-preset", "veryfast", "-crf", "23",
                        "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "160k",
                        "-movflags", "+faststart", "-f", "mp4", stagingFile.absolutePath
                    ),
                    "ffmpeg"
                )

                if (!stagingFile.isFile || stagingFile.length() == 0L) {
                    throw BrowserPlaybackPreparationException("FFmpeg produced an empty playback variant")
                }

                try {
                    Files.move(
                        stagingFile.toPath(),
                        cachedFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        stagingFile.toPath(),
                        cachedFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }

                logger.info(
                    "event=browser_playback_variant_ready assetId={} container={} videoCodecs={} outputBytes={}",
                    assetId,
                    probe.containers,
                    probe.videoCodecs,
                    cachedFile.length()
                )
                cachedFile
            } catch (exception: CancellationException) {
                stagingFile.delete()
                throw exception
            } catch (exception: BrowserPlaybackPreparationException) {
                stagingFile.delete()
                throw exception
            } catch (exception: Exception) {
                stagingFile.delete()
                throw exception
            } finally {
                stagingLease.close()
            }
        }
    }

    private suspend fun inspect(source: File): PlaybackProbe {
        val output = runProcess(
            listOf(
                ffprobeCommand, "-v", "error",
                "-show_entries", "format=format_name",
                "-show_entries", "stream=codec_type,codec_name",
                "-of", "json", source.absolutePath
            ),
            "ffprobe"
        )

        return try {
            val root = Json.parseToJsonElement(output).jsonObject
            val containers = root["format"]?.jsonObject?.get("format_name")
                ?.jsonPrimitive?.contentOrNull.orEmpty()
                .split(',').map { it.lowercase() }.filter { it.isNotBlank() }
            val streams = root["streams"]?.jsonArray.orEmpty()
            PlaybackProbe(
                containers = containers,
                videoCodecs = streams.mapNotNull { element ->
                    val stream = element.jsonObject
                    if (stream["codec_type"]?.jsonPrimitive?.contentOrNull != "video") return@mapNotNull null
                    stream["codec_name"]?.jsonPrimitive?.contentOrNull?.lowercase()
                }
            )
        } catch (exception: Exception) {
            throw BrowserPlaybackPreparationException("Could not inspect the media streams", exception)
        }
    }

    private suspend fun runProcess(command: List<String>, processName: String): String {
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (exception: IOException) {
            throw BrowserPlaybackPreparationException("Could not start $processName", exception)
        }

        val capturedOutput = ByteArrayOutputStream()
        val outputReader = Thread {
            process.inputStream.use { it.copyTo(capturedOutput) }
        }.apply {
            isDaemon = true
            start()
        }

        return try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(processTimeoutSeconds)
            while (process.isAlive) {
                currentCoroutineContext().ensureActive()
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) {
                    throw BrowserPlaybackPreparationException(
                        "$processName timed out after $processTimeoutSeconds seconds"
                    )
                }
                process.waitFor(
                    minOf(250L, TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L)),
                    TimeUnit.MILLISECONDS
                )
            }
            outputReader.join(5_000)
            val output = capturedOutput.toString(Charsets.UTF_8)
            if (process.exitValue() != 0) {
                throw BrowserPlaybackPreparationException(
                    "$processName exited with code ${process.exitValue()}: ${output.takeLast(2_000)}"
                )
            }
            output
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: BrowserPlaybackPreparationException) {
            throw exception
        } catch (exception: Exception) {
            throw BrowserPlaybackPreparationException("$processName failed", exception)
        } finally {
            if (process.isAlive) process.destroyForcibly()
            outputReader.interrupt()
        }
    }

    private data class PlaybackProbe(
        val containers: List<String>,
        val videoCodecs: List<String>
    )

    private data class CachedPlaybackProbe(
        val sourceLength: Long,
        val sourceModifiedAt: Long,
        val probe: PlaybackProbe
    )
}

class BrowserPlaybackPreparationException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)
