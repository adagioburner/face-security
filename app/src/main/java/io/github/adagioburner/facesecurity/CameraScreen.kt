package io.github.adagioburner.facesecurity

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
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
import androidx.compose.ui.Modifier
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
fun CameraScreen(mode: CameraMode, adding: Boolean = false, onFinished: (List<FloatArray>?) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val samples = remember { mutableStateListOf<FloatArray>() }
    var status by remember { mutableStateOf("Starting camera…") }
    // Test: what the detector made of the face in the picture that the status is about.
    var detectorLine by remember { mutableStateOf("") }
    var frameCount by remember { mutableIntStateOf(0) }
    var zoomInfo by remember { mutableStateOf("") }
    val previewView = remember { PreviewView(context) }
    val enrolled = remember { if (mode == CameraMode.Test) FaceStore(context).load() else emptyList() }
    // The same strictness as the background checks.
    val strictness = remember { Prefs(context).let { Strictness(it.threshold, it.dimThreshold) } }

    DisposableEffect(Unit) {
        val main = Handler(Looper.getMainLooper())
        val worker = Executors.newSingleThreadExecutor()
        val engine = FaceEngine(context)
        val lastSample = AtomicLong(0)
        val taken = AtomicInteger(0)
        val frames = AtomicInteger(0)
        val lastLogged = AtomicLong(0)
        val tally = ReadoutTally()
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = FrameSource.analysis()

        analysis.setAnalyzer(worker) { image ->
            val now = SystemClock.elapsedRealtime()
            if (mode == CameraMode.Enroll && (taken.get() >= SAMPLES || now - lastSample.get() < SAMPLE_GAP_MS)) {
                image.close()
                return@setAnalyzer
            }
            val (light, exposureChanged, r) = try {
                val frame = FrameSource.toUprightBitmap(image)
                val b = FrameSource.brightness(frame)
                // Same dim-light exposure boost as the background checks, so samples match.
                val changed = FrameSource.adjustExposure(b)
                Triple(b, changed, engine.analyze(frame))
            } catch (e: Throwable) {
                // Something went wrong. Say so, and don't call it "no face".
                val text = "Could not read this picture: ${failureText(e)}"
                val n = frames.incrementAndGet()
                main.post {
                    frameCount = n
                    // While registering, the prompt for the next sample stays above it.
                    status = if (mode == CameraMode.Enroll) "${PROMPTS.getOrElse(taken.get()) { "" }}\n($text)" else text
                    detectorLine = ""
                }
                if (mode == CameraMode.Test && now - lastLogged.get() > 3000) {
                    lastLogged.set(now)
                    Stats.log("Test: $text")
                }
                return@setAnalyzer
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
                    // The face is held to what a check would hold it to, in the light of this picture.
                    val text = TestText.picture(light, exposureChanged, r, enrolled, strictness)
                    val readout = TestText.readout(exposureChanged, r)
                    tally.add(exposureChanged, r)
                    main.post {
                        status = text
                        detectorLine = readout ?: ""
                    }
                    // Also note it in the activity log, at most every few seconds.
                    if (now - lastLogged.get() > 3000) {
                        lastLogged.set(now)
                        Stats.log(TestText.logLine(text, readout))
                    }
                }
            }
        }
        scope.launch {
            try {
                FrameSource.bind(FrameSource.provider(context), lifecycleOwner, preview, analysis)
                zoomInfo = FrameSource.zoomInfo
                status = if (mode == CameraMode.Enroll) PROMPTS[0] else "Looking…"
            } catch (e: Throwable) {
                status = "Camera error: ${e.javaClass.simpleName}: ${e.message}"
            }
        }
        onDispose {
            analysis.clearAnalyzer()
            // How the faces of the whole visit were cut out. The log has only some of its pictures.
            if (mode == CameraMode.Test) tally.summary()?.let { Stats.log(TestText.logLine(it, null)) }
            // Only this screen's own use, and only if it still has it: a background check may
            // already have the camera again.
            runCatching {
                val provider = ProcessCameraProvider.getInstance(context).get()
                for (useCase in listOf(preview, analysis)) if (provider.isBound(useCase)) provider.unbind(useCase)
            }
            worker.execute { engine.close() }
            worker.shutdown()
        }
    }

    if (mode == CameraMode.Enroll) {
        LaunchedEffect(samples.size) {
            if (samples.size >= SAMPLES) onFinished(samples.toList())
        }
    }

    // Text and buttons first, preview takes whatever height is left, so nothing is pushed off
    // screen on wide displays such as an unfolded foldable.
    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            when {
                mode == CameraMode.Test -> "Test recognition"
                adding -> "Add another angle"
                else -> "Register your face"
            },
            style = MaterialTheme.typography.headlineSmall,
        )
        Text(status, style = MaterialTheme.typography.titleMedium)
        // Four lines high also when it is empty or short, so that the picture below does not jump.
        if (mode == CameraMode.Test) Text(detectorLine, style = MaterialTheme.typography.bodySmall, minLines = 4)
        if (mode == CameraMode.Test) Text(TestText.ONE_PICTURE, style = MaterialTheme.typography.bodySmall)
        Text("Frames checked: $frameCount", style = MaterialTheme.typography.bodySmall)
        if (zoomInfo.isNotEmpty()) Text(zoomInfo, style = MaterialTheme.typography.bodySmall)
        if (mode == CameraMode.Enroll) {
            LinearProgressIndicator(
                progress = { samples.size / SAMPLES.toFloat() },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                if (adding) "Hold or place the phone the way you want it to recognize you, for example lying flat on your desk. " +
                    "These samples are added to the ones you already have."
                else "Hold the phone as you normally do, in good light. Glasses are fine if you usually wear them.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            AndroidView({ previewView }, Modifier.fillMaxSize())
        }
        if (mode == CameraMode.Enroll) {
            OutlinedButton(onClick = { onFinished(null) }) { Text("Cancel") }
        } else {
            Button(onClick = { onFinished(null) }) { Text("Done") }
        }
    }
}
