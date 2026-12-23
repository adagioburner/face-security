package io.github.adagioburner.facesecurity

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.time.LocalDate
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    /** Bumped on resume so the UI re-reads permissions and settings changed elsewhere. */
    private var resumeTick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Notifications.createChannels(this)
        FaceStore.deleteOldFormats(this)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    if (gateOpen) App(resumeTick) else LockedScreen()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeTick++
        // Opening the app (or tapping the re-arm notification) is the moment Android lets us start the camera service.
        startGuardIfNeeded(this)
        checkGate()
    }

    override fun onStop() {
        super.onStop()
        if (gateOpen) leftAt = SystemClock.elapsedRealtime()
        // A camera screen does not stay open behind another app or a dark screen, so checks go on.
        screens.appStopped()
    }

    /**
     * With protection on, opening the app locks the phone first, so whoever has it must unlock
     * it (PIN, password, or your usual unlock) before they can change settings or turn it off.
     * Once unlocked, the app stays open; after leaving it for more than [GRACE_MS] it locks again.
     * Not on a phone without a lock of its own, where that would stop nobody.
     *
     * It locks at most once per opening: after a lock it only waits for the phone to be unlocked,
     * so it can never lock again right after you enter your code.
     */
    private fun checkGate() {
        val protectedNow = Setup.guardsItsSettings(Prefs(this).armed, LockAdmin.isEnabled(this), LockAdmin.phoneHasLock(this))
        val km = getSystemService(KeyguardManager::class.java)
        val now = SystemClock.elapsedRealtime()
        val lockPending = lockRequestedAt != 0L && now - lockRequestedAt < LOCK_VALID_MS
        when {
            !protectedNow -> gateOpen = true
            gateOpen && now - leftAt < GRACE_MS -> Unit
            lockPending -> {
                if (!km.isKeyguardLocked && now - lockRequestedAt >= MIN_LOCK_MS) {
                    // We locked, and the phone is unlocked again: it's the owner.
                    lockRequestedAt = 0L
                    gateOpen = true
                } else {
                    // Still locked, or the lock is just taking effect: wait, never lock again.
                    gateOpen = false
                    window.decorView.postDelayed({
                        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) checkGate()
                    }, 1000)
                }
            }
            else -> {
                gateOpen = false
                if (LockAdmin.lockNow(this)) lockRequestedAt = now
                else gateOpen = true // can't lock (admin off): nothing to protect with
            }
        }
        if (gateOpen) leftAt = Long.MAX_VALUE
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    companion object {
        const val EXTRA_REARM = "rearm"
        private const val GRACE_MS = 30_000L

        // Kept across activity re-creation within the process.
        private var gateOpen by mutableStateOf(false)
        private var lockRequestedAt = 0L
        private const val MIN_LOCK_MS = 1500L // ignore "unlocked" right after locking, before the lock shows
        private const val LOCK_VALID_MS = 120_000L // a lock older than this no longer counts for opening
        private var leftAt = Long.MAX_VALUE

        /** Which screen shows. Like the gate, it outlives the activity, so nothing can leave the camera claimed. */
        internal val screens = AppScreens(GuardService::setAppHasCamera)

        fun hasCamera(c: Context) =
            ContextCompat.checkSelfPermission(c, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

        fun hasNotifications(c: Context) = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        /** What protection needs, as it stands now. */
        internal fun setup(c: Context) = Setup(
            camera = hasCamera(c),
            face = FaceStore(c).hasFace(),
            lockPermission = LockAdmin.isEnabled(c),
            phoneLock = LockAdmin.phoneHasLock(c),
        )

        fun isReady(c: Context) = setup(c).ready

        /** Starts protection if it is switched on, set up and not running yet. Call while the app is on screen. */
        fun startGuardIfNeeded(c: Context) {
            if (setup(c).startsGuard(Prefs(c).armed, Stats.state.value.running)) GuardService.start(c)
        }
    }
}

@Composable
private fun LockedScreen() {
    Page {
        Text("Face Security", style = MaterialTheme.typography.headlineSmall)
        Text("Protection is on. Unlock the phone to open the settings.")
    }
}

