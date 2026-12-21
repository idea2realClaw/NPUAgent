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
    """工作目录 GPSTrack/ 下文件名最大的 .gpx（命名含日期序号，字典序即时间序）。

    只读 GPSTrack/ 这一层目录：workspace.files("") 会递归枚举整棵工作目录，
    缓存了几千张瓦片后 SAF 逐项跨进程调用会让这里慢到十几秒。GPSTrack/ 下
    只有 .gpx 文件，用 files("GPSTrack") 的非递归列举即可。
    """
    ws = _ws()
    if ws is None:
        return ""
    try:
        names = [p for p in ws.list("GPSTrack") if p.endswith(".gpx")]
    except Exception:
        names = []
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
            # Ownership sidecar: /gpsroute-image streams this PNG only when it belongs
            # to the GPX the viewer is showing, so switching tracks never shows stale.
            ws.write("Python/GPSRoute/track_clean.meta.json", json.dumps(
                {"ok": True, "path": path or ""}, ensure_ascii=False))
    except Exception:
        pass
    return fig


def gps_route_report(path=None, max_speed=None, plot=True):
    """完整分析：读 GPX → 自动速度门 → 清洗 → 总路程 → 闭环 → 报告 dict。

    总路程是主指标；只有检测到闭环时才估算每个闭环周长。
    plot=False 时跳过 matplotlib 绘图（/gpsroute 分析按钮只要数字卡片）。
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
    if plot:
        plot_track(pts, loops, path)
    return report


def gps_route_points(path=None, max_speed=None):
    """供 /gpsroute-points 使用：返回清洗后的 GPS 点（WGS-84 原始坐标，不加偏）。

    与 gps_route_report 共用 parse_gpx / auto_speed_limit / clean 同一套逻辑，
    但不调用 plot_track，避免每次取点都重跑 matplotlib。前端拿到点后可直接在
    CGCS2000/WGS84 底图（如天地图）上画折线；换成 GCJ-02 底图需自行纠偏。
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
    # 5 位小数约 1 米精度，足够在底图上画折线；比 6 位每点省 ~6 字节。
    # 关键: Kotlin 的 run_code stdout 默认上限 20000 字符, 几千点的 JSON 会被截断成
    # 非法 JSON -> /gpsroute-points 返回 "bad GPSRoute points result"。这里调用方
    # 已用 max_stdout=2_000_000 放大上限, 仍需压缩体积以免 WebView 解析过慢。
    return {
        "ok": True,
        "path": path,
        "auto_speed_limit_mps": round(max_speed, 2),
        "speed_reason": speed_reason,
        "raw_points": len(raw),
        "clean_points": len(pts),
        "points": [[round(p["lat"], 5), round(p["lon"], 5)] for p in pts],
    }


def _basemap_geojson(varname):
    """Kotlin 把精简后的 GeoJSON base64 注入到指定全局变量，按需解码。"""
    b64 = globals().get(varname)
    if not b64:
        return None
    try:
        import base64
        return json.loads(base64.b64decode(b64).decode("utf-8"))
    except Exception:
        return None


def _geom_bbox(geom):
    """返回几何的 (minlon,minlat,maxlon,maxlat)。"""
    xs, ys = [], []

    def walk(c):
        if c and isinstance(c[0], (int, float)):
            xs.append(c[0]); ys.append(c[1])
        else:
            for x in c:
                walk(x)
    walk(geom["coordinates"])
    if not xs:
        return None
    return min(xs), min(ys), max(xs), max(ys)


def _draw_geom(ax, geom, color, lw, alpha=1.0, **kw):
    """把一个 GeoJSON 几何的所有 ring/line 画到 ax。kw 透传给 ax.plot（如 ls/zorder）。"""
    t = geom["type"]
    c = geom["coordinates"]
    style = dict(color=color, lw=lw, alpha=alpha, zorder=1)
    style.update(kw)
    if t == "Polygon":
        polys = [c]
    elif t == "MultiPolygon":
        polys = c
    else:
        polys = None
    if polys is not None:
        for poly in polys:
            for ring in poly:
                if len(ring) >= 2:
                    ax.plot([p[0] for p in ring], [p[1] for p in ring], **style)
        return
    lines = [c] if t == "LineString" else c if t == "MultiLineString" else []
    for ln in lines:
        if len(ln) >= 2:
            ax.plot([p[0] for p in ln], [p[1] for p in ln], **style)


_LABEL_JUNK = {"境界线", "九段线", "南海诸岛", "省界"}

def _label_positions(gj, bx0, by0, bx1, by1, label_key="name", limit=14):
    """挑出与视野相交的要素，用「要素 bbox 与视野的交集中心」当标注点。
    （不能用整要素中心：广州中心在从化，轨迹在珠三角，整中心在视野外会被漏标。）
    按交集中心到视野中心距离排序取前 limit 个，避免满屏文字。
    """
    cx, cy = (bx0 + bx1) / 2.0, (by0 + by1) / 2.0
    pos = []
    seen = set()
    for ft in gj.get("features", []):
        nm = ft.get("properties", {}).get(label_key, "") or ""
        nm = str(nm).strip()
        if not nm or nm in seen or nm in _LABEL_JUNK:
            continue
        bb = _geom_bbox(ft["geometry"])
        if not bb:
            continue
        gx0, gy0, gx1, gy1 = bb
        if gx1 < bx0 or gx0 > bx1 or gy1 < by0 or gy0 > by1:
            continue
        # 交集中心：保证标注点必落在视野内、且尽量贴近该市/河在视野里的那部分
        ix0, iy0 = max(gx0, bx0), max(gy0, by0)
        ix1, iy1 = min(gx1, bx1), min(gy1, by1)
        mx, my = (ix0 + ix1) / 2.0, (iy0 + iy1) / 2.0
        seen.add(nm)
        pos.append(((mx - cx) ** 2 + (my - cy) ** 2, nm, mx, my))
    pos.sort(key=lambda t: t[0])
    return [(p[1], p[2], p[3]) for p in pos[:limit]]


