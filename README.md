<p align="center">
  <img src="https://raw.githubusercontent.com/calabinet/calabi/main/docs/images/logo.svg" width="110" height="110" alt="Calabi">
</p>

<h1 align="center">Calabi for Android</h1>

<p align="center">
  <img alt="Android" src="https://img.shields.io/badge/Android-8.0%2B%20%C2%B7%20arm64--v8a-3DDC84?style=flat-square&logo=android&logoColor=white">
  <img alt="Jetpack Compose" src="https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white">
  <a href="LICENSE"><img alt="License" src="https://img.shields.io/badge/License-Apache%202.0-3da639?style=flat-square"></a>
  <a href="https://github.com/calabinet/calabi-android/releases"><img alt="Release" src="https://img.shields.io/github/v/release/calabinet/calabi-android?style=flat-square&color=22d3ee&label=release"></a>
</p>

<p align="center"><b>Native Android client for Calabi private mesh, file transfers, and mobile RDP</b></p>

<p align="center">
  English | <a href="README.zh-CN.md">中文</a>
</p>

---

Calabi for Android joins your phone to a private WireGuard mesh as a device — either on your own self-hosted `calabi-coord` server (via QR code or `calabi://join` invite link, with no Google Play services required) or on [calabi.net](https://calabi.net).

<p align="center">
  <img src="apps/client-android/docs/images/android-showcase.png" width="760" alt="Calabi for Android screens: WireGuard mesh devices, native mobile RDP, and mesh file transfers">
  <br>
  <sub>WireGuard mesh devices, native mobile RDP, and mesh file transfers, rendered with example device names and addresses.</sub>
</p>

- **Package name**: `net.calabi.app`
- **Requirements**: Android 8.0+ (API 26+), 64-bit `arm64-v8a` only
- **Independent versioning**: the app version lives in `apps/client-android/VERSION`, while `apps/client-android/core-source.json` pins the shared Go core from [calabinet/calabi](https://github.com/calabinet/calabi) to a complete public commit

## What it includes

- **Private WireGuard mesh** — connect directly to your own devices with stable `100.64.0.0/10` addresses, subnet routing, exit-device selection, and a Quick Settings tile.
- **Self-hosted & calabi.net** — scan an invite QR code in-app (`zxing-android-embedded`), open a `calabi://join` link, or sign in to a calabi.net organization.
- **Mesh file transfers** — send and receive files between online devices in your mesh.
- **Native Windows RDP** — connect to your own Windows desktops over the mesh with portrait sign-in, landscape fullscreen workspace, trackpad/direct-touch controls, Chinese IME text input, and quality presets.
- **Remote control of your own computers** — see and control your own Mac (macOS 12.3 or later), or use a high frame rate connection to your own Windows computers, with nobody at the other end. Both are off until turned on at the computer to be controlled, which needs Calabi Desktop 3.8.0 or later.
- **10 UI languages** — English, Simplified and Traditional Chinese, German, Spanish, French, Italian, Japanese, Korean, and Portuguese.

See [apps/client-android/README.md](apps/client-android/README.md) for detailed UI, remote desktop, i18n checks, and application architecture notes.

## Download

Install the signed APK from **[GitHub Releases](https://github.com/calabinet/calabi-android/releases/latest)** or `download.calabi.net/android`. Checksums, certificate details, and build provenance belong to the Android release, separate from the core CLI archives. Official APKs are upgraded manually over the previous signed release to preserve credentials and device identity.

## Calabi repositories

<!-- &nbsp; prevents GitHub from wrapping short column values across lines. -->
| Repository | What&nbsp;it&nbsp;provides |
|---|---|
| **[calabi](https://github.com/calabinet/calabi)** | Core CLI/daemon (`calabi`), edge node (`calabi-edge`), coordinator (`calabi-coord`), self-hosted administration (`calabi-manager`), and local web console |
| **[calabi-desktop](https://github.com/calabinet/calabi-desktop)** | Native Windows and macOS desktop app (tray, system service, RDP, SSH/SFTP, file transfers) |
| **[calabi-android](https://github.com/calabinet/calabi-android)** | Native Android app (this repository) |
| **[calabi-openwrt](https://github.com/calabinet/calabi-openwrt)** | OpenWrt packages and LuCI web interface (mesh, subnet routing, local services) |

## Build from a fresh checkout

The provided Android build scripts run on Windows with PowerShell 7. Install Python 3.12+, Git, Go 1.26.3, JDK 17, Android SDK platform/build-tools 35, NDK `27.3.13750724`, Gradle `8.11.1`, CMake, Ninja, and Git for Windows (Bash, Perl, and `make`) on `PATH`. `apps/client-android/mobile-toolchain.json` is the source of truth for pinned Go, NDK, Gradle, and `gomobile`/`gobind` versions.

```powershell
python scripts/products/product.py prepare android --destination ../calabi-android-build
Set-Location ../calabi-android-build
$env:ANDROID_HOME = "C:/Android/Sdk" # replace with your installed SDK
$mobile = Get-Content apps/client-android/mobile-toolchain.json -Raw | ConvertFrom-Json
pwsh -NoProfile -File scripts/dev/build.ps1 go install "golang.org/x/mobile/cmd/gomobile@$($mobile.gomobile)"
pwsh -NoProfile -File scripts/dev/build.ps1 go install "golang.org/x/mobile/cmd/gobind@$($mobile.gomobile)"
pwsh -NoProfile -File scripts/mobile/build-core-android.ps1 -AndroidHome $env:ANDROID_HOME
pwsh -NoProfile -File scripts/mobile/build-rdp-android.ps1 -AndroidHome $env:ANDROID_HOME
# Use your installed Gradle, or a project wrapper if present.
pwsh -NoProfile -File scripts/dev/build.ps1 gradle -p apps/client-android assembleDebug
```

The RDP script downloads hash-pinned FreeRDP/OpenSSL sources and packages their license notices. Without `-EdgeCa`, this builds a development mobile core (fine for self-hosted coordinators, but it cannot authenticate production `calabi.net` edges); pass `-EdgeCa` for a production deployment (see [apps/client-android/README.md#build](apps/client-android/README.md#build)).

For maintainer signed release builds, provenance verification, and prepared source archives, see **[RELEASING.md](RELEASING.md)**.

## Contributing

Issues and patches for the Android UI, networking service integration, and mobile RDP client belong here; shared Go core and mobile binding changes belong in [calabinet/calabi](https://github.com/calabinet/calabi).

Every commit requires a **DCO** sign-off ([DCO](DCO)):

```bash
git commit -s -m "your message"
```

Report security vulnerabilities privately using the [Calabi security policy](https://github.com/calabinet/calabi/blob/main/SECURITY.md).

## Acknowledgments

Calabi for Android is built on top of many open-source projects, including:

- **[Jetpack Compose](https://developer.android.com/compose)** & **[Material 3](https://m3.material.io/)** (AndroidX) — native Android UI
- **[Go Mobile (`gomobile`)](https://pkg.go.dev/golang.org/x/mobile)** — Go-to-Android AAR bindings for the shared core
- **[FreeRDP](https://www.freerdp.com/)** & **[OpenSSL](https://www.openssl.org/)** — native mobile RDP remote desktop support and TLS cryptography
- **[ZXing](https://github.com/zxing/zxing)** ([zxing-android-embedded](https://github.com/journeyapps/zxing-android-embedded)) — QR code invite scanning without Google Play services
- **[Calabi](https://github.com/calabinet/calabi#acknowledgments)** — shared data plane built on WireGuard, yamux, and gRPC

## License

Open source under Apache-2.0; see [LICENSE](LICENSE), [NOTICE](NOTICE), and the application's bundled third-party notices.
