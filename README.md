# Home Redirect

Make the Home button on a Fire TV open **your** launcher (Monet, Projectivy, FLauncher, or any other) instead of Amazon's home screen. No root needed.

Fire OS ignores the "default home app" setting, so a third-party launcher normally only shows when you open it yourself. Home Redirect watches for Amazon's home screen coming up and sends you straight to your launcher instead, behind a black screen (with an optional loading spinner) so you don't see the Amazon home flash past.

## Features

- Works with any launcher: pick it from a list on the TV.
- Fast: with log access granted (see setup), it reacts the instant Home is pressed, before Amazon's home screen is drawn.
- Leaves Fire TV Settings alone. Settings lives inside Amazon's launcher, but only Amazon's actual home screen triggers a redirect.
- Handles slow-closing apps (video players, YouTube clients) without flashing the app you just left.
- Covers Back-to-home and waking from sleep, not just the Home button.
- Small (about 35 KB), no internet access, no tracking, no extra libraries.

## Setup

You need ADB access to the Fire TV (Settings > My Fire TV > Developer options > ADB debugging) and a computer with [platform-tools](https://developer.android.com/tools/releases/platform-tools).

1. Install your launcher, then Home Redirect:
   ```
   adb connect <fire-tv-ip>:5555
   adb install home-redirect.apk
   ```
2. Switch the redirect on (Fire OS hides third-party accessibility services from its menus, so this is done over ADB):
   ```
   adb shell settings put secure enabled_accessibility_services app.homeredirect.tv/app.homeredirect.tv.RedirectService
   adb shell settings put secure accessibility_enabled 1
   ```
   Note: this replaces any other accessibility services you had switched on.
3. Allow it to open your launcher from the background:
   ```
   adb shell appops set app.homeredirect.tv SYSTEM_ALERT_WINDOW allow
   ```
4. Recommended, for fast Home detection:
   ```
   adb shell pm grant app.homeredirect.tv android.permission.READ_LOGS
   adb shell am force-stop app.homeredirect.tv
   ```
   Then switch the redirect back on (step 2). Without this, the redirect still works but reacts later, so you may see Amazon's home screen briefly.
5. Recommended, to stop Fire OS closing it to save power: open Home Redirect and select **Kept running > Fix**. If Fire OS doesn't offer that screen, use:
   ```
   adb shell dumpsys deviceidle whitelist +app.homeredirect.tv
   ```
6. Open **Home Redirect** from your apps, choose your launcher, and press Home.

The settings screen shows a tick or cross for each step, with the command to fix anything missing.

## What you'll see

Pressing Home shows a short black screen, then your launcher. That black moment is Fire OS switching screens. It happens before any app is told Home was pressed, so it can't be removed without root. After heavy apps it can take a second or two, which is when the optional spinner appears.

## Privacy

- **READ_LOGS:** used only to spot the single line Fire OS writes when the home screen is opened. Nothing is stored or sent anywhere; the app has no internet permission.
- **Accessibility:** used only to see which app is on screen and to draw the black cover. It does not read screen content or key presses.

## Troubleshooting

- **Home still goes to Amazon:** open Home Redirect and check every setup item has a tick.
- **It stopped working after a while:** Fire OS sometimes switches accessibility services off, for example after an update. Run step 2 again. A computer or home server can re-run it on a schedule.
- **Logs:** `adb logcat -s HomeRedirect` shows what the redirect is doing.

## Compatibility

Developed and tested on a Fire TV Stick 4K Max (2nd gen, Fire OS 8). It should work on other Fire OS 7/8 devices; reports are welcome. Amazon may change Fire OS in ways that break this approach.

## Building

No Gradle needed:
```
ANDROID_JAR=/path/to/android-30/android.jar ./build.sh
```
Requires `aapt`, a JDK (11+), `dx`, `zipalign`, `apksigner` and `keytool`. On Ubuntu: `apt install aapt dalvik-exchange zipalign apksigner openjdk-17-jdk`.

## Credits

Thanks to [Glass Dock](https://github.com/leolion3/GlassDock), whose documentation showed that an accessibility service can stand in for the Home button on Fire OS. Home Redirect is a separate implementation and contains no Glass Dock code.

Not affiliated with or endorsed by Amazon. Fire TV is a trademark of Amazon.com, Inc.

## Licence

MIT. See [LICENSE](LICENSE).
