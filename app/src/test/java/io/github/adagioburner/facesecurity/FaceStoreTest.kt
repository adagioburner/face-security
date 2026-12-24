package io.github.adagioburner.facesecurity

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile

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

    // The screens get no samples from a damaged file, and so offer to register a face. What the
    // guard is told about such a file is tested further down.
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

    // What the guard is told

    private val file get() = File(dir.root, FaceStore.FILE_NAME)

    /** A face file as [FaceStore.save] lays it out, with a [count] that need not fit the [samples]. */
    private fun bytes(count: Int, vararg samples: FloatArray, sizes: List<Int> = samples.map { it.size }): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(count)
            samples.forEachIndexed { i, s ->
                d.writeInt(sizes[i])
                s.forEach(d::writeFloat)
            }
        }
        return out.toByteArray()
    }

    private fun unreadable(bytes: ByteArray): String {
        file.writeBytes(bytes)
        val stored = store().read()
        assertTrue("$stored", stored is StoredFace.Unreadable)
        // The screens get no samples, and the guard's own parser agrees with the file's.
        assertTrue(store().load().isEmpty())
        assertFalse(store().hasFace())
        assertEquals(stored, FaceStore.parse(bytes))
        return (stored as StoredFace.Unreadable).reason
    }

    @Test
    fun `with no file, no face is registered`() {
        assertEquals(StoredFace.None, store().read())
    }

    @Test
    fun `saved samples are read back as samples`() {
        store().save(samples)
        assertSameSamples(samples, (store().read() as StoredFace.Samples).samples)
    }

    @Test
    fun `a file that holds no samples means that no face is registered`() {
        store().save(emptyList())
        assertEquals(StoredFace.None, store().read())
    }

    @Test
    fun `a file that is cut off anywhere cannot be read, and says how long it is and should be`() {
        store().save(samples)
        val whole = file.readBytes()
        assertEquals(64, whole.size)
        for (length in 0 until whole.size) {
            val expected = when {
                length < 4 -> "it is $length bytes long, too short to say how many samples it holds"
                length < 8 -> "it is $length bytes long, too short to say how long its samples are"
                else -> "it is $length bytes long, and 3 samples of 4 values take 64"
            }
            assertEquals(expected, unreadable(whole.copyOf(length)))
        }
    }

    @Test
    fun `a file with bytes after the samples cannot be read`() {
        store().save(samples)
        assertEquals("it is 65 bytes long, and 3 samples of 4 values take 64", unreadable(file.readBytes() + 0))
        // Also when it says it holds no samples.
        assertEquals("it says it holds 0 samples", unreadable(bytes(0) + 0))
    }

    @Test
    fun `a face as the app registers it is read, from one angle to the most it keeps`() {
        // What the app writes: six samples of the model's 128 values for each angle, and of all
        // angles the newest 48 samples. If the limits ever fall below that, registered faces stop being read.
        fun angle(n: Int) = List(6) { i -> FloatArray(128) { v -> (n * 1000 + i * 100 + v) / 100_000f } }
        val store = store()
        store.save(angle(0))
        var expected = angle(0)
        assertSameSamples(expected, (store.read() as StoredFace.Samples).samples)
        for (n in 1..9) {
            // As "Add another angle" saves.
            store.save((store.load() + angle(n)).takeLast(FaceStore.MAX_SAMPLES))
            expected = (expected + angle(n)).takeLast(48)
            assertSameSamples(expected, (store.read() as StoredFace.Samples).samples)
        }
        assertEquals(48, expected.size)
    }

    @Test
    fun `a number of samples that cannot be right is not believed`() {
        // Nothing is allocated on its word: the largest of these would not fit in memory.
        for (count in listOf(-1, Int.MIN_VALUE, FaceStore.MAX_SAMPLES + 1, Int.MAX_VALUE)) {
            assertEquals("it says it holds $count samples", unreadable(bytes(count, samples[0])))
        }
    }

    @Test
    fun `a size of a sample that cannot be right is not believed`() {
        for (size in listOf(0, -1, Int.MIN_VALUE, FaceStore.MAX_VALUES + 1, Int.MAX_VALUE)) {
            assertEquals("it says a sample holds $size values", unreadable(bytes(1, samples[0], sizes = listOf(size))))
        }
    }

    @Test
    fun `the most samples and the longest sample the app may hold are read`() {
        val most = List(FaceStore.MAX_SAMPLES) { FloatArray(4) { i -> it + i / 10f } }
        store().save(most)
        assertSameSamples(most, (store().read() as StoredFace.Samples).samples)

        val longest = listOf(FloatArray(FaceStore.MAX_VALUES) { it / 1000f })
        store().save(longest)
        assertSameSamples(longest, (store().read() as StoredFace.Samples).samples)

        // The two limits together make the longest file that is read at all.
        val fullest = List(FaceStore.MAX_SAMPLES) { FloatArray(FaceStore.MAX_VALUES) }
        store().save(fullest)
        assertEquals(FaceStore.MAX_FILE_BYTES, file.length())
        assertEquals(FaceStore.MAX_SAMPLES, (store().read() as StoredFace.Samples).samples.size)
    }

    @Test
    fun `a file that is one byte too long to hold samples is refused by its length`() {
        file.writeBytes(ByteArray(FaceStore.MAX_FILE_BYTES.toInt() + 1))
        assertEquals("it is ${FaceStore.MAX_FILE_BYTES + 1} bytes long, more than a face file can be", (store().read() as StoredFace.Unreadable).reason)
        assertTrue(store().load().isEmpty())
    }

    @Test
    fun `a file that would not fit in memory is refused without being read`() {
        // Its length is set, and nothing is written to it. Reading it would fail for lack of memory.
        val length = Int.MAX_VALUE + 1L
        RandomAccessFile(file, "rw").use { it.setLength(length) }
        assertEquals("it is $length bytes long, more than a face file can be", (store().read() as StoredFace.Unreadable).reason)
        assertFalse(store().hasFace())
    }

    @Test
    fun `samples of different sizes cannot be read`() {
        // The length fits what the first sample says, and the second says otherwise.
        val odd = bytes(2, floatArrayOf(1f, 2f, 3f), floatArrayOf(4f, 5f, 6f), sizes = listOf(3, 2))
        assertEquals("sample 2 says it holds 2 values, and the first holds 3", unreadable(odd))
        // When the length does not fit either, the reason gives the lengths.
        val shorter = bytes(2, floatArrayOf(1f, 2f, 3f), floatArrayOf(4f, 5f))
        assertEquals("it is 32 bytes long, and 2 samples of 3 values take 36", unreadable(shorter))
    }

    @Test
    fun `a value that is not a number cannot be read, wherever it is`() {
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            for (s in samples.indices) for (v in samples[s].indices) {
                val damaged = samples.map { it.copyOf() }.also { it[s][v] = bad }
                assertEquals("value ${v + 1} of sample ${s + 1} is not a number", unreadable(bytes(3, *damaged.toTypedArray())))
            }
        }
    }

    @Test
    fun `something in the file's place that is not a file cannot be read`() {
        assertTrue(file.mkdir())
        val stored = store().read()
        assertTrue("$stored", stored is StoredFace.Unreadable)
        assertTrue(store().load().isEmpty())
    }

    @Test
    fun `a file that could not be read is read again the next time`() {
        val store = store()
        store.save(samples)
        val whole = file.readBytes()
        file.writeBytes(whole.copyOf(whole.size - 1))
        assertTrue(store.read() is StoredFace.Unreadable)
        file.writeBytes(whole)
        assertSameSamples(samples, (store.read() as StoredFace.Samples).samples)
    }

    @Test
    fun `registering again replaces a file that could not be read`() {
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(store().read() is StoredFace.Unreadable)
        store().save(samples)
        assertSameSamples(samples, (store().read() as StoredFace.Samples).samples)
    }

    @Test
    fun `where a face is registered, the owner reads why it has to be done again`() {
        val cutOff = StoredFace.Unreadable("it is 61 bytes long, and 3 samples of 4 values take 64")
        for (switchedOn in listOf(false, true)) {
            assertEquals(
                "The face you registered cannot be read (it is 61 bytes long, and 3 samples of 4 values take 64). Register it again.",
                cutOff.setupNote(switchedOn),
            )
            assertNull(StoredFace.Samples(samples).setupNote(switchedOn))
        }
        // No face with protection switched on: one was registered, and it is gone.
        assertEquals("Protection is switched on, but the face you registered is gone. Register it again.", StoredFace.None.setupNote(protectionSwitchedOn = true))
        // No face before setup is finished is just the first run.
        assertNull(StoredFace.None.setupNote(protectionSwitchedOn = false))
    }

    // Files of earlier versions

    @Test
    fun `the face files of earlier versions are deleted, and nothing else`() {
        val old = listOf("owner_face.bin", "owner_face_v2.bin", "owner_face.bin.tmp", "owner_face_v2.bin.tmp")
        val kept = listOf(FaceStore.FILE_NAME, FaceStore.FILE_NAME + ".tmp", "owner_face_v4.bin", "other.bin")
        for (name in old + kept) File(dir.root, name).writeBytes(byteArrayOf(1))
        assertEquals(4, FaceStore.deleteOldFormats(dir.root))
        assertEquals(kept.sorted(), dir.root.list()!!.sorted())
        // Nothing is left to delete the second time.
        assertEquals(0, FaceStore.deleteOldFormats(dir.root))
    }

    @Test
    fun `the file of this version is not among the old ones`() {
        assertFalse(FaceStore.FILE_NAME in FaceStore.OLD_FILE_NAMES)
        store().save(samples)
        FaceStore.deleteOldFormats(dir.root)
        assertTrue(store().hasFace())
    }
}
