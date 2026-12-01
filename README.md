# LiquidVivo

LiquidVivo 是面向 **vivo / iQOO 的 OriginOS 5、6、7** 的 LSPosed 模块与配套管理器。它把液态玻璃、磨砂、透明度和描边调节带到系统界面、桌面和部分系统应用。你可以按场景单独设置效果。

[下载 APK](https://github.com/Sleep-jay/LiquidVivo/releases/latest) · [更新日志](https://github.com/Sleep-jay/LiquidVivo/releases) · [公开源码](#公开源码) · [问题反馈](https://github.com/Sleep-jay/LiquidVivo/issues) · [Telegram](https://t.me/LiquidVivo)

## 系统适配

| 系统 | 适配内容举例 |
| --- | --- |
| **OriginOS 5** | 控制中心、通知卡片、锁屏和音量面板的模糊与玻璃效果，包含对较早的系统界面和插件的适配。 |
| **OriginOS 6** | 控制中心、通知中心、锁屏和原子岛的材质调节，以及桌面文件夹、Dock、小组件等场景。 |
| **OriginOS 7** | 适配系统原生液态玻璃，覆盖控制中心、通知中心、音量面板、锁屏、桌面、搜索、负一屏和最近任务等场景。 |

具体选项和效果随设备型号、ROM 与系统组件版本而异。安装后可以在管理器中查看当前环境、模块连接状态和作用域。

## 功能

- **系统界面** · 调整控制中心、通知中心、锁屏卡片、音量面板和系统弹窗。按场景提供模糊半径、透明度、折射、描边或颜色选项。
- **桌面和系统页面** · 调整文件夹、Dock、搜索按钮、小组件、负一屏、全局搜索、桌面长按弹窗和最近任务的材质，具体选项随系统版本提供。
- **锁屏** · 对时钟、小组件、底部快捷键、通知卡片和 PIN 键盘提供相应的玻璃适配。
- **系统应用** · 在支持的版本上，可调节相册、时钟、文件管理和联系人的部分底栏样式。
- **原子岛与状态栏** · 正式 APK 提供原子岛材质调节，通知上岛和状态栏自定义等功能按赞助权益开放。
- **管理器** · 查看框架连接、管理作用域、导出诊断，并可设置明暗主题、Monet 配色和界面缩放。

## 安装与使用

1. 从 [GitHub Releases](https://github.com/Sleep-jay/LiquidVivo/releases/latest) 的 **Assets** 下载以 `.apk` 结尾的安装包。
2. 在 LSPosed 中启用 LiquidVivo。模块使用 **libxposed API 102**。
3. 打开 LiquidVivo，在首页检查框架连接并按提示同步或授权作用域。
4. 在「界面」中进入对应场景调节材质。部分设置会在重新打开场景或宿主重载后生效。

反馈问题时，建议附上 **机型、OriginOS 版本、LiquidVivo 版本、问题场景和复现步骤**，并按需从 App 导出诊断。[提交 Issue](https://github.com/Sleep-jay/LiquidVivo/issues/new)

## 公开源码

| 内容 | 版本与范围 | 许可证 |
| --- | --- | --- |
| [早期 App 源码](https://github.com/Sleep-jay/LiquidVivo/tree/v1.7.5/LiquidVivo) | **1.7.5（51）**，包含早期管理器与 SystemUI 模糊功能。 | [MIT（历史标签）](https://github.com/Sleep-jay/LiquidVivo/blob/v1.7.5/LICENSE) |
| [独立液态玻璃渲染库](https://github.com/Sleep-jay/LiquidVivo/tree/codex/liquidvivo-open-source/open-source/glass-renderer) | 来自 **2.3.119（994）** 工作区，包含背景采样、模糊、透镜、色散和边缘高光，可独立构建 Android AAR。 | GPL-3.0，保留上游 MIT 声明 |
| [OriginOS 液态玻璃适配](https://github.com/Sleep-jay/LiquidVivo/tree/codex/liquidvivo-open-source/open-source/originos-effects) | 来自 **2.3.119（994）** 工作区，包含控制中心、通知中心、锁屏、桌面和部分系统应用的适配源码，以及部分设置资源。 | GPL-3.0，保留各上游声明 |

安装包和每版更新说明见 [GitHub Releases](https://github.com/Sleep-jay/LiquidVivo/releases)。渲染库和 OriginOS 适配源码可通过上表按目录浏览，版本和许可证也列在表中。

## 许可证

Copyright (c) 2026 Sleep-jay.

本项目当前公开源码中的 LiquidVivo 自有代码按 [GNU General Public License v3.0](LICENSE)（GPL-3.0-only）发布。第三方代码的版权及许可声明见对应文件和目录。

如果你基于受 GPL-3.0 覆盖的代码修改或制作衍生版本，并向他人分发，请保留版权及许可声明，按 GPL-3.0 分发受许可约束的衍生作品，并按许可证要求提供该版本的对应源码。私人修改可以自行保留，独立实现同类效果也可以自行选择许可。

此前按 [MIT](licenses/MIT-legacy.txt) 发布的版本，其既有授权仍然有效。

## 赞助

如果 LiquidVivo 对你有帮助，欢迎支持后续的设备测试、问题修复和功能开发。

| 支付宝 | 微信支付 |
| --- | --- |
| ![支付宝赞助二维码](docs/sponsor/alipay.jpg) | ![微信支付赞助二维码](docs/sponsor/wechat.jpg) |
