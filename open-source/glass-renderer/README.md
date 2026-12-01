# LiquidVivo 液态玻璃渲染库

这里是 LiquidVivo 2.3.119（994）工作区中的独立 Android 渲染库。代码包含背景采样、模糊、透镜折射、色散、边缘高光，以及锁屏时钟字形、快捷键和壁纸采样的渲染辅助实现。库输出供 Android 应用使用的 AAR。

需要 JDK 21 和 Android SDK Platform 37。Windows 下请将源码放在不含非 ASCII 字符的路径。从本目录运行 `gradlew.bat :liquidglass:assembleRelease`，macOS 或 Linux 使用 `./gradlew :liquidglass:assembleRelease`。本项目使用 API 33 及以上的 AGSL 透镜路径。

此目录的 LiquidVivo 自有代码按 [GPL-3.0-only](LICENSE) 发布。此前按 [MIT](../../licenses/MIT-legacy.txt) 发布的版本仍可按既有授权使用。库以 [Liquid-Glass-Android v2.0.11](https://github.com/QWEA0/Liquid-Glass-Android/tree/v2.0.11) 为基础，上游版权和 MIT 许可见 [LICENSE-QWEA0](liquidglass/LICENSE-QWEA0)。

完整应用、各 OriginOS 宿主的 Hook 和设置入口在此目录之外。此库的源码快照与正式版 APK 的源码对应关系未经过验证。
