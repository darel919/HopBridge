package com.github.darel919.hopbridge.usage

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import java.util.Locale

internal enum class UsagePeriod {
    Session,
    Week,
    Month,
    AllTime,
}

internal data class UsageRow(
    val clientId: String,
    val clientLabel: String,
    val destination: String,
    val bytes: Long,
    val isLinked: Boolean = false,
    val memberClientIds: Set<String> = setOf(clientId),
)

internal data class FailureRow(
    val clientId: String,
    val clientLabel: String,
    val destination: String,
    val reason: String,
    val count: Long,
)

internal class TrafficHistory(context: Context) {
    private val database = TrafficDatabase(context.applicationContext)
    private val stateLock = Any()
    private val flushLock = Any()
    private val pendingUsage = LinkedHashMap<UsageKey, Long>()
    private val pendingFailures = LinkedHashMap<FailureKey, Long>()
    private val pendingLinks = LinkedHashMap<String, PendingLink>()
    private val overflowSessions = LinkedHashSet<String>()
    private var globalOverflowKey: UsageKey? = null
    private var linkGeneration = 0L

    fun record(session: String, peer: String, destination: String, bytes: Int) {
        if (bytes <= 0) return
        val safeSession = bounded(session, MAX_SESSION_LENGTH)
        val safePeer = bounded(peer, MAX_PEER_LENGTH)
        val safeDestination = bounded(destination, MAX_DESTINATION_LENGTH).lowercase(Locale.ROOT)
        if (safeSession.isEmpty() || safePeer.isEmpty() || safeDestination.isEmpty()) return
        val key = UsageKey(LocalDate.now().toString(), safeSession, safePeer, safeDestination)
        synchronized(stateLock) { addPendingUsage(key, bytes.toLong()) }
    }

    fun recordFailure(session: String, peer: String, destination: String, reason: String) {
        val safeSession = bounded(session, MAX_SESSION_LENGTH)
        val safePeer = bounded(peer, MAX_PEER_LENGTH)
        val safeDestination = bounded(destination, MAX_DESTINATION_LENGTH).lowercase(Locale.ROOT)
        val safeReason = bounded(reason, MAX_REASON_LENGTH)
        if (safeSession.isEmpty() || safePeer.isEmpty() || safeDestination.isEmpty() || safeReason.isEmpty()) return
        val key = FailureKey(LocalDate.now().toString(), safeSession, safePeer, safeDestination, safeReason)
        synchronized(stateLock) { addPendingFailure(key, 1L) }
    }

    fun rows(period: UsagePeriod, session: String?): List<UsageRow> {
        val safeSession = session?.let { bounded(it, MAX_SESSION_LENGTH) }
        if (period == UsagePeriod.Session && safeSession.isNullOrEmpty()) return emptyList()
        flush()
        val today = LocalDate.now()
        val startDay = when (period) {
            UsagePeriod.Session, UsagePeriod.AllTime -> null
            UsagePeriod.Week -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            UsagePeriod.Month -> today.withDayOfMonth(1)
        }
        val clauses = mutableListOf<String>()
        val arguments = mutableListOf<String>()
        if (startDay != null) {
            clauses += "u.day >= ?"
            arguments += startDay.toString()
        }
        if (period == UsagePeriod.Session) {
            clauses += "u.session_id = ?"
            arguments += checkNotNull(safeSession)
        }
        val selection = clauses.takeIf { it.isNotEmpty() }?.joinToString(" AND ")?.let { " WHERE $it" }.orEmpty()
        val sql = """SELECT u.client_id, u.peer, u.destination, u.bytes, l.label_key, l.label
            FROM traffic_daily u
            LEFT JOIN traffic_client_links l ON l.client_id = u.client_id$selection
            ORDER BY u.day ASC, u.client_id ASC, u.destination ASC""".trimIndent()
        return database.readableDatabase.rawQuery(sql, arguments.toTypedArray()).use { cursor ->
            aggregateRows(cursor, period)
        }
    }