@Composable
private fun App(resumeTick: Int) {
    val context = LocalContext.current
    val screens = MainActivity.screens
    var tick by remember { mutableIntStateOf(0) }
    var switched by remember { mutableIntStateOf(0) }

    when (val screen = screens.screen) {
        Screen.Enroll, Screen.AddAngle -> {
            val adding = screen == Screen.AddAngle
            BackHandler { screens.close() }
            CameraScreen(
                mode = CameraMode.Enroll,
                adding = adding,
                onFinished = { samples ->
                    if (samples != null) {
                        val store = FaceStore(context)
                        // Adding keeps earlier angles; the newest samples win if over the cap.
                        store.save(if (adding) (store.load() + samples).takeLast(FaceStore.MAX_SAMPLES) else samples)
                    }
                    tick++
                    screens.close()
                    // Protection that was switched on but had no face to go by can start now.
                    // Otherwise it is already running, or off, and this does nothing.
                    MainActivity.startGuardIfNeeded(context)
                },
            )
        }
        Screen.Test -> {
            BackHandler { screens.close() }
            CameraScreen(mode = CameraMode.Test, onFinished = { screens.close() })
        }
        Screen.Home -> {
            // Read both ticks so state is re-read after resume or enrollment.
            val key = resumeTick + tick
            // Also when the guard starts or stops, and when the switch is tapped: what was read
            // when the app came to the front may be out of date, and the guard stops by itself
            // when the phone loses its lock.
            val running = Stats.state.collectAsState().value.running
            val ready = remember(key, running, switched) { MainActivity.isReady(context) }
            if (!ready) SetupScreen(key, onEnroll = { screens.open(Screen.Enroll) })
            else HomeScreen(
                key,
                onSwitched = { switched++ },
                onEnroll = { screens.open(Screen.Enroll) },
                onAddAngle = { screens.open(Screen.AddAngle) },
                onTest = { screens.open(Screen.Test) },
            )
        }
    }
}

@Composable
private fun Page(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) { content() }
}

@Composable
private fun Step(number: Int, title: String, done: Boolean, body: String, action: String?, onAction: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                (if (done) "✓ " else "$number. ") + title,
                style = MaterialTheme.typography.titleMedium,
            )
            Text(body, style = MaterialTheme.typography.bodyMedium)
            if (!done && action != null) Button(onClick = onAction) { Text(action) }
        }
    }
}

@Composable
private fun SetupScreen(key: Int, onEnroll: () -> Unit) {
    val context = LocalContext.current
    var permTick by remember { mutableIntStateOf(0) }
    val camera = remember(key, permTick) { MainActivity.hasCamera(context) }
    val notifications = remember(key, permTick) { MainActivity.hasNotifications(context) }
    val stored = remember(key) { FaceStore(context).read() }
    val face = stored is StoredFace.Samples
    var armed by remember(key) { mutableStateOf(Prefs(context).armed) }
    val faceNote = remember(key, armed) { stored.setupNote(armed) }
    val admin = remember(key) { LockAdmin.isEnabled(context) }
    val phoneLock = remember(key) { LockAdmin.phoneHasLock(context) }
    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permTick++
    }

    Page {
        Text("Set up Face Security", style = MaterialTheme.typography.headlineSmall)
        Text(
            "While your phone is unlocked, this app looks through the front camera every so often. " +
                "If someone else is using it, it locks the screen. Everything stays on the phone.",
        )
        Step(
            1, "Allow the camera", camera && notifications,
            "The camera is needed to see who is using the phone. Notifications let it tell you when it needs to be turned back on after a restart.",
            "Allow",
        ) {
            val perms = buildList {
                add(Manifest.permission.CAMERA)
                if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            }
            askPermissions.launch(perms.toTypedArray())
        }
        Step(
            2, "Register your face", face,
            "Android doesn't let apps use the face you set up for unlocking, so this app keeps its own copy: " +
                "a set of numbers describing your face, not a photo, stored only in this app." +
                (faceNote?.let { "\n\n$it" } ?: ""),
            if (camera) "Register my face" else null,
            onEnroll,
        )
        Step(
            3, "Let it lock the screen", admin,
            "Android will show a screen asking to activate Face Security as a device admin. " +
                "The only thing it's allowed to do is lock the screen. After it locks, Android usually asks for your PIN or password " +
                "instead of your face or fingerprint.\n\n" +
                "If Android says the setting is restricted, open App info, tap ⋮ in the corner, " +
                "choose \"Allow restricted settings\", then try again.",
            if (face) "Activate" else null,
        ) {
            context.startActivity(LockAdmin.activationIntent(context))
        }
        if (!admin) {
            OutlinedButton(onClick = {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                )
            }) { Text("Open App info") }
        }
        Step(4, "Give the phone a screen lock", phoneLock, Setup.phoneLockStep(phoneLock), "Set a screen lock") {
            openScreenLockSettings(context)
        }
        if (armed) {
            // This screen shows instead of the main one, so the switch has to be in reach here too.
            Text("Protection is switched on, but it cannot work until every step above is done.")
            OutlinedButton(onClick = {
                Prefs(context).armed = false
                armed = false
                GuardService.stop(context)
                Notifications.cancel(context, Notifications.ID_REARM)
            }) { Text("Switch protection off") }
        }
    }
}

