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

功能：1) 清洗跳变点  2) 总路程  3) 封闭区域边长(凸包+简化)  4) 画清洗后轨迹到画板。
"""
import math
import re
import io
import json
from datetime import datetime

# ---- 可调参数（工程初值，真机校准）----
MAX_SPEED_MPS = 8.0     # 速度门：相邻点 d/dt 超过此值判为跳变并剔除
GAP_SECONDS = 600       # 时间断点：相邻点间隔超过 10 分钟另起一段，只保留最长段
MIN_STEP_M = 0.5        # 小于此位移视为重复点
SIMPLIFY_RATIO = 0.025  # 边界简化阈值 = 周长 * 此比例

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


def clean(points, max_speed=MAX_SPEED_MPS, gap_s=GAP_SECONDS, min_d=MIN_STEP_M):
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
    """清洗后相邻点 Haversine 累加（米）。"""
    return sum(haversine(points[i], points[i + 1]) for i in range(len(points) - 1))


def _cross(o, a, b):
    return (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])


def convex_hull(points_xy):
    """Andrew monotone chain，返回逆时针凸包顶点（不含重复首点）。"""
    s = sorted(set(points_xy))
    if len(s) <= 1:
        return s
    lo = []
    for p in s:
        while len(lo) >= 2 and _cross(lo[-2], lo[-1], p) <= 0:
            lo.pop()
        lo.append(p)
    up = []
    for p in reversed(s):
        while len(up) >= 2 and _cross(up[-2], up[-1], p) <= 0:
            up.pop()
        up.append(p)
    return lo[:-1] + up[:-1]


def _rdp(pts, eps):
    """Douglas-Peucker 折线简化（首尾必留）。"""
    if len(pts) <= 2:
        return pts
    a, b = pts[0], pts[-1]
    dx, dy = b[0] - a[0], b[1] - a[1]
    L = math.hypot(dx, dy)
    dmax, idx = -1.0, 0
    for i in range(1, len(pts) - 1):
        if L < 1e-9:
            d = math.hypot(pts[i][0] - a[0], pts[i][1] - a[1])
        else:
            d = abs(dy * pts[i][0] - dx * pts[i][1] + b[0] * a[1] - b[1] * a[0]) / L
        if d > dmax:
            dmax, idx = d, i
    if dmax > eps:
        return _rdp(pts[:idx + 1], eps)[:-1] + _rdp(pts[idx:], eps)
    return [a, b]


def boundary(points):
    """封闭区域外边界：局部平面投影 → 凸包 → RDP 简化。

    返回 dict：vertices(lat,lon), edges_m, perimeter_m, area_m2, hull_n, simplified_n
    """
    empty = {"vertices": [], "edges_m": [], "perimeter_m": 0.0,
             "area_m2": 0.0, "hull_n": 0, "simplified_n": 0}
    if len(points) < 3:
        return empty
    lat0 = sum(p["lat"] for p in points) / len(points)
    mlon = MLAT * math.cos(math.radians(lat0))
    P = [(p["lon"] * mlon, p["lat"] * MLAT) for p in points]
    H = convex_hull(P)
    if len(H) < 3:
        return empty
    per_hull = sum(math.hypot(H[i][0] - H[(i + 1) % len(H)][0],
                              H[i][1] - H[(i + 1) % len(H)][1]) for i in range(len(H)))
    area = abs(sum(H[i][0] * H[(i + 1) % len(H)][1] -
                   H[(i + 1) % len(H)][0] * H[i][1] for i in range(len(H)))) / 2
    V = _rdp(H + [H[0]], max(15.0, per_hull * SIMPLIFY_RATIO))
    edges = [math.hypot(V[i][0] - V[i + 1][0], V[i][1] - V[i + 1][1])
             for i in range(len(V) - 1)]
    verts = [(y / MLAT, x / mlon) for x, y in V[:-1]]
    return {
        "vertices": verts,
        "edges_m": edges,
        "perimeter_m": sum(edges),
        "area_m2": area,
        "hull_n": len(H),
        "simplified_n": len(V) - 1,
    }


def latest_gpx():
    """工作目录 GPSTrack/ 下文件名最大的 .gpx（命名含日期序号，字典序即时间序）。"""
    ws = _ws()
    if ws is None:
        return ""
    names = [p for p in ws.glob("GPSTrack/*.gpx") if p.endswith(".gpx")]
    return max(names) if names else ""


def plot_track(points, bd, path):
    """画清洗后轨迹 + 简化边界；figure 留给 run_code 渲染画板，并存一份到 GPSRoute。"""
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    fig, ax = plt.subplots(figsize=(8, 9))
    lon = [p["lon"] for p in points]
    lat = [p["lat"] for p in points]
    ax.plot(lon, lat, "-", color="#4a6fa5", lw=1, alpha=0.65, label="清洗后轨迹")
    ax.scatter(lon[0], lat[0], c="tab:green", s=70, zorder=5, label="起点")
    ax.scatter(lon[-1], lat[-1], c="tab:red", s=70, zorder=5, label="终点")
    if bd["vertices"]:
        bx = [v[1] for v in bd["vertices"]]
        by = [v[0] for v in bd["vertices"]]
        ax.plot(bx, by, "-", color="#c0392b", lw=2, label="封闭区域边界")
        for i, (la, lo) in enumerate(bd["vertices"]):
            ax.annotate(str(i + 1), (lo, la), fontsize=9, color="#c0392b")
    ax.set_aspect("equal", adjustable="datalim")
    ax.ticklabel_format(style="plain", useOffset=False)
    ax.set_xlabel("经度")
    ax.set_ylabel("纬度")
    ax.set_title("GPS 清洗后轨迹 · %s" % (path.split("/")[-1] if path else "最新轨迹"))
    ax.legend(loc="best")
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


def gps_route_report(path=None, max_speed=MAX_SPEED_MPS):
    """完整分析：读 GPX → 清洗 → 路程 → 边界 → 绘图 → 返回报告 dict。"""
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
    pts, dropped = clean(raw, max_speed)
    if len(pts) < 2:
        return {"ok": False, "error": "清洗后点数不足", "dropped": dropped}
    dist = total_distance(pts)
    bd = boundary(pts)
    report = {
        "ok": True,
        "path": path,
        "raw_points": len(raw),
        "clean_points": len(pts),
        "dropped": dropped,
        "total_distance_m": round(dist, 1),
        "edges_m": [round(e, 1) for e in bd["edges_m"]],
        "perimeter_m": round(bd["perimeter_m"], 1),
        "area_m2": round(bd["area_m2"], 0),
        "hull_n": bd["hull_n"],
        "simplified_n": bd["simplified_n"],
    }
    print("=== GPSRoute 轨迹分析 ===")
    print("文件: %s" % path)
    print("点数: 原始 %d → 清洗后 %d（分段剔除 %d / 跳变 %d / 重复 %d / 倒序 %d）" % (
        len(raw), len(pts), dropped["split"], dropped["jump"], dropped["dup"], dropped["back"]))
    print("总路程: %.1f m（%.2f km）" % (dist, dist / 1000))
    print("封闭区域: %d 边，周长 %.1f m，面积 %.0f m²（%.2f 亩）" % (
        bd["simplified_n"], bd["perimeter_m"], bd["area_m2"], bd["area_m2"] / 666.667))
    print("各边长(m): %s" % ", ".join("%.0f" % e for e in bd["edges_m"]))
    plot_track(pts, bd, path)
    return report


if __name__ == "__main__":
    gps_route_report()
