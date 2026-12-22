package io.github.adagioburner.facesecurity

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FaceStoreTest {

    @get:Rule
    val dir = TemporaryFolder()

    private fun store() = FaceStore(File(dir.root, FaceStore.FILE_NAME))

    private fun assertSameSamples(expected: List<FloatArray>, actual: List<FloatArray>) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) assertArrayEquals(expected[i], actual[i], 0f)
    }

    private val samples = listOf(
        floatArrayOf(0.25f, -0.5f, 1e-7f, 0f),
        floatArrayOf(-1f, 1f, 0.333333f, 123.456f),
        floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f),
    )

    @Test
    fun `a new store has no face`() {
        assertFalse(store().hasFace())
        assertTrue(store().load().isEmpty())
    }

    @Test
    fun `saved samples load back unchanged and in the same order`() {
        val store = store()
        store.save(samples)
        assertTrue(store.hasFace())
        assertSameSamples(samples, store.load())
    }

    @Test
    fun `samples are still there for a store opened later on the same file`() {
        store().save(samples)
        assertSameSamples(samples, store().load())
    }

    @Test
    fun `saving again replaces the earlier samples`() {
        val store = store()
        store.save(samples)
        store.save(samples.take(1))
        assertSameSamples(samples.take(1), store.load())
    }

    @Test
    fun `saving leaves only the face file behind`() {
        store().save(samples)
        assertArrayEquals(arrayOf(FaceStore.FILE_NAME), dir.root.list())
    }

    @Test
    fun `saving an empty list counts as no face`() {
        val store = store()
        store.save(emptyList())
        assertFalse(store.hasFace())
    }

    // The app can't yet tell the owner that the file is damaged; until it can, a damaged file must
    // at least not crash the service that reads it.
    @Test
    fun `a file cut off part way loads as no face`() {
        val store = store()
        store.save(samples)
        val file = File(dir.root, FaceStore.FILE_NAME)
        file.writeBytes(file.readBytes().copyOf(file.length().toInt() - 5))
        assertTrue(store.load().isEmpty())
        assertFalse(store.hasFace())
    }

    @Test
    fun `an empty file loads as no face`() {
        File(dir.root, FaceStore.FILE_NAME).writeBytes(ByteArray(0))
        assertTrue(store().load().isEmpty())
    }

    @Test
    fun `clear removes the face`() {
        val store = store()
        store.save(samples)
        store.clear()
        assertFalse(store.hasFace())
        assertTrue(store.load().isEmpty())
        assertEquals(0, dir.root.list()!!.size)
    }
}
