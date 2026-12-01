package com.example.liquidglass

import android.graphics.*

/** One optical kernel with QS. Only the shape distance/coverage is adapted to arbitrary clock glyphs. */
internal object LockscreenLensKernel {
    /** Scale the optical shoulder with the disc, keeping its centre undistorted. */
    fun shortcutOptics(shortSide: Float, style: FloatArray): Pair<Float, Float> {
        val bevel = style[0].coerceIn(shortSide * .14f, shortSide * .18f)
        return bevel to style[1].coerceIn(bevel * 1.8f, bevel * 2.4f)
    }

    private var prepared = 0L
    private var lastProfile = "not-prepared"
    val source: String by lazy {
        val shared = GlassLensRenderer.LENS_AGSL
        val start = shared.indexOf("            float lensSDF(float2 p) {")
        val end = shared.indexOf("            half4 main(float2 coord)", start)
        check(start >= 0 && end > start) { "shared-lens-shape-contract-changed" }
        val shape = """
            float lensSDF(float2 p) {
                if (maskMode > 4.5) {
                    return length(p - (maskBounds.xy + maskBounds.zw) * 0.5)
                        - min(maskBounds.z - maskBounds.x, maskBounds.w - maskBounds.y) * 0.5;
                }
                if (maskMode > 3.5) {
                    float2 center = (maskBounds.xy + maskBounds.zw) * 0.5;
                    float outerRadius = min(maskBounds.z - maskBounds.x, maskBounds.w - maskBounds.y) * 0.5;
                    float halfWidth = maskRingWidth * 0.5;
                    return abs(length(p - center) - (outerRadius - halfWidth)) - halfWidth;
                }
                if (maskMode > 2.5) {
                    float4 field = float4(distanceField.eval(p));
                    return (field.r - 0.5) * 128.0 * distanceScale;
                }
                float2 center = (maskBounds.xy + maskBounds.zw) * 0.5;
                float2 halfSize = (maskBounds.zw - maskBounds.xy) * 0.5;
                if (maskMode > 0.5 && maskMode < 1.5) {
                    return sdRoundedBox(p - center, halfSize, maskRadius);
                }
                if (maskMode > 1.5) {
                    float2 q = p - center;
                    float k0 = length(q / halfSize);
                    float k1 = length(q / (halfSize * halfSize));
                    return k1 > 0.00001 ? k0 * (k0 - 1.0) / k1 : -min(halfSize.x, halfSize.y);
                }
                // A bounded blurred-alpha field supplies signed shape distance.
                // Refraction, falloff, dispersion, tint, vibrancy and specular code below remain QS code.
                float a = glyph.eval(p).a * 0.2;
                a += glyph.eval(p + float2(12,0)).a * 0.1;
                a += glyph.eval(p - float2(12,0)).a * 0.1;
                a += glyph.eval(p + float2(0,12)).a * 0.1;
                a += glyph.eval(p - float2(0,12)).a * 0.1;
                a += glyph.eval(p + float2(9,9)).a * 0.1;
                a += glyph.eval(p - float2(9,9)).a * 0.1;
                a += glyph.eval(p + float2(9,-9)).a * 0.1;
                a += glyph.eval(p + float2(-9,9)).a * 0.1;
                return (0.5 - a) * 128.0;
            }

        """
        val result = (shared.substring(0, start) + shape + shared.substring(end))
            .replace("uniform shader content;", "uniform shader content;\nuniform shader glyph;\nuniform shader distanceField;\nuniform float distanceScale;\nuniform float maskMode;\nuniform float4 maskBounds;\nuniform float maskRadius;\nuniform float maskRingWidth;")
            .replace("float cov = clamp(0.5 - d / 1.5, 0.0, 1.0);", "float cov = maskMode > 2.5 && maskMode < 3.5 ? distanceField.eval(p).g : gaussianInput > 0.5 ? clamp(0.5 - d / 1.5, 0.0, 1.0) : glyph.eval(coord).a;")
            .replace("float t = clamp(-d / max(bevel, 1.0), 0.0, 1.0);", "float t = clamp(-d / max(bevel, 1.0), 0.0, 1.0);\nfloat bodyMaterial = materialStrength * smoothstep(0.25, 0.90, t);")
            .replace("* materialStrength", "* bodyMaterial")
            .replace("if (adaptiveTint > 0.5) {", """
                if (typography > 0.5) {
                    // A glass numeral is foreground: a light body preserves its volume on bright wallpaper.
                    col = mix(col, float3(1.0), 0.05 * bodyMaterial);
                } else {
                    // Widget opacity controls its body, independently of the narrow optical rim.
                    // Use a bounded neutral transmission layer instead of painting bright wallpaper white.
                    float bodyLuma = dot(col, float3(0.2126, 0.7152, 0.0722));
                    // White wallpaper needs transmission headroom even at maximum transparency.
                    // Scale RGB together to retain the sampled hue; do not add a white veil.
                    float peak = max(col.r, max(col.g, col.b));
                    float brightWeight = smoothstep(0.72, 1.0, bodyLuma);
                    float safePeak = min(peak, 0.90);
                    if (maskMode > 3.5) {
                        col *= mix(1.0, safePeak / max(peak, 0.0001), brightWeight);
                    }
                    bodyLuma = dot(col, float3(0.2126, 0.7152, 0.0722));
                    float3 bodyTone = mix(col, float3(clamp(bodyLuma, 0.25, 0.72)), 0.30);
                    col = mix(col, bodyTone, 0.55 * bodyMaterial);
                }
                // Retain the shared tint block for the clock only; the widget has its own body above.
                if (typography > 0.5 && adaptiveTint > 0.5) {
            """)
            .replace("slope *= 1.0 - bottomWeight;", """
                if (clearWidget > 0.5 && !flatInterior) {
                    // The same inward profile follows the actual outline normals on straight and curved edges.
                    slope = edge * edge * (3.0 - 2.0 * edge);
                }
                slope *= 1.0 - bottomWeight;
            """)
            .replace("float lum = dot(col, float3(0.2126, 0.7152, 0.0722));", """
                if (clearWidget > 0.5) {
                    float3 aligned = float3(content.eval(coord).rgb);
                    float band = 1.0 - smoothstep(0.55, 1.0, t);
                    float3 weights = float3(0.2126, 0.7152, 0.0722);
                    float alignedLuma = dot(aligned, weights);
                    float delta = dot(col, weights) - alignedLuma;
                    // Express refraction as a translucent highlight or shadow over the live wallpaper.
                    float headroom = delta >= 0.0 ? 1.0 - alignedLuma : alignedLuma;
                    float edgeAlpha = band * min(abs(delta) / max(headroom, 0.10), 0.42);
                    float bodyAlpha = materialStrength * materialStrength * (1.0 - band);
                    float3 neutralEdge = float3(delta >= 0.0 ? edgeAlpha : 0.0);
                    float4 outputColor = float4((neutralEdge + aligned * bodyAlpha) * cov,
                        (edgeAlpha + bodyAlpha) * cov);
                    if (directionalRim > 0.5 && !flatInterior && d > -5.2) {
                        float3 rim = directionalRimLighting(d, n, dot(n, -lightDir), cov,
                            smoothstep(0.45, 0.95, alignedLuma), rimBandMax, specStrength);
                        outputColor = compositeDirectionalRim(outputColor, rim);
                    }
                    return half4(outputColor);
                }
                // Compare the displaced edge sample with the wallpaper directly under it.
                // A bright patch pulled across a dark edge should not become a white band.
                if (typography < 0.5 && maskMode < 3.5 && !flatInterior) {
                    float3 aligned = float3(content.eval(coord).rgb);
                    float3 lumaWeights = float3(0.2126, 0.7152, 0.0722);
                    float localLuma = dot(aligned, lumaWeights);
                    float importedLight = max(dot(col, lumaWeights) - localLuma, 0.0);
                    float excessLight = max(importedLight - 0.10, 0.0);
                    float retainLocal = (excessLight - excessLight / (1.0 + 8.0 * excessLight)) / max(importedLight, 0.0001);
                    col = mix(col, aligned, retainLocal);
                }
                // Frost/tint belongs to the body. The rim keeps its full optical signal at every slider value.
                if (bodyMaterial > 0.001 && gaussianInput < 0.5) {
                    float r = 10.0 * opticalScale * bodyMaterial;
                    float3 body = float3(content.eval(coord).rgb) * 0.25;
                    body += float3(content.eval(coord + float2(r,0)).rgb + content.eval(coord - float2(r,0)).rgb
                                 + content.eval(coord + float2(0,r)).rgb + content.eval(coord - float2(0,r)).rgb) * 0.125;
                    body += float3(content.eval(coord + float2(r,r)).rgb + content.eval(coord - float2(r,r)).rgb
                                 + content.eval(coord + float2(r,-r)).rgb + content.eval(coord + float2(-r,r)).rgb) * 0.0625;
                    col = mix(col, body, bodyMaterial);
                }
                float lum = dot(col, float3(0.2126, 0.7152, 0.0722));
            """)
            .replace("uniform float distanceScale;", "uniform float distanceScale;\nuniform float opticalScale;\nuniform float gaussianInput;\nuniform float typography;\nuniform float clearWidget;")
            .replace("float protectedSpec = spec * mix(1.0, 0.70, highlightProtection * brightBackdrop);", """
                // A narrow continuous surface reflection plus an inset transmission shadow gives volume.
                // Neither depends on body opacity. Directional reflection still supplies the main highlight.
                if (directionalRim <= 0.5 && !flatInterior && maskMode < 3.5) {
                    float rimPx = max(0.70, opticalScale);
                    float surface = clamp(1.0 - abs(d + rimPx) / (1.30 * rimPx), 0.0, 1.0) * cov;
                    float shoulder = exp(-pow((-d - 2.8 * rimPx) / (2.4 * rimPx), 2.0)) * cov;
                    float inset = exp(-pow((-d - 3.0 * rimPx) / (1.4 * rimPx), 2.0)) * cov;
                    float backFacing = smoothstep(0.1, 0.9, -facing);
                    col *= 1.0 - inset * (0.035 + 0.055 * backFacing);
                    spec += (surface * 0.12 + shoulder * 0.025) * specStrength;
                }
                if (typography > 0.5) {
                    // Lift transmitted wallpaper light without replacing its hue with a pale fixed tint.
                    float bodyLift = (0.06 + 0.04 * smoothstep(-0.65, 0.85, facing)) * smoothstep(0.10, 0.85, t);
                    col *= 1.0 + bodyLift;
                }
                if (directionalRim <= 0.5 && maskMode > 3.5) {
                    spec = 0.14 * exp(-pow((-d - 0.7 * opticalScale) / max(0.65 * opticalScale, 0.5), 2.0))
                        * (0.45 + 0.55 * abs(facing)) * cov;
                }
                float protectedSpec = spec * mix(1.0, 0.70, highlightProtection * brightBackdrop);
                if (typography < 0.5) protectedSpec = min(protectedSpec, 0.28);
            """)
            .replace("lensSDF(p + float2(1.0, 0.0))", "lensSDF(p + float2(2.0, 0.0))")
            .replace("lensSDF(p - float2(1.0, 0.0))", "lensSDF(p - float2(2.0, 0.0))")
            .replace("lensSDF(p + float2(0.0, 1.0))", "lensSDF(p + float2(0.0, 2.0))")
            .replace("lensSDF(p - float2(0.0, 1.0))", "lensSDF(p - float2(0.0, 2.0))")
            .replace("col += float3(protectedSpec) * mix(float3(1.0), float3(1.0) - col, highlightProtection);",
                """
                    if (typography < 0.5) protectedSpec *= 1.0 - 0.85 * smoothstep(0.72, 0.95, dot(col, float3(0.2126, 0.7152, 0.0722)));
                    col += float3(protectedSpec) * mix(float3(1.0), float3(1.0) - col, highlightProtection);
                    // Compress the finished widget color so blur and reflection cannot refill the white headroom.
                    // Scale all channels equally. The narrow rim remains independent of the body slider.
                    if (typography < 0.5 && maskMode < 3.5) {
                        float peak = max(col.r, max(col.g, col.b));
                        float chroma = (peak - min(col.r, min(col.g, col.b))) / max(peak, 0.0001);
                        float neutral = 1.0 - smoothstep(0.15, 0.65, chroma);
                        float shoulderCompression = mix(5.8, 9.5, bodyMaterial);
                        float excess = max(min(peak, 1.0) - 0.58, 0.0);
                        float shoulder = 0.58 + excess / (1.0 + excess * shoulderCompression);
                        col *= mix(1.0, min(peak, shoulder) / max(peak, 0.0001), neutral);
                    }
                """)
        check("float4 outputColor =" in result && "float bodyMaterial =" in result &&
            "float3 body =" in result && "float surface =" in result &&
            "protectedSpec = min(protectedSpec, 0.28)" in result && "float shoulderCompression =" in result &&
            "float importedLight =" in result && "if (clearWidget > 0.5)" in result) { "lock-body-rim-contract-changed" }
        result
    }

