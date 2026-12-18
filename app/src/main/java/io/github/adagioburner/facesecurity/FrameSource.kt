package io.github.adagioburner.facesecurity

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.guava.await

/** Shared CameraX setup for the front camera at low resolution, used by both enrollment and checks. */
object FrameSource {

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

    suspend fun bind(context: Context, owner: LifecycleOwner, vararg useCases: UseCase): ProcessCameraProvider {
        val provider = ProcessCameraProvider.getInstance(context).await()
        provider.unbindAll()
        provider.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, *useCases)
        return provider
    }

    /** Upright bitmap from a CameraX frame. Closes the frame. */
    fun toUprightBitmap(image: ImageProxy): Bitmap = image.use {
        val raw = it.toBitmap()
        val deg = it.imageInfo.rotationDegrees
        if (deg == 0) raw
        else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
    }
}