def _fill_land(ax, gj, bx0, by0, bx1, by1, color="#f5f2e9"):
    """给与视野相交的陆地（市/省多边形）填极浅暖色，海域留背景蓝，海陆一眼可分。"""
    if not gj:
        return
    for ft in gj.get("features", []):
        nm = ft.get("properties", {}).get("name", "") or ""
        if nm in _LABEL_JUNK:
            continue
        bb = _geom_bbox(ft["geometry"])
        if not bb:
            continue
        gx0, gy0, gx1, gy1 = bb
        if gx1 < bx0 or gx0 > bx1 or gy1 < by0 or gy0 > by1:
            continue
        g = ft["geometry"]
        polys = ([g["coordinates"]] if g["type"] == "Polygon"
                 else g["coordinates"] if g["type"] == "MultiPolygon" else [])
        for poly in polys:
            ring = poly[0] if poly else []
            if len(ring) >= 3:
                ax.fill([p[0] for p in ring], [p[1] for p in ring],
                        color=color, zorder=0, linewidth=0)


def gps_route_diagnose(path=None):
    """诊断 GPX 与瓦片下载范围：定位"假数据把 bbox 拉到全中国"的问题。

    返回 dict，包含：原始/清洗点数、各自经纬度范围、被丢弃点明细、自动速度门、
    轨迹 bbox、Z8/Z13/Z16 瓦片网格范围与瓦片数、以及 bbox 跨度诊断。
    Kotlin 侧把结果写入 NPUAgent/log/ 供离线分析（无需 USB/logcat）。
    """
    ws = _ws()
    if ws is None:
        return {"ok": False, "error": "workspace 不可用"}
    if not path:
        path = globals().get("GPX_PATH") or latest_gpx()
    if not path:
        return {"ok": False, "error": "GPSTrack/ 下没有 .gpx 文件"}
    try:
        text = ws.read(path, max_chars=2000000)
    except Exception as e:
        return {"ok": False, "error": "读 GPX 失败: %s" % e}
    raw = parse_gpx(text)
    if not raw:
        return {"ok": False, "error": "未解析到 trkpt"}
    max_speed, speed_reason = auto_speed_limit(raw)
    pts, dropped = clean(raw, max_speed)
    n = max(len(pts), 1)
    clat = sum(float(p["lat"]) for p in pts) / n
    clon = sum(float(p["lon"]) for p in pts) / n

    def bounds(points):
        if not points:
            return None
        lo = [float(p["lon"]) for p in points]
        la = [float(p["lat"]) for p in points]
        return {"min_lon": round(min(lo), 5), "max_lon": round(max(lo), 5),
                "min_lat": round(min(la), 5), "max_lat": round(max(la), 5)}

    # 找出被速度门剔除的跳变点（离群点）：它们的坐标决定 bbox 是否被拉飞
    keep = set(id(p) for p in pts)
    outliers = []
    for p in raw:
        if id(p) in keep:
            continue
        d = haversine((clat, clon), p)
        if d > 5000:  # 离清洗后中心 >5km 才算可疑远点
            outliers.append({"lat": round(p["lat"], 5), "lon": round(p["lon"], 5),
                             "dist_km": round(d / 1000.0, 1),
                             "time": p["t"].isoformat() if hasattr(p["t"], "isoformat") else str(p["t"])})
    outliers = sorted(outliers, key=lambda o: -o["dist_km"])[:20]

    bbox = _hd_track_bbox(pts)
    grids = {}
    for z in (8, 13, 16):
        tx0, ty0, tx1, ty1 = _hd_grid(bbox, z)
        grids["z%d" % z] = {"x": [tx0, tx1], "y": [ty0, ty1],
                           "tiles": (tx1 - tx0 + 1) * (ty1 - ty0 + 1)}
    w, s, e, nn = bbox
    span_lon = e - w
    span_lat = nn - s
    # 香港九龙参考点 ~114.17E, 22.32N；bbox 中心离它多远（km）用于判断"是否飞到全中国"
    hk_dist = haversine((22.3193, 114.1694), ((s + nn) / 2.0, (w + e) / 2.0)) / 1000.0
    return {
        "ok": True, "path": path,
        "raw_points": len(raw), "clean_points": len(pts), "dropped": dropped,
        "auto_speed_limit_mps": round(max_speed, 2), "speed_reason": speed_reason,
        "clean_center": {"lat": round(clat, 5), "lon": round(clon, 5)},
        "raw_bounds": bounds(raw), "clean_bounds": bounds(pts),
        "suspect_outliers": outliers,
        "track_bbox": [round(v, 5) for v in bbox],
        "bbox_span_deg": {"lon": round(span_lon, 4), "lat": round(span_lat, 4)},
        "bbox_center_km_from_Kowloon": round(hk_dist, 1),
        "tile_grids": grids,
    }


