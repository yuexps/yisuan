"""弈算程序入口。"""

import traceback


def main() -> None:
    try:
        from src.gui import XiangqiApp
        from src.paths import APP_ROOT

        XiangqiApp(APP_ROOT).run()
    except Exception:
        from tkinter import Tk, messagebox

        root = Tk()
        root.withdraw()
        messagebox.showerror("弈算启动失败", traceback.format_exc())
        root.destroy()


if __name__ == "__main__":
    main()
