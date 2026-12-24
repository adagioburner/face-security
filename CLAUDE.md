# Face Security

An Android app that looks through the front camera every few seconds while the phone is unlocked
and locks the screen when the face it sees isn't the owner's. Everything runs on the phone. The
app has no internet permission.

## Layout

- `app/src/main/java/io/github/adagioburner/facesecurity/` is the app: Kotlin, Jetpack Compose,
  CameraX, ML Kit face detection and a MobileFaceNet TFLite model.
  - `GuardService.kt`: the foreground service with the check loop.
  - `GuardPolicy.kt`: the rules for locking, as plain Kotlin: what a check's result means for the
    counts, the next check and the lock. `UnlockTracker.kt` tells a real unlock from a screen that
    only went off and on.
  - `FaceEngine.kt`: finds, aligns and embeds a face. `FaceMath.kt` holds its arithmetic.
  - `FaceStore.kt`: the registered face samples on disk.
  - `MainActivity.kt` and `CameraScreen.kt`: the screens. `AppScreens.kt` decides which one shows.
  - `CameraHandover.kt`: shares the camera between the app's camera screens and the checks.
- `app/src/test/` holds the unit tests (JUnit 4). They run on the JVM and need no phone.
- `.github/workflows/build.yml` is CI. `.github/scripts/check-apk.sh` holds its checks of a built APK.

## Commands

They need JDK 17 or newer and the Android SDK (platform 35) with `ANDROID_HOME` set.

- `./gradlew testDebugUnitTest` runs the unit tests.
- `./gradlew assembleDebug lintDebug` builds the debug APK and runs lint.

## How changes are made

1. Branch from `main` and open a pull request against `main`. Nothing is pushed to `main` directly.
2. One topic per pull request, small enough to review in one sitting.
3. A change to logic comes with unit tests. Put logic where a test can reach it: plain Kotlin with
   no Android classes, like `FaceMath`, with the Android code a thin shell around it.
4. Run the tests, the build and lint before opening the pull request. CI must be green before it
   is merged. Never skip, disable or weaken a test or a lint check to get there.
5. Fill in the pull request template. Say how the change was tested and what was not tested, for
   example that it was not tried on a phone.
6. Every pull request gets a review of its diff by someone who did not write it. When Claude wrote
   it, that is a fresh agent given only the diff and the description. Fix or answer each finding
   and record the outcome under "Review" in the description.
7. The repository owner merges. Don't merge your own pull request.

## Releases

- A build of `main`, after a merge or started by hand, signs `face-security.apk` and publishes it
  to the `latest` release. Builds of other branches and of pull requests don't publish.
- CI sets the version, `0.3.<run number> (<commit>)`. Don't set it by hand. Don't rename
  `.github/workflows/build.yml` either: the run number would restart at 1 (see `versionCodeOffset`
  in `app/build.gradle.kts`).
- The signing key lives only in the repository's secrets. Never commit a keystore, a password or
  `keystore.properties`.

## Rules that protect the user

- No internet permission. CI fails the build if the APK asks for it.
- Protection must never be off while the app shows it as on. When something fails, show it or log
  it as a failure. Don't report it as "no face".
