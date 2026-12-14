"""弈算程序入口。"""

import os
import traceback


def main() -> None:
    root_dir = os.path.dirname(os.path.abspath(__file__))
    try:
        from src.gui import XiangqiApp

        XiangqiApp(root_dir).run()
    except Exception:
        # 无控制台运行时以弹窗提示启动错误
        from tkinter import Tk, messagebox

        root = Tk()
        root.withdraw()
        messagebox.showerror("弈算启动失败", traceback.format_exc())
        root.destroy()


if __name__ == "__main__":
    main()
