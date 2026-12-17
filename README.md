<p align="center"><img src="branding/videoanalyzer.png" width="124" alt="VideoAnalyzer"></p>

# VideoAnalyzer

**2.1.0 · First Public Release** · [中文说明](README_CN.md) · [Build](docs/build.md) · [Test record](docs/testing.md)

VideoAnalyzer turns an ARM64 Android phone into an SRT receiver or a one-to-many relay. It is designed for small streaming setups, network measurements and communication experiments. A sender and viewers can share a local network without a PC in the media path. The current UI is in Chinese.

## What it does

- Receive as a Listener or connect to a relay as a Caller. Copy the current Wi-Fi IPv4 or an SRT endpoint.
- Play H.264 video and AAC audio with FFmpeg software decoding, SurfaceView and AudioTrack.
- Forward the incoming SRT payload to independent downstream connections. Optionally preview locally and inspect or disconnect individual clients.
- Track throughput, RTT, loss, retransmissions, drops, buffering, playback rates and relay process usage. Record an experiment and export selected CSV files.

## Screenshots

<img src="screenshots/preview-1.5.1.png" width="46%" alt="Historical Android preview of a generated H.264 and AAC test signal"> <img src="screenshots/quality-1.5.0.png" width="46%" alt="Historical SRT metric plots after reception stopped">

Cropped Android device captures from 1.5.1 (synthetic test pattern) and 1.5.0 (network charts). Connection details were excluded. These show the earlier UI. See [2.1 icon previews](branding/icon-masks.png) and [verification status](docs/testing.md).

## Install and connect

1. Choose the signed `VideoAnalyzer-2.1.0.apk` from the release assets, compare its SHA-256 with the release checksum file and install it on **Android 7.0 or later, arm64-v8a**. An existing official install should upgrade in place if its signature matches. Export important experiments before switching builds.
2. Connect the sender and phones to a mutually reachable LAN. Allow local network access when prompted. Allow notifications to see the relay status. Check Wi-Fi client isolation and UDP firewall rules. The addresses below are documentation examples. Substitute the receiver's **current** Wi-Fi IPv4.
3. For direct reception, choose **接收模式 → Listener 监听**, keep the default bind address `0.0.0.0` and port `8890`, then tap **开始接收**. Point the sender in Caller mode at `srt://192.0.2.10:8890`. Use any path required by that sender's configuration only on the sender. The wildcard bind address cannot serve as a remote destination.
4. For a relay, choose **中继模式**, set distinct input and output ports (defaults 8890 and 8891) and tap **开始中继**. Send to the relay's input. Copy **复制完整 SRT 输出地址** on the relay. On each viewer choose **Caller 连接**, paste `srt://192.0.2.10:8891` and tap **连接并接收**. The app accepts a numeric IPv4 and port or a plain SRT URL without a stream path or query.
5. Open **质量监测** for live metrics. Under **实验记录**, create and start an experiment, stop it, select a CSV and choose an export location. Remove addresses and identifiers before sharing. Stop the relay explicitly when finished.

## Architecture

```text
SRT sender → LibSRT → bounded media input → FFmpeg demux
                   │                         ├─ H.264 CPU → swscale → SurfaceView
                   │                         └─ AAC CPU → swresample → AudioTrack
                   └─ relay queues → SRT viewers (Caller)
Kotlin UI and foreground relay service ↔ JNI metrics → experiment files → CSV
```

[Design and troubleshooting](docs/architecture.md) covers the 2.0.1 late-join logic, Wi-Fi binding and metric definitions. A completed handshake and increasing byte counts do not guarantee a decoded frame.

## Build from source

On Windows with the specified Android SDK, JDK and Git for Windows, start in a short checkout path. Set up the SDK location as described in [the complete build and relinking guide](docs/build.md).

```powershell
.\tools\Verify-Sources.ps1
.\tools\ffmpeg\build-android.ps1 -Audio -Sdk $env:ANDROID_HOME
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug --no-configuration-cache
```

The two source archives are included for offline native builds. Gradle needs its distribution and Maven dependencies. The published signing key is private. Use your own key for a custom build.

## Scope and history

- **1.0** introduced direct SRT playback. **1.5** added monitoring and experiment export. **2.0** added Caller reception and a one-to-many relay. **2.0.1** addressed late discovery of video and Wi-Fi network selection. **2.1.0** prepares the first public source tree, branded icons and clearer controls. See [changes](CHANGELOG.md).
- The supported lab path is unencrypted SRT carrying MPEG-TS with H.264 and optional AAC. Use a trusted LAN. This build has no SRT encryption, hardware decoding, transcoding or guaranteed end-to-end latency. Capacity depends on uplink bandwidth, device temperature and Wi-Fi airtime.
- Regular reception stops when its activity stops. Relaying runs as a foreground service. Device power management can interrupt it. Verify behavior on the actual phones before experiments.
- Development used AI assistance for coding, diagnosis, testing and documentation. Physical lab results and host simulations are reported separately.

## Licensing

Copyright © 2026 AFengNIE. Original application code and documentation use the [MIT license](LICENSE). AFengNIE authorizes distribution of the VA icon with VideoAnalyzer. See [third-party notices](THIRD_PARTY_NOTICES.md) for FFmpeg, Haivision SRT, AndroidX, Material, Kotlin and runtime components. Distribute the matching source and relinking instructions alongside every APK. [License review](docs/license-review.md) · [Release checklist](docs/release.md)
