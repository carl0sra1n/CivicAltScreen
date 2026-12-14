#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."

HU="${HU_ADDR:-192.168.1.20:5555}"
MAC_IP="${MAC_IP:-$(ipconfig getifaddr en0 2>/dev/null || ipconfig getifaddr en1 2>/dev/null || true)}"
PORT="${HTTP_PORT:-8765}"

if [[ -z "$MAC_IP" ]]; then
    echo "Error: set MAC_IP to your host IP reachable from the HU." >&2
    exit 1
fi

echo "[1/5] Building native hook and Xposed APK..."
bash native/build.sh
bash xposed/build.sh

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"; kill "${SRV_PID:-0}" 2>/dev/null || true' EXIT
cp native/build/libcp_p2.so "$STAGE/"
cp xposed/build/coolui-s111.apk "$STAGE/"
cp scripts/jmcs_wrapper.sh "$STAGE/"
if [[ -f cp_info_override.bin ]]; then
    cp cp_info_override.bin "$STAGE/"
fi

python3 -m http.server "$PORT" --directory "$STAGE" >/dev/null 2>&1 &
SRV_PID=$!
sleep 1

echo "[2/5] Connecting ADB to $HU..."
adb disconnect "$HU" >/dev/null 2>&1 || true
adb connect "$HU"

echo "[3/5] Backing up stock jmcs on HU & downloading artifacts via HTTP..."
adb -s "$HU" shell "su -c '
if [ ! -f /data/local/tmp/jmcs.real ]; then
  cp /system/bin/jmcs /data/local/tmp/jmcs.real && chmod 755 /data/local/tmp/jmcs.real
fi
/system/xbin/busybox wget -T 5 -O /data/local/tmp/libcp_p2.so.new http://$MAC_IP:$PORT/libcp_p2.so
/system/xbin/busybox wget -T 5 -O /data/local/tmp/jmcs_p2_wrapper.sh http://$MAC_IP:$PORT/jmcs_wrapper.sh
/system/xbin/busybox wget -T 5 -O /data/local/tmp/coolui-s111.apk http://$MAC_IP:$PORT/coolui-s111.apk
mv /data/local/tmp/libcp_p2.so.new /data/local/tmp/libcp_p2.so
chmod 755 /data/local/tmp/libcp_p2.so /data/local/tmp/jmcs_p2_wrapper.sh
chmod 644 /data/local/tmp/coolui-s111.apk
'"

if [[ -f "$STAGE/cp_info_override.bin" ]]; then
    adb -s "$HU" shell "su -c '/system/xbin/busybox wget -T 5 -O /data/local/tmp/cp_info_override.bin http://$MAC_IP:$PORT/cp_info_override.bin && chmod 644 /data/local/tmp/cp_info_override.bin'"
fi

echo "[4/5] Installing Xposed module (cn.autohack.coolui)..."
adb -s "$HU" shell "pm install -r /data/local/tmp/coolui-s111.apk || (pm uninstall cn.autohack.coolui && pm install /data/local/tmp/coolui-s111.apk)"

echo "[5/5] Enabling jmcs bind-mount hook..."
bash scripts/enable_jmcs_hook.sh

echo ""
echo "Done! Note: reboot the HU once after installing/updating coolui-s111.apk so XposedBridge loads it,"
echo "then run ./scripts/enable_jmcs_hook.sh after the reboot."