/** Opens Android's page for choosing the phone's lock, or the nearest page this phone has. */
private fun openScreenLockSettings(context: Context) {
    val pages = listOf(DevicePolicyManager.ACTION_SET_NEW_PASSWORD, Settings.ACTION_SECURITY_SETTINGS, Settings.ACTION_SETTINGS)
    for (page in pages) {
        // Not every phone has every page, or lets an app open it: try the next.
        val opened = try {
            context.startActivity(Intent(page))
            true
        } catch (e: ActivityNotFoundException) {
            false
        } catch (e: SecurityException) {
            false
        }
        if (opened) return
    }
}

@Composable
private fun HomeScreen(key: Int, onSwitched: () -> Unit, onEnroll: () -> Unit, onAddAngle: () -> Unit, onTest: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { Prefs(context) }
    val stats by Stats.state.collectAsState()
    var armed by remember(key) { mutableStateOf(prefs.armed) }
    var interval by remember(key) { mutableIntStateOf(prefs.intervalSec) }
    var misses by remember(key) { mutableIntStateOf(prefs.missesToLock) }
    var threshold by remember(key) { mutableStateOf(prefs.threshold) }
    var noFace by remember(key) { mutableIntStateOf(prefs.noFaceToLock) }
    var retry by remember(key) { mutableIntStateOf(prefs.retrySec) }
    var dimThreshold by remember(key) { mutableStateOf(prefs.dimThreshold) }

    Page {
        Text("Face Security", style = MaterialTheme.typography.headlineSmall)
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Protection", style = MaterialTheme.typography.titleMedium)
                    Text(Stats.protectionLine(stats, armed))
                }
                Switch(checked = armed, onCheckedChange = {
                    armed = it
                    prefs.armed = it
                    // What this screen read when it opened may be out of date, so look again before starting.
                    if (!it) GuardService.stop(context) else if (MainActivity.isReady(context)) GuardService.start(context)
                    onSwitched()
                })
            }
        }

        SettingSlider(
            "Check every", "$interval s", interval.toFloat(), 10f..120f, steps = 21,
        ) { interval = (it / 5).roundToInt() * 5; prefs.intervalSec = interval }
        Text(
            "After a match it waits up to twice this long.",
            style = MaterialTheme.typography.bodySmall,
        )
        SettingSlider(
            "Re-check after unrecognized face", "$retry s", retry.toFloat(), 3f..15f, steps = 11,
        ) { retry = it.roundToInt(); prefs.retrySec = retry }
        Text(
            "Locking takes about (lock count − 1) × this. A shorter re-check lets you use a higher count, so one bad check is less likely to lock you out.",
            style = MaterialTheme.typography.bodySmall,
        )
        SettingSlider(
            "Lock after unrecognized face", "$misses time" + if (misses == 1) "" else "s", misses.toFloat(), 1f..5f, steps = 3,
        ) { misses = it.roundToInt(); prefs.missesToLock = misses }
        SettingSlider(
            "Lock when no face is seen", if (noFace == 0) "Never" else "after $noFace checks", noFace.toFloat(), 0f..10f, steps = 9,
        ) { noFace = it.roundToInt(); prefs.noFaceToLock = noFace }
        Text(
            "Counts checks in a row where no face is visible. Checks in low light don't count, so a dim room won't lock you out.",
            style = MaterialTheme.typography.bodySmall,
        )
        SettingSlider(
            "Match strictness", "%.2f".format(threshold), threshold, 0.25f..0.75f, steps = 9,
        ) { threshold = (it * 20).roundToInt() / 20f; prefs.threshold = threshold }
        Text(
            "Higher is stricter. Use \"Test recognition\" to see your scores and set this a bit below your usual one. A face too dark to judge is skipped, not counted.",
            style = MaterialTheme.typography.bodySmall,
        )
        SettingSlider(
            "Match strictness in dim light", "%.2f".format(dimThreshold), dimThreshold, 0.15f..0.75f, steps = 11,
        ) { dimThreshold = (it * 20).roundToInt() / 20f; prefs.dimThreshold = dimThreshold }
        Text(
            "Used for a face in a very dim picture (light below 25). The log marks such a face \"dim\". Grainy pictures score lower " +
                "even for you, so set this a bit below your dim-light scores. It's never stricter than the normal setting.",
            style = MaterialTheme.typography.bodySmall,
        )

        OutlinedButton(onClick = {
            Notifications.createChannels(context)
            context.startActivity(
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, Notifications.CHANNEL_SERVICE)
            )
        }) { Text("Hide the running notification") }
        Text(
            "Opens the setting for the \"Running\" notification; switch it off. Protection keeps working. " +
                "Keep \"Needs attention\" on so you see the reminder after a restart.",
            style = MaterialTheme.typography.bodySmall,
        )

        var earphones by remember(key) { mutableStateOf(prefs.lockOnEarphonesLost) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Lock when earphones disconnect", style = MaterialTheme.typography.titleSmall)
                Text(
                    "If Bluetooth earphones drop while the phone is unlocked, for example because someone walked off with it, lock right away " +
                        "(or 10 seconds after your last unlock, if that is later). " +
                        "Switching them off yourself will lock too, except on trusted Wi-Fi.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(checked = earphones, onCheckedChange = { earphones = it; prefs.lockOnEarphonesLost = it })
        }

        var skipDark by remember(key) { mutableStateOf(prefs.skipInDark) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Save battery in the dark", style = MaterialTheme.typography.titleSmall)
                Text(
                    "When the light sensor says it's very dark (under 3 lux, like a dark bedroom), skip the camera; " +
                        "it couldn't recognize a face anyway. The camera is still used for the first check after an unlock " +
                        "and after a check in normal light, so a sudden drop into darkness is seen.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(checked = skipDark, onCheckedChange = { skipDark = it; prefs.skipInDark = it })
        }

        var suddenDark by remember(key) { mutableStateOf(prefs.lockOnSuddenDark) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Lock when it suddenly gets dark", style = MaterialTheme.typography.titleSmall)
                Text(
                    "If the light drops sharply between two checks while the phone stays unlocked, and your face " +
                        "can't be confirmed, lock right away. This stops someone from hiding the camera in a dark place. " +
                        "The log shows the light level at each check.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(checked = suddenDark, onCheckedChange = { suddenDark = it; prefs.lockOnSuddenDark = it })
        }

        TrustedWifiSection(key)

        TrustedEarphonesSection(key)

        val samples = remember(key) { FaceStore(context).load().size }
        Text("Your face", style = MaterialTheme.typography.titleMedium)
        Text(
            "$samples samples registered. Recognition works best at the angles you registered, so add one for each " +
                "way you hold or place the phone, such as upright in your hand and lying flat on a desk.",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onAddAngle) { Text("Add another angle") }
            OutlinedButton(onClick = onTest) { Text("Test recognition") }
        }
        OutlinedButton(onClick = onEnroll) { Text("Start over: re-register face") }

        Text("Activity", style = MaterialTheme.typography.titleMedium)
        Text(
            "Checks: ${stats.checks}   You: ${stats.matches}   Not you: ${stats.misses}   No face: ${stats.noFace}\n" +
                "Skipped: ${stats.skipped}   Failed: ${stats.failed}   Locks: ${stats.locks}\n" +
                "Camera on: %.1f s total, %.2f s per check".format(
                    stats.cameraMs / 1000.0, if (stats.checks > 0) stats.cameraMs / 1000.0 / stats.checks else 0.0,
                ) + (stats.lastScore?.let { "\nLast score: %.2f".format(it) } ?: ""),
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(onClick = { Stats.reset() }) { Text("Reset counters") }
        Stats.logNote(stats)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        val log = remember(stats.log, key) { LogLines.shown(stats.log, LocalDate.now()) }
        Text(
            log.joinToString("\n").ifEmpty {
                if (stats.running) "No checks yet. The first one comes at most $interval s after you unlock or turn protection on."
                else "No activity yet. Turn Protection on to start checks."
            },
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )

        Spacer(Modifier.height(24.dp))
        Text("Turn off and uninstall", style = MaterialTheme.typography.titleMedium)
        Text(
            "Android won't uninstall an app that's an active device admin. This button turns protection off " +
                "and gives up the lock permission, then opens App info where you can tap Uninstall.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(onClick = {
            prefs.armed = false
            armed = false
            GuardService.stop(context)
            LockAdmin.deactivate(context)
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
            )
        }) { Text("Turn off and uninstall") }

        val version = remember { appVersion(context) }
        Text("Version $version", style = MaterialTheme.typography.bodySmall)
    }
}

