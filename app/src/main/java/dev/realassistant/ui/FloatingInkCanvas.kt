package dev.realassistant.ui

import android.graphics.RuntimeShader
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.realassistant.runtime.TimelineItem
import dev.realassistant.runtime.ToolCallStatus
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Analytical suminagashi marbling operation matching Floating Ink's GPU math:
 * - type 0: circular ink drop (x, y, radius, paletteKind 0=you 1=ai 2=read 3=write 4=fail, rings, wobbleSeed)
 * - type 1: linear comb/cut slice (origin x, y, width, dirX, dirY, strength)
 * - type 2: local finger push (origin x, y, radius, dx, dy)
 * - type 3: gentle vortex swirl (origin x, y, radius, angle)
 */
internal data class MarblingOp(
    val type: Int,
    val x: Float,
    val y: Float,
    val param: Float,
    val b0: Float,
    val b1: Float = 0f,
    val b2: Float = 0f,
    val itemIndex: Int = -1,
)

@Immutable
internal data class InkCamera(
    val zoom: Float = 1f,
    val centerX: Float = 0f,
    val centerY: Float = 0f,
    val rotationDeg: Float = 0f,
)

private const val MAX_MARBLING_OPS = 32

private const val FLOATING_INK_AGSL = """
uniform float2 uRes;
uniform float2 uCenter;
uniform float2 uRot;
uniform float2 uAudioPos;
uniform float uScale;
uniform float uTime;
uniform float uWet;
uniform float uAmp;
uniform float uWipe;
uniform float uSeed;
uniform float uDark;
uniform int uCount;
uniform float4 uA[32];
uniform float4 uB[32];

float h1(float n) { return fract(sin(n * 12.9898) * 43758.5453); }

float wob(float2 d, float s) {
    return 1.0 + 0.05 * sin(d.x * 3.1 + s * 6.0)
               + 0.04 * cos(d.y * 4.3 + s * 9.0)
               + 0.03 * sin((d.x - d.y) * 5.0 + s * 4.0);
}

half3 pal(float k, float idx) {
    float i = mod(idx, 4.0);
    if (k < 0.5) {
        if (i < 0.5) return mix(half3(0.800, 0.160, 0.400), half3(0.880, 0.110, 0.370), half(uDark));
        if (i < 1.5) return mix(half3(0.970, 0.720, 0.770), half3(1.000, 0.470, 0.620), half(uDark));
        if (i < 2.5) return mix(half3(0.460, 0.070, 0.250), half3(0.360, 0.020, 0.170), half(uDark));
        return mix(half3(0.985, 0.930, 0.920), half3(1.000, 0.800, 0.780), half(uDark));
    }
    if (k < 1.5) {
        if (i < 0.5) return mix(half3(0.070, 0.190, 0.430), half3(0.090, 0.240, 0.720), half(uDark));
        if (i < 1.5) return mix(half3(0.220, 0.460, 0.840), half3(0.220, 0.500, 0.980), half(uDark));
        if (i < 2.5) return mix(half3(0.740, 0.850, 0.950), half3(0.600, 0.800, 1.000), half(uDark));
        return mix(half3(0.050, 0.120, 0.300), half3(0.035, 0.085, 0.320), half(uDark));
    }
    if (k < 2.5) {
        if (i < 0.5) return mix(half3(0.100, 0.460, 0.420), half3(0.040, 0.500, 0.420), half(uDark));
        if (i < 1.5) return mix(half3(0.970, 0.970, 0.950), half3(0.700, 0.970, 0.850), half(uDark));
        if (i < 2.5) return mix(half3(0.550, 0.790, 0.710), half3(0.200, 0.740, 0.600), half(uDark));
        return mix(half3(0.060, 0.330, 0.320), half3(0.015, 0.240, 0.220), half(uDark));
    }
    if (k < 3.5) {
        if (i < 0.5) return mix(half3(0.970, 0.690, 0.100), half3(1.000, 0.670, 0.080), half(uDark));
        if (i < 1.5) return mix(half3(1.000, 0.860, 0.500), half3(1.000, 0.840, 0.420), half(uDark));
        if (i < 2.5) return mix(half3(0.840, 0.430, 0.030), half3(0.900, 0.420, 0.020), half(uDark));
        return mix(half3(1.000, 0.950, 0.800), half3(1.000, 0.930, 0.720), half(uDark));
    }
    return mix(half3(0.980, 0.980, 0.970), half3(0.035, 0.043, 0.070), half(uDark));
}

half3 glowCol(float k) {
    if (k < 0.5) return half3(0.620, 0.060, 0.250);
    if (k < 1.5) return half3(0.060, 0.220, 0.660);
    if (k < 2.5) return half3(0.020, 0.340, 0.270);
    return half3(0.660, 0.350, 0.030);
}

half3 gnd(float i) {
    float band = mod(i, 8.0) + mod(floor(uSeed * 2.0), 3.0) * 8.0;
    half d = half(uDark);
    if (band < 0.5) return mix(half3(0.955, 0.965, 0.980), half3(0.028, 0.036, 0.062), d);
    if (band < 1.5) return mix(half3(0.720, 0.830, 0.950), half3(0.050, 0.085, 0.175), d);
    if (band < 2.5) return mix(half3(0.955, 0.965, 0.980), half3(0.028, 0.036, 0.062), d);
    if (band < 3.5) return mix(half3(0.860, 0.920, 0.980), half3(0.040, 0.062, 0.120), d);
    if (band < 4.5) return mix(half3(0.970, 0.860, 0.870), half3(0.105, 0.045, 0.085), d);
    if (band < 5.5) return mix(half3(0.800, 0.910, 0.900), half3(0.030, 0.095, 0.110), d);
    if (band < 6.5) return mix(half3(0.955, 0.965, 0.980), half3(0.028, 0.036, 0.062), d);
    if (band < 7.5) return mix(half3(0.620, 0.760, 0.930), half3(0.062, 0.115, 0.235), d);
    if (band < 8.5) return mix(half3(0.985, 0.965, 0.945), half3(0.040, 0.031, 0.047), d);
    if (band < 9.5) return mix(half3(0.980, 0.800, 0.780), half3(0.150, 0.052, 0.088), d);
    if (band < 10.5) return mix(half3(0.985, 0.965, 0.945), half3(0.040, 0.031, 0.047), d);
    if (band < 11.5) return mix(half3(1.000, 0.910, 0.700), half3(0.135, 0.085, 0.035), d);
    if (band < 12.5) return mix(half3(0.985, 0.965, 0.945), half3(0.040, 0.031, 0.047), d);
    if (band < 13.5) return mix(half3(0.970, 0.880, 0.900), half3(0.095, 0.045, 0.085), d);
    if (band < 14.5) return mix(half3(0.800, 0.880, 0.960), half3(0.045, 0.062, 0.125), d);
    if (band < 15.5) return mix(half3(0.950, 0.700, 0.700), half3(0.185, 0.060, 0.085), d);
    if (band < 16.5) return mix(half3(0.960, 0.972, 0.945), half3(0.024, 0.042, 0.044), d);
    if (band < 17.5) return mix(half3(0.750, 0.890, 0.810), half3(0.030, 0.115, 0.095), d);
    if (band < 18.5) return mix(half3(0.960, 0.972, 0.945), half3(0.024, 0.042, 0.044), d);
    if (band < 19.5) return mix(half3(0.920, 0.950, 0.740), half3(0.085, 0.100, 0.035), d);
    if (band < 20.5) return mix(half3(0.960, 0.972, 0.945), half3(0.024, 0.042, 0.044), d);
    if (band < 21.5) return mix(half3(0.800, 0.900, 0.940), half3(0.035, 0.080, 0.110), d);
    if (band < 22.5) return mix(half3(1.000, 0.910, 0.800), half3(0.130, 0.080, 0.035), d);
    return mix(half3(0.600, 0.810, 0.730), half3(0.035, 0.155, 0.125), d);
}

half4 sampleInk(float2 p) {
    half3 halo = half3(0.0);
    p += float2(sin(p.y * 0.027 + uSeed) + 0.5 * sin(p.y * 0.071),
                cos(p.x * 0.031 + uSeed * 1.7) + 0.5 * cos(p.x * 0.063)) * 4.0;
    for (int i = 0; i < 32; i++) {
        if (i >= uCount) break;
        float4 a = uA[i];
        float4 b = uB[i];
        float2 q = p - a.yz;
        if (a.x < 0.5) {
            float d = length(q) + 0.0001;
            float r = a.w * wob(q / d, b.z);
            if (d < r) {
                float t = d / r;
                if (b.x > 3.5) {
                    float e = r * (1.0 - t);
                    half3 edgeC = mix(half3(0.08, 0.10, 0.20), half3(0.93, 0.91, 0.86), half(uDark));
                    half3 fillC = mix(half3(0.985, 0.985, 0.975), half3(0.035, 0.043, 0.070), half(uDark));
                    return half4(mix(edgeC, fillC, half(smoothstep(1.6, 2.6, e))), 1.0);
                }
                float u = t * t * b.y;
                float k = floor(u);
                float f = u - k;
                float s = floor(b.z * 40.0);
                half3 c = pal(b.x, k + s);
                c = mix(mix(c, c * half(0.86), half(smoothstep(0.45, 1.0, f))),
                        c * half(0.74 + 0.30 * f * f + 0.16 * (1.0 - t)), half(uDark));
                half veinMask = half(step(0.42, h1(k + s)) * (1.0 - smoothstep(0.05, 0.17, f)) * step(0.5, k));
                c = mix(c, mix(half3(0.985, 0.980, 0.970), c * half(0.45) + half3(0.50, 0.49, 0.48), half(uDark)), veinMask);
                c += half(uDark) * glowCol(b.x) * half(0.55 * smoothstep(1.0 - 2.2 / max(r, 4.0), 1.0, t));
                if (b.x > 2.5) {
                    c += half(0.10 * sin(q.x * 0.12 + q.y * 0.07 + uTime * 1.5) * uWet);
                }
                return half4(c, 1.0);
            }
            if (uDark > 0.5 && b.x < 3.5) {
                halo += glowCol(b.x) * half(exp((r - d) / (5.0 + r * 0.20)) * min(1.0, r / 26.0));
            }
            p = a.yz + q * sqrt(max(0.0, 1.0 - (r * r) / (d * d)));
        } else if (a.x < 1.5) {
            float e = abs(q.x * b.y - q.y * b.x);
            p -= b.xy * b.z * exp(-e / max(a.w, 1.0));
        } else if (a.x < 2.5) {
            p -= b.xy * exp(-dot(q, q) / max(a.w * a.w, 1.0));
        } else {
            float g = -b.x * exp(-dot(q, q) / max(a.w * a.w, 1.0));
            float sg = sin(g), cg = cos(g);
            p = a.yz + float2(cg * q.x - sg * q.y, sg * q.x + cg * q.y);
        }
    }
    float v = (p.y * 0.95 + p.x * 0.22 + 13.0 * sin(p.x * 0.019 + uSeed) + 7.0 * sin(p.x * 0.043 + p.y * 0.02)) / 8.5;
    float k = floor(v);
    float f = v - k;
    float w = 0.35 + 0.6 * h1(k + uSeed * 9.0);
    half3 c = f < w ? gnd(floor(h1(k * 1.7 + uSeed * 5.0) * 8.0)) : gnd(0.0);
    if (uDark > 0.5) {
        float silver = (1.0 - smoothstep(0.015, 0.075, abs(f - w))) * (0.12 + 0.88 * step(0.62, h1(k * 3.1 + uSeed))) * 0.8;
        c += half3(0.36, 0.39, 0.46) * half(silver) + halo * half(0.62) / half(1.0 + 0.5 * dot(float3(halo), float3(1.0)));
    }
    return half4(c, 1.0);
}

half4 main(float2 fragCoord) {
    float2 s = float2(fragCoord.x - uRes.x * 0.5, fragCoord.y - uRes.y * 0.5);
    float y = fragCoord.y / max(uRes.y, 1.0);
    float wet = uWet;
    float lift = 0.0;
    if (uWipe > 0.0) {
        float a = uWipe * 1.75;
        float z = a - 0.75;
        if (y < z) {
            wet = 0.0;
            lift = (1.0 - smoothstep(0.0, 0.09, z - y)) * (0.22 - 0.10 * uDark) * (1.0 - smoothstep(0.85, 1.0, uWipe));
        } else if (y < a) {
            float cp = (y - z) / 0.75;
            half3 sheetLight = half3(0.93 + 0.07 * smoothstep(0.0, 0.25, cp) - 0.05 * smoothstep(0.9, 1.0, cp));
            half3 sheetDark = half3(0.125, 0.135, 0.175) * half(1.0 + 0.7 * smoothstep(0.22, 0.0, cp) + 2.2 * smoothstep(0.965, 1.0, cp));
            return half4(mix(sheetLight, sheetDark, half(uDark)), 1.0);
        }
    }
    float2 qCam = s * uScale;
    float2 p = float2(uRot.x * qCam.x - uRot.y * qCam.y, uRot.y * qCam.x + uRot.x * qCam.y) + uCenter;
    float hi = 0.0;
    if (wet > 0.0) {
        float2 q = p - uAudioPos;
        float d = length(q) + 1.0;
        float h = uAmp * sin(d * 0.13 - uTime * 8.0) * exp(-d / 110.0);
        p += (q / d) * h * 3.4 * wet + float2(sin(p.y * 0.018 + uTime * 0.55), cos(p.x * 0.021 + uTime * 0.43)) * 2.2 * wet;
        hi = mix(h * 0.07, max(h, 0.0) * 0.11, uDark) * wet + pow(max(0.0, sin(p.x * 0.012 - p.y * 0.017 + uTime * 0.22 + h)), 14.0) * 0.10 * wet;
    }
    half4 c = sampleInk(p);
    float g = fract(sin(dot(floor(fragCoord), float2(12.9898, 78.233))) * 43758.5453) - 0.5;
    half3 spec = half(hi) * mix(half3(1.0), half3(0.78, 0.90, 1.15), half(uDark));
    c.rgb += (spec + half(g * (0.014 + 0.012 * (1.0 - wet)) - lift)) * c.a;
    return c;
}
"""

