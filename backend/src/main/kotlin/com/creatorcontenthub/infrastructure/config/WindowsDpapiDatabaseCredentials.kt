package com.creatorcontenthub.infrastructure.config

import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Reads a per-user DPAPI-encrypted credential file without putting secrets in IDE or Gradle settings. */
internal object WindowsDpapiDatabaseCredentials {
    private val mapper = ObjectMapper()

    fun readIfAvailable(): DatabaseCredentials? {
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return null

        val appData = System.getenv("APPDATA")?.takeIf(String::isNotBlank) ?: return null
        val helper = Paths.get(appData, "CreatorContentHub", "read-db-credentials.ps1")
        if (!Files.isRegularFile(helper)) return null
        val credentialFile = Paths.get(appData, "CreatorContentHub", "db-credentials.json")
        val systemRoot = System.getenv("SystemRoot")?.takeIf(String::isNotBlank) ?: "C:\\Windows"
        val powershell = Paths.get(systemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe")

        val process = ProcessBuilder(
            if (Files.isRegularFile(powershell)) powershell.toString() else "powershell.exe",
            "-NoLogo",
            "-NoProfile",
            "-NonInteractive",
            "-ExecutionPolicy",
            "Bypass",
            "-File",
            helper.toString()
        ).apply {
            environment()["CCH_DB_CREDENTIALS_FILE"] = credentialFile.toString()
        }.redirectErrorStream(true).start()

        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Timeout ao ler o cofre local DPAPI de credenciais PostgreSQL")
        }

        val output = process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText().trim() }
        if (process.exitValue() == 2) return null
        if (process.exitValue() != 0 || output.isBlank()) {
            error(
                "Não foi possível ler o cofre local DPAPI de credenciais PostgreSQL " +
                    "(código ${process.exitValue()}, saída vazia=${output.isBlank()})"
            )
        }

        val json = runCatching {
            String(Base64.getDecoder().decode(output), StandardCharsets.UTF_8)
        }.getOrElse {
            error("O cofre local DPAPI de credenciais PostgreSQL está inválido")
        }
        val payload = runCatching { mapper.readTree(json) }.getOrElse {
            error("O cofre local DPAPI de credenciais PostgreSQL está inválido")
        }

        val username = payload.path("username").asText().takeIf(String::isNotBlank)
            ?: error("O cofre local DPAPI não contém usuário PostgreSQL")
        val password = payload.path("password").asText().takeIf(String::isNotBlank)
            ?: error("O cofre local DPAPI não contém senha PostgreSQL")

        return DatabaseCredentials(username, password)
    }
}
