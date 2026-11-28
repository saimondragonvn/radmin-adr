# Changelog

All notable changes to this project are automatically versioned and security-verified by **GitHub Vault Guard**.

## [v1.4.3] — 2026-11-28 21:53:49
- **Release**: `v1.4.3 — Toi-uu-do-tre-sau-zero-alloc (2026-11-28)`
- **Level / Type**: `PATCH` / `perf` (from `v1.4.2`)
- **Summary**: Toi uu do tre sau: Zero-Alloc AES-GCM, Anti-Bufferbloat 64KB, tach Binder IPC khoi UDP-RT, nhip chong ngu Wi-Fi 150ms (80 B/s) va Dua da duong IPv6/IPv4
- **Diff Stat**: `9 files changed, 477 insertions(+), 135 deletions(-)`
- **Key Files**:
- ~ `android/app/build.gradle.kts` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/MainActivity.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/model/RoomModels.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/network/RoomCrypto.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/network/TunnelEngine.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/network/WireProtocol.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/service/HwightVpnService.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/ui/screens/RoomScreen.kt` (modified)
- ~ `android/app/src/test/java/com/hwightlan/app/network/PacketAndProtocolTest.kt` (modified)

## [v1.4.2] — 2026-11-28 21:45:41
- **Release**: `v1.4.2 — Toi-uu-chong-nhay-ping-300-500ms (2026-11-28)`
- **Level / Type**: `PATCH` / `perf` (from `v1.4.1`)
- **Summary**: Toi uu chong nhay Ping 300-500ms: khoa WIFI_MODE_FULL_LOW_LATENCY, luong uu tien URGENT_DISPLAY (-8), WMM QoS DSCP-EF va Ping 1s tuc thi
- **Diff Stat**: `5 files changed, 119 insertions(+), 65 deletions(-)`
- **Key Files**:
- ~ `android/app/build.gradle.kts` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/model/RoomModels.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/network/TunnelEngine.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/service/HwightVpnService.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/ui/screens/RoomScreen.kt` (modified)

## [v1.4.1] — 2026-11-28 21:35:18
- **Release**: `v1.4.1 — Nang-cap-turbo-p2p-engine-dual-stack (2026-11-28)`
- **Level / Type**: `PATCH` / `perf` (from `v1.4.0`)
- **Summary**: Nang cap Turbo P2P Engine: Dual-Stack IPv6 Toan cau, Synchronized Punch Burst va IPv4 Port-Stride Spray keo Ping tu 200ms xuong 10-35ms
- **Diff Stat**: `9 files changed, 393 insertions(+), 154 deletions(-)`
- **Key Files**:
- ~ `android/app/build.gradle.kts` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/model/RoomModels.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/network/ControlPlaneClient.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/network/StunClient.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/network/TunnelEngine.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/service/HwightVpnService.kt` (modified)
- ~ `android/app/src/test/java/com/hwightlan/app/network/PacketAndProtocolTest.kt` (modified)
- ~ `cloudflare-worker/src/index.js` (modified)
- ~ `server/src/roomManager.js` (modified)

## [v1.4.0] — 2026-11-28 21:23:36
- **Release**: `v1.4.0 — Gan-cung-server-vinh-vien-cloudflare-workers (2026-11-28)`
- **Level / Type**: `MINOR` / `feat` (from `v1.3.0`)
- **Summary**: Gan cung Server vinh vien Cloudflare Workers hwightlan-server.giahoai.workers.dev vao APK choi khac mang 24/7
- **Diff Stat**: `4 files changed, 35 insertions(+), 21 deletions(-)`
- **Key Files**:
- ~ `android/app/build.gradle.kts` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/MainActivity.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/model/RoomModels.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/network/ServerAutoDiscovery.kt` (modified)

## [v1.3.0] — 2026-11-28 21:14:21
- **Release**: `v1.3.0 — Them-cloudflare-workers-sqlite-durable-object-server (2026-11-28)`
- **Level / Type**: `MINOR` / `feat` (from `v1.2.0`)
- **Summary**: Them Cloudflare Workers SQLite Durable Object server vinh vien cho HwightLAN (khong ngu dong, WebSocket Hibernation, WSS Binary Relay)
- **Diff Stat**: `1 file changed, 3 insertions(+), 1 deletion(-)`
- **Key Files**:
- + `cloudflare-worker/` (added)
- ~ `.gitignore` (modified)

