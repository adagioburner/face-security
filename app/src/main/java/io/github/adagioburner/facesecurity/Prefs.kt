package io.github.adagioburner.facesecurity

import android.content.Context
import android.content.SharedPreferences

/** User settings, stored in SharedPreferences so the service and the UI read the same values. */
class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Seconds between checks while the face keeps matching (N). */
    var intervalSec: Int
        get() = sp.getInt("interval_sec", 30)
        set(v) = sp.edit().putInt("interval_sec", v).apply()

    /** Unrecognized faces in a row before locking (M). */
    var missesToLock: Int
        get() = sp.getInt("misses_to_lock", 2)
        set(v) = sp.edit().putInt("misses_to_lock", v).apply()

    /** Checks in a row with no face (in usable light) before locking. 0 = never. */
    var noFaceToLock: Int
        get() = sp.getInt("no_face_to_lock", 0)
        set(v) = sp.edit().putInt("no_face_to_lock", v).apply()

    /** Cosine similarity at or above which a face counts as yours. */
    var threshold: Float
        get() = sp.getFloat("threshold", 0.45f)
        set(v) = sp.edit().putFloat("threshold", v).apply()

    /** Strictness used when the picture is very dim (light below 25). Never stricter than [threshold]. */
    var dimThreshold: Float
        get() = sp.getFloat("dim_threshold", 0.30f)
        set(v) = sp.edit().putFloat("dim_threshold", v).apply()

    /** Skip the camera when the light sensor says it's very dark (saves battery at night). */
    var skipInDark: Boolean
        get() = sp.getBoolean("skip_in_dark", true)
        set(v) = sp.edit().putBoolean("skip_in_dark", v).apply()

    /** Lock when Bluetooth earphones disconnect while the phone is unlocked. */
    var lockOnEarphonesLost: Boolean
        get() = sp.getBoolean("lock_on_earphones_lost", true)
        set(v) = sp.edit().putBoolean("lock_on_earphones_lost", v).apply()

    /** Lock if the scene suddenly goes dark and your face can't be confirmed. */
    var lockOnSuddenDark: Boolean
        get() = sp.getBoolean("lock_on_sudden_dark", true)
        set(v) = sp.edit().putBoolean("lock_on_sudden_dark", v).apply()

    /** Seconds before re-checking after an unrecognized face. */
    var retrySec: Int
        get() = sp.getInt("retry_sec", 5)
        set(v) = sp.edit().putInt("retry_sec", v).apply()

    /** Whether the user wants protection on. The service is re-armed when the app opens. */
    var armed: Boolean
        get() = sp.getBoolean("armed", false)
        set(v) = sp.edit().putBoolean("armed", v).apply()
}
