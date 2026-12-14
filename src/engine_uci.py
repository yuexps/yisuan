"""Pikafish UCI 象棋引擎封装与评估解析模块。"""

from __future__ import annotations

import math
import os
import re
import subprocess
import threading
from dataclasses import dataclass
from typing import Callable, Optional

from src.board_vision import PIECE_CN, flip_board


@dataclass
class EngineInfo:
    """引擎搜索实时评估信息。"""

    depth: int = 0
    score_cp: Optional[int] = None
    mate: Optional[int] = None
    nps: int = 0
    pv: list[str] = None
    bestmove: Optional[str] = None

    def __post_init__(self) -> None:
        if self.pv is None:
            self.pv = []

    def win_rate_percent(self) -> float:
        """将引擎分数近似换算为当前行棋方胜率 (0..100)。"""
        if self.mate is not None:
            return 100.0 if self.mate > 0 else 0.0
        if self.score_cp is None:
            return 50.0
        # 象棋常见 sigmoid 映射（约 350 cp 对应 ~85% 胜率）
        val = 1.0 / (1.0 + math.exp(-self.score_cp / 260.0))
        return round(val * 100.0, 1)

    def score_text(self) -> str:
        """格式化分值文本。"""
        if self.mate is not None:
            return f"绝杀 {abs(self.mate)} 步" if self.mate > 0 else f"被杀 {abs(self.mate)} 步"
        if self.score_cp is None:
            return "评估中..."
        sign = "+" if self.score_cp >= 0 else ""
        return f"{sign}{self.score_cp} 分"


class PikafishEngine:
    """管理 Pikafish 子进程与 UCI 通信。"""

    def __init__(self, exe_path: str, nnue_path: str, threads: int = 0, hash_mb: int = 1024) -> None:
        self.exe_path = exe_path
        self.nnue_path = nnue_path
        cpu_cnt = os.cpu_count() or 4
        # 保留 2 个逻辑核给界面与实时流，其余全给引擎
        self.threads = threads if threads > 0 else max(1, cpu_cnt - 2)
        self.hash_mb = hash_mb
        self._proc: Optional[subprocess.Popen[str]] = None
        self._lock = threading.Lock()

    def start(self) -> None:
        """启动引擎并完成 UCI 初始化。"""
        if not os.path.exists(self.exe_path):
            raise FileNotFoundError(f"未找到 Pikafish 引擎: {self.exe_path}")
        if not os.path.exists(self.nnue_path):
            raise FileNotFoundError(f"未找到 NNUE 权重文件: {self.nnue_path}")

        creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        self._proc = subprocess.Popen(
            [self.exe_path],
            cwd=os.path.dirname(self.exe_path),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="ignore",
            bufsize=1,
            creationflags=creationflags,
        )
        self._send("uci")
        self._wait_for("uciok")
        self._send(f"setoption name Threads value {self.threads}")
        self._send(f"setoption name Hash value {self.hash_mb}")
        self._send(f"setoption name EvalFile value {os.path.basename(self.nnue_path)}")
        self._send("isready")
        self._wait_for("readyok")

    def configure(self, threads: Optional[int] = None, hash_mb: Optional[int] = None) -> None:
        """动态调整引擎线程数与哈希表大小。"""
        with self._lock:
            if not self._proc:
                return
            if threads is not None and threads != self.threads:
                self.threads = max(1, threads)
                self._send(f"setoption name Threads value {self.threads}")
            if hash_mb is not None and hash_mb != self.hash_mb:
                self.hash_mb = max(16, hash_mb)
                self._send(f"setoption name Hash value {self.hash_mb}")
            self._send("isready")
            self._wait_for("readyok")

    def new_game(self) -> None:
        """开启新对局时重置置换表（单局内各步之间保留置换表以复用算力）。"""
        with self._lock:
            if not self._proc or self._proc.poll() is not None:
                self.start()
            self._send("ucinewgame")
            self._send("isready")
            self._wait_for("readyok")

    def search_bestmove(
        self,
        fen: str,
        movetime_ms: int = 2000,
        moves: Optional[list[str]] = None,
        on_info: Optional[Callable[[EngineInfo], None]] = None,
    ) -> EngineInfo:
        """在指定 FEN（及可选历史着法序列）下思考，保留置换表并自动规避长将重复。"""
        with self._lock:
            if not self._proc or self._proc.poll() is not None:
                self.start()

            if moves:
                self._send(f"position fen {fen} moves {' '.join(moves)}")
            else:
                self._send(f"position fen {fen}")
            self._send(f"go movetime {max(100, int(movetime_ms))}")

            latest = EngineInfo()
            assert self._proc is not None and self._proc.stdout is not None
            for raw_line in self._proc.stdout:
                line = raw_line.strip()
                if line.startswith("info ") and " pv " in line:
                    parsed = _parse_info_line(line)
                    if parsed:
                        latest = parsed
                        if on_info:
                            on_info(latest)
                elif line.startswith("bestmove "):
                    parts = line.split()
                    if len(parts) >= 2 and parts[1] != "(none)":
                        latest.bestmove = parts[1]
                    break
            return latest

    def stop_search(self) -> None:
        """提前中止当前搜索。"""
        if self._proc and self._proc.poll() is None:
            try:
                self._send("stop")
            except OSError:
                pass

    def close(self) -> None:
        """关闭引擎子进程并释放资源。"""
        if self._proc and self._proc.poll() is None:
            try:
                self._send("quit")
                self._proc.wait(timeout=2)
            except Exception:
                self._proc.kill()
        self._proc = None

    def _send(self, cmd: str) -> None:
        assert self._proc is not None and self._proc.stdin is not None
        self._proc.stdin.write(cmd + "\n")
        self._proc.stdin.flush()

    def _wait_for(self, token: str) -> None:
        assert self._proc is not None and self._proc.stdout is not None
        for line in self._proc.stdout:
            if line.strip() == token:
                return


