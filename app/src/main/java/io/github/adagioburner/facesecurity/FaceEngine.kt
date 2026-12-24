package io.github.adagioburner.facesecurity

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs

sealed interface FaceResult {
    /** What the detector said about the face, when it found one. For the Test screen: checks do not look at it. */
    val readout: FaceReadout?

    /** No face, or a face too small or turned too far to judge. Does not count as a miss. */
    data class NoFace(val reason: String, override val readout: FaceReadout? = null) : FaceResult
    data class Found(val embedding: FloatArray, override val readout: FaceReadout? = null) : FaceResult
}

/**
 * What the detector said about the face it found, for the Test screen. It changes nothing about
 * how a face is judged. Plain Kotlin.
 *
 * The angles are in degrees, with the detector's own signs: [yaw] to the side, [pitch] up or
 * down, [roll] towards a shoulder. "The picture" is the one the detector was given, not the
 * preview on the screen, which is mirrored.
 *
 * @param widthPx how wide the detector finds the face, in pixels of that picture.
 * @param missing those of the five points that lay a face onto the model's layout which the
 * detector did not find, by the detector's names for them, as in [POINTS].
 * @param leftEyeOnLeft whether the eye the detector calls the left one is on the left of the
 * picture. Null when it did not find both eyes.
 * @param byBox whether the engine cuts this face out by its bounding box, for want of the five
 * points. The engine says so itself, from the value that decides it.
 */
data class FaceReadout(
    val yaw: Float,
    val pitch: Float,
    val roll: Float,
    val widthPx: Int,
    val missing: List<String>,
    val leftEyeOnLeft: Boolean?,
    val byBox: Boolean,
) {
    companion object {
        /** The five points: the detector's number for each, and its name for it. */
        val POINTS = listOf(
            FaceLandmark.LEFT_EYE to "left eye",
            FaceLandmark.RIGHT_EYE to "right eye",
            FaceLandmark.NOSE_BASE to "nose",
            FaceLandmark.MOUTH_LEFT to "left mouth corner",
            FaceLandmark.MOUTH_RIGHT to "right mouth corner",
        )

        /**
         * The readout for a face. [x] gives, for the detector's number of a point, where that
         * point is in the picture from left to right, or null if the detector did not find it.
         */
        fun of(yaw: Float, pitch: Float, roll: Float, widthPx: Int, byBox: Boolean, x: (Int) -> Float?): FaceReadout {
            val leftEye = x(FaceLandmark.LEFT_EYE)
            val rightEye = x(FaceLandmark.RIGHT_EYE)
            return FaceReadout(
                yaw = yaw,
                pitch = pitch,
                roll = roll,
                widthPx = widthPx,
                missing = POINTS.filter { x(it.first) == null }.map { it.second },
                leftEyeOnLeft = if (leftEye != null && rightEye != null) leftEye < rightEye else null,
                byBox = byBox,
            )
        }
    }
}

/**
 * Finds the largest face in a frame (ML Kit), aligns it to the standard 112x112
 * ArcFace layout using five landmarks, and turns it into a 128-number embedding
 * with MobileFaceNet (TFLite). All on the device.
 *
 * Not thread-safe; call from one background thread at a time. [analyze] blocks.
 */
