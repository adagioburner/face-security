package io.github.adagioburner.facesecurity

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner
import com.google.common.util.concurrent.Futures
import kotlinx.coroutines.guava.await

/** Shared CameraX setup for the front camera at low resolution, used by both enrollment and checks. */
object FrameSource {

    /** What the last bind did about zoom, shown on the Test screen. */
    @Volatile
    var zoomInfo: String = ""
        private set

    fun analysis(): ImageAnalysis = ImageAnalysis.Builder()
        .setResolutionSelector(
            ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                )
                .build()
        )
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
        .build()

    /**
     * CameraX, started on first use. If the caller is cancelled while it starts, only the caller's
     * wait ends: cancelling CameraX's own start-up would make every later use of the camera fail.
     */
    suspend fun provider(context: Context): ProcessCameraProvider =
        Futures.nonCancellationPropagating(ProcessCameraProvider.getInstance(context)).await()

    /**
     * Takes the front camera for [useCases]; whoever had it loses it. It does not suspend, so on
     * the main thread nothing can happen between a caller's last check and the bind.
     */
    fun bind(provider: ProcessCameraProvider, owner: LifecycleOwner, vararg useCases: UseCase) {
        provider.unbindAll()
        val camera = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, *useCases)
        boundCamera = camera
        // Zoom out as far as the camera allows, for a wider view (e.g. phone lying on a desk).
        val minZoom = camera.cameraInfo.zoomState.value?.minZoomRatio ?: 1f
        if (minZoom < 1f) camera.cameraControl.setZoomRatio(minZoom)
        zoomInfo = if (minZoom < 1f) "Zoomed out to %.2fx (widest this camera allows)".format(minZoom)
        else "This camera doesn't allow zooming out (minimum 1.0x)"
    }

    @Volatile
    private var boundCamera: Camera? = null

    /**
     * Raise exposure when the scene is dim, so the sensor gathers more real light (less noise
     * than brightening afterwards), and set it back to normal when it's bright again.
     * Returns true if exposure changed, meaning the next frames need a moment to settle.
     */
    fun adjustExposure(brightness: Float): Boolean {
        val camera = boundCamera ?: return false
        val state = camera.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return false
        val current = state.exposureCompensationIndex
        val max = state.exposureCompensationRange.upper
        val target = when {
            brightness < DIM_LIGHT && current < max -> max
            brightness > BRIGHT_LIGHT && current > 0 -> 0
            else -> return false
        }
        camera.cameraControl.setExposureCompensationIndex(target)
        return true
    }

    private const val DIM_LIGHT = 45f
    private const val BRIGHT_LIGHT = 110f

    /** Average brightness of the whole frame, 0 (black) to 255 (white). */
    fun brightness(frame: Bitmap): Float {
        val small = Bitmap.createScaledBitmap(frame, 32, 24, true)
        val px = IntArray(32 * 24)
        small.getPixels(px, 0, 32, 0, 0, 32, 24)
        var sum = 0L
        for (c in px) sum += (299 * ((c shr 16) and 0xFF) + 587 * ((c shr 8) and 0xFF) + 114 * (c and 0xFF)) / 1000
        return sum.toFloat() / px.size
    }

    /** Upright bitmap from a CameraX frame. Closes the frame. */
    fun toUprightBitmap(image: ImageProxy): Bitmap = image.use {
        val raw = it.toBitmap()
        val deg = it.imageInfo.rotationDegrees
        if (deg == 0) raw
        else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
    }
}
