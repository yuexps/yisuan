"""ONNX 棋盘识别与 FEN 转换。"""

from __future__ import annotations

import os
import threading
from dataclasses import dataclass
from typing import Optional

import numpy as np
import onnxruntime as ort
from PIL import Image

INITIAL_BOARD_RED_BOTTOM: list[list[str]] = [
    ["r", "n", "b", "a", "k", "a", "b", "n", "r"],
    ["", "", "", "", "", "", "", "", ""],
    ["", "c", "", "", "", "", "", "c", ""],
    ["p", "", "p", "", "p", "", "p", "", "p"],
    ["", "", "", "", "", "", "", "", ""],
    ["", "", "", "", "", "", "", "", ""],
    ["P", "", "P", "", "P", "", "P", "", "P"],
    ["", "C", "", "", "", "", "", "C", ""],
    ["", "", "", "", "", "", "", "", ""],
    ["R", "N", "B", "A", "K", "A", "B", "N", "R"],
]

PIECE_CN = {
    "K": "帥", "A": "仕", "B": "相", "N": "馬", "R": "車", "C": "炮", "P": "兵",
    "k": "將", "a": "士", "b": "象", "n": "馬", "r": "車", "c": "炮", "p": "卒",
}

# VinXiangQi ONNX 15 类输出顺序
_YOLO_CLASSES = (
    "n", "b", "a", "k", "r", "c", "p",  # 0..6 黑方
    "R", "N", "A", "K", "B", "C", "P",  # 7..13 红方
    "BOARD",                             # 14 棋盘
)

_DEFAULT_MODEL_PATH = os.path.join(
    os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
    "assets",
    "xiangqi_yolo.onnx",
)
_SESSION_LOCK = threading.Lock()
_SESSIONS: dict[str, ort.InferenceSession] = {}


@dataclass
class BoardGrid:
    """9x10 交叉点网格（支持梯形透视）。"""

    x0: float
    y0: float
    dx: float
    dy: float
    screen_w: int
    screen_h: int
    dx_top: float = 0.0
    dx_bot: float = 0.0

    def __post_init__(self) -> None:
        if self.dx_top <= 1.0:
            self.dx_top = self.dx
        if self.dx_bot <= 1.0:
            self.dx_bot = self.dx

    def cell_center(self, row: int, col: int) -> tuple[int, int]:
        """返回第 row 行、第 col 列交叉点的屏幕坐标。"""
        x_mid = self.x0 + 4.0 * self.dx
        row_dx = self.dx_top + (self.dx_bot - self.dx_top) * (row / 9.0)
        cx = x_mid + (col - 4.0) * row_dx
        return int(round(cx)), int(round(self.y0 + row * self.dy))


def _get_session(model_path: str = _DEFAULT_MODEL_PATH) -> ort.InferenceSession:
    with _SESSION_LOCK:
        sess = _SESSIONS.get(model_path)
        if sess is None:
            if not os.path.exists(model_path):
                raise FileNotFoundError(f"未找到 ONNX 识别模型: {model_path}")
            opts = ort.SessionOptions()
            opts.intra_op_num_threads = 4
            sess = ort.InferenceSession(model_path, sess_options=opts, providers=["CPUExecutionProvider"])
            _SESSIONS[model_path] = sess
        return sess


def _letterbox(img: Image.Image, target: int = 640) -> tuple[np.ndarray, float, int, int]:
    w, h = img.size
    scale = min(target / w, target / h)
    nw, nh = int(round(w * scale)), int(round(h * scale))
    resized = img.convert("RGB").resize((nw, nh), Image.Resampling.BILINEAR)
    canvas = Image.new("RGB", (target, target), (114, 114, 114))
    pad_x = (target - nw) // 2
    pad_y = (target - nh) // 2
    canvas.paste(resized, (pad_x, pad_y))
    arr = np.asarray(canvas, dtype=np.float32) * (1.0 / 255.0)
    return np.transpose(arr, (2, 0, 1))[None, ...], scale, pad_x, pad_y


def _nms(boxes: np.ndarray, scores: np.ndarray, iou_thresh: float = 0.45) -> list[int]:
    if len(boxes) == 0:
        return []
    x1, y1, x2, y2 = boxes[:, 0], boxes[:, 1], boxes[:, 2], boxes[:, 3]
    areas = (x2 - x1) * (y2 - y1)
    order = scores.argsort()[::-1]
    keep: list[int] = []
    while order.size > 0:
        i = int(order[0])
        keep.append(i)
        if order.size == 1:
            break
        xx1 = np.maximum(x1[i], x1[order[1:]])
        yy1 = np.maximum(y1[i], y1[order[1:]])
        xx2 = np.minimum(x2[i], x2[order[1:]])
        yy2 = np.minimum(y2[i], y2[order[1:]])
        inter = np.maximum(0.0, xx2 - xx1) * np.maximum(0.0, yy2 - yy1)
        iou = inter / (areas[i] + areas[order[1:]] - inter + 1e-6)
        order = order[1:][iou <= iou_thresh]
    return keep


