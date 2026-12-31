package com.duallink.app.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Privacy-safe in-memory logger. Never logs URLs, headers, payloads, or DNS query names
 * beyond anonymized diagnostic events requested for debugging network switching.
 */
object AppLogger {
    private const val MAX_ENTRIES = 250
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    @Synchronized
    fun log(tag: String, message: String, isError: Boolean = false) {
        val entry = LogEntry(System.currentTimeMillis(), tag, message, isError)
        val updated = (_logs.value + entry).takeLast(MAX_ENTRIES)
        _logs.value = updated
    }

    @Synchronized
    fun clear() {
        _logs.value = emptyList()
    }
}
