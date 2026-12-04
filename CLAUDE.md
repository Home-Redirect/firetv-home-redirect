# Home Redirect: notes for Claude

Home Redirect is a tiny Fire TV app (package `app.homeredirect.tv`) that makes the remote's
Home button open a third-party launcher (Monet, Projectivy, FLauncher…) instead of Amazon's
home screen, without root. MIT licence. Releases are published by hand on GitHub.

Read this before changing anything: most of the code's oddities exist because of Fire OS
behaviour found by testing on a real device, recorded below.

## Layout

```
AndroidManifest.xml              minSdk 23, targetSdk 28, versionCode/versionName live here
build.sh                         builds and signs home-redirect.apk without Gradle
res/drawable-nodpi/icon.webp     320 px app icon (two houses back to back, see "Logo")
res/drawable-nodpi/banner.webp   640x360 Fire TV banner
res/xml/accessibility_service_config.xml
src/app/homeredirect/tv/
  RedirectService.java           the accessibility service: detection, black cover, relaunch
  SettingsActivity.java          the whole UI (Apple TV style, built in code, no layouts)
  LoaderView.java                the logo loading animation drawn with Canvas
  Launchers.java                 finding home apps and the built-in Amazon home
  Prefs.java                     settings keys
  Repair.java                    Auto-repair: re-enables the service (WRITE_SECURE_SETTINGS)
```

## Building

- No Gradle, on purpose: the APK is about 40 KB. `build.sh` runs aapt → javac → dx → zipalign → apksigner.
- Needs Android SDK `platforms;android-30` (set `ANDROID_JAR` to its android.jar) and
  `build-tools;30.0.3` (the last build-tools with `dx`; newer ones only have `d8`).
- On Windows, run `build.sh` from Git Bash or WSL with the build-tools on PATH.
- **Java 8 language level, no lambdas or method references**: dx can't handle them.
  Use anonymous classes. Compile with `--release 8`.
- Signing: `build.sh` uses `release.keystore` in the repo folder (password from
  `KEYSTORE_PASS`, with a default in build.sh). The keystore is **never committed** (.gitignore) and must stay
  private and backed up: every update must be signed with it or it won't install over
  the old version. If it's missing, build.sh generates a new one, which would produce an
  APK that can't update existing installs. Never let that happen for a release.

## Releasing

1. Bump `versionCode` and `versionName` in AndroidManifest.xml.
2. Build, install on the test stick, check it.
3. Commit and push to `main`.
4. The owner creates the GitHub release by hand (tag `vX.Y.Z` on main, title
   "Home Redirect X.Y.Z", short plain-English notes, attach the APK).
5. The release asset must always be named `home-redirect.apk`: the permanent link
   `releases/latest/download/home-redirect.apk` (and any Downloader code made from it) depends on it.

## Principles

- Small and private: no internet permission, no libraries, no analytics. Keep it that way
  unless the owner decides otherwise (the README lists "no internet access" as a feature).
- Keep other accessibility services the user has on (Repair appends, never replaces).
- Plain, friendly UK English in the UI and README. Sentence case. Short labels.
- UI: Apple TV style, everything on one screen, focus shown by a white rounded bar
  (no zoom). Setup steps that are done are plain non-selectable lines with a green tick;
  only steps still to do are selectable ("Set up").

## How the redirect works (RedirectService)

