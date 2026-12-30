#!/bin/bash
# Starts the packaged app and downloads one file from a real https link that redirects.
set -euo pipefail
ZipPicker/ZipPicker.exe --no-browser "$(cygpath -w "$PWD/out")" > app.log 2>&1 &
trap 'cat app.log; taskkill //F //IM ZipPicker.exe > /dev/null || true' EXIT
url=http://127.0.0.1:8765
for i in $(seq 30); do curl -sf $url -o page.html && break; sleep 1; done
token=$(grep -o '"X-Token":"[^"]*' page.html | cut -d'"' -f4)
api() { curl -sS --fail-with-body -H "X-Token: $token" -d "$2" "$url/api/$1"; }
# An APK is a ZIP file too.
zip=https://github.com/Spoof14/zip-picker/releases/download/v1.0.3/zip-picker.apk
api open "{\"url\":\"$zip\"}" | tee list.json; echo
id=$(jq '[.files[].name] | index("AndroidManifest.xml")' list.json)
api download "{\"ids\":[$id],\"connections\":4}"; echo
for i in $(seq 30); do
  api status '{}' > status.json
  [ "$(jq .running status.json)" = false ] && break
  sleep 1
done
cat status.json; echo
[ "$(jq .done status.json)" = 1 ]
test -s out/AndroidManifest.xml
# Uses the torrent library, which has to be in the package.
api open "{\"url\":\"\",\"torrent\":\"$(base64 -w0 app/src/sharedTest/resources/v1.torrent)\"}" > torrent.json
[ "$(jq '.files | length' torrent.json)" = 5 ]