internal fun buildMarblingOps(
    seed: Float,
    items: List<TimelineItem>,
    extraOps: List<MarblingOp> = emptyList(),
    itemScale: (String) -> Float = { 1f },
): List<MarblingOp> {
    val ops = ArrayList<MarblingOp>(MAX_MARBLING_OPS)
    // Gentle background swirl so even an empty waiting bath feels organic and alive.
    val baseAngle = ((seed * 3.7f) % 1f - 0.5f) * 1.4f
    ops.add(MarblingOp(type = 3, x = -28f, y = -8f, param = 82f, b0 = baseAngle))

    fun hash(i: Int, salt: Float): Float {
        val x = sin((i + 1) * 12.9898f + seed * 78.233f + salt * 37.719f) * 43758.5453f
        return x - kotlin.math.floor(x)
    }

    val startIdx = (items.size - MAX_MARBLING_OPS).coerceAtLeast(0)
    for (idx in startIdx until items.size) {
        val item = items[idx]
        val grow = itemScale(item.id).coerceIn(0f, 1f)
        if (grow <= 0.01f) continue
        val fx = (hash(idx, 1f) - 0.5f) * 210f
        val fy = (hash(idx, 2f) - 0.5f) * 96f
        val wobSeed = hash(idx, 3f)
        when (item) {
            is TimelineItem.UserSpeech -> {
                val r = (24f + sqrt(item.text.length.toFloat().coerceAtMost(240f)) * 2.2f).coerceIn(22f, 52f) * grow
                ops.add(
                    MarblingOp(
                        type = 0,
                        x = fx * 0.85f - 28f,
                        y = fy * 0.9f,
                        param = r,
                        b0 = 0f, // rose (you)
                        b1 = 4.2f,
                        b2 = wobSeed,
                        itemIndex = idx,
                    ),
                )
            }
            is TimelineItem.AssistantSpeech -> {
                val r = (28f + sqrt(item.text.length.toFloat().coerceAtMost(320f)) * 2.6f).coerceIn(26f, 64f) * grow
                ops.add(
                    MarblingOp(
                        type = 0,
                        x = fx * 0.8f + 16f,
                        y = fy * 0.85f,
                        param = r,
                        b0 = 1f, // cobalt (assistant)
                        b1 = 5.0f,
                        b2 = wobSeed,
                        itemIndex = idx,
                    ),
                )
            }
            is TimelineItem.ToolExecution -> {
                val kind = when {
                    item.status == ToolCallStatus.FAILED -> 4f
                    item.isWrite -> 3f
                    else -> 2f
                }
                val r = when {
                    item.status == ToolCallStatus.FAILED -> 26f
                    item.isWrite -> 40f
                    else -> 28f
                } * grow
                ops.add(
                    MarblingOp(
                        type = 0,
                        x = fx,
                        y = fy,
                        param = r,
                        b0 = kind,
                        b1 = if (item.isWrite) 4.6f else 3.8f,
                        b2 = wobSeed,
                        itemIndex = idx,
                    ),
                )
            }
            is TimelineItem.Interruption -> {
                // Comb slice across the bath when the user cuts in!
                ops.add(
                    MarblingOp(
                        type = 1,
                        x = 0f,
                        y = fy * 0.45f,
                        param = 26f,
                        b0 = 1f,
                        b1 = -0.18f,
                        b2 = 54f * grow,
                        itemIndex = idx,
                    ),
                )
            }
        }
    }

    ops.addAll(extraOps)
    // Keep newest operations (since marbling applies backward from newest drop to oldest!)
    val capped = if (ops.size > MAX_MARBLING_OPS) ops.takeLast(MAX_MARBLING_OPS) else ops
    // AGSL loop iterates i=0..uCount-1 applying inverse maps in reverse chronological order (newest first)
    return capped.asReversed()
}

