"""GPSRoute — NPUAgent 内置 GPS 轨迹分析脚本（工作目录版）。

放在 /sdcard/NPUAgent/Python/GPSRoute/gps_route.py，走 SAF workspace 桥读写，
不用原生 open()（Android 会 PermissionError）。

调用（在 run_python 工具里，一行即可，exec 后自动分析最新 GPX）：
    exec(workspace.read("Python/GPSRoute/gps_route.py", max_chars=200000))

指定文件：
    GPX_PATH = "GPSTrack/GPSTrack_2026_12_07_2.gpx"
    exec(workspace.read("Python/GPSRoute/gps_route.py", max_chars=200000))

只调函数不自动跑：
    exec(workspace.read("Python/GPSRoute/gps_route.py", max_chars=200000).replace(
        "if __name__ == '__main__':", "if False:"))
    print(gps_route_report())

功能：
  1) 自动识别速度门（从速度分布断层推断，步行/车载/高铁自适应）
  2) 清洗跳变点
  3) 总路程（主指标）
  4) 闭环检测：累计转角分圈法，支持同一区域绕多圈（如操场 3 圈）；
     未闭合明确提示，闭合圈逐个估周长，末段未走完标"未闭合段"
  5) 画清洗后轨迹 + 各圈分色高亮到画板，并存一份到 GPSRoute 目录
"""
import math
import re
import io
import json
import statistics
from datetime import datetime

# ---- 可调参数 ----
DEFAULT_MAX_SPEED_MPS = 8.0   # 样本不足时的保守默认（步行）
AUTO_SPEED_MIN = 6.0          # 自动门下限（覆盖跑步/骑行，避免误删正常点）
AUTO_SPEED_MAX = 140.0        # 自动门上限（覆盖高铁 ~500km/h）
AUTO_GAP_MIN = 2.0            # 认定"断层"的最小相邻速度比
GAP_SECONDS = 600             # 时间断点：相邻点间隔超过 10 分钟另起一段，只保留最长段
MIN_STEP_M = 0.5              # 小于此位移视为重复点
LOOP_CLOSE_M = 60.0           # 闭环首尾空间容差（米）
LOOP_MIN_LEN_M = 200.0        # 闭环最小周长（米），低于此为原地抖动不算环
LOOP_MIN_GAP_S = 180.0        # 闭环首尾最小时间间隔（秒），排除短时回摆
LOOP_MIN_ISOPERIMETRIC = 0.015 # 等周商参考下限（记录用）；闭合判定主用累计转角，等周商仅辅助
LOOP_MIN_TURN = 0.7           # 判定一圈闭合的最小累计转角（圈），掉头往返≈0 被排除

_POINT_RE = re.compile(
    r'<trkpt\s+lat="([-\d.]+)"\s+lon="([-\d.]+)">\s*'
    r'(?:<ele>([-\d.]+)</ele>\s*)?'
    r'<time>([^<]+)</time>', re.S)
R_EARTH = 6371000.0
MLAT = 111320.0


def _ws():
    w = globals().get("workspace")
    if w is None:
        w = globals().get("WS")
    return w


def haversine(a, b):
    """两点球面距离（米）。a/b 为 (lat, lon) 或含 lat/lon 键的 dict。"""
    la1, lo1 = (a["lat"], a["lon"]) if isinstance(a, dict) else a
    la2, lo2 = (b["lat"], b["lon"]) if isinstance(b, dict) else b
    p1, p2 = math.radians(la1), math.radians(la2)
    dp = p2 - p1
    dl = math.radians(lo2 - lo1)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * R_EARTH * math.asin(math.sqrt(h))


def parse_gpx(text):
    """解析 GPX 文本为点列表 [{lat, lon, ele, t}]（保留原始顺序）。"""
    out = []
    for m in _POINT_RE.finditer(text or ""):
        try:
            t = datetime.fromisoformat(m.group(4))
        except (ValueError, TypeError):
            continue
        out.append({
            "lat": float(m.group(1)),
            "lon": float(m.group(2)),
            "ele": float(m.group(3)) if m.group(3) else None,
            "t": t,
        })
    return out


