#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
sdk="${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}"
tools="${ANDROID_BUILD_TOOLS:-$sdk/build-tools/36.0.0}"
platform="${ANDROID_PLATFORM_JAR:-$sdk/platforms/android-36/android.jar}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/api" "$work/classes" "$work/dex" "$work/uidex" build

javac --release 8 -d "$work/api" api/de/robv/android/xposed/*.java \
    api/de/robv/android/xposed/callbacks/*.java
javac --release 8 -classpath "$platform:$work/api" -d "$work/classes" src/dev/autohack/cluster111/*.java

# 1. Build hot-reloadable UI jar (OverlayRenderer only)
"$tools/d8" --min-api 17 --lib "$platform" --classpath "$work/classes" \
    --output "$work/uidex" "$work/classes/dev/autohack/cluster111/OverlayRenderer"*.class
rm -f build/cluster_ui.jar
(cd "$work/uidex" && zip -q "$OLDPWD/build/cluster_ui.jar" classes.dex || zip -q - "$work/uidex/classes.dex" > /dev/null)
python3 - "$work/uidex/classes.dex" "assets/carplay_logo.png" "build/cluster_ui.jar" << 'EOF'
import sys, zipfile
with zipfile.ZipFile(sys.argv[3], "w", compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write(sys.argv[1], "classes.dex")
    zf.write(sys.argv[2], "carplay_logo.png")
EOF

# 2. Build host Xposed APK (excluding OverlayRenderer so DexClassLoader owns it)
rm -f "$work/classes/dev/autohack/cluster111/OverlayRenderer"*.class
"$tools/d8" --min-api 17 --lib "$platform" --classpath "$work/api" \
    --output "$work/dex" "$work/classes/dev/autohack/cluster111/"*.class
"$tools/aapt2" link -I "$platform" --manifest AndroidManifest.xml -A assets -o "$work/unsigned.apk"
(cd "$work/dex" && zip -q "$work/unsigned.apk" classes.dex)
"$tools/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
if [[ ! -f build/debug.keystore ]]; then
    keytool -genkeypair -keystore build/debug.keystore -storepass android -keypass android \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug"
fi

"$tools/apksigner" sign --min-sdk-version 17 --ks build/debug.keystore \
    --ks-pass pass:android --out build/coolui-s111.apk "$work/aligned.apk"
"$tools/apksigner" verify --min-sdk-version 17 build/coolui-s111.apk
ls -lh build/coolui-s111.apk build/cluster_ui.jar
