---
name: Yisuan Light Design System
colors:
  canvas: "#F5F5F7"
  surface: "#FFFFFF"
  surface_subtle: "#F2F2F7"
  border: "#E5E5EA"
  text_primary: "#1D1D1F"
  text_secondary: "#6E6E73"
  text_tertiary: "#8E8E93"
  accent_blue: "#007AFF"
  accent_blue_tint: "#EAF3FF"
  status_green: "#34C759"
  status_green_text: "#248A3D"
  status_green_tint: "#EAF9EE"
  status_orange: "#FF9500"
  status_red: "#FF3B30"
  status_gray_tint: "#EFEFF4"
radius:
  card: "16px"
  button: "10px"
  console: "10px"
  overlay: "18px"
  pill: "999px"
spacing:
  unit: "4px"
  page_padding: "16px"
  card_padding: "14px"
  card_gap: "12px"
---

# 弈算视觉规范 (DESIGN.md)

## 设计原则
- **浅色克制**：以 `#F5F5F7` 画布与 `#FFFFFF` 卡片构建清晰层次，使用 1px `#E5E5EA` 细边框替代厚重阴影。
- **单一主操作焦点**：页面中仅主 CTA（启动悬浮窗 / 开始接管）使用实心 `#007AFF`；权限与次级状态按钮使用浅色 Tinted 底色配深色语义文字，避免视觉喧宾夺主。
- **状态语义一致**：蓝色表示就绪/等待对方，橙色表示思考/识别中，绿色表示已授权/落子成功，红色表示停止/异常。
- **文字与排版**：禁止自动全大写转换；主标题用 `#1D1D1F`，辅助标签用 `#6E6E73`，日志终端统一使用浅灰底 `#F2F2F7` 配深色等宽字体 `#3A3A3C`。
