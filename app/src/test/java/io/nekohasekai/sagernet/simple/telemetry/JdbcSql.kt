package io.nekohasekai.sagernet.simple.telemetry

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet

/**
 * [TelemetrySql] on a real SQLite file through JDBC (sqlite-jdbc), so the tests run the very statements the device runs.
 * Transactions nest like Android's: only the outermost one begins (IMMEDIATE, as Android's EXCLUSIVE in WAL mode) and
 * commits.
 */
class JdbcSql(file: File) : TelemetrySql, AutoCloseable {

    private val connection: Connection = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").apply {
        autoCommit = true
        createStatement().use { it.execute("PRAGMA journal_mode=WAL") }
        createStatement().use { it.execute("PRAGMA busy_timeout=2500") }
    }

    private var depth = 0

    private fun PreparedStatement.bind(args: Array<out Any?>) {
        args.forEachIndexed { index, arg ->
            when (arg) {
                null -> setObject(index + 1, null)
                is Long -> setLong(index + 1, arg)
                is Int -> setLong(index + 1, arg.toLong())
                is Boolean -> setLong(index + 1, if (arg) 1L else 0L)
                else -> setString(index + 1, arg.toString())
            }
        }
    }

    override fun execute(sql: String, vararg args: Any?): Int = connection.prepareStatement(sql).use { statement ->
        statement.bind(args)
        if (statement.execute()) 0 else statement.updateCount.coerceAtLeast(0)
    }

    override fun <T> query(sql: String, vararg args: Any?, row: (SqlRow) -> T): List<T> =
        connection.prepareStatement(sql).use { statement ->
            statement.bind(args)
            statement.executeQuery().use { results: ResultSet ->
                val current = object : SqlRow {
                    override fun long(column: Int): Long = results.getLong(column + 1)
                    override fun string(column: Int): String? = results.getString(column + 1)
                }
                val out = ArrayList<T>()
                while (results.next()) out.add(row(current))
                out
            }
        }

    override fun <T> transaction(block: () -> T): T {
        if (depth == 0) connection.createStatement().use { it.execute("BEGIN IMMEDIATE") }
        depth++
        var ok = false
        try {
            val result = block()
            ok = true
            return result
        } finally {
            depth--
            if (depth == 0) connection.createStatement().use { it.execute(if (ok) "COMMIT" else "ROLLBACK") }
        }
    }

    override fun close() = connection.close()
}
