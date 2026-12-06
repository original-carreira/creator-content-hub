package com.creatorcontenthub.infrastructure.adapter

import com.creatorcontenthub.infrastructure.storage.FileStorageService
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FFmpegAudioGenerationLifecycleTest {

    @Test
    fun `timeout terminates process and removes temporary output`() = runBlocking {
        assertTerminationAndCleanup(timeout = true)
    }

    @Test
    fun `coroutine cancellation terminates process and removes temporary output`() = runBlocking {
        assertTerminationAndCleanup(timeout = false)
    }

    @Test
    fun `real ffmpeg process is stopped on timeout and cancellation`() = runBlocking {
        val ffmpegAvailable = runCatching {
            val probe = ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start()
            probe.inputStream.close()
            probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0
        }.getOrDefault(false)
        org.junit.Assume.assumeTrue(ffmpegAvailable)
        assertRealFfmpegTermination(timeout = true)
        assertRealFfmpegTermination(timeout = false)
    }

    private suspend fun CoroutineScope.assertRealFfmpegTermination(timeout: Boolean) {
        val root = Files.createTempDirectory("cch-real-ffmpeg-lifecycle").toFile()
        try {
            val source = File(root, "source.mp4").apply { writeBytes(byteArrayOf(1)) }
            var process: Process? = null
            val adapter = FFmpegAudioGenerationAdapter(
                fileStorageService = FileStorageService(File(root, "storage").absolutePath),
                tempDirectory = File(root, "temp"),
                processTimeoutSeconds = if (timeout) 1 else 60,
                processStarter = { command ->
                    ProcessBuilder(
                        "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error",
                        "-f", "s16le", "-ar", "44100", "-ac", "2", "-i", "pipe:0",
                        "-f", "mp3", "-y", command.last()
                    ).redirectErrorStream(true).start().also { process = it }
                }
            )

            if (timeout) {
                assertFailsWith<TimeoutException> { adapter.generateAudio(source.absolutePath, "real-timeout") }
            } else {
                val task = launch { adapter.generateAudio(source.absolutePath, "real-cancel") }
                delay(500)
                task.cancelAndJoin()
            }

            assertFalse(process?.isAlive ?: true, "real FFmpeg process must not survive timeout/cancellation")
            assertTrue(File(root, "temp").listFiles().isNullOrEmpty(), "temporary MP3 must be removed")
        } finally {
            root.deleteRecursively()
        }
    }

    private suspend fun CoroutineScope.assertTerminationAndCleanup(timeout: Boolean) {
        val root = Files.createTempDirectory("cch-ffmpeg-lifecycle").toFile()
        try {
            val source = File(root, "source.mp4").apply { writeBytes(byteArrayOf(1)) }
            val process = HangingProcess()
            val adapter = FFmpegAudioGenerationAdapter(
                fileStorageService = FileStorageService(File(root, "storage").absolutePath),
                tempDirectory = File(root, "temp"),
                processTimeoutSeconds = if (timeout) 1 else 60,
                processStarter = { process }
            )

            if (timeout) {
                assertFailsWith<TimeoutException> { adapter.generateAudio(source.absolutePath, "timeout-job") }
            } else {
                val task = launch { adapter.generateAudio(source.absolutePath, "cancel-job") }
                delay(300)
                task.cancelAndJoin()
            }

            assertTrue(process.destroyCalled.get(), "graceful termination should be requested")
            assertTrue(process.forceCalled.get(), "the unresponsive process should be forcibly terminated")
            assertFalse(process.isAlive, "child process must not survive timeout/cancellation")
            assertTrue(File(root, "temp").listFiles().isNullOrEmpty(), "temporary MP3 must be removed")
        } finally {
            root.deleteRecursively()
        }
    }

    private class HangingProcess : Process() {
        private val alive = AtomicBoolean(true)
        val destroyCalled = AtomicBoolean(false)
        val forceCalled = AtomicBoolean(false)
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int { while (alive.get()) Thread.sleep(10); return 137 }
        override fun exitValue(): Int { if (alive.get()) throw IllegalThreadStateException(); return 137 }
        override fun destroy() { destroyCalled.set(true) }
        override fun destroyForcibly(): Process { forceCalled.set(true); alive.set(false); return this }
        override fun isAlive(): Boolean = alive.get()
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (alive.get()) Thread.sleep(minOf(unit.toMillis(timeout), 25L).coerceAtLeast(1L))
            return !alive.get()
        }
    }
}