def _parse_info_line(line: str) -> Optional[EngineInfo]:
    """解析 UCI info 行中的深度、评分、算力速度与主变着法。"""
    depth_m = re.search(r"\bdepth\s+(\d+)", line)
    cp_m = re.search(r"\bscore\s+cp\s+(-?\d+)", line)
    mate_m = re.search(r"\bscore\s+mate\s+(-?\d+)", line)
    nps_m = re.search(r"\bnps\s+(\d+)", line)
    pv_m = re.search(r"\bpv\s+(.+)$", line)
    if not depth_m:
        return None
    return EngineInfo(
        depth=int(depth_m.group(1)),
        score_cp=int(cp_m.group(1)) if cp_m else None,
        mate=int(mate_m.group(1)) if mate_m else None,
        nps=int(nps_m.group(1)) if nps_m else 0,
        pv=pv_m.group(1).split() if pv_m else [],
    )


def format_move_cn(board: list[list[str]], uci_move: str, my_side: str) -> str:
    """将 UCI 着法转为易读的中文象棋着法说明（例如：炮二平五）。"""
    if not uci_move or len(uci_move) < 4:
        return uci_move or ""
    std = board if my_side == "w" else flip_board(board)
    c1 = ord(uci_move[0]) - ord("a")
    r1 = 9 - int(uci_move[1])
    c2 = ord(uci_move[2]) - ord("a")
    r2 = 9 - int(uci_move[3])
    piece = std[r1][c1] if (0 <= r1 < 10 and 0 <= c1 < 9) else ""
    name = PIECE_CN.get(piece, "子")
    is_red = piece.isupper()

    red_nums = "九八七六五四三二一"
    blk_nums = "123456789"
    red_step = "零一二三四五六七八九"

    if is_red:
        src_col = red_nums[c1]
        dst_col = red_nums[c2]
        if r1 == r2:
            return f"{name}{src_col}平{dst_col}"
        action = "进" if r2 < r1 else "退"
        if piece in ("N", "B", "A"):
            return f"{name}{src_col}{action}{dst_col}"
        return f"{name}{src_col}{action}{red_step[abs(r2 - r1)]}"
    else:
        src_col = blk_nums[c1]
        dst_col = blk_nums[c2]
        if r1 == r2:
            return f"{name}{src_col}平{dst_col}"
        action = "进" if r2 > r1 else "退"
        if piece in ("n", "b", "a"):
            return f"{name}{src_col}{action}{dst_col}"
        return f"{name}{src_col}{action}{abs(r2 - r1)}"
