# LiquidVivo · OriginOS 液态玻璃适配

这里是 LiquidVivo 2.3.119（994）工作区的 OriginOS 场景适配源码。

- **系统界面**：OriginOS 7 控制中心和通知中心的原生材质、音量、描边、锁屏时钟和小组件、快捷键及 PIN 页材质。
- **桌面**：文件夹、Dock、小组件、负一屏、搜索、最近任务和卸载弹窗。
- **系统应用**：相册底部导航，以及时钟、文件管理、联系人等应用的玻璃适配。
- **设置和验证**：部分场景的 Compose 设置与中英文资源，以及面板半径、场景保护和经典控制中心归属的本地单元测试。

[独立渲染库](../glass-renderer)提供背景采样、折射、色散、模糊和高光。此目录是源码快照，生成完整应用还需接入 App 入口、完整设置与资源、libxposed 宿主和偏好桥接。旧版通用 SystemUI 控制器与赞助功能共用部分调用路径，尚待拆分。此快照未进行完整 APK 构建或真机验收。

## 许可证与来源

本目录按 [GNU GPL 3.0](LICENSE) 发布，Copyright (c) 2026 Sleep-jay。

- OS7 原生面板材质参考 [LuZe0y/FucSuperX](https://github.com/LuZe0y/FucSuperX/tree/e8d4ed18bf2a5838f8ec7df96e237cf469dd1b04) 的 ModuleEntry、GlassPaint 和 SystemGlass。LiquidVivo 使用 Kotlin 实现，并为自身宿主添加场景识别、参数缩放、设置重放和诊断。
- 相册底栏中的部分实现改编自 [liuran001/WeChat-LiquidGlass](https://github.com/liuran001/WeChat-LiquidGlass/tree/f2d40f4e40172aa6728cbc70485ca8cf727b930c)，保留了原有 [MIT 声明](licenses/WeChat-LiquidGlass-MIT.txt)和文件头。
