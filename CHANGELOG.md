# Changelog

## 3.7.0 — Unreleased

- **Added** — Remote control of your own Mac from the phone, with touch and trackpad gestures, a keyboard bar with the Mac modifier and function keys, and sign-in from the lock screen. It must be turned on at that Mac, which needs desktop 3.8.0 and macOS 12.3 or later.
- **Added** — A high frame rate connection to your own Windows computers, next to the existing remote desktop connection. It must be turned on at that computer, which needs desktop 3.8.0.
- **Added** — Both carry sound and the clipboard, and can send files from the phone.
- **Added** — A choice of video codec and of 30, 60 or 120 frames per second, with a notice when either device does not support it.
- **Added** — A remote control session notices a lost network and reconnects by itself, and stays connected when you switch to another app for a moment.
- **Added** — The app says so before you enter a password when Remote Desktop is turned off on the Windows computer. That computer needs desktop 3.8.0 or core 2.16.0.
- **Changed** — Signing in to a remote computer shows its steps, and the sign-in pages share one layout.
- **Changed** — A still picture uses almost no data.
- **Fixed** — Devices on the same local network return to the direct local path instead of staying on a route over the internet.
- **Changed** — Bundles Calabi core 2.16.0.

Install over the existing official app to retain identity, account and settings. The package remains net.calabi.app with the established signing certificate; the version code is 3007000.

## 3.6.0 — 2026-12-10

- **Added** — Remote desktop resolution can be changed during a session; fit-to-display mode supports hardware video decoding.
- **Changed** — Remote desktop controls use a translucent drawer, with connection information in an overlay panel and improved keyboard toolbar transitions.
- **Changed** — Fit-to-display sessions negotiate their initial resolution directly and avoid a redundant first resize.
- **Fixed** — Initial remote desktop sizing accounts for display cutouts without adding an extra rounded-corner border, so the negotiated resolution matches the visible viewport.
- **Changed** — Automatic desktop scaling uses 150% for 1080p landscape sessions while retaining usable workspace on smaller displays.
- **Fixed** — Mesh connection state refreshes immediately when the VPN connects or disconnects.
- **Fixed** — Returning from the background restores keyboard positioning; adaptive display transitions avoid a white-screen relayout.
- **Fixed** — Mesh discovery tolerates transient STUN failures and can recover a stuck direct path by rotating its local UDP port.
- **Changed** — Bundles Calabi core 2.14.0.

Install over the existing official app to retain identity, account and settings. The package remains net.calabi.app with the established signing certificate; the version code is 3006000.

## 3.5.0 — 2026-12-05

- **Added** — Device public keys are registered and proved automatically on platform sign-in, with administrator recovery for a replaced key.
- **Fixed** — Returning to a remote desktop session from the background restores the keyboard toolbar in the correct position.
- **Fixed** — Remote desktop disconnects no longer briefly flash stale content, and connection details no longer crash in the affected state.
- **Changed** — Remote desktop sessions can retry a direct connection in place and reconnect more reliably after backgrounding.
- **Fixed** — Remote Windows UAC interaction and transferred file timestamps are handled more reliably with an upgraded Windows host.
- **Changed** — Bundles Calabi core 2.13.0.

Install over the existing official app to retain identity, account and settings. The package remains net.calabi.app with the established signing certificate; the version code is 3005000.

## 3.4.0 — 2026-11-30

- **Added:** Foreground remote desktop sessions share text clipboards in both directions, including text copied in another phone app when returning to the session.
- **Changed:** Keyboard Copy and Paste use native Windows semantics for remote text, images and files, preserving remote file clipboard contents instead of replacing them with stale phone text. Copying remote files does not automatically download them.
- **Fixed:** Remote text can be copied back to the phone after clipboard channel initialization; cancelled requests no longer delay the next copy.
- **Added:** Explicit file sending saves into Downloads/Calabi on an upgraded Windows host, with progress and cancellation. Requires Windows desktop 3.5.0.
- **Changed:** Image paste offers compressed PNG when useful, with bitmap fallback for applications that require it.
- **Changed:** Automatic display scaling preserves more usable desktop space; touch compatibility improves Windows title-bar controls and text-input focus.
- **Changed:** Simplified copy, paste and send controls; removed the temporary clipboard diagnostics from connection details.
- **Changed:** Bundles Calabi core 2.12.0.

