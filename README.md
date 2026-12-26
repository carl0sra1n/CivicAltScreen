# CivicAltScreen — Dual-Screen CarPlay (`Type110` + `Type111`)

Native dual-screen Apple CarPlay for the **2016 Honda Civic (MY16ADA)** head unit (Mitsubishi Andromeda / NVIDIA Tegra 3 / ARMv7 / Android 4.2.2 API 17 / stock `jmcs`), projecting **Apple Maps / Google Maps (`Type111`)** onto the OEM instrument cluster (`Display 1`, pages `0x3c`/`0x3d`) while keeping full **CarPlay (`Type110`) + touch** on the 7" center display.

> **Not Honda Hack screen cast:** All map rendering is offloaded from the iPhone over wired USB CarPlay (`Type111` H.264 stream) and hardware-decoded concurrently by Tegra 3 `MediaCodec`.

---

## Current Status & Known Limitations
**Experimental / Work in Progress** (tested on one 2016 Honda Civic `MY16ADA`, firmware `1.F186.69`):

- **Wired USB CarPlay only:** `Type111` second-screen streaming **does not work with wireless CarPlay dongles yet**. Tested wireless adapters (e.g. `AutoLink-5B28`) either do not support/forward `altScreen` (`Type111`) or drop back to 1-screen mode.
- **Cluster UI & Navigation:** Live Apple Maps / Google Maps (`Type111`), steering-wheel D-pad overlay menu (`Vista`: `Mapa + Media` / `Solo Mapa` / `Solo Media`), Now Playing overlay, and boot mounting work on `1.F186.69`.
- **Stability caveats:** Long-drive reliability and edge cases across sleep/wake cycles, fast reconnects, and factory service restarts are still being tested; occasional manual reconnects or HU reboots may still be required.
- **Single firmware verified:** Offsets in `native/hook.c` are verified only for `1.F186.69`. Other firmwares are untested.

---

## Verified Features
- **Stock `/system/bin/jmcs` untouched on disk:** Uses a reversible `mount --bind` wrapper + `LD_PRELOAD` (`libcp_p2.so`).
- **Dual-screen negotiation (`iOS 27.0.1` tested):**
  - Injects `enabledFeatures: ["altScreen", "viewAreas"]` into `SETUP` (`CSeq: 1`).
  - Overrides `GET /info` with `displays[0]` at **`800×480@60`** (`175×105 mm` for sharper UI scaling) and `displays[1]` (`584×192@60`, `initialURL: "maps:/car/instrumentcluster/map"`, `viewAreas` + `safeArea` `210,10,348,172`), while patching the 3 runtime `hidDevices` UUIDs (`Touch Screen`, `Hard buttons`, `Telephony`) **in-place** so main-screen touch keeps working.
  - Answers `POST /command` `suggestUI` with `200 OK` (`{}`) instead of `jmcs`'s stock `422`.
  - Intercepts `SETUP` for `type: 111` and redirects it to an `AF_INET6` (`IPV6_V6ONLY = 0`) TCP listener inside the hook.
- **Live `Type111` AES-CTR decryption & clean IDR keyframe startup:**
  - Inline-hooks `AirPlay_DeriveAESKeySHA512ForScreen` (via runtime ASLR base from `/proc/self/maps`, guarded by `g_orig_saved` across reconnects) to capture the AirPlay `master key`, then calls `jmcs`'s own `AirPlay_DeriveAESKeySHA512ForScreen`, `AES_CTR_Init`, and `AES_CTR_Update` to decrypt `Type111` frames in real time.
  - Maintains a `512 KB` GOP replay buffer (`g_gop_buf`) reset cleanly on new `stream111` / `AVCC` connections (and guarded so `g_gop_buf` always begins on an IDR keyframe), alongside `seenIdr`, `MediaCodec.BUFFER_FLAG_SYNC_FRAME`, and retry-guarded `dequeueInputBuffer` in `Cluster111Hook.java` to eliminate first-frame P-frame macroblock corruption.
- **Concurrent Tegra 3 `MediaCodec` on `Display 1`:**
  - Streams `[u32 len][u8 is_config][Annex-B NALU]` over an abstract Unix domain socket (`@cp_s111`, no `INTERNET` permission needed) to an Xposed hook in `externaldisplay` (`SurfaceView` at `584×192, y=20` inside a persistent `TYPE_SYSTEM_OVERLAY` window with a dedicated `Cluster111Drain` thread, sliding offscreen at `x=-2000` when switching away from `0x3c`/`0x3d` so `Surface` and decoder colors never corrupt).
