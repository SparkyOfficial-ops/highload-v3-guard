package io.highloadguard.store.pg

data class PostgresConfig(
    val jdbcUrl: String,
    val username: String,
    val password: String,
    val maxPoolSize: Int = 10,
    val connectionTimeoutMs: Long = 10_000L,
    val schemaName: String = "public",
) {
    init {
        require(jdbcUrl.isNotBlank()) { "jdbcUrl must not be blank" }
        require(maxPoolSize > 0) { "maxPoolSize must be > 0" }
        require(SCHEMA_NAME_PATTERN.matches(schemaName)) {
            "schemaName must be a valid SQL identifier, got '$schemaName'"
        }
    }

    companion object {
        private val SCHEMA_NAME_PATTERN = Regex("^[a-zA-Z_][a-zA-Z0-9_]*$")
    }
}
