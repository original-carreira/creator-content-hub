package com.creatorcontenthub.infrastructure.config

internal data class DatabaseCredentials(
    val username: String,
    val password: String
)

internal object DatabaseCredentialsResolver {
    fun resolve(
        environmentUsername: String?,
        configuredUsername: String?,
        environmentPassword: String?,
        configuredPassword: String?,
        protectedCredentials: DatabaseCredentials?
    ): DatabaseCredentials {
        val username = environmentUsername.nonBlank()
            ?: configuredUsername.nonBlank()
            ?: protectedCredentials?.username.nonBlank()
            ?: error("DB_USER ausente: configure DB_USER, database.user ou o cofre DPAPI local")

        val password = environmentPassword.nonBlank()
            ?: configuredPassword.nonBlank()
            ?: protectedCredentials?.password.nonBlank()
            ?: error("DB_PASSWORD ausente: configure DB_PASSWORD, database.password ou o cofre DPAPI local")

        return DatabaseCredentials(username, password)
    }

    private fun String?.nonBlank(): String? = this?.takeIf(String::isNotBlank)
}
