package com.github.darel919.hopbridge.setup

internal data class SetupObservationSnapshot(
    val generation: Long,
    val instructionsOpenedCount: Long,
    val pacResponseCount: Long,
    val lastInstructionsOpenedElapsedMillis: Long?,
    val lastPacResponseElapsedMillis: Long?,
) {
    companion object {
        fun empty(generation: Long) = SetupObservationSnapshot(
            generation = generation,
            instructionsOpenedCount = 0L,
            pacResponseCount = 0L,
            lastInstructionsOpenedElapsedMillis = null,
            lastPacResponseElapsedMillis = null,
        )
    }
}

internal class SetupSessionState(
    initialSnapshot: SetupSessionSnapshot,
    private val elapsedMillis: () -> Long,
) {
    private val lock = Any()
    private var currentSnapshot = initialSnapshot
    private var currentObservations = SetupObservationSnapshot.empty(initialSnapshot.generation)

    fun snapshot(): SetupSessionSnapshot = synchronized(lock) { currentSnapshot }

    fun observations(): SetupObservationSnapshot = synchronized(lock) { currentObservations }

    fun update(next: SetupSessionSnapshot): Boolean = synchronized(lock) {
        if (next.generation < currentSnapshot.generation) return false
        if (next.generation > currentSnapshot.generation) {
            currentObservations = SetupObservationSnapshot.empty(next.generation)
        }
        currentSnapshot = next
        true
    }

    fun recordInstructionsOpened(generation: Long) {
        synchronized(lock) {
            if (generation != currentSnapshot.generation) return
            currentObservations = currentObservations.copy(
                instructionsOpenedCount = increment(currentObservations.instructionsOpenedCount),
                lastInstructionsOpenedElapsedMillis = elapsedMillis(),
            )
        }
    }

    fun recordPacResponse(generation: Long) {
        synchronized(lock) {
            if (generation != currentSnapshot.generation) return
            currentObservations = currentObservations.copy(
                pacResponseCount = increment(currentObservations.pacResponseCount),
                lastPacResponseElapsedMillis = elapsedMillis(),
            )
        }
    }

    private fun increment(value: Long): Long = if (value == Long.MAX_VALUE) value else value + 1L
}
