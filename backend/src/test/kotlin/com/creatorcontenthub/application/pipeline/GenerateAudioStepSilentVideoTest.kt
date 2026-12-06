package com.creatorcontenthub.application.pipeline

import com.creatorcontenthub.application.port.*
import com.creatorcontenthub.application.service.AssetRegistrationService
import com.creatorcontenthub.domain.model.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class GenerateAudioStepSilentVideoTest {

    @Test
    fun `local video without audio completes without audio transcription or summary assets`() = runBlocking {
        val repo = RecordingJobRepository()
        val assets = RecordingAssetRepository()
        val source = File("silent-source.mp4").absolutePath
        var audioGenerationCalled = false
        val step = GenerateAudioStep(
            audioGenerationPort = object : AudioGenerationPort {
                override suspend fun generateAudio(videoPath: String, jobId: String): String {
                    audioGenerationCalled = true
                    error("Audio generation must be skipped for silent video")
                }
            },
            jobRepository = repo,
            assetRegistrationService = AssetRegistrationService(assets),
            localMediaAudioTrackInspector = object : LocalMediaAudioTrackInspector {
                override fun hasAudioTrack(file: File) = false
            }
        )
        val initial = JobState.started(1_000L, null).copy(
            source = JobSource.LOCAL,
            stage = JobStage.DOWNLOADED,
            videoPath = source
        )

        val completed = step.execute("silent-job", initial)

        assertEquals(JobStatus.DONE, completed.status)
        assertEquals(JobStage.COMPLETED, completed.stage)
        assertEquals(source, completed.videoPath)
        assertNull(completed.audioPath)
        assertNull(completed.transcription)
        assertNull(completed.summary)
        assertEquals(completed, repo.updated)
        assertEquals(0, assets.created.size)
        assertEquals(false, audioGenerationCalled)
    }

    @Test
    fun `local video with audio continues through existing audio generation path`() = runBlocking {
        val repo = RecordingJobRepository()
        val assets = RecordingAssetRepository()
        val generatedAudio = File("generated-audio.mp3").absolutePath
        var audioGenerationCalled = false
        val step = GenerateAudioStep(
            audioGenerationPort = object : AudioGenerationPort {
                override suspend fun generateAudio(videoPath: String, jobId: String): String {
                    audioGenerationCalled = true
                    return generatedAudio
                }
            },
            jobRepository = repo,
            assetRegistrationService = AssetRegistrationService(assets),
            localMediaAudioTrackInspector = object : LocalMediaAudioTrackInspector {
                override fun hasAudioTrack(file: File) = true
            }
        )
        val initial = JobState.started(1_000L, null).copy(
            source = JobSource.LOCAL,
            stage = JobStage.DOWNLOADED,
            videoPath = File("source-with-audio.mp4").absolutePath
        )

        val updated = step.execute("audio-job", initial)

        assertEquals(true, audioGenerationCalled)
        assertEquals(JobStage.AUDIO_GENERATED, updated.stage)
        assertEquals(generatedAudio, updated.audioPath)
        assertSame(AssetType.AUDIO, assets.created.single().assetType)
    }

    private class RecordingJobRepository : JobRepository {
        var updated: JobState? = null
        override fun create(jobId: String, job: JobState) = Unit
        override fun update(jobId: String, job: JobState) { updated = job }
        override fun delete(jobId: String) = Unit
        override fun findById(jobId: String): JobState? = updated
        override fun updateStatus(jobId: String, status: JobStatus) = Unit
        override fun isCanceled(jobId: String) = false
        override fun markCanceledIfNotFinal(jobId: String) = false
        override fun findByVideoId(videoId: String): JobState? = null
        override fun findWithIdByVideoId(videoId: String): Pair<String, JobState>? = null
    }

    private class RecordingAssetRepository : AssetRepository {
        val created = mutableListOf<Asset>()
        override fun create(asset: Asset) { created += asset }
        override fun update(asset: Asset) = Unit
        override fun delete(assetId: String) = Unit
        override fun findById(assetId: String): Asset? = created.find { it.assetId == assetId }
        override fun findByJobId(jobId: String): List<Asset> = created.filter { it.jobId == jobId }
        override fun findByStoragePath(storagePath: String): Asset? = created.find { it.storagePath == storagePath }
    }
}
