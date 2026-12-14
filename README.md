# 弈算

基于 [Pikafish](https://github.com/official-pikafish/Pikafish)（NNUE）与 [VinXiangQi](https://github.com/Vincentzyx/VinXiangQi) ONNX 模型的中国象棋 AI 助手，采用 Kotlin Gradle 多模块共享核心，提供 **Android 独立版** 与 **Windows 桌面版**。

> [!WARNING]
> 本项目仅供学习研究、人机对弈与棋局分析使用。**禁止用于线上对局作弊**，这既违反各平台协议，也违反 [NNUE-License](engine/NNUE-License.md)。一切后果由使用者自行承担。

## 核心特性

- **通用识别**：YOLO ONNX 自动定位 9×10 透视棋盘与 14 类棋子，支持任意开局/残局与红黑阵营自动判断
- **强棋力与精准评估**：Pikafish 多线程搜索 + 官方 `UCI_ShowWDL` 胜率模型，传递着法历史规避长将判负
- **双模式与高容错**：支持「自动落子」与「仅显示推荐」；兼容悔棋、秒应与特效遮挡，切出对局页面自动中止点击并降频省电
- **统一架构**：`:core` 共享全部核心逻辑，`:app`（Android）与 `:desktop`（Windows）仅保留轻量平台层与界面

## Android 独立版

要求 Android 15+（`minSdk 35`，`arm64-v8a`，16KB 页对齐）。

1. 授予「悬浮窗权限」与「后台无限制」（放行电池优化）
2. 二选一开启控制通道：**Stellar / [Shizuku](https://github.com/RikkaApps/Shizuku)** 或 **无障碍服务**
3. 调整参数后点击「启动悬浮窗」，切入象棋对局点「开始」

构建：`.\gradlew.bat :core:test :app:assembleDebug`

## Windows 桌面版

要求 Windows 10/11 x64，手机开启 USB 调试（小米需另开「USB 调试（安全设置）」）。

- **直接运行（免安装 Java）**：从 [Releases](../../releases) 下载压缩包解压后直接双击 `Yisuan.exe`
- **从源码运行/打包**：需 JDK 17+，将 [Platform-Tools](https://developer.android.com/tools/releases/platform-tools) 与 [scrcpy-server-v5.1](https://github.com/Genymobile/scrcpy/releases/tag/v5.1) 放入 `tools/`，并确保系统 `PATH` 或 `tools/` 中存在 `ffmpeg.exe`，运行 `.\gradlew.bat :desktop:run` 或 `.\gradlew.bat :desktop:packageWindows`

## 致谢与许可证

| 项目 | 用途 | 许可证 |
| :--- | :--- | :--- |
| [Pikafish](https://github.com/official-pikafish/Pikafish) | 象棋引擎与 NNUE 权重 | GPL-3.0 / [NNUE-License](engine/NNUE-License.md) |
| [VinXiangQi](https://github.com/Vincentzyx/VinXiangQi) | 棋盘与棋子识别模型 | GPL-3.0 |
| [ONNX Runtime](https://github.com/microsoft/onnxruntime) | 模型推理 | MIT |
| [Shizuku API](https://github.com/RikkaApps/Shizuku-API) | ADB 权限桥接 | Apache-2.0 |
| [scrcpy](https://github.com/Genymobile/scrcpy) | 桌面端低延迟视频流与触摸控制 | Apache-2.0 |
| [FFmpeg](https://ffmpeg.org/) | H.264 视频流解码 | GPL / LGPL |

本项目基于 [GPL-3.0](LICENSE) 开源；Pikafish NNUE 权重另受 [NNUE-License](engine/NNUE-License.md) 约束，未经许可不得商用。
