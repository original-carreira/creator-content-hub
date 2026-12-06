package com.creatorcontenthub.infrastructure.storage

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID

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
        stageJobFilesForDeletion(jobId, assetIds).commit()
    }

    fun stageJobFilesForDeletion(jobId: String, assetIds: List<String> = emptyList()): StagedJobFileDeletion {
        require(jobId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid jobId" }
        val jobsRoot = File(baseDir).absoluteFile.normalize()
        val root = jobsRoot.parentFile.absoluteFile.normalize()
        require(!Files.isSymbolicLink(jobsRoot.toPath())) { "Refusing to delete through a symbolic-link root" }
        val targets = listJobFiles(root, jobsRoot, jobId, assetIds)
        val fileLease = ActiveFileLeases.acquireExclusive(targets)
            ?: throw FileInUseException("Job files are currently being streamed or processed")

        val recoveryRoot = File(root, ".job-deletion-recovery")
        if (Files.isSymbolicLink(recoveryRoot.toPath())) {
            fileLease.close()
            throw IOException("Refusing to use a symbolic-link recovery directory")
        }
        val transactionRoot = File(recoveryRoot, "pending-$jobId-${UUID.randomUUID()}")
        if (!transactionRoot.mkdirs()) {
            fileLease.close()
            throw IOException("Could not create a recoverable deletion workspace")
        }

        val moves = targets.mapIndexed { index, source ->
            DeletionMove(source, File(transactionRoot, "payload${File.separator}$index"), root.toPath().relativize(source.toPath()).toString())
        }
        val moved = mutableListOf<DeletionMove>()
        try {
            writeManifest(root, transactionRoot, jobId, moves)
            moves.forEach { entry ->
                entry.staged.parentFile.mkdirs()
                movePath(entry.source, entry.staged)
                moved += entry
            }
            return StagedJobFileDeletion(transactionRoot, moves, fileLease)
        } catch (exception: Exception) {
            val rollbackFailure = restoreStagedMoves(moved)
            if (rollbackFailure == null) transactionRoot.deleteRecursively()
            fileLease.close()
            if (rollbackFailure != null) exception.addSuppressed(rollbackFailure)
            throw IOException("Could not stage all files for Job deletion", exception)
        }
    }

    /** Repairs interrupted staging using the database row as the commit decision. */
    fun recoverPendingJobDeletions(jobExists: (String) -> Boolean): List<String> {
        val jobsRoot = File(baseDir).absoluteFile.normalize()
        val root = jobsRoot.parentFile.absoluteFile.normalize()
        val recoveryRoot = File(root, ".job-deletion-recovery")
        if (!recoveryRoot.isDirectory || Files.isSymbolicLink(recoveryRoot.toPath())) return emptyList()
        val recovered = mutableListOf<String>()
        recoveryRoot.listFiles()?.filter { it.isDirectory && it.name.startsWith("pending-") }?.forEach { transactionRoot ->
            try {
                val properties = Properties().apply { transactionRoot.resolve("manifest.properties").inputStream().use(::load) }
                val jobId = properties.getProperty("jobId") ?: throw IOException("Deletion manifest has no jobId")
                val moves = readManifest(root, transactionRoot, properties)
                if (jobExists(jobId)) restoreStagedMoves(moves)?.let { throw it }
                if (!transactionRoot.deleteRecursively()) throw IOException("Could not remove recovered deletion workspace")
                recovered += jobId
            } catch (_: Exception) {
                // Keep the manifest/payload for a later retry or manual recovery.
            }
        }
        return recovered
    }

    private fun listJobFiles(root: File, jobsRoot: File, jobId: String, assetIds: List<String>): List<File> {
        val paths = linkedSetOf<File>()
        fun add(path: File) {
            val normalized = path.absoluteFile.normalize()
            require(normalized.toPath().startsWith(root.toPath())) { "Deletion target escapes storage root" }
            var ancestor: File? = normalized
            while (ancestor != null && ancestor.toPath().startsWith(root.toPath())) {
                require(!Files.isSymbolicLink(ancestor.toPath())) { "Refusing to delete through a symbolic link" }
                if (ancestor == root) break
                ancestor = ancestor.parentFile
            }
            if (normalized.exists()) {
                if (normalized.isDirectory) {
                    normalized.walkTopDown().filter { Files.isSymbolicLink(it.toPath()) }
                        .forEach { throw IllegalStateException("Refusing to delete through a symbolic link") }
                } else require(!Files.isSymbolicLink(normalized.toPath())) { "Refusing to delete a symbolic link" }
                paths += normalized
            }
        }
        add(File(jobsRoot, jobId))
        File(root, "video").listFiles()?.filter { it.isFile && it.name.startsWith("$jobId.") }?.forEach(::add)
        File(root, "audio").listFiles()?.filter { it.isFile && (it.name.startsWith("$jobId.") || it.name.startsWith("${jobId}_")) }?.forEach(::add)
        val transcriptionRoot = File(root, "transcription")
        add(File(transcriptionRoot, jobId))
        val extensions = setOf("txt", "json", "srt", "vtt", "tsv")
        transcriptionRoot.listFiles()?.filter {
            it.isFile && (it.nameWithoutExtension == jobId || it.nameWithoutExtension.startsWith("$jobId-") ||
                it.nameWithoutExtension.startsWith("${jobId}_")) && it.extension.lowercase() in extensions
        }?.forEach(::add)
        val safeIds = assetIds.map { it.replace(Regex("[^A-Za-z0-9_-]"), "_") }
        File(root, "temp").listFiles()?.filter { file ->
            file.name.matches(Regex("audio-${Regex.escape(jobId)}.*\\.mp3")) ||
                safeIds.any { safeId -> file.name.matches(Regex("browser-playback-${Regex.escape(safeId)}-[0-9]+-[0-9]+\\.mp4")) }
        }?.forEach(::add)
        return paths.toList()
    }

    private fun writeManifest(root: File, transactionRoot: File, jobId: String, moves: List<DeletionMove>) {
        val properties = Properties().apply {
            setProperty("jobId", jobId)
            setProperty("moveCount", moves.size.toString())
            moves.forEachIndexed { index, entry ->
                setProperty("source.$index", entry.sourceRelative)
                setProperty("staged.$index", root.toPath().relativize(entry.staged.toPath()).toString())
            }
        }
        transactionRoot.resolve("manifest.properties").outputStream().use { properties.store(it, "Recoverable job file deletion") }
    }

    private fun readManifest(root: File, transactionRoot: File, properties: Properties): List<DeletionMove> {
        val count = properties.getProperty("moveCount")?.toIntOrNull() ?: throw IOException("Invalid deletion manifest")
        return (0 until count).map { index ->
            val relativeSource = properties.getProperty("source.$index") ?: throw IOException("Missing source path")
            val relativeStaged = properties.getProperty("staged.$index") ?: throw IOException("Missing staged path")
            val source = root.toPath().resolve(relativeSource).normalize()
            val staged = root.toPath().resolve(relativeStaged).normalize()
            if (!source.startsWith(root.toPath()) || !staged.startsWith(transactionRoot.toPath()) ||
                hasSymlinkAncestor(source, root.toPath()) || hasSymlinkAncestor(staged, transactionRoot.toPath())) {
                throw IOException("Deletion manifest path escapes its recovery root")
            }
            DeletionMove(source.toFile(), staged.toFile(), relativeSource)
        }
    }

    private fun hasSymlinkAncestor(path: java.nio.file.Path, root: java.nio.file.Path): Boolean {
        var current: java.nio.file.Path? = path
        while (current != null && current.startsWith(root)) {
            if (Files.isSymbolicLink(current)) return true
            if (current == root) return false
            current = current.parent
        }
        return true
    }
    fun localThumbnailFile(jobId: String): File =
        resolveFile(jobId, "thumbnail.jpg")
}

