package io.highloadguard.store.sqlite

import java.nio.file.Path

data class SqliteConfig(
    val dbPath: Path,
    val busyTimeoutMs: Int = 5_000,
    val synchronousFull: Boolean = true,
) {
    fun jdbcUrl(): String = "jdbc:sqlite:${dbPath.toAbsolutePath()}"
}
