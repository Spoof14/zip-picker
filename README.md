# Zip Picker

An app for Android and Windows that downloads only the files you want from a ZIP or RAR on the web or a torrent, without downloading all of it.

**[Download the latest APK](https://github.com/Spoof14/zip-picker/releases/latest/download/zip-picker.apk)** (made for Android 14 or newer; it also installs on Android 10 to 13, but isn't tested there)

**[Download for Windows](https://github.com/Spoof14/zip-picker/releases/latest/download/zip-picker-windows.zip)** (64-bit). Unzip it and run `ZipPicker.exe`: Zip Picker opens in your browser. Keep its black window open while you use it, and close that window to quit. The first time, Windows may warn about an unknown publisher.

1. Paste a direct link to a ZIP or RAR file, a magnet link, or a link to a `.torrent` file, and tap **Open**. You can also open a `.torrent` file.
2. Tick files or folders, then tap **Download**.
3. Find them in `Download/ZipPicker`, or `Downloads\ZipPicker` on Windows.

Several files, and several parts of large files, download at once. Downloads continue in the background, reconnect after network trouble, and pick up where they left off if you stop them. Each file is checked against the ZIP's checksum. Files you already have are skipped.

**Check** compares files you already have with the sizes and checksums in the ZIP, without downloading them again. It checks the files you ticked, or all that are there if none are ticked. Damaged and missing files are then ticked, so that **Download** gets them again.

Unfinished files end in `.part`. Keep them to continue later, or delete them if you don't want the file any more.

Under **Settings** you can choose the folder, the number of connections, whether to keep folders, and (on Android) whether to wait for Wi-Fi. The number of connections and the Wi-Fi setting can also be changed during a download. On Android the folder is always inside `Download`.

If the app is closed during a download, it offers to continue next time. On Android you can also share a link from your browser to Zip Picker.

The app asks GitHub for the newest version when it starts, and can install it for you. After an update it carries on with what you had open or were downloading.

## Torrents

The app doesn't upload your files to others, unless you turn on **Share torrents while downloading** in Settings. Then it does until your files are complete. Others can see your IP address during a download either way, as with any torrent app. Some people's programs send less to those who don't share, so downloads can be slower. The app doesn't open ports in your router. On Windows, the firewall may ask about access: downloads also work if you decline, but can be slower.

Files next to each other in a torrent share some data. What belongs to files you didn't choose is kept in a small hidden file that ends in `.parts`, which **Check** needs. You can delete it when you're done.

## RARs

Open a direct link to a RAR. **Download everything** starts right away and saves all files in it. **See files inside** lets you choose, and is also next to each RAR in a torrent. Files are saved as normal files: the RAR itself isn't, and there is nothing to unpack.

RARs that are split over several files (`.part1.rar` or `.r00`) work too. In a torrent, open the first part. On the web, open the link to any part, or to the `.rar` if the others end in `.r00` and so on: the app looks for the other parts at the links they would have. If it doesn't find them, paste the links to all parts at once.

- Only the parts of the RAR that your files need are downloaded. Many RARs are *solid*, which means packed as one block. Then everything before a file is needed as well, and the app says so.
- Listing the files takes one request to the server, or one piece of the torrent, for almost every file, so it can take a while. They show up as they are found. You can stop at any time and choose from those, and **Find the rest** later.
- During a download, the needed parts are in a folder that ends in `.part`. The app deletes it when your files are done. From the web, parts are also deleted as they are used, so you need little more space than the files themselves. If there isn't enough to keep the parts of a whole file, or of a whole solid RAR, stopping means that it starts over, and the app says so. In a torrent you need room for both.
- RARs with a password don't work. Some need more memory for unpacking than a phone or tablet allows, and their files are then shown as not supported.

## Limits

- The server must support partial downloads (HTTP range requests).
- 7z, password-protected ZIPs, and compression other than Deflate aren't supported.
- Versions up to 1.0.3 were signed with temporary keys. Uninstall them once before installing a newer version. Your downloaded files stay.

## Development

Every push to `main` is tested. If the app itself changed, and the commit message doesn't say `[no release]`, it's then published as a release by [GitHub Actions](.github/workflows/build.yml).

Releases are signed with the key in the `SIGNING_KEY` repository secret (a base64 PKCS12 keystore). Without it, builds are tested but not released.

- `./gradlew testDebugUnitTest` tests the download code.
- `./gradlew -p desktop run` starts the desktop app, which shares its code and page with the Android app.
- `./gradlew connectedDebugAndroidTest` tests the app on a device or emulator.

## Licenses

Torrent support uses [libtorrent4j](https://github.com/aldenml/libtorrent4j) and [libtorrent](https://libtorrent.org). RAR support uses [junrar](https://github.com/junrar/junrar), which may not be used to develop a RAR (WinRAR) compatible archiver, and [SLF4J](https://www.slf4j.org). Their licenses are in [licenses.txt](app/src/main/assets/licenses.txt), which is part of the app.
