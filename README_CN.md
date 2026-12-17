<p align="center"><img src="branding/videoanalyzer.png" width="124" alt="VideoAnalyzer"></p>

# VideoAnalyzer

**2.1.0 · 首次公开发行版** · [English](README.md) · [构建说明](docs/build.md) · [测试记录](docs/testing.md)

VideoAnalyzer 是面向 SRT 流媒体接收、中继分发、网络质量监测与通信实验的轻量级 Android 应用。手机可直接接收和播放推流，也可以充当中继，把同一条流转发给多台设备。局域网内无需电脑参与音视频传输。

## 核心功能

- 手机可作为 Listener 等待推流，或作为 Caller 主动连接中继。支持查看和复制当前 Wi-Fi IPv4 与完整 SRT 地址。
- FFmpeg 在 CPU 上解码 H.264 和 AAC，通过 SurfaceView 和 AudioTrack 播放，支持音量和静音。
- 中继独立管理各下游连接，支持本机预览、查看客户端状态及手动断开。
- 监测接收速率、RTT、丢失、重传、丢弃、缓冲、解码与渲染帧率。记录实验并按需导出 CSV。

## 软件截图

<img src="screenshots/preview-1.5.1.png" width="46%" alt="历史真机音视频预览，使用合成图样"> <img src="screenshots/quality-1.5.0.png" width="46%" alt="历史真机质量监测，已停止监听">

左图为 1.5.1 真机播放合成测试信号，右图为 1.5.0 真机停止监听后的质量曲线。两图均为历史界面局部，已裁去设备状态栏及网络地址。可另看 [2.1 图标裁切效果](branding/icon-masks.png) 和 [本版验证范围](docs/testing.md)。

## 安装和第一次连接

1. 在发布附件中选择正式签名的 `VideoAnalyzer-2.1.0.apk`，核对 SHA-256 后安装。要求 Android 7.0 及以上、arm64-v8a。已有同签名正式包可尝试直接覆盖，切换构建版本前请先导出重要记录。
2. 推流器、接收手机和中继手机需要局域网互通。按提示授予局域网访问权限，允许通知可查看中继状态。检查路由器是否开启客户端隔离、UDP 是否被拦截。下面的 `192.0.2.10` 仅作示例，请替换为目标手机当前 Wi-Fi IPv4。
3. **单机直收**。选择「接收模式 → Listener 监听」，保留绑定地址 `0.0.0.0` 和端口 `8890`，点击「开始接收」。推流器选择 Caller，目标填 `srt://192.0.2.10:8890`。如果设备原配置要求 `/live`，在推流器一侧保留该路径。只要求 IP 的输入框使用「复制 IPv4」。不要把 `0.0.0.0` 填给推流器。
4. **一对多中继**。中继手机进入「中继模式」，输入、输出端口分别设为 `8890`、`8891`，点击「开始中继」。推流器向中继输入端口发送。中继手机点击「复制完整 SRT 输出地址」。每台下游手机选择「Caller 连接」，粘贴 `srt://192.0.2.10:8891`，点击「连接并接收」。下游地址不要附加路径、密钥或查询参数。
5. **查看指标与导出**。进入「质量监测」查看实时数据。在「实验记录」创建实验，开始记录，结束后停止并选择 CSV 文件及保存位置。分享前检查地址和设备标识。使用完毕请主动停止中继。

## 系统架构

```text
推流器 → LibSRT → 有界输入缓冲 → FFmpeg 解复用
               │                   ├─ H.264 软解 → swscale → SurfaceView
               │                   └─ AAC 软解 → swresample → AudioTrack
               └─ 每客户端独立发送队列 → 下游 SRT Caller
Kotlin 界面与前台中继服务 ↔ JNI 采样 → 实验记录 → CSV
```

握手成功、接收字节增长和首帧显示是三个不同阶段。详见 [连接排查与指标定义](docs/architecture.md)。

## 从源码构建

在 Windows 上准备 Android SDK、JDK 和 Git for Windows，将工程放在较短的路径下。按 [构建与重新链接指南](docs/build.md) 配置 SDK，执行以下命令。

```powershell
.\tools\Verify-Sources.ps1
.\tools\ffmpeg\build-android.ps1 -Audio -Sdk $env:ANDROID_HOME
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug --no-configuration-cache
```

仓库随附两份经过校验的原生依赖源码。首次构建还需获取 Gradle 和 Maven 依赖。自建正式包需要自己的签名，项目正式私钥不随源码提供。

## 历史和限制

1.0 完成 SRT 音视频播放，1.5 加入监测与实验记录，2.0 加入 Caller 和一对多中继，2.0.1 改进中途接入时的视频发现和 Wi-Fi 选路。2.1.0 整理首个公开版本，加入品牌图标，改进操作提示。详见 [更新日志](CHANGELOG.md)。

- 实验链路采用明文 SRT、MPEG-TS、H.264 和可选 AAC。仅在可信局域网使用。当前没有 SRT 加密、硬件解码、转码和端到端延迟保证。
- 普通接收页面停止时会结束接收。中继通过前台服务运行，实际稳定性和并发能力取决于手机温度、系统电源管理、带宽及无线环境。
- 本项目使用 AI 辅助编码、排障、编写测试和文档。历史真机记录、电脑模拟结果与本版待验证项目分别列示。

## 开源许可

原创应用代码和文档由 AFengNIE 署名，采用 [MIT](LICENSE)。AFengNIE 已授权 VA 图标随 VideoAnalyzer 公开分发。FFmpeg、Haivision SRT、AndroidX、Material 和 Kotlin 等组件各有许可，见 [第三方声明](THIRD_PARTY_NOTICES.md)。分发 APK 时请同时提供对应源码和重新链接方法。另见 [许可审查](docs/license-review.md) 与 [发布清单](docs/release.md)。
