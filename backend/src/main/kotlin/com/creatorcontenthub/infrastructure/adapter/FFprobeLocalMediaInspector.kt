package com.creatorcontenthub.infrastructure.adapter

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import com.creatorcontenthub.application.port.LocalMediaAudioTrackInspector
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class LocalMediaInspection(
    val container: String,
    val containerDescription: String,
    val containerBrands: List<String>,
    val videoCodecs: List<String>,
    val audioCodecs: List<String>,
    val audioDecodeSamplePassed: Boolean,
    val hasVisualVideo: Boolean,
    val hasAudio: Boolean
)

class LocalMediaInspectionUnavailableException(message: String, cause: Throwable) : RuntimeException(message, cause)

class FFprobeLocalMediaInspector : LocalMediaAudioTrackInspector {

    override fun hasAudioTrack(file: File): Boolean {
        require(file.isFile && file.length() > 0L) { "O arquivo de mídia está ausente ou vazio." }
        val output = runCommand(
            command = listOf(
                "ffprobe", "-v", "error", "-show_entries", "stream=codec_type:stream_disposition=attached_pic", "-of", "json",
                file.absolutePath
            ),
            timeoutSeconds = 20,
            failureMessage = "Não foi possível identificar as faixas da mídia com FFprobe."
        )
        return audioTrackFromProbe(output)
    }

    internal fun audioTrackFromProbe(output: String): Boolean {
        val root = try { Json.parseToJsonElement(output).jsonObject }
        catch (_: Exception) { throw IllegalArgumentException("As faixas do arquivo não puderam ser identificadas.") }
        val streams = root["streams"]?.jsonArray.orEmpty().map { it.jsonObject }
        if (streams.any { it["codec_type"]?.jsonPrimitive?.content == "audio" }) return true
        require(streams.any {
            it["codec_type"]?.jsonPrimitive?.content == "video" &&
                it["disposition"]?.jsonObject?.get("attached_pic")?.jsonPrimitive?.content == "0"
        }) { "FFprobe não confirmou uma faixa de áudio ou vídeo visual." }
        return false
    }

    fun inspect(file: File): LocalMediaInspection {
        require(file.isFile && file.length() > 0L) {
            "O arquivo de mídia está ausente ou vazio."
        }

        val probeOutput = runCommand(
            command = listOf(
                "ffprobe", "-v", "error",
                "-show_entries", "format=format_name,format_long_name:format_tags=major_brand,compatible_brands",
                "-show_entries", "stream=codec_type,codec_name,codec_long_name,codec_tag_string:stream_disposition=attached_pic",
                "-of", "json", file.absolutePath
            ),
            timeoutSeconds = 20,
            failureMessage = "Não foi possível identificar o formato da mídia com FFprobe."
        )

        val root = try {
            Json.parseToJsonElement(probeOutput).jsonObject
        } catch (_: Exception) {
            throw IllegalArgumentException("O conteúdo do arquivo não pôde ser identificado como mídia válida.")
        }
        val format = root["format"]?.jsonObject
            ?: throw IllegalArgumentException("O container do arquivo não pôde ser identificado.")
        val container = format["format_name"]?.jsonPrimitive?.content
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("O container do arquivo não pôde ser identificado.")
        val description = format["format_long_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val tags = format["tags"]?.jsonObject
        val brands = listOf("major_brand", "compatible_brands")
            .mapNotNull { key -> tags?.get(key)?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } }
        val streams = root["streams"]?.jsonArray.orEmpty()
        val audio = streams.filter { it.jsonObject["codec_type"]?.jsonPrimitive?.content == "audio" }
        val video = streams.filter { stream ->
            val json = stream.jsonObject
            val isVideo = json["codec_type"]?.jsonPrimitive?.content == "video"
            val isEmbeddedCover =
                json["disposition"]?.jsonObject
                    ?.get("attached_pic")?.jsonPrimitive?.contentOrNull == "1"
            isVideo && !isEmbeddedCover
        }

        require(video.isNotEmpty() || audio.isNotEmpty()) {
            "Formato identificado ($container), mas o arquivo não contém faixa de áudio nem vídeo."
        }

        val audioCodecs = audio.mapNotNull { stream ->
            val codec = stream.jsonObject["codec_name"]?.jsonPrimitive?.contentOrNull
            val tag = stream.jsonObject["codec_tag_string"]?.jsonPrimitive?.contentOrNull
            when {
                !codec.isNullOrBlank() && !tag.isNullOrBlank() -> "$codec ($tag)"
                !codec.isNullOrBlank() -> codec
                else -> null
            }
        }
        require(audio.isEmpty() || audioCodecs.isNotEmpty()) {
            "Container identificado ($container), mas o codec de áudio não pôde ser identificado."
        }

        val audioDecodeSamplePassed = if (audio.isNotEmpty()) {
            val decodeOutput = runCommand(
                command = listOf(
                    "ffmpeg", "-hide_banner", "-loglevel", "error",
                    "-i", file.absolutePath,
                    "-map", "0:a:0", "-t", "1", "-f", "null", "-"
                ),
                timeoutSeconds = 20,
                failureMessage = "O FFmpeg não conseguiu verificar a faixa de áudio."
            )
            require(decodeOutput.isBlank()) {
                "Formato identificado ($container), mas o FFmpeg não conseguiu decodificar uma amostra de áudio: ${decodeOutput.take(500)}"
            }
            true
        } else false

        return LocalMediaInspection(
            container = container,
            containerDescription = description,
            containerBrands = brands,
            videoCodecs = video.mapNotNull { stream ->
                val json = stream.jsonObject
                val codec = json["codec_name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val tag = json["codec_tag_string"]?.jsonPrimitive?.contentOrNull
                if (tag.isNullOrBlank()) codec else "$codec ($tag)"
            },
            audioCodecs = audioCodecs,
            audioDecodeSamplePassed = audioDecodeSamplePassed,
            hasVisualVideo = video.isNotEmpty(),
            hasAudio = audio.isNotEmpty()
        )
    }

    private fun runCommand(
        command: List<String>,
        timeoutSeconds: Long,
        failureMessage: String
    ): String {
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (ex: Exception) {
            throw LocalMediaInspectionUnavailableException(
                "FFmpeg/FFprobe não está disponível para identificar e verificar a mídia.",
                ex
            )
        }

        val output = ByteArrayOutputStream()
        val reader = Thread {
            process.inputStream.use { it.copyTo(output) }
        }.apply {
            isDaemon = true
            start()
        }

        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1_000)
            throw IllegalArgumentException("$failureMessage A verificação excedeu ${timeoutSeconds}s.")
        }
        reader.join(1_000)

        val text = output.toString(StandardCharsets.UTF_8)
        require(process.exitValue() == 0) {
            "$failureMessage ${text.take(500)}".trim()
        }
        return text
    }
}
