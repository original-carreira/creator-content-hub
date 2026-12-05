package com.creatorcontenthub.infrastructure.storage

import java.io.File

class FileStorageService(
    private val baseDir: String = File(
        System.getenv("OUTPUT_DIR")?.takeIf { it.isNotBlank() } ?: StoragePaths.DEFAULT_ROOT,
        "jobs"
    ).path
) {

    fun saveTranscription(jobId: String, content: String): String {
        val file = resolveFile(jobId, "transcription.txt")
        file.writeText(content)
        return file.absolutePath
    }

    fun saveSummary(jobId: String, content: String): String {
        val file = resolveFile(jobId, "summary.txt")
        file.writeText(content)
        return file.absolutePath
    }

    fun saveAudio(jobId: String, sourcePath: String?): String? {
        if (sourcePath == null) return null

        val source = File(sourcePath)
        if (!source.exists()) return null

        val target = resolveFile(jobId, "audio.mp3")

        source.copyTo(target, overwrite = true)

        return target.absolutePath
    }

    private fun resolveFile(jobId: String, fileName: String): File {
        val dir = File("$baseDir/$jobId")

        if (!dir.exists()) {
            dir.mkdirs()
        }

        return File(dir, fileName)
    }

    private fun resolveAssetFile(jobId: String, assetType: String, fileName: String): File {

        val dir = File("$baseDir/$jobId/assets/$assetType")

        if (!dir.exists()) {
            dir.mkdirs()
        }

        return File(dir, fileName)
    }

    fun saveAsset(jobId: String, assetType: String, sourcePath: String, fileName: String): String {

        val source = File(sourcePath)

        require(source.exists()) {
            "Asset source file does not exist: $sourcePath"
        }

        val target = resolveAssetFile(
            jobId = jobId,
            assetType = assetType,
            fileName = fileName
        )

        source.copyTo(
            target,
            overwrite = true
        )

        return target.absolutePath
    }

    fun saveUploadedMedia(jobId: String, source: java.io.InputStream, originalName: String): String {
        val extension = originalName.substringAfterLast('.', "").lowercase()
            .takeIf { it.matches(Regex("[a-z0-9]{1,12}")) }
            ?.let { ".$it" } ?: ".media"
        val target = resolveFile(jobId, "source$extension")
        source.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
        require(target.length() > 0) { "Uploaded file is empty" }
        return target.absolutePath
    }

    fun deleteJobFiles(jobId: String, assetIds: List<String> = emptyList()) {
        require(jobId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid jobId" }
        val jobsRoot = File(baseDir).absoluteFile.normalize()
        require(!java.nio.file.Files.isSymbolicLink(jobsRoot.toPath())) { "Refusing to delete through a symbolic-link root" }
        val target = File(jobsRoot, jobId).absoluteFile.normalize()
        require(target.parentFile == jobsRoot && target.name == jobId) { "Job path escapes storage root" }
        if (target.exists()) {
            require(!java.nio.file.Files.isSymbolicLink(target.toPath())) { "Refusing to delete a symbolic link" }
            target.walkTopDown().filter { java.nio.file.Files.isSymbolicLink(it.toPath()) }
                .forEach { throw IllegalStateException("Refusing to delete a job directory containing symbolic links") }
            if (!target.deleteRecursively()) throw IllegalStateException("Could not delete local files for job $jobId")
        }

        val videoRoot = File(jobsRoot.parentFile, "video").absoluteFile.normalize()
        if (!java.nio.file.Files.isSymbolicLink(videoRoot.toPath())) {
            videoRoot.listFiles()?.filter { it.isFile && it.name.startsWith("$jobId.") }?.forEach { file ->
                require(!java.nio.file.Files.isSymbolicLink(file.toPath())) { "Refusing to delete a symbolic link" }
                if (!file.delete()) throw IllegalStateException("Could not delete original media file ${file.name}")
            }
        }

        val transcriptionRoot = File(jobsRoot.parentFile, "transcription").absoluteFile.normalize()
        if (!java.nio.file.Files.isSymbolicLink(transcriptionRoot.toPath())) {
            val jobTranscriptions = File(transcriptionRoot, jobId).absoluteFile.normalize()
            require(jobTranscriptions.parentFile == transcriptionRoot && jobTranscriptions.name == jobId) {
                "Transcription path escapes storage root"
            }
            if (jobTranscriptions.exists()) {
                require(!java.nio.file.Files.isSymbolicLink(jobTranscriptions.toPath())) {
                    "Refusing to delete a symbolic link"
                }
                jobTranscriptions.walkTopDown()
                    .filter { java.nio.file.Files.isSymbolicLink(it.toPath()) }
                    .forEach { throw IllegalStateException("Refusing to delete a transcription directory containing symbolic links") }
                if (!jobTranscriptions.deleteRecursively()) {
                    throw IllegalStateException("Could not delete transcriptions for job $jobId")
                }
            }

            val knownTranscriptionExtensions = setOf("txt", "json", "srt", "vtt", "tsv")
            transcriptionRoot.listFiles()?.filter { file ->
                file.isFile && (file.nameWithoutExtension == jobId ||
                    file.nameWithoutExtension.startsWith("$jobId-") ||
                    file.nameWithoutExtension.startsWith("${jobId}_")) &&
                    file.extension.lowercase() in knownTranscriptionExtensions
            }?.forEach { file ->
                require(!java.nio.file.Files.isSymbolicLink(file.toPath())) { "Refusing to delete a symbolic link" }
                if (!file.delete()) throw IllegalStateException("Could not delete transcription file ${file.name}")
            }
        }

        val tempRoot = File(jobsRoot.parentFile, "temp").absoluteFile.normalize()
        if (!java.nio.file.Files.isSymbolicLink(tempRoot.toPath())) {
            val safeIds = assetIds.map { it.replace(Regex("[^A-Za-z0-9_-]"), "_") }
            tempRoot.listFiles()?.filter { file ->
                file.name.matches(Regex("audio-${Regex.escape(jobId)}.*\\.mp3")) ||
                    safeIds.any { safeId -> file.name.matches(Regex("browser-playback-${Regex.escape(safeId)}-[0-9]+-[0-9]+\\.mp4")) }
            }?.forEach { file ->
                require(!java.nio.file.Files.isSymbolicLink(file.toPath())) { "Refusing to delete a symbolic link" }
                if (!file.delete()) throw IllegalStateException("Could not delete playback cache file ${file.name}")
            }
        }
    }

    fun localThumbnailFile(jobId: String): File =
        resolveFile(jobId, "thumbnail.jpg")
}
