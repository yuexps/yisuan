"""程序根目录（源码运行与 PyInstaller 打包通用）。"""

import os
import sys

if getattr(sys, "frozen", False):
    APP_ROOT = os.path.dirname(sys.executable)
else:
    APP_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
