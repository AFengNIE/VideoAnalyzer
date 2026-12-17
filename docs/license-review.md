# VideoAnalyzer 2.1.0 许可审查

本文记录发布材料与构建核对结果。专利、商业分发及具体地区的适用要求需另行评估。

## 署名和许可范围

原创应用代码、构建脚本和文档采用 [MIT](../LICENSE)，版权署名为 © 2026 AFengNIE。再分发时保留版权和许可声明。AFengNIE 已授权 VideoAnalyzer 的 VA 品牌图标随本项目公开分发。该授权不代表对其他产品的背书或商标转让。第三方源码、工具和许可声明各自保留上游条款。本项目使用 AI 辅助开发。

## 固定依赖与实际链接

- **Haivision SRT 1.5.7**。上游提交 `899348d8318eb9a3c5a5b6ec43c4a1114288773a`，工程从原始归档构建静态库，关闭加密。参照 [Mozilla MPL 2.0 FAQ](https://www.mozilla.org/en-US/MPL/2.0/FAQ/) 与 [MPL 条文](../app/src/main/assets/licenses/MPL-2.0.txt) 第 3 节，保留受覆盖文件的源代码、许可和声明，告知用户如何获取。与其他独立文件组合时，原创应用文件可另行授权。上游 UDT 代码另有伊利诺伊大学 BSD 条款，已随 APK 提供。以后若改动上游文件，要一并提供这些文件的对应修改源码。
- **FFmpeg 8.1.3**。实际生成的 config.h 显示 LGPL version 2.1 or later，GPL、VERSION3、NONFREE、MEDIACODEC 均为 0。仅启用 h264 和 aac 解码器，静态链接 avformat、avcodec、swresample、swscale、avutil。构建开关见 [脚本](../tools/ffmpeg/build-android.ps1)。用于生成样片的主机 FFmpeg 和 libx264 不打包进应用。
- **JNI**。应用将上述静态库和 C++ 运行库链接进 `libvideoanalyzer_srt.so`。ELF 动态依赖实测只有 libandroid、liblog、libm、libdl、libc。一个 JNI 共享对象内部包含静态 FFmpeg，用户不能靠替换单个独立 FFmpeg 动态库完成修改。
- **Android/JVM**。详细的 [Release 依赖清单](../app/src/main/assets/licenses/runtime.txt) 含版本约束与传递依赖，含 AndroidX Activity 1.13.0、AppCompat 1.6.1、Core KTX 实际解析为 1.18.0、ConstraintLayout 2.1.4、Material 1.10.0、Kotlin stdlib 2.2.10、coroutines 1.9.0 等。保留 Apache-2.0、LLVM Exceptions、Gradle Wrapper 声明与适用的上游许可。详见 [第三方声明](../THIRD_PARTY_NOTICES.md)。

## 随 APK 交付哪些文件

1. 采用 [LGPL 2.1](../app/src/main/assets/licenses/LGPL-2.1.txt) 第 4、6(a) 节的源码交付路径，按第 6(d) 节在同一下载位置提供等效源码访问。APK 同一发布页提供 `VideoAnalyzer-2.1.0-source.zip`，包含完整应用、JNI、对应 FFmpeg 和 SRT 原始归档与校验值、构建配置和[重新链接步骤](build.md)。保持源码可下载，不只提供上游首页。每次更改依赖、链接方式或签发修订包后都需重新核对并归档。
2. 对照 [FFmpeg 分发指南](https://ffmpeg.org/legal.html)，在下载页明确声明使用 FFmpeg 及其许可，放上匹配源码的实际下载链接。APK 内在「关于 VideoAnalyzer 与开源许可」中提供全文、补充署名和源码获取说明。允许用户为自身使用修改程序、为调试修改逆向工程以及重新链接。不得加上相冲突的用户条款。
3. 改动版本无需原发布私钥即可自行编译和安装。保管好原签名密钥，避免用其他身份的证书签发同名升级包。源码交付无须披露密钥、密码、私有实验数据或个人 SDK 路径。
4. H.264、AAC 等技术的专利问题与源码许可分开处理。公开前确认分发地区及使用场景。公开前复查上游安全公告和对应修复，尤其是接收不可信媒体的风险。本轮没有升级任何依赖。