    fun failureRows(period: UsagePeriod, session: String?): List<FailureRow> {
        val safeSession = session?.let { bounded(it, MAX_SESSION_LENGTH) }
        if (period == UsagePeriod.Session && safeSession.isNullOrEmpty()) return emptyList()
        flush()
        val today = LocalDate.now()
        val startDay = when (period) {
            UsagePeriod.Session, UsagePeriod.AllTime -> null
            UsagePeriod.Week -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            UsagePeriod.Month -> today.withDayOfMonth(1)
        }
        val clauses = mutableListOf<String>()
        val arguments = mutableListOf<String>()
        if (startDay != null) {
            clauses += "f.day >= ?"
            arguments += startDay.toString()
        }
        if (period == UsagePeriod.Session) {
            clauses += "f.session_id = ?"
            arguments += checkNotNull(safeSession)
        }
        val selection = clauses.takeIf { it.isNotEmpty() }?.joinToString(" AND ")?.let { " WHERE $it" }.orEmpty()
        val sql = """SELECT f.client_id, f.peer, f.destination, f.reason, f.count, l.label_key, l.label
            FROM traffic_failures f
            LEFT JOIN traffic_client_links l ON l.client_id = f.client_id$selection
            ORDER BY f.day ASC, f.client_id ASC, f.destination ASC""".trimIndent()
        return database.readableDatabase.rawQuery(sql, arguments.toTypedArray()).use { cursor ->
            aggregateFailureRows(cursor, period)
        }
    }

    fun flush() = synchronized(flushLock) {
        val batch = synchronized(stateLock) {
            val usage = LinkedHashMap(pendingUsage)
            val failures = LinkedHashMap(pendingFailures)
            val links = LinkedHashMap(pendingLinks)
            pendingUsage.clear()
            pendingFailures.clear()
            overflowSessions.clear()
            globalOverflowKey = null
            FlushBatch(usage, failures, links)
        }
        if (batch.usage.isEmpty() && batch.failures.isEmpty() && batch.links.isEmpty()) return@synchronized
        try {
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                batch.usage.forEach { (key, bytes) -> writeUsage(db, key, bytes) }
                batch.failures.forEach { (key, count) -> writeFailure(db, key, count) }
                batch.links.forEach { (clientId, link) -> writeLink(db, clientId, link) }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } catch (failure: Throwable) {
            synchronized(stateLock) {
                batch.usage.forEach { (key, bytes) -> addPendingUsage(key, bytes) }
                batch.failures.forEach { (key, count) -> addPendingFailure(key, count) }
            }
            throw failure
        }
        synchronized(stateLock) {
            batch.links.forEach { (clientId, link) ->
                if (pendingLinks[clientId]?.generation == link.generation) pendingLinks.remove(clientId)
            }
        }
    }

    fun link(clientId: String, label: String) = link(listOf(clientId), label)

    fun link(clientIds: Iterable<String>, label: String) {
        val safeClientIds = clientIds.mapNotNull { bounded(it, MAX_CLIENT_ID_LENGTH).takeIf(String::isNotEmpty) }.distinct()
        if (safeClientIds.isEmpty()) return
        val displayLabel = bounded(label, MAX_LABEL_LENGTH)
        val storedLabel = displayLabel.takeUnless(String::isBlank)
        val labelKey = storedLabel?.lowercase(Locale.ROOT)
        synchronized(stateLock) {
            val newCount = safeClientIds.count { it !in pendingLinks }
            if (pendingLinks.size + newCount > MAX_PENDING_LINKS) {
                throw IllegalStateException("Too many traffic history links are waiting to flush")
            }
            safeClientIds.forEach { safeClientId ->
                linkGeneration = if (linkGeneration == Long.MAX_VALUE) 1L else linkGeneration + 1L
                pendingLinks[safeClientId] = PendingLink(labelKey, storedLabel, linkGeneration)
            }
        }
    }

