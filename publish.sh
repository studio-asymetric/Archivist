#!/usr/bin/env bash
# Tests, pushes, and publishes the app file people download. Needs a running virtual phone,
# the signing key and a signed-in `gh`. Usage: bash publish.sh
set -euo pipefail
cd "$(dirname "$0")"
export ANDROID_SERIAL=emulator-5554 # never a real phone: the tests uninstall the app
[ -z "$(git status --porcelain)" ] || { echo "Commit your changes first."; exit 1; }
[ "$(git branch --show-current)" = main ] || { echo "Publish from main."; exit 1; }
[ -f "$HOME/Archivist signing key/signing.properties" ] || { echo "The signing key is missing."; exit 1; }

./gradlew testDebugUnitTest connectedDebugAndroidTest assembleRelease -q
git push origin main

out=build/publish
rm -rf "$out" && mkdir -p "$out"
cp app/build/outputs/apk/release/app-release.apk "$out/archivist.apk"
# The GPL: whoever gets the app can get the code it was built from.
git archive --format=tar --prefix=archivist/ HEAD > "$out/source.tar"
tar -rf "$out/source.tar" --exclude=.git --transform 's,^,archivist/,' native/x265
python - "$out" <<'PY'
import sys, tarfile, zipfile
out = sys.argv[1]
with tarfile.open(out + "/source.tar") as tar, zipfile.ZipFile(out + "/archivist-source.zip", "w", zipfile.ZIP_DEFLATED) as z:
    for m in tar.getmembers():
        if m.isfile():
            z.writestr(m.name, tar.extractfile(m).read())
PY
version="0.1.$(git rev-list --count HEAD)"
# What is new, in the words of the commits since the last release.
git fetch -q --tags origin
last=$(gh release list --limit 1 --json tagName -q '.[0].tagName // ""')
news=$([ -n "$last" ] && git log --no-merges --format='- %s' "$last..HEAD" || echo "- First version")
gh release create "v$version" "$out/archivist.apk" "$out/archivist-source.zip" \
  --target "$(git rev-parse HEAD)" --title "Archivist $version" \
  --notes "$(printf '**To install, download archivist.apk** (the other files are the source code). Needs Android 11 or newer. Android will ask to scan the app: tap Scan, then Install.\n\nWhat is new:\n%s\n' "${NEWS:-$news}")"
echo "Published $version"
