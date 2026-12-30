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

<p align="center"><b>支持私有组网、文件传送与移动端 RDP 的原生 Android 客户端</b></p>

<p align="center">
  <a href="README.md">English</a> | 中文
</p>

---

Calabi for Android 让手机作为一台设备加入你的私有 WireGuard 组网——既可通过扫描二维码或打开 `calabi://join` 邀请链接加入自建 `calabi-coord` 服务器（不依赖 Google Play 服务），也可登录 [calabi.net](https://calabi.net) 组织。

<p align="center">
  <img src="apps/client-android/docs/images/android-showcase.png" width="760" alt="Calabi for Android 界面一览：WireGuard 组网设备、原生移动端 RDP 与组网文件传送">
  <br>
  <sub>WireGuard 组网设备列表、原生移动端 RDP 与组网文件传送界面，图中使用示例设备名称与地址。</sub>
</p>

- **包名**：`net.calabi.app`
- **系统要求**：Android 8.0+（API 26+），仅支持 64 位 `arm64-v8a`
- **独立版本与核心锁定**：Android 版本记录在 `apps/client-android/VERSION`，共享 Go 核心通过 `apps/client-android/core-source.json` 锁定到 [calabinet/calabi](https://github.com/calabinet/calabi) 的完整公开提交

## 包含能力

- **私有 WireGuard 组网**——使用稳定的 `100.64.0.0/10` 地址直连自己的其他设备，支持子网路由、出口设备切换及系统快捷开关磁贴。
- **自建与 calabi.net 双模式**——应用内直接扫码入网（基于 `zxing-android-embedded`，无需 Google 服务）、点击 `calabi://join` 链接，或登录 calabi.net 账号。
- **组网文件传送**——在组网内在线设备之间互相收发文件。
- **原生 Windows 远程桌面（RDP）**——通过组网连接自己的 Windows 桌面，支持竖屏登录、横屏全屏操作、触控板/直触模式、中文输入法以及画质档位选择。
- **远程控制自己的电脑**——查看并控制自己的 Mac（macOS 12.3 及以上），或用高帧率连接控制自己的 Windows 电脑，对方电脑前无需有人。两项默认关闭，需在被控电脑上开启，被控电脑需要 Calabi 桌面版 3.8.0 或以上。
- **10 种界面语言**——简体中文、繁体中文、英语、德语、西班牙语、法语、意大利语、日语、韩语、葡萄牙语。

更多界面交互、远程桌面细节、多语言检查脚本及应用架构说明，见 [apps/client-android/README.md](apps/client-android/README.md)。

## 下载安装

前往 **[GitHub Releases](https://github.com/calabinet/calabi-android/releases/latest)** 或 `download.calabi.net/android` 下载官方签名 APK。校验和、签名证书信息与构建来源均随 Android Release 独立发布，与核心 CLI 产物分开。升级时直接覆盖安装官方签名 APK 即可保留凭据与设备身份（当前版本采用手动下载安装）。

## Calabi 仓库导航

<!-- &#8288; 防止 GitHub 渲染表格时把短列折成一字一行。 -->
| 仓&#8288;库 | 提&#8288;供&#8288;内&#8288;容 |
|---|---|
| **[calabi](https://github.com/calabinet/calabi)** | 核心 CLI/守护进程（`calabi`）、边缘节点（`calabi-edge`）、协调器（`calabi-coord`）、自建管理台（`calabi-manager`）与本地 Web 控制台 |
| **[calabi-desktop](https://github.com/calabinet/calabi-desktop)** | Windows 与 macOS 原生桌面客户端（系统托盘、系统服务、RDP、SSH/SFTP、文件传送） |
| **[calabi-android](https://github.com/calabinet/calabi-android)** | Android 原生客户端（本仓） |
| **[calabi-openwrt](https://github.com/calabinet/calabi-openwrt)** | OpenWrt 软件包与 LuCI 管理界面（组网、子网路由、本地服务接入） |

## 从全新检出编译

仓库提供的 Android 构建脚本运行在 Windows PowerShell 7 环境下。需准备 Python 3.12+、Git、Go 1.26.3、JDK 17、Android SDK platform/build-tools 35、NDK `27.3.13750724`、Gradle `8.11.1`，并在 `PATH` 中配置 CMake、Ninja 以及 Git for Windows（含 Bash、Perl 和 `make`）。精确工具链版本以 `apps/client-android/mobile-toolchain.json` 为准。

```powershell
python scripts/products/product.py prepare android --destination ../calabi-android-build
Set-Location ../calabi-android-build
$env:ANDROID_HOME = "C:/Android/Sdk" # 替换为本机 Android SDK 路径
$mobile = Get-Content apps/client-android/mobile-toolchain.json -Raw | ConvertFrom-Json
pwsh -NoProfile -File scripts/dev/build.ps1 go install "golang.org/x/mobile/cmd/gomobile@$($mobile.gomobile)"
pwsh -NoProfile -File scripts/dev/build.ps1 go install "golang.org/x/mobile/cmd/gobind@$($mobile.gomobile)"
pwsh -NoProfile -File scripts/mobile/build-core-android.ps1 -AndroidHome $env:ANDROID_HOME
pwsh -NoProfile -File scripts/mobile/build-rdp-android.ps1 -AndroidHome $env:ANDROID_HOME
# 使用已安装的 Gradle，或项目自带的 wrapper
pwsh -NoProfile -File scripts/dev/build.ps1 gradle -p apps/client-android assembleDebug
```

RDP 构建脚本会自动下载哈希锁定的 FreeRDP/OpenSSL 源码并打包其许可证声明。不传 `-EdgeCa` 时编出的是开发版核心（连接自建协调器无需 `-EdgeCa`，但无法校验证明生产 `calabi.net` 边缘节点）；面向生产部署请传入对应公开 CA 证书，详见 [apps/client-android/README.md#build](apps/client-android/README.md#build)。

面向维护者的正式签名发版、来源校验与源码归档流程，见 **[RELEASING.md](RELEASING.md)**。

## 参与贡献

欢迎向本仓提交 Android 界面、系统网络服务集成及移动端 RDP 相关的 issue 与补丁；共享 Go 核心与移动接口改动请提交至 [calabinet/calabi](https://github.com/calabinet/calabi)。

每次提交均需携带 **DCO** 签名（见 [DCO](DCO)）：

```bash
git commit -s -m "your message"
```

安全漏洞请按 [Calabi 安全策略](https://github.com/calabinet/calabi/blob/main/SECURITY.md) 通过私下渠道报告，请勿公开提 issue。

## 致谢

Calabi for Android 的实现离不开众多优秀开源项目的支持，在此向以下项目及社区致谢：

- **[Jetpack Compose](https://developer.android.com/compose)** 与 **[Material 3](https://m3.material.io/)**（AndroidX）—— 原生 Android 界面框架
- **[Go Mobile (`gomobile`)](https://pkg.go.dev/golang.org/x/mobile)** —— 将共享 Go 核心绑定为 Android AAR 库
- **[FreeRDP](https://www.freerdp.com/)** 与 **[OpenSSL](https://www.openssl.org/)** —— 移动端原生 RDP 远程桌面支持与 TLS 加密层
- **[ZXing](https://github.com/zxing/zxing)**（[zxing-android-embedded](https://github.com/journeyapps/zxing-android-embedded)）—— 不依赖 Google Play 服务的邀请二维码扫描
- **[Calabi](https://github.com/calabinet/calabi/blob/main/README.zh-CN.md#致谢)** —— 基于 WireGuard、yamux 与 gRPC 构建的共享数据面

## 许可证

按 Apache-2.0 开源，详见 [LICENSE](LICENSE)、[NOTICE](NOTICE) 及应用内随附的第三方开源声明。