internal fun findDropCenter(ops: List<MarblingOp>, itemIndex: Int): Pair<Float, Float>? =
    ops.firstOrNull { it.type == 0 && it.itemIndex == itemIndex }?.let { it.x to it.y }

private fun inkWobble(dx: Float, dy: Float, wobbleSeed: Float): Float =
    1.0f + 0.05f * sin(dx * 3.1f + wobbleSeed * 6.0f) +
        0.04f * cos(dy * 4.3f + wobbleSeed * 9.0f) +
        0.03f * sin((dx - dy) * 5.0f + wobbleSeed * 4.0f)

/**
 * Mirrors FLOATING_INK_AGSL's exact inverse-marbling math in bath coordinates so tapping any
 * visible displaced crescent or finger-swirled band hits the exact timeline item painted there.
 * Falls back to the closest drop edge within [edgeSnapTolerance] bath units if the tap landed on
 * bare water right beside a thin stretched band.
 */
internal fun hitTestInkDrop(
    bathX: Float,
    bathY: Float,
    seed: Float,
    ops: List<MarblingOp>,
    edgeSnapTolerance: Float = 18f,
    wet: Boolean = false,
    animTime: Float = 0f,
    amp: Float = 0f,
    wipeProgress: Float = 0f,
    yFrac: Float = 0.5f,
): Int {
    if (ops.isEmpty()) return -1
    var effectiveWet = wet
    if (wipeProgress > 0f) {
        val a = wipeProgress * 1.75f
        val z = a - 0.75f
        if (yFrac < z) {
            effectiveWet = false
        } else if (yFrac < a) {
            // Covered by the opaque paper sheet during the end-of-session lift wipe.
            return -1
        }
    }
    var wx = bathX
    var wy = bathY
    if (effectiveWet) {
        val audioPos = ops.firstOrNull { it.type == 0 }?.let { it.x to it.y } ?: (0f to 0f)
        val qx = wx - audioPos.first
        val qy = wy - audioPos.second
        val d = hypot(qx, qy) + 1f
        val h = amp * sin(d * 0.13f - animTime * 8f) * exp(-d / 110f)
        val driftX = sin(wy * 0.018f + animTime * 0.55f) * 2.2f
        val driftY = cos(wx * 0.021f + animTime * 0.43f) * 2.2f
        wx += (qx / d) * h * 3.4f + driftX
        wy += (qy / d) * h * 3.4f + driftY
    }
    var px = wx + (sin(wy * 0.027f + seed) + 0.5f * sin(wy * 0.071f)) * 4.0f
    var py = wy + (cos(wx * 0.031f + seed * 1.7f) + 0.5f * cos(wx * 0.063f)) * 4.0f

    var bestEdgeIndex = -1
    var bestEdgeMargin = Float.POSITIVE_INFINITY
    val count = ops.size.coerceAtMost(MAX_MARBLING_OPS)

    for (i in 0 until count) {
        val op = ops[i]
        val qx = px - op.x
        val qy = py - op.y
        when (op.type) {
            0 -> {
                val d = hypot(qx, qy) + 0.0001f
                val r = op.param * inkWobble(qx / d, qy / d, op.b2)
                if (d < r) {
                    if (op.itemIndex >= 0) return op.itemIndex
                } else {
                    val margin = d - r
                    if (op.itemIndex >= 0 && margin < bestEdgeMargin) {
                        bestEdgeMargin = margin
                        bestEdgeIndex = op.itemIndex
                    }
                    val factor = sqrt(maxOf(0f, 1f - (r * r) / (d * d)))
                    px = op.x + qx * factor
                    py = op.y + qy * factor
                }
            }
            1 -> {
                val e = abs(qx * op.b1 - qy * op.b0)
                val decay = exp(-e / maxOf(op.param, 1f))
                px -= op.b0 * op.b2 * decay
                py -= op.b1 * op.b2 * decay
            }
            2 -> {
                val denom = maxOf(op.param * op.param, 1f)
                val decay = exp(-(qx * qx + qy * qy) / denom)
                px -= op.b0 * decay
                py -= op.b1 * decay
            }
            else -> {
                val denom = maxOf(op.param * op.param, 1f)
                val g = -op.b0 * exp(-(qx * qx + qy * qy) / denom)
                val sg = sin(g)
                val cg = cos(g)
                px = op.x + cg * qx - sg * qy
                py = op.y + sg * qx + cg * qy
            }
        }
    }
    return if (bestEdgeIndex >= 0 && bestEdgeMargin <= edgeSnapTolerance) bestEdgeIndex else -1
}