Install over the existing official app to retain identity, account and settings. The package remains net.calabi.app with the established signing certificate; the version code is 3004000.

## 3.3.0 — 2026-11-29

- **Added:** Tapping a verified text field in a Windows remote desktop session opens the mobile keyboard automatically, including fields in elevated applications. Requires a Windows host upgraded to desktop 3.4.0 or core 2.11.0.
- **Fixed:** Hardware video decoding on Kirin devices running Android 12 checks low-latency decoder support and retries configuration without it when necessary.
- **Changed:** Remote desktop decoding and rendering use lazy initialization, pipelined hardware decoding and optimized pixel conversion for smoother high-frame-rate video.
- **Added:** Encrypted relay-assisted synchronization of mesh discovery probes helps upgraded peers recover direct connections sooner.
- **Fixed:** Network and NAT diagnostics avoid probe interference and incorrect results on split external routes.
- **Fixed:** Same-network devices prioritize local direct connections and avoid unnecessary external hairpin routes.
- **Added:** Device details show the current transport address, local or external direct path, and direct or relay latency. Tap the address to copy it.
- **Added:** A settings badge indicates a newer published Android version and links directly to the Android download page. Updates remain manually installed; self-hosted mode does not perform this platform check.
- **Changed:** Updated the bundled Calabi core to 2.11.0.

Install over the existing official app to retain account, device identity and settings. The package remains net.calabi.app and uses the established signing certificate. The version code is 3003000.

## 3.2.0 — 2026-11-26

- **Added:** Network and NAT diagnostics in the top-right connection sheet and Settings → Connection, displaying NAT1–NAT4 classification, peer-to-peer hole-punching guidance, network carrier, and default-masked external IP addresses in all ten languages.
- **Added:** Redesigned Remote Desktop touch and input experience with native multi-touch (MS-RDPEI), Windows DPI scaling, single-row keyboard toolbar with automatic IME focus on Android 10+, streamlined 5-action floating pill, and default AVC444v2 hardware decoding.
- **Added:** Remote Desktop audio playback, file copy, adaptive display resizing, and authorized cross-member remote login.
- **Fixed:** Chroma alignment for 720p AVC444 streams on Kirin hardware decoders.
- **Fixed:** File transfers now tolerate up to ±5 minutes of clock skew between devices.
- **Changed:** Updated the bundled Calabi core to 2.10.0.

Install over the existing official app to retain account, device identity, and settings. The package remains net.calabi.app and uses the established signing certificate. The version code is 3002000.

## 3.1.3 — 2026-11-21

- **Changed:** Updated the bundled Calabi core to 2.9.0 for the current mesh protocol and subnet-routing changes.

Install over the existing official app to retain account, device identity, and settings. The package remains net.calabi.app and uses the established signing certificate. The version code is 3001003.

## 3.1.2 — 2026-11-15

- **Changed:** The local device and its mesh information appear first in the device list.
- **Fixed:** The organization selector refreshes missing organization information after account restoration, without requiring an application restart.
- **Changed:** Mobile registration reports the application type and version separately from the bundled core version, allowing the client directory to identify phones correctly.

Install over the existing official application to retain account, mesh identity, credentials and file records. The package remains net.calabi.app and uses the established signing certificate. Version 3.1.2 uses versionCode 3001002; Android 8.0 or later with a 64-bit ARM system is required.

## 3.1.1 — 2026-11-14

- **Changed:** Notification and banner settings are accessed from the main Settings page. Transfer Center no longer has a separate settings panel.
- **Changed:** File-transfer certificates are maintained automatically when safe, with routine certificate details hidden.
- **Changed:** Recent Remote cards show whether a device is reachable, replacing the duplicate disconnected message beside the page title.

Install over the existing official application to retain account, mesh identity, credentials and file records. The package remains net.calabi.app and uses the established signing certificate. Version 3.1.1 uses versionCode 3001001; Android 8.0 or later with a 64-bit ARM system is required.

## 3.1.0 — 2026-11-13

### Changes

- **Fixed:** A fresh installation without mesh connectivity or transfer history shows the empty transfer list without an operation-failed warning. Actual transfer and storage errors remain visible.

