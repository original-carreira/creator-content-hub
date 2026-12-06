package com.creatorcontenthub.infrastructure.storage

import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Properties
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecoverableJobDeletionTest {
    @Test
    fun `rollback restores every staged file`() {
        val root = Files.createTempDirectory("job-delete-rollback").toFile()
        try {
            val source = File(root, "jobs/job-a/source.mkv").apply { parentFile.mkdirs(); writeText("original") }
            val storage = FileStorageService(File(root, "jobs").absolutePath)
            val staged = storage.stageJobFilesForDeletion("job-a")
            assertFalse(source.exists())
            staged.rollback()
            assertTrue(source.readText() == "original")
            assertTrue(File(root, ".job-deletion-recovery").listFiles().isNullOrEmpty())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun `database existence restores pending deletion and absent row purges it`() {
        val root = Files.createTempDirectory("job-delete-recovery").toFile()
        try {
            val source = File(root, "jobs/job-a/source.mkv").apply { parentFile.mkdirs(); writeText("original") }
            val storage = FileStorageService(File(root, "jobs").absolutePath)
            createInterruptedDeletion(root, "job-a", source)
            assertTrue(storage.recoverPendingJobDeletions { true }.contains("job-a"))
            assertTrue(source.readText() == "original")
            createInterruptedDeletion(root, "job-a", source)
            assertTrue(storage.recoverPendingJobDeletions { false }.contains("job-a"))
            assertFalse(source.exists())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun `active readers block deletion until released`() {
        val root = Files.createTempDirectory("job-delete-lease").toFile()
        try {
            val source = File(root, "jobs/job-a/source.mkv").apply { parentFile.mkdirs(); writeText("original") }
            val storage = FileStorageService(File(root, "jobs").absolutePath)
            val lease = ActiveFileLeases.acquire(source)!!
            assertTrue(runCatching { storage.stageJobFilesForDeletion("job-a") }.exceptionOrNull() is FileInUseException)
            lease.close()
            storage.stageJobFilesForDeletion("job-a").rollback()
            assertTrue(source.exists())
        } finally { root.deleteRecursively() }
    }

    private fun createInterruptedDeletion(root: File, jobId: String, source: File) {
        val transaction = File(root, ".job-deletion-recovery/pending-$jobId-test")
        val staged = File(transaction, "payload/0").apply { parentFile.mkdirs() }
        check(source.renameTo(staged))
        val manifest = Properties().apply {
            setProperty("jobId", jobId)
            setProperty("moveCount", "1")
            setProperty("source.0", "jobs/$jobId/source.mkv")
            setProperty("staged.0", ".job-deletion-recovery/pending-$jobId-test/payload/0")
        }
        transaction.resolve("manifest.properties").outputStream().use { manifest.store(it, "interrupted test") }
    }
}
