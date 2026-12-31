# DualLink

DualLink is an Android app (Kotlin, Jetpack Compose, Material 3, minSdk 29) that keeps **Wi-Fi** and **mobile data** active at the same time — **no root, no Shizuku, no remote server**.

## What is included

- **Network Controller** (`network/NetworkController.kt`): Uses `ConnectivityManager.requestNetwork` to keep both `TRANSPORT_WIFI` and `TRANSPORT_CELLULAR` active, tracks live speed, latency, errors, active connections, and bytes used, and resolves DNS on the chosen network.
- **Local SOCKS5 Proxy** (`vpn/LocalSocks5Server.kt`): Listens on `127.0.0.1` (random port), supports IPv4, IPv6, and domain names, handles TCP `CONNECT` and UDP `ASSOCIATE`, and looks up app UIDs via `getConnectionOwnerUid`.
- **Modular Transport Layer** (`vpn/TunnelTransport.kt`): Every outbound socket is `protect()`ed and bound with `Network.bindSocket`. Includes a `UpstreamTransport` interface so a bonding server can be added later, and a `Tun2SocksEngine` interface for a native tun2socks library.
- **Connection Scheduler** (`scheduler/ConnectionScheduler.kt`): Scores networks using speed, latency, errors, and load. Keeps `(app, host)` affinity on the same network to avoid logouts, fails over on network loss, and rebalances when the network returns. Supports **Max speed**, **Stability**, and **Wi-Fi preferred** modes.
- **Per-App Rules** (`rules/AppRulesRepository.kt`): Supports **Both / Wi-Fi only / Mobile only / Excluded** (`addDisallowedApplication`), saved with DataStore. On first launch, asks the user to exclude banking, UPI, and game apps.
- **Multi-Network Download Manager** (`downloader/DualLinkDownloadManager.kt`): Splits files using HTTP `Range` requests across Wi-Fi and mobile data with dynamic chunk sizing, pause/resume, SHA-256 integrity checks, single-connection fallback when `Range` is unsupported, and accepts links shared from the browser.
- **UI & Foreground Service** (`MainActivity.kt`, `vpn/DualLinkVpnService.kt`): Start/Stop button, live speed per network and combined, latency, data used, optional data limit (off by default), battery optimization guide, per-app rules, downloads, and privacy-safe logs.

## Privacy

- No analytics, no tracking, no external servers.
- Logs never record URLs, headers, or traffic content.

## Important Honest Limitations

1. **Native `tun2socks` binary**: The `Tun2SocksEngine` bridge (`NativeTun2SocksBridge`) expects a compiled open-source native library (`libtun2socks.so`, e.g. from `xjasonlyu/tun2socks` or `heiher/hev-socks5-tunnel`) to be placed in `app/src/main/jniLibs/<abi>/libtun2socks.so`. Without that `.so` file, the VPN interface and local SOCKS5 proxy start cleanly, and the UI honestly reports that native packet forwarding is not bundled.
2. **Real phone testing**: No physical Android device was attached in the build environment, so real-phone tests (both networks active, cutting one network mid-transfer, DNS/IPv6 leak checks, and battery usage) were **not** executed here and must be run on your phone.

## Build and Test

```bash
gradle testDebugUnitTest assembleDebug
```

The signed debug APK is generated at:
`app/build/outputs/apk/debug/app-debug.apk`