class FaceEngine(context: Context) : Closeable {

    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.15f)
            .build()
    )

    private val interpreter: Interpreter
    private val embeddingSize: Int
    private val input: ByteBuffer =
        ByteBuffer.allocateDirect(3 * SIZE * SIZE * 4).order(ByteOrder.nativeOrder())

    init {
        val fd = context.assets.openFd(MODEL)
        val model = FileInputStream(fd.fileDescriptor).channel
            .map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        interpreter = Interpreter(model, Interpreter.Options().setNumThreads(2))
        embeddingSize = interpreter.getOutputTensor(0).shape().last()
    }

    fun analyze(frame: Bitmap): FaceResult {
        val faces = Tasks.await(detector.process(InputImage.fromBitmap(frame, 0)))
        if (faces.isEmpty()) return FaceResult.NoFace("no face")
        val face = faces.maxBy { it.boundingBox.width() * it.boundingBox.height() }
        // The five points, or null when the detector did not find them all.
        val points = landmarks(face)
        val readout = FaceReadout.of(
            yaw = face.headEulerAngleY,
            pitch = face.headEulerAngleX,
            roll = face.headEulerAngleZ,
            widthPx = face.boundingBox.width(),
            byBox = points == null,
        ) { face.getLandmark(it)?.position?.x }
        if (face.boundingBox.width() < MIN_FACE_PX) return FaceResult.NoFace("face too small", readout)
        if (abs(face.headEulerAngleY) > MAX_YAW || abs(face.headEulerAngleX) > MAX_PITCH) {
            return FaceResult.NoFace("face turned away", readout)
        }
        val aligned = align(frame, face, points)
        val px = IntArray(SIZE * SIZE)
        aligned.getPixels(px, 0, SIZE, 0, 0, SIZE, SIZE)
        if (FaceMath.meanLuma(px) < MIN_BRIGHTNESS) return FaceResult.NoFace(GuardPolicy.TOO_DARK, readout)
        return FaceResult.Found(embed(px), readout)
    }

    /** The face laid onto the model's layout by its five points [src], or cut out by its box when there are none. */
    private fun align(frame: Bitmap, face: Face, src: FloatArray?): Bitmap {
        val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val m = if (src != null) {
            Matrix().apply { setValues(FaceMath.similarity(src, FaceMath.TEMPLATE)) }
        } else {
            boxMatrix(face)
        }
        canvas.drawBitmap(frame, m, paint)
        return out
    }

    /** Five points ordered like [FaceMath.TEMPLATE], by image position so mirroring doesn't matter. */
    private fun landmarks(face: Face): FloatArray? {
        fun p(type: Int) = face.getLandmark(type)?.position
        val eyes = listOf(p(FaceLandmark.LEFT_EYE) ?: return null, p(FaceLandmark.RIGHT_EYE) ?: return null)
            .sortedBy { it.x }
        val nose = p(FaceLandmark.NOSE_BASE) ?: return null
        val mouth = listOf(p(FaceLandmark.MOUTH_LEFT) ?: return null, p(FaceLandmark.MOUTH_RIGHT) ?: return null)
            .sortedBy { it.x }
        return listOf(eyes[0], eyes[1], nose, mouth[0], mouth[1]).flatMap { listOf(it.x, it.y) }.toFloatArray()
    }

    private fun boxMatrix(face: Face): Matrix {
        val b = face.boundingBox
        val side = maxOf(b.width(), b.height()).toFloat()
        return Matrix().apply {
            postTranslate(-(b.centerX() - side / 2), -(b.centerY() - side / 2))
            postScale(SIZE / side, SIZE / side)
        }
    }

    private fun embed(px: IntArray): FloatArray {
        // Even out contrast: stretch the face's own darkest..brightest range (ignoring the extreme
        // 2% at each end) to the full range. Dim, flat faces then look much like well-lit ones,
        // and every face, registered or checked, goes through the same step.
        val (lo, scale) = FaceMath.contrastStretch(px, MAX_STRETCH)
        input.rewind()
        // NCHW, RGB in [0, 1]
        for (shift in intArrayOf(16, 8, 0)) {
            for (c in px) input.putFloat(((((c shr shift) and 0xFF) - lo) * scale / 255f).coerceIn(0f, 1f))
        }
        input.rewind()
        // The model compares two images; we pass the same one twice and use row 0.
        val output = Array(2) { FloatArray(embeddingSize) }
        interpreter.runForMultipleInputsOutputs(arrayOf<Any>(input, input), mapOf(0 to output))
        return FaceMath.normalize(output[0])
    }

    override fun close() {
        detector.close()
        interpreter.close()
    }

    companion object {
        const val MODEL = "face_recognizer.tflite"
        const val SIZE = 112
        const val MIN_FACE_PX = 60
        const val MAX_YAW = 35f
        const val MAX_PITCH = 30f
        const val MIN_BRIGHTNESS = 20f // mean luma 0-255; darker faces can't be judged
        const val MAX_STRETCH = 5f // don't amplify very flat (noisy) faces more than this
    }
}
