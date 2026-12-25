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
gh release create "v$version" "$out/archivist.apk" "$out/archivist-source.zip" \
  --target "$(git rev-parse HEAD)" --title "Archivist $version" \
  --notes "Download **archivist.apk** and open it on an Android 11+ phone. Source: archivist-source.zip."
echo "Published $version"
