package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.infrastructure.storage.FileStorageService
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

class FFmpegThumbnailGenerator(
    private val fileStorageService: FileStorageService
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun generate(videoPath: String, jobId: String): Boolean {
        var thumbnail: java.io.File? = null
        return try {
            val target = fileStorageService.localThumbnailFile(jobId)
            thumbnail = target
            val process = ProcessBuilder(
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-ss", "00:00:01", "-i", videoPath,
                "-map", "0:v:0", "-frames:v", "1", "-vf", "scale=640:-2",
                "-q:v", "3", target.absolutePath
            )
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()

            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                target.delete()
                logger.warn("event=local_thumbnail_timeout jobId={} timeoutSeconds=20", jobId)
                false
            } else if (process.exitValue() == 0 && target.isFile && target.length() > 0) {
                true
            } else {
                target.delete()
                logger.warn("event=local_thumbnail_failed jobId={} exitCode={}", jobId, process.exitValue())
                false
            }
        } catch (ex: Exception) {
            thumbnail?.delete()
            logger.warn("event=local_thumbnail_failed jobId={} message={}", jobId, ex.message)
            false
        }
    }
}
