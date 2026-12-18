# Casper — Pulsar Speedo Bridge

An open-source, 100% offline native Android BLE bridge for Bajaj Pulsar / Dominar smart digital instrument clusters (tested on Pulsar NS400Z / `PULSAR5318`).

## Features

- **Google Maps Turn-by-Turn Navigation:** Reads active Google Maps navigation notifications and streams maneuver icons (turns, slight/sharp, forks, ramps, U-turns, roundabouts with exit numbers, destination reached), next/remaining distances, blinking alerts (`< 100 m`), and ETA to the cluster.
- **Music Metadata & Bike Controls:** Syncs active media session track/artist/album/duration and responds to bike handlebar buttons for play, pause, next, previous, stop, and volume.
- **Calls & Alerts:** Displays caller ID, active/incoming call state, automatic missed-call packets, SMS/WhatsApp alerts, phone battery, and signal strength; supports answering/ending calls from bike controls.
- **Reliable Background Bridge:** Runs inside a foreground service (`connectedDevice`) with saved bike persistence and instant reconnect when Bluetooth turns on.
- **Privacy First:** Zero `INTERNET` permission, zero third-party SDKs, zero analytics.

## Installing on Your Phone (GitHub Release APK)

1. Download `Casper-v1.0.0.apk` from GitHub Releases and install it (enable *Install unknown apps* if prompted).
2. Open **Casper** and complete the 3-step setup:
   - Grant **Phone permissions** (Bluetooth, Contacts, Calls, Phone State, Notifications).
   - Enable **Notification access** for **Casper**.
   - Ensure the **Bridge service** is running.
3. Turn your bike ignition on and tap **Scan for bike**, then tap **Pair** on your bike (e.g. `PULSAR5318`).
4. **Tip for OnePlus / Xiaomi / Samsung / Vivo phones:** Set Casper's battery usage to *Unrestricted* / *Allow background activity* in Android App Info so the system does not kill the bridge while your screen is locked.

## Building From Source

From `native-kotlin/`:

```sh
./gradlew test assembleRelease
```

- If `keystore.properties` (or `CASPER_KEYSTORE_PATH` / `CASPER_KEYSTORE_PASSWORD` / `CASPER_KEY_ALIAS` / `CASPER_KEY_PASSWORD`) is present, Gradle signs `app/build/outputs/apk/release/Casper-v1.0.0.apk`.
- Without a keystore file, Gradle produces a clean unsigned release APK (compatible with F-Droid reproducible/source builds, with `dependenciesInfo` disabled).

## Publishing on GitHub Releases & F-Droid / IzzyOnDroid

1. **Keep secrets private:** `casper-release.jks` and `keystore.properties` are gitignored—never commit them. Back up `casper-release.jks` safely so you can sign future updates with the same key.
2. **GitHub Releases:** Tag a release (`git tag v1.0.0`) and upload `app/build/outputs/apk/release/Casper-v1.0.0.apk` along with its SHA-256 checksum.
3. **IzzyOnDroid (fastest F-Droid-compatible repo):** Once your GitHub Release APK is live, you can request inclusion in the IzzyOnDroid repo (works directly with your signed GitHub Release APK + `fastlane/metadata/android/`).
4. **Official F-Droid:** Submit a merge request to `fdroiddata` pointing to the `native-kotlin` Gradle root (`subdir: native-kotlin`). This project already includes `LICENSE`, `fastlane/metadata/android/en-US/`, `dependenciesInfo { includeInApk = false }`, and zero proprietary dependencies.
