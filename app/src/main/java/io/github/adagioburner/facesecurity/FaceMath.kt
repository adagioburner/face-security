package io.github.adagioburner.facesecurity

import kotlin.math.sqrt

/**
 * The arithmetic of the face pipeline, kept free of Android classes so plain unit tests can run it.
 *
 * Points are flat arrays: x0, y0, x1, y1, and so on. Pixels are ARGB ints as in a Bitmap.
 */
object FaceMath {

    /**
     * Standard ArcFace 5-point layout for a 112x112 crop: the eye on the left of the image, the eye
     * on the right, the nose, then the left and right mouth corners.
     */
    val TEMPLATE: FloatArray = floatArrayOf(
        38.2946f, 51.6963f, 73.5318f, 51.5014f, 56.0252f, 71.7366f,
        41.5493f, 92.3655f, 70.7299f, 92.2041f,
    )

    /** Scales [v] to length 1. A zero vector stays zero instead of turning into NaN. */
    fun normalize(v: FloatArray): FloatArray {
        val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat().coerceAtLeast(1e-6f)
        return FloatArray(v.size) { v[it] / n }
    }

    /** Dot product, which is the cosine similarity when both vectors have length 1. */
    fun cosine(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    /** Best similarity of [probe] against any enrolled embedding, or -1 when none is enrolled. */
    fun bestScore(probe: FloatArray, enrolled: List<FloatArray>): Float =
        enrolled.maxOfOrNull { cosine(probe, it) } ?: -1f

    /**
     * Least-squares similarity transform (rotation, uniform scale, shift) mapping [src] onto [dst].
     * Returns the 3x3 matrix row by row, the order android.graphics.Matrix.setValues takes.
     */
    fun similarity(src: FloatArray, dst: FloatArray): FloatArray {
        require(src.size == dst.size && src.size % 2 == 0) { "src and dst must hold the same number of points" }
        val n = src.size / 2
        var sx = 0.0
        var sy = 0.0
        var dx = 0.0
        var dy = 0.0
        for (i in 0 until n) {
            sx += src[2 * i]
            sy += src[2 * i + 1]
            dx += dst[2 * i]
            dy += dst[2 * i + 1]
        }
        sx /= n
        sy /= n
        dx /= n
        dy /= n
        var a = 0.0
        var b = 0.0
        var norm = 0.0
        for (i in 0 until n) {
            val px = src[2 * i] - sx
            val py = src[2 * i + 1] - sy
            val qx = dst[2 * i] - dx
            val qy = dst[2 * i + 1] - dy
            a += px * qx + py * qy
            b += px * qy - py * qx
            norm += px * px + py * py
        }
        val c = a / norm
        val s = b / norm
        val tx = dx - (c * sx - s * sy)
        val ty = dy - (s * sx + c * sy)
        return floatArrayOf(c.toFloat(), (-s).toFloat(), tx.toFloat(), s.toFloat(), c.toFloat(), ty.toFloat(), 0f, 0f, 1f)
    }

    /** Brightness of one ARGB pixel, 0-255. */
    fun luma(c: Int): Int = (299 * ((c shr 16) and 0xFF) + 587 * ((c shr 8) and 0xFF) + 114 * (c and 0xFF)) / 1000

    /** Mean brightness of the pixels, 0-255. */
    fun meanLuma(px: IntArray): Float {
        var sum = 0L
        for (c in px) sum += luma(c)
        return sum.toFloat() / px.size
    }

    /** The smallest brightness with more than the fraction [q] of [total] pixels at or below it. */
    fun percentile(hist: IntArray, total: Int, q: Float): Int {
        val target = (total * q).toInt()
        var acc = 0
        for (v in 0..255) {
            acc += hist[v]
            if (acc > target) return v
        }
        return 255
    }

    /** A contrast stretch: subtract [lo] from each channel value, then multiply by [scale]. */
    data class Stretch(val lo: Int, val scale: Float)

    /**
     * The stretch that spreads the pixels' own darkest-to-brightest range (ignoring the extreme 2%
     * at each end) over the full range, amplifying by at most [maxStretch].
     */
    fun contrastStretch(px: IntArray, maxStretch: Float): Stretch {
        val hist = IntArray(256)
        for (c in px) hist[luma(c)]++
        val lo = percentile(hist, px.size, 0.02f)
        val hi = percentile(hist, px.size, 0.98f)
        return Stretch(lo, (255f / maxOf(hi - lo, 1)).coerceAtMost(maxStretch))
    }
}
