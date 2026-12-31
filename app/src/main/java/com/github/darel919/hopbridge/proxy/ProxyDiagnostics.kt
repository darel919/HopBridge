package com.github.darel919.hopbridge.proxy

import java.util.ArrayDeque

internal class ProxyDiagnostics(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val counts = linkedMapOf<String, Long>()
    private val events = ArrayDeque<DiagnosticEvent>()

    @Synchronized
    fun record(category: String) {
        counts[category] = (counts[category] ?: 0L) + 1L
        if (events.size == MAX_EVENTS) events.removeFirst()
        events.addLast(DiagnosticEvent(nowMillis(), category))
    }

    @Synchronized
    fun snapshot(): ProxyDiagnosticSnapshot = ProxyDiagnosticSnapshot(counts.toMap(), events.toList())

    @Synchronized
    fun clear() {
        counts.clear()
        events.clear()
    }

    private companion object {
        const val MAX_EVENTS = 100
    }
}

internal data class DiagnosticEvent(
    val elapsedTimestamp: Long,
    val category: String,
)

internal data class ProxyDiagnosticSnapshot(
    val counts: Map<String, Long>,
    val events: List<DiagnosticEvent>,
)

internal object ProxyDiagnosticReport {
    private val safeCategory = Regex("[a-z][a-z0-9_]{0,63}")

    fun render(counts: Map<String, Long>): String = buildString {
        appendLine("HopBridge aggregate diagnostics")
        appendLine("Session event counts only; no request details or addresses are included.")
        val safeCounts = counts.entries
            .filter { safeCategory.matches(it.key) && it.value >= 0L }
            .sortedBy { it.key }
        if (safeCounts.isEmpty()) {
            appendLine("No proxy events recorded.")
        } else {
            safeCounts.forEach { (category, count) ->
                append(category.replace('_', ' ')).append(": ").append(count).appendLine()
            }
        }
    }
}
