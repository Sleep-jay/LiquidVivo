package com.LiquidVivo.xposed.hooks.systemui

import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.Drawable
import java.util.WeakHashMap

/** Exact G2 API/fields from Plugin 16.0.7.253. Unknown implementations retain native drawing. */
internal object LockWidgetNativeOutline {
    data class Shape(val key: String, val path: Path)
    private data class Api(val radius: java.lang.reflect.Field, val padding: java.lang.reflect.Field,
                           val flags: List<java.lang.reflect.Field>, val mode: java.lang.reflect.Field,
                           val constructor: java.lang.reflect.Constructor<*>, val method: java.lang.reflect.Method)
    private val apis = HashMap<Class<*>, Api?>()
    private val cached = WeakHashMap<Drawable, Shape>()
    private var last = "not-requested"
    private var hits = 0L

    fun read(drawable: Drawable): Shape? {
        if (drawable.javaClass.name != "com.originui.core.utils.VRoundedCornerDrawable") return null
        return runCatching {
            val api = apis.getOrPut(drawable.javaClass) {
                runCatching {
                    val cls = drawable.javaClass
                    val cache = Class.forName("com.originui.core.utils.G2PathCache", false, cls.classLoader)
                    val floatType = Float::class.javaPrimitiveType!!
                    val boolType = Boolean::class.javaPrimitiveType!!
                    val radius = cls.getField("mRadius").also { check(it.type == floatType) }
                    val padding = cls.getField("paddingRect").also { check(it.type == Rect::class.java) }
                    val flags = listOf("leftTopCorner", "rightTopCorner", "rightBottomCorner", "leftBottomCorner")
                        .map { cls.getField(it).also { field -> check(field.type == boolType) } }
                    val mode = cls.getField("mDrawG2RoundRectRadii").also { check(it.type == boolType) }
                    val method = cache.getMethod("getG2RoundConerPath", floatType, floatType, floatType, floatType, floatType,
                        boolType, boolType, boolType, boolType).also { check(it.returnType == Path::class.java) }
                    Api(radius, padding, flags, mode, cache.getConstructor(), method)
                }.getOrNull()
            } ?: run { last = "native:g2-api-unavailable"; return null }
            // The alternate context/Canvas path is a different adapter; don't approximate it.
            if (api.mode.getBoolean(drawable)) { last = "native:g2-alternate-mode"; return null }
            val b = drawable.bounds
            val padding = api.padding.get(drawable) as Rect
            val rect = Rect(b.left + padding.left, b.top + padding.top, b.right - padding.right, b.bottom - padding.bottom)
            val radius = api.radius.getFloat(drawable)
            if (rect.isEmpty || !radius.isFinite() || radius < 0f) return null
            val flags = api.flags.map { it.getBoolean(drawable) }
            val key = "$rect:$radius:$flags"
            cached[drawable]?.takeIf { it.key == key }?.let { hits++; last = "ready:g2-path-cached"; return it }
            val path = api.method.invoke(api.constructor.newInstance(), radius,
                rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat(),
                flags[0], flags[1], flags[2], flags[3]) as Path
            if (path.isEmpty) return null
            Shape(key, Path(path)).also { cached[drawable] = it; hits++; last = "ready:g2-path" }
        }.getOrElse { last = "native:g2-${it.javaClass.simpleName}"; null }
    }
    fun diagnosticState() = "widgetOutlineAdapter=verified-g2-path-v1 outlineHits=$hits outlineLast=$last"
}
