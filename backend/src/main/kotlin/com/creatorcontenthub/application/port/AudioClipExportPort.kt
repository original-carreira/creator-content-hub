package com.creatorcontenthub.application.port

import java.io.File

interface AudioClipExportPort {
    suspend fun export(
        sourceAudio: File,
        startTime: Double,
        endTime: Double
    ): File
}
