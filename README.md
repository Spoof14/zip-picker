# Zip Picker

An Android app that downloads only the files you want from a ZIP on the web, without downloading the whole ZIP.

**[Download the latest APK](https://github.com/Spoof14/zip-picker/releases/latest/download/zip-picker.apk)** (Android 10 or newer)

1. Paste a direct link to a ZIP file and tap **Open**.
2. Tick files or folders, then tap **Download**.
3. Find them in `Download/ZipPicker`.

Downloads continue in the background and reconnect after network trouble. Each file is checked against the ZIP's checksum. Files you already have are skipped.

## Limits

- The server must support partial downloads (HTTP range requests).
- RAR, 7z, password-protected ZIPs, and compression other than Deflate aren't supported.
- Each build is signed with a new key, so uninstall the old version before installing a new one. Your downloaded files stay.

## Development

Every push to `main` is tested, then published as a release by [GitHub Actions](.github/workflows/build.yml).

- `./gradlew testDebugUnitTest` tests the download code.
- `./gradlew connectedDebugAndroidTest` tests the app on a device or emulator.
