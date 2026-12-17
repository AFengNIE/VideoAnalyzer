# Third-party software

The project MIT license covers original application code and documentation. The following components keep their own terms. The application ships these [license texts and notices](app/src/main/assets/licenses/) under the in-app license menu.

| Component | Use and applicable terms | Corresponding source or notice |
| --- | --- | --- |
| [FFmpeg 8.1.3](https://ffmpeg.org/) | Unmodified source, LGPL-2.1-or-later build. Five static libraries in the JNI shared object. | [Source archive](third_party/ffmpeg/ffmpeg-8.1.3.tar.xz) · [hash and URL](third_party/ffmpeg/source.json) · [LGPL](app/src/main/assets/licenses/LGPL-2.1.txt) |
| [Haivision SRT 1.5.7](https://github.com/Haivision/srt/releases/tag/v1.5.7) | MPL-2.0, static. Includes UDT code under University of Illinois BSD terms. | [Source archive](third_party/libsrt/srt-v1.5.7.zip) · [commit and hash](third_party/libsrt/source.json) · [MPL](app/src/main/assets/licenses/MPL-2.0.txt) |
| [AndroidX](https://developer.android.com/jetpack/androidx), [Material Components](https://github.com/material-components/material-components-android), [Kotlin](https://github.com/JetBrains/kotlin), kotlinx.coroutines, JetBrains annotations, JSpecify, Guava listenablefuture | Apache-2.0. Some artifacts are version constraints or compile-time annotations. | [Resolved release dependency graph coordinates](app/src/main/assets/licenses/runtime.txt) · [Apache 2.0](app/src/main/assets/licenses/Apache-2.0.txt) |
| LLVM / libc++ from Android NDK 30.0.16248370 | Static C++ runtime, Apache-2.0 with LLVM Exceptions and upstream notices. | [LLVM terms](app/src/main/assets/licenses/LLVM.txt) |
| Gradle Wrapper 9.6.0 | Build tooling, Apache-2.0. | [Gradle notice](gradle/NOTICE.txt) · [Apache 2.0](app/src/main/assets/licenses/Apache-2.0.txt) |

This software is based in part on the work of the Independent JPEG Group. [Additional notices](app/src/main/assets/licenses/NOTICE.txt) include UDT and the permissive notices from relevant FFmpeg compilation dependencies. Upstream archives retain their original license files. Host FFmpeg executables used to create test patterns, test media, the Android SDK and signing credentials are excluded from this distribution.

The release must include the exact matching application source, native archives and build scripts. Users may modify the application for their own use, reverse engineer it to debug those changes, and relink with modified FFmpeg. See [build instructions](docs/build.md) and [distribution review](docs/license-review.md). AFengNIE authorizes distribution of the VA artwork with VideoAnalyzer. No endorsement or exclusive brand rights are granted.
