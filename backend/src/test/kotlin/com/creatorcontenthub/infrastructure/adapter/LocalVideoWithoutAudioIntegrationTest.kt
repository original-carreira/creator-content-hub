package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.infrastructure.storage.FileStorageService
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalVideoWithoutAudioIntegrationTest {

    @Test
    fun `inspects both audio variants converts avi and exports a silent clip`() = runBlocking {
        assumeTrue(commandWorks("ffmpeg", "-version") && commandWorks("ffprobe", "-version"))
        val root = Files.createTempDirectory("cch-local-media-test").toFile()
        try {
            val silentAvi = File(root, "silent.avi")
            val silentMpeg = File(root, "silent.mpg")
            val audioMp4 = File(root, "with-audio.mp4")
            runCommand(
                "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "color=c=black:s=128x72:r=10", "-t", "2",
                "-an", "-c:v", "mpeg2video", "-f", "mpeg", silentMpeg.absolutePath
            )
            runCommand(
                "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "color=c=black:s=128x72:r=10", "-t", "1",
                "-an", "-c:v", "mpeg4", silentAvi.absolutePath
            )
            runCommand(
                "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "color=c=black:s=128x72:r=10",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100", "-t", "1",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", audioMp4.absolutePath
            )

            val inspector = FFprobeLocalMediaInspector()
            val silentInfo = inspector.inspect(silentAvi)
            val silentMpegInfo = inspector.inspect(silentMpeg)
            val audioInfo = inspector.inspect(audioMp4)
            assertTrue(silentInfo.hasVisualVideo)
            assertFalse(silentInfo.hasAudio)
            assertFalse(silentInfo.audioDecodeSamplePassed)
            assertTrue(silentMpegInfo.hasVisualVideo)
            assertFalse(silentMpegInfo.hasAudio)
            assertTrue(audioInfo.hasVisualVideo)
            assertTrue(audioInfo.hasAudio)
            assertTrue(audioInfo.audioDecodeSamplePassed)

            val temp = File(root, "temp")
            val playback = BrowserPlaybackCompatibilityAdapter(temp).resolvePlaybackFile(silentAvi, "silent-asset")
            assertTrue(playback.isFile && playback.length() > 0L)
            val playbackInfo = inspector.inspect(playback)
            assertTrue(playbackInfo.hasVisualVideo)
            assertFalse(playbackInfo.hasAudio)
            assertTrue(silentAvi.isFile, "playback conversion must preserve the original")

            val mpegPlayback = BrowserPlaybackCompatibilityAdapter(temp).resolvePlaybackFile(silentMpeg, "silent-mpeg")
            assertTrue(mpegPlayback.isFile && mpegPlayback.length() > 0L)
            assertFalse(inspector.inspect(mpegPlayback).hasAudio)
            assertTrue(silentMpeg.isFile, "MPEG playback conversion must preserve the original")

            val exported = FFmpegVideoClipExportAdapter(temp).export(silentAvi, 0.0, 0.7)
            val exportedInfo = inspector.inspect(exported)
            assertTrue(exportedInfo.hasVisualVideo)
            assertFalse(exportedInfo.hasAudio)

            val storage = FileStorageService(File(root, "storage").absolutePath)
            val generatedAudio = FFmpegAudioGenerationAdapter(storage, temp, processTimeoutSeconds = 20)
                .generateAudio(audioMp4.absolutePath, "audio-sample")
            assertTrue(File(generatedAudio).isFile && File(generatedAudio).length() > 0L)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun commandWorks(vararg command: String): Boolean = runCatching {
        ProcessBuilder(command.toList()).redirectErrorStream(true).start().waitFor(10, TimeUnit.SECONDS)
    }.getOrDefault(false)

    private fun runCommand(vararg command: String) {
        val process = ProcessBuilder(command.toList()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) {
            "${command.first()} failed: $output"
        }
    }
}