## [v1.2.0] — 2026-11-28 21:00:25
- **Release**: `v1.2.0 — Nang-cap-hwightlan-choi-khac-mang-wi (2026-11-28)`
- **Level / Type**: `MINOR` / `feat` (from `v1.1.0`)
- **Summary**: Nang cap HwightLAN choi khac mang Wi-Fi/4G/5G: Google STUN P2P, WSS Binary Relay cong 443, Render Blueprint va Auto-Failover Cloud Public
- **Diff Stat**: `12 files changed, 485 insertions(+), 172 deletions(-)`
- **Key Files**:
- + `android/app/src/main/java/com/hwightlan/app/network/StunClient.kt` (added)
- + `render.yaml` (added)
- ~ `android/app/build.gradle.kts` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/MainActivity.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/model/RoomModels.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/network/ControlPlaneClient.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/network/ServerAutoDiscovery.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/network/TunnelEngine.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/service/HwightVpnService.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/ui/screens/RoomScreen.kt` (modified)
- ~ `android/app/src/test/java/com/hwightlan/app/network/PacketAndProtocolTest.kt` (modified)
- ~ `server/src/index.js` (modified)
- ~ `server/src/wsServer.js` (modified)
- ~ `server/test/server.test.js` (modified)

## [v1.1.0] — 2026-11-28 20:19:27
- **Release**: `v1.1.0 — Them-tinh-nang-tu-dong-nhan-dien (2026-11-28)`
- **Level / Type**: `MINOR` / `feat` (from `v1.0.0`)
- **Summary**: Them tinh nang tu dong nhan dien va tu chuyen doi Server LAN qua UDP Broadcast DISCOVER va Auto-Failover
- **Diff Stat**: `10 files changed, 282 insertions(+), 10 deletions(-)`
- **Key Files**:
- + `android/app/src/main/java/com/hwightlan/app/network/ServerAutoDiscovery.kt` (added)
- ~ `android/app/build.gradle.kts` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/MainActivity.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/network/ControlPlaneClient.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/network/WireProtocol.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/service/HwightVpnService.kt` (modified)
- ~ `android/app/src/main/java/com/hwightlan/app/ui/screens/HomeScreen.kt` (modified)
- ~ `android/app/src/test/java/com/hwightlan/app/network/PacketAndProtocolTest.kt` (modified)
- ~ `server/src/index.js` (modified)
- ~ `server/src/protocol.js` (modified)
- ~ `server/test/server.test.js` (modified)

## [v1.0.0] — 2026-11-28 19:59:34
- **Release**: `v1.0.0 — Initial Release`
- **Level / Type**: `INITIAL` / `feat` (Initial Baseline)
- **Summary**: Khoi tao HwightLAN Android VpnService Virtual LAN va Node.js Coordination Relay Server cho Minecraft Java Co-op
- **Diff Stat**: `56 initial project files`
- **Key Files**:
- + `.gitignore` (added)
- + `README.md` (added)
- + `android/.gradle/8.8/checksums/checksums.lock` (added)
- + `android/.gradle/8.8/checksums/md5-checksums.bin` (added)
- + `android/.gradle/8.8/checksums/sha1-checksums.bin` (added)
- + `android/.gradle/8.8/dependencies-accessors/gc.properties` (added)
- + `android/.gradle/8.8/executionHistory/executionHistory.bin` (added)
- + `android/.gradle/8.8/executionHistory/executionHistory.lock` (added)
- + `android/.gradle/8.8/fileChanges/last-build.bin` (added)
- + `android/.gradle/8.8/fileHashes/fileHashes.bin` (added)
- + `android/.gradle/8.8/fileHashes/fileHashes.lock` (added)
- + `android/.gradle/8.8/fileHashes/resourceHashesCache.bin` (added)
- + `android/.gradle/8.8/gc.properties` (added)
- + `android/.gradle/buildOutputCleanup/buildOutputCleanup.lock` (added)
- + `android/.gradle/buildOutputCleanup/cache.properties` (added)
- + `android/.gradle/buildOutputCleanup/outputFiles.bin` (added)
- + `android/.gradle/file-system.probe` (added)
- + `android/.gradle/vcs-1/gc.properties` (added)
- + `android/app/build.gradle.kts` (added)
- + `android/app/proguard-rules.pro` (added)
- ... and 36 additional file(s)