# Build and relink / 构建与重新链接

## Verified toolchain

Windows x64, PowerShell, Git for Windows with POSIX tools, JDK 25 for the Gradle daemon, Gradle 9.6.0, AGP 9.5.1 with built-in Kotlin, Android SDK platform 37, NDK 30.0.16248370 and CMake 3.22.1 with Ninja. Java source compatibility is 11. The target is arm64-v8a, Android API 24+, target SDK 37.

Use a short local checkout path without spaces and a separate Android SDK path without spaces for the FFmpeg shell build. Use a JDK selected by Android Studio or your shell. Configure `ANDROID_HOME` or supply an absolute SDK path to `-Sdk` and use an untracked `local.properties` for Gradle. Gradle will need its distribution and Maven artifacts on first use. The public source tree includes no machine-specific configuration.

```powershell
.\tools\Verify-Sources.ps1
.\tools\ffmpeg\build-android.ps1 -Sdk $env:ANDROID_HOME -Audio
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug --no-configuration-cache
```

If an archive is absent, `./tools/Verify-Sources.ps1 -FetchMissing` downloads the pinned URL and checks SHA-256. Review mismatches instead of accepting a new checksum. Use `-PosixBin` to select a complete Git for Windows `usr/bin` if auto-detection picks a reduced Git installation. FFmpeg configure performs several optional shell capability checks. Confirm the process exit status and five actual static libraries. Use the supplied Gradle wrapper. Output is `app/build/outputs/apk/debug/app-debug.apk`.

中文要点：Windows 下先配置 SDK 和 JDK，再运行上面的三条命令。原生库使用随附的原始源码。首次构建需要 Gradle 与 Maven 缓存或网络。务必传入 `-Audio`。如果 Git 精简环境缺少命令，可用 `-PosixBin` 指定完整的 POSIX 工具目录。Debug 与 Release 包名相同，签名不同。请使用测试设备或单独的测试应用 ID，避免覆盖正式安装和已有实验。

## Replace FFmpeg and relink

1. Work in a new checkout. Run the source verification step and the FFmpeg build once. This unpacks the archive into `build/ffmpeg-android-arm64-av/ffmpeg-8.1.3`. Edit the unpacked source there. For a replacement archive, update the filename, expected hash and version paths in the manifest, PowerShell script and app CMake configuration after reviewing the replacement license.
2. Re-run the script with `-Audio`. It reuses the unpacked tree and Make recompiles changed objects. For configure flag changes, use a fresh working copy and change the script before the initial configure. Keep the ABI and exported API compatible or adapt the JNI code accordingly.
3. Rebuild with `./gradlew.bat :app:assembleDebug --rerun-tasks --no-configuration-cache`. CMake links the five static archives and LibSRT into `libvideoanalyzer_srt.so`. The Debug variant exercises both video and audio. Build and sign your own APK for a device under your control. A private publisher key is unnecessary for relinking.
4. An independent install signed with another key cannot update the official package. Preserve data before testing. You can use a separate application ID for development. Redistribution must keep the corresponding source, notices and applicable permissions.

修改 FFmpeg 后可直接在上述解压目录重编，再用 Gradle 强制重新链接。如需更改 configure 选项，请在新的工程副本中先改脚本。允许用户为自身使用修改程序并为调试这些修改进行逆向工程。重新链接无需官方签名密钥。

## Signing a release

Use a keystore outside the checkout. Configure the following environment variable **names** or equivalent properties in your user-level Gradle properties. Never put their values in project files, screenshots, shell history or build logs.

| Environment | Gradle user property |
| --- | --- |
| VIDEOANALYZER_RELEASE_STORE_FILE | videoanalyzer.release.storeFile |
| VIDEOANALYZER_RELEASE_STORE_PASSWORD | videoanalyzer.release.storePassword |
| VIDEOANALYZER_RELEASE_KEY_ALIAS | videoanalyzer.release.keyAlias |
| VIDEOANALYZER_RELEASE_KEY_PASSWORD | videoanalyzer.release.keyPassword |

```powershell
.\gradlew.bat :app:assembleRelease :app:lintRelease --no-configuration-cache
Get-FileHash .\app\build\outputs\apk\release\VideoAnalyzer-2.1.0.apk -Algorithm SHA256
```

The release task requires all four inputs. Keep your signing identity stable across updates. Verify the signed APK with Android SDK Build Tools `apksigner verify --verbose --print-certs` and compare the public certificate fingerprint with the previous release. Do not publish the keystore or any passwords.

## Artwork and tests

The repository contains generated resources. To reproduce them with the supplied master, run `java -Djava.awt.headless=true tools/branding/BuildIcons.java` from the repository root. See [the verification record](testing.md) for host-side regression steps and open device checks.
