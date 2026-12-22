package io.github.adagioburner.facesecurity

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class FaceMathTest {

    private fun gray(v: Int) = (0xFF shl 24) or (v shl 16) or (v shl 8) or v

    /** Applies a matrix from [FaceMath.similarity] to flat points. */
    private fun apply(m: FloatArray, pts: FloatArray) = FloatArray(pts.size) { i ->
        val x = pts[i - i % 2]
        val y = pts[i - i % 2 + 1]
        if (i % 2 == 0) m[0] * x + m[1] * y + m[2] else m[3] * x + m[4] * y + m[5]
    }

    /** Turns flat points by [degrees], scales them by [scale], then shifts them by ([tx], [ty]). */
    private fun transform(pts: FloatArray, degrees: Double, scale: Double, tx: Double, ty: Double): FloatArray {
        val c = scale * cos(Math.toRadians(degrees))
        val s = scale * sin(Math.toRadians(degrees))
        return apply(floatArrayOf(c.toFloat(), (-s).toFloat(), tx.toFloat(), s.toFloat(), c.toFloat(), ty.toFloat()), pts)
    }

    @Test
    fun `normalize scales a vector to length one`() {
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), FaceMath.normalize(floatArrayOf(3f, 4f)), 1e-6f)
    }

    @Test
    fun `normalize keeps a zero vector at zero instead of NaN`() {
        assertArrayEquals(FloatArray(4), FaceMath.normalize(FloatArray(4)), 0f)
    }

    @Test
    fun `cosine is 1 for the same direction, 0 at a right angle and -1 for the opposite`() {
        val a = FaceMath.normalize(floatArrayOf(1f, 2f, 3f))
        val opposite = FloatArray(3) { -a[it] }
        assertEquals(1f, FaceMath.cosine(a, a), 1e-6f)
        assertEquals(0f, FaceMath.cosine(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 0f)
        assertEquals(-1f, FaceMath.cosine(a, opposite), 1e-6f)
    }

    @Test
    fun `bestScore is the similarity to the closest enrolled sample`() {
        val probe = floatArrayOf(1f, 0f)
        val enrolled = listOf(floatArrayOf(0f, 1f), floatArrayOf(0.8f, 0.6f), floatArrayOf(-1f, 0f))
        assertEquals(0.8f, FaceMath.bestScore(probe, enrolled), 1e-6f)
    }

    @Test
    fun `bestScore is -1 when nothing is enrolled, below any threshold`() {
        assertEquals(-1f, FaceMath.bestScore(floatArrayOf(1f, 0f), emptyList()), 0f)
    }

    @Test
    fun `similarity of the template onto itself changes nothing`() {
        val m = FaceMath.similarity(FaceMath.TEMPLATE, FaceMath.TEMPLATE)
        assertArrayEquals(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), m, 1e-4f)
    }

    @Test
    fun `similarity recovers a known turn, scale and shift`() {
        val dst = transform(FaceMath.TEMPLATE, degrees = 20.0, scale = 2.5, tx = 30.0, ty = -12.0)
        val m = FaceMath.similarity(FaceMath.TEMPLATE, dst)
        val c = (2.5 * cos(Math.toRadians(20.0))).toFloat()
        val s = (2.5 * sin(Math.toRadians(20.0))).toFloat()
        assertArrayEquals(floatArrayOf(c, -s, 30f, s, c, -12f, 0f, 0f, 1f), m, 1e-3f)
    }

    @Test
    fun `similarity brings a tilted face in a large photo onto the template`() {
        // The five landmarks as they might sit in a camera frame: bigger, tilted and off-centre.
        val inPhoto = transform(FaceMath.TEMPLATE, degrees = -15.0, scale = 3.2, tx = 410.0, ty = 275.0)
        val m = FaceMath.similarity(inPhoto, FaceMath.TEMPLATE)
        assertArrayEquals(FaceMath.TEMPLATE, apply(m, inPhoto), 1e-2f)
    }

    @Test
    fun `similarity finds the closest fit when the points do not match exactly`() {
        // Move one landmark: no turn, scale and shift fits all five, so the rest must stay close.
        val src = FaceMath.TEMPLATE.copyOf().also { it[4] += 3f }
        val fitted = apply(FaceMath.similarity(src, FaceMath.TEMPLATE), src)
        for (i in fitted.indices) assertEquals(FaceMath.TEMPLATE[i], fitted[i], 3f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `similarity rejects point lists of different length`() {
        FaceMath.similarity(FloatArray(10), FloatArray(8))
    }

    @Test
    fun `luma weighs green most, then red, then blue, and ignores alpha`() {
        assertEquals(255, FaceMath.luma(0xFFFFFFFF.toInt()))
        assertEquals(0, FaceMath.luma(0xFF000000.toInt()))
        assertEquals(76, FaceMath.luma(0xFFFF0000.toInt()))
        assertEquals(149, FaceMath.luma(0xFF00FF00.toInt()))
        assertEquals(29, FaceMath.luma(0xFF0000FF.toInt()))
        assertEquals(255, FaceMath.luma(0x00FFFFFF))
    }

    @Test
    fun `meanLuma averages the pixels`() {
        assertEquals(127.5f, FaceMath.meanLuma(intArrayOf(gray(0), gray(255))), 0f)
        assertEquals(40f, FaceMath.meanLuma(IntArray(100) { gray(40) }), 0f)
    }

    @Test
    fun `percentile returns the brightness that more than the given share of pixels reach`() {
        val hist = IntArray(256).also { it[10] = 50; it[200] = 50 }
        assertEquals(10, FaceMath.percentile(hist, 100, 0.02f))
        assertEquals(200, FaceMath.percentile(hist, 100, 0.5f))
        assertEquals(200, FaceMath.percentile(hist, 100, 0.98f))
    }

    @Test
    fun `percentile of an empty histogram is the top of the range`() {
        assertEquals(255, FaceMath.percentile(IntArray(256), 0, 0.5f))
    }

    @Test
    fun `contrastStretch spreads a narrow brightness range over the full range`() {
        val px = IntArray(100) { if (it < 50) gray(100) else gray(200) }
        assertEquals(FaceMath.Stretch(lo = 100, scale = 2.55f), FaceMath.contrastStretch(px, maxStretch = 5f))
    }

    @Test
    fun `contrastStretch ignores a few extreme pixels`() {
        // 1% black and 1% white specks must not decide the range.
        val px = IntArray(1000) {
            when {
                it < 10 -> gray(0)
                it < 500 -> gray(100)
                it < 990 -> gray(200)
                else -> gray(255)
            }
        }
        assertEquals(FaceMath.Stretch(lo = 100, scale = 2.55f), FaceMath.contrastStretch(px, maxStretch = 5f))
    }

    @Test
    fun `contrastStretch does not amplify a flat image beyond the cap`() {
        val stretch = FaceMath.contrastStretch(IntArray(100) { gray(128) }, maxStretch = 5f)
        assertEquals(FaceMath.Stretch(lo = 128, scale = 5f), stretch)
    }

    @Test
    fun `contrastStretch leaves an image that already uses the full range alone`() {
        val px = IntArray(100) { if (it < 50) gray(0) else gray(255) }
        assertEquals(FaceMath.Stretch(lo = 0, scale = 1f), FaceMath.contrastStretch(px, maxStretch = 5f))
    }

    @Test
    fun `the template lies inside the 112 pixel crop`() {
        assertEquals(10, FaceMath.TEMPLATE.size)
        assertTrue(FaceMath.TEMPLATE.all { it > 0f && it < FaceEngine.SIZE })
    }
}