internal data class DeletionMove(val source: File, val staged: File, val sourceRelative: String)

class FileInUseException(message: String) : IllegalStateException(message)

class StagedJobFileDeletion internal constructor(
    private val transactionRoot: File,
    private val moves: List<DeletionMove>,
    private val fileLease: java.io.Closeable
) {
    private var finished = false

    @Synchronized
    fun rollback() {
        if (finished) return
        val failure = restoreStagedMoves(moves)
        val workspaceRemoved = failure == null && transactionRoot.deleteRecursively()
        fileLease.close()
        if (failure != null) throw failure
        if (!workspaceRemoved) throw IOException("Could not remove restored deletion workspace")
        finished = true
    }

    /** False leaves a manifest that startup can purge after confirming the database delete. */
    @Synchronized
    fun commit(): Boolean {
        if (finished) return !transactionRoot.exists()
        val removed = transactionRoot.deleteRecursively() || !transactionRoot.exists()
        finished = true
        fileLease.close()
        return removed
    }
}

private fun movePath(source: File, destination: File) {
    try {
        Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source.toPath(), destination.toPath())
    }
}

private fun restoreStagedMoves(moves: List<DeletionMove>): IOException? {
    var failure: IOException? = null
    moves.asReversed().forEach { entry ->
        if (!entry.staged.exists()) return@forEach
        try {
            if (entry.source.exists()) throw IOException("Refusing to overwrite during deletion recovery: ${entry.source}")
            entry.source.parentFile.mkdirs()
            movePath(entry.staged, entry.source)
        } catch (exception: Exception) {
            val wrapped = IOException("Could not restore ${entry.source}", exception)
            if (failure == null) failure = wrapped else failure!!.addSuppressed(wrapped)
        }
    }
    return failure
}