def gps_route_map(path=None, max_speed=None):
    """带行政底图的轨迹图：省界 + 地级市界 + 一级河流 + 九段线 + 地名 + 清洗轨迹。
    坐标同为 CGCS2000/WGS84，轨迹与各图层可直接叠加，无需纠偏。零 Key 离线。
    输出写到工作目录 Python/GPSRoute/track_map.png，返回报告 dict。
    """
    ws = _ws()
    if ws is None:
        return {"ok": False, "error": "workspace 不可用"}
    if not path:
        path = globals().get("GPX_PATH") or latest_gpx()
    if not path:
        return {"ok": False, "error": "GPSTrack/ 下没有 .gpx 文件"}
    text = ws.read(path, max_chars=2000000)
    raw = parse_gpx(text)
    if not raw:
        return {"ok": False, "error": "未解析到 trkpt：%s" % path}
    if max_speed is None:
        max_speed, _ = auto_speed_limit(raw)
    pts, _ = clean(raw, max_speed)
    if len(pts) < 2:
        return {"ok": False, "error": "清洗后点数不足"}

    lons = [p["lon"] for p in pts]
    lats = [p["lat"] for p in pts]
    minx, maxx, minl, maxh = min(lons), max(lons), min(lats), max(lats)
    spanx = max(maxx - minx, 0.02)
    spany = max(maxh - minl, 0.02)
    # 视野稍放宽一点，能看到轨迹周边的地级市与河流
    pad = 0.45
    bx0, bx1 = minx - spanx * pad, maxx + spanx * pad
    by0, by1 = minl - spany * pad, maxh + spany * pad

    prov = _basemap_geojson("CHINA_GEOJSON_B64")
    city = _basemap_geojson("CHINA_CITY_GEOJSON_B64")
    river = _basemap_geojson("CHINA_RIVER_GEOJSON_B64")

    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    fig, ax = plt.subplots(figsize=(9, 8))
    # 背景浅蓝代表海；陆地填浅暖色，珠江口/海域一眼可辨
    ax.set_facecolor("#dcecf5")
    fig.patch.set_facecolor("white")
    if city:
        _fill_land(ax, city, bx0, by0, bx1, by1)
    elif prov:
        _fill_land(ax, prov, bx0, by0, bx1, by1)

    def draw_layer(gj, color, lw, alpha, dash=None, boundary_kw=None, name_filter=None):
        if not gj:
            return 0
        n = 0
        for ft in gj.get("features", []):
            nm = ft.get("properties", {}).get("name", "") or ""
            if name_filter and not name_filter(nm):
                continue
            bb = _geom_bbox(ft["geometry"])
            if not bb:
                continue
            gx0, gy0, gx1, gy1 = bb
            if gx1 < bx0 or gx0 > bx1 or gy1 < by0 or gy0 > by1:
                continue
            kw = dict(color=color, lw=lw, alpha=alpha, zorder=1)
            if dash:
                kw["ls"] = dash
            if boundary_kw and boundary_kw(nm):
                kw["color"] = "#404040"
                kw["lw"] = lw + 0.3
                kw["alpha"] = 0.9
            _draw_geom(ax, ft["geometry"], **kw)
            n += 1
        return n

    # 1) 省界（浅灰）
    n_prov = draw_layer(prov, "#b0b0b0", 0.8, 0.8,
                        boundary_kw=lambda nm: nm == "境界线")
    # 2) 地级市界（更浅、更细，虚线，压在省界下层视觉不抢）
    n_city = draw_layer(city, "#9aa7b0", 0.55, 0.7, dash=":")
    # 3) 一级河流（深蓝加粗，压轨迹下层；要能在暖色陆地和蓝色海域上都看清）
    n_river = draw_layer(river, "#1b5e8c", 1.8, 0.9)

    # 4) 轨迹
    ax.plot(lons, lats, "-", color="#c0392b", lw=2.4, zorder=5, label="清洗后轨迹")
    ax.scatter([lons[0]], [lats[0]], c="tab:green", s=75, zorder=6, label="起点")
    ax.scatter([lons[-1]], [lats[-1]], c="tab:blue", s=75, zorder=6, label="终点")

    # 5) 地名标注：地级市名（灰蓝）+ 河名（蓝），只标视野中心附近的，防满屏
    if city:
        for nm, mx, my in _label_positions(city, bx0, by0, bx1, by1, "name", limit=14):
            ax.text(mx, my, nm, fontsize=8.5, color="#2c4657", zorder=7,
                    ha="center", va="center", fontweight="bold",
                    bbox=dict(boxstyle="round,pad=0.2", fc="white", ec="#9aa7b0", lw=0.4, alpha=0.85))
    if river:
        for nm, mx, my in _label_positions(river, bx0, by0, bx1, by1, "name", limit=8):
            ax.text(mx, my, nm, fontsize=7.5, color="#1f5f9e", zorder=7,
                    ha="center", va="center",
                    bbox=dict(boxstyle="round,pad=0.12", fc="#eaf3fb", ec="none", alpha=0.8))

    ax.set_xlim(bx0, bx1)
    ax.set_ylim(by0, by1)
    ax.set_aspect("equal", adjustable="box")
    try:
        ax.ticklabel_format(style="plain", useOffset=False)
    except Exception:
        pass
    ax.set_xlabel("经度")
    ax.set_ylabel("纬度")
    fname = path.split("/")[-1] if path else "最新轨迹"
    ax.set_title("GPS 轨迹底图 · %s" % fname, fontsize=11)
    ax.legend(loc="best", fontsize=8)
    # 审图号声明（合规要求：标注底图来源与审图号）
    fig.text(0.01, 0.01,
             "底图：省界 GS(2024)0650 · 市界/河流(开源WGS84) · 蓝底=海域 · 仅供可视化",
             fontsize=7.2, color="#555555")
    fig.tight_layout(rect=(0, 0.03, 1, 1))
    rel = "Python/GPSRoute/track_map.png"
    import io as _io
    buf = _io.BytesIO()
    fig.savefig(buf, format="png", dpi=110)
    plt.close(fig)
    try:
        w = _ws()
        if w is not None and hasattr(w, "write_bytes"):
            w.write_bytes(rel, buf.getvalue())
            # Sidecar lets the viewer stream this cached PNG without re-parsing the GPX
            # and re-running matplotlib on every click.
            w.write("Python/GPSRoute/track_map.meta.json", json.dumps(
                {"ok": True, "path": path, "image": rel, "bounds": [bx0, by0, bx1, by1]},
                ensure_ascii=False))
    except Exception:
        pass
    return {"ok": True, "path": path, "prov_drawn": n_prov, "city_drawn": n_city,
            "river_drawn": n_river, "clean_points": len(pts),
            "image": rel, "image_bytes": len(buf.getvalue()),
            "bounds": [bx0, by0, bx1, by1]}


# ---------------------------------------------------------------------------
# Online HD basemap from Tianditu tiles (user-supplied key, decrypted in-app).
# Tiles are cached under the working directory so repeated zoom-ins don't
# re-download. Coordinates use Web Mercator (EPSG:3857) for both tiles and track.
# ---------------------------------------------------------------------------

_TILE_SIZE = 256
_HD_TILE_LIMIT = 144  # max tiles per layer per render (keeps personal-key quota sane)
_HD_MAX_Z = 16        # hard ceiling: z16 is the finest offline level we support
_HD_CORRIDOR_M = 1000  # z16 offline cache: tiles within 1km of the cleaned track
_FULL_MARKER = "Python/GPSRoute/hdtiles/z16_full.ready"       # legacy whole-bbox marker
_FULL_NEAR_MARKER = "Python/GPSRoute/hdtiles/z16_near.ready"  # new near-track marker
_HD_LAST_TILE_ERROR = ""  # last sanitised tile-fetch failure, for actionable UI errors


def _hd_scrub(text, key=None):
    """Never let the Tianditu tk leak into an error string shown in the UI."""
    s = str(text or "")
    if key:
        s = s.replace(str(key), "[REDACTED]")
    return s[:240]


def _lonlat_to_tile(lon, lat, z):
    """WGS84 lon/lat -> Web Mercator fractional tile x/y at zoom z."""
    import math
    n = float(2 ** z)
    xt = (lon + 180.0) / 360.0 * n
    lat_r = math.radians(max(-85.05112878, min(85.05112878, lat)))
    yt = (1.0 - math.asinh(math.tan(lat_r)) / math.pi) / 2.0 * n
    return xt, yt


