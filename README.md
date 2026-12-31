**English** | [简体中文](README_zh.md)

# KDE Connect No-mDNS

A tiny, zero-permission Xposed / LSPosed / Vector module that disables KDE Connect Android's mDNS (`NsdManager`) advertising and discovery — eliminating the permanent `Multicaster{NsdService uid=1000}` Wi-Fi MulticastLock while keeping **24/7 persistent TCP 1716 connections** and **native UDP 1716 LAN auto-discovery** intact.

[![Latest Release](https://img.shields.io/github/v/release/liu-cool-cmd/kdeconnect-no-mdns?label=Release&logo=github)](https://github.com/liu-cool-cmd/kdeconnect-no-mdns/releases/latest)
[![License: Apache-2.0](https://img.shields.io/badge/License-Apache%202.0-blue)](LICENSE)

## Why This Exists

Recent versions of KDE Connect Android (e.g. `v1.37.9`) unconditionally register a permanent `_kdeconnect._udp` service via Android's `NsdManager` (`net=null`) and periodically acquire `kdeConnectMdnsMulticastLock` — even if you previously had `mdns_enabled=false`, enabled **Trusted Networks**, or paired via a **Custom IP**.

As long as that `NsdService` advertiser stays registered, Android holds `Multicaster{NsdService uid=1000}` whenever Wi-Fi is connected (including on busy public/office Wi-Fi networks). That disables the Wi-Fi chip's hardware multicast filter, allowing LAN multicast traffic (mDNS/SSDP/Cast) to repeatedly wake the AP via `WLAN_CE_2` / `qcom_rx_wakelock` during screen-off standby.

Meanwhile, KDE Connect's actual sync traffic (notifications, clipboard, file transfers, remote input) runs over unicast **TCP 1716**, and home routers already pass native **UDP 1716** broadcast discovery without needing any Wi-Fi `MulticastLock`.

## Highlights

- **Surgical Scope**: Hooks only `org.kde.kdeconnect_tp` — zero system-framework hooks, zero permissions, no launcher icon, no background service.
- **Official APK Compatible**: Keep installing and auto-updating official KDE Connect from Google Play / F-Droid.
- **Preserves Full Functionality**: Native UDP 1716 LAN auto-discovery, Custom IP pairing, and 24/7 persistent TCP 1716 connections remain completely untouched.
- **Defense-in-Depth + Self-Check Alerts (`v1.1.0`)**:
  - Primary hooks suppress `MdnsDiscovery` lifecycle methods cleanly.
  - Fallback hooks on Android's public `NsdManager.registerService()` / `discoverServices()` (strictly scoped to `_kdeconnect` inside `org.kde.kdeconnect_tp`) catch registrations even if a future KDE Connect update refactors `MdnsDiscovery`.
  - Completely silent when healthy (`4/4` hooks active, zero notifications, zero prefs I/O). If a future update degrades the primary hooks or triggers the fallback, posts a dismissible alert on a dedicated notification channel (`KDE Connect No-mDNS Alerts`, individually mutable in Android settings, 24 h / reboot re-reminder, tap to open Releases) plus a rate-limited Toast when opening the KDE Connect UI.

## Requirements

- Android 6.0+ (`minSdk 23`) with **Vector**, **LSPosed**, or any Xposed-API-82+ compatible framework.
- Official **KDE Connect** (`org.kde.kdeconnect_tp`).

## Installation

1. Download `kdeconnect-no-mdns-v1.1.0.apk` from [Releases](https://github.com/liu-cool-cmd/kdeconnect-no-mdns/releases) and install it.
2. Open **Vector** / **LSPosed Manager** → **Modules** → enable **KDE Connect No-mDNS**.
3. Confirm the scope includes **KDE Connect** (`org.kde.kdeconnect_tp`) — pre-selected automatically via `xposedscope`.
4. Force-stop and reopen **KDE Connect** (or reboot).

## Verification

With ADB / root shell on your device, confirm the multicast lock is gone and TCP 1716 remains connected:

```bash
# 1. Verify no NsdService / kdeConnect multicast lock is held
adb shell dumpsys wifi | grep -A 6 "Dump of WifiMulticastLockManager"

# 2. Verify no _kdeconnect._udp advertiser is registered
adb shell dumpsys servicediscovery | head -n 20

# 3. Verify hook initialization in logcat
adb logcat -d | grep KdeConnectNoMdns
```

<details>
<summary><strong>Technical Details</strong></summary>

Hooks four zero-arg lifecycle methods in `org.kde.kdeconnect.backends.lan.MdnsDiscovery` and replaces them with no-ops:

- `startAnnouncing()` — prevents `NsdManager.registerService()` (eliminates permanent `Multicaster{NsdService uid=1000}`)
- `stopAnnouncing()` — keeps teardown symmetric
- `startDiscovering()` — prevents periodic `kdeConnectMdnsMulticastLock` + `NsdManager.discoverServices()`
- `stopDiscovering()` — keeps teardown symmetric

`LanLinkProvider.broadcastUdpIdentityPacket(...)`, custom IP list, and TCP 1716 sockets are untouched.

</details>

<details>
<summary><strong>Build from Source</strong></summary>

Requires JDK 11+ and Android SDK (`build-tools` + `platforms/android-*`). No Gradle download required:

```powershell
# Windows (PowerShell)
.\build.ps1
```

```bash
# Linux / macOS
./build.sh
```

Output: `build/kdeconnect-no-mdns-v1.1.0.apk` and `build/kdeconnect-no-mdns-v1.1.0.sha256`.

</details>

## License

Licensed under **Apache-2.0**. See [LICENSE](LICENSE).
