package com.creatorcontenthub.application.pipeline

import com.creatorcontenthub.application.dto.TranscriptionResult
import com.creatorcontenthub.application.dto.IngestionResult
import com.creatorcontenthub.application.dto.SummarizationResult
import com.creatorcontenthub.domain.exception.JobCanceledException
import com.creatorcontenthub.infrastructure.adapter.FFprobeLocalMediaInspector
import com.creatorcontenthub.infrastructure.runtime.RuntimeEventBus
import com.creatorcontenthub.infrastructure.adapter.WhisperTranscriptParser
import com.creatorcontenthub.infrastructure.storage.FileStorageService
import com.creatorcontenthub.application.port.*
import com.creatorcontenthub.application.service.AssetRegistrationService
import com.creatorcontenthub.domain.model.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import java.time.Instant
import kotlin.test.assertFailsWith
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

    @get:org.junit.Rule
    val temp = org.junit.rules.TemporaryFolder()

    @Test
    fun `verified empty speech keeps media and skips text assets while missing evidence fails`() = runBlocking {
        val repo = RecordingJobRepository()
        val assets = RecordingAssetRepository()
        var evidence: Transcript? = null
        val transcriber = object : TranscriptionPort {
            override fun transcribe(audioPath: String, jobId: String) =
                TranscriptionResult(text = "", transcript = evidence, durationMs = 1)
        }
        val step = TranscriptionStep(transcriber, repo, FileStorageService(temp.root.path), AssetRegistrationService(assets))
        val initial = JobState.started(1, "video-id").copy(
            stage = JobStage.AUDIO_GENERATED, audioPath = "audio.mp3", videoPath = "video.webm"
        )
        assertFailsWith<IllegalStateException> { step.execute("job", initial) }
        assertNull(repo.updated)
        evidence = WhisperTranscriptParser().parse("""{"text":"","segments":[]}""")
        val completed = step.execute("job", initial)
        assertEquals(true, completed.completedWithoutSpeech)
        assertEquals(completed, repo.updated)
        assertEquals(initial.audioPath, completed.audioPath)
        assertEquals(initial.videoPath, completed.videoPath)
        assertNull(completed.transcriptionPath)
        assertNull(completed.summaryPath)
        assertEquals(0, assets.created.size)
    }

    @Test
    fun `only a confirmed video stream without audio can skip audio preparation`() {
        val probe = FFprobeLocalMediaInspector()
        assertEquals(true, probe.audioTrackFromProbe("""{"streams":[{"codec_type":"audio"}]}"""))
        assertEquals(false, probe.audioTrackFromProbe(
            """{"streams":[{"codec_type":"video","disposition":{"attached_pic":0}}]}"""
        ))
        for (invalid in listOf("{}", """{"streams":[]}""",
            """{"streams":[{"codec_type":"video","disposition":{"attached_pic":1}}]}""")) {
            assertFailsWith<IllegalArgumentException> { probe.audioTrackFromProbe(invalid) }
        }
    }

    @Test
    fun `spoken content survives summary failure and resumes from the registered transcript`() = runBlocking {
        val repo = RecordingJobRepository()
        val assets = RecordingAssetRepository()
        val registry = AssetRegistrationService(assets)
        val storage = FileStorageService(temp.root.path)
        val transcript = Transcript("Uma fala", listOf(TranscriptSegment(0.0, 1.5, "Uma fala")))
        var summary = ""
        var hasAudio = true
        val processor = JobProcessor(repo, listOf(
            DownloadStep(object : VideoIngestionPort {
                override suspend fun ingest(url: String, jobId: String) = IngestionResult("$jobId.webm", "Title")
            }, repo, registry),
            GenerateAudioStep(object : AudioGenerationPort {
                override suspend fun generateAudio(videoPath: String, jobId: String) = "$jobId.mp3"
            }, repo, registry, object : LocalMediaAudioTrackInspector {
                override fun hasAudioTrack(file: File) = hasAudio
            }),
            TranscriptionStep(object : TranscriptionPort {
                override fun transcribe(audioPath: String, jobId: String) =
                    TranscriptionResult(transcript.text, transcript, durationMs = 1)
            }, repo, storage, registry),
            SummaryStep(object : SummarizationPort {
                override fun summarize(input: String): SummarizationResult {
                    assertEquals(transcript.text, input)
                    return SummarizationResult(summary, Instant.now(), false)
                }
            }, repo, storage, registry),
            FinalizeJobStep(repo)
        ), RuntimeEventBus())
        val initial = JobState.started(1, "video-id")
        assertFailsWith<IllegalStateException> { processor.process("speech", initial) }
        val checkpoint = requireNotNull(repo.updated)
        assertEquals(JobStage.TRANSCRIBED, checkpoint.stage)
        assertEquals(transcript, checkpoint.transcript)
        assertEquals(transcript.text, File(requireNotNull(checkpoint.transcriptionPath)).readText())
        assertEquals(listOf(AssetType.VIDEO, AssetType.AUDIO, AssetType.TRANSCRIPT), assets.created.map { it.assetType })

        summary = "Resumo"
        repo.canceled = true
        assertFailsWith<JobCanceledException> { processor.process("speech", checkpoint) }
        assertEquals(checkpoint, repo.updated)
        repo.canceled = false
        val done = processor.process("speech", checkpoint)
        assertEquals(JobStatus.DONE, done.status)
        assertEquals(JobStage.COMPLETED, done.stage)
        assertEquals(summary, File(requireNotNull(done.summaryPath)).readText())
        assertEquals(AssetType.SUMMARY, assets.created.last().assetType)
        assertEquals(4, assets.created.size)

        hasAudio = false
        val silent = processor.process("silent", initial)
        assertEquals(true, silent.completedWithoutAudio)
        assertEquals(AssetType.VIDEO, assets.findByJobId("silent").single().assetType)
    }

    @Test
    fun `registration failure cannot advance the persisted checkpoint`() = runBlocking {
        val repo = RecordingJobRepository()
        val step = DownloadStep(object : VideoIngestionPort {
            override suspend fun ingest(url: String, jobId: String) = IngestionResult("video.webm", null)
        }, repo, AssetRegistrationService(object : AssetRepository by RecordingAssetRepository() {
            override fun create(asset: Asset) = error("Registration failed")
        }))
        assertFailsWith<IllegalStateException> { step.execute("job", JobState.started(1, "video-id")) }
        assertNull(repo.updated)
    }

    private class RecordingJobRepository : JobRepository {
        var canceled = false
        var updated: JobState? = null
        override fun create(jobId: String, job: JobState) = Unit
        override fun update(jobId: String, job: JobState) { updated = job }
        override fun delete(jobId: String) = Unit
        override fun findById(jobId: String): JobState? = updated
        override fun updateStatus(jobId: String, status: JobStatus) = Unit
        override fun isCanceled(jobId: String) = canceled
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
