# Stone Camera (Android)

Native Kotlin app for photographing gravestones. It replaces the `/sites/stone/app` PWA for field work.

- **GPS:** the phone's raw GPS (`GPS_PROVIDER`) runs at 1 Hz the whole time the camera screen is open, with satellite counts. The shutter needs a fix less than 5 s old. Each photo stores the latest fix plus the last 10 s of track, and the GPS is also written into the photo's EXIF data.
- **Photos:** full sensor resolution (CameraX, JPEG quality 95), saved to `DCIM/StoneCam` so they stay in the gallery even if the app is uninstalled.
- **Upload:** a WorkManager queue posts each photo to `{server}/api/stones/upload` whenever there is a network, retrying with backoff. A photo only counts as done when the receipt's `captureId` and `sha256` match the file.
- **Screen:** the preview shows exactly the 4:3 frame that is saved. All controls sit in the bands above and below it: chips for GPS, cemetery and uploads at the top, then the last-shot thumbnail, shutter and counter at the bottom. Swipe up for uploads, server, account and GPS/receiver detail.
- **Cemetery:** a picker, defaulting to the nearest known cemetery within 600 m of the GPS fix (`Cemeteries.kt`). A by-hand pick wins for 30 minutes.
- **Remote shutter:** volume, camera, Enter, D-pad centre, media play/pause and headset keys all fire the shutter, debounced to 300 ms. Keys are logged under `StoneCamKeys`.
- **External GNSS (experimental):** reads NMEA over Bluetooth SPP from a paired receiver whose name contains "P-7" or "GNSS" (`ExternalGnss.kt`). Its fixes are preferred while fresh. It beeps and vibrates if the link drops, and chirps when it returns. The Columbus P-7 Pro connects but has sent no NMEA over SPP so far.
- **Grouping:** none in the field. Every photo gets its own provisional `stoneId`; which photos show the same stone is decided later on the server (Jev). The volume keys also work as the shutter.

## Pairing

On the phone's browser, sign in and open `https://<server>/stones/pair`, then tap **Open in Stone Camera**.
The link passes the server URL and a signed token (`App\Security\StoneAppToken`, no database row). To revoke
every paired phone, bump `StoneAppToken::VERSION`.

## Build and install

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Needs `local.properties` with `sdk.dir=$HOME/Library/Android/sdk` (Android SDK 35, from `brew install --cask android-commandlinetools`).

## Later

- Show whether a stone is already done (needs `GET /api/stones?near=lat,lon`)
- A map of what has been covered
- Picking the cemetery
- OCR via rusto after upload
