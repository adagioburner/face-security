package io.github.adagioburner.facesecurity

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class CameraMode { Enroll, Test }

private val PROMPTS = listOf(
    "Look straight at the screen",
    "Turn your head slightly left",
    "Turn your head slightly right",
    "Tilt your chin up a little",
    "Tilt your chin down a little",
    "Look straight again",
)
private const val SAMPLES = 6
private const val SAMPLE_GAP_MS = 900L

/**
 * Live front-camera view.
 * Enroll: collects [SAMPLES] face embeddings and returns them.
 * Test: shows how closely the face in view matches the registered one.
 */
@Composable
fun CameraScreen(mode: CameraMode, onFinished: (List<FloatArray>?) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val samples = remember { mutableStateListOf<FloatArray>() }
    var status by remember { mutableStateOf("Starting camera…") }
    var frameCount by remember { mutableIntStateOf(0) }
    val previewView = remember { PreviewView(context) }
    val enrolled = remember { if (mode == CameraMode.Test) FaceStore(context).load() else emptyList() }
    val threshold = remember { Prefs(context).threshold }

    DisposableEffect(Unit) {
        val main = Handler(Looper.getMainLooper())
        val worker = Executors.newSingleThreadExecutor()
        val engine = FaceEngine(context)
        val lastSample = AtomicLong(0)
        val taken = AtomicInteger(0)
        val frames = AtomicInteger(0)
        val lastLogged = AtomicLong(0)
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = FrameSource.analysis()

        analysis.setAnalyzer(worker) { image ->
            val now = SystemClock.elapsedRealtime()
            if (mode == CameraMode.Enroll && (taken.get() >= SAMPLES || now - lastSample.get() < SAMPLE_GAP_MS)) {
                image.close()
                return@setAnalyzer
            }
            val r = try {
                engine.analyze(FrameSource.toUprightBitmap(image))
            } catch (e: Throwable) {
                FaceResult.NoFace("error: ${e.javaClass.simpleName}: ${e.message}")
            }
            val n = frames.incrementAndGet()
            main.post { frameCount = n }
            when (mode) {
                CameraMode.Enroll -> when (r) {
                    is FaceResult.Found -> {
                        lastSample.set(now)
                        val k = taken.incrementAndGet()
                        main.post {
                            samples.add(r.embedding)
                            status = PROMPTS.getOrElse(k) { "Done" }
                        }
                    }
                    is FaceResult.NoFace -> main.post {
                        status = "${PROMPTS.getOrElse(taken.get()) { "" }}\n(${r.reason})"
                    }
                }
                CameraMode.Test -> {
                    val text = when (r) {
                        is FaceResult.Found -> {
                            val score = FaceEngine.bestScore(r.embedding, enrolled)
                            "Score %.2f: %s (strictness %.2f)".format(
                                score, if (score >= threshold) "recognized as you" else "NOT recognized", threshold,
                            )
                        }
                        is FaceResult.NoFace -> "No usable face: ${r.reason}"
                    }
                    main.post { status = text }
                    // Also note it in the activity log, at most every few seconds.
                    if (now - lastLogged.get() > 3000) {
                        lastLogged.set(now)
                        Stats.log("Test: $text")
                    }
                }
            }
        }
        scope.launch {
            try {
                FrameSource.bind(context, lifecycleOwner, preview, analysis)
                status = if (mode == CameraMode.Enroll) PROMPTS[0] else "Looking…"
            } catch (e: Throwable) {
                status = "Camera error: ${e.javaClass.simpleName}: ${e.message}"
            }
        }
        onDispose {
            analysis.clearAnalyzer()
            runCatching { ProcessCameraProvider.getInstance(context).get().unbindAll() }
            worker.execute { engine.close() }
            worker.shutdown()
        }
    }

    if (mode == CameraMode.Enroll) {
        LaunchedEffect(samples.size) {
            if (samples.size >= SAMPLES) onFinished(samples.toList())
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            if (mode == CameraMode.Enroll) "Register your face" else "Test recognition",
            style = MaterialTheme.typography.headlineSmall,
        )
        Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f)) {
            AndroidView({ previewView }, Modifier.fillMaxSize())
            // Overlaid on the preview so it's visible on any screen size.
            Text(
                status + "\nFrames checked: $frameCount",
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(12.dp),
            )
        }
        if (mode == CameraMode.Enroll) {
            LinearProgressIndicator(
                progress = { samples.size / SAMPLES.toFloat() },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (mode == CameraMode.Enroll) {
            Text(
                "Hold the phone as you normally do, in good light. Glasses are fine if you usually wear them.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = { onFinished(null) }) { Text("Cancel") }
        } else {
            Button(onClick = { onFinished(null) }) { Text("Done") }
        }
    }
}