/** The installed build's version, which CI stamps with its build number and commit. */
private fun appVersion(context: Context): String =
    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"

@Composable
private fun SettingSlider(
    label: String,
    value: String,
    current: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onChange: (Float) -> Unit,
) {
    Column {
        Row {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text(value, fontWeight = FontWeight.Bold)
        }
        Slider(value = current, onValueChange = onChange, valueRange = range, steps = steps)
    }
}

@Composable
private fun TrustedWifiSection(key: Int) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val trusted = remember(key, tick) { TrustedWifi.list(context).sorted() }
    val current = remember(key, tick) { TrustedWifi.currentSsid(context) }
    var message by remember { mutableStateOf<String?>(null) }

    fun trustCurrent() {
        val ssid = TrustedWifi.currentSsid(context)
        if (ssid == null) {
            message = "Couldn't read the Wi-Fi name. Make sure you're on Wi-Fi and Location is turned on."
        } else {
            val first = TrustedWifi.list(context).isEmpty()
            TrustedWifi.add(context, ssid)
            message = null
            if (first) GuardService.restart(context)
        }
        tick++
    }

    val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) trustCurrent()
        else message = "Precise location is needed only to read the Wi-Fi name. Without it, this can't work."
    }

    Text("Trusted Wi-Fi", style = MaterialTheme.typography.titleMedium)
    Text(
        "Optional. Checks pause while you're connected to these networks. Android only shows apps the Wi-Fi name " +
            "if they have precise location permission and Location is on, so it's asked for when you tap the button. " +
            "The app has no internet access, so it can't send your location anywhere." +
            if (trusted.isNotEmpty() && !TrustedWifi.hasPermission(context)) "\n\nLocation permission is off, so the pause isn't active." else "",
        style = MaterialTheme.typography.bodySmall,
    )
    trusted.forEach { ssid ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(ssid + if (ssid == current) "  (connected)" else "", Modifier.weight(1f))
            OutlinedButton(onClick = { TrustedWifi.remove(context, ssid); tick++ }) { Text("Remove") }
        }
    }
    if (current == null || current !in trusted) {
        OutlinedButton(onClick = {
            if (TrustedWifi.hasPermission(context)) trustCurrent()
            else askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }) { Text(if (current != null) "Trust \"$current\"" else "Trust current Wi-Fi") }
    }
    message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
}

