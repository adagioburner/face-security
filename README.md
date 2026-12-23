# Face Security

An Android app that adds a layer of protection if your phone is taken while it's unlocked.
While the screen is on and unlocked, it takes a quick look through the front camera every
N seconds. If it sees someone else's face M times in a row, it locks the screen.

It doesn't replace your lock screen or any other security; it just adds a check a thief
won't expect.

## How it works

- **Your face:** Android doesn't let apps use the face enrolled for unlocking, so the app
  registers its own copy during setup (6 quick samples). It stores numbers describing your
  face (embeddings), not photos, in the app's private storage. Face files left by earlier
  versions of the app, which this version cannot use, are deleted when the app starts.
- **Matching:** ML Kit finds the face and five landmarks, the face is aligned to 112×112,
  and [MobileFaceNet](https://huggingface.co/qualcomm/MobileFaceNet) (TFLite, Apache-2.0)
  turns it into a 128-number embedding. A face counts as yours when its cosine similarity
  to any registered sample is at or above the strictness setting. In a very dim picture
  (brightness under 25 of 255) the strictness for dim light applies instead. Each face is
  judged by the light of its own picture. A check looks at up to three pictures with a face
  and needs one of them to be recognized.
- **Checks:** a foreground service opens the front camera at 640×480 for about 2 seconds,
  then closes it. Checks only happen while the screen is on and unlocked.
- **Timing:** after a match it waits N, growing up to 2×N while you keep matching. After an
  unknown face it re-checks in 5 seconds, so M misses lock quickly.
- **Unlocking:** when the phone was locked and then unlocked, the counts are cleared, the first
  check comes a full N later, and nothing locks for 10 seconds. If the screen only went off and
  came back on, none of that happens: the counts are kept, the next check comes within 3
  seconds, and the screen going off and on does not push it back. The last light level is kept
  too, unless the screen was off for a minute or more.
  A lock that falls into the 10 seconds after an unlock is put off: the first check after them
  locks unless it sees you.
- **Dark:** when the light sensor reads under 3 lux, the camera is left off to save battery (on
  by default), but only if the camera itself saw less than normal light the last time it looked.
  The first check after an unlock, a pause or a minute or more with the screen off always uses
  the camera.
- **No face in view** doesn't count as a miss. Optionally (off by default) it locks after
  K checks in a row with no face, ignoring checks in low light (scene below 40/255 or face
  too dark). In dim light the camera raises exposure and waits a moment for it to settle, and every
  face's contrast is stretched to the full range before matching, so dim faces look closer
  to well-lit ones.
- **A check that fails** is not reported as "no face". If the camera or the face engine reports
  an error, or the camera gives pictures and none can be judged in time, the log says "Check
  failed" with the reason. For the locks it counts as a check that saw no face, if it has a
  picture to go by, and otherwise as a check that could not look. After three failed checks
  with none in between that judged a face, the app shows a notification and the Protection
  line says so, until a check judges a face again. Until then the camera is not left off in
  the dark either.
  If the file with your registered face cannot be read, or is gone, while protection is
  running, every check fails the same way and is not skipped quietly. The app then opens on
  its setup screen, where the step for registering your face says what happened, and
  registering again replaces the file.
- **Trusted Wi-Fi (optional):** checks pause on Wi-Fi networks you mark as trusted. Android
  only reveals the Wi-Fi name to apps with precise location permission, so the app asks for
  it when you tap "Trust". Without it, everything else works; there's just no pause.
- **Sudden darkness:** if the scene was in normal light at one check and is nearly dark
  at the next (at least 2.5× darker, below 25/255), the screen stayed unlocked in between,
  and your face isn't confirmed, it locks immediately (on by default). The log shows the
  light level at each check for tuning: that of the last picture the check looked at for a face.
- **Earphones:** if Bluetooth earphones disconnect while the phone is unlocked, it locks
  (on by default, can be switched off). In the 10 seconds after an unlock it waits for them to
  end, and does not lock if the earphones are connected again by then. Uses the audio device
  list, so no Bluetooth permission. A 2-second recheck ignores headsets briefly switching
  profiles for calls.
- **Opening the app:** with protection on, opening the app locks the phone first, so only
  someone who can unlock it can change settings or turn protection off. After you leave the
  app for more than 30 s, it locks again on the next open.
- **Removing the lock permission:** with protection on, trying to deactivate Face Security in
  Settings → Device admin apps locks the phone. Turn protection off in the app first.
- **Trusted earphones (optional):** face checks pause while trusted Bluetooth earphones are
  connected. If someone takes the phone out of range, the earphones drop and the earphone
  lock fires. Identified via the audio device list, so no Bluetooth permission.
- **Locking:** the app is a device admin with a single policy, "lock the screen", and calls
  `DevicePolicyManager.lockNow()`. After that lock, Android usually asks for your PIN or
  password rather than face or fingerprint. A device admin app also can't be uninstalled
  until it's deactivated.
  The lock rests on the phone's own PIN, pattern or password: on a phone without one,
  locking only turns the screen off. So setup asks for one, and protection does not run
  without it. If it is removed while protection is on, protection stops and the "Face
  Security is off" notification says why. It starts again when the phone has a lock and you
  open the app. On such a phone the app does not lock when it is opened or when its lock
  permission is removed either. It shows its setup screen, which has a button to switch
  protection off. To remove the app from there, switch protection off, then deactivate Face
  Security in Settings → Device admin apps.
- **The log:** under Activity the app lists what it did: each check with its result, each
  lock, and when protection started or stopped. The lines are also written to two small
  files in the app's private storage, next to your registered face, so that they are still
  there after the app was restarted, stopped by Android or updated. "The app started" marks
  such a new start: the lines under it are from before. Each file takes 64 KB, about 1,300
  of the commonest line, and when the first is full the older one is dropped. The screen
  shows the newest 50. A line says the time, and lines of earlier days have the day above
  them. If lines cannot be written, for example because the phone is full, a note above the
  list says so for as long as that lasts, and they are in the list until the app restarts.
  "Reset counters" deletes the log too. The log never leaves the phone: the app has no
  internet permission, and the files are in the folder that Android leaves out of backups.

## Defaults

| Setting | Default |
|---|---|
| Check every (N) | 30 s |
| Lock after unrecognized face (M) | 2 |
| Lock when no face is seen (K) | Never |
| Match strictness | 0.45 |

Use **Test recognition** in the app to see your own scores, then set strictness a bit below them.
It holds each picture to the strictness a check would hold it to, and shows the light and that
strictness. It shows single pictures, so it can still differ from a check, which takes up to three.
Under the verdict it says what the face detector made of the picture: how far it finds the
face turned and tilted, how wide, and whether it found the eyes, the nose and the corners of
the mouth, by which a face is laid out for comparing. An eye or a mouth corner is called left
or right as the detector calls it, which by Google's reference is the person's own left and
right. The line also says on which side of the detector's picture the left eye is. That
picture is not the preview, which is mirrored. The same goes into the activity log every few
seconds, and leaving the screen adds a count of the faces that were compared without all of
those points.

## Limits you should know about

- **Green camera dot.** Android 12+ shows a privacy dot whenever the camera is used. Apps
  can't hide it.
- **Notification.** A foreground service must show a notification. It's set to the lowest
  importance ("Face Security is active"), but it's there in the shade.
- **After a reboot** Android doesn't allow a camera service to start in the background
  (Android 14+), so the app posts a "Tap to turn protection back on" notification. Opening
  the app also re-arms it. On a phone with no PIN, pattern or password the notification says
  that instead, and protection stays off until the phone has one.
- **Someone who knows it's there** can force-stop the app or deactivate its device admin
  from Settings.

## Building

Open the project in Android Studio and run it, or `./gradlew assembleDebug`.
`./gradlew testDebugUnitTest` runs the unit tests; they need no phone.

GitHub Actions runs the tests, lint and a build for every pull request, and the APKs are in the
run's artifacts. A build of `main`, after a merge or started by hand, also publishes the signed
APK to the [`latest` release](../../releases/tag/latest). Builds of other branches don't publish.

Each CI build has its own version, `0.3.<build number> (<commit>)`, shown at the bottom of the
app's main screen. Android installs a build over one with a lower build number that was signed
with the same key. To go back to a lower number, for example from a pull request's build to an
older `latest`, uninstall first, which also removes the registered face.

### Installing a sideloaded build

Android 13+ may block device admin activation for apps installed outside the Play Store.
If so, open **App info → ⋮ → Allow restricted settings**, then tap Activate again.

### Signing

CI builds a signed release APK when these repository secrets are set:
`SIGNING_KEYSTORE_BASE64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`.
Without them it only builds the debug APK and publishes nothing. The key is never stored in the
repository.

## Contributing

Changes go through pull requests against `main`: one topic each, with unit tests for logic
changes, green CI and an independent review before merging. [CLAUDE.md](CLAUDE.md) has the
details.
