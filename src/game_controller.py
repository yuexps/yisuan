"""对局状态机与自动走棋循环模块。"""

from __future__ import annotations

import copy
import random
import threading
import time
from dataclasses import dataclass, field
from typing import Callable, Optional

from PIL import Image

from src.adb_controller import AdbController
from src.board_vision import (
    BoardGrid,
    PieceRecognizer,
    board_to_fen,
    count_pieces,
    detect_board_grid,
    detect_my_side,
    infer_uci_move,
    is_initial_position,
    uci_to_screen_cells,
    validate_board,
)
from src.engine_uci import EngineInfo, PikafishEngine, format_move_cn


@dataclass
class GameSnapshot:
    """推送给 UI 层的实时状态快照。"""

    status: str = "就绪"
    my_side: Optional[str] = None
    board: Optional[list[list[str]]] = None
    bestmove_uci: Optional[str] = None
    bestmove_cn: str = ""
    bestmove_cells: Optional[tuple[tuple[int, int], tuple[int, int]]] = None
    engine_info: EngineInfo = field(default_factory=EngineInfo)
    fen: str = ""
    running: bool = False


class GameController:
    """协调截屏识别、Pikafish 计算与 ADB 自动走棋。"""

    def __init__(
        self,
        adb: AdbController,
        engine: PikafishEngine,
        recognizer: PieceRecognizer,
        on_update: Optional[Callable[[GameSnapshot], None]] = None,
        on_log: Optional[Callable[[str], None]] = None,
    ) -> None:
        self.adb = adb
        self.engine = engine
        self.recognizer = recognizer
        self.on_update = on_update
        self.on_log = on_log

        self.grid: Optional[BoardGrid] = None
        self.auto_play: bool = True
        self.movetime_ms: int = 2000
        self.poll_interval: float = 0.05
        self.start_my_turn: bool = True

        self._stop_event = threading.Event()
        self._force_turn_event = threading.Event()
        self._thread: Optional[threading.Thread] = None
        self._snapshot = GameSnapshot()

    @property
    def is_running(self) -> bool:
        return self._thread is not None and self._thread.is_alive()

    def start(self) -> None:
        """启动对局接管循环。"""
        if self.is_running:
            return
        self._stop_event.clear()
        self._force_turn_event.clear()
        self._snapshot.running = True
        self._thread = threading.Thread(target=self._run_loop, daemon=True)
        self._thread.start()

    def stop(self) -> None:
        """停止对局循环与引擎搜索。"""
        self._stop_event.set()
        self._force_turn_event.clear()
        self.engine.stop_search()
        self._snapshot.running = False
        self._emit_status("已暂停")

    def force_my_turn(self) -> None:
        """运行中一键纠偏：立即结束等待对手，重新识别当前盘面并让我方思考走棋。"""
        if not self.is_running:
            return
        self._force_turn_event.set()
        self._log("已触发手动纠偏：立即切换为我方回合")

    def preview_once(self) -> GameSnapshot:
        """单次截屏识别当前盘面，用于界面刷新预览。"""
        img = self._safe_screencap()
        grid = self._ensure_grid(img)
        board, min_conf = self.recognizer.recognize_board(img, grid)
        ok, reason = validate_board(board)
        if not ok:
            try:
                grid = detect_board_grid(img)
                self.grid = grid
                board, min_conf = self.recognizer.recognize_board(img, grid)
                ok, reason = validate_board(board)
            except Exception:
                pass
        if not ok:
            self._emit_status(f"识别异常: {reason}")
            return self._snapshot

        side = detect_my_side(board)
        self._snapshot.board = board
        self._snapshot.my_side = side
        self._snapshot.fen = board_to_fen(board, side or "w", side or "w")
        self._snapshot.bestmove_uci = None
        self._snapshot.bestmove_cn = ""
        self._snapshot.bestmove_cells = None
        side_cn = "红方" if side == "w" else "黑方"
        self._emit_status(f"已识别 ({side_cn}，置信度 {min_conf:.2f})")
        return self._snapshot

    def analyze_once(self, execute_if_auto: bool = False) -> None:
        """独立线程执行单步识别、计算（并按需落子）。"""
        if self.is_running:
            self.force_my_turn()
            return
        threading.Thread(target=self._single_step_worker, args=(execute_if_auto,), daemon=True).start()

    def _single_step_worker(self, execute_if_auto: bool) -> None:
        try:
            img = self._safe_screencap()
            grid = self._ensure_grid(img)
            board, _ = self.recognizer.recognize_board(img, grid)
            ok, reason = validate_board(board)
            if not ok:
                self._emit_status(f"盘面校验失败: {reason}")
                return
            side = detect_my_side(board)
            assert side is not None
            self._snapshot.board = board
            self._snapshot.my_side = side
            base_fen = board_to_fen(board, side, side)
            self._think_and_maybe_move(board, side, grid, base_fen, [], allow_tap=execute_if_auto)
        except Exception as exc:
            self._log(f"单步分析失败: {exc}")
            self._emit_status(f"错误: {exc}")

    def _safe_screencap(self, retries: int = 3) -> Image.Image:
        """带自动重试的 ADB 截屏，屏蔽偶发 USB 接触或超时抖动。"""
        last_err: Optional[Exception] = None
        for attempt in range(retries):
            try:
                return self.adb.screencap()
            except Exception as exc:
                last_err = exc
                if attempt < retries - 1 and not self._stop_event.is_set():
                    time.sleep(0.35)
        assert last_err is not None
        raise last_err

    def _run_loop(self) -> None:
        try:
            self.engine.new_game()
            self._emit_status("正在定位棋盘并识别初始局面...")
            self.grid = None
            board, side, grid = self._wait_stable_valid_board(frames=1)
            if self._stop_event.is_set():
                return

            side_cn = "红方" if side == "w" else "黑方"
            is_init = is_initial_position(board, side)
            self._log(f"接管成功！我方执【{side_cn}】，局面类型：{'标准开局' if is_init else '残局/中局'}")

            my_turn = False if (is_init and side == "b") else self.start_my_turn
            if is_init and side == "b":
                self._log("检测到黑方标准开局，自动等待红方先走")

            last_board = copy.deepcopy(board)
            board_history: list[list[list[str]]] = [copy.deepcopy(board)]
            first_mover = side if my_turn else ("b" if side == "w" else "w")
            base_fen = board_to_fen(board, first_mover, side)
            move_history: list[str] = []

            while not self._stop_event.is_set():
                if my_turn:
                    moved_board, next_my_turn, used_move, game_ended = self._think_and_maybe_move(
                        last_board, side, grid, base_fen, move_history, allow_tap=self.auto_play
                    )
                    if self._stop_event.is_set():
                        break
                    if moved_board is None:
                        self._emit_status("引擎无合法着法（对局可能已结束）")
                        break
                    if game_ended:
                        self._emit_status("已绝杀，对局结束")
                        self._log("已走出一步绝杀，自动结束接管")
                        break

                    if used_move:
                        expected = _apply_screen_move(last_board, *uci_to_screen_cells(used_move, side))
                        if moved_board == expected:
                            move_history.append(used_move)
                        elif next_my_turn:
                            # 对方在我方落子期间秒应：尝试同时记录我方着法 + 对方着法
                            opp_uci = infer_uci_move(expected, moved_board, side)
                            if opp_uci:
                                move_history.extend([used_move, opp_uci])
                            else:
                                base_fen = board_to_fen(moved_board, side, side)
                                move_history.clear()
                        else:
                            opp_side = "b" if side == "w" else "w"
                            base_fen = board_to_fen(moved_board, opp_side, side)
                            move_history.clear()
                    elif moved_board != last_board:
                        base_fen = board_to_fen(moved_board, side, side)
                        move_history.clear()

                    last_board = moved_board
                    board_history.append(copy.deepcopy(moved_board))
                    if len(board_history) > 8:
                        board_history.pop(0)
                    my_turn = next_my_turn
                else:
                    self._emit_status("等待对方落子...")
                    next_board, forced, new_grid = self._wait_opponent_move(last_board, side, grid, board_history)
                    if self._stop_event.is_set() or next_board is None:
                        break
                    if new_grid is not None:
                        grid = new_grid
                        self.grid = new_grid
                    if forced:
                        base_fen = board_to_fen(next_board, side, side)
                        move_history.clear()
                    else:
                        opp_uci = infer_uci_move(last_board, next_board, side)
                        if opp_uci:
                            move_history.append(opp_uci)
                        else:
                            base_fen = board_to_fen(next_board, side, side)
                            move_history.clear()
                    last_board = next_board
                    board_history.append(copy.deepcopy(next_board))
                    if len(board_history) > 8:
                        board_history.pop(0)
                    my_turn = True
        except Exception as exc:
            self._log(f"运行异常: {exc}")
            self._emit_status(f"异常停止: {exc}")
        finally:
            self._snapshot.running = False
            self._emit_update()

    def _think_and_maybe_move(
        self,
        board: list[list[str]],
        side: str,
        grid: BoardGrid,
        base_fen: str,
        move_history: list[str],
        allow_tap: bool,
    ) -> tuple[Optional[list[list[str]]], bool, Optional[str], bool]:
        """调用 Pikafish 计算最佳着法，返回 (最新盘面, 下一步是否仍轮到我方, 着法UCI, 是否已绝杀结束)。"""
        cur_fen = board_to_fen(board, side, side)
        self._snapshot.board = board
        self._snapshot.my_side = side
        self._snapshot.fen = cur_fen
        self._emit_status("Pikafish 思考中...")

        def on_info(info: EngineInfo) -> None:
            self._snapshot.engine_info = info
            if info.pv:
                self._snapshot.bestmove_uci = info.pv[0]
                self._snapshot.bestmove_cn = format_move_cn(board, info.pv[0], side)
                self._snapshot.bestmove_cells = uci_to_screen_cells(info.pv[0], side)
            self._emit_update()

        # 优先使用含历史着法的 position 命令，规避长将与三次重复判负
        use_hist = bool(move_history)
        actual_ms = max(200, int(self.movetime_ms * random.uniform(0.8, 1.2)))
        info = self.engine.search_bestmove(
            base_fen if use_hist else cur_fen,
            movetime_ms=actual_ms,
            moves=move_history if use_hist else None,
            on_info=on_info,
        )
        if self._stop_event.is_set():
            return None, False, None, False

        # 若返回无着法，先排除历史错位或将军/吃子动画残影帧导致的临时非法局面
        if not info.bestmove and use_hist:
            move_history.clear()
            info = self.engine.search_bestmove(cur_fen, movetime_ms=actual_ms, on_info=on_info)
        if not info.bestmove and not self._stop_event.is_set():
            time.sleep(0.6)
            retry_img = self._safe_screencap()
            if retry_img is not None:
                rb, _ = self.recognizer.recognize_board(retry_img, grid)
                if validate_board(rb)[0]:
                    board = rb
                    cur_fen = board_to_fen(board, side, side)
                    move_history.clear()
                    info = self.engine.search_bestmove(cur_fen, movetime_ms=actual_ms, on_info=on_info)
        if self._stop_event.is_set() or not info.bestmove:
            return None, False, None, False

        move_uci = info.bestmove
        move_cn = format_move_cn(board, move_uci, side)
        cells = uci_to_screen_cells(move_uci, side)
        self._snapshot.engine_info = info
        self._snapshot.bestmove_uci = move_uci
        self._snapshot.bestmove_cn = move_cn
        self._snapshot.bestmove_cells = cells
        self._log(f"推荐着法: {move_cn} ({move_uci}) | 深度 {info.depth} | {info.score_text()} | 胜率 {info.win_rate_percent():.1f}%")
        self._emit_update()

        expected_board = _apply_screen_move(board, cells[0], cells[1])

        if not allow_tap:
            self._emit_status(f"推荐: {move_cn}（仅提示模式，等待棋盘变化）")
            changed = self._wait_any_board_change(board, grid)
            if changed is None:
                return None, False, None, False
            if changed != expected_board and _is_opponent_move(expected_board, changed, side):
                return changed, True, move_uci, False
            return changed, False, move_uci, False

        src_xy = grid.cell_center(cells[0][0], cells[0][1])
        dst_xy = grid.cell_center(cells[1][0], cells[1][1])
        self._emit_status(f"正在落子: {move_cn}")

        last_valid_board: Optional[list[list[str]]] = None
        for attempt in range(2):
            if self._stop_event.is_set():
                return None, False, None, False
            self.adb.execute_move(src_xy, dst_xy)
            self._snapshot.board = expected_board
            self._snapshot.bestmove_cells = None
            self._emit_update()
            time.sleep(0.45)

            cur_img = self._safe_screencap()
            cur_board, _ = self.recognizer.recognize_board(cur_img, grid)
            ok, _ = validate_board(cur_board)
            # 双方连续互吃可合法减少 2 颗子，仅当骤减 >= 3 颗子才视为特效遮挡
            if not ok or count_pieces(cur_board) <= count_pieces(board) - 3:
                time.sleep(0.65)
                cur_img = self._safe_screencap()
                cur_board, _ = self.recognizer.recognize_board(cur_img, grid)
                ok, _ = validate_board(cur_board)

            if ok:
                last_valid_board = cur_board
            if ok and cur_board != board and count_pieces(cur_board) >= count_pieces(board) - 2:
                self._snapshot.board = cur_board
                self._emit_update()
                if info.mate == 1:
                    return cur_board, False, move_uci, True
                if cur_board != expected_board and (
                    _is_opponent_move(expected_board, cur_board, side)
                    or _has_opponent_piece_left(expected_board, cur_board, side)
                ):
                    time.sleep(0.45)
                    fresh_img = self._safe_screencap()
                    if fresh_img is not None:
                        fb, _ = self.recognizer.recognize_board(fresh_img, grid)
                        if validate_board(fb)[0]:
                            cur_board = fb
                            self._snapshot.board = cur_board
                            self._emit_update()
                    self._log("检测到对方已快速应招，立即计算下一手")
                    return cur_board, True, move_uci, False
                return cur_board, False, move_uci, False

            if attempt == 0:
                self._log("未检测到落子生效，尝试补点一次...")

        self._log("落子校验异常，已同步最新真实盘面重新计算")
        time.sleep(0.4)
        fresh = last_valid_board if last_valid_board is not None else board
        self._snapshot.board = fresh
        self._emit_update()
        return fresh, True, None, False

    def _wait_opponent_move(
        self,
        ref_board: list[list[str]],
        my_side: str,
        grid: BoardGrid,
        board_history: list[list[list[str]]],
    ) -> tuple[Optional[list[list[str]]], bool, Optional[BoardGrid]]:
        """轮询截屏等待对方落子；支持离屏挂起/切回自动重校准、棋子骤减防遮挡及悔棋同步。"""
        stable_candidate: Optional[list[list[str]]] = None
        stable_count = 0
        anomaly_candidate: Optional[list[list[str]]] = None
        anomaly_since: float = 0.0
        ref_count = count_pieces(ref_board)
        away_frames = 0
        is_away = False

        while not self._stop_event.is_set():
            if self._force_turn_event.is_set():
                self._force_turn_event.clear()
                img = self._safe_screencap()
                try:
                    grid = detect_board_grid(img)
                except Exception:
                    pass
                board, _ = self.recognizer.recognize_board(img, grid)
                ok, _ = validate_board(board)
                if ok:
                    self._snapshot.board = board
                    self._emit_update()
                    return board, True, grid
                return ref_board, True, grid

            time.sleep(0.6 if is_away else self.poll_interval)
            img = self._safe_screencap()
            if is_away:
                try:
                    grid = detect_board_grid(img)
                except Exception:
                    continue

            board, _ = self.recognizer.recognize_board(img, grid)
            ok, _ = validate_board(board)
            if not ok:
                stable_candidate = None
                stable_count = 0
                anomaly_candidate = None
                away_frames += 1
                if not is_away and away_frames >= 3:
                    is_away = True
                    self._emit_status("检测到离开对局界面，等待切回...")
                continue

            if is_away:
                is_away = False
                away_frames = 0
                self._log("检测到已返回对局界面，自动恢复接管")
                self._emit_status("等待对方落子...")
            else:
                away_frames = 0

            if board == ref_board:
                stable_candidate = None
                stable_count = 0
                anomaly_candidate = None
                continue

            if count_pieces(board) <= ref_count - 2:
                stable_candidate = None
                stable_count = 0
                anomaly_candidate = None
                continue

            if _is_exact_opponent_move(ref_board, board, my_side):
                self._snapshot.board = board
                self._emit_update()
                self._log("检测到对方落子完成")
                return board, False, grid

            if not _is_opponent_move(ref_board, board, my_side):
                # 1. 命中历史盘面或棋子数增加（吃子复活）才是真正悔棋 -> 同步基准继续等对方
                if any(board == hist for hist in board_history) or count_pieces(board) > ref_count:
                    ref_board = board
                    ref_count = count_pieces(ref_board)
                    self._snapshot.board = board
                    self._emit_update()
                    anomaly_candidate = None
                    self._log("检测到悔棋回退，已自动同步基准局面")
                    continue

                # 2. 对手有棋子离位但新落点因白光圈暂时漏认：连续稳定后直接触发我方回合，绝不死等
                if _has_opponent_piece_left(ref_board, board, my_side):
                    if stable_candidate == board:
                        stable_count += 1
                    else:
                        stable_candidate = board
                        stable_count = 1
                    if stable_count >= 2:
                        self._snapshot.board = board
                        self._emit_update()
                        self._log("检测到对方棋子已移动，切换为我方思考")
                        return board, False, grid
                    continue

                now = time.time()
                if anomaly_candidate == board:
                    if now - anomaly_since >= 3.5:
                        ref_board = board
                        ref_count = count_pieces(ref_board)
                        self._snapshot.board = board
                        self._emit_update()
                        anomaly_candidate = None
                        self._log("盘面长时间稳定变化，已同步最新基准局面")
                else:
                    anomaly_candidate = board
                    anomaly_since = now
                stable_candidate = None
                stable_count = 0
                continue

            anomaly_candidate = None
            if board != self._snapshot.board:
                self._snapshot.board = board
                self._emit_update()

            if stable_candidate == board:
                stable_count += 1
            else:
                stable_candidate = board
                stable_count = 1

            if stable_count >= 2:
                self._log("检测到对方落子完成")
                return board, False, grid
        return None, False, None

    def _wait_any_board_change(self, ref_board: list[list[str]], grid: BoardGrid) -> Optional[list[list[str]]]:
        """仅提示模式下等待棋盘发生任意稳定变化。"""
        stable_candidate: Optional[list[list[str]]] = None
        stable_count = 0
        ref_count = count_pieces(ref_board)
        while not self._stop_event.is_set():
            if self._force_turn_event.is_set():
                self._force_turn_event.clear()
                return ref_board
            time.sleep(self.poll_interval)
            img = self._safe_screencap()
            board, _ = self.recognizer.recognize_board(img, grid)
            ok, _ = validate_board(board)
            if not ok or board == ref_board or count_pieces(board) <= ref_count - 2:
                stable_candidate = None
                stable_count = 0
                continue
            if stable_candidate == board:
                stable_count += 1
            else:
                stable_candidate = board
                stable_count = 1
            if stable_count >= 2:
                self._snapshot.board = board
                self._emit_update()
                return board
        return None

    def _wait_stable_valid_board(self, frames: int = 1) -> tuple[list[list[str]], str, BoardGrid]:
        """等待连续若干帧识别出一致的合法棋盘。"""
        last: Optional[list[list[str]]] = None
        count = 0
        while not self._stop_event.is_set():
            img = self._safe_screencap()
            grid = self._ensure_grid(img)
            board, _ = self.recognizer.recognize_board(img, grid)
            ok, reason = validate_board(board)
            if not ok:
                self._emit_status(f"等待棋盘稳定 ({reason})...")
                self.grid = None
                last = None
                count = 0
                time.sleep(0.4)
                continue
            side = detect_my_side(board)
            if side is None:
                time.sleep(0.4)
                continue
            if last == board:
                count += 1
            else:
                last = board
                count = 1
            if count >= frames:
                self._snapshot.board = board
                self._snapshot.my_side = side
                self._emit_update()
                return board, side, grid
            time.sleep(0.2)
        raise InterruptedError("用户取消")

    def _ensure_grid(self, img: Image.Image) -> BoardGrid:
        w, h = img.size
        if self.grid is None or self.grid.screen_w != w or self.grid.screen_h != h:
            self.grid = detect_board_grid(img)
            self._log(f"自动定位棋盘网格 ({w}x{h})")
        return self.grid

    def _emit_status(self, text: str) -> None:
        self._snapshot.status = text
        self._emit_update()

    def _emit_update(self) -> None:
        if self.on_update:
            self.on_update(self._snapshot)

    def _log(self, msg: str) -> None:
        if self.on_log:
            self.on_log(msg)