- **Added:** Remote Desktop access to authorized Windows devices over the mesh, with certificate verification and optional encrypted credentials stored on this phone. Touchpad and direct-touch modes, Chinese text input and explicit text clipboard exchange are available.
- **Added:** A dedicated Remote tab with local desktop thumbnails, two cards per row by default, and shortcuts to reconnect to recently used devices.
- **Added:** Custom Remote Desktop ports from 1 to 65535, with saved credentials and recent connections isolated by account, organization, device and port.
- **Added:** Completed received files can be opened directly or shared through the Android system panel, without first saving another copy to a chosen location.
- **Changed:** The device-first mesh page now shares a compact, fixed account, organization and connection header with the other main pages. Connection controls, exit devices and subnet routes are grouped in a network panel.
- **Changed:** Remote Desktop keeps sign-in in portrait and enters landscape fullscreen after connecting. A collapsible floating toolbar groups input, display and session controls.
- **Changed:** File transfer, endpoints and settings use consistent panels, navigation and touch targets, with large-text layouts and the ten supported interface languages.
- **Changed:** The transfer center combines sending and receiving controls above a continuous record list, with search and direction filters kept together.
- **Changed:** Navigation headers stay fixed while content scrolls, including settings and endpoint detail pages. Receiving controls keep the same compact row when the mesh is disconnected.
- **Changed:** Save confirmations disappear automatically, while contextual notices keep recovery actions beside the message and avoid repeated red paragraphs for normal disconnected states.
- **Changed:** Remote Desktop sign-in provides a direct clear-credentials action and removes duplicate saved-credential and password guidance messages.
- **Changed:** Unavailable file-sending actions show the reason in the button label, including when the other device has not enabled receiving.
- **Fixed:** Remote connection availability and local history errors are reported separately, without asking an already-connected phone to reconnect or misreporting a remote-service failure as a history-storage error.
- **Changed:** Android packages now target 64-bit ARM systems only and use 16 KB alignment for native libraries and APK entries.
- **Fixed:** Direct-connection status and latency no longer force an extra line at normal text sizes. Android 10 fullscreen sessions no longer reserve an empty status-bar strip.

### Install or upgrade

Install calabi-android.apk over the existing official application. The package identifier remains net.calabi.app and the release signing certificate remains unchanged. Version 3.1.0 uses versionCode 3001000. Android 8.0 or later with a 64-bit ARM system (arm64-v8a) is required; 32-bit Android systems are no longer supported.

An in-place upgrade retains sign-in, device identity, credentials and preferences. Recent desktop previews are stored only on the device and are removed with their history entries. Official APK updates are installed manually.

### Verify downloads

Check the APK against SHA256SUMS and verify it with `apksigner verify --verbose --print-certs calabi-android.apk`.

Expected signing certificate SHA-256: `5800bc9938dd507b1a4fb7cc497f9b3ce50e3c20655fdcb5383aac4049f97d23`.

build-manifest.json and its detached signature record the product source, pinned core and APK hash.

## 3.0.0 — 2026-11-11

## Changes

- **Changed:** The Android application now has its own public repository, version, signed APK checksums and release provenance.
- **Added:** Settings display the Android application version, actual linked Go core version and pinned core commit separately.
- **Changed:** Android builds fetch a fixed public core commit and use pinned mobile build tools. The Android application version can advance independently of the core version.

## Install or upgrade

Install calabi-android.apk over the existing official application. The package identifier remains net.calabi.app and the established release signing certificate is retained. Version 3.0.0 uses versionCode 3000000, higher than 2.7.0 (2070000).

Existing sign-in, device identity and preferences are retained by an in-place upgrade. The application continues to support mesh connections and file transfer. The package includes arm64-v8a and armeabi-v7a; Android 8.0 or later is required. Official APK updates are installed manually.

## Verify downloads

Check the APK against SHA256SUMS and verify its signing certificate:

```sh
apksigner verify --verbose --print-certs calabi-android.apk
```

Expected signing certificate SHA-256:
`5800bc9938dd507b1a4fb7cc497f9b3ce50e3c20655fdcb5383aac4049f97d23`.

build-manifest.json and its detached signature record the product source, pinned core and APK hash.

Source repository: https://github.com/calabinet/calabi-android
Product source commit: `bd39755d8d07c470c13505b221fc5bba547f4709`.
Bundled core: **2.8.0**, commit `62012a64fbe522105216b60eaee4c7529f8c6c7f`.
