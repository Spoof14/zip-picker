#!/bin/bash
# Makes the packaged app look old, lets it update itself from a local copy of a release, and checks
# that the new version replaced it and answers. Usage: update-test.sh PROGRAM (path inside ZipPicker)
set -euo pipefail
program=$1
work=$(mktemp -d)
native() { if command -v cygpath > /dev/null; then cygpath -m "$1"; else echo "$1"; fi; }
new=$(grep -rhoE 'app-version=[0-9.]+' ZipPicker --include=ZipPicker.cfg | cut -d= -f2)

mkdir "$work/release" "$work/installed" "$work/out"
python -c "import shutil,sys; shutil.make_archive(sys.argv[1], 'zip', '.', 'ZipPicker')" "$(native "$work/release/zip-picker-windows")"
cp -r ZipPicker "$work/installed/"
echo mine > "$work/installed/ZipPicker/my-file.txt"
cfg=$(find "$work/installed" -name ZipPicker.cfg)
sed -i "s/app-version=$new/app-version=0.0.1/" "$cfg"
hash=$(sha256sum "$work/release/zip-picker-windows.zip" | cut -d' ' -f1)
echo "{\"tag_name\":\"v$new\",\"assets\":[{\"name\":\"zip-picker-windows.zip\",\"digest\":\"sha256:$hash\",\"browser_download_url\":\"http://127.0.0.1:9100/zip-picker-windows.zip\"}]}" > "$work/release/latest.json"
python .github/range-server.py "$(native "$work/release")" 9100 &
server=$!

"$work/installed/ZipPicker/$program" --no-browser --releases=http://127.0.0.1:9100/latest.json "$(native "$work/out")" > "$work/app.log" 2>&1 &
stop() {
  cat "$work/app.log"
  kill $server || true
  if command -v taskkill > /dev/null; then taskkill //F //IM ZipPicker.exe > /dev/null || true; else pkill -f "$work/installed" || true; fi
}
trap stop EXIT
url=http://127.0.0.1:8765
token() { curl -sf $url | grep -o '"X-Token":"[^"]*' | cut -d'"' -f4; }
for i in $(seq 30); do before=$(token) && break; sleep 1; done
api() { curl -sS --fail-with-body -H "X-Token: $before" -d '{}' "$url/api/$1"; }
api update; echo
api install; echo
after=$before
for i in $(seq 90); do
  after=$(token || true)
  [ -n "$after" ] && [ "$after" != "$before" ] && break
  sleep 1
done
[ -n "$after" ] && [ "$after" != "$before" ]
grep -q "app-version=$new" "$cfg"
[ "$(cat "$work/installed/ZipPicker/my-file.txt")" = mine ]
sleep 5
[ -z "$(find "$work/installed" -name '*.old')" ]
echo "Updated from 0.0.1 to $new and restarted."
