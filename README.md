# UN1CA-m55xq OTA Updater

Lightweight OTA updater for Galaxy M55 5G / F55 5G / M55s 5G (`m55xq`) running UN1CA.
Works while keeping APKs signed with **`aosp_platform`** (zero wipe) and verifying OTA zips against **`/system/etc/security/otacerts.zip`** (`unica_ota.x509.pem`). 

# MIGHT CHANGE IF I ROTATE THE OTA KEYS, SO DON'T EXPECT THIS METHOD TO LAST FOREVER

## Features
- Refined One UI 8.0 interface with collapsing header, 3-tab bottom navigation (**Updates** / **Full Builds** / **History**), dedicated **What's new** changelog card, **Last installed** / **Last checked** update history, compact horizontal device info rows, and smooth state transitions.
- Separate variant tracking via `ro.unica.variant` (`m55`, `f55`, or `m55s`, with fallback to `ro.boot.em.model` / `ro.product.vendor.model`).
- Manual update checks (never downloads or installs automatically) with Incremental / Full ROM toggle when both exist, plus a browseable **Full Builds** tab for downloading any published full ROM zip and a **History** tab for all past releases and commit-message changelogs.
- Downloads and verifies updates in a background foreground service (`OtaDownloadService`) with live progress bar + speed notifications, **multi-mirror fallback + automatic HTTP Range retry**, **Pause/Resume directly from the notification**, pre-flash battery & free-space checks, and **Remove** actions.
- In-app **Settings** dialog: custom manifest base URL/channel, **Wi-Fi-only** downloads, toggleable post-flash ZIP deletion, and optional **opt-in** daily/weekly background check notifications (`JobScheduler`).
- Automatically removes the staged OTA zip in OpenRecoveryScript (`cmd rm -f ...`) after a successful flash (and cleans up any leftover file on next boot).
- Stages downloaded and local update zips in `/data/cache/unica_ota/` (accessible to `platform_app` via `cache` group + `cache_file` label, with full `/data` free space instead of the small `/cache` partition); falls back to app storage if unavailable.
- Reuses an existing matching zip in `/data/cache/unica_ota/` without re-downloading it (re-verifying SHA-256 + signature), and lets users delete the downloaded package at any time.
- Verifies **SHA-256** (if present) and **`RecoverySystem.verifyPackage()`** before enabling **Install now** (hands off to TWRP via `/cache/recovery/openrecoveryscript`).
- Includes **Verify local ZIP** for manual testing of signed zips.

## Signing & ROM Integration
CI outputs `UnicaOTA-unsigned.apk` and `UnicaOTA-debug.apk` — no private keys live in this repo.
When bundling into `UN1CA-m55xq`:
1. Sign `UnicaOTA-unsigned.apk` with `signapk` using `aosp_platform.{x509.pem,pk8}` (or `unica_platform` if ever switched) and install to `/system/priv-app/UnicaOTA/UnicaOTA.apk`.
2. Install `module/privapp-permissions-io.unicaota.updater.xml` to `/system/etc/permissions/`.
3. Emit `ro.unica.variant=m55|f55|m55s` in the ROM build and publish `{variant}.json` to `https://raw.githubusercontent.com/subhu2008/UN1CA-m55xq/ota/{variant}.json`.

## Manifest format (`m55.json` / `f55.json` / `m55s.json`)
Compatible with UN1CA's `generate_ota_manifest.sh`, plus optional `variant`, `source_timestamp`, `sha256`, and `changelog`:
```json
{
  "response": [
    {
      "datetime": 1766510000,
      "device": "m55xq",
      "variant": "f55",
      "filename": "UN1CA_m55xq-f55-incremental.zip",
      "id": "...",
      "patch": "2026-04-05",
      "size": 158334976,
      "sha256": "...",
      "urls": ["https://github.com/subhu2008/UN1CA-m55xq/releases/download/.../UN1CA_m55xq-f55-incremental.zip"],
      "version": "1.0.0",
      "incremental": true,
      "source_timestamp": 1766500000,
      "changelog": "Minor fixes"
    }
  ]
}
```