def auto_speed_limit(points):
    """从相邻速度分布自动推断跳变门限（m/s），返回 (limit, reason)。

    依据：真实移动速度连续，GPS 跳变是孤立尖峰 → 速度序列的高分位
    （p95）仍落在真实移动区间，跳变集中在 p97 以上。取 p95*1.3 作门，
    留 30% 余量给高速段；极端跳变占比过高时（p95/median 异常大）退回 p90。
    上下限保护覆盖骑行到高铁。
    """
    speeds = []
    for i in range(1, len(points)):
        dt = (points[i]["t"] - points[i - 1]["t"]).total_seconds()
        if dt <= 0:
            continue
        d = haversine(points[i - 1], points[i])
        if d < MIN_STEP_M:
            continue
        speeds.append(d / dt)
    if len(speeds) < 20:
        return DEFAULT_MAX_SPEED_MPS, "样本不足(%d)，用默认门" % len(speeds)
    s = sorted(speeds)
    n = len(s)
    med = statistics.median(s)
    p95 = s[min(int(n * 0.95), n - 1)]
    p90 = s[min(int(n * 0.90), n - 1)]
    # 跳变占比过高会把 p95 抬进跳变区：与中位数相差过大时改用更保守的 p90
    if med > 0 and p95 / med > 12:
        base, tag = p90, "p95异常高，回退p90"
    else:
        base, tag = p95, "p95"
    limit = base * 1.3
    reason = "%s=%.1f m/s ×1.3" % (tag, base)
    limit = max(AUTO_SPEED_MIN, min(AUTO_SPEED_MAX, limit))
    return limit, reason


def clean(points, max_speed=DEFAULT_MAX_SPEED_MPS, gap_s=GAP_SECONDS, min_d=MIN_STEP_M):
    """按时间排序 → 断点分段只留最长段 → 速度门去跳变 → 去重复点。"""
    pts = sorted(points, key=lambda p: p["t"])
    dropped = {"back": 0, "jump": 0, "dup": 0, "split": 0}
    if not pts:
        return [], dropped
    # 断点分段：只保留点数最多的一段（剔除孤立的旧缓存点）
    segs, cur = [], [pts[0]]
    for p in pts[1:]:
        if (p["t"] - cur[-1]["t"]).total_seconds() > gap_s:
            segs.append(cur)
            cur = [p]
        else:
            cur.append(p)
    segs.append(cur)
    main = max(segs, key=len)
    dropped["split"] = len(pts) - len(main)
    # 速度门 + 去重
    out = []
    for p in main:
        if out:
            prev = out[-1]
            dt = (p["t"] - prev["t"]).total_seconds()
            d = haversine(prev, p)
            if dt <= 0:
                dropped["back"] += 1
                continue
            if d / dt > max_speed:
                dropped["jump"] += 1
                continue
            if d < min_d:
                dropped["dup"] += 1
                continue
        out.append(p)
    return out, dropped


def total_distance(points):
    """清洗后相邻点 Haversine 累加（米）—— 轨迹经过的总路程。"""
    return sum(haversine(points[i], points[i + 1]) for i in range(len(points) - 1))


def winding_turns(points):
    """相对轨迹中心的累计转角（圈数，正=逆时针，负=顺时针）。

    绕同一区域走圈时累计转角 ≈ 圈数；来回直线往返 ≈ 0。用来判断
    轨迹是否绕圈、以及大致圈数（含未闭合的半圈）。
    """
    n = len(points)
    if n < 3:
        return 0.0
    lat0 = sum(p["lat"] for p in points) / n
    lon0 = sum(p["lon"] for p in points) / n
    mlat = MLAT
    mlon = MLAT * math.cos(math.radians(lat0))
    cx, cy = lon0 * mlon, lat0 * mlat
    total = 0.0
    prev = None
    for p in points:
        x = p["lon"] * mlon - cx
        y = p["lat"] * mlat - cy
        a = math.atan2(y, x)
        if prev is not None:
            d = a - prev
            while d > math.pi:
                d -= 2 * math.pi
            while d < -math.pi:
                d += 2 * math.pi
            total += d
        prev = a
    return total / (2 * math.pi)


