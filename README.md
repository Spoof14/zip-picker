# Zip Picker

An Android app that downloads only the files you want from a ZIP on the web, without downloading the whole ZIP.

**[Download the latest APK](https://github.com/Spoof14/zip-picker/releases/latest/download/zip-picker.apk)** (Android 10 or newer)

1. Paste a direct link to a ZIP file and tap **Open**.
2. Tick files or folders, then tap **Download**.
3. Find them in `Download/ZipPicker`.

Several files, and several parts of large files, download at once. Downloads continue in the background, reconnect after network trouble, and pick up where they left off if you stop them. Each file is checked against the ZIP's checksum. Files you already have are skipped.

Unfinished files end in `.part`. Keep them to continue later, or delete them if you don't want the file any more.

## Limits

- The server must support partial downloads (HTTP range requests).
- RAR, 7z, password-protected ZIPs, and compression other than Deflate aren't supported.
- Versions up to 1.0.3 were signed with temporary keys. Uninstall them once before installing a newer version. Your downloaded files stay.

## Development

Every push to `main` is tested, then published as a release by [GitHub Actions](.github/workflows/build.yml).

Releases are signed with the key in the `SIGNING_KEY` repository secret (a base64 PKCS12 keystore). Without it, builds are tested but not released.

- `./gradlew testDebugUnitTest` tests the download code.
- `./gradlew connectedDebugAndroidTest` tests the app on a device or emulator.