def _tile_to_lonlat(xt, yt, z):
    """Web Mercator tile x/y (float) -> WGS84 lon/lat at zoom z."""
    import math
    n = float(2 ** z)
    lon = xt / n * 360.0 - 180.0
    lat = math.degrees(math.atan(math.sinh(math.pi * (1.0 - 2.0 * yt / n))))
    return lon, lat


def _to_rgba_u8(img):
    """Normalize a matplotlib-decoded tile to uint8 RGBA.

    Tianditu vec/cva tiles are paletted PNGs; cva carries a tRNS chunk, so matplotlib
    yields float RGBA where *transparent* pixels have black RGB. Dropping alpha would
    paint the whole label tile black. We keep alpha and composite onto the base canvas.
    """
    import numpy as np
    if getattr(img, "ndim", 0) == 4:  # defensive: stacked frames
        img = img[0]
    arr = (np.clip(img, 0, 1) * 255).astype(np.uint8) if img.dtype.kind == "f" else img.astype(np.uint8)
    if arr.ndim == 2:
        arr = np.repeat(arr[:, :, None], 3, axis=2)
    h, w = arr.shape[:2]
    if arr.shape[2] == 3:
        arr = np.concatenate([arr, np.full((h, w, 1), 255, dtype=np.uint8)], axis=2)
    return arr[:, :, :4]


def _hd_tile_rel(layer, z, x, y):
    return "Python/GPSRoute/tiles/%s/%d/%d_%d.png" % (layer, z, x, y)


def _hd_fetch_tile(layer, z, x, y, key):
    """Network-only fetch of one Tianditu tile. Returns PNG bytes or b''. No cache I/O.

    HTTP first: this is the path that works reliably from Chaquopy on Android with the
    browser-end Tianditu key. Some desktop networks block plain HTTP, so HTTPS remains
    as a fallback. Trying HTTPS first cost ~15s per tile on the phone and made the
    viewer appear stuck at "downloading z13".
    """
    import urllib.request
    global _HD_LAST_TILE_ERROR
    sub = (x + y) % 8
    last = ""
    for scheme in ("http", "https"):
        url = ("%s://t%d.tianditu.gov.cn/%s_w/wmts?SERVICE=WMTS&REQUEST=GetTile"
               "&VERSION=1.0.0&LAYER=%s&STYLE=default&TILEMATRIXSET=w&FORMAT=tiles"
               "&TILEMATRIX=%d&TILEROW=%d&TILECOL=%d&tk=%s") % (
                   scheme, sub, layer, layer, z, y, x, key)
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 NPUAgent-GPSRoute"})
            with urllib.request.urlopen(req, timeout=8) as resp:
                data = resp.read()
                status = getattr(resp, "status", 0)
            if data[:8] == b"\x89PNG\r\n\x1a\n":
                _HD_LAST_TILE_ERROR = ""
                return data
            last = "%s %s: returned non-PNG (%d bytes)" % (scheme, status, len(data))
        except Exception as e:
            last = "%s %s: %s" % (scheme, type(e).__name__, _hd_scrub(e, key))
    _HD_LAST_TILE_ERROR = _hd_scrub(last, key)
    return b""


def _hd_tile(layer, z, x, y, key, offline_only=False, have=None):
    """Fetch one Tianditu tile (with on-disk cache). Returns bytes or b''.

    offline_only=True never touches the network — used once the z16 full region cache
    is complete, so zoom/pan inside it can never trigger another download.
    `have` is the one-shot directory listing of cached tile filenames: when present,
    a missing tile is rejected without a per-file SAF resolve (5 findFile calls).
    """
    ws = _ws()
    if ws is None:
        return b""
    # `have` is the one-shot directory listing. A name missing from it means
    # "not cached on disk" — only offline mode can reject it. In online mode we
    # must still fetch it; the old early return here starved fresh installs of
    # every tile and left the viewer stuck at "download z13".
    if offline_only and have is not None and ("%d_%d.png" % (x, y)) not in have:
        return b""
    rel = _hd_tile_rel(layer, z, x, y)
    try:
        cached = ws.read_bytes(rel) if hasattr(ws, "read_bytes") else b""
        if cached[:8] == b"\x89PNG\r\n\x1a\n":
            return cached
    except Exception:
        pass
    if offline_only:
        return b""
    data = _hd_fetch_tile(layer, z, x, y, key)
    if data:
        try:
            ws.write_bytes(rel, data)
        except Exception:
            pass
    return data


def _hd_progress(ws, done, total, phase):
    """Best-effort progress push; safe no-op on older workspace bridges."""
    try:
        ws.report_progress(done, total, phase)
    except Exception:
        pass


def _hd_track_bbox(pts, pad=0.25):
    """(west, south, east, north) of the cleaned track with fractional padding."""
    lons = [p["lon"] for p in pts]
    lats = [p["lat"] for p in pts]
    minx, maxx, minl, maxh = min(lons), max(lons), min(lats), max(lats)
    spanx = max(maxx - minx, 0.02)
    spany = max(maxh - minl, 0.02)
    return (minx - spanx * pad, minl - spany * pad,
            maxx + spanx * pad, maxh + spany * pad)


def _hd_grid(bbox, z):
    """Tile range covering a (w,s,e,n) bbox at zoom z -> tx0,ty0,tx1,ty1."""
    west, south, east, north = bbox
    fx0, fy1 = _lonlat_to_tile(west, north, z)   # top-left
    fx1, fy0 = _lonlat_to_tile(east, south, z)   # bottom-right
    tx0, tx1 = min(int(fx0), int(fx1)), max(int(fx0), int(fx1))
    ty0, ty1 = min(int(fy1), int(fy0)), max(int(fy1), int(fy0))
    return tx0, ty0, tx1, ty1


def _hd_cache_rel(z, tx0, ty0, nx, ny):
    return "Python/GPSRoute/hdtiles/z%d_x%d_y%d_n%d_%d.png" % (z, tx0, ty0, nx, ny)


def _hd_write_base_marker(ws, path, image, bounds, z, image_bytes):
    """Cache z13 whole-track HD metadata so opening the viewer never needs Python."""
    if int(z) != 13:
        return
    try:
        ws.write("Python/GPSRoute/hdtiles/z13_base.json", json.dumps(
            {"ok": True, "path": path or "", "image": image, "zoom": 13,
             "bounds": bounds, "image_bytes": int(image_bytes)}, ensure_ascii=False))
    except Exception:
        pass