def _run_yolo(
    img: Image.Image,
    model_path: str = _DEFAULT_MODEL_PATH,
    conf_th: float = 0.35,
) -> tuple[Optional[tuple[float, float, float, float, float]], list[tuple[str, float, float, float, float, float]]]:
    """返回棋盘框与棋子列表 (code, score, cx, cy, bw, bh)。"""
    sess = _get_session(model_path)
    inp, scale, px, py = _letterbox(img, 640)
    out = sess.run(None, {sess.get_inputs()[0].name: inp})[0][0]

    mask = out[:, 4] > conf_th
    out = out[mask]
    if len(out) == 0:
        return None, []

    cls_probs = out[:, 5:]
    cls_ids = np.argmax(cls_probs, axis=1)
    scores = out[:, 4] * cls_probs[np.arange(len(out)), cls_ids]
    keep_m = scores > conf_th
    out, cls_ids, scores = out[keep_m], cls_ids[keep_m], scores[keep_m]
    if len(out) == 0:
        return None, []

    cx = (out[:, 0] - px) / scale
    cy = (out[:, 1] - py) / scale
    bw = out[:, 2] / scale
    bh = out[:, 3] / scale
    boxes = np.stack([cx - bw * 0.5, cy - bh * 0.5, cx + bw * 0.5, cy + bh * 0.5], axis=1)

    b_idx = np.where(cls_ids == 14)[0]
    board_box = None
    if len(b_idx) > 0:
        bi = int(b_idx[int(np.argmax(scores[b_idx]))])
        if float(scores[bi]) >= 0.45:
            x1, y1, x2, y2 = boxes[bi]
            board_box = (float(x1), float(y1), float(x2), float(y2), float(scores[bi]))

    p_idx = np.where(cls_ids < 14)[0]
    pieces: list[tuple[str, float, float, float, float, float]] = []
    if len(p_idx) > 0:
        keep = _nms(boxes[p_idx], scores[p_idx], iou_thresh=0.45)
        for k in keep:
            idx = int(p_idx[k])
            pieces.append((
                _YOLO_CLASSES[int(cls_ids[idx])],
                float(scores[idx]),
                float(cx[idx]),
                float(cy[idx]),
                float(bw[idx]),
                float(bh[idx]),
            ))
    return board_box, pieces


def _ols_line(xs: np.ndarray, ys: np.ndarray) -> tuple[float, float]:
    """最小二乘拟合 y = a + b * x。"""
    xm = float(np.mean(xs))
    ym = float(np.mean(ys))
    denom = float(np.sum((xs - xm) ** 2))
    if denom < 1e-6:
        return ym, 0.0
    b = float(np.sum((xs - xm) * (ys - ym)) / denom)
    a = ym - b * xm
    return a, b


