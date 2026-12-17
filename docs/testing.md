# 2.1.0 验证记录 · 2026-12-17

## 电脑构建与静态检查

| 检查 | 结果 |
| --- | --- |
| 原工程 | Debug、Release 与 Debug AndroidTest APK 构建成功。设备测试 APK 只完成编译。 |
| 单元测试 | 9 项通过，0 失败。覆盖计数回退、断开与会话重置、CSV、IPv4、SRT 地址、单核 CPU 口径、吞吐率、窗口宽高决策。 |
| Android Lint | Debug、Release 各 0 错误、138 警告。130 条为 SetTextI18n，另有按钮样式、依赖版本、自定义视图构造、应用级引用、唤醒锁超时与旧依赖 Lint 检查兼容提示。未全局屏蔽警告。 |
| 身份 | com.example.videoanalyzer，2.1.0，versionCode 9，minSdk 24，targetSdk 37，arm64-v8a。APK Signature Scheme v2 校验通过，签名证书 SHA-256 与 2.0.1 相同。ZIP 对齐校验通过，JNI 的 LOAD 段对齐为 0x4000。 |
| 独立工程 | 不使用原工程 local.properties。随附的两个源码包 SHA-256 通过，重新编译的 FFmpeg 五个静态库与原构建逐个哈希一致。独立目录离线构建 Debug、Release，执行 9 项单元测试和两种 Lint 成功，使用本机已缓存的 Gradle 与 Maven 依赖。 |
| 图标 | 检查 5 档 48、72、96、144、192 px 传统图标和相应 108 dp 自适应层，圆形、圆角矩形、单色及 24/48 px 通知预览见 [裁切示意](../branding/icon-masks.png)。这是工程遮罩预览。 |

正式署名包与前一份 2.1.0 测试交付包各有 814 个文件条目，按区分大小写的完整路径比较解压内容。812 个条目完全一致，变更仅限 `assets/licenses/MIT.txt` 和 `assets/licenses/NOTICE.txt`。两份包的 DEX、原生库、清单及界面资源一致。构建目录、工具环境和 ELF Build ID 等因素会影响独立重建的摘要，项目不承诺逐字节可重现。

| 发布包 | 字节 | SHA-256 |
| --- | ---: | --- |
| VideoAnalyzer-2.1.0.apk | 8,012,633 | `9912a96a073b8b540dca49d099f176b4d60d6fbfe311a86543cf6002e704cc1c` |

FFmpeg 构建所用精简 POSIX 环境提示 chmod、ln 和 pkg-config 不可用，部分上游 C 文件有编译器警告。构建返回成功且产物对比通过。建议使用完整 Git for Windows 工具环境。旧版本依赖未因警告擅自升级。

## 本机 LibSRT 回环模拟

本轮复用此前编译的 Windows relay_bench 与合成 MPEG-TS 输入。2.1.0 没有改动主机测试所用 relay_engine.cpp 和 relay_engine.h。测试通过真实 LibSRT 回环 socket 比较输入和输出字节，绕过 Android 页面、设备无线链路及手机解码。

| 场景 | 观测结果 |
| --- | --- |
| 1、3、5 路分发 | 每路 594,268 字节，字节比对均通过 |
| 退出、重连、操作员断开、先接入再推流 | 其余接收端字节校验通过 |
| 中途接入 | 两路各 396,179 字节通过比对。主机 FFprobe 读到 H.264 640×360 共 299 帧、AAC 276 帧。 |
| 慢客户端 | 触发 client_queue_limit，另外两路比对通过 |
| 三路持续运行 | 60.28 秒，输入 15,728,640 字节，输出合计 47,185,920 字节，逐字节校验通过。主机进程峰值工作集 23,105,536 字节。 |

工具输出含非阻塞 accept 暂无待接连接的提示，套件最终返回 host_socket_suite=PASS。重现时使用有 C++17 编译环境的主机和空闲回环端口。Windows 可在带编译器的开发者终端中执行以下命令，替换 FFmpeg 工具位置。重新生成的图样与本轮已有素材长度可能不同，不应要求相同帧数。

```powershell
.\tools\ffmpeg\make-av-fixture.ps1 -Ffmpeg (Get-Command ffmpeg.exe).Source
cmake -S tools/relay -B build/bench -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build/bench --target relay_bench
.\build\bench\relay_bench.exe suite build/av-test/h264-aac-sync.ts 18990 18991 60 build/bench/join.ts
ffprobe -v quiet -count_frames -show_entries stream=codec_name,nb_read_frames,width,height -of compact build/bench/join.ts
```

## 历史结果和待验收项

此前版本曾在 Redmi K70 Pro 上验证 Web Presenter 4K 的 1080p50 软解播放，并在 2.0.0 实验中接入最多三台下游手机。2.0.1 的 30 次随机加入为主机模拟测试。以上均为历史记录。README 中的界面截取自旧版真机测试，视频为合成图样。

本轮 ADB 未发现在线真机。以下项目需在真实设备完成，不能据编译、图标示意图或主机回环判为通过。

- [ ] 2.0.1 原位升级至 2.1.0 后实验记录可读，导出 CSV 正常。
- [ ] 默认、圆形与主题启动图标、应用管理页、前台中继通知和通知权限。
- [ ] 小屏、大字体、横竖屏切换、键盘弹出、Surface 重建、音量与静音。
- [ ] 核对实际 Wi-Fi IPv4 和剪贴板，测试关闭或开启移动数据、无公网 Wi-Fi 与切换网络。
- [ ] Web Presenter 实际 H.264/AAC 播放、接收前后加入、三个下游、重连与停止后重启，记录识别耗时和首帧。
- [ ] 长时间运行的温升、内存、耗电、音画同步和中继服务停止后的资源释放。
