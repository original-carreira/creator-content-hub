package com.creatorcontenthub.infrastructure.storage

import java.io.File

/** Shared layout for all application-owned local media and job files. */
data class StoragePaths(val root: File) {
    val jobs: File get() = File(root, "jobs")
    val audio: File get() = File(root, "audio")
    val transcription: File get() = File(root, "transcription")
    val temp: File get() = File(root, "temp")
    val video: File get() = File(root, "video")

    companion object {
        const val DEFAULT_ROOT = "C:\\creator-content-hub-data"

        fun configured(environmentValue: String?, configValue: String?): StoragePaths {
            val configuredRoot = environmentValue?.takeIf { it.isNotBlank() }
                ?: configValue?.takeIf { it.isNotBlank() }
                ?: DEFAULT_ROOT
            return StoragePaths(File(configuredRoot).absoluteFile.normalize())
        }
    }
}
