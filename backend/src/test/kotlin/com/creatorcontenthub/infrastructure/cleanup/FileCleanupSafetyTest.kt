package com.creatorcontenthub.infrastructure.cleanup

import com.creatorcontenthub.infrastructure.storage.ActiveFileLeases
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class FileCleanupSafetyTest {
    @Test
    fun `cleanup only removes expired known temporary files that are not leased`() {
        val root = Files.createTempDirectory("safe-cleanup").toFile()
        try {
            val temp = File(root, "temp").apply { mkdirs() }
            val expired = File(temp, "audio-job-a.mp3").apply { writeText("temp") }
            val active = File(temp, "selection-clip-job-a.mp4").apply { writeText("active") }
            val unknown = File(temp, "keep-me.bin").apply { writeText("unknown") }
            val original = File(root, "audio/job-a.mp3").apply { parentFile.mkdirs(); writeText("original") }
            listOf(expired, active, unknown, original).forEach { it.setLastModified(System.currentTimeMillis() - 48 * 60 * 60 * 1000) }
            val lease = ActiveFileLeases.acquire(active)!!
            FileCleanupService(root.absolutePath, ttlHours = 1).cleanupNow()
            lease.close()
            assertFalse(expired.exists())
            assertTrue(active.exists())
            assertTrue(unknown.exists())
            assertTrue(original.exists())
        } finally { root.deleteRecursively() }
    }
}
