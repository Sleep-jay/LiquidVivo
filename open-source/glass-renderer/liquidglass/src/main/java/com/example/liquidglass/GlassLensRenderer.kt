/**
 * API 33+ 统一透镜着色器渲染器（Liquid Glass 2.0 核心）
 *
 * 用单个 AGSL RuntimeShader 完成 Apple Liquid Glass 的完整光学模型，
 * 取代"位移贴图 + 多个独立效果"的旧架构：
 *
 *   实时圆角矩形 SDF（随 cornerRadius/尺寸实时变化，主形状支持逐角半径，双形状 smin 液态融合）
 *     → 斜面厚度剖面（bevelWidth 可调的"玻璃厚度"）
 *     → 屏幕空间法线（SDF 数值梯度）
 *     → 折射（沿法线向外采样 → 边缘出现背景压缩带，透镜感的来源）
 *     → 色散（三通道折射率不同 → 边缘光谱边纹）
 *     → 边缘亮线（dot(N, L) 的两道对称角度瓣：迎光侧 + 背光侧内壁反射，光源方向可由重力传感器驱动）
 *     → 自适应染色 / Clear 压暗层 / 本体染色（glassTint）/ 饱和度
 *
 * 管线：backdrop 录制（带外扩边距）→ RenderEffect 模糊 → 本着色器 → 输出。
 * 形状覆盖率由 SDF 抗锯齿输出（形状外 alpha=0），无需 canvas 裁剪。
 *
 * 相比 CPU 管线：零 Bitmap 分配、零像素回读、背景是"活"的。
 * 相比旧 GPU 管线（HardwareBackdropBlur）：折射几何与真实形状一致、
 * 色散沿法线方向（旧实现是标量广播导致的 45° 对角偏移）、多出高光/融合。
 */
package com.example.liquidglass

