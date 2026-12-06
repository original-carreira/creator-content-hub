package com.creatorcontenthub.infrastructure.storage

import java.io.Closeable
import java.io.File
import java.nio.file.Path

/** Coordinates file readers/converters with cleanup and job deletion in this process. */
object ActiveFileLeases {
    private val readers = mutableMapOf<Path, Int>()
    private val exclusive = mutableSetOf<Path>()

    @Synchronized
    fun acquire(file: File): Closeable? {
        val path = normalized(file)
        if (exclusive.any { overlaps(path, it) }) return null
        readers[path] = (readers[path] ?: 0) + 1
        return Closeable { releaseReader(path) }
    }

    @Synchronized
    fun acquireExclusive(files: Collection<File>): Closeable? {
        val paths = files.map(::normalized).distinct()
        if (paths.any { path -> readers.keys.any { overlaps(path, it) } || exclusive.any { overlaps(path, it) } }) {
            return null
        }
        exclusive.addAll(paths)
        return Closeable {
            synchronized(this) { exclusive.removeAll(paths.toSet()) }
        }
    }

    @Synchronized
    fun isLeased(file: File): Boolean {
        val path = normalized(file)
        return readers.keys.any { overlaps(path, it) } || exclusive.any { overlaps(path, it) }
    }

    suspend fun <T> withLease(file: File, block: suspend () -> T): T {
        val lease = acquire(file) ?: throw FileInUseException("File is currently being removed")
        return try { block() } finally { lease.close() }
    }

    private fun releaseReader(path: Path) = synchronized(this) {
        val count = readers[path] ?: return@synchronized
        if (count <= 1) readers.remove(path) else readers[path] = count - 1
    }

    private fun normalized(file: File): Path = file.absoluteFile.toPath().normalize()

    private fun overlaps(first: Path, second: Path): Boolean =
        first == second || first.startsWith(second) || second.startsWith(first)
}
