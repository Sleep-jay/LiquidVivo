package com.example.liquidglass

import android.os.SystemClock

/** Short, bounded per-process timeline; no screenshot or notification content. */
internal object UnlockTrace {
    private var until = 0L
    private var started = 0L
    private var sequence = 0L
    private val lines = ArrayDeque<String>()
    private val times = LinkedHashMap<String, Long>()
    @Synchronized fun begin(reason: String) {
        val now = SystemClock.uptimeMillis()
        if (now > until) { lines.clear(); times.clear(); started = now; sequence++ }
        until = now + 4000L
        event("transition", { reason }, 0L)
    }
    @Synchronized fun event(key: String, detail: () -> String, interval: Long = 150L) {
        val now = SystemClock.uptimeMillis()
        if (now > until || until == 0L || now - (times[key] ?: -10000L) < interval) return
        if (times.size >= 64 && key !in times) times.remove(times.keys.first())
        times[key] = now
        val text = runCatching(detail).getOrElse { "detailFailure=${it.javaClass.simpleName}" }.take(650)
        lines.addLast("session=$sequence uptime=$now delta=${now - started} $key $text")
        while (lines.size > 96 || lines.sumOf { it.length } > 18000) lines.removeFirst()
    }
    @Synchronized fun snapshot(): String = "windowUntil=$until now=${SystemClock.uptimeMillis()} sampled=true\n" + lines.joinToString("\n")
}
