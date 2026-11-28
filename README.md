# HwightLAN — Virtual LAN VPN for Minecraft Java Co-op (Android, No Root)

**HwightLAN** is an Android Virtual LAN application (similar to Radmin VPN, **no Root required** using standard Android `VpnService`) paired with a zero-dependency Node.js 20+ **Coordination & UDP Relay Server**. It places 2 or more Android devices on different networks (Wi-Fi / 4G / 5G) into the same virtual `10.66.0.0/24` LAN room to play **Minecraft Java Edition Co-op** (PojavLauncher, Zalith Launcher, Fold Craft Launcher).

## Highlights
- **Virtual Room & IP Allocation (`10.66.0.0/24`)**: 6-char room codes, optional password, Host `10.66.0.1`, members `10.66.0.2+`, real-time Ping (`ms`) & `P2P Trực tiếp` / `Qua Relay` status.
- **Layer-3 `VpnService` + Split Tunneling**: MTU `1280` + TCP SYN MSS Clamping (`1240`), routes ONLY `10.66.0.0/24` and `224.0.2.60/32` through TUN; normal Internet traffic (Microsoft auth, skins, Discord) bypasses VPN.
- **NAT Traversal + AES-256-GCM**: Automatic UDP Hole Punching with zero-drop UDP Relay fallback and end-to-end room encryption.
- **Minecraft Java "Open to LAN" Optimization**: Intercepts `224.0.2.60:4445` broadcasts on Host and injects forged-source (`10.66.0.1`) Layer-3 IPv4/UDP packets into Client TUN for automatic Multiplayer discovery + 1-tap `IP:Port` copy for Direct Connection.
- **Anti-Kill Foreground Service**: Android 8–15 (`minSdk 26`, `targetSdk 35`) `specialUse` foreground notification with quick Disconnect action, Battery Optimization exemption prompt, and Wi-Fi ↔ 4G handover survival.

## Quick Start

### 1. Run Coordination & Relay Server (Node.js 20+)
```bash
cd server
node src/index.js
```
Open TCP `8080` (WebSocket `/ws` + `/health`) and UDP `41820` (NAT Discovery & Relay).

### 2. Build Android APK
```bash
cd android
./gradlew assembleDebug
```
Output APK: `android/app/build/outputs/apk/debug/app-debug.apk`.
