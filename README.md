# Zip Picker

An app for Android and Windows that downloads only the files you want from a ZIP on the web, without downloading the whole ZIP.

**[Download the latest APK](https://github.com/Spoof14/zip-picker/releases/latest/download/zip-picker.apk)** (Android 10 or newer)

**[Download for Windows](https://github.com/Spoof14/zip-picker/releases/latest/download/zip-picker-windows.zip)** (64-bit). Unzip it and run `ZipPicker.exe`: Zip Picker opens in your browser. Keep its black window open while you use it, and close that window to quit. The first time, Windows may warn about an unknown publisher.

1. Paste a direct link to a ZIP file and tap **Open**.
2. Tick files or folders, then tap **Download**.
3. Find them in `Download/ZipPicker`, or `Downloads\ZipPicker` on Windows.

Several files, and several parts of large files, download at once. Downloads continue in the background, reconnect after network trouble, and pick up where they left off if you stop them. Each file is checked against the ZIP's checksum. Files you already have are skipped.

**Check** compares files you already have with the sizes and checksums in the ZIP, without downloading them again. It checks the files you ticked, or all that are there if none are ticked. Damaged and missing files are then ticked, so that **Download** gets them again.

Unfinished files end in `.part`. Keep them to continue later, or delete them if you don't want the file any more.

Under **Settings** you can choose the folder, the number of connections, whether to keep the ZIP's folders, and (on Android) whether to wait for Wi-Fi. The number of connections and the Wi-Fi setting can also be changed during a download. On Android the folder is always inside `Download`.

If the app is closed during a download, it offers to continue next time. On Android you can also share a link from your browser to Zip Picker.

The app asks GitHub for the newest version when it starts, and can install it for you. After an update it carries on with what you had open or were downloading.

## Limits

- The server must support partial downloads (HTTP range requests).
- RAR, 7z, password-protected ZIPs, and compression other than Deflate aren't supported.
- Versions up to 1.0.3 were signed with temporary keys. Uninstall them once before installing a newer version. Your downloaded files stay.

## Development

Every push to `main` is tested. If the app itself changed, it's then published as a release by [GitHub Actions](.github/workflows/build.yml).

Releases are signed with the key in the `SIGNING_KEY` repository secret (a base64 PKCS12 keystore). Without it, builds are tested but not released.

- `./gradlew testDebugUnitTest` tests the download code.
- `./gradlew -p desktop run` starts the desktop app, which shares its code and page with the Android app.
- `./gradlew connectedDebugAndroidTest` tests the app on a device or emulator.
