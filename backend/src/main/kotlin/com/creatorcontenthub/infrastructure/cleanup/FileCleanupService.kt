package com.creatorcontenthub.infrastructure.cleanup

import org.slf4j.LoggerFactory
import com.creatorcontenthub.infrastructure.storage.ActiveFileLeases
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class FileCleanupService(
    private val baseDir: String,
    private val ttlHours: Long = 24
) {

    private val logger = LoggerFactory.getLogger(javaClass)
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    init {
        require(ttlHours > 0) { "Temporary file TTL must be positive" }
    }

    fun start() {
        scheduler.scheduleAtFixedRate(
            { safeCleanup() },
            5,   // delay inicial
            60,  // intervalo
            TimeUnit.MINUTES
        )
    }

    fun stop() {
        scheduler.shutdown()

        try {
            if (!scheduler.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                scheduler.shutdownNow()
            }
        } catch (e: InterruptedException) {
            scheduler.shutdownNow()
            Thread.currentThread().interrupt()
        }
    }

    private fun safeCleanup() {
        try {
            cleanup()
        } catch (ex: Exception) {
            logger.error("event=cleanup_error message={}", ex.message)
        }
    }

    internal fun cleanupNow() {
        val now = System.currentTimeMillis()
        val ttlMillis = ttlHours * 60 * 60 * 1000
        val root = File(baseDir).absoluteFile.normalize()
        val tempRoot = File(root, "temp").absoluteFile.normalize()
        if (!tempRoot.isDirectory || Files.isSymbolicLink(tempRoot.toPath())) return
        val knownTemporaryFile = Regex(
            "(?:audio-.*\\.mp3|selection-(?:clip-.*\\.mp4|audio-.*\\.mp3)|browser-playback-.*\\.mp4)"
        )

        tempRoot.listFiles()?.forEach { file ->
            if (!file.isFile || Files.isSymbolicLink(file.toPath()) || !knownTemporaryFile.matches(file.name)) return@forEach
            if (now - file.lastModified() <= ttlMillis || ActiveFileLeases.isLeased(file)) return@forEach
            if (file.delete()) {
                logger.info("event=temp_file_deleted path={}", file.absolutePath)
            } else {
                logger.warn("event=temp_file_cleanup_deferred path={}", file.absolutePath)
            }
        }
    }

    private fun cleanup() = cleanupNow()
}