@Composable
internal fun FloatingInkBath(
    seed: Float,
    items: List<TimelineItem>,
    modifier: Modifier = Modifier,
    wet: Boolean = true,
    audioEnergy: Float = 0f,
    speaking: Boolean = false,
    wipeProgress: Float = 0f,
    interactive: Boolean = true,
    focusItemIndex: Int = -1,
    cameraPosture: Posture = Posture.ONE_PANE,
    onTapItem: ((Int) -> Unit)? = null,
) {
    val inkPalette = LocalFloatingInk.current
    val density = LocalDensity.current.density
    val darkTarget = if (inkPalette.isDark) 1f else 0f
    val darkMix by animateFloatAsState(darkTarget, tween(420), label = "inkDarkMix")

    val shader = remember { RuntimeShader(FLOATING_INK_AGSL) }
    val brush = remember(shader) { ShaderBrush(shader) }
    val fingerOps = remember(seed) { mutableListOf<MarblingOp>() }
    var fingerOpVersion by remember(seed) { mutableIntStateOf(0) }
    val dropProgress = remember(seed) {
        mutableStateMapOf<String, Float>().apply {
            items.takeLast(MAX_MARBLING_OPS).forEach { put(it.id, 1f) }
        }
    }
    val growingIds = remember(seed) { mutableSetOf<String>() }
    var dropAnimTick by remember(seed) { mutableIntStateOf(0) }
    val aUniform = remember { FloatArray(MAX_MARBLING_OPS * 4) }
    val bUniform = remember { FloatArray(MAX_MARBLING_OPS * 4) }

    // Snapshot items explicitly so mutableStateList mutations always trigger redraws & hit-test updates.
    val itemsSnapshot = items.toList()
    val latestAudioEnergy by rememberUpdatedState(audioEnergy)

    // Seed newly arriving drops in the active shader tail (at most MAX_MARBLING_OPS items).
    LaunchedEffect(seed, itemsSnapshot.size, wet) {
        val recent = itemsSnapshot.takeLast(MAX_MARBLING_OPS)
        for (item in recent) {
            if (item.id !in dropProgress) {
                if (wet) {
                    dropProgress[item.id] = 0.04f
                    growingIds.add(item.id)
                } else {
                    dropProgress[item.id] = 1f
                }
            }
        }
    }

    var animTime by remember { mutableFloatStateOf(0f) }
    var smoothedAudio by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(wet) {
        if (!wet) {
            smoothedAudio = 0f
            return@LaunchedEffect
        }
        var startNanos = 0L
        var lastNanos = 0L
        while (true) {
            withFrameNanos { nanos ->
                if (startNanos == 0L) {
                    startNanos = nanos
                    lastNanos = nanos
                }
                val dt = ((nanos - lastNanos) / 1_000_000_000.0).toFloat().coerceIn(0.001f, 0.05f)
                lastNanos = nanos
                animTime = ((nanos - startNanos) / 1_000_000_000.0).toFloat()

                // Noise-floor gate + smooth asymmetric envelope so ambient room hum never pops or jitters the ink.
                val gated = ((latestAudioEnergy - 0.05f) / 0.95f).coerceIn(0f, 1f)
                val rate = if (gated > smoothedAudio) 7.5f else 2.8f
                smoothedAudio += (gated - smoothedAudio) * (dt * rate).coerceAtMost(1f)

                if (growingIds.isNotEmpty()) {
                    val iter = growingIds.iterator()
                    var grew = false
                    while (iter.hasNext()) {
                        val id = iter.next()
                        val cur = dropProgress[id] ?: 1f
                        val next = (cur + dt * 2.4f).coerceAtMost(1f)
                        dropProgress[id] = next
                        grew = true
                        if (next >= 1f) iter.remove()
                    }
                    if (grew) dropAnimTick++
                }
            }
        }
    }

    val ops = remember(seed, itemsSnapshot, fingerOpVersion, dropAnimTick, wet) {
        buildMarblingOps(seed, itemsSnapshot, fingerOps.toList()) { id ->
            val p = if (!wet) 1f else (dropProgress[id] ?: 1f)
            // Cubic ease-out so every ink drop blooms organically on water instead of popping in.
            val inv = 1f - p
            1f - inv * inv * inv
        }
    }

    BoxWithConstraints(modifier = modifier) {
        val wDp = maxWidth.value.coerceAtLeast(1f)
        val hDp = maxHeight.value.coerceAtLeast(1f)
        val focusDrop = remember(ops, focusItemIndex) {
            if (focusItemIndex >= 0) findDropCenter(ops, focusItemIndex) else null
        }

        // Fable's foldable ink camera specs: never stretch or regenerate marks; smoothly animate zoom, center & rotation.
        val targetCam = remember(wDp, hDp, cameraPosture, focusDrop) {
            val k = ((hDp - 226f) / 334f).coerceIn(0f, 1.2f)
            when {
                focusDrop != null && cameraPosture == Posture.TWO_PANE -> InkCamera(
                    zoom = 1.35f,
                    centerX = focusDrop.first * 0.8f - 10f,
                    centerY = focusDrop.second * 0.7f,
                    rotationDeg = 90f,
                )
                cameraPosture == Posture.TABLETOP -> InkCamera(
                    zoom = (hDp / 235f).coerceIn(0.85f, 2.2f),
                    centerX = -24f,
                    centerY = 14f,
                    rotationDeg = 0f,
                )
                cameraPosture == Posture.TWO_PANE && hDp > wDp * 1.2f -> InkCamera(
                    zoom = (wDp / 235f).coerceIn(1.0f, 2.4f),
                    centerX = -10f,
                    centerY = -6f,
                    rotationDeg = 90f,
                )
                else -> InkCamera(
                    zoom = (wDp / 370f) * (0.94f + 0.5f * k),
                    centerX = 0f,
                    centerY = 10f * (1f - k),
                    rotationDeg = 0f,
                )
            }
        }

        val camSpring = remember { spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 200f) }
        val zoom by animateFloatAsState(targetCam.zoom.coerceAtLeast(0.25f), camSpring, label = "inkZoom")
        val centerX by animateFloatAsState(targetCam.centerX, camSpring, label = "inkCx")
        val centerY by animateFloatAsState(targetCam.centerY, camSpring, label = "inkCy")
        val rotDeg by animateFloatAsState(targetCam.rotationDeg, camSpring, label = "inkRot")
        val rotRad = rotDeg * (PI.toFloat() / 180f)
        val rotCos = cos(rotRad)
        val rotSin = sin(rotRad)

        val latestOps by rememberUpdatedState(ops)
        val latestSeed by rememberUpdatedState(seed)
        val latestWet by rememberUpdatedState(wet)
        val latestAnimTime by rememberUpdatedState(animTime)
        val latestAmp by rememberUpdatedState(if (wet) (0.18f + smoothedAudio * 2.1f) else 0f)
        val latestWipe by rememberUpdatedState(wipeProgress)
        val latestOnTapItem by rememberUpdatedState(onTapItem)
        val latestZoom by rememberUpdatedState(zoom)
        val latestCenterX by rememberUpdatedState(centerX)
        val latestCenterY by rememberUpdatedState(centerY)
        val latestRotCos by rememberUpdatedState(rotCos)
        val latestRotSin by rememberUpdatedState(rotSin)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (interactive) {
                        // Key on seed so live audio/clock/drop recompositions never cancel a gesture,
                        // while switching conversations always binds the active seed's fingerOps state.
                        Modifier.pointerInput(seed) {
                            val touchSlop = maxOf(viewConfiguration.touchSlop, 12f)
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = true)
                                val downPos = down.position
                                var lastSwirlPos = downPos
                                var movedPastSlop = false
                                var multiTouch = false

                                while (true) {
                                    val event = awaitPointerEvent()
                                    if (event.changes.count { it.pressed } > 1) {
                                        multiTouch = true
                                    }
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                        ?: event.changes.firstOrNull()
                                        ?: break
                                    val pos = change.position
                                    if (!movedPastSlop && hypot(pos.x - downPos.x, pos.y - downPos.y) > touchSlop) {
                                        movedPastSlop = true
                                    }
                                    if (!change.pressed) {
                                        if (!movedPastSlop && !multiTouch && !change.isConsumed) {
                                            val tapCallback = latestOnTapItem
                                            if (tapCallback != null) {
                                                val w = size.width.toFloat().coerceAtLeast(1f)
                                                val h = size.height.toFloat().coerceAtLeast(1f)
                                                val scale = 1f / (latestZoom * density).coerceAtLeast(0.5f)
                                                val qx = (pos.x - w * 0.5f) * scale
                                                val qy = (pos.y - h * 0.5f) * scale
                                                val rCos = latestRotCos
                                                val rSin = latestRotSin
                                                val bx = rCos * qx - rSin * qy + latestCenterX
                                                val by = rSin * qx + rCos * qy + latestCenterY
                                                val hitIdx = hitTestInkDrop(
                                                    bathX = bx,
                                                    bathY = by,
                                                    seed = latestSeed,
                                                    ops = latestOps,
                                                    wet = latestWet,
                                                    animTime = latestAnimTime,
                                                    amp = latestAmp,
                                                    wipeProgress = latestWipe,
                                                    yFrac = (pos.y / h).coerceIn(0f, 1f),
                                                )
                                                if (hitIdx >= 0) {
                                                    change.consume()
                                                    tapCallback(hitIdx)
                                                }
                                            }
                                        }
                                        break
                                    }

                                    if (movedPastSlop && !multiTouch && !change.isConsumed) {
                                        change.consume()
                                        val w = size.width.toFloat().coerceAtLeast(1f)
                                        val h = size.height.toFloat().coerceAtLeast(1f)
                                        val scale = 1f / (latestZoom * density).coerceAtLeast(0.5f)
                                        val qx = (pos.x - w * 0.5f) * scale
                                        val qy = (pos.y - h * 0.5f) * scale
                                        val rCos = latestRotCos
                                        val rSin = latestRotSin
                                        val px = rCos * qx - rSin * qy + latestCenterX
                                        val py = rSin * qx + rCos * qy + latestCenterY
                                        val rawDx = (pos.x - lastSwirlPos.x) * scale * 1.4f
                                        val rawDy = (pos.y - lastSwirlPos.y) * scale * 1.4f
                                        val dx = rCos * rawDx - rSin * rawDy
                                        val dy = rSin * rawDx + rCos * rawDy
                                        if (hypot(dx, dy) >= 2.0f) {
                                            if (fingerOps.size >= 8) fingerOps.removeAt(0)
                                            fingerOps.add(MarblingOp(type = 2, x = px, y = py, param = 34f, b0 = dx, b1 = dy))
                                            fingerOpVersion++
                                            lastSwirlPos = pos
                                        }
                                    }
                                }
                            }
                        }
                    } else Modifier,
                ),
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width.coerceAtLeast(1f)
                val h = size.height.coerceAtLeast(1f)
                val scale = 1f / (zoom * density).coerceAtLeast(0.5f)
                val count = ops.size.coerceAtMost(MAX_MARBLING_OPS)
                for (i in 0 until count) {
                    val op = ops[i]
                    val base = i * 4
                    aUniform[base] = op.type.toFloat()
                    aUniform[base + 1] = op.x
                    aUniform[base + 2] = op.y
                    aUniform[base + 3] = op.param
                    bUniform[base] = op.b0
                    bUniform[base + 1] = op.b1
                    bUniform[base + 2] = op.b2
                    bUniform[base + 3] = 0f
                }
                shader.setFloatUniform("uRes", w, h)
                shader.setFloatUniform("uCenter", centerX, centerY)
                shader.setFloatUniform("uRot", rotCos, rotSin)
                val audioPos = ops.firstOrNull { it.type == 0 }?.let { it.x to it.y } ?: (0f to 0f)
                shader.setFloatUniform("uAudioPos", audioPos.first, audioPos.second)
                shader.setFloatUniform("uScale", scale)
                shader.setFloatUniform("uTime", animTime)
                shader.setFloatUniform("uWet", if (wet) 1f else 0f)
                shader.setFloatUniform("uAmp", if (wet) (0.18f + smoothedAudio * 2.1f) else 0f)
                shader.setFloatUniform("uWipe", wipeProgress)
                shader.setFloatUniform("uSeed", seed)
                shader.setFloatUniform("uDark", darkMix)
                shader.setIntUniform("uCount", count)
                shader.setFloatUniform("uA", aUniform)
                shader.setFloatUniform("uB", bUniform)
                drawRect(brush = brush)
            }
        }
    }
}

