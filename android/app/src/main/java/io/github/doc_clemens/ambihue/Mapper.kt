package io.github.doc_clemens.ambihue

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

typealias Zone = Pair<String, Int>

/**
 * Maps Ambilight zones (screen edges) onto Hue entertainment channels.
 * Screen space: u = -1 left .. 1 right, v = -1 bottom .. 1 top.
 * Hue channel positions: x = left/right, y = depth (ignored), z = height.
 */
class Mapper(
    topology: JSONObject,
    channels: JSONArray,
    names: Map<Int, String>,
    lights: JSONObject,
    tvWidthCm: Int,
    private val spread: Float = 0.3f,
) {
    private val zones = HashMap<Zone, FloatArray>()
    private val mapping = HashMap<Int, List<Pair<Float, Zone>>>()
    private val hasBottom: Boolean
    private val rightCount = topology.optInt("right")

    init {
        val nl = topology.optInt("left"); val nt = topology.optInt("top")
        val nr = topology.optInt("right"); val nb = topology.optInt("bottom")
        for (i in 0 until nl) zones["left" to i] = floatArrayOf(-1f, -1f + (2 * i + 1f) / nl)
        for (i in 0 until nt) zones["top" to i] = floatArrayOf(-1f + (2 * i + 1f) / nt, 1f)
        for (i in 0 until nr) zones["right" to i] = floatArrayOf(1f, 1f - (2 * i + 1f) / nr) // clockwise: index 0 = top
        for (i in 0 until nb) zones["bottom" to i] = floatArrayOf(1f - (2 * i + 1f) / nb, -1f)
        hasBottom = nb > 0
        if (!hasBottom) for (i in 0 until 15) zones["vbottom" to i] = floatArrayOf(-1f + (2 * i + 1f) / 15, -1f)

        // sample points per channel: (u, v, gain)
        val samples = HashMap<Int, List<FloatArray>>()
        val byLight = HashMap<String, MutableList<Int>>()
        val pos = HashMap<Int, FloatArray>()
        for (i in 0 until channels.length()) {
            val ch = channels.getJSONObject(i)
            val id = ch.getInt("channel_id")
            val p = ch.getJSONObject("position")
            pos[id] = floatArrayOf(p.getDouble("x").toFloat(), p.getDouble("z").toFloat())
            samples[id] = listOf(floatArrayOf(pos[id]!![0], pos[id]!![1], 1f))
            names[id]?.let { byLight.getOrPut(it) { mutableListOf() }.add(id) }
        }
        // strips wider than the TV: spread the channels over the physical strip, picture on the TV-wide middle
        for (name in lights.keys()) {
            val o = lights.optJSONObject(name) ?: continue
            val ids = byLight[name]?.sortedBy { pos[it]!![0] }?.let { if (o.optBoolean("reverse")) it.reversed() else it } ?: continue
            val (uL, uR) = stripExtent(o, tvWidthCm) ?: continue
            val fade = o.optBoolean("fade", true)
            val v = o.optDouble("v", -1.15).toFloat()
            val n = ids.size
            ids.forEachIndexed { idx, id ->
                val a0 = uL + (uR - uL) * idx / n
                val a1 = uL + (uR - uL) * (idx + 1) / n
                samples[id] = (0 until 7).map { j ->
                    val u = a0 + (a1 - a0) * (j + 0.5f) / 7
                    floatArrayOf(u.coerceIn(-1f, 1f), v, fadeAt(u, uL, uR, fade))
                }
            }
        }
        for ((id, ss) in samples) {
            val acc = HashMap<Zone, Float>()
            for (s in ss) {
                val w = zones.map { (k, z) ->
                    val d2 = (s[0] - z[0]).pow(2) + (s[1] - z[1]).pow(2)
                    k to exp(-d2 / (2 * spread * spread))
                }
                val sum = w.sumOf { it.second.toDouble() }.toFloat().takeIf { it > 0 } ?: 1f
                for ((k, x) in w) acc[k] = (acc[k] ?: 0f) + s[2] * x / sum / ss.size
            }
            mapping[id] = acc.filter { it.value > 0.01f }.map { it.value to it.key }
        }
    }

    val channelIds: Set<Int> get() = mapping.keys

    companion object {
        /**
         * Physical extent of a light strip in screen units (TV picture = -1..1), from the light's settings:
         * leftCm/rightCm = distance from the TV centre to the strip's left/right end (asymmetric strips),
         * or lengthCm for a strip centred under the TV. null = no strip geometry set.
         */
        fun stripExtent(o: JSONObject, tvWidthCm: Int): Pair<Float, Float>? {
            val half = tvWidthCm / 2f
            if (o.has("leftCm") && o.has("rightCm"))
                return -o.getDouble("leftCm").toFloat() / half to o.getDouble("rightCm").toFloat() / half
            val len = o.optDouble("lengthCm", 0.0).toFloat()
            if (len <= 0) return null
            if (len <= tvWidthCm) return -1f to 1f   // not wider than the TV: spread over the whole picture
            return -len / 2 / half to len / 2 / half
        }

        /**
         * Blend two colours. Two clearly coloured ends go around the colour wheel (red -> orange -> yellow -> green)
         * instead of through a dull mix; greyish or opposite colours fall back to a plain mix, so nothing flips.
         */
        fun blend(a: FloatArray, b: FloatArray, t: Float): FloatArray {
            val mix = FloatArray(3) { a[it] * (1 - t) + b[it] * t }
            val (ha, sa, va) = hsv(a); val (hb, sb, vb) = hsv(b)
            val d = (hb - ha + 540f) % 360f - 180f
            val w = ((min(sa * va, sb * vb) - 0.05f) / 0.2f).coerceIn(0f, 1f) * ((150f - abs(d)) / 30f).coerceIn(0f, 1f)
            if (w <= 0f) return mix
            val h = rgb((ha + d * t + 360f) % 360f, sa + (sb - sa) * t, va + (vb - va) * t)
            return FloatArray(3) { mix[it] * (1 - w) + h[it] * w }
        }

        private fun hsv(c: FloatArray): FloatArray {
            val mx = max(c[0], max(c[1], c[2])); val d = mx - min(c[0], min(c[1], c[2]))
            if (d <= 0f) return floatArrayOf(0f, 0f, mx)
            val h = when (mx) {
                c[0] -> (c[1] - c[2]) / d
                c[1] -> (c[2] - c[0]) / d + 2
                else -> (c[0] - c[1]) / d + 4
            }
            return floatArrayOf((h * 60f + 360f) % 360f, d / mx, mx)
        }

        private fun rgb(h: Float, s: Float, v: Float): FloatArray {
            fun f(n: Float): Float { val k = (n + h / 60f) % 6f; return v - v * s * max(0f, min(k, min(4f - k, 1f))) }
            return floatArrayOf(f(5f), f(3f), f(1f))
        }

        /** Strip parts beyond the picture carry the edge colour and fade out towards the strip's end. */
        fun fadeAt(u: Float, uL: Float, uR: Float, fade: Boolean): Float {
            if (!fade) return 1f
            if (u < -1 && uL < -1) return max(0f, 1 - (-1 - u) / (-1 - uL))
            if (u > 1 && uR > 1) return max(0f, 1 - (u - 1) / (uR - 1))
            return 1f
        }
    }

    /**
     * No bottom LEDs: estimate the bottom edge from the two bottom corners (lowest side zones), blended
     * across the picture. On photos this is clearly closer to the real bottom edge than using the top edge.
     */
    private fun withVirtualBottom(cols: Map<Zone, FloatArray>): Map<Zone, FloatArray> {
        if (hasBottom) return cols
        val l = cols["left" to 0] ?: return cols
        val r = cols["right" to rightCount - 1] ?: return cols
        val out = HashMap(cols)
        for ((k, z) in zones) if (k.first == "vbottom") out[k] = blend(l, r, (z[0] + 1) / 2)
        return out
    }

    fun map(cols: Map<Zone, FloatArray>): Map<Int, FloatArray> {
        val full = withVirtualBottom(cols)
        return mapping.mapValues { (_, ws) ->
            val c = FloatArray(3)
            for ((w, k) in ws) full[k]?.let { z -> for (i in 0..2) c[i] += w * z[i] }
            c
        }
    }
}

