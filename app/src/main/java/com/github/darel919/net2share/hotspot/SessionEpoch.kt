package com.github.darel919.net2share.hotspot

internal class SessionEpoch {
    private var current = 0L

    fun advance(): Long {
        current += 1L
        return current
    }

    fun current(): Long = current

    fun isCurrent(candidate: Long): Boolean = candidate == current
}
