package com.coveplayer.client

internal class PlaybackProgress {
    private var naturalMs = 0L
    private var previousPosition = -1L
    private var previousTime = 0L
    private var creditsSkipped = false
    var ended = false
        private set

    fun sample(position: Long, now: Long, speed: Float) {
        val delta = position - previousPosition
        if (previousPosition >= 0 && delta in 0..((now - previousTime) * speed + 1500).toLong()) {
            naturalMs += delta
        } else naturalMs = 0L
        previousPosition = position
        previousTime = now
    }

    fun seeked() {
        naturalMs = 0L
        previousPosition = -1L
    }

    fun end(skippedCredits: Boolean) {
        creditsSkipped = skippedCredits
        ended = skippedCredits || naturalMs > 0L
    }

    data class Stop(val position: Long, val completed: Boolean, val syncCompleted: Boolean, val action: String)

    fun stop(position: Long, duration: Long, threshold: Int?, seekable: Boolean, failed: Boolean): Stop {
        if (failed || duration <= 0) return Stop(position, false, false, "pause")
        if (creditsSkipped) return Stop(duration, true, true, "stop")
        // 自定义阈值只影响本机续播，不能触发连播或替用户标记远端已看。
        val completed = ended || if (threshold == null) {
            position >= duration - 2000L && naturalMs > 0
        } else {
            position * 100 >= duration * threshold && naturalMs >= minOf(10_000L, duration / 10) && seekable
        }
        val syncCompleted = ended || completed && threshold == null
        return Stop(position, completed, syncCompleted, if (naturalMs == 0L) "pause" else "stop")
    }
}