@Composable
private fun TrustedEarphonesSection(key: Int) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val trusted = remember(key, tick) { TrustedEarphones.list(context) }
    val connected = remember(key, tick) { TrustedEarphones.connected(context) }
    val connectedAddresses = connected.map { it.address }.toSet()

    Text("Trusted earphones", style = MaterialTheme.typography.titleMedium)
    Text(
        "Optional. Face checks pause while these earphones are connected. If someone walks off with the phone, " +
            "the earphones drop and \"Lock when earphones disconnect\" locks it, so keep that switch on.",
        style = MaterialTheme.typography.bodySmall,
    )
    trusted.forEach { e ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(e.name + if (e.address in connectedAddresses) "  (connected)" else "", Modifier.weight(1f))
            OutlinedButton(onClick = { TrustedEarphones.remove(context, e); tick++ }) { Text("Remove") }
        }
    }
    val trustedAddresses = trusted.map { it.address }.toSet()
    connected.filter { it.address !in trustedAddresses }.forEach { e ->
        OutlinedButton(onClick = { TrustedEarphones.add(context, e); tick++ }) { Text("Trust \"${e.name}\"") }
    }
    if (connected.isEmpty() && trusted.isEmpty()) {
        Text("Connect your earphones to add them here.", style = MaterialTheme.typography.bodySmall)
    }
}