import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.util.Log
import android.view.View
import androidx.annotation.RequiresApi
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** A panel owns this node exclusively; card effects never reference it. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class PanelBackdropRenderer {
    private val node = RenderNode("lv-panel-backdrop")
    private var bitmap: Bitmap? = null
    private var radius = Float.NaN
    private var scale = Float.NaN
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun draw(canvas: Canvas, screen: GlassLensRenderer.ScreenBackdrop, blurRadius: Float,
             x: Int, y: Int, width: Int, height: Int, alpha: Int) {
        if (screen.bitmap.isRecycled || screen.scale <= 0f || !screen.scale.isFinite()) return
        val reduction = (12f * screen.scale / blurRadius.coerceAtLeast(0.01f)).coerceIn(0.25f, 1f)
        val pixelScale = screen.scale / reduction
        if (radius != blurRadius || scale != pixelScale) {
            val blur = (blurRadius / pixelScale).coerceAtLeast(0.01f)
            node.setRenderEffect(RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP))
            radius = blurRadius
            scale = pixelScale
            bitmap = null
        }
        if (bitmap !== screen.bitmap || !node.hasDisplayList()) {
            val padding = ceil(blurRadius * 3f / pixelScale).toInt().coerceAtLeast(1)
            val w = ceil(screen.bitmap.width * reduction).toInt().coerceAtLeast(1)
            val h = ceil(screen.bitmap.height * reduction).toInt().coerceAtLeast(1)
            paint.shader = android.graphics.BitmapShader(screen.bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            node.setPosition(-padding, -padding, w + padding, h + padding)
            val input = node.beginRecording(w + 2 * padding, h + 2 * padding)
            try {
                input.translate(padding.toFloat(), padding.toFloat())
                input.scale(reduction, reduction)
                input.drawRect(-padding / reduction, -padding / reduction,
                    (w + padding) / reduction, (h + padding) / reduction, paint)
            } finally { node.endRecording() }
            bitmap = screen.bitmap
        }
        val save = if (alpha < 255) canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), alpha) else canvas.save()
        try {
            canvas.clipRect(0, 0, width, height)
            canvas.translate(screen.originX - x.toFloat(), screen.originY - y.toFloat())
            canvas.scale(pixelScale, pixelScale)
            canvas.drawRenderNode(node)
        } finally { canvas.restoreToCount(save) }
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class GlassLensRenderer {

    companion object {
        private const val TAG = "GlassLensRenderer"
        private var lensEffectBuildAttempts=0L
        private var lensUniformWrites=0L
        private var lensUniformSkips=0L
        private var lensInputRecordAttempts=0L
        private var lensInputCacheHits=0L
        private var controlParentOriginSkips = 0L
        private var controlEffectHits = 0L
        private var controlEffectMisses = 0L
        // Only immutable RenderEffects are shared. Input nodes and shader
        // builders stay private to each lens.
        private const val CONTROL_EFFECT_LIMIT = 32
        private val controlEffects = LinkedHashMap<ControlEffectKey, RenderEffect>(32, 0.75f, true)
        private var controlIdentityInputUses = 0L
        private val controlIdentityInputEffect by lazy { createIdentityInputEffect() }

        private fun createIdentityInputEffect() = RenderEffect.createColorFilterEffect(
            android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix()),
        )
        private var detailSliderBlurDraws = 0L
        private var detailSliderScreenBlur = 0f
        private var detailSliderLocalBlurX = 0f
        private var detailSliderLocalBlurY = 0f

        fun detailSliderBlurDiagnosticState() =
            "policy=screen-space-blur-v1 draws=$detailSliderBlurDraws requestedPx=$detailSliderScreenBlur localX=$detailSliderLocalBlurX localY=$detailSliderLocalBlurY"

        internal fun clearControlEffects() = synchronized(controlEffects) { controlEffects.clear() }
        private var widgetMappingChecks = 0L
        private var widgetMappingRejected = 0L
        private var widgetMappingDraws = 0L
        private var widgetMappingLast = "not-hit"
        private var widgetMappingSnapshotAt = -200L
        fun widgetMappingDiagnosticState() = "mapping=widget-affine-screen-v1 checks=$widgetMappingChecks rejected=$widgetMappingRejected drawReturned=$widgetMappingDraws last=$widgetMappingLast renderVerified=false"
        private val controlInputWork = PanelInputWork()
        private val notificationInputWork = PanelInputWork()

        fun lensWorkDiagnosticState() = "policy=uniform-delta-v1 shaderNormals=exact-straight-edges-v1 shaderSpecular=directional-bevel-v1 effectAttempts=$lensEffectBuildAttempts uniformWrites=$lensUniformWrites uniformSkips=$lensUniformSkips inputRecordAttempts=$lensInputRecordAttempts inputCacheHits=$lensInputCacheHits controlParentOriginSkips=$controlParentOriginSkips controlIdentityInputUses=$controlIdentityInputUses controlEffects={hits=$controlEffectHits misses=$controlEffectMisses entries=${synchronized(controlEffects) { controlEffects.size }} limit=$CONTROL_EFFECT_LIMIT} screenShader={${ScreenShaderCache.diagnosticState()}} panelInputs={control={${controlInputWork.snapshot()}} notifications={${notificationInputWork.snapshot()}}} countsApproximate=true renderVerified=false"

        private class PanelInputWork {
            var cacheHits = 0L
            var movedOnly = 0L
            var screenFrameChanged = 0L
            var geometryChanged = 0L
            var coldOrLocal = 0L
            var nodePositionWrites = 0L
            var nodePositionSkips = 0L
            var sourceShaderReuses = 0L

            fun snapshot() = "cacheHits=$cacheHits movedOnly=$movedOnly screenFrameChanged=$screenFrameChanged " +
                "geometryChanged=$geometryChanged coldOrLocal=$coldOrLocal " +
                "nodePositionWrites=$nodePositionWrites nodePositionSkips=$nodePositionSkips sourceShaderReuses=$sourceShaderReuses"
        }
        private val recordingNightSetter by lazy {
            runCatching { Canvas::class.java.getMethod("setNightMode", Int::class.javaPrimitiveType) }.getOrNull()
        }
        private val recordingNightGetter by lazy {
            runCatching { Canvas::class.java.getMethod("getNightMode") }.getOrNull()
        }
        internal fun neutralizeRecordingCanvas(canvas: Canvas) {
            // Captured pixels already have the scene's colors. The ROM must not
            // apply another night conversion before AGSL samples these channels.
            runCatching { recordingNightSetter?.invoke(canvas, 0) }
        }

        /** The caller's themed Canvas may otherwise recolor the sampled glass on submission. */
        fun withBackdropColors(canvas: Canvas, draw: () -> Boolean): Boolean {
            val original = runCatching { recordingNightGetter?.invoke(canvas) as? Int }.getOrNull()
            if (original == null || original == 0) return draw()
            neutralizeRecordingCanvas(canvas)
            return try { draw() } finally { runCatching { recordingNightSetter?.invoke(canvas, original) } }
        }


        fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

        /**
         * **离屏预热 AGSL 着色器**（模块启动时调用）。
         *
         * ⭐ 为什么必须做（2026-10-06 00:4x）：
         * `RuntimeShader` 是**首次被 GPU 执行时才编译**的，编译代价落在
         * **触发它的那一帧**上。悬浮弹窗是第一个冷启动的玻璃面 ⇒
         * 编译正好压在它的**入场动画**里 ✗
         *（其他液态界面之所以流畅，是因为它们的玻璃早已在别的场景绘制过，
         * 驱动已缓存编译结果 ✓ —— 这正是「其他都流畅、只有弹窗卡」的成因）
         *
         * 做法：构造最小 `RenderNode` + 本着色器，用隐藏的 `HardwareRenderer`
         * 离屏画一次，强制驱动**提前完成编译** ✓
         *
         * ⚠️ `HardwareRenderer` 是系统隐藏 API，故用反射调用；
         * 全程 `runCatching` 包裹，**任何一步失败都不影响功能** ✓
         */
        @JvmStatic
        fun warmUpShader() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
            runCatching {
                val sh = RuntimeShader(LENS_AGSL)
                val effect = RenderEffect.createRuntimeShaderEffect(sh, "content")
                val node = RenderNode("lv-shader-warm")
                node.setRenderEffect(effect)
                node.beginRecording(16, 16).also { it.drawColor(android.graphics.Color.BLACK) }
                node.endRecording()

                val reader = android.media.ImageReader.newInstance(
                    16, 16, android.graphics.PixelFormat.RGBA_8888, 2,
                )
                try {
                    val hrCls = Class.forName("android.graphics.HardwareRenderer")
                    val hr = hrCls.getConstructor().newInstance()
                    try {
                        hrCls.getMethod("setSurface", android.view.Surface::class.java)
                            .invoke(hr, reader.surface)
                        hrCls.getMethod("setContentRoot", RenderNode::class.java).invoke(hr, node)
                        val req = hrCls.getMethod("createRenderRequest").invoke(hr)
                        req.javaClass.getMethod("setWaitForPresent", Boolean::class.javaPrimitiveType)
                            .invoke(req, true)
                        req.javaClass.getMethod("syncAndDraw").invoke(req)
                    } finally {
                        runCatching { hrCls.getMethod("destroy").invoke(hr) }
                    }
                } finally {
                    reader.close()
                    node.setRenderEffect(null)
                    node.discardDisplayList()
                }
            }
        }

        /**
         * 透镜 AGSL 着色器
         *
         * 坐标约定：
         * - coord 为录制内容（含 margin 外扩）的像素坐标
         * - p = coord - margin 为视图局部坐标，形状参数均在此空间
         */
        internal const val LENS_AGSL = """
            uniform shader content;
            uniform float  margin;
            uniform float2 viewSize;
            uniform float4 shape1;    // 真实主形状（触摸凸起的尺度用它）
            uniform float4 radii1;
            uniform float4 shape1L;   // 主形状：平边方向延伸到视图外，那条边就没有斜面（视图矩形外硬切）
            uniform float  rimSoft;   // 边缘柔化：折射带内沿法线方向的抹匀宽度（px，0 = 关）
            uniform float4 shape2;
            uniform float  radius2;
            uniform float  blendK;
            uniform float  bevel;
            uniform float  refractPx;
            uniform float  falloff;      // 折射剖面：> 0 为逆幂（引力透镜）衰减指数，0 = 平方斜面
            uniform float  refractDir;   // -1 向内采样（默认，与 iOS 一致：内侧压缩镜像）/ +1 向外（可选的凸透镜模式）
            uniform float2 sampleLo;     // 采样安全区（录制内容坐标）：区外没有内容，读到的是透明黑
            uniform float2 sampleHi;
            uniform float  dispersion;
            uniform float2 lightDir;
            uniform float  specStrength;
            uniform float  rimBandMax;   // 贴边高光带宽度上限（px，小控件按短边收）
            uniform float  bottomEdgeSoftening;
            uniform float4 tintColor;
            uniform float backdropOpacity;
            uniform float  adaptiveTint;
            uniform float  materialStrength;
            uniform float4 glassTint;
            uniform float  dimAmount;
            uniform float  highlightProtection;
            uniform float  transmissionAttenuation;
            uniform float  satFactor;
            uniform float  press;
            uniform float2 touchPos;
            uniform float  touchAmp;

            uniform float directionalRim;

            // A signed contrast passes through neutral without overlapping two outlines.
            ${GlassRimSettings.CONTRAST_AGSL}

            float sdRoundedBox(float2 p, float2 b, float r) {
                r = clamp(r, 0.0, min(b.x, b.y));
                float2 q = abs(p) - b + r;
                return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
            }

            // 逐角半径版：r = (左上, 右上, 右下, 左下)，按 p 所在象限选半径
            float sdRoundedBox4(float2 p, float2 b, float4 r) {
                float rx = (p.x > 0.0) ? ((p.y > 0.0) ? r.z : r.y) : ((p.y > 0.0) ? r.w : r.x);
                rx = clamp(rx, 0.0, min(b.x, b.y));
                float2 q = abs(p) - b + rx;
                return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - rx;
            }

            float sminPoly(float a, float b, float k) {
                float h = clamp(0.5 + 0.5 * (b - a) / k, 0.0, 1.0);
                return mix(b, a, h) - k * h * (1.0 - h);
            }

            // 斜面 / 法线 / 高光用透镜形状（平边已延伸出去，不产生边缘）
            float lensSDF(float2 p) {
                float d = sdRoundedBox4(p - shape1L.xy, shape1L.zw, radii1);
                if (shape2.z > 0.5) {
                    float d2 = sdRoundedBox(p - shape2.xy, shape2.zw, radius2);
                    if (blendK > 0.5) {
                        d = sminPoly(d, d2, blendK);
                    } else {
                        d = min(d, d2);
                    }
                }
                return d;
            }

            half4 main(float2 coord) {
                float2 p = coord - float2(margin, margin);
                // 视图矩形外硬切：平边方向形状延伸到了视图外，靠这一刀收口，
                // 平边上不做羽化，两块玻璃贴边拼接时不会叠出一条发丝缝
                bool outsideView = p.x < 0.0 || p.y < 0.0 || p.x > viewSize.x || p.y > viewSize.y;
                if (outsideView && (directionalRim <= 0.5 || specStrength <= 0.0)) {
                    return half4(0.0);
                }
                float d = lensSDF(p);
                // Extended flat edges end at the view cut and have no outer rim.
                if ((outsideView && d <= 0.0) || d > 1.82) return half4(0.0);

                // 覆盖率：1.5px 抗锯齿羽化，形状外完全透明
                float cov = clamp(0.5 - d / 1.5, 0.0, 1.0);
                if (cov <= 0.004 && (directionalRim <= 0.5 || specStrength <= 0.0)) {
                    return half4(0.0);
                }

                float t = clamp(-d / max(bevel, 1.0), 0.0, 1.0);
                // Deep inside the flat body, refraction and rim lighting are zero.
                // Skip four SDF evaluations here; animated edges keep the full model.
                bool flatInterior = t >= 1.0 && -d > max(rimBandMax + 3.0, 3.0);
                float2 n = float2(0.0, -1.0);
                if (!flatInterior) {
                    bool exactSides = false;
                    if (shape2.z <= 0.5 && radii1.x == radii1.y && radii1.x == radii1.z && radii1.x == radii1.w && touchAmp <= 0.001 && press == 0.0) {
                        float r = clamp(radii1.x, 0.0, min(shape1L.z, shape1L.w));
                        float2 local = p - shape1L.xy;
                        float2 q = abs(local) - shape1L.zw + r;
                        if (q.x > 1.0 && q.y < -1.0 && abs(local.x) > 1.0) {
                            n = float2(sign(local.x), 0.0); exactSides = true;
                        } else if (q.y > 1.0 && q.x < -1.0 && abs(local.y) > 1.0) {
                            n = float2(0.0, sign(local.y)); exactSides = true;

                        }
                    }
                    if (!exactSides) {
                        n = float2(
                            lensSDF(p + float2(1.0, 0.0)) - lensSDF(p - float2(1.0, 0.0)),
                            lensSDF(p + float2(0.0, 1.0)) - lensSDF(p - float2(0.0, 1.0))
                        );
                    }
                    float nLen = length(n);
                    if (nLen > 0.0001) {
                        n = n / nLen;
                    } else {
                        n = float2(0.0, -1.0);
                    }
                }

                float edge = 1.0 - t;
                float slope = 0.0;
                if (flatInterior) {
                    slope = 0.0;
                } else if (falloff > 0.001) {
                    // 引力透镜式逆幂衰减：位移 ∝ (1 + x/k)^-p，核半径 k = 斜面宽度的 1/4，
                    // 减去带末端的值再归一化，贴边 = 1、带末端平滑落到 0。越贴边越剧烈：
                    // p = 2 时离边 k 处只剩 1/4，绝大部分弯折压在最外几个像素，
                    // 内侧只留一段缓慢回落的轻微放大尾巴
                    float gB = pow(5.0, -falloff);
                    slope = (pow(1.0 + 4.0 * t, -falloff) - gB) / (1.0 - gB);
                } else {
                    // 平方斜面：弯折沿整条斜面带均匀铺开
                    slope = edge * edge;
                }

                // Expanded volume panels need a quiet lower edge. Blend through
                // the corners by normal direction, leaving the right edge intact.
                float bottomWeight = smoothstep(0.35, 0.95, n.y) * bottomEdgeSoftening;
                // No residual mirrored band on the lower horizontal edge.
                // Keeping even a small displacement compresses high-contrast
                // notification/text pixels into a visible horizontal stripe.
                slope *= 1.0 - bottomWeight;

                // 折射：refractDir = -1 沿法线向内采样（默认，与 iOS 一致）——边缘是内侧背景的
                // 压缩镜像；+1 为可选的凸透镜模式，向外采样，形状外的背景被弯进边缘，
                // 靠近的内容还没进到玻璃下面就先出现在边缘，进来之后沿边缘延展。
                // RuntimeShader 子输入只保证"输出裁剪区"内可采样（Android 未暴露 Skia 的
                // childSampleRadius），向外采样必须让输出区覆盖整个外扩录制区——见 draw()
                // 里的外层合成节点；采样再由 sampleLo/Hi 钳在有内容的范围内
                float refr = refractPx * (1.0 + 0.6 * press);
                float2 offset = n * (refractDir * slope * refr);

                // 触摸局部液态凸起（手指下方的局部放大：采样向触点收缩）
                if (touchAmp > 0.001) {
                    float2 tp = p - touchPos;
                    float tr = length(tp);
                    float sigma = max(max(shape1.z, shape1.w), 1.0);
                    float bump = touchAmp * exp(-(tr * tr) / (sigma * sigma * 0.30));
                    if (tr > 1.0) {
                        offset -= (tp / tr) * (bump * refr * 0.5);
                    }
                }

                // 色散：三通道折射量不同（蓝光弯折最多），边缘出现光谱边纹
                float2 cR = coord + offset * (1.0 - dispersion * slope);
                float2 cG = coord + offset;
                float2 cB = coord + offset * (1.0 + dispersion * slope);

                // 安全钳制到有内容的采样区，杜绝透明黑
                float2 lo = sampleLo;
                float2 hi = sampleHi;
                cR = clamp(cR, lo, hi);
                cG = clamp(cG, lo, hi);
                cB = clamp(cB, lo, hi);
                float3 col;
                if (slope == 0.0) {
                    // All chromatic coordinates coincide, including a touch bump.
                    col = content.eval(cG).rgb;
                } else if (rimSoft > 0.01 && slope > 0.001) {
                    // 边缘柔化：折射带内沿法线方向抹匀（宽度随斜面深度增长），
                    // 压缩带从一条硬线变成一段渐变，采样点仍钳在内容区内
                    float2 sm = n * (rimSoft * slope);
                    float2 cR1 = clamp(cR - sm, lo, hi);
                    float2 cR2 = clamp(cR + sm, lo, hi);
                    float2 cG1 = clamp(cG - sm, lo, hi);
                    float2 cG2 = clamp(cG + sm, lo, hi);
                    float2 cB1 = clamp(cB - sm, lo, hi);
                    float2 cB2 = clamp(cB + sm, lo, hi);
                    col = float3(
                        (content.eval(cR).r + content.eval(cR1).r + content.eval(cR2).r) / 3.0,
                        (content.eval(cG).g + content.eval(cG1).g + content.eval(cG2).g) / 3.0,
                        (content.eval(cB).b + content.eval(cB1).b + content.eval(cB2).b) / 3.0
                    );
                } else {
                    col = float3(
                        content.eval(cR).r,
                        content.eval(cG).g,
                        content.eval(cB).b
                    );
                }

                // Ease strong refracted contours back into the aligned image
                // immediately beneath the rim, without blurring the glass body.
                if (directionalRim > 0.5 && specStrength > 0.0 && slope > 0.001 && d > -6.0) {
                    float3 under = content.eval(clamp(coord, lo, hi)).rgb;
                    float3 delta = abs(col - under);
                    float contrast = max(delta.r, max(delta.g, delta.b));
                    float nearRim = 1.0 - smoothstep(1.2, 6.0, -d);
                    col = mix(col, under, nearRim * smoothstep(0.15, 0.65, contrast) * 0.42);
                }

                // 饱和度（合并进同一 pass）；提饱和端走 vibrancy 曲线：低饱和
                // 像素多提、高饱和像素少提、极亮像素保护，避免线性提饱和把浓色
                // 推过曝（曲线与 GlassRuntimeEffects 的 API 36 滤镜一致）
                float lum = dot(col, float3(0.2126, 0.7152, 0.0722));
                if (satFactor <= 1.0) {
                    col = mix(float3(lum), col, satFactor);
                } else {
                    float satNow = max(col.r, max(col.g, col.b)) - min(col.r, min(col.g, col.b));
                    float room = 1.0 - smoothstep(0.2, 0.85, satNow);
                    float hl = 1.0 - smoothstep(0.75, 0.98, lum);
                    float amount = 1.0 + (satFactor - 1.0) * mix(0.3, 1.0, room * hl);
                    col = clamp(mix(float3(lum), col, amount), float3(0.0), float3(1.0));
                }

                // Measure transmission before tinting. SystemUI uses white foreground
                // symbols, so bright source pixels need additional attenuation even
                // in Clear. Other library callers opt in explicitly.
                float sourceLuma = dot(col, float3(0.2126, 0.7152, 0.0722));
                float brightBackdrop = smoothstep(0.45, 0.95, sourceLuma);
                float lensOpacity = 1.0;
                // 自适应染色（Regular）/ 压暗层（Clear）
                if (adaptiveTint > 0.5) {
                    // 逐像素自适应：按局部（模糊后）亮度在提亮/压暗之间平滑过渡，
                    // 玻璃跨明暗背景时不再整体翻转；曲线与全局版本
                    // （LiquidGlassView.onLuminanceSample）一致
                    float e = smoothstep(0.35, 0.75, sourceLuma);
                    col = mix(col, float3(1.0 - e), (0.14 + 0.08 * e) * materialStrength);
                } else {
                    float tint = tintColor.a * materialStrength;
                    float body = mix(1.0, backdropOpacity, smoothstep(0.15, 0.85, t));
                    lensOpacity = tint + body * (1.0 - tint);
                    col = mix(col, tintColor.rgb, tint / max(lensOpacity, 0.0001));
                }
                col = col * (1.0 - dimAmount);
                col *= 1.0 - highlightProtection * transmissionAttenuation * brightBackdrop * materialStrength;

                // 使用方指定的玻璃本体色：按"有色介质"建模——吸收（保留背景明暗
                // 层次与折射细节）+ 少量散射（暗背景下也看得出色相）。
                // 位置在光照之前：染色属于透射，镜面高光属于表面反射，不该被染色
                if (glassTint.a > 0.002) {
                    float lumTint = dot(col, float3(0.2126, 0.7152, 0.0722));
                    float3 absorbed = col * mix(float3(1.0), glassTint.rgb, 0.85);
                    float3 scattered = glassTint.rgb * (0.38 * (1.0 - lumTint));
                    col = mix(col, clamp(absorbed + scattered, float3(0.0), float3(1.0)), glassTint.a);
                }

                // Rim and refraction use the same contour, including merged shapes and extended flat edges.
                float bandW = clamp(bevel * 0.3, 2.0, rimBandMax);
                float glowBase = clamp(1.0 - (-d - 3.0) / bandW, 0.0, 1.0);
                float hair = clamp(1.0 - abs(d + 1.0) / 2.0, 0.0, 1.0) * cov;
                float outerRim = 0.0;
                if (specStrength != 0.0 && (hair > 0.0 || glowBase > 0.0)) {
                    float facing = dot(n, -lightDir);
                    float glowIn = clamp((-d - 1.0) / 2.0, 0.0, 1.0);
                    float glow = glowIn * pow(glowBase, 1.5) * cov;
                    float spec;
                    if (directionalRim > 0.5) {
                        float3 rim = directionalRimLighting(d, n, facing, cov, brightBackdrop,
                            rimBandMax, specStrength * (1.0 - 0.35 * press));
                        outerRim = rim.x;
                        col *= 1.0 - rim.z;
                        spec = rim.y;
                    } else {
                        float lobeF = pow(max(facing, 0.0), 4.5);
                        float lobeB = pow(max(-facing, 0.0), 4.5);
                        spec = (hair * 0.70 * (lobeF + lobeB) + glow * 0.10 * lobeF)
                             * specStrength * (1.0 - 0.35 * press);
                    }
                    spec *= 1.0 - bottomWeight;
                    // Reflect only into the remaining channel headroom.
                    float protectedSpec = spec * mix(1.0, 0.70, highlightProtection * brightBackdrop);
                    col += float3(protectedSpec) * mix(float3(1.0), float3(1.0) - col, highlightProtection);
                }

                col = clamp(col, float3(0.0), float3(1.0));
                float glassAlpha = outsideView ? 0.0 : cov * lensOpacity;
                return half4(half3(col * glassAlpha), half(glassAlpha + (1.0 - glassAlpha) * outerRim));
            }
        """
    }

    /**
     * 透镜渲染参数（值语义；与上一帧不等时才重建 RenderEffect）
     *
     * 形状坐标均为视图局部像素；shape2HW <= 0 表示副形状禁用。
     */
    data class LensParams(
        val blurRadius: Float,
        val shape1CX: Float, val shape1CY: Float,
        val shape1HW: Float, val shape1HH: Float,
        val radius1TL: Float, val radius1TR: Float, val radius1BR: Float, val radius1BL: Float,
        // 透镜形状（平边方向延伸后的主形状；无平边时与 shape1 相同）
        val lens1CX: Float, val lens1CY: Float, val lens1HW: Float, val lens1HH: Float,
        val rimSoft: Float,     // 边缘柔化宽度（px）
        val shape2CX: Float, val shape2CY: Float,
        val shape2HW: Float, val shape2HH: Float, val radius2: Float,
        val blendK: Float,
        val bevel: Float,
        val refract: Float,
        val falloff: Float,     // 折射剖面：> 0 逆幂衰减指数，0 = 平方斜面
        val outward: Boolean,   // 折射向外采样（true）/ 向内（旧行为）
        val rimBandMax: Float,  // 迎光侧辉光带宽度上限（px）
        val dispersion: Float,
        val lightX: Float, val lightY: Float,
        val spec: Float,
        val tint: Int,          // straight-alpha ARGB（adaptiveTint 时被忽略）
        val adaptiveTint: Boolean, // 逐像素自适应染色（Regular + enableAdaptiveTint）
        val glassTint: Int,     // 使用方指定的玻璃本体色（straight-alpha ARGB，a=0 关闭）
        val dim: Float,
        val saturation: Float,  // 100 = 原始
        val press: Float,
        val touchX: Float, val touchY: Float, val touchAmp: Float,
        val highlightProtection: Float = 0f,
        val transmissionAttenuation: Float = 0.32f,
        val materialStrength: Float = 1f,
        val backdropOpacity: Float = 1f,
        val bottomEdgeSoftening: Float = 0f,
        val includeLocalScene: Boolean = false,
        val samplingScale: Float = 0.25f,
        val blurRadiusY: Float = blurRadius,
        val directionalRim: Boolean = GlassRimSettings.enabled,
    )

    private data class ControlEffectKey(
        val params: LensParams,
        val margin: Int,
        val width: Int,
        val height: Int,
        val loX: Float,
        val loY: Float,
        val hiX: Float,
        val hiY: Float,
        val reducedInput: Boolean,
    )

    private val renderNode = RenderNode("LiquidGlassLens")
    private val renderPosition = NodePosition()

    /**
     * 向外折射用的外层合成节点。RenderEffect 的输出区是节点范围与画布裁剪区的交集，
     * 带效果的节点直接画到视图画布上会被裁到视图矩形，margin 里录下的内容对着色器
     * 不可见（RuntimeShader 子输入只保证输出区内可采样）。把它画进一个自带合成层、
     * 范围等于整个录制区的外层节点：层内裁剪区就是录制区，着色器采得到 margin；
     * 外层节点再画到视图画布上时才被裁到视图矩形
     */
    private val layerNode = RenderNode("LiquidGlassLensLayer").apply {
        setUseCompositingLayer(true, null)
    }
    private val layerPosition = NodePosition()

    // 采样安全区（录制内容坐标），随玻璃相对背景来源的位置变化
    private var sampleLoX = 0f
    private var sampleLoY = 0f
    private var sampleHiX = 0f
    private var sampleHiY = 0f

    private var shader: RuntimeShader? = null
    private var shaderBroken = false
    private var effectRetryAfter = 0L
    private val samplingRecovery = SamplingRecovery(32L)
    private var requestedSamplingScale = Float.NaN
    private var submittedRimStrength: Float? = null
    private var submittedDirectionalRim: Boolean? = null
    fun samplingDiagnosticState() = "policy=zero-blur-raster-v1 requested=$requestedSamplingScale effectiveInput=$blurInputScale blurPx=$inputBlurRadius blurYPx=$inputBlurRadiusY inputMode=$inputEffectMode inputResets=$inputEffectResets recovery={${samplingRecovery.diagnosticState()}} rimConfigured=${lastParams?.spec} rimSubmitted=$submittedRimStrength directionalRimSubmitted=$submittedDirectionalRim lensShaderBroken=$shaderBroken"

    /** Discard failed native graphs before retrying at a smaller spatial budget. */
    fun recoverSamplingFailure() {
        samplingRecovery.failed(blurInputScale, android.os.SystemClock.uptimeMillis())
        runCatching { release() }
    }

    private var lastParams: LensParams? = null
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastMargin = -1

    // Published screen frames are immutable. Keep their display list until pixels
    // or sampling geometry change; view-tree sources must still record every draw.
    // Private to this lens: no shared mutable GPU inputs between cards.
    private val blurInputNode = RenderNode("lv-lens-small-blur")
    private val blurInputPosition = NodePosition()
    private var blurInputScale = 1f
    private var recordedInputScale = Float.NaN
    private var inputBlurRadius = Float.NaN
    private var inputBlurRadiusY = Float.NaN
    private var inputEffectMode = "not-recorded"
    private var inputEffectResets = 0L
    private val unblurredInputEffect by lazy { createIdentityInputEffect() }
    private var recordedBitmap: Bitmap? = null
    private var recordedScale = Float.NaN
    private var recordedX = Int.MIN_VALUE
    private var recordedY = Int.MIN_VALUE
    private var recordedSourceX = Int.MIN_VALUE
    private var recordedSourceY = Int.MIN_VALUE
    private var recordedWidth = 0
    private var recordedHeight = 0
    private var recordedMargin = -1
    private var layerWidth = 0
    private var inputWrapperWidth = 0
    private var inputWrapperHeight = 0
    private var inputWrapperScale = Float.NaN
    private var layerHeight = 0
    private var lastDrawDiagnosticAt = -5000L

    private val screenGlobalMatrix = android.graphics.Matrix()
    private val screenLocalMatrix = android.graphics.Matrix()
    private val screenGlobalValues = FloatArray(9)
    private val screenInverseValues = FloatArray(9)
    private val recordedGlobalValues = FloatArray(9)
    private var screenTransformActive = false
    private var recordedScreenTransform = false
    private val location = IntArray(2)
    private val parentLocation = IntArray(2)

    private val backdropCapture = BackdropCapture()
    fun launcherScenePixel(host: View, x: Int, y: Int): Int? = backdropCapture.scenePixel(host, x, y)
    private val clampedPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var paintBackdrop: ScreenBackdrop? = null

    /**
     * 屏幕像素背景源：整屏或局部截图，以及截图在屏幕上的原点与缩放比。
     *
     * 用于 OriginOS 这类"模糊发生在 SurfaceFlinger、View 画布上取不到"的 ROM。
     * 有了它就不需要 [BackdropCapture] 去录制视图树，直接按屏幕坐标把截图画进
     * 录制区，折射采到的是面板背后真实的画面。
     */
    internal class ScreenBackdrop(
        val bitmap: Bitmap,
        val scale: Float,
        val originX: Int = 0,
        val originY: Int = 0,
        val sampledAt: Long = 0L,
    )

    /** AGSL 编译失败（个别设备驱动问题）时为 false，调用方应回退旧管线 */
    val isAvailable: Boolean
        get() = !shaderBroken

    /**
     * 绘制透镜玻璃到目标画布
     *
     * @param canvas 目标画布（必须硬件加速）
     * @param glassView 玻璃视图（定位 + 录制时跳过自身）
     * @param params 本帧渲染参数
     * @param margin 背景录制外扩边距（px，覆盖折射/模糊采样越界）
     * @return 是否成功绘制；false 时调用方应回退
     */
    fun draw(
        canvas: Canvas,
        glassView: LiquidGlassView,
        params: LensParams,
        margin: Int
    ): Boolean {
        val backdrop = glassView.backdropView ?: return false
        return draw(canvas, glassView, backdrop, params, margin)
    }

    /**
     * Xposed/SystemUI 适配入口：玻璃承载层不一定是 LiquidGlassView，
     * 但仍然使用同一套 BackdropCapture + RenderNode + AGSL 管线。
     */
    fun draw(
        canvas: Canvas,
        glassView: View,
        backdropView: View,
        params: LensParams,
        margin: Int
    ): Boolean = draw(canvas, glassView, backdropView, params, margin, null)

    /**
     * @param screen 真实屏幕像素背景（可为 null）。非 null 时不再录制视图树，
     *   直接用整屏截图当 content，折射采到的是合成器里的真实画面。
     */
    fun draw(
        canvas: Canvas,
        glassView: View,
        backdropView: View,
        params: LensParams,
        margin: Int,
        screen: ScreenBackdrop?,
    ): Boolean {
        return draw(canvas, glassView, backdropView, params, margin, screen, null)
    }

    /**
     * @param effective 玻璃实际可见区域（视图局部坐标）。通知卡片折叠时宿主高度仍是
     *   展开高度（ROM 用 mActualHeight/mClipTopAmount 画背景），所以玻璃不能直接用
     *   glassView.width/height，否则折叠态会溢出成展开大小。
     */
    fun draw(
        canvas: Canvas,
        glassView: View,
        backdropView: View,
        params: LensParams,
        margin: Int,
        screen: ScreenBackdrop?,
        effective: android.graphics.Rect?,
        samplingLocation: IntArray? = null,
        downsampleBlur: Boolean = false,
        followScreenTransform: Boolean = false,
        lockCardScene: Boolean = false,
        controlCard: Boolean = false,
        notificationCard: Boolean = false,
        keepScreenBlurRadius: Boolean = false,
    ): Boolean {
        val diagnosticNow = android.os.SystemClock.uptimeMillis()
        val detailed = HookGlassController.glassDiag
        val traceDraw = detailed && diagnosticNow - lastDrawDiagnosticAt >= 5000L
        if (traceDraw) lastDrawDiagnosticAt = diagnosticNow
        if (traceDraw) {
            Log.i(
                TAG,
                "[draw-in] cls=${glassView.javaClass.simpleName} " +
                    "${glassView.width}x${glassView.height} shaderBroken=$shaderBroken",
            )
        }
        if (params.samplingScale != requestedSamplingScale) {
            requestedSamplingScale = params.samplingScale
            samplingRecovery.reset()
            effectRetryAfter = 0L
        }
        if (!samplingRecovery.ready(diagnosticNow)) return false
        if (shaderBroken) {
            if (traceDraw) Log.i(TAG, "[draw-x] shaderBroken")
            return false
        }
        if (diagnosticNow < effectRetryAfter) return false
        if (!canvas.isHardwareAccelerated) {
            if (traceDraw) Log.i(TAG, "[draw-x] no-hw-accel")
            return false
        }
        val parent = backdropView
        val viewW = glassView.width
        val viewH = glassView.height
        val width = effective?.width() ?: viewW
        val height = effective?.height() ?: viewH
        if (width <= 0 || height <= 0) {
            if (traceDraw) {
                Log.i(
                    TAG,
                    "[draw-x] zero-size ${width}x$height cls=${glassView.javaClass.simpleName}",
                )
            }
            return false
        }
        val originX = effective?.left ?: 0
        val originY = effective?.top ?: 0

        // 计算相对背景视图的偏移（屏幕坐标差：兼容滚动容器，且背景视图在
        // 另一个 window（Dialog/PopupWindow）时也成立）
        if (samplingLocation != null) {
            location[0] = samplingLocation[0]
            location[1] = samplingLocation[1]
        } else {
            glassView.getLocationOnScreen(location)
        }
        val useScreen = screen != null && !screen.bitmap.isRecycled
        // The capture branch only uses the host's screen coordinates. Keep the
        // parent lookup for local input (including the lock scene) and diagnostics.
        val useParentOrigin = !controlCard || !useScreen || lockCardScene || detailed
        if (useParentOrigin) parent.getLocationOnScreen(parentLocation)
        else controlParentOriginSkips++
        val offsetX = (location[0] - parentLocation[0]).toFloat()
        val offsetY = (location[1] - parentLocation[1]).toFloat()

        // 屏幕像素来源时，把"背景来源"看成贴在屏幕原点的整屏图：采样安全区
        // 按屏幕尺寸算，偏移取玻璃的屏幕坐标。
        val canUseScreenTransform = useScreen && samplingLocation == null
        val islandTransform = if (canUseScreenTransform) HookGlassController.islandScreenTransform(glassView) else null
        screenTransformActive = canUseScreenTransform && (followScreenTransform || islandTransform != null)
        if (screenTransformActive) {
            screenGlobalMatrix.reset()
            glassView.transformMatrixToGlobal(screenGlobalMatrix)
            // View global transforms include nested RemoteViews/page scaling.
            // Reconcile the window origin with the screen capture's coordinates.
            screenGlobalMatrix.getValues(screenGlobalValues)
            screenGlobalValues[2] = location[0].toFloat()
            screenGlobalValues[5] = location[1].toFloat()
            if (islandTransform != null) {
                screenGlobalMatrix.setValues(screenGlobalValues)
                screenGlobalMatrix.postConcat(islandTransform)
                screenGlobalMatrix.getValues(screenGlobalValues)
            }
            widgetMappingChecks++
            if (!HomeBackdropTransform.invert(screenGlobalValues, screenInverseValues)) {
                widgetMappingRejected++
                widgetMappingLast = "native-fallback-invalid-transform"
                return false
            }
            if (diagnosticNow - widgetMappingSnapshotAt >= 200L) {
                widgetMappingSnapshotAt = diagnosticNow
                widgetMappingLast = "prepared:a=${screenGlobalValues[0]},b=${screenGlobalValues[1]},c=${screenGlobalValues[3]},d=${screenGlobalValues[4]},x=${screenGlobalValues[2]},y=${screenGlobalValues[5]}"
            }
            screenLocalMatrix.setValues(screenInverseValues)
        }
        val srcOffsetX = if (useScreen) location[0].toFloat() + originX - screen!!.originX else offsetX
        val srcOffsetY = if (useScreen) location[1].toFloat() + originY - screen!!.originY else offsetY
        val srcW = if (useScreen) (screen!!.bitmap.width * screen.scale).toInt() else parent.width
        val srcH = if (useScreen) (screen!!.bitmap.height * screen.scale).toInt() else parent.height
        if (!controlCard || useParentOrigin) HookGlassController.recordComposition("lens-map:${glassView.javaClass.name}") {
            @Suppress("DEPRECATION")
            "source=${if (useScreen) "screenOrGesture" else "viewTree"} frame=${screen?.bitmap?.width}x${screen?.bitmap?.height} scale=${screen?.scale} origin=${screen?.originX},${screen?.originY} mapped=${srcW}x$srcH srcOffset=$srcOffsetX,$srcOffsetY hostLocation=${location.joinToString()} samplingOverride=${samplingLocation?.joinToString()} fullScreenTransform=$screenTransformActive globalTransform=${if (screenTransformActive) screenGlobalValues.joinToString() else "translation-only"} parentLocation=${parentLocation.joinToString()} localOrigin=$originX,$originY hostScale=${glassView.scaleX},${glassView.scaleY} translation=${glassView.translationX},${glassView.translationY} hostMatrix=${glassView.matrix} canvasMatrix=${canvas.matrix} parent=${parent.javaClass.name} background=${glassView.background?.javaClass?.name} foreground=${glassView.foreground?.javaClass?.name}"
        }

        val renderParams = if (keepScreenBlurRadius && screenTransformActive && params.blurRadius > 0f) {
            val blurX = detailSliderLocalBlur(params.blurRadius, screenGlobalValues[0])
            val blurY = detailSliderLocalBlur(params.blurRadius, screenGlobalValues[4])
            if (blurX == params.blurRadius && blurY == params.blurRadius) params
            else params.copy(blurRadius = blurX, blurRadiusY = blurY)
        } else params

        // A large Gaussian kernel has already removed fine background detail.
        // Bound its input kernel independently of capture quality, while keeping
        // the refraction geometry and chromatic edges at native resolution.
        val largestBlur = maxOf(renderParams.blurRadius, renderParams.blurRadiusY)
        val blurScale = if (largestBlur > 12f) 12f / largestBlur else 1f
        val nextInputScale = SamplingBudget.scale(width + 2 * margin, height + 2 * margin,
            samplingRecovery.scale(min(renderParams.samplingScale.coerceIn(0.1f, 1f), blurScale.coerceAtLeast(0.1f))))
        val inputScaleChanged = nextInputScale != blurInputScale
        blurInputScale = nextInputScale
        if (inputScaleChanged || inputBlurRadius != renderParams.blurRadius || inputBlurRadiusY != renderParams.blurRadiusY) {
            // Keep a raster input even at zero blur. Without an effect, HWUI can
            // replay the small node directly into the enlarged parent, cancelling
            // the requested spatial reduction. The identity filter adds no blur.
            val reducedInput = blurInputScale < 1f
            val inputEffect = when {
                !reducedInput -> null
                renderParams.blurRadius > 0f -> RenderEffect.createBlurEffect(
                    renderParams.blurRadius * blurInputScale,
                    renderParams.blurRadiusY * blurInputScale, Shader.TileMode.CLAMP,
                )
                controlCard -> controlIdentityInputEffect.also { controlIdentityInputUses++ }
                else -> unblurredInputEffect
            }
            blurInputNode.setRenderEffect(inputEffect)
            inputEffectMode = when {
                !reducedInput -> "full-resolution"
                renderParams.blurRadius > 0f -> "reduced-blur"
                else -> "reduced-identity"
            }
            // A radius/quality transition must not reuse the previous input's
            // display list or wrapper, including a nonzero -> zero transition.
            recordedBitmap = null
            blurInputNode.discardDisplayList()
            renderNode.discardDisplayList()
            inputWrapperScale = Float.NaN
            inputEffectResets++
            inputBlurRadius = renderParams.blurRadius
            inputBlurRadiusY = renderParams.blurRadiusY
        }
        val recW = width + 2 * margin
        val recH = height + 2 * margin
        val boundsChanged = updateSampleBounds(
            renderParams.outward, margin, width, height, recW, recH,
            // The affine path fills the entire local input using BitmapShader.CLAMP.
            if (screenTransformActive) 0f else srcOffsetX,
            if (screenTransformActive) 0f else srcOffsetY,
            if (screenTransformActive) recW else srcW,
            if (screenTransformActive) recH else srcH
        )

        if (inputScaleChanged || boundsChanged || renderParams != lastParams ||
            width != lastWidth || height != lastHeight || margin != lastMargin
        ) {
            try {
                renderNode.setRenderEffect(effectFor(renderParams, margin, width, height, controlCard))
            } catch (e: Exception) {
                Log.e(TAG, "Lens effect build failed, falling back", e)
                if (traceDraw) {
                    Log.i(
                        TAG,
                        "[draw-x] build-effect-failed ${glassView.javaClass.simpleName} $e",
                    )
                }
                // Effect allocation can fail transiently at a new quality/size.
                // Do not permanently disable the shader for this host.
                effectRetryAfter = android.os.SystemClock.uptimeMillis() + 32L
                recoverSamplingFailure()
                val retryHost = java.lang.ref.WeakReference(glassView)
                glassView.postDelayed({ retryHost.get()?.takeIf { it.isAttachedToWindow && it.isShown }?.invalidate() }, 40L)
                return false
            }
            effectRetryAfter = 0L
            lastParams = renderParams
            lastWidth = width
            lastHeight = height
            lastMargin = margin
        }

        val inputWork = when {
            controlCard -> controlInputWork
            notificationCard -> notificationInputWork
            else -> null
        }
        if (renderParams.outward) {
            // 见 layerNode 的说明：带效果的节点画进外层合成节点，让着色器的输出区覆盖整个录制区
            renderPosition.applyTo(renderNode, inputWork, 0, 0, recW, recH)
            if (!recordBackdrop(
                parent, glassView, margin, recW, recH, screen,
                originX, originY, renderParams.includeLocalScene, lockCardScene, useParentOrigin, inputWork,
            )) return false
            layerPosition.applyTo(
                layerNode, inputWork,
                originX - margin, originY - margin,
                originX + width + margin, originY + height + margin,
            )
            // This wrapper only references the inner node, whose updated effect
            // and display list are picked up without recording the wrapper again.
            if (layerWidth != recW || layerHeight != recH || !layerNode.hasDisplayList()) {
                val layerCanvas = layerNode.beginRecording(recW, recH)
            neutralizeRecordingCanvas(layerCanvas)
                try {
                    layerCanvas.drawRenderNode(renderNode)
                } finally {
                    layerNode.endRecording()
                }
                layerWidth = recW
                layerHeight = recH
            }
            canvas.drawRenderNode(layerNode)
        } else {
            // 录制区域向四周外扩 margin：模糊在边缘处能采到真实内容而非透明黑
            renderPosition.applyTo(
                renderNode, inputWork,
                originX - margin, originY - margin,
                originX + width + margin, originY + height + margin,
            )
            if (!recordBackdrop(
                parent, glassView, margin, recW, recH, screen,
                originX, originY, renderParams.includeLocalScene, lockCardScene, useParentOrigin, inputWork,
            )) return false
            // 形状覆盖率由着色器输出（形状外 alpha=0），无需 clipPath
            canvas.drawRenderNode(renderNode)
        }
        // 尺寸/采样排查：把每次真正画出玻璃的卡片参数落盘，用于定位
        // 「卡片透明/磨砂不生效」这类问题（连接中心卡 953x266 实测异常）。
        // 注意：这里只走 Log.i（内存操作），绝不能改成落盘通道 —— 该函数在
        // 渲染热路径上每帧执行，写文件 IO 会拖慢首帧，导致截图通道来不及
        // 就绪、首帧回退 ROM 磨砂（2.0.6_72 曾因此复现"第一瞬间磨砂"）。
        if (traceDraw) {
            Log.i(
                TAG,
                "[draw-ok] view=${glassView.javaClass.simpleName} " +
                    "size=${width}x$height margin=$margin rec=${recW}x$recH " +
                    "outward=${renderParams.outward} r=${renderParams.radius1TL.toInt()} " +
                    "bevel=${renderParams.bevel.toInt()} refract=${renderParams.refract.toInt()} " +
                    "screen=${useScreen} src=${srcW}x$srcH " +
                    "off=${srcOffsetX.toInt()},${srcOffsetY.toInt()} " +
                    "sample=[$sampleLoX,$sampleLoY][$sampleHiX,$sampleHiY]",
            )
        }
        if (screenTransformActive) widgetMappingDraws++
        if (keepScreenBlurRadius && screenTransformActive) {
            detailSliderBlurDraws++
            detailSliderScreenBlur = params.blurRadius
            detailSliderLocalBlurX = renderParams.blurRadius
            detailSliderLocalBlurY = renderParams.blurRadiusY
        }
        samplingRecovery.succeeded(diagnosticNow)
        if (submittedRimStrength != renderParams.spec) submittedRimStrength = renderParams.spec
        val directionalRim = renderParams.directionalRim && renderParams.spec > 0f
        if (submittedDirectionalRim != directionalRim) submittedDirectionalRim = directionalRim
        return true
    }

    /** 把背景来源画进 renderNode（节点局部坐标，原点在外扩后的录制区左上角） */
    private fun recordBackdrop(
        parent: View,
        glassView: View,
        margin: Int,
        recW: Int,
        recH: Int,
        screen: ScreenBackdrop?,
        originX: Int = 0,
        originY: Int = 0,
        includeLocalScene: Boolean = false,
        lockCardScene: Boolean = false,
        hasParentOrigin: Boolean = true,
        inputWork: PanelInputWork? = null,
    ): Boolean {
        val bitmap = screen?.bitmap?.takeUnless { it.isRecycled }
        val screenX = location[0] + originX
        val screenY = location[1] + originY
        if (!includeLocalScene && bitmap != null && recordedBitmap != null) {
            if (bitmap !== recordedBitmap) {
                if (inputWork != null) inputWork.screenFrameChanged++
            } else if (recordedScreenTransform != screenTransformActive ||
                (screenTransformActive && !screenGlobalValues.contentEquals(recordedGlobalValues)) ||
                recordedInputScale != blurInputScale || screen.scale != recordedScale ||
                screen.originX != recordedSourceX || screen.originY != recordedSourceY ||
                recW != recordedWidth || recH != recordedHeight || margin != recordedMargin
            ) {
                if (inputWork != null) inputWork.geometryChanged++
            } else if (screenX == recordedX && screenY == recordedY) {
                if (renderNode.hasDisplayList()) {
                    lensInputCacheHits++
                    if (inputWork != null) inputWork.cacheHits++
                    return true
                }
                if (inputWork != null) inputWork.coldOrLocal++
            } else if (inputWork != null) {
                inputWork.movedOnly++
            }
        } else if (inputWork != null) {
            inputWork.coldOrLocal++
        }
        lensInputRecordAttempts++
        // Invalidate before recording so exceptions never publish a valid cache key.
        recordedBitmap = null
        val target = if (blurInputScale < 1f) blurInputNode else renderNode
        val inputW = ceil(recW * blurInputScale).toInt().coerceAtLeast(1)
        val inputH = ceil(recH * blurInputScale).toInt().coerceAtLeast(1)
        if (target === blurInputNode) blurInputPosition.applyTo(target, inputWork, 0, 0, inputW, inputH)
        val recordingCanvas = target.beginRecording(inputW, inputH)
        try {
            neutralizeRecordingCanvas(recordingCanvas)
            recordingCanvas.scale(blurInputScale, blurInputScale)
            if (lockCardScene) {
                recordingCanvas.translate((margin - originX).toFloat(), (margin - originY).toFloat())
                if (!LockCardBackdrop.draw(recordingCanvas, parent, glassView, blurInputScale)) return false
            } else if (screen != null && !screen.bitmap.isRecycled) {
                // 屏幕坐标对齐：截图的 source origin 映射到它在真实屏幕上的位置。
                val glassX = location[0].toFloat() + originX
                val glassY = location[1].toFloat() + originY
                if (screenTransformActive) {
                    // inverse(global) cancels the scale/skew applied when this node
                    // is presented by AppWidgetHostView. Translation alone drifts.
                    recordingCanvas.translate((margin - originX).toFloat(), (margin - originY).toFloat())
                    recordingCanvas.concat(screenLocalMatrix)
                } else recordingCanvas.translate(margin - glassX, margin - glassY)
                // Workspace pages can move an entire screen width offscreen.
                // A margin-sized edge strip leaves transparent input beyond it;
                // the lens interprets that input as black while the page slides.
                // Clamp the bitmap over the complete recording, at any position.
                // All cards reading this exact capture use the same immutable
                // bitmap->screen mapping. Card transforms stay on this canvas.
                val previous = paintBackdrop
                if (inputWork == null || previous == null || screen.bitmap !== previous.bitmap ||
                    screen.scale != previous.scale || screen.originX != previous.originX ||
                    screen.originY != previous.originY
                ) {
                    clampedPaint.shader = ScreenShaderCache.get(screen.bitmap, screen.scale,
                        screen.originX, screen.originY)
                    paintBackdrop = screen
                } else {
                    inputWork.sourceShaderReuses++
                }
                recordingCanvas.drawPaint(clampedPaint)
                // BitmapShader.CLAMP already fills all edges and corners.
                if (includeLocalScene) {
                    val save = recordingCanvas.save()
                    try {
                        // Screen capture supplies other windows/wallpaper; the
                        // ordered view pass supplies Home cards below this lens.
                        val rootLocation = IntArray(2)
                        parent.getLocationOnScreen(rootLocation)
                        recordingCanvas.translate(rootLocation[0].toFloat(), rootLocation[1].toFloat())
                        backdropCapture.draw(recordingCanvas, parent, glassView, samplingRecovery.scale(1f))
                    } finally { recordingCanvas.restoreToCount(save) }
                }
            } else {
                if (!hasParentOrigin) parent.getLocationOnScreen(parentLocation)
                val offsetX = (location[0] - parentLocation[0]).toFloat()
                val offsetY = (location[1] - parentLocation[1]).toFloat()
                recordingCanvas.translate(
                    margin - offsetX - originX,
                    margin - offsetY - originY,
                )
                // 硬件画布上父视图绘制子视图不走 View.draw；BackdropCapture
                // 负责跳过玻璃分支，避免录制重入与 RenderNode 成环。
                backdropCapture.draw(recordingCanvas, parent, glassView, samplingRecovery.scale(1f))
            }
        } finally {
            target.endRecording()
        }
        if (target === blurInputNode && (inputWrapperWidth != recW || inputWrapperHeight != recH ||
            inputWrapperScale != blurInputScale || !renderNode.hasDisplayList())) {
            val output = renderNode.beginRecording(recW, recH)
            try {
                neutralizeRecordingCanvas(output)
                output.scale(1f / blurInputScale, 1f / blurInputScale)
                output.drawRenderNode(blurInputNode)
            } finally { renderNode.endRecording() }
            inputWrapperWidth = recW
            inputWrapperHeight = recH
            inputWrapperScale = blurInputScale
        } else if (target === renderNode) {
            inputWrapperScale = Float.NaN
        }
        recordedInputScale = blurInputScale
        if (bitmap != null) {
            recordedBitmap = bitmap
            recordedScreenTransform = screenTransformActive
            if (screenTransformActive) screenGlobalValues.copyInto(recordedGlobalValues)
            recordedScale = screen!!.scale
            recordedX = screenX
            recordedY = screenY
            recordedSourceX = screen.originX
            recordedSourceY = screen.originY
            recordedWidth = recW
            recordedHeight = recH
            recordedMargin = margin
        }
        return true
    }

    /**
     * 采样安全区。向内采样时是视图矩形（旧行为）；向外采样时是整个录制区与背景来源
     * 矩形的交集——来源之外没有内容，读到的是透明黑。滚动时来源边界逐帧移动，量化到
     * 4px 免得每帧重建 effect；玻璃离来源边缘超过 margin 时安全区恒为整个录制区
     *
     * @return 安全区是否变化（变化则需重建 effect）
     */
    private fun updateSampleBounds(
        outward: Boolean,
        margin: Int,
        width: Int,
        height: Int,
        recW: Int,
        recH: Int,
        offsetX: Float,
        offsetY: Float,
        parentW: Int,
        parentH: Int
    ): Boolean {
        val loX: Float
        val loY: Float
        val hiX: Float
        val hiY: Float
        if (outward) {
            val pl = margin - offsetX
            val pt = margin - offsetY
            loX = max(1f, floor(max(1f, pl + 1f) / 4f) * 4f)
            loY = max(1f, floor(max(1f, pt + 1f) / 4f) * 4f)
            hiX = max(loX, min(recW - 1f, ceil(min(recW - 1f, pl + parentW - 1f) / 4f) * 4f))
            hiY = max(loY, min(recH - 1f, ceil(min(recH - 1f, pt + parentH - 1f) / 4f) * 4f))
        } else {
            // Inward describes displacement direction, not the input image bounds.
            // recordBackdrop supplies real pixels in the margin around the lens.
            // Clamping to the shape collapses those samples onto its two edges
            // as an animated volume capsule shrinks, flattening the refraction.
            // Include the recorded margin; screen edges are extended by clampEdge.
            loX = 1f
            loY = 1f
            hiX = (recW - 1f).coerceAtLeast(loX)
            hiY = (recH - 1f).coerceAtLeast(loY)
        }
        val changed = loX != sampleLoX || loY != sampleLoY || hiX != sampleHiX || hiY != sampleHiY
        sampleLoX = loX
        sampleLoY = loY
        sampleHiX = hiX
        sampleHiY = hiY
        return changed
    }

    private fun detailSliderLocalBlur(radius: Float, axisScale: Float): Float {
        // Native detail animations use independent X/Y scales. Bound the inverse
        // for nearly collapsed views, and quantize to avoid subpixel effect churn.
        val scale = kotlin.math.abs(axisScale).coerceIn(0.25f, 4f)
        if (!scale.isFinite() || scale == 1f) return radius
        return (kotlin.math.round(radius / scale * 2f) / 2f).coerceAtLeast(0.01f)
    }

    /**
     * 构建效果链：模糊（内层）→ 透镜着色器（外层）
     */
    private fun effectFor(p: LensParams, margin: Int, width: Int, height: Int, controlCard: Boolean): RenderEffect {
        val key = if (controlCard) ControlEffectKey(
            p, margin, width, height, sampleLoX, sampleLoY, sampleHiX, sampleHiY, blurInputScale < 1f,
        ) else null
        if (key != null) synchronized(controlEffects) {
            controlEffects[key]?.let {
                controlEffectHits++
                return it
            }
            controlEffectMisses++
        }
        val sh = shader ?: RuntimeShader(LENS_AGSL).also { shader = it }
        val effect = try {
            buildEffect(sh, p, margin, width, height)
        } catch (error: Exception) {
            lastShaderParams = null
            throw error
        }
        if (key != null) synchronized(controlEffects) {
            controlEffects[key] = effect
            if (controlEffects.size > CONTROL_EFFECT_LIMIT) controlEffects.remove(controlEffects.keys.first())
        }
        return effect
    }

    private fun buildEffect(
        sh: RuntimeShader,
        p: LensParams,
        margin: Int,
        width: Int,
        height: Int,
    ): RenderEffect {
        val previous=lastShaderParams
        var writes=0
        var skips=0
        lensEffectBuildAttempts++
        if (previous == null || margin != lastShaderMargin) {
            sh.setFloatUniform("margin", margin.toFloat())
            writes++
        } else skips++
        if (previous == null || width != lastShaderWidth || height != lastShaderHeight) {
            sh.setFloatUniform("viewSize", width.toFloat(), height.toFloat())
            writes++
        } else skips++
        if (previous == null || p.shape1CX.toBits() != previous.shape1CX.toBits() || p.shape1CY.toBits() != previous.shape1CY.toBits() || p.shape1HW.toBits() != previous.shape1HW.toBits() || p.shape1HH.toBits() != previous.shape1HH.toBits()) {
            sh.setFloatUniform("shape1", p.shape1CX, p.shape1CY, p.shape1HW, p.shape1HH)
            writes++
        } else skips++
        if (previous == null || p.radius1TL.toBits() != previous.radius1TL.toBits() || p.radius1TR.toBits() != previous.radius1TR.toBits() || p.radius1BR.toBits() != previous.radius1BR.toBits() || p.radius1BL.toBits() != previous.radius1BL.toBits()) {
            sh.setFloatUniform("radii1", p.radius1TL, p.radius1TR, p.radius1BR, p.radius1BL)
            writes++
        } else skips++
        if (previous == null || p.lens1CX.toBits() != previous.lens1CX.toBits() || p.lens1CY.toBits() != previous.lens1CY.toBits() || p.lens1HW.toBits() != previous.lens1HW.toBits() || p.lens1HH.toBits() != previous.lens1HH.toBits()) {
            sh.setFloatUniform("shape1L", p.lens1CX, p.lens1CY, p.lens1HW, p.lens1HH)
            writes++
        } else skips++
        if (previous == null || p.rimSoft.toBits() != previous.rimSoft.toBits()) {
            sh.setFloatUniform("rimSoft", p.rimSoft)
            writes++
        } else skips++
        if (previous == null || p.shape2CX.toBits() != previous.shape2CX.toBits() || p.shape2CY.toBits() != previous.shape2CY.toBits() || p.shape2HW.toBits() != previous.shape2HW.toBits() || p.shape2HH.toBits() != previous.shape2HH.toBits()) {
            sh.setFloatUniform("shape2", p.shape2CX, p.shape2CY, p.shape2HW, p.shape2HH)
            writes++
        } else skips++
        if (previous == null || p.radius2.toBits() != previous.radius2.toBits()) {
            sh.setFloatUniform("radius2", p.radius2)
            writes++
        } else skips++
        if (previous == null || p.blendK.toBits() != previous.blendK.toBits()) {
            sh.setFloatUniform("blendK", p.blendK)
            writes++
        } else skips++
        if (previous == null || p.bevel.toBits() != previous.bevel.toBits()) {
            sh.setFloatUniform("bevel", p.bevel)
            writes++
        } else skips++
        if (previous == null || p.refract.toBits() != previous.refract.toBits()) {
            sh.setFloatUniform("refractPx", p.refract)
            writes++
        } else skips++
        if (previous == null || p.falloff.toBits() != previous.falloff.toBits()) {
            sh.setFloatUniform("falloff", p.falloff)
            writes++
        } else skips++
        if (previous == null || p.outward != previous.outward) {
            sh.setFloatUniform("refractDir", if (p.outward) 1f else -1f)
            writes++
        } else skips++
        sh.setFloatUniform("sampleLo", sampleLoX, sampleLoY)
        writes++
        sh.setFloatUniform("sampleHi", sampleHiX, sampleHiY)
        writes++
        if (previous == null || p.dispersion.toBits() != previous.dispersion.toBits()) {
            sh.setFloatUniform("dispersion", p.dispersion)
            writes++
        } else skips++
        if (previous == null || p.lightX.toBits() != previous.lightX.toBits() || p.lightY.toBits() != previous.lightY.toBits()) {
            sh.setFloatUniform("lightDir", p.lightX, p.lightY)
            writes++
        } else skips++
        if (previous == null || p.spec.toBits() != previous.spec.toBits()) {
            sh.setFloatUniform("specStrength", p.spec)
            writes++
        } else skips++
        if (previous == null || p.directionalRim != previous.directionalRim) {
            sh.setFloatUniform("directionalRim", if (p.directionalRim) 1f else 0f)
            writes++
        } else skips++
        if (previous == null || p.rimBandMax.toBits() != previous.rimBandMax.toBits()) {
            sh.setFloatUniform("rimBandMax", p.rimBandMax)
            writes++
        } else skips++
        if (previous == null || p.bottomEdgeSoftening.toBits() != previous.bottomEdgeSoftening.toBits()) {
            sh.setFloatUniform("bottomEdgeSoftening", p.bottomEdgeSoftening)
            writes++
        } else skips++
        if (previous == null || p.tint != previous.tint) {
            sh.setFloatUniform(
                "tintColor",
                Color.red(p.tint) / 255f,
                Color.green(p.tint) / 255f,
                Color.blue(p.tint) / 255f,
                Color.alpha(p.tint) / 255f
            )
            writes++
        } else skips++
        if (previous == null || p.adaptiveTint != previous.adaptiveTint) {
            sh.setFloatUniform("adaptiveTint", if (p.adaptiveTint) 1f else 0f)
            writes++
        } else skips++
        if (previous == null || p.materialStrength.toBits() != previous.materialStrength.toBits()) {
            sh.setFloatUniform("materialStrength", p.materialStrength)
            writes++
        } else skips++
        if (previous == null || p.backdropOpacity != previous.backdropOpacity) {
            sh.setFloatUniform("backdropOpacity", p.backdropOpacity)
            writes++
        } else skips++
        if (previous == null || p.glassTint != previous.glassTint) {
            sh.setFloatUniform(
                "glassTint",
                Color.red(p.glassTint) / 255f,
                Color.green(p.glassTint) / 255f,
                Color.blue(p.glassTint) / 255f,
                Color.alpha(p.glassTint) / 255f
            )
            writes++
        } else skips++
        if (previous == null || p.dim.toBits() != previous.dim.toBits()) {
            sh.setFloatUniform("dimAmount", p.dim)
            writes++
        } else skips++
        if (previous == null || p.highlightProtection.toBits() != previous.highlightProtection.toBits()) {
            sh.setFloatUniform("highlightProtection", p.highlightProtection)
            writes++
        } else skips++
        if (previous == null || p.transmissionAttenuation.toBits() != previous.transmissionAttenuation.toBits()) {
            sh.setFloatUniform("transmissionAttenuation", p.transmissionAttenuation)
            writes++
        } else skips++
        if (previous == null || p.saturation.toBits() != previous.saturation.toBits()) {
            sh.setFloatUniform("satFactor", p.saturation / 100f)
            writes++
        } else skips++
        if (previous == null || p.press.toBits() != previous.press.toBits()) {
            sh.setFloatUniform("press", p.press)
            writes++
        } else skips++
        if (previous == null || p.touchX.toBits() != previous.touchX.toBits() || p.touchY.toBits() != previous.touchY.toBits()) {
            sh.setFloatUniform("touchPos", p.touchX, p.touchY)
            writes++
        } else skips++
        if (previous == null || p.touchAmp.toBits() != previous.touchAmp.toBits()) {
            sh.setFloatUniform("touchAmp", p.touchAmp)
            writes++
        } else skips++

        // RenderEffect 在创建时复制 shader 的 uniform；更新 RuntimeShader
        // 不会改变旧 effect。复用首帧 lens 会把原子岛锁在入场的小尺寸，
        // 即使 View 已铺满，玻璃仍只画在左上角。draw() 已按参数/尺寸去重，
        // 这里只在它们变化时重建透镜；单独缓存不依赖几何的模糊输入。
        lensUniformWrites+=writes
        lensUniformSkips+=skips
        val lens = RenderEffect.createRuntimeShaderEffect(sh, "content")
        lastShaderParams = p
        lastShaderMargin = margin
        lastShaderWidth = width
        lastShaderHeight = height
        if (blurInputScale < 1f || p.blurRadius <= 0.01f) return lens
        if (cachedBlurRadius != p.blurRadius || cachedBlurRadiusY != p.blurRadiusY || cachedBlur == null) {
            cachedBlur = RenderEffect.createBlurEffect(
                p.blurRadius, p.blurRadiusY, Shader.TileMode.CLAMP,
            )
            cachedBlurRadius = p.blurRadius
            cachedBlurRadiusY = p.blurRadiusY
        }
        return RenderEffect.createChainEffect(lens, checkNotNull(cachedBlur))
    }

    /** 只有模糊输入可跨几何变化复用，透镜包含当前尺寸与形状快照。 */
    private var cachedBlur: RenderEffect? = null
    private var cachedBlurRadius = Float.NaN
    private var cachedBlurRadiusY = Float.NaN
    private var lastShaderParams: LensParams? = null
    private var lastShaderMargin = -1
    private var lastShaderWidth = 0
    private var lastShaderHeight = 0

    // Each node is private to this renderer. Keep its last submitted bounds
    // on the recording side to avoid a native call when only the pixels change.
    private class NodePosition {
        private var valid = false
        private var left = 0
        private var top = 0
        private var right = 0
        private var bottom = 0

        fun applyTo(node: RenderNode, work: PanelInputWork?, left: Int, top: Int, right: Int, bottom: Int) {
            if (valid && this.left == left && this.top == top && this.right == right && this.bottom == bottom) {
                if (work != null) work.nodePositionSkips++
                return
            }
            node.setPosition(left, top, right, bottom)
            this.left = left
            this.top = top
            this.right = right
            this.bottom = bottom
            valid = true
            if (work != null) work.nodePositionWrites++
        }

        fun reset() {
            valid = false
        }
    }

    fun release() {
        // Discarding recordings alone leaves the node's effect/shader graph alive.
        renderPosition.reset()
        layerPosition.reset()
        blurInputPosition.reset()
        renderNode.setRenderEffect(null)
        blurInputNode.setRenderEffect(null)
        blurInputNode.discardDisplayList()
        recordedInputScale = Float.NaN
        inputBlurRadius = Float.NaN
        inputBlurRadiusY = Float.NaN
        inputEffectMode = "released"
        layerNode.setRenderEffect(null)
        renderNode.discardDisplayList()
        layerNode.discardDisplayList()
        shader = null
        lastShaderParams = null
        cachedBlur = null
        cachedBlurRadius = Float.NaN
        cachedBlurRadiusY = Float.NaN
        lastParams = null
        recordedBitmap = null
        layerWidth = 0
        clampedPaint.shader = null
        paintBackdrop = null
        inputWrapperWidth = 0
        inputWrapperHeight = 0
        inputWrapperScale = Float.NaN
        layerHeight = 0
    }
}
