package io.nekohasekai.sagernet.simple.telemetry

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase

/** One row of a [TelemetrySql.query] result, columns by position. */
interface SqlRow {
    fun long(column: Int): Long
    fun string(column: Int): String?
}

/**
 * The few SQL calls [TelemetryStore] needs. On the device it is [SupportSql] over `telemetry.db`; the JVM tests run the
 * same statements on a real SQLite through JDBC. Keep the SQL within SQLite 3.9 (API 24): no UPSERT, no window
 * functions, no RETURNING.
 */
interface TelemetrySql {
    /** Runs one statement; returns the rows it changed (INSERT, UPDATE, DELETE), 0 for others. */
    fun execute(sql: String, vararg args: Any?): Int

    fun <T> query(sql: String, vararg args: Any?, row: (SqlRow) -> T): List<T>

    /** Runs [block] in one write transaction, taken at once (other writers of either process wait). */
    fun <T> transaction(block: () -> T): T
}

/** [TelemetrySql] over an open `telemetry.db`. */
class SupportSql(private val db: SupportSQLiteDatabase) : TelemetrySql {

    override fun execute(sql: String, vararg args: Any?): Int {
        val statement = db.compileStatement(sql)
        try {
            args.forEachIndexed { index, arg ->
                val position = index + 1
                when (arg) {
                    null -> statement.bindNull(position)
                    is Long -> statement.bindLong(position, arg)
                    is Int -> statement.bindLong(position, arg.toLong())
                    is Boolean -> statement.bindLong(position, if (arg) 1L else 0L)
                    else -> statement.bindString(position, arg.toString())
                }
            }
            return statement.executeUpdateDelete()
        } finally {
            statement.close()
        }
    }

    override fun <T> query(sql: String, vararg args: Any?, row: (SqlRow) -> T): List<T> {
        db.query(SimpleSQLiteQuery(sql, args)).use { cursor ->
            val result = ArrayList<T>(cursor.count.coerceAtLeast(0))
            val current = object : SqlRow {
                override fun long(column: Int): Long = cursor.getLong(column)
                override fun string(column: Int): String? =
                    if (cursor.isNull(column)) null else cursor.getString(column)
            }
            while (cursor.moveToNext()) result.add(row(current))
            return result
        }
    }

    override fun <T> transaction(block: () -> T): T {
        // beginTransaction() is BEGIN EXCLUSIVE: in WAL mode it takes the write lock at once (assumptions.md 2).
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }
}
