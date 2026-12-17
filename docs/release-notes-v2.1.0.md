# VideoAnalyzer v2.1.0 · First Public Release / 首次公开发布

## English

An ARM64 Android phone can receive an SRT stream directly or relay it to multiple viewers on a local network. VideoAnalyzer also records network and playback measurements for communication experiments. The app interface is in Chinese.

- Receive as a Listener or Caller. Copy Wi-Fi IPv4 addresses and distinct relay input and output endpoints.
- Play H.264 video and AAC audio through FFmpeg software decoding, SurfaceView and AudioTrack.
- Monitor throughput, round-trip time, loss, retransmissions, buffering and playback rates. Export experiment records as CSV.
- This release brings the VA icon, clearer startup and error messages, responsive controls and a per-core CPU scale. It retains the 2.0.1 late-join and Wi-Fi selection fixes.

**Install** on Android 7.0 or later, arm64-v8a. The signed APK keeps the 2.0.1 signing identity and package ID, with version code 9. Back up important experiments before upgrading. Use a trusted LAN. This build does not support encrypted SRT. The default relay ports are UDP 8890 for input and 8891 for output.

**Verification** included nine passing unit tests and a Windows LibSRT loopback suite with simulated MPEG-TS input. Three receivers passed byte comparison over 60 seconds. This release still needs Android device upgrade, launcher, real Wi-Fi and Web Presenter verification. Previous device tests are documented separately. AI assisted development, testing and documentation.

## 中文

VideoAnalyzer 让一部 Android 手机直接接收 SRT 推流，也可作为局域网中继向多台设备分发同一条流。应用支持网络与播放监测、通信实验记录和 CSV 导出。

- 支持 Listener 与 Caller，可分别复制 Wi-Fi IPv4、中继输入地址和输出地址。
- 通过 FFmpeg 在 CPU 上解码 H.264 视频和 AAC 音频，使用 SurfaceView 和 AudioTrack 播放。
- 监测速率、往返时间、丢失、重传、缓冲和播放帧率。进程 CPU 按单核满载 100% 计算。
- 本版加入 VA 正式图标，改进小屏布局和媒体初始化提示，保留 2.0.1 的中途接入与 Wi-Fi 选路修复。

**安装要求**为 Android 7.0 及以上、arm64-v8a。正式包沿用 2.0.1 的应用 ID 和签名证书，版本号为 9。升级前建议导出重要实验。当前使用未加密 SRT，请在可信局域网中运行。中继默认输入端口为 UDP 8890，输出端口为 UDP 8891。

**验证范围**包括 9 项单元测试及基于合成 MPEG-TS 的 Windows 本机 LibSRT 回环测试。三路持续 60 秒通过字节比对。本版仍需验证真机覆盖安装、系统图标、实际 Wi-Fi 与 Web Presenter 联调。历史真机结果已单列。本项目使用 AI 辅助编码、测试与文档编写。

## Downloads / 发布附件

- [Signed Android APK · 正式签名安装包](https://github.com/AFengNIE/VideoAnalyzer/releases/download/v2.1.0/VideoAnalyzer-2.1.0.apk)
- [Complete corresponding source · 完整对应源码](https://github.com/AFengNIE/VideoAnalyzer/releases/download/v2.1.0/VideoAnalyzer-2.1.0-source.zip)
- [SHA-256 checksums · 两份附件的校验值](https://github.com/AFengNIE/VideoAnalyzer/releases/download/v2.1.0/SHA256SUMS.txt)

APK SHA-256 `9912a96a073b8b540dca49d099f176b4d60d6fbfe311a86543cf6002e704cc1c`

## Licenses / 开源许可

© 2026 AFengNIE. MIT for original application code and documentation. AFengNIE authorizes distribution of the VA icon with VideoAnalyzer.

This application statically links [FFmpeg 8.1.3](https://ffmpeg.org/) under LGPL-2.1-or-later and [Haivision SRT 1.5.7](https://github.com/Haivision/srt/releases/tag/v1.5.7) under MPL-2.0. The [matching source package](https://github.com/AFengNIE/VideoAnalyzer/releases/download/v2.1.0/VideoAnalyzer-2.1.0-source.zip) includes upstream archives, notices and build scripts. See [relinking instructions](https://github.com/AFengNIE/VideoAnalyzer/blob/v2.1.0/docs/build.md). You may modify the application for your own use and reverse engineer it to debug those modifications.

原创应用代码与文档采用 MIT，VA 图标已获授权随项目公开分发。FFmpeg 与 LibSRT 静态链接至 JNI 库，适用各自许可。对应源码包包含原生依赖源码、许可、构建脚本及重新链接说明。允许为自身使用修改程序并为调试修改进行逆向工程。
