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
  4) 闭环检测：未闭合明确提示；有多个闭环时逐个估周长
  5) 画清洗后轨迹 + 闭环高亮到画板，并存一份到 GPSRoute 目录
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
LOOP_MIN_ISOPERIMETRIC = 0.025 # 等周商下限 area/perimeter²：圆0.06~0.08，排除细长往返/掉头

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


def detect_loops(points, close_m=LOOP_CLOSE_M, min_len=LOOP_MIN_LEN_M,
                 min_gap_s=LOOP_MIN_GAP_S):
    """检测闭环：从点 i 出发后首次回到 i 附近（重访）且走过足够路程即成一个环。

    可识别多个环：找到一个环后从环尾继续扫描，"8 字形"/多圈都能拆出。
    返回 list of dict：start_idx/end_idx/perimeter_m/start_time/end_time/points。
    """
    n = len(points)
    if n < 5:
        return []
    cum = [0.0]
    for i in range(1, n):
        cum.append(cum[-1] + haversine(points[i - 1], points[i]))
    loops = []
    i = 0
    guard = 0
    while i < n - 2 and guard < n * 2:
        guard += 1
        found = -1
        for j in range(i + 3, n):
            if (points[j]["t"] - points[i]["t"]).total_seconds() < min_gap_s:
                continue
            if haversine(points[i], points[j]) <= close_m:
                if cum[j] - cum[i] >= min_len:
                    found = j
                    break
        if found > 0:
            seg_len = cum[found] - cum[i]
            # 封闭质量判据：把段首尾相连成多边形，用等周商 area/perimeter² 区分。
            # 圆≈0.08，规则多边形 0.05~0.08，细长往返/掉头≈0 → 排除假环。
            dev = max(haversine(points[i], points[t]) for t in range(i, found + 1))
            if dev >= max(20.0, seg_len * 0.15):
                area = _polygon_area_m2(points[i:found + 1])
                iso = area / (seg_len * seg_len) if seg_len > 0 else 0.0
                if iso >= LOOP_MIN_ISOPERIMETRIC:
                    loops.append({
                        "start_idx": i, "end_idx": found,
                        "perimeter_m": round(seg_len, 1),
                        "area_m2": round(area, 1),
                        "isoperimetric": round(iso, 4),
                        "start_time": points[i]["t"], "end_time": points[found]["t"],
                        "points": found - i + 1,
                    })
            i = found  # 从环尾继续，避免同一环重复计数
        else:
            i += 1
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
        ax.plot(lon[a:b + 1], lat[a:b + 1], "-", color=colors[k % len(colors)],
                lw=2.2, label="闭环%d (%.0fm)" % (k + 1, lp["perimeter_m"]))
        ax.scatter(lon[a], lat[a], c=colors[k % len(colors)], s=40, zorder=5)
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
    report = {
        "ok": True,
        "path": path,
        "auto_speed_limit_mps": round(max_speed, 2),
        "speed_reason": speed_reason,
        "raw_points": len(raw),
        "clean_points": len(pts),
        "dropped": dropped,
        "total_distance_m": round(dist, 1),
        "closed": bool(loops),
        "loop_count": len(loops),
        "loops": [{
            "perimeter_m": lp["perimeter_m"],
            "area_m2": lp["area_m2"],
            "isoperimetric": lp["isoperimetric"],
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
    if loops:
        print("闭环检测: 检测到 %d 个闭环" % len(loops))
        for k, lp in enumerate(loops):
            print("  闭环%d: 周长 %.1f m，%s → %s（%d 点）" % (
                k + 1, lp["perimeter_m"],
                lp["start_time"].strftime("%H:%M:%S"),
                lp["end_time"].strftime("%H:%M:%S"), lp["points"]))
    else:
        print("闭环检测: 未检测到闭环（轨迹未闭合，只统计总路程）")
    plot_track(pts, loops, path)
    return report


if __name__ == "__main__":
    gps_route_report()