def _hd_write_track_tag(ws, image_rel, path):
    """Record which GPX a composite PNG was drawn from.

    The composite bakes in the cleaned track line, so a cache hit keyed only by the
    tile window can reuse another track's image when two GPX tracks overlap. This tiny
    sidecar lets every cache-hit path reject a composite drawn from a different track.
    Failures are non-fatal (older caches without a tag are treated as unknown and, when
    a specific track is known, are not reused).
    """
    try:
        ws.write(image_rel + ".track.json",
                 json.dumps({"path": path or ""}, ensure_ascii=False))
    except Exception:
        pass


def _hd_track_tag_ok(ws, image_rel, path):
    """True only if the composite's sidecar confirms it belongs to `path`."""
    if not path:
        return False
    try:
        tag = json.loads(ws.read(image_rel + ".track.json", max_chars=2000))
        return tag.get("path", "") == path
    except Exception:
        return False


def _hd_load_points(ws, path):
    """Parse + clean the newest GPX; returns cleaned points or None."""
    if not path:
        path = globals().get("GPX_PATH") or latest_gpx()
    if not path:
        return None
    try:
        text = ws.read(path, max_chars=2000000)
    except Exception:
        return None
    raw = parse_gpx(text)
    if not raw:
        return None
    max_speed, _ = auto_speed_limit(raw)
    pts, _ = clean(raw, max_speed)
    return pts if len(pts) >= 2 else None


def gps_route_hd_base(path=None):
    """Check whether the whole-track z13 HD composite already exists in cache.

    Lets the viewer use the z13 HD image directly as its base map (instead of the
    coarse offline province-outline image) once it has been generated. No network,
    no key required — just a cache lookup. Returns bounds for view anchoring.
    """
    ws = _ws()
    if ws is None:
        return {"ok": False, "error": "workspace 不可用"}
    pts = _hd_load_points(ws, path)
    if not pts:
        return {"ok": True, "available": False}
    bbox = _hd_track_bbox(pts)
    tx0, ty0, tx1, ty1 = _hd_grid(bbox, 13)
    nx, ny = tx1 - tx0 + 1, ty1 - ty0 + 1
    rel = _hd_cache_rel(13, tx0, ty0, nx, ny)
    try:
        data = ws.read_bytes(rel) if hasattr(ws, "read_bytes") else b""
    except Exception:
        data = b""
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        return {"ok": True, "available": False}
    west, north = _tile_to_lonlat(tx0, ty0, 13)
    east, south = _tile_to_lonlat(tx1 + 1, ty1 + 1, 13)
    return {"ok": True, "available": True, "image": rel, "zoom": 13,
            "bounds": [west, south, east, north], "image_bytes": len(data)}


def _hd_point_seg_dist_m(px, py, ax, ay, bx, by):
    """Shortest distance from a point to a segment, in local metres."""
    import math
    dx, dy = bx - ax, by - ay
    if abs(dx) < 1e-9 and abs(dy) < 1e-9:
        return math.hypot(px - ax, py - ay)
    t = ((px - ax) * dx + (py - ay) * dy) / (dx * dx + dy * dy)
    t = max(0.0, min(1.0, t))
    return math.hypot(px - (ax + t * dx), py - (ay + t * dy))


def _hd_seg_rect_dist_m(ax, ay, bx, by, rect):
    """Minimum distance between a segment and an axis-aligned rectangle (local metres).

    rect is (x0, y0, x1, y1) with x0<=x1, y0<=y1. Uses Liang-Barsky for the
    intersecting case; otherwise the closest feature is an endpoint or a corner.
    """
    import math
    x0, y0, x1, y1 = rect
    dx, dy = bx - ax, by - ay
    p = (-dx, dx, -dy, dy)
    q = (ax - x0, x1 - ax, ay - y0, y1 - ay)
    u0, u1 = 0.0, 1.0
    intersects = True
    for pi, qi in zip(p, q):
        if abs(pi) < 1e-12:
            if qi < 0:
                intersects = False
                break
            continue
        t = qi / pi
        if pi < 0:
            if t > u1:
                intersects = False
                break
            u0 = max(u0, t)
        else:
            if t < u0:
                intersects = False
                break
            u1 = min(u1, t)
    if intersects:
        return 0.0

    def point_rect(px, py):
        ex = max(x0 - px, 0.0, px - x1)
        ey = max(y0 - py, 0.0, py - y1)
        return math.hypot(ex, ey)

    best = min(point_rect(ax, ay), point_rect(bx, by))
    for cx, cy in ((x0, y0), (x0, y1), (x1, y0), (x1, y1)):
        best = min(best, _hd_point_seg_dist_m(cx, cy, ax, ay, bx, by))
    return best


def _hd_corridor_tiles(pts, z, buffer_m):
    """z-level tile indices intersecting a buffer around the cleaned track polyline.

    Equirectangular metres around the track's mean latitude are accurate enough for
    a one-kilometre cache corridor and keep the arithmetic dependency-free.
    """
    import math
    if not pts:
        return set()
    lon0 = float(pts[0]["lon"])
    lat0 = sum(float(p["lat"]) for p in pts) / float(len(pts))
    mlon = 111320.0 * math.cos(math.radians(lat0))
    mlat = 110540.0
    pad_lon = buffer_m / mlon
    pad_lat = buffer_m / mlat
    out = set()
    for p1, p2 in zip(pts, pts[1:]):
        lon_a, lat_a = float(p1["lon"]), float(p1["lat"])
        lon_b, lat_b = float(p2["lon"]), float(p2["lat"])
        fx0, fy1 = _lonlat_to_tile(max(lon_a, lon_b) + pad_lon, max(lat_a, lat_b) + pad_lat, z)
        fx1, fy0 = _lonlat_to_tile(min(lon_a, lon_b) - pad_lon, min(lat_a, lat_b) - pad_lat, z)
        tx0, tx1 = int(math.floor(min(fx0, fx1))), int(math.floor(max(fx0, fx1)))
        ty0, ty1 = int(math.floor(min(fy0, fy1))), int(math.floor(max(fy0, fy1)))
        ay = (lat_a - lat0) * mlat
        by = (lat_b - lat0) * mlat
        ax = (lon_a - lon0) * mlon
        bx = (lon_b - lon0) * mlon
        for tx in range(tx0, tx1 + 1):
            for ty in range(ty0, ty1 + 1):
                west, north = _tile_to_lonlat(tx, ty, z)
                east, south = _tile_to_lonlat(tx + 1, ty + 1, z)
                rect = ((west - lon0) * mlon, (south - lat0) * mlat,
                        (east - lon0) * mlon, (north - lat0) * mlat)
                if _hd_seg_rect_dist_m(ax, ay, bx, by, rect) <= buffer_m:
                    out.add((tx, ty))
    return out


