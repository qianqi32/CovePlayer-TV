package com.coveplayer.client

import com.coveplayer.core.Event

interface CastSender {
    val active: Boolean
    fun send(
        url: String, title: String, positionMs: Long,
        ready: () -> Boolean, feedback: (String) -> Unit,
        progress: (Event, Long, Long, Boolean, Boolean) -> Unit
    )
    fun controls()
    fun cancelPending()
    fun close()
}
