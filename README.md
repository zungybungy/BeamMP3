# BeamMP3 (Android)

A simple, lightweight native Android MP3 player that plays local MP3 files on your phone and streams them directly to any **Chromecast**, **Google TV**, or **Nest speaker** on the same Wi-Fi network.

## Features

- **Local MP3 Library**: Automatically scans MP3 files on your phone (Android 8–15 compatible) with instant search by title, artist, or album.
- **Direct File Picker**: Open any MP3 directly via Android's file picker (works even without granting full storage permissions).
- **Chromecast Streaming**: Uses Google's Default Media Receiver (`CC1AD845`) — no custom Cast app registration required.
- **Embedded Local HTTP/1.1 Range Server**: Serves your phone's local MP3s (and embedded album art) to Chromecast over LAN Wi-Fi using a per-session random URL token and full HTTP `206 Partial Content` seeking support.
- **Seamless Cast Handoff & Playback Modes**: Connecting to Chromecast transfers playback at the current timestamp (preserving play/pause state), with Shuffle (including previous-track history), Repeat (`Off` / `All` / `One`), and phone hardware Volume Up/Down control for Chromecast volume.
- **Background Playback Service**: Keeps playback and the local HTTP streaming server alive with a media notification, `MediaSession` controls, partial wake lock while playing/buffering, and a high-performance Wi-Fi lock on Android 8–13.

## Option 1: Build the APK Automatically with GitHub Actions (No Android Studio Needed)

1. Push the contents of `BeamMP3/` to a new GitHub repository (make sure `settings.gradle.kts`, `app/`, and `.github/workflows/build-apk.yml` are at the repository root).
2. Open the **Actions** tab on GitHub and click the **Build Android APK** workflow run (or click **Run workflow**).
3. Wait ~2 minutes for the build and unit tests to finish.
4. Download the **BeamMP3-debug-apk** artifact, unzip `app-debug.apk`, copy it to your Android phone, and tap it to install (allow *"Install unknown apps"* when prompted).

> **Note on updating CI builds:** Each GitHub Actions run generates a fresh ephemeral debug signing key, so uninstall the previous CI debug APK before installing a newer one.

## Option 2: Build Locally in Android Studio

1. Open the `BeamMP3` folder in **Android Studio** (Jellyfish / Ladybug or newer).
2. Let Gradle sync (uses Gradle 8.7 + JDK 17).
3. Connect your phone via USB (with USB Debugging enabled) and press **Run**, or choose **Build → Build Bundle(s) / APK(s) → Build APK(s)**.

## How to Cast Local MP3s

1. Make sure your Android phone and Chromecast device are on the **same Wi-Fi network** (guest networks with AP/client isolation enabled will block Chromecast from reaching your phone).
2. Open **BeamMP3** and tap the **Cast icon** in the top-right toolbar.
3. Choose your Chromecast / Nest speaker, then tap any MP3 in your list to stream it.

## License

Licensed under the [MIT License](LICENSE).