/** Exponential smoothing with faster reaction on scene cuts, plus colour tuning. */
class Smoother {
    private val state = HashMap<Int, FloatArray>()
    private var last = System.nanoTime()

    fun step(target: Map<Int, FloatArray>, tauMs: Int, brightness: Float, saturation: Float, sceneCut: Float = 0.35f): Map<Int, FloatArray> {
        val now = System.nanoTime()
        val dt = (now - last) / 1e9f
        last = now
        val out = HashMap<Int, FloatArray>()
        for ((id, t) in target) {
            val p = state[id] ?: t.copyOf()
            val jump = (0..2).maxOf { abs(t[it] - p[it]) }
            val tau = (if (jump > sceneCut) tauMs / 4f else tauMs.toFloat()) / 1000f
            val k = if (tau > 0) 1 - exp(-dt / tau) else 1f
            val n = FloatArray(3) { p[it] + (t[it] - p[it]) * k }
            state[id] = n
            var (r, g, b) = Triple(n[0], n[1], n[2])
            if (saturation != 1f) {
                val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = y + (r - y) * saturation; g = y + (g - y) * saturation; b = y + (b - y) * saturation
            }
            out[id] = floatArrayOf((r * brightness).coerceIn(0f, 1f), (g * brightness).coerceIn(0f, 1f), (b * brightness).coerceIn(0f, 1f))
        }
        return out
    }

    fun reset() = state.clear()
}
