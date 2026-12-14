"""桌面控制面板（ttkbootstrap 界面与实时棋盘可视化）。"""

from __future__ import annotations

import datetime
import os
import threading
import tkinter as tk
from tkinter import messagebox
from typing import Optional

import ttkbootstrap as ttk
from ttkbootstrap.constants import BOTH, BOTTOM, DISABLED, END, LEFT, NORMAL, RIGHT, TOP, X, Y

from src.adb_controller import AdbController
from src.board_vision import PIECE_CN, PieceRecognizer
from src.engine_uci import PikafishEngine
from src.game_controller import GameController, GameSnapshot


class XiangqiApp:
    """弈算桌面控制面板。"""

    CELL = 46
    PAD_X = 30
    PAD_Y = 30

    def __init__(self, root_dir: str) -> None:
        self.root_dir = root_dir
        self.engine_exe = os.path.join(root_dir, "engine", "Pikafish-Windows-x86-64-universal.exe")
        self.nnue_path = os.path.join(root_dir, "engine", "pikafish.nnue")

        self.adb = AdbController()
        self.recognizer = PieceRecognizer()
        self.engine = PikafishEngine(self.engine_exe, self.nnue_path)
        self.controller = GameController(
            adb=self.adb,
            engine=self.engine,
            recognizer=self.recognizer,
            on_update=self._schedule_ui_update,
            on_log=self._schedule_log,
        )

        self.win = ttk.Window(
            title="弈算 · Pikafish NNUE",
            themename="cosmo",
            resizable=(False, False),
        )
        ico_path = os.path.join(root_dir, "assets", "yisuan.ico")
        if os.path.exists(ico_path):
            self.win.iconbitmap(ico_path)
        self.win.protocol("WM_DELETE_WINDOW", self._on_close)

        self._latest_snapshot: Optional[GameSnapshot] = None
        self._ui_refresh_pending = False
        self._drawn_board: Optional[list[list[str]]] = None
        self._drawn_move_cells: Optional[tuple[tuple[int, int], tuple[int, int]]] = None
        self._preview_busy = False
        self._closed = False
        self._build_ui()
        self._init_startup()
        self.win.after(1200, self._idle_preview_tick)

    def _build_ui(self) -> None:
        main = ttk.Frame(self.win, padding=10)
        main.pack(fill=BOTH, expand=True)

        # 上半区：左上角棋盘 + 右上角状态与控制按钮
        top_area = ttk.Frame(main)
        top_area.pack(side=TOP, fill=X)

        left = ttk.Labelframe(top_area, text="实时棋盘识别预览", padding=8)
        left.pack(side=LEFT, fill=Y, padx=(0, 10))

        canvas_w = self.PAD_X * 2 + self.CELL * 8
        canvas_h = self.PAD_Y * 2 + self.CELL * 9
        self.canvas = tk.Canvas(
            left,
            width=canvas_w,
            height=canvas_h,
            bg="#E9C992",
            highlightthickness=1,
            highlightbackground="#9C7A49",
        )
        self.canvas.pack()
        self._draw_board(None, None)

        right = ttk.Frame(top_area, width=360)
        right.pack(side=RIGHT, fill=BOTH, expand=True)

        # 1. 状态与评估卡片
        stat_box = ttk.Labelframe(right, text="对局与引擎状态", padding=10)
        stat_box.pack(fill=X, pady=(0, 8))

        self.var_device = tk.StringVar(value="设备：检测中...")
        self.var_status = tk.StringVar(value="状态：就绪")
        self.var_side = tk.StringVar(value="我方阵营：未识别")
        self.var_move = tk.StringVar(value="推荐着法：--")
        self.var_eval = tk.StringVar(value="引擎评估：--")

        ttk.Label(stat_box, textvariable=self.var_device, font=("Microsoft YaHei UI", 9)).pack(anchor="w")
        ttk.Label(stat_box, textvariable=self.var_status, font=("Microsoft YaHei UI", 10, "bold"), bootstyle="primary").pack(anchor="w", pady=(4, 2))
        ttk.Label(stat_box, textvariable=self.var_side, font=("Microsoft YaHei UI", 10)).pack(anchor="w")
        ttk.Label(stat_box, textvariable=self.var_move, font=("Microsoft YaHei UI", 12, "bold"), bootstyle="danger").pack(anchor="w", pady=(4, 2))
        ttk.Label(stat_box, textvariable=self.var_eval, font=("Microsoft YaHei UI", 9)).pack(anchor="w")

        win_row = ttk.Frame(stat_box)
        win_row.pack(fill=X, pady=(6, 0))
        ttk.Label(win_row, text="胜率估算", font=("Microsoft YaHei UI", 9)).pack(side=LEFT)
        self.var_winrate_text = tk.StringVar(value="50.0%")
        ttk.Label(win_row, textvariable=self.var_winrate_text, font=("Microsoft YaHei UI", 9, "bold")).pack(side=RIGHT)
        self.win_bar = ttk.Progressbar(stat_box, value=50.0, maximum=100.0, bootstyle="success-striped")
        self.win_bar.pack(fill=X, pady=(2, 0))

        # 2. 核心操作按钮
        act_box = ttk.Labelframe(right, text="控制操作", padding=10)
        act_box.pack(fill=X, pady=(0, 8))

        self.btn_toggle = ttk.Button(
            act_box,
            text="▶ 开始接管对局",
            bootstyle="success",
            command=self._on_toggle_run,
        )
        self.btn_toggle.pack(side=LEFT, expand=True, fill=X, ipady=6, padx=(0, 4))
        self.btn_step = ttk.Button(act_box, text="单步计算", bootstyle="warning-outline", command=self._on_analyze_once)
        self.btn_step.pack(side=LEFT, fill=X, ipady=6, padx=(4, 0))

        # 3. 对局参数设置
        cfg_box = ttk.Labelframe(right, text="参数设置", padding=10)
        cfg_box.pack(fill=BOTH, expand=True)

        self.var_auto = tk.BooleanVar(value=True)
        ttk.Checkbutton(
            cfg_box,
            text="自动点击手机屏幕走棋（取消则仅提示）",
            variable=self.var_auto,
            bootstyle="round-toggle",
            command=self._sync_settings,
        ).pack(anchor="w", pady=(0, 6))

        turn_row = ttk.Frame(cfg_box)
        turn_row.pack(fill=X, pady=(0, 6))
        ttk.Label(turn_row, text="开始时轮次：").pack(side=LEFT)
        self.var_start_turn = tk.StringVar(value="mine")
        ttk.Radiobutton(turn_row, text="轮到我方", value="mine", variable=self.var_start_turn, command=self._sync_settings).pack(side=LEFT, padx=6)
        ttk.Radiobutton(turn_row, text="等对方走", value="opp", variable=self.var_start_turn, command=self._sync_settings).pack(side=LEFT, padx=6)

        time_row = ttk.Frame(cfg_box)
        time_row.pack(fill=X, pady=(0, 6))
        ttk.Label(time_row, text="思考(秒)：").pack(side=LEFT)
        self.var_time = tk.DoubleVar(value=2.0)
        spin_time = ttk.Spinbox(time_row, from_=0.3, to=15.0, increment=0.5, width=5, textvariable=self.var_time, command=self._sync_settings)
        spin_time.pack(side=LEFT, padx=(2, 8))
        spin_time.bind("<FocusOut>", lambda _: self._sync_settings())

        ttk.Label(time_row, text="线程：").pack(side=LEFT)
        self.var_threads = tk.IntVar(value=self.engine.threads)
        spin_th = ttk.Spinbox(time_row, from_=1, to=max(1, os.cpu_count() or 16), increment=1, width=3, textvariable=self.var_threads, command=self._sync_settings)
        spin_th.pack(side=LEFT, padx=(2, 8))
        spin_th.bind("<FocusOut>", lambda _: self._sync_settings())

        ttk.Label(time_row, text="Hash：").pack(side=LEFT)
        self.var_hash = tk.IntVar(value=self.engine.hash_mb)
        cb_hash = ttk.Combobox(time_row, values=[256, 512, 1024, 2048, 4096], width=5, state="readonly", textvariable=self.var_hash)
        cb_hash.pack(side=LEFT, padx=2)
        cb_hash.bind("<<ComboboxSelected>>", lambda _: self._sync_settings())

        log_box = ttk.Labelframe(main, text="运行日志", padding=6)
        log_box.pack(side=BOTTOM, fill=BOTH, expand=True, pady=(10, 0))
        log_scroll = ttk.Scrollbar(log_box)
        log_scroll.pack(side=RIGHT, fill=Y)
        self.log_text = tk.Text(
            log_box,
            height=12,
            font=("Consolas", 9),
            state=DISABLED,
            wrap="word",
            yscrollcommand=log_scroll.set,
        )
        self.log_text.pack(side=LEFT, fill=BOTH, expand=True)
        log_scroll.configure(command=self.log_text.yview)

    def _init_startup(self) -> None:
        try:
            dev = self.adb.ensure_device()
            self.var_device.set(f"设备：{dev} (已连接)")
            self._append_log(f"ADB 已连接设备: {dev}")
        except Exception as exc:
            self.var_device.set("设备：未连接")
            self._append_log(f"ADB 未就绪: {exc}")

        try:
            self.engine.start()
            self._append_log(f"Pikafish NNUE 引擎已就绪 (线程={self.engine.threads}, Hash={self.engine.hash_mb}MB)")
        except Exception as exc:
            self._append_log(f"引擎初始化失败: {exc}")

        if self.recognizer.is_ready:
            self._append_log("ONNX 识别模型已就绪，进入任意象棋对局后点“开始接管对局”即可")
        else:
            self._append_log("错误：未找到 assets/xiangqi_yolo.onnx 识别模型")

    def _sync_settings(self) -> None:
        self.controller.auto_play = self.var_auto.get()
        self.controller.start_my_turn = self.var_start_turn.get() == "mine"
        try:
            self.controller.movetime_ms = max(200, int(float(self.var_time.get()) * 1000))
        except ValueError:
            pass
        try:
            threads = max(1, int(self.var_threads.get()))
            hash_mb = max(64, int(self.var_hash.get()))
            if threads != self.engine.threads or hash_mb != self.engine.hash_mb:
                threading.Thread(
                    target=self.engine.configure,
                    kwargs={"threads": threads, "hash_mb": hash_mb},
                    daemon=True,
                ).start()
        except ValueError:
            pass

    def _on_toggle_run(self) -> None:
        if self.controller.is_running:
            self.controller.stop()
            self.btn_toggle.configure(text="▶ 开始接管对局", bootstyle="success")
            self.btn_step.configure(text="单步计算")
        else:
            self._sync_settings()
            try:
                dev = self.adb.ensure_device()
                self.var_device.set(f"设备：{dev} (已连接)")
            except Exception as exc:
                messagebox.showerror("ADB 未连接", str(exc))
                return
            self.btn_toggle.configure(text="⏸ 暂停接管", bootstyle="danger")
            self.btn_step.configure(text="强制我方走")
            self.controller.start()

    def _on_analyze_once(self) -> None:
        self._sync_settings()
        self.controller.analyze_once(execute_if_auto=self.var_auto.get())

    def _schedule_ui_update(self, snap: GameSnapshot) -> None:
        self._latest_snapshot = snap
        if not self._ui_refresh_pending:
            self._ui_refresh_pending = True
            self.win.after(80, self._apply_ui_update)

    def _apply_ui_update(self) -> None:
        self._ui_refresh_pending = False
        snap = self._latest_snapshot
        if snap is None:
            return
        self.var_status.set(f"状态：{snap.status}")
        if snap.my_side == "w":
            self.var_side.set("我方阵营：红方（下方）")
        elif snap.my_side == "b":
            self.var_side.set("我方阵营：黑方（下方）")

        if snap.bestmove_cn:
            self.var_move.set(f"推荐着法：{snap.bestmove_cn} ({snap.bestmove_uci})")
        else:
            self.var_move.set("推荐着法：--")

        info = snap.engine_info
        if info.depth > 0:
            nps_txt = f" | {info.nps / 1_000_000:.1f}M/s" if info.nps >= 100_000 else ""
            self.var_eval.set(f"引擎评估：深度 {info.depth} | {info.score_text()}{nps_txt}")
            wr = info.win_rate_percent()
            self.var_winrate_text.set(f"{wr:.1f}%")
            self.win_bar.configure(value=wr)

        if not snap.running:
            self.btn_toggle.configure(text="▶ 开始接管对局", bootstyle="success")
            self.btn_step.configure(text="单步计算")

        if snap.board is not None and (
            snap.board != self._drawn_board or snap.bestmove_cells != self._drawn_move_cells
        ):
            self._drawn_board = [row[:] for row in snap.board]
            self._drawn_move_cells = snap.bestmove_cells
            self._draw_board(snap.board, snap.bestmove_cells)

    def _schedule_log(self, msg: str) -> None:
        self.win.after(0, lambda: self._append_log(msg))

    def _append_log(self, msg: str) -> None:
        now = datetime.datetime.now().strftime("%H:%M:%S")
        self.log_text.configure(state=NORMAL)
        self.log_text.insert(END, f"[{now}] {msg}\n")
        self.log_text.see(END)
        self.log_text.configure(state=DISABLED)

    def _draw_board(
        self,
        board: Optional[list[list[str]]],
        move_cells: Optional[tuple[tuple[int, int], tuple[int, int]]],
    ) -> None:
        c = self.canvas
        c.delete("all")
        px, py, s = self.PAD_X, self.PAD_Y, self.CELL
        line_color = "#6E4E2E"

        # 外框
        c.create_rectangle(px - 6, py - 6, px + 8 * s + 6, py + 9 * s + 6, outline=line_color, width=2)

        # 横线
        for r in range(10):
            y = py + r * s
            c.create_line(px, y, px + 8 * s, y, fill=line_color, width=1.2)

        # 竖线（中间楚河汉界断开）
        for col in range(9):
            x = px + col * s
            if col in (0, 8):
                c.create_line(x, py, x, py + 9 * s, fill=line_color, width=1.2)
            else:
                c.create_line(x, py, x, py + 4 * s, fill=line_color, width=1.2)
                c.create_line(x, py + 5 * s, x, py + 9 * s, fill=line_color, width=1.2)

        # 九宫斜线
        c.create_line(px + 3 * s, py, px + 5 * s, py + 2 * s, fill=line_color, width=1.2)
        c.create_line(px + 5 * s, py, px + 3 * s, py + 2 * s, fill=line_color, width=1.2)
        c.create_line(px + 3 * s, py + 7 * s, px + 5 * s, py + 9 * s, fill=line_color, width=1.2)
        c.create_line(px + 5 * s, py + 7 * s, px + 3 * s, py + 9 * s, fill=line_color, width=1.2)

        # 楚河汉界
        c.create_text(px + 2 * s, py + 4.5 * s, text="楚 河", fill="#6E4E2E", font=("KaiTi", 18, "bold"))
        c.create_text(px + 6 * s, py + 4.5 * s, text="漢 界", fill="#6E4E2E", font=("KaiTi", 18, "bold"))

        # 棋子
        if board:
            rad = int(s * 0.41)
            for r in range(10):
                for col in range(9):
                    code = board[r][col]
                    if not code:
                        continue
                    x = px + col * s
                    y = py + r * s
                    is_red = code.isupper()
                    fg = "#B81D13" if is_red else "#1C1C1C"
                    c.create_oval(x - rad, y - rad, x + rad, y + rad, fill="#F7E3BC", outline="#8B6434", width=2)
                    c.create_oval(x - rad + 3, y - rad + 3, x + rad - 3, y + rad - 3, outline=fg, width=1)
                    c.create_text(x, y, text=PIECE_CN.get(code, code), fill=fg, font=("KaiTi", 18, "bold"))

        # 推荐着法高亮箭头
        if move_cells:
            (r1, c1), (r2, c2) = move_cells
            x1, y1 = px + c1 * s, py + r1 * s
            x2, y2 = px + c2 * s, py + r2 * s
            rad = int(s * 0.44)
            c.create_oval(x1 - rad, y1 - rad, x1 + rad, y1 + rad, outline="#0D6EFD", width=3)
            c.create_oval(x2 - rad, y2 - rad, x2 + rad, y2 + rad, outline="#198754", width=3)
            c.create_line(x1, y1, x2, y2, fill="#0D6EFD", width=4, arrow=tk.LAST, arrowshape=(12, 15, 5))

    def _idle_preview_tick(self) -> None:
        """暂停状态下定时在后台刷新棋盘预览，保持画面同步。"""
        if self._closed:
            return
        if not self.controller.is_running and not self._preview_busy and self.recognizer.is_ready:
            self._preview_busy = True

            def worker() -> None:
                try:
                    self.controller.preview_once()
                except Exception:
                    pass
                finally:
                    self._preview_busy = False

            threading.Thread(target=worker, daemon=True).start()
        self.win.after(1500, self._idle_preview_tick)

    def _on_close(self) -> None:
        self._closed = True
        self.controller.stop()
        self.engine.close()
        self.win.destroy()

    def run(self) -> None:
        self.win.mainloop()
