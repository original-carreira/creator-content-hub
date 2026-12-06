package com.creatorcontenthub.application.port

import java.io.File

interface LocalMediaAudioTrackInspector {
    fun hasAudioTrack(file: File): Boolean
}