1. **Detect** the Home press. Two sources:
   - **Log watcher (fast)**: with READ_LOGS granted, the service reads logcat and matches
     `START u0 {... category.HOME ... cmp=<pkg>/...} from uid <N>`.
     uid 0 or 1000 = a real Home press. Any other uid = an app deliberately opened the
     home screen (e.g. Monet's System settings button goes through the Amazon home):
     don't redirect, and ignore the Amazon home for `APP_HANDOFF` (2.5 s).
   - **Accessibility events (fallback)**: `TYPE_WINDOW_STATE_CHANGED` for the Amazon home
     activity class.
2. **Cover** the screen at once with a black `TYPE_ACCESSIBILITY_OVERLAY` window. After
   `LOADER_DELAY` the chosen loading animation fades in (app logo / spinner / off).
   While the cover is up, the service filters key events and swallows them (except Home,
   volume, power) so OK can't open something on the hidden Amazon home. Key filtering is
   switched on only while covered, so normal remote input never passes through the service.
3. **Open the launcher** once the Amazon home has settled (state-changed event), or after
   `FALLBACK_OPEN` without one. Poll every `POLL` ms and re-open (at most every
   `RELAUNCH_GAP`) while the Amazon home is still the top `TYPE_APPLICATION` window.
4. **Lift the cover** `HOLD_AFTER_ARRIVAL` (450 ms) after the launcher is confirmed in
   front. Never longer than `COVER_LIMIT` (3.5 s) in total.

## Fire OS facts learned the hard way (Fire TV Stick 4K Max, Fire OS 8 / Android 11)

- `cmd package set-home-activity` is ignored; the Amazon home can't be disabled without root.
- The Home key is **not** delivered to accessibility key filtering on Fire OS 8.
- After Home, Fire OS applies app-switch protection: background starts are delayed unless
  the app has the SYSTEM_ALERT_WINDOW appop ("Open in background" setup step).
- Opening the launcher while the Amazon home is still starting causes a ~0.5 s
  "pause timeout" stall. That's why the service waits for it to settle.
- Lifting the cover too early shows the launcher's old snapshot/starting window
  ("previous page" flash, stale highlight). That's why `HOLD_AFTER_ARRIVAL` exists.
- Fire TV Settings is `com.amazon.tv.launcher/.ui.MainSettingsActivity`, inside the Amazon
  launcher package, so only the exact home activity class counts as "the Amazon home".
- Force-stopping the app makes Android remove its accessibility service from the enabled
  list. Auto-repair (WRITE_SECURE_SETTINGS) puts it back when the app is opened, at boot
  and after updates. A force-stopped app receives nothing until it's opened again.
- There's an unavoidable ~0.2 s black blink from Fire OS itself after pressing Home.
- Fire TV can't grant notification access from apps: launchers asking for it (Projectivy's
  first-run setup) get sent to Settings > Applications. Grant with
  `adb shell cmd notification allow_listener <component>`.
- The accessibility screenshot API is limited to one per second on Android 11.

## Testing on the stick

The owner's stick is reachable over ADB on the home network (ask for the IP; it isn't
recorded here because this repo is public). Useful commands:

```
adb connect <stick-ip>:5555
adb install -r home-redirect.apk
adb shell input keyevent KEYCODE_HOME
adb logcat -c
adb logcat -d -s HomeRedirect
adb logcat -d -v time -s HomeRedirect ActivityTaskManager ActivityManager
adb shell dumpsys accessibility
```

The service logs each redirect: "redirect: Home pressed", "opening launcher (...)",
"launcher in front N ms after Home", "ignored N remote presses under the cover".
Typical result on the test stick: launcher in front 1.2–1.4 s after Home, cover lifted
about 0.45 s later.

When delivering a build to the owner's PC, verify the file that arrived (checksum), as a
stale copy has been delivered once before.

## Next task: timing test

Goal: shorten the black screen without bringing back the "previous page" flash or the
cursor lag after returning to the launcher.

Plan:
1. Make the open point and the hold adjustable at runtime for testing, e.g. a debug
   broadcast `adb shell am broadcast -a app.homeredirect.tv.TUNE --el open <ms> --el hold <ms>`
   stored in prefs, and log a precise per-press timeline (Home seen, Amazon home settled,
   launcher opened, launcher in front, cover lifted).
2. Try opening the launcher earlier than "settled" (e.g. 400–600 ms after Home) and see
   whether the pause-timeout stall returns.
3. Replace the fixed hold with an adaptive one: lift the cover shortly after
   ActivityTaskManager logs `Displayed <launcher>/...` (first real frame), falling back to
   the fixed hold when no such line appears (warm resumes may not log it).
4. Keep the fastest settings that show no stale frame and no input lag, then remove or
   hide the tuning hook before release.

## Logo

Two house outlines back to back (floors facing, gap between), the top one soft white
`rgb(200,206,222)` pointing up, the bottom one blue `rgb(10,132,255)` pointing down, on a
graphite gradient. The house shape matches the Home key on the Fire TV remote
(wide, low roof). Geometry in half-widths: roof height 0.44, walls at 0.70, floor 0.60
below the eaves. LoaderView draws the same shape and "breathes" (gap opens and closes,
1.6 s cycle).

## Ideas considered and parked

- Built-in update check: would need internet access; README links and Obtainium instead.
- Snapshot cover (picture of the launcher instead of black): looks live but isn't, so
  presses feel like lag; a blurred version was suggested as a middle ground.
- Fire OS 6 support (no accessibility there): would need a log-only mode with a normal
  overlay window and its own keep-alive; not worth it without a Fire OS 6 test device.
