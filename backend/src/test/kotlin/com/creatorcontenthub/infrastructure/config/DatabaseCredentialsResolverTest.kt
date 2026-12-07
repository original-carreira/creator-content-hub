package com.creatorcontenthub.infrastructure.config

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DatabaseCredentialsResolverTest {
    private val protected = DatabaseCredentials("protected-user", "protected-password")

    @Test
    fun `environment credentials take precedence over config and protected store`() {
        val result = DatabaseCredentialsResolver.resolve(
            environmentUsername = "env-user",
            configuredUsername = "config-user",
            environmentPassword = "env-password",
            configuredPassword = "config-password",
            protectedCredentials = protected
        )

        assertEquals(DatabaseCredentials("env-user", "env-password"), result)
    }

    @Test
    fun `configured credentials take precedence over protected store`() {
        val result = DatabaseCredentialsResolver.resolve(
            environmentUsername = null,
            configuredUsername = "config-user",
            environmentPassword = null,
            configuredPassword = "config-password",
            protectedCredentials = protected
        )

        assertEquals(DatabaseCredentials("config-user", "config-password"), result)
    }

    @Test
    fun `protected store supplies credentials when env and config are absent`() {
        val result = DatabaseCredentialsResolver.resolve(
            environmentUsername = null,
            configuredUsername = null,
            environmentPassword = null,
            configuredPassword = null,
            protectedCredentials = protected
        )

        assertEquals(protected, result)
    }

    @Test
    fun `missing password still fails without leaking values`() {
        val error = assertFailsWith<IllegalStateException> {
            DatabaseCredentialsResolver.resolve(
                environmentUsername = "env-user",
                configuredUsername = null,
                environmentPassword = null,
                configuredPassword = null,
                protectedCredentials = null
            )
        }

        assertEquals(
            "DB_PASSWORD ausente: configure DB_PASSWORD, database.password ou o cofre DPAPI local",
            error.message
        )
    }
}