def detect_board_grid(img: Image.Image, model_path: str = _DEFAULT_MODEL_PATH) -> BoardGrid:
    """由棋盘框与棋子坐标回归 9x10 网格。"""
    w, h = img.size
    board_box, pieces = _run_yolo(img, model_path=model_path)
    if board_box is None:
        raise ValueError("未检测到棋盘区域，请确认当前停留在对局页面")

    bx1, by1, bx2, by2, _ = board_box
    bw_box, bh_box = bx2 - bx1, by2 - by1
    if bw_box < 160 or bh_box < 160:
        raise ValueError("检测到的棋盘区域过小")

    in_pieces = [p for p in pieces if (bx1 - 10 <= p[2] <= bx2 + 10 and by1 - 10 <= p[3] <= by2 + 10)]
    pw = float(np.median([p[4] for p in in_pieces])) if in_pieces else bw_box / 9.2
    ph = float(np.median([p[5] for p in in_pieces])) if in_pieces else bh_box / 10.2

    x0 = bx1 + pw * 0.52
    dx = (bw_box - pw * 1.04) / 8.0
    y0 = by1 + ph * 0.52
    dy = (bh_box - ph * 1.04) / 9.0
    dx_top, dx_bot = dx, dx

    if len(in_pieces) >= 6:
        pts_r, pts_c, pts_x, pts_y = [], [], [], []
        for _, _, pcx, pcy, _, _ in in_pieces:
            rf = (pcy - y0) / dy
            cf = (pcx - x0) / dx
            ri, ci = int(round(rf)), int(round(cf))
            if 0 <= ri <= 9 and 0 <= ci <= 8 and abs(rf - ri) < 0.38 and abs(cf - ci) < 0.38:
                pts_r.append(ri)
                pts_c.append(ci)
                pts_x.append(pcx)
                pts_y.append(pcy)

        if len(pts_r) >= 6:
            r_arr = np.array(pts_r, dtype=np.float64)
            c_arr = np.array(pts_c, dtype=np.float64)
            x_arr = np.array(pts_x, dtype=np.float64)
            y_arr = np.array(pts_y, dtype=np.float64)

            if r_arr.max() - r_arr.min() >= 4:
                y0_fit, dy_fit = _ols_line(r_arr, y_arr)
                if 0.85 * dy <= dy_fit <= 1.15 * dy:
                    y0, dy = y0_fit, dy_fit
            if c_arr.max() - c_arr.min() >= 4:
                x0_fit, dx_fit = _ols_line(c_arr, x_arr)
                if 0.85 * dx <= dx_fit <= 1.15 * dx:
                    x0, dx = x0_fit, dx_fit
                    dx_top, dx_bot = dx, dx

                # 拟合梯形透视
                up_m = r_arr <= 3
                dn_m = r_arr >= 6
                if np.sum(up_m) >= 3 and np.sum(dn_m) >= 3:
                    if (c_arr[up_m].max() - c_arr[up_m].min() >= 4) and (c_arr[dn_m].max() - c_arr[dn_m].min() >= 4):
                        _, dx_up = _ols_line(c_arr[up_m], x_arr[up_m])
                        _, dx_dn = _ols_line(c_arr[dn_m], x_arr[dn_m])
                        r_up = float(np.mean(r_arr[up_m]))
                        r_dn = float(np.mean(r_arr[dn_m]))
                        if r_dn - r_up >= 3.0:
                            slope = (dx_dn - dx_up) / (r_dn - r_up)
                            if 0.0 < slope * 9.0 <= dx * 0.14:
                                dx_top = dx - slope * 4.5
                                dx_bot = dx + slope * 4.5

    return BoardGrid(
        x0=x0,
        y0=y0,
        dx=dx,
        dy=dy,
        screen_w=w,
        screen_h=h,
        dx_top=dx_top,
        dx_bot=dx_bot,
    )


class PieceRecognizer:
    """ONNX 棋子识别器。"""

    def __init__(self, model_path: str = _DEFAULT_MODEL_PATH) -> None:
        self.model_path = model_path
        self.is_ready = self.ensure_loaded()

    def ensure_loaded(self) -> bool:
        if not os.path.exists(self.model_path):
            return False
        _get_session(self.model_path)
        self.is_ready = True
        return True

    def recognize_board(self, img: Image.Image, grid: BoardGrid) -> tuple[list[list[str]], float]:
        """识别整张 9x10 棋盘，返回二维棋盘矩阵与最低有子置信度。"""
        board_box, pieces = _run_yolo(img, model_path=self.model_path)
        board: list[list[str]] = [["" for _ in range(9)] for _ in range(10)]
        best_scores = np.zeros((10, 9), dtype=np.float32)

        if board_box is None and not pieces:
            return board, 0.0

        x_mid = grid.x0 + 4.0 * grid.dx
        min_conf = 1.0
        for code, score, pcx, pcy, _, _ in pieces:
            if board_box is not None:
                bx1, by1, bx2, by2, _ = board_box
                if not (bx1 - grid.dx * 0.3 <= pcx <= bx2 + grid.dx * 0.3 and by1 - grid.dy * 0.3 <= pcy <= by2 + grid.dy * 0.3):
                    continue
            rf = (pcy - grid.y0) / grid.dy
            ri = int(round(rf))
            if not (0 <= ri <= 9) or abs(rf - ri) > 0.48:
                continue
            row_dx = grid.dx_top + (grid.dx_bot - grid.dx_top) * (ri / 9.0)
            cf = (pcx - x_mid) / row_dx + 4.0
            ci = int(round(cf))
            if not (0 <= ci <= 8) or abs(cf - ci) > 0.48:
                continue
            if score > best_scores[ri, ci]:
                best_scores[ri, ci] = score
                board[ri][ci] = code

        occupied = best_scores[best_scores > 0]
        if occupied.size > 0:
            min_conf = float(occupied.min())
        return board, min_conf


