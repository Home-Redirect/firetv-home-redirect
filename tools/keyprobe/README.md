# Home key probe (test tool)

A tiny separate app that answers one question: **on this Fire TV, does the remote's Home
button reach an accessibility service's `onKeyEvent`?** If it does, Home Redirect could catch
Home directly instead of watching the log and covering the Amazon home.

It is not part of Home Redirect and isn't released. It has its own package name
(`app.homeredirect.keyprobe`) and its own throwaway signing key, so it installs next to
Home Redirect without changing it. It passes every press on unchanged.

Unlike Home Redirect (which turns key filtering on only while its black cover is up), the
probe has key filtering on all the time, so a Home press can't be missed by switching it on
too late.

## Build

```
ANDROID_JAR=/path/to/android.jar ./build.sh      # API 23 or newer
```

## Test

```
adb connect <stick-ip>:5555
adb install -r home-key-probe.apk

# Turn the probe on, keeping Home Redirect (and anything else) on:
adb shell 'settings put secure enabled_accessibility_services "$(settings get secure enabled_accessibility_services):app.homeredirect.keyprobe/app.homeredirect.keyprobe.ProbeService"'
adb shell settings put secure accessibility_enabled 1

adb logcat -c
# Now press some buttons on the real remote: Right, OK, Back, then Home a few times.
adb logcat -d -v time -s HomeKeyProbe
```

A "Home key probe is on" message appears on the TV when it starts. Each Home press that
reaches it shows "Home reached the probe" on screen and a `HOME REACHED onKeyEvent` log line.

- Right/OK/Back logged but **no** Home lines: Home never reaches accessibility on this
  stick (matches the old note "The Home key is not delivered to accessibility key filtering
  on Fire OS 8"). Idea is dead.
- Home lines appear: try the second test, which swallows Home:

```
adb shell am broadcast -p app.homeredirect.keyprobe -a app.homeredirect.keyprobe.EAT_HOME --ez on true
# press Home: does the Amazon home still open? Then switch it back off:
adb shell am broadcast -p app.homeredirect.keyprobe -a app.homeredirect.keyprobe.EAT_HOME --ez on false
```

Also worth trying `adb shell input keyevent KEYCODE_HOME` for comparison, but only the real
remote counts: an injected key can take a different path.

## Remove

```
adb uninstall app.homeredirect.keyprobe
```

Android drops it from the enabled services list on uninstall; Home Redirect stays on.
