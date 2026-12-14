# 弈算

基于 [Pikafish](https://github.com/official-pikafish/Pikafish)（NNUE）引擎与 [VinXiangQi](https://github.com/Vincentzyx/VinXiangQi) ONNX 视觉模型的中国象棋 AI 助手。通过截屏识别手机上的棋盘，计算最佳着法并自动落子，提供 **Windows 桌面版** 与 **Android 独立版** 两个版本。

> [!WARNING]
> 本项目仅供学习研究、人机对弈与棋局分析使用。**禁止用于线上对局作弊**，这既违反各象棋平台的用户协议，也违反 Pikafish 权重的 [NNUE-License](engine/NNUE-License.md)。因使用本项目产生的一切后果由使用者自行承担。

## 功能

- **通用识别**：YOLOv5 ONNX 模型直接检测棋盘与 14 类棋子，无需针对皮肤做配置，已测试天天象棋、JJ 象棋（含 3D 透视、俥/傌 异体字）等
- **任意局面接管**：开局或残局、红方或黑方均可，自动判断我方阵营
- **强棋力**：Pikafish NNUE 多线程搜索，传递着法历史以规避长将 / 重复局面判负
- **对局容错**：悔棋同步、对方秒应、吃子/将军特效遮挡、切到其他应用后返回、一步绝杀自动收尾
- **两种控制方式（Android）**：Stellar / Shizuku（ADB 权限）或无障碍服务，二选一
- **实时状态**：悬浮窗显示状态、胜率与绝杀步数，Android 16+ 支持状态栏实时通知

## Windows 桌面版

通过 USB 连接手机，用 ADB 截屏与点击。

**环境要求**：Windows 10/11 x64、手机开启 USB 调试（小米需额外开启「USB 调试（安全设置）」）。

可直接从 [Releases](../../releases) 下载打包好的 Windows 压缩包，解压后运行 `Yisuan.exe`。

如需从源码运行（Python 3.11+）：

```powershell
python -m venv .venv
.venv\Scripts\pip install -r requirements.txt
```

将 [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools) 中的 `adb.exe`、`AdbWinApi.dll`、`AdbWinUsbApi.dll` 放入 `tools/`，然后双击 `start.bat` 启动。

**使用**：手机进入对局页面，点「开始接管对局」。运行中如果状态卡住，点「强制我方走」可立即重新识别并由我方走棋。

## Android 版

面向 Android 15+（`minSdk 35`），仅支持 arm64-v8a，原生库均为 16KB 页对齐。

**构建**：用 Android Studio 打开 `android/` 目录，或直接运行 Gradle Wrapper：

```powershell
cd android
.\gradlew assembleDebug
```

**使用**：

1. 授予悬浮窗权限
2. 选择控制方式：
   - **Stellar / Shizuku**：需先安装并启动 Stellar 或 [Shizuku](https://github.com/RikkaApps/Shizuku)，再点「Stellar 授权」
   - **无障碍**：在系统设置中开启「弈算自动落子」
3. 调整思考时间、线程数、Hash 后点「启动悬浮窗」
4. 切到象棋对局页面，点悬浮窗上的「开始」

## 项目结构

```
├── main.py / start.bat     桌面版入口
├── src/
│   ├── board_vision.py     ONNX 棋盘定位与棋子识别、FEN 转换
│   ├── engine_uci.py       Pikafish UCI 通信
│   ├── adb_controller.py   ADB 截屏与点击
│   ├── game_controller.py  对局状态机
│   └── gui.py              桌面控制面板
├── engine/                 Pikafish Windows 引擎与 NNUE 权重
├── assets/                 ONNX 识别模型与图标
└── android/                Android 工程（Kotlin）
    └── app/src/main/
        ├── java/top/msfxp/yisuan/   视觉、引擎、悬浮窗、控制桥接
        ├── jniLibs/arm64-v8a/       NDK 编译的 libpikafish.so
        └── assets/                  NNUE 权重与 ONNX 模型
```

## 致谢

| 项目 | 用途 | 许可证 |
| :--- | :--- | :--- |
| [Pikafish](https://github.com/official-pikafish/Pikafish) | 象棋引擎与 NNUE 权重 | GPL-3.0 / [NNUE-License](engine/NNUE-License.md) |
| [VinXiangQi](https://github.com/Vincentzyx/VinXiangQi) | 棋盘与棋子识别 ONNX 模型 | GPL-3.0 |
| [ONNX Runtime](https://github.com/microsoft/onnxruntime) | 模型推理 | MIT |
| [Shizuku API](https://github.com/RikkaApps/Shizuku-API) | ADB 权限桥接 | Apache-2.0 |
| [ttkbootstrap](https://github.com/israel-dryer/ttkbootstrap) | 桌面界面 | MIT |

## 许可证

本项目基于 [GPL-3.0](LICENSE) 开源。Pikafish NNUE 权重另受 [NNUE-License](engine/NNUE-License.md) 约束：仅限合法用途，未经许可不得商用。
