package com.example.liquidglass

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.View
import java.util.WeakHashMap

/** Process-local copy of the shared preference. Drawing never reads preferences. */
object GlassRimSettings {
    const val KEY = "liquidglass_directional_rim"
    const val DEFAULT = true
    internal const val CONTRAST_AGSL = """
        float3 directionalRimLighting(float d, float2 n, float facing, float cov, float bright,
                                       float rimLimit, float strength) {
            float depth = -d;
            float tilt = abs(n.y);
            float horizontal = clamp(abs(n.x), 0.0, 1.0);
            float side = horizontal * horizontal;
            float vertical = smoothstep(0.43, 1.0, tilt);
            float lower = smoothstep(0.0, 0.92, n.y);
            // Follow the whole contour: the line loses both width and opacity
            // as the normal turns toward the top or bottom highlight.
            float coreWidth = 1.36 * mix(side, horizontal, 0.45);
            float blackLine = smoothstep(-0.42, 0.52, d)
                * (1.0 - smoothstep(coreWidth - 0.32, coreWidth + 0.46, d));
            float blackStrength = clamp(strength, 0.0, 1.0);
            blackStrength *= 2.0 - blackStrength;
            float black = side * blackLine * mix(0.84, 0.94, bright) * blackStrength;
            float inset = smoothstep(0.6, 1.7, depth) * (1.0 - smoothstep(1.6, 4.5, depth));
            float shoulder = (1.0 - smoothstep(0.65, mix(3.0, 5.2, lower), depth)) * cov;
            float size = smoothstep(2.0, 6.0, rimLimit);
            float hair = (1.0 - smoothstep(0.85, mix(1.65, 2.25, size), depth)) * cov;
            float white = vertical * strength * (hair * (0.41 + 0.06 * abs(facing))
                + shoulder * mix(0.095, 0.17, lower));
            return clamp(float3(black, white, inset * cov * side * 0.14 * blackStrength), 0.0, 1.0);
        }

        // Premultiplied reflection over absorption. An overlapping highlight
        // softens the dark edge instead of cancelling it as a signed value.
        float4 compositeDirectionalRim(float4 base, float3 rim) {
            float lift = rim.y;
            float4 shaded = base * (1.0 - rim.z) + float4(0.0, 0.0, 0.0, rim.z);
            shaded.a += (1.0 - shaded.a) * rim.x;
            return shaded * (1.0 - lift) + float4(lift);
        }
    """
    @Volatile var enabled = DEFAULT
        private set

    private val main = Handler(Looper.getMainLooper())
    private val views = WeakHashMap<View, Unit>()
    private val changeListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    @Volatile private var preferences: SharedPreferences? = null
    @Volatile private var updates = 0
    internal var overlayDraws = 0L
    internal var overlayFailures = 0L
    @Volatile internal var invalidateLenses: (() -> Unit)? = null
    @Volatile internal var invalidateLockGlass: (() -> Unit)? = null
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { source, key ->
        if (source === preferences && (key == KEY || key == null)) apply(source.getBoolean(KEY, DEFAULT))
    }

    @Synchronized
    fun install(prefs: SharedPreferences) {
        if (preferences === prefs) return
        preferences?.unregisterOnSharedPreferenceChangeListener(listener)
        preferences = prefs
        prefs.registerOnSharedPreferenceChangeListener(listener)
        apply(prefs.getBoolean(KEY, DEFAULT))
    }

    fun apply(value: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { apply(value) }
            return
        }
        if (enabled == value) return
        enabled = value
        updates++
        invalidateLenses?.invoke()
        invalidateLockGlass?.invoke()
        views.keys.toList().forEach { it.invalidate() }
        changeListeners.forEach { listener ->
            runCatching(listener).onFailure { android.util.Log.w("GlassRim", "Rim refresh failed", it) }
        }
    }

    fun addChangeListener(listener: () -> Unit) { changeListeners.addIfAbsent(listener) }

    fun track(view: View) { views[view] = Unit }
    fun untrack(view: View) { views.remove(view) }

    fun diagnosticState() = "profile=outer-tapered-rim-v5 overlayRenderer=${DirectionalRimOverlay.RENDERER} installed=${preferences != null} configured=$enabled changes=$updates overlaySubmitted=$overlayDraws overlayFailures=$overlayFailures renderVerified=false"
}