    private fun aggregateRows(cursor: Cursor, period: UsagePeriod): List<UsageRow> {
        val totals = LinkedHashMap<RowKey, MutableUsageRow>()
        while (cursor.moveToNext()) {
            val storedClientId = cursor.getString(0)
            val peer = cursor.getString(1)
            val destination = displayDestinationLabel(cursor.getString(2))
            val bytes = cursor.getLong(3)
            val labelKey = cursor.getString(4)
            val linkedLabel = cursor.getString(5)
            val isOverflow = peer == OVERFLOW_PEER
            val isLinked = !isOverflow && !labelKey.isNullOrBlank()
            val clientId = if (period == UsagePeriod.Session || !isLinked) {
                storedClientId
            } else {
                linkedClientId(checkNotNull(labelKey))
            }
            val clientLabel = if (isLinked) {
                linkedLabel?.takeIf(String::isNotBlank) ?: overflowLabel(peer)
            } else {
                overflowLabel(peer)
            }
            val rowKey = RowKey(clientId, destination)
            val existing = totals[rowKey]
            if (existing == null) {
                val members = if (isOverflow) linkedSetOf() else linkedSetOf(storedClientId)
                totals[rowKey] = MutableUsageRow(clientLabel, bytes.coerceAtLeast(0L), isLinked, members)
            } else {
                existing.bytes = saturatedAdd(existing.bytes, bytes.coerceAtLeast(0L))
                existing.isLinked = existing.isLinked || isLinked
                if (!isOverflow) existing.memberClientIds += storedClientId
            }
        }
        return totals.map { (key, value) ->
            UsageRow(
                clientId = key.clientId,
                clientLabel = value.clientLabel,
                destination = key.destination,
                bytes = value.bytes,
                isLinked = value.isLinked,
                memberClientIds = value.memberClientIds.toSet(),
            )
        }.sortedWith(compareByDescending<UsageRow> { it.bytes }.thenBy { it.clientLabel.lowercase(Locale.ROOT) }.thenBy { it.destination })
    }

    private fun addPendingUsage(key: UsageKey, bytes: Long) {
        val existing = pendingUsage[key]
        if (existing != null) {
            pendingUsage[key] = saturatedAdd(existing, bytes)
            return
        }
        if (key.session == GLOBAL_OVERFLOW_SESSION) {
            addGlobalOverflow(key, bytes)
            return
        }
        if (key.peer == OVERFLOW_PEER) {
            addSessionOverflow(key, bytes)
            return
        }
        if (pendingUsage.size < MAX_PENDING_EXACT_ROWS) {
            pendingUsage[key] = bytes
            return
        }
        addSessionOverflow(key.copy(peer = OVERFLOW_PEER, destination = OVERFLOW_DESTINATION), bytes)
    }

    private fun addSessionOverflow(key: UsageKey, bytes: Long) {
        val existing = pendingUsage[key]
        if (existing != null) {
            pendingUsage[key] = saturatedAdd(existing, bytes)
            return
        }
        if (overflowSessions.size < MAX_OVERFLOW_SESSIONS && pendingUsage.size < MAX_PENDING_ROWS - 1) {
            pendingUsage[key] = bytes
            overflowSessions += key.session
            return
        }
        addGlobalOverflow(UsageKey(key.day, GLOBAL_OVERFLOW_SESSION, OVERFLOW_PEER, OVERFLOW_DESTINATION), bytes)
    }

    private fun addGlobalOverflow(key: UsageKey, bytes: Long) {
        val existingKey = globalOverflowKey ?: pendingUsage.keys.firstOrNull { it.session == GLOBAL_OVERFLOW_SESSION }
        if (existingKey != null) {
            pendingUsage[existingKey] = saturatedAdd(pendingUsage.getValue(existingKey), bytes)
            globalOverflowKey = existingKey
        } else {
            pendingUsage[key] = bytes
            globalOverflowKey = key
        }
    }