- **3-Layer OEM Cockpit UI (`NowPlayingTracker.java` + `OverlayRenderer.java`):**
  - **Layer 0 (100% Map Surface):** Full `584×192@60` CarPlay navigation surface with native `safeArea` (`210,10,348,172`) reserving the left 36% for media and keeping a `26 px` right margin clear of the tachometer arc.
  - **Layer 1 (Contrast Gradient):** Seamless horizontal gradient (`46% → 42% → 34% → 16% → 0%` across `0%..50%` width) plus a subtle radial text scrim so map roads stay visible end-to-end without vertical seams or solid cards.
  - **Layer 2 (Frameless Media Overlay):** Vertically centered `47%`-height rounded artwork with progressive 2× downscaled official Apple CarPlay source badge (`27%` of artwork width, shown only when CarPlay is active), `2.25 px` cyan progress bar, tabular `m:ss` timestamps, centered **bold** track title + artist with `...` ellipsis truncation, and `250 ms` fade-in/fade-out transitions.
- **Hot-reload UI without rebooting:**
  - `Cluster111Hook.java` loads `OverlayRenderer` from `/data/local/tmp/cluster_ui.jar` via `DexClassLoader` and reads layout/style overrides from `/data/local/tmp/np_style.cfg` (`mode=vertical|horizontal`, `artSize`, `scrimAlpha`, font sizes, `centerVertical`), reloading live within ~1 s without rebooting the HU.
- **Navigation-only track-popup suppression:**
  - Filters `Interface2Display.requestStrgSwEventFb` (`requestFbType == 6`) alongside `AudioContentsManager.dispCurrentTrack` and `createAudioCurrentTrack` **only while the cluster is on the navigation page (`0x3c`/`0x3d`)**, preventing the OEM track-change popup from covering the map/Now Playing while keeping steering-wheel volume UI and next/prev track buttons working.
- **Clean disconnect/reconnect & wireless dongle fallback:**
  - Unplugging the iPhone tears down `@cp_s111`, clears stale Now Playing metadata, and returns to the idle cluster overlay; plugging back in resumes automatically.
  - **Wireless CarPlay dongles are not supported for `Type111` yet:** tested wireless dongles (e.g. `AutoLink-5B28`) fall back to 1-screen stock mode (or fail to stream `Type111`).

---

## Prerequisites

### Vehicle / Head Unit
- **Tested on:** 2016 Honda Civic MY16ADA, firmware `1.F186.69` (Android 4.2.2, API 17, Tegra 3).
- **Root access (`su`)** and **ADB** over Wi-Fi (or USB).
- **Honda Hack** (whose `XposedBridge.jar` automatically loads `assets/xposed_init` from package `cn.autohack.coolui`).
- **Firmware offset check:** `native/hook.c` uses the symbol offsets for `1.F186.69`:
  - `OFF_DERIVE_SCREEN = 0x002822a0` (`AirPlay_DeriveAESKeySHA512ForScreen`)
  - `OFF_AES_CTR_INIT  = 0x00286f3d` (`AES_CTR_Init`, Thumb bit set)
  - `OFF_AES_CTR_UPD   = 0x00286f65` (`AES_CTR_Update`, Thumb bit set)
  
  If your HU runs a different firmware (e.g. `1.F197.60`), pull `/system/bin/jmcs`, run `nm -n jmcs | grep -E "DeriveAESKeySHA512ForScreen|AES_CTR_"`, and update those 3 constants in `native/hook.c`.

### Host Machine (macOS / Linux)
- `adb` (Android Platform Tools)
- **Android NDK** (`armv7a-linux-androideabi21-clang` or API 17+)
- **Android SDK** (`build-tools` with `d8`, `aapt2`, `zipalign`, `apksigner`, plus `android.jar`)
- `python3` (standard library `plistlib` only)

---

## Repository Layout
```text
.
├── native/
│   ├── hook.c          # LD_PRELOAD interposer + live Type111 AES-CTR decryptor
│   └── build.sh        # Compiles build/libcp_p2.so (-Wl,--hash-style=sysv)
├── xposed/
│   ├── AndroidManifest.xml          # Package cn.autohack.coolui (loaded by Honda Hack)
│   ├── assets/xposed_init
│   ├── api/                         # XposedBridge API stubs
│   ├── src/dev/autohack/cluster111/
│   │   ├── Cluster111Hook.java      # Persistent Display 1 MediaCodec + DexClassLoader host + popup filter
│   │   ├── NowPlayingTracker.java   # CarPlay metadata, timing (ms->s), & artwork hooks
│   │   └── OverlayRenderer.java     # Hot-reloadable vertical/horizontal Now Playing UI (cluster_ui.jar)
│   └── build.sh                     # Compiles & signs build/coolui-s111.apk + build/cluster_ui.jar
└── scripts/
    ├── gen_info_override.py         # Generates cp_info_override.bin from captured /info
    ├── np_style.cfg                 # Live style/layout overrides for OverlayRenderer
    ├── jmcs_wrapper.sh              # Wrapper script bind-mounted over /system/bin/jmcs
    ├── deploy.sh                    # Builds, pushes via HTTP/wget, installs APK, mounts hook
    ├── enable_jmcs_hook.sh          # Re-mounts jmcs wrapper after a reboot
    ├── install_boot_persistence.sh  # Persists jmcs bind-mount via install-recovery2.sh
    └── restore_stock.sh             # Unmounts jmcs wrapper and restarts stock jmcs
```

