# Home Redirect

Make the Home button on a Fire TV open **your** launcher (Monet, Projectivy, FLauncher, or any other) instead of Amazon's home screen. No root or computer needed.

[![Latest release](https://img.shields.io/github/v/release/Home-Redirect/firetv-home-redirect?label=latest%20release)](https://github.com/Home-Redirect/firetv-home-redirect/releases/latest) [![Support on Ko-fi](https://img.shields.io/badge/Ko--fi-support%20the%20project-555555?labelColor=FF5E5B&logo=ko-fi&logoColor=white)](https://ko-fi.com/homeredirect)

**[Download the latest APK](https://github.com/Home-Redirect/firetv-home-redirect/releases/latest/download/home-redirect.apk)** · [What's new](https://github.com/Home-Redirect/firetv-home-redirect/releases/latest) · On your Fire TV: Downloader code **7857609**

Fire OS ignores the "default home app" setting, so a third-party launcher normally only shows when you open it yourself. Home Redirect catches the Home button before Fire TV sees it and opens your launcher straight away ([Instant Home](#instant-home)). If you can't use Instant Home, or for anything it doesn't catch, Home Redirect covers Amazon's home with a short black screen and sends you to your launcher.

## Quick setup

A few minutes, once, with just the remote. No computer needed.

1. **Turn on ADB debugging.** On your Fire TV, go to **Settings > My Fire TV > Developer options** and turn on **ADB debugging**.
   No Developer options? Go to **Settings > My Fire TV > About**, select your device name 7 times, then go back.
2. **Install your launcher and Home Redirect.** For Home Redirect, open the **Downloader** app and enter code **`7857609`**.
3. **Open Home Redirect and select Set up on this TV**, then **Start**. Your TV asks two questions:
   - **Connection request:** press Down, then select **OK**. Home Redirect opens a private connection to the TV itself for a few seconds. None of your internet traffic goes through it.
   - **Allow USB debugging?:** tick **Always allow**, then select **OK** (not Back).
4. **Done.** Home Redirect restarts and switches itself on. If you have more than one launcher, pick one. Then press Home.

Leave ADB debugging on if you want [Instant Home](#instant-home): Home Redirect needs it whenever it starts the helper, such as after each TV restart or update. If you switch it off, the redirect keeps working, but Home works the usual way (with a short black screen).

If you use a VPN app on your Fire TV, it disconnects for those few seconds, then Home Redirect switches it back on (VPN apps that allow it reconnect by themselves; for others it opens the app so you can select Connect). If your VPN is set to **always-on**, setting up on the TV can't work (Home Redirect tells you), so use a computer or phone instead.

### Set up with a computer or phone instead

Do steps 1 and 2 above, then run two commands from a [computer](#using-a-computer) or [phone](#using-a-phone). Use your Fire TV's IP address (shown in Home Redirect, or under **Settings > My Fire TV > About > Network**):
```
adb connect YOUR-FIRE-TV-IP:5555
```
The first time, your TV asks to allow debugging: tick **Always allow** and select **OK**. Then:
```
adb shell "content read --uri content://app.homeredirect.tv/setup | sh"
```
Home Redirect then opens on your TV and switches itself on.

## Undoing or uninstalling

- **Quick undo:** hold **Back** on the remote for 10 seconds. Home Redirect lets go of the remote and switches the redirect off, so Home goes back to Amazon's home until you switch **Redirect Home button** on again in Home Redirect. This works even if you can't get into the app, as long as [Instant Home](#instant-home) is running.
- **Undo setup:** select **Undo setup** near the bottom of Home Redirect, then **Undo**. It takes back everything setup allowed, removes the Instant Home helper, switches off your launcher's features if you switched them on in Home Redirect, and clears your choices, as if you'd just installed it. Home goes back to Amazon's home. With an always-on VPN, or if you'd rather use a computer or phone, run this after `adb connect`:
  ```
  adb shell "content read --uri content://app.homeredirect.tv/undo | sh"
  ```
  ADB debugging stays on; switch it off in **Developer options** if you don't need it.
- **Remove it completely:** use **Undo setup** (above), uninstall Home Redirect (**Settings > Applications > Manage Installed Applications**), then restart the Fire TV. **Don't skip the restart:** it clears anything that's still running.

If you uninstall it with the redirect still on, the Instant Home helper notices within about 10 seconds and stops (from 2.2.0 on; before that, it passes Home on to Fire OS until the TV restarts). If you used **Turn off always-on** for your VPN, set it back with `adb shell settings put secure always_on_vpn_app <its package name>`, then restart.

## Features

- Works with any launcher. Install the launchers you want (you can have several), then choose in Home Redirect which one the Home button opens. You can switch between them at any time. Home Redirect doesn't download or include any launchers.
- Only the Home button is redirected. Fire TV Settings (from your launcher or the remote's Settings button) works as normal.
- **Instant Home**: catches Home before Fire TV sees it, so your launcher opens straight away with no black screen. See [Instant Home](#instant-home).
- **Switches the TV back to this box**: if the TV is showing another input when you press Home (a console, say), it switches to the Fire TV's input, by the same HDMI-CEC signal Amazon's own home screen sends. Fire TV itself sends it, so that one press goes through Fire TV with the short black screen instead of around it; the next press is instant again. See [Instant Home](#instant-home).
- Holding Home still opens Fire TV's quick menu.
- **Home sound** (off by default): plays the sound Amazon's home screen makes when you press Home, which is otherwise lost when Home goes to another launcher. It's played from Amazon's own app on your TV, or as Fire TV's standard click if that isn't there.
- **Report a problem:** shows your Fire TV model, Fire OS version, setup and Home Redirect's latest messages on one screen, so you can send a photo of it without needing a computer. Nothing is sent by itself, and it leaves out your TV's address and the names of your other apps.
- **Preset app buttons**: choose what the remote's **Live TV** button and four preset app buttons (Button 1 to 4) open: what's printed on the button, your launcher, the screensaver (Amazon's Ambient, straight away), Amazon's home (it stays open until you press Home), the Smart home card from Fire TV's quick menu, or any app, from a list with icons (the Appstore opens as itself, not through Amazon's home). Needs Instant Home. The numbers are positions, not apps: on the Fire TV Stick 4K Max remote they're Prime Video, Netflix, APPS and Amazon Music, and other remotes (such as the Fire TV Cube's) print different apps in the same four places.

  **Why only these buttons?** Home Redirect only handles buttons that Fire OS keeps from other apps. Fire OS deals with Home, Live TV and the preset app buttons itself, before any app sees them, so a launcher's own button remapper (such as Monet's) can't change them: pressing the button to remap it just opens its app. Those remappers are made for every Android TV box, so they don't say which buttons Fire TV holds back. For every other button, use your launcher's remapper.
- A backup for when you can't use Instant Home, and for anything it doesn't catch, such as pressing Back out of an app onto Amazon's home, waking from sleep, starting up after a restart or power cut, or pressing Home in the first few seconds before the helper has started: a short black screen covers Amazon's home while your launcher opens.
  - It reacts before Amazon's home screen is drawn.
  - The app you just left doesn't flash back up, even slow-closing ones (video players, YouTube clients).
  - While the black screen covers Amazon's home (a second or so), remote presses are ignored, so pressing OK can't open something on it.
- Repairs itself: opening the app switches the redirect back on if Android turned it off.
- Unlocks your launcher's extra features: launchers like Monet use their own accessibility service for things like an app switcher or a dock, which Fire TV hides. Home Redirect can switch it on for you and keep it on.
- Updates itself: when a new version is out, a small card appears in the corner after you press Home, never during a video. Press ⏯ to download and install it, or ↩ to dismiss it for a day. You can also check and update from the settings screen (**Updates** > **Check now**), or switch update checks off.
- Sets itself up on the TV: no computer needed (a computer or phone still works too).
- Small (about 225 KB), no tracking, no extra libraries.

## Setup in more detail

### Using a computer

**Windows:** right-click the **Start** button and choose **Terminal** (or **Windows PowerShell**). Install ADB by typing this and pressing Enter:
```
winget install Google.PlatformTools
```
Then close the window and open it again, so Windows can find `adb`, and run the two commands from [Set up with a computer or phone instead](#set-up-with-a-computer-or-phone-instead).

**Mac:** install ADB with [Homebrew](https://brew.sh) (`brew install android-platform-tools`), then use the Terminal app.

If the first `adb connect` says it failed, accept the prompt on the TV and run it again.

### Using a phone

Any phone app that can send ADB commands over Wi-Fi works, for example **Bugjaeger** on Android. Connect it to your Fire TV (tick **Always allow** on the TV), then in the app's shell or command screen enter:
```
content read --uri content://app.homeredirect.tv/setup | sh
```

### Without Downloader

Download `home-redirect.apk` from [Releases](../../releases) and, from the folder you saved it in, run `adb install home-redirect.apk` after `adb connect`.

### What the setup command does

<details>
<summary>The individual steps</summary>

It runs these, which you can also run yourself one at a time (add `adb shell` in front):

- `pm grant app.homeredirect.tv android.permission.WRITE_SECURE_SETTINGS`: **Auto-repair.** Lets Home Redirect switch its redirect service on by itself: now, and again whenever Android turns it off (after a force-close, a restart or an update). Fire OS hides third-party accessibility services from its menus, so this is how the redirect gets switched on. Any other services you have on, such as your launcher's, are left alone.
- `pm grant app.homeredirect.tv android.permission.READ_LOGS`: **Fast Home detection.** Lets it react the instant Home is pressed, before Amazon's home screen is drawn.
- `appops set app.homeredirect.tv SYSTEM_ALERT_WINDOW allow`: **Open in background.** Lets it open your launcher while another app is on screen.
- `dumpsys deviceidle whitelist +app.homeredirect.tv`: **Keep running.** Stops Fire OS closing it to save power.
- `appops set app.homeredirect.tv REQUEST_INSTALL_PACKAGES allow`: **Install updates.** Lets it install its own updates. You still confirm each one.
- `am force-stop app.homeredirect.tv`, then `am start -n app.homeredirect.tv/.SettingsActivity`: restarts Home Redirect so the new permissions take effect.

If you'd rather not grant Auto-repair, switch the redirect on directly instead (this replaces any other accessibility services you have on):
```
adb shell settings put secure enabled_accessibility_services app.homeredirect.tv/app.homeredirect.tv.RedirectService
```

```
adb shell settings put secure accessibility_enabled 1
```
</details>

### Your launcher's extra features

If your launcher has its own accessibility service (Monet, for example, uses one for its app switcher and dock), Home Redirect shows a **<launcher> features** switch. Switch it on there and it stays on. Some launchers' services also bring the launcher back by themselves, so switching **Redirect Home button** off pauses the launcher's features too. You can switch them back on in their own row, and they come back on when you turn the redirect on again.

### The settings screen

Until everything is set up, it shows **Set up on this TV** and a **Set up with a computer** row. The computer row shows the two commands, already filled in with your Fire TV's IP address, and a **New to ADB?** button with first-time help.

## What you'll see

Pressing Home opens your launcher straight away, with no black screen, once **instant Home** is running (below). Without it, Home shows a short black screen, then your launcher. That black moment is Fire OS switching screens; it happens before any app is told Home was pressed, so a normal app can't remove it. After heavy apps it can take a second or two.

## Instant Home

Instant Home is part of the redirect and on by default. Home Redirect runs a small helper on the TV that takes the remote's button presses before Fire TV does and passes every one on unchanged, except Home:

- **Press Home:** Home Redirect opens your launcher straight away. Fire TV never sees the press, so there's no black screen and no Amazon home.
- **Press Home while the TV is on another input** (a console, say), **or with your launcher already in front:** the press goes on to Fire TV, which makes the TV switch to the Fire TV's input (HDMI-CEC). Your launcher still opens, with the short black screen; the next press is instant again. A TV that tells the HDMI chain when you switch inputs also gets the press itself, whatever's on screen. So if Home didn't bring the TV over, press it once more.
- **Hold Home:** the press goes on to Fire TV, so the quick menu opens as before.

**Set up on this TV** starts it for you. If you set up with a computer, select **Instant Home** (it says **Set up**) in Home Redirect: it asks the same two questions as Set up on this TV, once. Only the TV's ADB can run the helper, so ADB debugging has to stay on.

The helper keeps running until the TV restarts; Home Redirect then starts it again by itself, usually within a few seconds of the TV starting. Until it's running, Home works the usual way (with the black screen), so you never land on Amazon's home. To use the redirect without it, switch **Instant Home** off: Home still opens your launcher, with the short black screen, and the preset app buttons do their normal thing. Switching either **Instant Home** or **Redirect Home button** off stops the helper (but see [with an always-on VPN](#instant-home-with-an-always-on-vpn)). If anything goes wrong with the helper, Fire TV gets the remote straight back.

If a VPN app is connected, it's disconnected for a moment each time the helper starts, and Home Redirect switches it back on.

### Instant Home with an always-on VPN

If a VPN app is set as **always-on**, Fire TV won't let Home Redirect start the helper by itself, and Home works the usual way. Select **Instant Home** in Home Redirect for two ways round it:

- **Keep always-on:** after each restart, start instant Home from a computer, phone or always-on server on the same network:
  ```
  adb connect YOUR-FIRE-TV-IP:5555
  adb shell "content read --uri content://app.homeredirect.tv/instant | sh"
  ```
  It does nothing if instant Home is already running, or if Instant Home or Redirect Home button is off. Your VPN stays connected.
- **Turn off always-on, and Home Redirect restarts your VPN for you** (only for VPN apps that let other apps switch them on; for others, Home Redirect only offers the first way): select **Turn off always-on**, then turn always-on off once from a computer and restart the TV:
  ```
  adb shell settings delete secure always_on_vpn_app
  ```
  After each restart, Home Redirect starts instant Home, then restarts your VPN (a few seconds after your home screen appears), and switches it back on whenever it's off. **Keep VPN on** in Home Redirect turns this off (the row only shows while always-on is off). To make your VPN always-on again: `adb shell settings put secure always_on_vpn_app <its package name>`, then restart.

Switching **Instant Home** or **Redirect Home button** off doesn't stop the helper while Home Redirect can't start it by itself: it pauses it instead. Home goes to Fire TV as usual, and when you switch it back on, instant Home is back straight away, with nothing to start again. To stop it fully, switch **Redirect Home button** off, select **Instant Home** (shown as **Paused**) and then **Stop instant Home**.

**Updates:** instant Home updates itself when Home Redirect updates (from 2.1.1 on), so you don't need to run the command again after an update. Updating from a version before that, run it once after installing; until then Home stays instant, but the Live TV and app buttons do their normal thing.

## Privacy

- **READ_LOGS:** used only to spot the single line Fire OS writes when the home screen is opened. Nothing is stored or sent anywhere.
- **Accessibility:** used to see which app is on screen and to draw the black cover. While the black screen is showing (a second or so), it also receives remote presses so it can ignore them. While the update card is showing, it uses ⏯ and ↩ to install or dismiss it and passes every other press on. At all other times your presses go straight to your apps. It doesn't read what's on screen, except to highlight Home Redirect in Settings after you select **Fix** for Install updates. Nothing is recorded.
- **Internet:** used only to check GitHub for a new release (at most every few hours, and only after you press Home or open the settings) and to download it when you choose to update. Nothing about you or your Fire TV is sent. Switch **Check for updates** off (under **Updates** in the settings) to stop it.
- **Install apps:** used only to install Home Redirect's own updates, and only after you confirm on the Fire TV's install screen.
- **VPN (Set up on this TV and instant Home only):** a private connection from Home Redirect to the TV itself, open for a few seconds while setup runs or while the instant Home helper starts (after the TV restarts, when you switch **Redirect Home button** on, after an update, or if the helper stopped), so the TV's ADB lets it in. It only reaches the TV: none of your internet traffic goes through it, and it closes straight afterwards. It isn't used at any other time.
- **Your own VPN app:** Home Redirect checks whether a VPN is connected and whether one is set as always-on. If one was connected when its brief connection opens, it asks the TV which app is allowed to run a VPN, so it can switch that app back on afterwards. With **Keep VPN on**, it also checks every couple of minutes and switches your VPN app on if it's off. It doesn't see or change anything inside your VPN app.
- **Instant Home helper (while Redirect Home button is on):** reads the remote's button presses so it can catch Home, and passes every other press straight on. It doesn't record or send anything. Over a connection inside the TV that only Home Redirect can use, it only tells Home Redirect when Home, Live TV or a preset app button is pressed, when Back has been held to let go of the remote, and whether it found the remote.
- **Starting with the TV:** Home Redirect starts by itself when the TV starts or after an update. It switches its accessibility service back on (Auto-repair), and your launcher's too if you use the *features* switch, and starts the instant Home helper if **Redirect Home button** is on. If you switched the redirect off, it stays off.
- **WRITE_SECURE_SETTINGS (Auto-repair):** used only to switch accessibility services on or off: Home Redirect's own, and your launcher's if you use the *features* switch. Other services you have on are left as they are.

## Troubleshooting

- **Home still goes to Amazon:** open Home Redirect and check that **Redirect Home button** is on, and that it doesn't show **Set up on this TV** (if it does, select it).
- **It stopped working after a while, or after the app was force-closed:** Android switches the redirect off when the app is force-closed, and Fire OS sometimes does so after an update. Just open Home Redirect and Auto-repair switches it back on. If it doesn't, run the setup command again.
- **Instant Home stopped working after a Fire OS update:** an update can undo part of the setup. In Home Redirect, select **Undo setup**, then **Set up on this TV** (or run the setup command again), and restart the Fire TV afterwards.
- **A launcher's first-time setup sends you to Settings > Applications:** some launchers (Projectivy, for example) ask for notification access, which Fire TV doesn't let apps grant. Press Back to carry on with the launcher's setup. To grant it anyway, find the launcher's listener with `adb shell cmd package query-services --components -a android.service.notification.NotificationListenerService` and switch it on with `adb shell cmd notification allow_listener <that line>`.
- **Home goes back to your launcher even with the redirect off:** your launcher's own service is bringing it back. Switching **Redirect Home button** off pauses it automatically; if you've switched **<launcher> features** back on, switch it off too.
- **The "Allow USB debugging?" prompt never appears:** some Fire OS versions stop showing it for new connections. Computers that were already allowed keep working. Turning **ADB debugging** off and on, or restarting the Fire TV, sometimes brings it back.
- **Set up on this TV says a VPN is always-on:** while another VPN app is set as always-on, Fire TV won't let Home Redirect make its brief connection. Use a computer or phone instead.
- **A computer connected over ADB drops out during Set up on this TV, or when the instant Home helper starts:** that's expected. Run `adb connect` again afterwards.
- **Instant Home stopped working, or the remote acts strangely:** hold Back for 10 seconds. The helper lets go of the remote straight away and **Redirect Home button** switches off (Home goes to Amazon's home until you switch it on again in Home Redirect). Other remapping apps (such as Stickman) can't share the remote with it: use one or the other.
- **Updates can't install:** if you set up with a version before 1.9.2, select **Install updates** in Home Redirect, then **Fix**, press Select on **Install unknown apps**, then Select on Home Redirect (already highlighted). Or run the setup command again.
- **Updating from a version before 1.9.0:** older versions can't update themselves, so install the new one the same way you installed the first. From then on, updates come to you.
- **Logs:** `adb logcat -d -s HomeRedirect` shows what the redirect has been doing. Home Redirect gives the TV's log more room (4 MB for the main log and 1 MB for the system log, unless they're already bigger), so a problem is still in it for a while afterwards (about 25 minutes on a 4K Max). The size goes back to normal when the TV restarts, until Home Redirect starts again.

## Compatibility

It should work on any Fire OS 7 or 8 device. Amazon may change Fire OS in ways that break this approach.

### Tested on

| Device | Fire OS | Instant Home | Source |
| --- | --- | --- | --- |
| Fire TV Stick 4K Max (2nd gen) | 8 | Works | Developer's own device |
| Fire TV Stick 4K Max (1st gen) | 7 | Works | User report |
| Fire TV Stick (3rd gen) | 7 | Works | User report |
| Fire TV Stick Lite | 7 | Works | User report |
| Fire TV Cube (3rd gen) | 7 | Works (2.0.2 and later) | User report ([#1](../../issues/1)) |
| Amazon Fire TV 4-Series (55") | 7 | Works | User report |

Launchers tested by the developer: Monet, Projectivy, FLauncher, Plume, ChillHub, Aura and LeanBackOnFire. Reported working by users: AT4K.

Tried it on another device? Let us know how it went, by [opening a GitHub issue](../../issues) or posting on Reddit.

## Building

No Gradle needed:
```
ANDROID_JAR=/path/to/android-30/android.jar ./build.sh
```
Requires `aapt`, a JDK (11+), `dx`, `zipalign`, `apksigner` and `keytool`. On Ubuntu: `apt install aapt dalvik-exchange zipalign apksigner openjdk-17-jdk`. The instant Home helper (`native/homekeyd.c`) also needs the Android NDK (`sdkmanager "ndk;27.3.13750724"`); `build.sh` finds it in the Android SDK folder, or set `NDK_BIN` to its `toolchains/llvm/prebuilt/<host>/bin` folder.

## Support the project

Home Redirect is free and always will be. If it's useful to you and you'd like to say thanks, you can leave a small tip (even £1/$1) on [Ko-fi](https://ko-fi.com/homeredirect). It's never expected, but always appreciated.

## Credits

Thanks to [Glass Dock](https://github.com/leolion3/GlassDock), whose documentation showed that an accessibility service can stand in for the Home button on Fire OS. Home Redirect is a separate implementation and contains no Glass Dock code.

Set up on this TV uses code from [Stickman](https://github.com/MohamedNofal/stickman) by Mohamed Nofal (MIT licence), by way of [Glass Pro Launcher](https://github.com/kennethlo321/glass-pro-launcher): a small VPN bridge that lets an app reach the Fire TV's own ADB. Stickman worked out how Fire OS blocks ADB connections from the TV itself, and how to get round it. Its licence is in [src/app/homeredirect/tv/adb/LICENSE-stickman.txt](src/app/homeredirect/tv/adb/LICENSE-stickman.txt).

The instant Home helper is based on Stickman's `remapd` (taking the remote below Fire OS, the virtual copy of the remote, waking the TV, telling a tap from a hold, and holding Back to let go), cut down to the Home and app buttons, and uses Stickman's rules for finding the remote (`native/remote_pick.h`, unchanged). Licence: [native/LICENSE-stickman.txt](native/LICENSE-stickman.txt).

Not affiliated with or endorsed by Amazon. Fire TV is a trademark of Amazon.com, Inc.

## Licence

MIT. See [LICENSE](LICENSE).