    @JvmOverloads
    fun effect(shader: RuntimeShader, content: Shader, width: Int, height: Int, strength: Float, style: FloatArray,
               distance: BitmapShader? = null, distanceScale: Float = 1f, shape: FloatArray? = null,
               pixelScale: Float = 1f, edgeLimit: Float = 0f, backgroundInput: Boolean = false,
               margin: Int = 0, blurRadius: Float = 0f, typography: Boolean = false,
               clearWidget: Boolean = false, widgetRefraction: Float = 0f): RenderEffect {
        require(style.size == 9 && style.all { it.isFinite() } && pixelScale > 0f && pixelScale.isFinite())
        (content as? BitmapShader)?.setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
        distance?.setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
        shader.setInputShader("content", content)
        if (backgroundInput) shader.setInputShader("glyph", content)
        if (distance != null) shader.setInputBuffer("distanceField", distance)
        else shader.setInputShader("distanceField", content)
        shader.setFloatUniform("distanceScale", distanceScale)
        shader.setFloatUniform("opticalScale", pixelScale)
        shader.setFloatUniform("gaussianInput", if (backgroundInput) 1f else 0f)
        shader.setFloatUniform("typography", if (typography) 1f else 0f)
        shader.setFloatUniform("clearWidget", if (clearWidget) 1f else 0f)
        shader.setFloatUniform("maskMode", if (distance != null) 3f else shape?.get(0) ?: 0f)
        shader.setFloatUniform("maskBounds", shape?.copyOfRange(1, 5) ?: floatArrayOf(0f, 0f, width.toFloat(), height.toFloat()))
        shader.setFloatUniform("maskRadius", shape?.get(5) ?: 0f)
        shader.setFloatUniform("maskRingWidth", shape?.getOrNull(6) ?: 0f)
        shader.setFloatUniform("margin", margin.toFloat())
        shader.setFloatUniform("viewSize", width.toFloat(), height.toFloat())
        shader.setFloatUniform("shape1", width/2f, height/2f, width/2f, height/2f)
        shader.setFloatUniform("shape1L", width/2f, height/2f, width/2f, height/2f)
        shader.setFloatUniform("radii1", 0f,0f,0f,0f)
        shader.setFloatUniform("shape2", 0f,0f,0f,0f)
        shader.setFloatUniform("radius2", 0f)
        shader.setFloatUniform("blendK", 0f)
        shader.setFloatUniform("rimSoft", .20f * pixelScale)
        // A panel's 160px displacement cannot be applied to a thin numeral stroke.
        // Preserve a flat body and a distinct optical rim in each actual shape.
        val requestedLimit = if (edgeLimit > 0f) edgeLimit else minOf(width, height) * .12f
        val shapeMode = shape?.get(0)
        val shortcut = if (shapeMode == 5f)
            shortcutOptics(minOf(shape[3] - shape[1], shape[4] - shape[2]) / pixelScale, style)
        else null
        val widget = !typography && (shapeMode ?: 0f) < 3.5f
        val localLimit = if (clearWidget) {
            val shortSide = if (shape != null) minOf(width.toFloat(), height.toFloat(), shape[3] - shape[1], shape[4] - shape[2])
                else minOf(width, height).toFloat()
            HookGlassController.standardCardBevelCap(shortSide)
        } else if (shapeMode == 5f) minOf(shape[3] - shape[1], shape[4] - shape[2]) * .10f
            else if (shapeMode == 4f) (shape.getOrNull(6) ?: 0f) * .45f
            else if (typography) requestedLimit else minOf(requestedLimit, minOf(width, height) * if (widget) .10f else .12f)
        val bevel = (shortcut?.first?.times(pixelScale) ?: minOf(style[0] * pixelScale, localLimit)).coerceAtLeast(2f * pixelScale)
        val refraction = if (shortcut != null) shortcut.second * pixelScale
        else if (clearWidget) widgetRefraction else minOf(style[1] * pixelScale, bevel * when {
            shapeMode == 4f -> 1.5f
            shapeMode == 5f || typography || widget -> 1.65f
            else -> 2.80f
        })
        shader.setFloatUniform("bevel", bevel)
        shader.setFloatUniform("refractPx", refraction)
        // A broad inward compression band stays visible on small components; never inherit outward QS presets.
        shader.setFloatUniform("falloff", if (clearWidget) style[2] else .65f)
        shader.setFloatUniform("refractDir", -1f)
        // BitmapShader directly samples outside the glyph; clamp to view plus optical margin.
        shader.setFloatUniform("sampleLo", if (backgroundInput) 0f else -220f * pixelScale, if (backgroundInput) 0f else -220f * pixelScale)
        shader.setFloatUniform("sampleHi", if (backgroundInput) width+2f*margin-1 else width+220f*pixelScale,
            if (backgroundInput) height+2f*margin-1 else height+220f*pixelScale)
        val dispersion = if (clearWidget) 0f else style[3].coerceAtMost(if (typography) .018f else if (widget) .012f else .025f)
        shader.setFloatUniform("dispersion", dispersion)
        shader.setFloatUniform("lightDir", .866f,.5f)
        shader.setFloatUniform("specStrength", if (typography) 1f else .42f)
        val directionalRim = GlassRimSettings.enabled
        shader.setFloatUniform("directionalRim", if (directionalRim) 1f else 0f)
        shader.setFloatUniform("rimBandMax", 6f * pixelScale)
        shader.setFloatUniform("bottomEdgeSoftening", 0f)
        shader.setFloatUniform("tintColor", 1f,1f,1f,if (typography) style[6] * .20f else 0f)
        shader.setFloatUniform("adaptiveTint", style[7])
        shader.setFloatUniform("materialStrength", strength)
        shader.setFloatUniform("backdropOpacity", 1f)
        shader.setFloatUniform("glassTint", 0f,0f,0f,0f)
        shader.setFloatUniform("dimAmount", 0f)
        shader.setFloatUniform("highlightProtection", 1f)
        shader.setFloatUniform("transmissionAttenuation", 0f)
        shader.setFloatUniform("satFactor", 1f)
        shader.setFloatUniform("press", 0f)
        shader.setFloatUniform("touchPos", 0f,0f)
        shader.setFloatUniform("touchAmp", 0f)
        // RenderEffect snapshots children/uniforms: construct AFTER all inputs are bound.
        val lens = RenderEffect.createRuntimeShaderEffect(shader, if (backgroundInput) "content" else "glyph")
        // Same ordering as GlassLensRenderer.buildEffect for notification cards: backdrop -> Gaussian -> lens.
        val effect = if (backgroundInput && blurRadius > 0f)
            RenderEffect.createChainEffect(lens, RenderEffect.createBlurEffect(blurRadius, blurRadius, Shader.TileMode.CLAMP)) else lens
        prepared++
        val role = if (clearWidget || widget) "widget" else if (typography) "clock" else "shortcut"
        lastProfile = "role=$role,body=$strength,bevel=$bevel,refraction=$refraction,shortcutOptics=broad-inward-shoulder-v8,dispersion=$dispersion,blur=$blurRadius,inward=true,clearTransmission=$clearWidget,outputShoulder=${widget && !clearWidget},directionalRim=$directionalRim"
        return effect
    }
    fun diagnosticState() = "visualModel=clear-lock-widget-v16 shaderAssembly=spec-expression-anchor-v2 widgetColor=neutral-translucent-rim widgetOpacity=squared-body-alpha widgetRim=straight-and-curved-inward uniformsPrepared=$prepared profile=[$lastProfile]"
}