def _apply_screen_move(
    board: list[list[str]],
    src: tuple[int, int],
    dst: tuple[int, int],
) -> list[list[str]]:
    new_b = copy.deepcopy(board)
    new_b[dst[0]][dst[1]] = new_b[src[0]][src[1]]
    new_b[src[0]][src[1]] = ""
    return new_b


def _is_exact_opponent_move(prev: list[list[str]], curr: list[list[str]], my_side: str) -> bool:
    """严格判定是否恰好发生了一步合法对手走子（同一对手棋子离位并落到新位）。"""
    def is_opp(piece: str) -> bool:
        if not piece:
            return False
        return piece.islower() if my_side == "w" else piece.isupper()

    diffs = []
    for r in range(10):
        for c in range(9):
            if prev[r][c] != curr[r][c]:
                diffs.append((prev[r][c], curr[r][c]))
    if len(diffs) != 2:
        return False
    (a0, a1), (b0, b1) = diffs
    if is_opp(a0) and a1 == "" and b1 == a0 and not is_opp(b0):
        return True
    if is_opp(b0) and b1 == "" and a1 == b0 and not is_opp(a0):
        return True
    return False


def _has_opponent_piece_left(prev: list[list[str]], curr: list[list[str]], my_side: str) -> bool:
    """判断是否有对手棋子离开原位（防止新落点带白光圈漏认导致死等）。"""
    def is_opp(piece: str) -> bool:
        if not piece:
            return False
        return piece.islower() if my_side == "w" else piece.isupper()

    for r in range(10):
        for c in range(9):
            if is_opp(prev[r][c]) and curr[r][c] == "":
                return True
    return False


def _is_opponent_move(prev: list[list[str]], curr: list[list[str]], my_side: str) -> bool:
    """判断盘面变化是否符合对手走子（对手某棋子离开原位并落到新位）。"""
    def is_opp(piece: str) -> bool:
        if not piece:
            return False
        return piece.islower() if my_side == "w" else piece.isupper()

    opp_left = 0
    opp_arrived = 0
    for r in range(10):
        for c in range(9):
            p0, p1 = prev[r][c], curr[r][c]
            if p0 == p1:
                continue
            if is_opp(p0) and p1 == "":
                opp_left += 1
            if is_opp(p1) and p1 != p0:
                opp_arrived += 1
    return opp_left >= 1 and opp_arrived >= 1