/** Organic wobbly ink drop icon for inline tool rows (emerald read, golden write, bare failed ring). */
@Composable
internal fun InkBlot(
    color: Color,
    hollow: Boolean = false,
    seed: Float = 1f,
    size: Dp = 26.dp,
    modifier: Modifier = Modifier,
) {
    val palette = LocalFloatingInk.current
    Canvas(modifier.size(size)) {
        val cx = this.size.width / 2f
        val cy = this.size.height / 2f
        val r = minOf(cx, cy) * 0.86f
        fun blobPath(radius: Float, phase: Float): Path {
            val steps = 28
            return Path().apply {
                for (i in 0..steps) {
                    val a = (i.toFloat() / steps) * 2f * PI.toFloat()
                    val w = 1f + 0.08f * sin(a * 3f + phase) + 0.05f * cos(a * 5f - phase * 1.4f)
                    val x = cx + cos(a) * radius * w
                    val y = cy + sin(a) * radius * w
                    if (i == 0) moveTo(x, y) else lineTo(x, y)
                }
                close()
            }
        }
        val outer = blobPath(r, seed * 4.7f)
        if (hollow) {
            drawPath(outer, color = color, style = Stroke(width = 2.dp.toPx()))
        } else {
            if (palette.isDark) {
                drawPath(blobPath(r * 1.12f, seed * 4.7f), color = color.copy(alpha = 0.24f))
            }
            drawPath(outer, color = color)
            drawPath(blobPath(r * 0.68f, seed * 4.7f + 1.1f), color = palette.paper.copy(alpha = if (palette.isDark) 0.28f else 0.72f))
            drawPath(blobPath(r * 0.44f, seed * 4.7f + 2.2f), color = color)
        }
    }
}
