# WaveRetailer Player (Android)

A full-screen kiosk app for the WaveRetailer web player (default URL: https://waveretailer.com/player).

## Features
- Full screen with the status and navigation bars hidden; the screen stays on
- Opens on boot. Set it as the home app, or allow "display over other apps"
- Back button disabled; links stay inside the player
- Auto-retries every 15 s when offline and reloads as soon as the network returns
- Optional scheduled reload (15 min to 24 h)
- Rebuilds itself if the web page crashes, and reopens itself if the app crashes
- Video autoplay with no grey poster, plus full-screen video
- Camera access for audience insights, granted only to the player's own domain
- JavaScript bridge `window.WaveRetailerPlayer`: `getDeviceId()`, `getAppVersion()`, `getDeviceModel()`, `reload()`
- User agent ends with `WaveRetailerPlayer/<version>`, so the web player can detect the app
- Full lockdown with Android lock task mode when the player is set as device owner

## Hidden admin menu
Tap the **top-right corner 5 times within 3 seconds**, then enter the PIN (default **1234**, change it after you install).
The menu lets you change the URL, reload interval, orientation and PIN, allow start on boot, set the player as the home app, clear the player's data and open Android settings.

## Building
Every push to `main` builds the APK on GitHub Actions. Download it from **Releases**, or from the run's **Artifacts**.

To sign with your own release key so that updates install over older versions, add these repository secrets
(Settings → Secrets and variables → Actions): `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.

## Installing on a screen
1. Copy the APK to the screen on a USB stick, or download it in Chrome, then open it in Explorer and allow installs from unknown sources.
2. Open WaveRetailer Player. When Android asks for the camera, allow it.
3. Admin menu → **Set as home app** → choose WaveRetailer Player → Always.
4. Optional: admin menu → **Allow start on boot**.

### Optional: full lockdown (like Fully Kiosk's device owner mode)
This needs a freshly reset device with no Google account on it:
```
adb install WaveRetailer-Player.apk
adb shell dpm set-device-owner com.wavemedia.player/.AdminReceiver
```
To undo it, use the admin menu → Open Android settings, then factory reset the device, or remove device owner with adb.