def detect_my_side(board: list[list[str]]) -> Optional[str]:
    """根据红帥(K)和黑將(k)所在上下半盘自动判定我方阵营：'w'(红) 或 'b'(黑)。"""
    red_k_row = None
    black_k_row = None
    for r in range(10):
        for c in range(9):
            if board[r][c] == "K":
                red_k_row = r
            elif board[r][c] == "k":
                black_k_row = r

    if red_k_row is None or black_k_row is None:
        return None
    if red_k_row >= 5 and black_k_row <= 4:
        return "w"
    if black_k_row >= 5 and red_k_row <= 4:
        return "b"
    return None


def validate_board(board: list[list[str]]) -> tuple[bool, str]:
    """校验识别出的局面是否合法（用于过滤动画、将军特效等遮挡帧）。"""
    red_k = sum(cell == "K" for row in board for cell in row)
    black_k = sum(cell == "k" for row in board for cell in row)
    red_cnt = sum(cell.isupper() for row in board for cell in row if cell)
    black_cnt = sum(cell.islower() for row in board for cell in row if cell)

    if red_k != 1 or black_k != 1:
        return False, f"将帅数量异常(红帥={red_k}, 黑將={black_k})"
    if red_cnt > 16 or black_cnt > 16:
        return False, f"棋子总数异常(红={red_cnt}, 黑={black_cnt})"
    if detect_my_side(board) is None:
        return False, "将帅位置不在合法半区"
    return True, "ok"


def is_initial_position(board: list[list[str]], my_side: str) -> bool:
    """判断当前棋盘是否为标准初始开局。"""
    std = board if my_side == "w" else flip_board(board)
    return std == INITIAL_BOARD_RED_BOTTOM


def flip_board(board: list[list[str]]) -> list[list[str]]:
    """将棋盘旋转 180 度（用于黑方在下时转为标准红在下视角）。"""
    return [list(reversed(row)) for row in reversed(board)]


def board_to_fen(board: list[list[str]], side_to_move: str, my_side: str) -> str:
    """将屏幕视角棋盘转为 Pikafish 标准 FEN（始终为红在下）。"""
    std_board = board if my_side == "w" else flip_board(board)
    rows = []
    for row in std_board:
        empty = 0
        parts = []
        for cell in row:
            if not cell:
                empty += 1
            else:
                if empty:
                    parts.append(str(empty))
                    empty = 0
                parts.append(cell)
        if empty:
            parts.append(str(empty))
        rows.append("".join(parts))
    return f"{'/'.join(rows)} {side_to_move} - - 0 1"


def uci_to_screen_cells(move: str, my_side: str) -> tuple[tuple[int, int], tuple[int, int]]:
    """将 UCI 着法 (如 h2e2) 转换为屏幕视角的 ((r1, c1), (r2, c2))。"""
    c1 = ord(move[0]) - ord("a")
    r1 = 9 - int(move[1])
    c2 = ord(move[2]) - ord("a")
    r2 = 9 - int(move[3])
    if my_side == "b":
        r1, c1 = 9 - r1, 8 - c1
        r2, c2 = 9 - r2, 8 - c2
    return (r1, c1), (r2, c2)


def screen_cells_to_uci(src: tuple[int, int], dst: tuple[int, int], my_side: str) -> str:
    """将屏幕视角起止格转换为标准红在下 UCI 着法字符串。"""
    r1, c1 = src
    r2, c2 = dst
    if my_side == "b":
        r1, c1 = 9 - r1, 8 - c1
        r2, c2 = 9 - r2, 8 - c2
    return f"{chr(ord('a') + c1)}{9 - r1}{chr(ord('a') + c2)}{9 - r2}"


def count_pieces(board: list[list[str]]) -> int:
    """统计棋盘上当前棋子总数。"""
    return sum(1 for row in board for cell in row if cell)


def infer_uci_move(prev: list[list[str]], curr: list[list[str]], my_side: str) -> Optional[str]:
    """从前后两帧合法棋盘反推单步 UCI 着法（用于向引擎传递历史防长将）。"""
    diffs: list[tuple[int, int, str, str]] = []
    for r in range(10):
        for c in range(9):
            if prev[r][c] != curr[r][c]:
                diffs.append((r, c, prev[r][c], curr[r][c]))
    if len(diffs) != 2:
        return None
    (r1, c1, a0, a1), (r2, c2, b0, b1) = diffs
    if a0 and a1 == "" and b1 == a0 and (b0 == "" or b0.isupper() != a0.isupper()):
        return screen_cells_to_uci((r1, c1), (r2, c2), my_side)
    if b0 and b1 == "" and a1 == b0 and (a0 == "" or a0.isupper() != b0.isupper()):
        return screen_cells_to_uci((r2, c2), (r1, c1), my_side)
    return None
