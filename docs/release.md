# 维护者发布清单

## GitHub 项目简介

**English**

VideoAnalyzer is a lightweight Android SRT receiver and one-to-many relay for live H.264/AAC playback, network monitoring and communication experiments with CSV export.

**中文**

VideoAnalyzer 是一款轻量级 Android SRT 接收与一对多中继应用，支持 H.264/AAC 实时软解播放、网络质量监测、通信实验记录与 CSV 导出。

## v2.1.0 首次发布

1. 在 GitHub Desktop 使用 **File → Add Local Repository** 选择已初始化的独立目录。核对当前分支为 `main`，首条提交为 `Initial release of VideoAnalyzer v2.1.0`，无未提交改动。检查作者与提交者均使用 GitHub 隐私邮箱。不要选择上级开发工程。
2. 发布前阅读 [测试记录](testing.md) 和 [许可清单](license-review.md)。建议完成 2.0.1 原位升级、Wi-Fi 与移动数据共存、Web Presenter 真实推流以及中继多机测试。未完成时可先选择 GitHub 的预发布标记并保留实测范围说明。
3. 由维护者手动发布审核过的仓库。创建 Release 草稿时，将 `v2.1.0` 标签指向制作附件的那次提交，填写 [中英文说明](release-notes-v2.1.0.md)。模板链接按 `AFengNIE/VideoAnalyzer` 与 `v2.1.0` 编写。如果仓库名称或标签有变化，请同步修改链接。
4. 同一 Release 上传 `VideoAnalyzer-2.1.0.apk`、`VideoAnalyzer-2.1.0-source.zip`、`SHA256SUMS.txt`。请保留明确标识的对应源码附件，其中收录两个原生组件的原始源码、应用源码和 [重新链接方法](build.md)。不要上传内部日志、开发备份、签名文件或用户配置。
5. 发布后以未登录用户身份检查 APK 和配套源码能否同时下载，并验证两个文件摘要。若需调整构建输入，请先重新构建、核验签名并重新制作对应源码和摘要。以后正式更新保持应用 ID 与签名证书一致，递增 versionCode。

## 校验附件

下载三个文件后在同一目录运行 PowerShell 命令。将结果与 SHA256SUMS.txt 和 [记录中的 APK 摘要](testing.md) 比较。

```powershell
Get-FileHash .\VideoAnalyzer-2.1.0.apk -Algorithm SHA256
Get-FileHash .\VideoAnalyzer-2.1.0-source.zip -Algorithm SHA256
Get-Content .\SHA256SUMS.txt
```
