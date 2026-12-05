# Home Redirect

Make the Home button on a Fire TV open **your** launcher (Monet, Projectivy, FLauncher, or any other) instead of Amazon's home screen. No root needed.

Fire OS ignores the "default home app" setting, so a third-party launcher normally only shows when you open it yourself. Home Redirect watches for Amazon's home screen coming up and sends you straight to your launcher instead, behind a black screen (with an optional loading animation) so you don't see the Amazon home flash past.

## Get it

> **Downloader code: `7857609`**
>
> On your Fire TV, open the **Downloader** app and enter **7857609** to install the latest version. Or download `home-redirect.apk` from [Releases](../../releases).
>
> After installing, it needs switching on once from a computer: see [Setup](#setup).

## Features

- Works with any launcher. Install the launchers you want (you can have several), then choose in Home Redirect which one the Home button opens. You can switch between them at any time. Home Redirect doesn't download or include any launchers.
- Only the Home button is redirected. Fire TV Settings (from your launcher or the remote's Settings button) and the quick menu (hold Home) work as normal.
- Fast: with log access granted (see setup), it reacts the instant Home is pressed, before Amazon's home screen is drawn.
- Leaves Fire TV Settings alone. Settings lives inside Amazon's launcher, but only Amazon's actual home screen triggers a redirect.
- Handles slow-closing apps (video players, YouTube clients) without flashing the app you just left.
- Optional loading animation on the black screen: the app logo, a plain spinner, or nothing.
- Ignores remote presses during the black screen, so pressing OK can't open something on the hidden Amazon home.
- Covers Back-to-home and waking from sleep, not just the Home button.
- Repairs itself: once Auto-repair is set up, opening the app switches the redirect back on if Android turned it off.
- Unlocks your launcher's extra features: launchers like Monet use their own accessibility service for things like an app switcher or a dock, which Fire TV hides. Home Redirect can switch it on for you (and keep it on with Auto-repair).
- Updates itself: when a new version is out, a small card appears in the corner after you press Home, never during a video. Press ⏯ to download and install it, or ↩ to dismiss it for a day. You can also update from the settings screen, or switch update checks off.
- Small (about 50 KB), no tracking, no extra libraries.

## Setup

Setup has two parts: installing the app, then switching it on. The second part needs a computer once, using ADB (Android Debug Bridge), because Fire OS hides the setting it needs. It takes about five minutes.

### 1. Install your launcher and Home Redirect

**If you already use Downloader:** open **Downloader** on your Fire TV and enter code **7857609**. It always gets the latest version. You've already unlocked Developer options, so you can skip step 1 of [First time using ADB](#first-time-using-adb).

**If you don't:** follow [First time using ADB](#first-time-using-adb) first. Then download `home-redirect.apk` from [Releases](../../releases) and run this from the folder you saved it in:
```
adb install home-redirect.apk
```

### 2. Switch it on (from a computer, once)

Replace `YOUR-FIRE-TV-IP` with your Fire TV's IP address (for example `192.168.1.50`). New to ADB? See [First time using ADB](#first-time-using-adb).

1. **Connect to your Fire TV:**
   ```
   adb connect YOUR-FIRE-TV-IP:5555
   ```

2. **Run the setup command.** It asks Home Redirect for its setup steps and runs them:
   ```
   adb shell "content read --uri content://app.homeredirect.tv/setup | sh"
   ```
   It prints *Done. Now open Home Redirect on your TV.*

3. **Open Home Redirect** on your Fire TV. It switches the redirect on by itself and every setup item shows a tick. Choose your launcher and press Home.

If anything is ever missing, Home Redirect shows a **Set up with a computer** row with the same two commands, already filled in with your Fire TV's IP address.

<details>
<summary>What the setup command does</summary>

It runs these, which you can also run yourself one at a time (add `adb shell` in front):

- `pm grant app.homeredirect.tv android.permission.WRITE_SECURE_SETTINGS`: **Auto-repair.** Lets Home Redirect switch its redirect service on by itself: now, and again whenever Android turns it off (after a force-close, a restart or an update). Fire OS hides third-party accessibility services from its menus, so this is how the redirect gets switched on. Any other services you have on, such as your launcher's, are left alone.
- `pm grant app.homeredirect.tv android.permission.READ_LOGS`: **Fast Home detection.** Lets it react the instant Home is pressed, before Amazon's home screen is drawn. Without it the redirect still works, but you may see Amazon's home briefly.
- `appops set app.homeredirect.tv SYSTEM_ALERT_WINDOW allow`: **Open in background.** Lets it open your launcher while another app is on screen.
- `dumpsys deviceidle whitelist +app.homeredirect.tv`: **Keep running.** Stops Fire OS closing it to save power.
- `am force-stop app.homeredirect.tv`: closes Home Redirect so the new permissions take effect when you open it.

Or all in one go, without the short command:
```
adb shell "pm grant app.homeredirect.tv android.permission.WRITE_SECURE_SETTINGS; pm grant app.homeredirect.tv android.permission.READ_LOGS; appops set app.homeredirect.tv SYSTEM_ALERT_WINDOW allow; dumpsys deviceidle whitelist +app.homeredirect.tv; am force-stop app.homeredirect.tv"
```

If you'd rather not grant Auto-repair, switch the redirect on directly instead (this replaces any other accessibility services you have on):
```
adb shell settings put secure enabled_accessibility_services app.homeredirect.tv/app.homeredirect.tv.RedirectService
```

```
adb shell settings put secure accessibility_enabled 1
```
</details>

**Optional: install updates.** To let Home Redirect install its own updates, select **Install updates** under Setup, then **Fix**, and press Select on **Install unknown apps**. Home Redirect is already highlighted in the list, so press Select again to switch it on. You can also do it yourself at Settings > My Fire TV > Developer options > Install unknown apps > Home Redirect. You still confirm each update on the Fire TV's install screen.

**Optional: your launcher's extra features.** If your launcher has its own accessibility service (Monet, for example, uses one for its app switcher and dock), Home Redirect shows a **<launcher> features** switch. With Auto-repair set up, switch it on there and it stays on. Without Auto-repair, selecting it shows the ADB commands to run, already filled in so your other services stay on. Some launchers' services also bring the launcher back by themselves, so switching **Redirect Home button** off pauses the launcher's features too. You can switch them back on in their own row, and they come back on when you turn the redirect on again.

The settings screen ticks off each item once it's done. Until then, **Set up with a computer** shows the two commands and a **New to ADB?** button with the first-time steps below.

### First time using ADB

**On your Fire TV:**

1. Go to **Settings > My Fire TV > About** and select your device name (for example *Fire TV Stick 4K Max*) 7 times, until a message says you're now a developer. If **Developer options** already appears under My Fire TV (it will if you use Downloader), skip this.
2. Go back to **Settings > My Fire TV > Developer options** and turn on **ADB debugging**.
3. Go to **Settings > My Fire TV > About > Network** and note down the **IP address** (for example `192.168.1.50`). This is your `YOUR-FIRE-TV-IP`.

**On a Windows computer** (connected to the same Wi-Fi):

4. Right-click the **Start** button and choose **Terminal** (or **Windows PowerShell**).
5. Install ADB by typing this and pressing Enter:
   ```
   winget install Google.PlatformTools
   ```
   Then close the window and open it again, so Windows can find `adb`.
6. Connect to your Fire TV, with your IP address in place of `YOUR-FIRE-TV-IP`:
   ```
   adb connect YOUR-FIRE-TV-IP:5555
   ```
7. Your TV asks whether to allow debugging. Tick **Always allow from this computer** and select **OK**. If the first connect said it failed, run it again.
8. Carry on with the [Setup](#setup): install Home Redirect if you haven't yet, then switch it on.

On a Mac, install ADB with [Homebrew](https://brew.sh) (`brew install android-platform-tools`) and use the Terminal app. Everything else is the same.

Tip: the Fire TV's IP address can change after a router restart. If `adb connect` stops working, check it again (step 3 above).

## What you'll see

Pressing Home shows a short black screen, then your launcher. That black moment is Fire OS switching screens. It happens before any app is told Home was pressed, so it can't be removed without root. After heavy apps it can take a second or two, which is when the optional loading animation appears.

## Privacy

- **READ_LOGS:** used only to spot the single line Fire OS writes when the home screen is opened. Nothing is stored or sent anywhere.
- **Accessibility:** used to see which app is on screen and to draw the black cover. While the black screen is showing (a second or so), it also receives remote presses so it can ignore them; at all other times your presses go straight to your apps. It doesn't read what's on screen, except to highlight Home Redirect in Settings after you select **Fix** for Install updates. Nothing is recorded.
- **Internet:** used only to check GitHub for a new release (at most every few hours, and only after you press Home or open the settings) and to download it when you choose to update. Nothing about you or your Fire TV is sent. Switch **Check for updates** off to stop it.
- **Install apps:** used only to install Home Redirect's own updates, and only after you confirm on the Fire TV's install screen.
- **WRITE_SECURE_SETTINGS (Auto-repair):** used only to switch accessibility services on or off: Home Redirect's own, and your launcher's if you use the *features* switch. Other services you have on are left as they are.

## Troubleshooting

- **Home still goes to Amazon:** open Home Redirect and check every setup item has a tick.
- **It stopped working after a while, or after the app was force-closed:** Android switches the redirect off when the app is force-closed, and Fire OS sometimes does so after an update. Just open Home Redirect and Auto-repair switches it back on. If it doesn't, run the setup command again.
- **A launcher's first-time setup sends you to Settings > Applications:** some launchers (Projectivy, for example) ask for notification access, which Fire TV doesn't let apps grant. Press Back to carry on with the launcher's setup. To grant it anyway, find the launcher's listener with `adb shell cmd package query-services --components -a android.service.notification.NotificationListenerService` and switch it on with `adb shell cmd notification allow_listener <that line>`.
- **Home goes back to your launcher even with the redirect off:** your launcher's own service is bringing it back. Switching **Redirect Home button** off pauses it automatically; if you've switched **<launcher> features** back on, switch it off too.
- **The "Allow USB debugging?" prompt never appears:** some Fire OS versions stop showing it for new connections. Computers that were already allowed keep working. Turning **ADB debugging** off and on, or restarting the Fire TV, sometimes brings it back.
- **Updating to 1.9.0 from an older version:** older versions can't update themselves, so install 1.9.0 the same way you installed the first one. From then on, updates come to you.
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