def detect_loops(points, close_m=LOOP_CLOSE_M, min_len=LOOP_MIN_LEN_M,
                 min_gap_s=LOOP_MIN_GAP_S):
    """累计转角分圈法检测闭环（支持同一区域多圈，如绕操场走 3 圈）。

    步骤：
      1) 用累计转角判断轨迹是否绕圈（|winding|<0.5 圈视为无圈，直接返回空）
      2) 找"回到起点附近"的过起点段，聚类取代表点作圈边界
      3) 相邻边界之间切出一圈，按 周长/首尾距/等周商 判定闭合
      4) 最后一段若未回到起点则标记闭合=False（走了半圈）

    相比旧的重访配对法，能正确处理"绕同一圈走多次"（旧法配错对漏检）。
    返回 list of dict，字段与旧版兼容并新增 closed/winding_turns/seq。
    """
    n = len(points)
    if n < 5:
        return []
    wind = winding_turns(points)
    # 累计转角不足半圈：不是绕圈轨迹（直线/往返/开放路线）
    if abs(wind) < 0.5:
        return []
    cum = [0.0]
    for i in range(1, n):
        cum.append(cum[-1] + haversine(points[i - 1], points[i]))
    p0 = points[0]
    # 过起点容差：至少 close_m，大轨迹按跨度放宽（避免小阈值漏掉偏移的圈）
    span = max(cum[-1], 1.0)
    tol = max(close_m, span * 0.02)
    visits = [0]
    for i in range(1, n):
        if (points[i]["t"] - p0["t"]).total_seconds() < min_gap_s:
            continue
        if haversine(p0, points[i]) <= tol:
            visits.append(i)
    # 聚合成过起点段（连续的访问点算一次）
    groups = []
    for i in visits:
        if not groups or i - groups[-1][-1] > 10:
            groups.append([i])
        else:
            groups[-1].append(i)
    reps = [g[len(g) // 2] for g in groups]
    # 圈边界：起点代表 + 各次过起点 + 终点
    bounds = [0] + reps[1:]
    if bounds[-1] != n - 1:
        bounds.append(n - 1)
    loops = []
    for k in range(len(bounds) - 1):
        a, b = bounds[k], bounds[k + 1]
        seg_len = cum[b] - cum[a]
        if seg_len < min_len:
            continue
        # 只有一段且覆盖整条轨迹（无真实过起点切分）→ 不是圈，跳过
        if len(bounds) == 2 and a == 0 and b == n - 1:
            continue
        seg = points[a:b + 1]
        gap = haversine(seg[0], seg[-1])
        dev = max(haversine(seg[0], p) for p in seg)
        seg_wind = winding_turns(seg)
        # 闭合判定主用累计转角：真圈≈1圈，掉头往返≈0。
        # 细长圈等周商可低到 0.02，故等周商只记录不卡；辅以首尾接近+形状展开。
        closed = False
        area = 0.0
        iso = 0.0
        if gap <= tol and dev >= max(20.0, seg_len * 0.15):
            area = _polygon_area_m2(seg)
            iso = area / (seg_len * seg_len) if seg_len > 0 else 0.0
            closed = abs(seg_wind) >= LOOP_MIN_TURN
        loops.append({
            "seq": k + 1,
            "start_idx": a, "end_idx": b,
            "perimeter_m": round(seg_len, 1),
            "area_m2": round(area, 1),
            "isoperimetric": round(iso, 4),
            "closed": closed,
            "gap_m": round(gap, 1),
            "winding_turns": round(seg_wind, 2),
            "start_time": points[a]["t"], "end_time": points[b]["t"],
            "points": b - a + 1,
        })
    return loops


def _polygon_area_m2(pts):
    """局部平面投影下的多边形面积（鞋带公式，绝对值，平方米）。"""
    n = len(pts)
    if n < 3:
        return 0.0
    lat0 = sum(p["lat"] for p in pts) / n
    mlat = MLAT
    mlon = MLAT * math.cos(math.radians(lat0))
    xy = [((p["lon"] - pts[0]["lon"]) * mlon, (p["lat"] - pts[0]["lat"]) * mlat) for p in pts]
    s = 0.0
    for k in range(n):
        x1, y1 = xy[k]
        x2, y2 = xy[(k + 1) % n]
        s += x1 * y2 - x2 * y1
    return abs(s) / 2


def latest_gpx():
    """工作目录 GPSTrack/ 下文件名最大的 .gpx（命名含日期序号，字典序即时间序）。"""
    ws = _ws()
    if ws is None:
        return ""
    names = [p for p in ws.glob("GPSTrack/*.gpx") if p.endswith(".gpx")]
    return max(names) if names else ""


def plot_track(points, loops, path):
    """画清洗后轨迹 + 闭环高亮；figure 留给 run_code 渲染画板，并存一份到 GPSRoute。"""
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    fig, ax = plt.subplots(figsize=(8, 9))
    lon = [p["lon"] for p in points]
    lat = [p["lat"] for p in points]
    ax.plot(lon, lat, "-", color="#4a6fa5", lw=1, alpha=0.7, label="清洗后轨迹")
    colors = ["#c0392b", "#8e44ad", "#e67e22", "#16a085", "#2980b9"]
    for k, lp in enumerate(loops or []):
        a, b = lp["start_idx"], lp["end_idx"]
        closed = lp.get("closed", True)
        col = colors[k % len(colors)] if closed else "#7f8c8d"
        ax.plot(lon[a:b + 1], lat[a:b + 1], "-" if closed else "--", color=col,
                lw=2.4 if closed else 1.8,
                label=("第%d圈 %.0fm" % (k + 1, lp["perimeter_m"])) if closed
                      else ("第%d段(未闭合) %.0fm" % (k + 1, lp["perimeter_m"])))
        ax.scatter(lon[a], lat[a], c=col, s=40, zorder=5)
    ax.scatter(lon[0], lat[0], c="tab:green", s=70, zorder=6, label="起点")
    ax.scatter(lon[-1], lat[-1], c="tab:red", s=70, zorder=6, label="终点")
    ax.set_aspect("equal", adjustable="datalim")
    ax.ticklabel_format(style="plain", useOffset=False)
    ax.set_xlabel("经度")
    ax.set_ylabel("纬度")
    ax.set_title("GPS 轨迹 · %s" % (path.split("/")[-1] if path else "最新轨迹"))
    ax.legend(loc="best", fontsize=8)
    ax.grid(alpha=0.25)
    fig.tight_layout()
    # 额外存一份到 GPSRoute 目录（画板那份由 run_code 渲染，不依赖落盘）。
    # 旧版 APK 的 workspace 桥没有 write_bytes：此时跳过落盘，画板照常显示。
    try:
        ws = _ws()
        if ws is not None and hasattr(ws, "write_bytes"):
            buf = io.BytesIO()
            fig.savefig(buf, format="png", dpi=110)
            ws.write_bytes("Python/GPSRoute/track_clean.png", buf.getvalue())
    except Exception:
        pass
    return fig


def gps_route_report(path=None, max_speed=None):
    """完整分析：读 GPX → 自动速度门 → 清洗 → 总路程 → 闭环 → 绘图 → 报告 dict。

    总路程是主指标；只有检测到闭环时才估算每个闭环周长。
    """
    ws = _ws()
    if ws is None:
        return {"ok": False, "error": "workspace 不可用；请在 run_python 工具里调用"}
    if not path:
        path = globals().get("GPX_PATH") or latest_gpx()
    if not path:
        return {"ok": False, "error": "GPSTrack/ 下没有 .gpx 文件"}
    text = ws.read(path, max_chars=2000000)
    raw = parse_gpx(text)
    if not raw:
        return {"ok": False, "error": "未解析到 trkpt：%s" % path}
    if max_speed is None:
        max_speed, speed_reason = auto_speed_limit(raw)
    else:
        speed_reason = "手动指定"
    pts, dropped = clean(raw, max_speed)
    if len(pts) < 2:
        return {"ok": False, "error": "清洗后点数不足", "dropped": dropped}
    dist = total_distance(pts)
    loops = detect_loops(pts)
    wind = winding_turns(pts)
    closed_loops = [lp for lp in loops if lp.get("closed")]
    report = {
        "ok": True,
        "path": path,
        "auto_speed_limit_mps": round(max_speed, 2),
        "speed_reason": speed_reason,
        "raw_points": len(raw),
        "clean_points": len(pts),
        "dropped": dropped,
        "total_distance_m": round(dist, 1),
        "winding_turns": round(wind, 2),
        "closed": bool(closed_loops),
        "loop_count": len(closed_loops),
        "loops": [{
            "seq": lp["seq"],
            "perimeter_m": lp["perimeter_m"],
            "area_m2": lp["area_m2"],
            "isoperimetric": lp["isoperimetric"],
            "closed": lp["closed"],
            "gap_m": lp["gap_m"],
            "winding_turns": lp["winding_turns"],
            "start_time": lp["start_time"].isoformat(),
            "end_time": lp["end_time"].isoformat(),
            "points": lp["points"],
        } for lp in loops],
    }
    print("=== GPSRoute 轨迹分析 ===")
    print("文件: %s" % path)
    print("自动速度门: %.1f m/s（%s）" % (max_speed, speed_reason))
    print("点数: 原始 %d → 清洗后 %d（分段 %d / 跳变 %d / 重复 %d / 倒序 %d）" % (
        len(raw), len(pts), dropped["split"], dropped["jump"], dropped["dup"], dropped["back"]))
    print("总路程: %.1f m（%.2f km）" % (dist, dist / 1000))
    print("累计转角: %.2f 圈（%s）" % (wind, "逆时针" if wind >= 0 else "顺时针"))
    if closed_loops:
        print("闭环检测: 检测到 %d 个闭合圈（累计 %d 段）" % (len(closed_loops), len(loops)))
        for lp in loops:
            tag = "闭合圈" if lp["closed"] else "未闭合段"
            print("  第%d段[%s]: 周长 %.1f m，%s → %s（%d 点）" % (
                lp["seq"], tag, lp["perimeter_m"],
                lp["start_time"].strftime("%H:%M:%S"),
                lp["end_time"].strftime("%H:%M:%S"), lp["points"]))
    else:
        print("闭环检测: 未检测到闭合圈（轨迹未闭合，只统计总路程）")
    plot_track(pts, loops, path)
    return report


if __name__ == "__main__":
    gps_route_report()