def gps_route_hd_full(path=None, api_key=None, zmax=16):
    """One-time offline download of z16 tiles near the cleaned track.

    The viewer only renders two HD stages: the z13 whole-track image (already cached
    when the user first zooms in) and z16 for the current viewport. So the bulk step
    only needs the z16 tiles within _HD_CORRIDOR_M of the track polyline — downloading
    the whole z8-z16 pyramid was wasted quota and storage.

    Already-cached tiles are skipped; revisits short-circuit on the ready marker.
    Progress is pushed tile-by-tile.
    """
    ws = _ws()
    if ws is None:
        return {"ok": False, "error": "workspace 不可用"}
    if not api_key:
        return {"ok": False, "error": "天地图 Key 为空"}
    import json as _json
    # Resolve the track this download belongs to. The viewer passes the selected path;
    # when empty, use the newest GPX — same rule as the rest of the pipeline.
    want = path or globals().get("GPX_PATH") or latest_gpx()
    # A completed run only counts as ready if it was built for THIS track. A corridor
    # cached for a different GPX must not be reused (its ±1km tiles may miss the new
    # polyline), so an ownership mismatch falls through to a fresh download.
    # Legacy markers with no path field are accepted for backward compatibility.
    for marker in (_FULL_NEAR_MARKER, _FULL_MARKER):
        try:
            if ws.exists(marker):
                meta = _json.loads(ws.read(marker, max_chars=2000))
                marker_path = meta.get("path", "")
                if meta.get("ok") and (not marker_path or not want or marker_path == want):
                    meta["cached"] = True
                    meta["path"] = marker_path or want
                    return meta
        except Exception:
            pass
    pts = _hd_load_points(ws, path)
    if not pts:
        return {"ok": False, "error": "未解析到有效的清洗轨迹点"}
    bbox = _hd_track_bbox(pts)
    zmax = max(8, min(_HD_MAX_Z, int(zmax)))

    import threading
    from concurrent.futures import ThreadPoolExecutor

    z = max(8, min(_HD_MAX_Z, int(zmax)))
    phase = "下载 z%d 轨迹附近离线瓦片（±%dm）" % (z, _HD_CORRIDOR_M)
    near = _hd_corridor_tiles(pts, 16, _HD_CORRIDOR_M) if z == 16 else None
    tx0, ty0, tx1, ty1 = _hd_grid(bbox, z)
    if near is not None:
        selected = sorted(t for t in near if tx0 <= t[0] <= tx1 and ty0 <= t[1] <= ty1)
    else:
        selected = [(tx, ty) for tx in range(tx0, tx1 + 1) for ty in range(ty0, ty1 + 1)]

    tasks = []          # (layer, z, x, y, rel)
    cached_n = 0
    # One directory listing per layer instead of thousands of per-file SAF exists() calls.
    for layer in ("vec", "cva"):
        d = "Python/GPSRoute/tiles/%s/%d" % (layer, z)
        try:
            names = ws.list(d) if hasattr(ws, "list") else []
        except Exception:
            names = []
        have = set(n.rsplit("/", 1)[-1] for n in names if n.endswith(".png"))
        for tx, ty in selected:
            rel = _hd_tile_rel(layer, z, tx, ty)
            if ("%d_%d.png" % (tx, ty)) in have:
                cached_n += 1
            else:
                tasks.append((layer, z, tx, ty, rel))
    total = len(tasks)
    _hd_progress(ws, 0, total, phase)
    done = [0]
    saved = [0]
    failed = [0]
    lock = threading.Lock()

    def worker(task):
        layer, z, x, y, rel = task
        data = _hd_fetch_tile(layer, z, x, y, api_key)
        with lock:
            done[0] += 1
            if data:
                try:
                    ws.write_bytes(rel, data)
                    saved[0] += 1
                except Exception:
                    failed[0] += 1
            else:
                failed[0] += 1
            if done[0] % 12 == 0 or done[0] == total:
                _hd_progress(ws, done[0], total, phase)

    with ThreadPoolExecutor(max_workers=8) as pool:
        list(pool.map(worker, tasks))

    west, south, east, north = bbox
    base_report = {"cached": False, "zoom": z, "mode": "near-track",
                   "corridor_m": _HD_CORRIDOR_M, "bounds": [west, south, east, north],
                   "tiles_total": total + cached_n, "tiles_downloaded": saved[0],
                   "tiles_already": cached_n, "tiles_failed": failed[0],
                   "selected_tiles_per_layer": len(selected), "path": want}
    if total and failed[0]:
        if saved[0] == 0:
            err = "天地图瓦片下载失败（Key 无效或网络不可用）"
        else:
            err = "部分瓦片下载失败（%d/%d 成功），请重试补下" % (saved[0], total)
        if _HD_LAST_TILE_ERROR:
            err += "：" + _HD_LAST_TILE_ERROR
        _hd_progress(ws, total, total, "下载失败：" + err[:80])
        report = dict(base_report, ok=False, error=err)
        # Write a failure marker so the browser can show the real reason instead of
        # polling forever; fullRegionReady() ignores it because ok != true.
        try:
            ws.write(_FULL_NEAR_MARKER, _json.dumps(report, ensure_ascii=False))
        except Exception:
            pass
        return report

    _hd_progress(ws, total, total, "轨迹附近离线瓦片完成")
    report = dict(base_report, ok=True)
    try:
        ws.write(_FULL_NEAR_MARKER, _json.dumps(report, ensure_ascii=False))
    except Exception:
        pass
    return report


def _hd_figure(plt, cw, ch):
    """Edge-to-edge figure: the PNG's pixels map exactly to the tile window, with no
    title/legend/whitespace. The front-end shows zoom/badge text outside the image and
    needs pixel<->geography to be exact when re-anchoring on a zoom-level change.
    """
    dpi = 100
    fig = plt.figure(figsize=(cw / float(dpi), ch / float(dpi)), dpi=dpi)
    ax = fig.add_axes([0, 0, 1, 1])
    ax.set_xlim(0, cw)
    ax.set_ylim(ch, 0)
    ax.set_xticks([])
    ax.set_yticks([])
    for spine in ax.spines.values():
        spine.set_visible(False)
    return fig, ax


