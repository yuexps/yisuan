"""Android ADB 截屏与屏幕触控控制模块。"""

from __future__ import annotations

import os
import random
import struct
import subprocess
import time
from typing import Optional

from PIL import Image

_PROJECT_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
_LOCAL_ADB = os.path.join(_PROJECT_ROOT, "tools", "adb.exe")


class AdbController:
    """封装内置 ADB 的单帧 RAW 截屏与模拟触控。"""

    def __init__(self, serial: Optional[str] = None) -> None:
        self.adb_path = _LOCAL_ADB
        self.serial = serial
        self._flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)

    def _base_cmd(self) -> list[str]:
        cmd = [self.adb_path]
        if self.serial:
            cmd.extend(["-s", self.serial])
        return cmd

    def list_devices(self) -> list[str]:
        """返回当前在线的 ADB 设备序列号列表。"""
        res = subprocess.run(
            [self.adb_path, "devices"],
            capture_output=True, text=True, timeout=8, creationflags=self._flags,
        )
        return [
            parts[0]
            for line in res.stdout.splitlines()[1:]
            if len(parts := line.strip().split()) >= 2 and parts[1] == "device"
        ]

    def ensure_device(self) -> str:
        """确保已绑定可用设备，未指定时自动选择第一台。"""
        devices = self.list_devices()
        if not devices:
            raise RuntimeError("未检测到已连接的 ADB 设备，请检查 USB/无线调试连接")
        if self.serial not in devices:
            self.serial = devices[0]
        return self.serial

    def screencap(self) -> Image.Image:
        """同步读取 Android screencap 原始 RGBA 帧，保证永远是手机此刻真实画面。"""
        self.ensure_device()
        res = subprocess.run(
            self._base_cmd() + ["exec-out", "screencap"],
            capture_output=True, timeout=10, creationflags=self._flags,
        )
        data = res.stdout
        if res.returncode != 0 or len(data) < 16:
            raise RuntimeError(f"ADB 截屏失败: {res.stderr.decode('utf-8', 'ignore')}")
        w, h, fmt = struct.unpack("<III", data[:12])
        pixel_bytes = w * h * 4
        if fmt != 1 or len(data) not in (pixel_bytes + 12, pixel_bytes + 16):
            raise RuntimeError(f"不支持的 RAW 帧格式: {w}x{h} fmt={fmt} len={len(data)}")
        header_len = len(data) - pixel_bytes
        return Image.frombuffer("RGBA", (w, h), data[header_len:], "raw", "RGBA", 0, 1).convert("RGB")

    def tap(self, x: int, y: int, jitter: int = 4) -> tuple[int, int]:
        """点击屏幕指定坐标（带微小随机抖动）。"""
        self.ensure_device()
        tx = x + random.randint(-jitter, jitter) if jitter > 0 else x
        ty = y + random.randint(-jitter, jitter) if jitter > 0 else y
        res = subprocess.run(
            self._base_cmd() + ["shell", "input", "tap", str(tx), str(ty)],
            capture_output=True, timeout=8, creationflags=self._flags,
        )
        if res.returncode != 0:
            raise RuntimeError(f"ADB 点击失败: {res.stderr.decode('utf-8', 'ignore')}")
        return tx, ty

    def execute_move(
        self,
        src_xy: tuple[int, int],
        dst_xy: tuple[int, int],
        tap_delay: float = 0.20,
    ) -> None:
        """执行一步走棋：先点起始棋子，间隔后点目标落点。"""
        self.tap(src_xy[0], src_xy[1], jitter=4)
        time.sleep(max(0.08, tap_delay + random.uniform(-0.02, 0.04)))
        self.tap(dst_xy[0], dst_xy[1], jitter=4)