---

## Step-by-Step Setup

### 1. Back up your head unit first
Before installing anything, back up any existing `cn.autohack.coolui` APK and `/system/bin/jmcs` from your HU:
```sh
adb connect <HU_IP>:5555
adb pull /system/bin/jmcs jmcs.stock.bin
adb pull /data/app/cn.autohack.coolui-1.apk coolui.backup.apk  # or -2.apk if present
```

### 2. Build & initial deploy (captures your HU's `/info` bplist)
```sh
chmod +x native/build.sh xposed/build.sh scripts/*.sh
HU_ADDR=<HU_IP>:5555 ./scripts/deploy.sh
```
1. **Reboot the HU once** so Honda Hack's `XposedBridge` loads `coolui-s111.apk` into `externaldisplay`.
2. After reboot, re-enable the temporary `jmcs` bind mount:
   ```sh
   HU_ADDR=<HU_IP>:5555 ./scripts/enable_jmcs_hook.sh
   ```
3. Plug your iPhone in via USB once so `hook.c` dumps your HU's original `/info` binary plist to `/data/local/tmp/cp_info_orig.bin`.

### 3. Generate `cp_info_override.bin` and push it
Pull `/data/local/tmp/cp_info_orig.bin` and generate `cp_info_override.bin` (already tuned for `584×192` at `y=20` below the `0 km/h` digits, with `safeArea` `210,10,348,172` clear of the left media overlay and right tachometer bezel):
```sh
adb -s <HU_IP>:5555 shell "su -c 'chmod 644 /data/local/tmp/cp_info_orig.bin'"
adb -s <HU_IP>:5555 pull /data/local/tmp/cp_info_orig.bin cp_info_orig.bin
python3 scripts/gen_info_override.py --in cp_info_orig.bin --out cp_info_override.bin
HU_ADDR=<HU_IP>:5555 ./scripts/deploy.sh
```
*(No reboot needed when only updating `cp_info_override.bin` or `libcp_p2.so`.)*

### 4. Use it
- Switch the Civic instrument cluster to the **compass / navigation page (`0x3c`/`0x3d`)**.
- Plug in your iPhone via USB and start CarPlay + Apple Maps or Google Maps.
- Unplugging restores the OEM compass; plugging back in resumes automatically.

---

## Optional: Debugging & Desktop Preview
`hook.c` also exposes the raw decrypted Annex-B H.264 stream on TCP port **`50112`**:
```sh
ffplay -probesize 1024 -analyzeduration 0 -fflags nobuffer -flags low_delay -f h264 tcp://<HU_IP>:50112
```

Logs on the HU:
- `jmcs` hook log: `/data/local/tmp/cp_p2.log`
- Cluster Xposed log: `/data/data/com.mitsubishielectric.ada.app.externaldisplay/files/cluster111.log`

---

## Reversibility & Safety
- By default, the `/system/bin/jmcs` hook uses an in-memory `mount --bind`, so **rebooting the HU automatically reverts `jmcs` to stock**.
- *(Optional)* To make the `jmcs` bind-mount survive reboots without modifying `/system/bin/jmcs` on disk, run `./scripts/install_boot_persistence.sh` (backs up `/system/etc/install-recovery2.sh` and adds the idempotent bind-mount at boot). Remove `/data/local/tmp/jmcs_p2_wrapper.sh` at any time to revert to stock on next boot.
- To revert `jmcs` immediately without rebooting:
  ```sh
  HU_ADDR=<HU_IP>:5555 ./scripts/restore_stock.sh
  ```
- To remove the Xposed module: `adb uninstall cn.autohack.coolui` and reboot (or reinstall your backed-up `coolui` APK).

---

## Credits
- Inspired by [`bmreyes25/ClarityLink`](https://github.com/bmreyes25/ClarityLink) (`37c43aff`) and [`trung791997/openpilot` (`honda-hu-dash-map` / `aaroad`)](https://github.com/trung791997/openpilot/tree/honda-hu-dash-map/tools/head_unit).
