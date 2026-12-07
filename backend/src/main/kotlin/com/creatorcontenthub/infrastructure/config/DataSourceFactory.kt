package com.creatorcontenthub.infrastructure.config

import com.creatorcontenthub.infrastructure.metrics.PrometheusRegistry
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.ktor.server.config.ApplicationConfig

object DataSourceFactory {

    fun create(config: ApplicationConfig): HikariDataSource {

        val jdbcUrl = System.getenv("DB_URL")
            ?.takeIf { it.isNotBlank() }
            ?: config.property("database.url").getString()

        val configuredUsername = config.propertyOrNull("database.user")?.getString()
        val configuredPassword = config.propertyOrNull("database.password")?.getString()
        val hasExternalCredentials = listOf(
            System.getenv("DB_USER"), configuredUsername,
            System.getenv("DB_PASSWORD"), configuredPassword
        ).any { it.isNullOrBlank() }
        val protectedCredentials = if (hasExternalCredentials) {
            WindowsDpapiDatabaseCredentials.readIfAvailable()
        } else {
            null
        }
        val credentials = DatabaseCredentialsResolver.resolve(
            environmentUsername = System.getenv("DB_USER"),
            configuredUsername = configuredUsername,
            environmentPassword = System.getenv("DB_PASSWORD"),
            configuredPassword = configuredPassword,
            protectedCredentials = protectedCredentials
        )

        val hikariConfig = HikariConfig().apply {
            this.jdbcUrl = jdbcUrl
            this.username = credentials.username
            this.password = credentials.password

            poolName = "creator-content-hub-pool"

            maximumPoolSize = 10
            minimumIdle = 2 // 🔥 importante para estabilidade
            connectionTimeout = 5000
            idleTimeout = 600000
            maxLifetime = 1800000

            isAutoCommit = true

            metricRegistry = PrometheusRegistry.registry

            initializationFailTimeout = -1

            validate()
        }

        return HikariDataSource(hikariConfig)
    }
}
