[English](README.md) | **简体中文**

# KDE Connect No-mDNS

一个极简、零权限的 Xposed / LSPosed / Vector 模块，用于精准禁用 KDE Connect Android 的 mDNS（`NsdManager`）广播与发现——彻底消除系统常驻的 `Multicaster{NsdService uid=1000}` Wi-Fi 多播锁，同时完整保留 **24 小时 TCP 1716 长连接** 与 **原生 UDP 1716 局域网自动发现**。

[![Latest Release](https://img.shields.io/github/v/release/liu-cool-cmd/kdeconnect-no-mdns?label=Release&logo=github)](https://github.com/liu-cool-cmd/kdeconnect-no-mdns/releases/latest)
[![License: Apache-2.0](https://img.shields.io/badge/License-Apache%202.0-blue)](LICENSE)

## 为什么要做这个模块？

新版 KDE Connect Android（如 `v1.37.9`）已移除 mDNS 开关，服务启动后会无条件向系统 `NsdManager` 注册常驻的 `_kdeconnect._udp` 广播（`net=null`），并周期性申请 `kdeConnectMdnsMulticastLock`——即使你开启了**受信任网络**、配置了**固定 IP**，或者旧配置里留有 `mdns_enabled=false`，这个锁也始终不会释放。

只要这条 `NsdService` 广播挂着，手机连上任何 Wi-Fi（包括设备极多的公司/公共 Wi-Fi）时都会由系统持有 `Multicaster{NsdService uid=1000}`，从而关闭 Wi-Fi 芯片的硬件多播过滤，让局域网多播包在灭屏时频繁通过 `WLAN_CE_2` / `qcom_rx_wakelock` 唤醒主控 CPU。

而 KDE Connect 真正的数据同步（通知、剪贴板、传文件、远程控制）全部走**单播 TCP 1716**，普通家用路由器也默认放行无需多播锁的**原生 UDP 1716 广播自动发现**。

## 核心特点

- **外科手术级作用域**：仅 Hook `org.kde.kdeconnect_tp` 一个应用，不 Hook 系统框架，零权限、无桌面图标、无后台服务。
- **兼容官方正版**：无需自编译换包，继续使用 Google Play / F-Droid 官方版并正常自动更新。
- **功能完整无损**：原生 UDP 1716 局域网自动发现、固定 IP 直连、24 小时常连与灭屏同步均不受影响。
- **双防线 + 失效主动提醒（`v1.1.0`）**：
  - 主防线拦截 `MdnsDiscovery` 4 个生命周期方法。
  - 兜底防线在 KDE Connect 进程内 Hook Android 公开 SDK 接口 `NsdManager.registerService()` / `discoverServices()`（仅匹配 `_kdeconnect`），即使未来 KDE Connect 重构改名也能继续拦住 `NsdService` 多播锁。
  - 正常工作时彻底静默（`4/4` 正常、0 通知、不写本地配置）；一旦检测到主 Hook 失效或兜底触发，会在独立通知渠道（**KDE Connect No-mDNS Alerts**，可在系统通知设置里单独关闭、不影响 KDE Connect 自身通知）发出可划掉的告警（24 小时 / 重启后未修复重提、点击直达 Releases），并在打开 KDE Connect 界面时补一条简短 `Toast`。

## 使用前提

- Android 6.0+（`minSdk 23`），已安装 **Vector**、**LSPosed** 或兼容 Xposed API 82+ 的框架。
- 已安装官方 **KDE Connect**（`org.kde.kdeconnect_tp`）。

## 安装步骤

1. 前往 [Releases](https://github.com/liu-cool-cmd/kdeconnect-no-mdns/releases) 下载并安装 `kdeconnect-no-mdns-v1.1.0.apk`。
2. 打开 **Vector** / **LSPosed 管理器** → **模块** → 启用 **KDE Connect No-mDNS**。
3. 确认作用域已勾选 **KDE Connect**（`org.kde.kdeconnect_tp`，已通过 `xposedscope` 默认预设）。
4. 强行停止并重新打开 **KDE Connect**（或重启手机）。

## 生效验证

通过 ADB / Root 终端确认多播锁已彻底归零、TCP 1716 正常连接：

```bash
# 1. 确认不再持有 NsdService / kdeConnect 多播锁
adb shell dumpsys wifi | grep -A 6 "Dump of WifiMulticastLockManager"

# 2. 确认不再注册 _kdeconnect._udp 广播服务
adb shell dumpsys servicediscovery | head -n 20

# 3. 查看模块生效日志
adb logcat -d | grep KdeConnectNoMdns
```

<details>
<summary><strong>技术实现细节</strong></summary>

对 `org.kde.kdeconnect.backends.lan.MdnsDiscovery` 的 4 个无参生命周期方法进行空替换：

- `startAnnouncing()` — 阻止 `NsdManager.registerService()`（消除常驻的 `Multicaster{NsdService uid=1000}`）
- `stopAnnouncing()` — 保持对称退场，避免未注册异常
- `startDiscovering()` — 阻止周期性 `kdeConnectMdnsMulticastLock` 与 `NsdManager.discoverServices()`
- `stopDiscovering()` — 保持对称退场

`LanLinkProvider.broadcastUdpIdentityPacket(...)`、固定 IP 列表与 TCP 1716 连接全程不改动。

</details>

<details>
<summary><strong>从源码编译</strong></summary>

需要 JDK 11+ 与 Android SDK（`build-tools` + `platforms/android-*`），无需下载 Gradle：

```powershell
# Windows (PowerShell)
.\build.ps1
```

```bash
# Linux / macOS
./build.sh
```

输出产物：`build/kdeconnect-no-mdns-v1.1.0.apk` 与 `build/kdeconnect-no-mdns-v1.1.0.sha256`。

</details>

## 开源协议

基于 **Apache-2.0** 协议开源，详见 [LICENSE](LICENSE)。