    private fun aggregateFailureRows(cursor: Cursor, period: UsagePeriod): List<FailureRow> {
        val totals = LinkedHashMap<FailureRowKey, MutableFailureRow>()
        while (cursor.moveToNext()) {
            val storedClientId = cursor.getString(0)
            val peer = cursor.getString(1)
            val destination = cursor.getString(2)
            val reason = cursor.getString(3)
            val count = cursor.getLong(4)
            val labelKey = cursor.getString(5)
            val linkedLabel = cursor.getString(6)
            val isLinked = !labelKey.isNullOrBlank()
            val clientId = if (period == UsagePeriod.Session || !isLinked) {
                storedClientId
            } else {
                linkedClientId(checkNotNull(labelKey))
            }
            val clientLabel = if (isLinked) {
                linkedLabel?.takeIf(String::isNotBlank) ?: peer
            } else {
                peer
            }
            val rowKey = FailureRowKey(clientId, destination, reason)
            val existing = totals[rowKey]
            if (existing == null) {
                totals[rowKey] = MutableFailureRow(clientLabel, count.coerceAtLeast(0L))
            } else {
                existing.count = saturatedAdd(existing.count, count.coerceAtLeast(0L))
            }
        }
        return totals.map { (key, value) ->
            FailureRow(key.clientId, value.clientLabel, key.destination, key.reason, value.count)
        }.sortedWith(compareByDescending<FailureRow> { it.count }.thenBy { it.destination }.thenBy { it.reason })
    }

    private fun addPendingFailure(key: FailureKey, count: Long) {
        val existing = pendingFailures[key]
        if (existing != null) {
            pendingFailures[key] = saturatedAdd(existing, count)
            return
        }
        if (pendingFailures.size < MAX_PENDING_FAILURES) {
            pendingFailures[key] = count
        }
    }

    private fun writeUsage(db: SQLiteDatabase, key: UsageKey, bytes: Long) {
        db.execSQL(
            USAGE_UPSERT,
            arrayOf<Any>(key.day, key.session, key.peer, clientId(key.session, key.peer), key.destination, bytes),
        )
    }

    private fun writeFailure(db: SQLiteDatabase, key: FailureKey, count: Long) {
        db.execSQL(
            FAILURE_UPSERT,
            arrayOf<Any>(key.day, key.session, key.peer, clientId(key.session, key.peer), key.destination, key.reason, count),
        )
    }

