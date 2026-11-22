# Stone Camera (Android)

Native Kotlin app for photographing gravestones. It replaces the `/sites/stone/app` PWA for field work.

- **GPS:** the phone's raw GPS (`GPS_PROVIDER`) runs at 1 Hz the whole time the camera screen is open, with satellite counts. The shutter needs a fix less than 5 s old. Each photo stores the latest fix plus the last 10 s of track, and the GPS is also written into the photo's EXIF data.
- **Photos:** full sensor resolution (CameraX, JPEG quality 95), saved to `DCIM/StoneCam` so they stay in the gallery even if the app is uninstalled.
- **Upload:** a WorkManager queue posts each photo to `{server}/api/stones/upload` whenever there is a network, retrying with backoff. A photo only counts as done when the receipt's `captureId` and `sha256` match the file.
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