def gps_route_hd_image(path=None, api_key=None, zoom=13, bbox=None, view=None, offline_only=False):
    """High-resolution track image mosaicked from Tianditu online tiles + cleaned track.

    Tiles: vec_w (base) + cva_w (Chinese labels); both are CGCS2000/WGS84, Web Mercator.
    The track (WGS84) is projected to the same Mercator pixel space so it aligns exactly.
    api_key is the decrypted Tk supplied by Kotlin from private prefs — never persisted here.

    bbox: optional [west, south, east, north] WGS84 window. When supplied (a zoomed-in
    viewport), only that region's tiles are fetched, so higher zoom stays within quota.
    view: optional [west, south, east, north, z] of the image currently on screen; used
    together with bbox to return the exact geographic window the new PNG covers, so the
    front-end can keep pan/zoom anchored across level changes.

    Returns a report dict; PNG written to Python/GPSRoute/track_map_hd.png.
    """
    ws = _ws()
    if ws is None:
        return {"ok": False, "error": "workspace 不可用"}
    if not api_key:
        return {"ok": False, "error": "天地图 Key 为空"}
    if not path:
        path = globals().get("GPX_PATH") or latest_gpx()
    if not path:
        return {"ok": False, "error": "GPSTrack/ 下没有 .gpx 文件"}
    text = ws.read(path, max_chars=2000000)
    raw = parse_gpx(text)
    if not raw:
        return {"ok": False, "error": "未解析到 trkpt：%s" % path}
    max_speed, _ = auto_speed_limit(raw)
    pts, _ = clean(raw, max_speed)
    if len(pts) < 2:
        return {"ok": False, "error": "清洗后点数不足"}

    lons = [p["lon"] for p in pts]
    lats = [p["lat"] for p in pts]
    minx, maxx, minl, maxh = min(lons), max(lons), min(lats), max(lats)
    if bbox and len(bbox) == 4:
        bx0, by0, bx1, by1 = [float(v) for v in bbox]
    else:
        spanx = max(maxx - minx, 0.02)
        spany = max(maxh - minl, 0.02)
        pad = 0.25
        bx0, bx1 = minx - spanx * pad, maxx + spanx * pad
        by0, by1 = minl - spany * pad, maxh + spany * pad

    z = max(8, min(_HD_MAX_Z, int(zoom)))  # z16 is the hard ceiling
    # Auto-reduce zoom until the tile grid fits the cap (protects personal-key quota).
    for _ in range(12):
        fx0, fy1 = _lonlat_to_tile(bx0, by1, z)  # top-left
        fx1, fy0 = _lonlat_to_tile(bx1, by0, z)  # bottom-right
        tx0, tx1 = min(int(fx0), int(fx1)), max(int(fx0), int(fx1))
        ty0, ty1 = min(int(fy1), int(fy0)), max(int(fy1), int(fy0))
        nx, ny = tx1 - tx0 + 1, ty1 - ty0 + 1
        if nx * ny <= _HD_TILE_LIMIT:
            break
        z -= 1
        if z < 8:
            return {"ok": False, "error": "视野过大，无法在限额内生成高清图"}
    z = max(8, z)
    fx0, fy1 = _lonlat_to_tile(bx0, by1, z)
    fx1, fy0 = _lonlat_to_tile(bx1, by0, z)
    tx0, tx1 = min(int(fx0), int(fx1)), max(int(fx0), int(fx1))
    ty0, ty1 = min(int(fy1), int(fy0)), max(int(fy1), int(fy0))
    nx, ny = tx1 - tx0 + 1, ty1 - ty0 + 1
    total_tiles = nx * ny * 2  # vec base + cva labels

    # Progressive offline cache: a rendered region is keyed by (z, tile window). Once built,
    # revisiting the same nearby area returns instantly — no tiles re-downloaded, no re-render.
    # The tile files themselves are also cached in Python/GPSRoute/tiles/, so neighbouring
    # windows reuse whatever was already fetched.
    cache_rel = "Python/GPSRoute/hdtiles/z%d_x%d_y%d_n%d_%d.png" % (z, tx0, ty0, nx, ny)
    west, north = _tile_to_lonlat(tx0, ty0, z)
    east, south = _tile_to_lonlat(tx1 + 1, ty1 + 1, z)
    bounds = [west, south, east, north]
    cached = b""
    try:
        cached = ws.read_bytes(cache_rel) if hasattr(ws, "read_bytes") else b""
    except Exception:
        cached = b""
    if cached[:8] == b"\x89PNG\r\n\x1a\n" and _hd_track_tag_ok(ws, cache_rel, path):
        _hd_write_base_marker(ws, path, cache_rel, bounds, z, len(cached))
        return {"ok": True, "cached": True, "path": path, "zoom": z,
                "tiles_x": nx, "tiles_y": ny, "bounds": bounds,
                "image": cache_rel, "image_bytes": len(cached)}

    # Coverage match: a previously rendered window at this zoom that fully contains the
    # requested tile window can be reused verbatim. Panning within an already-viewed area
    # then returns instantly instead of re-mosaicking 24s; the front-end re-anchors using
    # the larger image's real bounds (X-HD-Bounds), so this is transparent to the viewer.
    try:
        import re as _re
        pix0, piy0 = tx0, ty0
        best = None  # (rel, x0, y0, nx0, ny0, data)
        for _p in (ws.list("Python/GPSRoute/hdtiles") if hasattr(ws, "list") else []):
            _m = _re.match(
                r"z(\d+)_x(\d+)_y(\d+)_n(\d+)_(\d+)\.png$", _p.rsplit("/", 1)[-1])
            if not _m or int(_m.group(1)) != z:
                continue
            _x, _y, _nx, _ny = (int(_m.group(i)) for i in (2, 3, 4, 5))
            if not (_x <= pix0 and _y <= piy0 and
                    _x + _nx >= pix0 + nx and _y + _ny >= piy0 + ny):
                continue
            # Prefer the smallest covering image (closest fit, least upscale).
            _area = _nx * _ny
            if best is not None and best[5] <= _area:
                continue
            # A composite drawn from another GPX bakes in that track's line. Reuse it
            # only when its sidecar confirms the same track (a specific path is known here).
            if not _hd_track_tag_ok(ws, _p, path):
                continue
            _data = ws.read_bytes(_p)
            if _data[:8] == b"\x89PNG\r\n\x1a\n":
                best = (_p, _x, _y, _nx, _ny, _area, _data)
        if best is not None:
            _rel, _x, _y, _nx, _ny, _, _data = best
            _w, _n = _tile_to_lonlat(_x, _y, z)
            _e, _s = _tile_to_lonlat(_x + _nx, _y + _ny, z)
            _bounds = [_w, _s, _e, _n]
            _hd_write_base_marker(ws, path, _rel, _bounds, z, len(_data))
            return {"ok": True, "cached": True, "path": path, "zoom": z,
                    "tiles_x": _nx, "tiles_y": _ny, "bounds": _bounds,
                    "image": _rel, "image_bytes": len(_data)}
    except Exception:
        pass

    tile_done = [0]
    # First HD render after app start imports Pillow and parses the GPX before any
    # tile I/O, so the bar legitimately sits at 0 for a moment. Say so explicitly.
    _hd_progress(ws, 0, total_tiles, "初始化高清渲染（首次稍慢）")

    # Pure Pillow mosaic: no matplotlib figure/axes, no float32 numpy per tile.
    # This removed several seconds from a z16 viewport render on the phone.
    from PIL import Image, ImageDraw
    import io as _io
    from concurrent.futures import ThreadPoolExecutor

    coords = [(tx, ty) for tx in range(tx0, tx1 + 1) for ty in range(ty0, ty1 + 1)]
    names = ["%d_%d.png" % coord for coord in coords]

    cw, ch = nx * _TILE_SIZE, ny * _TILE_SIZE
    # Same light paper background as the offline basemap (no black holes if a tile fails).
    canvas = Image.new("RGBA", (cw, ch), (248, 248, 248, 255))

    def mosaic(layer):
        got = 0
        if offline_only:
            phase = "从离线缓存读取底图瓦片" if layer == "vec" else "从离线缓存读取注记瓦片"
        else:
            phase = "下载底图瓦片" if layer == "vec" else "下载注记瓦片"

        # One SAF directory listing returns every tile as base64. The old path did
        # resolveFile() (5 findFile calls) per tile: ~200ms x 270 = almost a minute.
        batch = None
        try:
            if hasattr(ws, "read_tile_batch"):
                batch = ws.read_tile_batch(
                    "Python/GPSRoute/tiles/%s/%d" % (layer, z), names)
        except Exception:
            batch = None

        tiles = {}
        if batch is not None:
            have = set(batch.keys()) if batch else None
            missing = []
            for coord, name in zip(coords, names):
                data = batch.get(name, b"")
                if data:
                    tiles[coord] = data
                elif not offline_only:
                    missing.append(coord)
                else:
                    tiles[coord] = b""
            # SAF reads were batched above; the remaining network fetches must be
            # parallel too. Doing them sequentially made a fresh z13 download take
            # ~77s even though each tile answered in ~0.2s.
            if missing:
                def fetch(coord):
                    return coord, _hd_tile(layer, z, coord[0], coord[1], api_key,
                                           offline_only=False, have=have)

                with ThreadPoolExecutor(max_workers=8) as pool:
                    for coord, data in pool.map(fetch, missing):
                        tiles[coord] = data
                        tile_done[0] += 1
                        _hd_progress(ws, tile_done[0], total_tiles, phase)
            for coord in coords:
                if coord not in tiles:
                    tile_done[0] += 1
                    _hd_progress(ws, tile_done[0], total_tiles, phase)
                    tiles[coord] = b""
        else:
            # Fallback for an older bridge without the batch method.
            def load(coord):
                tx, ty = coord
                return coord, _hd_tile(layer, z, tx, ty, api_key,
                                       offline_only=offline_only)

            with ThreadPoolExecutor(max_workers=8) as pool:
                for coord, data in pool.map(load, coords):
                    tiles[coord] = data
                    tile_done[0] += 1
                    _hd_progress(ws, tile_done[0], total_tiles, phase)
        for tx, ty in coords:
            data = tiles.get((tx, ty))
            if not data:
                continue
            try:
                tile = Image.open(_io.BytesIO(data)).convert("RGBA")
            except Exception:
                continue
            px, py = (tx - tx0) * _TILE_SIZE, (ty - ty0) * _TILE_SIZE
            # Alpha mask keeps transparent cva pixels from painting black over vec.
            canvas.paste(tile, (px, py), tile)
            got += 1
        return got

    n_base = mosaic("vec")
    n_label = mosaic("cva")
    _hd_progress(ws, total_tiles, total_tiles, "合成轨迹图像")
    if n_base == 0:
        err = "天地图瓦片下载失败（Key 无效或网络不可用）"
        if _HD_LAST_TILE_ERROR:
            err += "：" + _HD_LAST_TILE_ERROR
        _hd_progress(ws, total_tiles, total_tiles, "下载失败：" + err[:80])
        return {"ok": False, "error": err,
                "tiles_base": 0, "zoom": z}

    # Project track points into the same Mercator pixel space and draw directly on
    # the mosaic — no axes, no figure, no autoscale surprises.
    px, py = [], []
    for lon, lat in zip(lons, lats):
        fx, fy = _lonlat_to_tile(lon, lat, z)
        px.append(fx * _TILE_SIZE - tx0 * _TILE_SIZE)
        py.append(fy * _TILE_SIZE - ty0 * _TILE_SIZE)
    draw = ImageDraw.Draw(canvas)
    if len(px) >= 2:
        draw.line(list(zip(px, py)), fill=(214, 39, 40, 255), width=3, joint="curve")
    for idx, color in ((0, (46, 139, 87, 255)), (-1, (30, 90, 210, 255))):
        cx, cy = px[idx], py[idx]
        draw.ellipse((cx - 7, cy - 7, cx + 7, cy + 7),
                     fill=color, outline=(255, 255, 255, 255), width=2)
    buf = _io.BytesIO()
    canvas.convert("RGB").save(buf, format="PNG")
    try:
        ws.write_bytes(cache_rel, buf.getvalue())
        _hd_write_track_tag(ws, cache_rel, path)
        _hd_write_base_marker(ws, path, cache_rel, bounds, z, len(buf.getvalue()))
    except Exception:
        pass
    return {"ok": True, "cached": False, "path": path, "zoom": z,
            "tiles_x": nx, "tiles_y": ny,
            "tiles_base": n_base, "tiles_label": n_label, "clean_points": len(pts),
            "image": cache_rel, "image_bytes": len(buf.getvalue()),
            "bounds": bounds}


if __name__ == "__main__":
    gps_route_report()