    private fun writeLink(db: SQLiteDatabase, clientId: String, link: PendingLink) {
        if (link.labelKey == null || link.label == null) {
            db.delete(LINKS_TABLE, "client_id = ?", arrayOf(clientId))
            return
        }
        val values = ContentValues().apply {
            put("client_id", clientId)
            put("label_key", link.labelKey)
            put("label", link.label)
        }
        db.insertWithOnConflict(LINKS_TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private data class UsageKey(val day: String, val session: String, val peer: String, val destination: String)
    private data class FailureKey(val day: String, val session: String, val peer: String, val destination: String, val reason: String)
    private data class RowKey(val clientId: String, val destination: String)
    private data class FailureRowKey(val clientId: String, val destination: String, val reason: String)
    private data class PendingLink(val labelKey: String?, val label: String?, val generation: Long)
    private data class FlushBatch(
        val usage: Map<UsageKey, Long>,
        val failures: Map<FailureKey, Long>,
        val links: Map<String, PendingLink>,
    )
    private data class MutableUsageRow(
        val clientLabel: String,
        var bytes: Long,
        var isLinked: Boolean,
        val memberClientIds: LinkedHashSet<String>,
    )
    private data class MutableFailureRow(val clientLabel: String, var count: Long)

    private companion object {
        private const val LINKS_TABLE = "traffic_client_links"
        private const val MAX_SESSION_LENGTH = 128
        private const val MAX_PEER_LENGTH = 256
        private const val MAX_DESTINATION_LENGTH = 512
        private const val MAX_REASON_LENGTH = 64
        private const val MAX_CLIENT_ID_LENGTH = 128
        private const val MAX_LABEL_LENGTH = 80
        private const val MAX_PENDING_LINKS = 1024
        private const val MAX_PENDING_FAILURES = 1024
        private const val MAX_PENDING_ROWS = 4096
        private const val MAX_OVERFLOW_SESSIONS = 64
        private const val MAX_PENDING_EXACT_ROWS = MAX_PENDING_ROWS - MAX_OVERFLOW_SESSIONS - 1
        private const val OVERFLOW_PEER = "\u0000traffic-overflow-peer"
        private const val OVERFLOW_DESTINATION = "\u0000traffic-overflow-destination"
        private const val GLOBAL_OVERFLOW_SESSION = "\u0000traffic-overflow-session"
        private const val OVERFLOW_CLIENT_LABEL = "Other traffic"
        private const val OVERFLOW_DESTINATION_LABEL = "Other destinations"
        private const val USAGE_UPSERT = """INSERT INTO traffic_daily(day, session_id, peer, client_id, destination, bytes)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(day, session_id, peer, destination) DO UPDATE SET
            client_id = excluded.client_id,
            bytes = CASE
                WHEN traffic_daily.bytes > 9223372036854775807 - excluded.bytes THEN 9223372036854775807
                ELSE traffic_daily.bytes + excluded.bytes
            END"""
        private const val FAILURE_UPSERT = """INSERT INTO traffic_failures(day, session_id, peer, client_id, destination, reason, count)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(day, session_id, peer, destination, reason) DO UPDATE SET
            client_id = excluded.client_id,
            count = CASE
                WHEN traffic_failures.count > 9223372036854775807 - excluded.count THEN 9223372036854775807
                ELSE traffic_failures.count + excluded.count
            END"""

        private fun saturatedAdd(left: Long, right: Long): Long =
            if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right

        private fun bounded(value: String, maximumLength: Int): String =
            value.trim().replace("\u0000", "").take(maximumLength)

        private fun overflowLabel(peer: String): String =
            if (peer == OVERFLOW_PEER) OVERFLOW_CLIENT_LABEL else peer

        private fun displayDestinationLabel(destination: String): String =
            if (destination == OVERFLOW_DESTINATION) OVERFLOW_DESTINATION_LABEL else destination

        private fun clientId(session: String, peer: String): String =
            digest("$session\u0000$peer")

        private fun linkedClientId(labelKey: String): String =
            "linked:${digest(labelKey)}"

        private fun digest(value: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
            val alphabet = "0123456789abcdef"
            val output = CharArray(bytes.size * 2)
            bytes.forEachIndexed { index, byte ->
                val unsigned = byte.toInt() and 0xff
                output[index * 2] = alphabet[unsigned ushr 4]
                output[index * 2 + 1] = alphabet[unsigned and 0x0f]
            }
            return String(output)
        }
    }
}

private class TrafficDatabase(context: Context) : SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE traffic_daily(
                day TEXT NOT NULL,
                session_id TEXT NOT NULL,
                peer TEXT NOT NULL,
                client_id TEXT NOT NULL,
                destination TEXT NOT NULL,
                bytes INTEGER NOT NULL CHECK(bytes >= 0),
                PRIMARY KEY(day, session_id, peer, destination)
            )""".trimIndent(),
        )
        db.execSQL("CREATE INDEX traffic_daily_session_day ON traffic_daily(session_id, day)")
        db.execSQL(
            """CREATE TABLE traffic_client_links(
                client_id TEXT PRIMARY KEY NOT NULL,
                label_key TEXT NOT NULL,
                label TEXT NOT NULL
            )""".trimIndent(),
        )
        createFailuresTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createFailuresTable(db)
    }

    private fun createFailuresTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS traffic_failures(
                day TEXT NOT NULL,
                session_id TEXT NOT NULL,
                peer TEXT NOT NULL,
                client_id TEXT NOT NULL,
                destination TEXT NOT NULL,
                reason TEXT NOT NULL,
                count INTEGER NOT NULL CHECK(count >= 0),
                PRIMARY KEY(day, session_id, peer, destination, reason)
            )""".trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS traffic_failures_session_day ON traffic_failures(session_id, day)")
    }

    private companion object {
        private const val DATABASE_NAME = "traffic-history.db"
        private const val DATABASE_VERSION = 2
    }
}
