package com.example.liquidglass

import android.os.SystemClock
import android.view.View
import java.util.WeakHashMap

/** Temporary device audit. Disabled unless explicitly enabled by the developer's adb property. */
internal object CardPerformanceAudit {
    private val getProperty by lazy {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
    }
    private var checked = -1000L
    private var active = false
    private var excluded = ""
    private var reported = 0L
    private val labels = WeakHashMap<View, String>()
    private class Counter(var calls: Long = 0, var nanos: Long = 0, var max: Long = 0, var pixels: Long = 0) {
        val location = IntArray(2)
        var width = 0
        var height = 0
    }
    private val counters = linkedMapOf<String, Counter>()
    private var profileRequest = ""
    private var profiling = false

    /** Developer-only, bounded 8s sampled trace; never starts during normal use. */
    private fun checkProfile(host: View) {
        if (android.app.Application.getProcessName() != "com.android.systemui" || profiling) return
        val request = runCatching { getProperty.invoke(null, "debug.liquidvivo.profile", "") as String }.getOrDefault("")
        if (request.isEmpty() || request == profileRequest || !request.matches(Regex("[a-zA-Z0-9_-]{1,32}"))) return
        profileRequest = request
        val directory = host.context.getExternalFilesDir(null) ?: return
        val file = java.io.File(directory, "liquidvivo-profile-$request.trace")
        runCatching {
            android.os.Debug.startMethodTracingSampling(file.absolutePath, 16 * 1024 * 1024, 2000)
            profiling = true
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try {
                    runCatching { android.os.Debug.stopMethodTracing() }
                        .onSuccess { HookGlassController.onLensDiag?.invoke("sample-profile complete path=${file.absolutePath}") }
                        .onFailure { HookGlassController.onLensDiag?.invoke("sample-profile stop failed ${it.javaClass.simpleName}") }
                } finally { profiling = false }
            }, 8000L)
        }.onFailure { HookGlassController.onLensDiag?.invoke("sample-profile failed ${it.javaClass.simpleName}:${it.message}") }
    }

    fun enabled(host: View): Boolean {
        if (host.context.packageName != "com.android.systemui" && host.context.packageName != "com.vivo.systemuiplugin") return false
        val now = SystemClock.uptimeMillis()
        if (now - checked >= 1000L) {
            checked = now
            active = runCatching { getProperty.invoke(null, "debug.liquidvivo.audit", "0") == "1" }.getOrDefault(false)
            if (active) checkProfile(host)
            val next = if (active) runCatching { getProperty.invoke(null, "debug.liquidvivo.audit.skip", "") as String }.getOrDefault("") else ""
            if (next != excluded) { excluded = next; counters.clear(); reported = now }
            if (reported == 0L) reported = now
        }
        return active
    }

    fun key(host: View): String = labels.getOrPut(host) {
        var current: View? = host
        val names = ArrayList<String>(10)
        repeat(10) { current?.let { view ->
            names += view.javaClass.simpleName
            runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()?.let(names::add)
            current = view.parent as? View
        } }
        val text = names.joinToString("/")
        val group = when {
            text.contains("FakeWifi") -> "detail-wifi"
            text.contains("Detail", true) -> "detail-other"
            text.contains("ConnectGroup") -> "wifi-group"
            text.contains("RingVibrate") -> "ringer-group"
            text.contains("Focus") -> "focus-group"
            text.contains("Brightness") -> "brightness"
            text.contains("QsVolume") -> "volume"
            text.contains("Music", true) || text.contains("music") -> "music"
            text.contains("connect_center") -> "connection"
            text.contains("flgc") -> "flashlight"
            text.contains("Tile") -> "tile-" + names.firstOrNull { it != "null" && !it.startsWith("Vivo") && it != "View" }.orEmpty()
            else -> "other-" + host.javaClass.simpleName
        }.take(60)
        group + "#" + Integer.toHexString(System.identityHashCode(host))
    }

    fun skip(key: String): Boolean = excluded.isNotEmpty() && (excluded == key || excluded == key.substringBefore('#') || excluded == "all")

    fun record(key: String, duration: Long, host: View) {
        val counter = counters.getOrPut(key) { Counter().also {
            host.getLocationOnScreen(it.location); it.width = host.width; it.height = host.height
        } }
        counter.calls++; counter.nanos += duration; counter.max = maxOf(counter.max, duration)
        counter.pixels += host.width.toLong() * host.height
        val now = SystemClock.uptimeMillis()
        if (now - reported < 5000L) return
        val elapsed = now - reported
        // One bounded aggregate per five seconds; never print per-frame timing.
        val report = counters.entries.sortedByDescending { it.value.nanos }.joinToString("; ") { (name, c) ->
            "$name xy=${c.location[0]},${c.location[1]} size=${c.width}x${c.height} calls=${c.calls} cpuUs=${c.nanos / 1000} maxUs=${c.max / 1000} area=${c.pixels}"
        }
        HookGlassController.onLensDiag?.invoke("card-audit intervalMs=$elapsed skip=$excluded $report")
        counters.clear(); reported = now
    }
}
