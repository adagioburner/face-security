package io.github.adagioburner.facesecurity

import android.app.Application

/** Runs when the app's process starts, before any screen, service or receiver of the app. */
class FaceSecurityApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try {
            // In the same private folder as the registered face, which is in no backup. Nothing in it leaves the phone.
            Stats.keepLogIn(noBackupFilesDir)
        } catch (t: Throwable) {
            // Whatever is wrong with the log must not keep the app from starting. It stays in memory, and says why.
            Stats.log("The log is not kept on the phone's storage: ${failureText(t)}")
        }
    }
}
