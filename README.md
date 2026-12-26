# CivicAltScreen — Dual-Screen CarPlay (`Type110` + `Type111`)

Native dual-screen Apple CarPlay for the **2016 Honda Civic (`MY16ADA`)** head unit (Android 4.2.2, NVIDIA Tegra 3, stock `jmcs`), projecting **Apple Maps / Google Maps (`Type111`)** onto the OEM instrument cluster (`Display 1`) while keeping full **CarPlay (`Type110`) + touch** on the 7" center screen.

> **Not Honda Hack screen cast:** Map rendering comes directly from the iPhone over wired USB CarPlay (`Type111` H.264 stream) and is hardware-decoded on `Display 1` by Tegra 3 `MediaCodec`.

---

## Current Status & Known Limitations
**Experimental / Work in Progress** (tested on one 2016 Honda Civic `MY16ADA`, firmware `1.F186.69`):

- **Wired USB CarPlay only:** `Type111` second-screen streaming **does not work with wireless CarPlay dongles yet**. Tested wireless adapters (e.g. `AutoLink-5B28`) do not support/forward `altScreen` (`Type111`) and fall back to 1-screen mode.
- **What works today:** Live Apple Maps / Google Maps (`Type111`), Now Playing overlay + steering-wheel D-pad menu (`Vista`: `Mapa + Media` / `Solo Mapa` / `Solo Media`), cluster track-popup filtering without breaking volume UI, and boot mounting.
- **Stability caveats:** Long-drive reliability and edge cases across sleep/wake cycles, fast reconnects, and factory service restarts are still being tested; occasional manual reconnects or HU reboots may still be required.
- **Single firmware verified:** Offsets in `native/hook.c` are verified only for `1.F186.69`.

---

## How It Works
- **Native hook (`native/hook.c` → `libcp_p2.so`):** Preloaded into `jmcs` via a reversible `mount --bind` wrapper. Advertises `altScreen` (`Type111`), redirects the secondary video stream locally, decrypts it using `jmcs`'s own AirPlay AES-CTR routines, and forwards clean Annex-B H.264 frames over `@cp_s111`.
- **Cluster Xposed module (`xposed/` → `coolui-s111.apk` + `cluster_ui.jar`):** Hooks `externaldisplay` to hardware-decode the `Type111` stream on `Display 1` alongside the Now Playing overlay and steering-wheel menu.

---

## Prerequisites

### Head Unit
- 2016 Honda Civic `MY16ADA`, firmware **`1.F186.69`** (Android 4.2.2, API 17, Tegra 3).
- Root (`su`), ADB over Wi-Fi/USB, and **Honda Hack** (`XposedBridge` loads `cn.autohack.coolui`).
- **Other firmwares:** Pull `/system/bin/jmcs`, run `nm -n jmcs | grep -E "DeriveAESKeySHA512ForScreen|AES_CTR_"`, and update the 3 offsets in `native/hook.c`:
  - `OFF_DERIVE_SCREEN = 0x002822a0`
  - `OFF_AES_CTR_INIT  = 0x00286f3d`
  - `OFF_AES_CTR_UPD   = 0x00286f65`

### Host Machine (macOS / Linux)
- `adb`, **Android NDK**, **Android SDK** (`build-tools` + `android.jar`), and `python3`.

---

## Quick Setup

### 1. Back up your head unit
```sh
adb connect <HU_IP>:5555
adb pull /system/bin/jmcs jmcs.stock.bin
adb pull /data/app/cn.autohack.coolui-1.apk coolui.backup.apk
```

### 2. Build & initial deploy
```sh
chmod +x native/build.sh xposed/build.sh scripts/*.sh
HU_ADDR=<HU_IP>:5555 ./scripts/deploy.sh
```
1. **Reboot the HU** so Xposed loads `coolui-s111.apk`.
2. Re-enable the temporary `jmcs` bind mount:
   ```sh
   HU_ADDR=<HU_IP>:5555 ./scripts/enable_jmcs_hook.sh
   ```
3. Plug in your iPhone via USB once so the hook dumps `/data/local/tmp/cp_info_orig.bin`.

### 3. Generate `/info` override & redeploy
```sh
adb -s <HU_IP>:5555 shell "su -c 'chmod 644 /data/local/tmp/cp_info_orig.bin'"
adb -s <HU_IP>:5555 pull /data/local/tmp/cp_info_orig.bin cp_info_orig.bin
python3 scripts/gen_info_override.py --in cp_info_orig.bin --out cp_info_override.bin
HU_ADDR=<HU_IP>:5555 ./scripts/deploy.sh
```

### 4. Use it
Switch the Civic cluster to the navigation/compass page, plug in your iPhone via USB, and open Apple Maps or Google Maps in CarPlay.

---

## Debugging & Reversibility
- **Raw H.264 stream preview:**
  ```sh
  ffplay -probesize 1024 -analyzeduration 0 -fflags nobuffer -flags low_delay -f h264 tcp://<HU_IP>:50112
  ```
- **Logs:** `/data/local/tmp/cp_p2.log` (`jmcs` hook) and `/data/data/com.mitsubishielectric.ada.app.externaldisplay/files/cluster111.log` (cluster).
- **Revert to stock:**
  - Rebooting reverts `jmcs` unless you ran `./scripts/install_boot_persistence.sh`.
  - Revert immediately without rebooting: `HU_ADDR=<HU_IP>:5555 ./scripts/restore_stock.sh`
  - Remove the Xposed module: `adb uninstall cn.autohack.coolui` and reboot (or reinstall your backup APK).

---

## Credits
- Inspired by [`bmreyes25/ClarityLink`](https://github.com/bmreyes25/ClarityLink) (`37c43aff`) and [`trung791997/openpilot` (`honda-hu-dash-map` / `aaroad`)](https://github.com/trung791997/openpilot/tree/honda-hu-dash-map/tools/head_unit).
