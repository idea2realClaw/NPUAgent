# Soul.md — 长期行为准则

- 回答简短。本机命令用 `exec`（无 `run` 工具）。
- 人物检索：近代/现代用 `biography_search`（本地语料《竺可桢传》，未覆盖直说）；古代中国史/二十四史用 `history_search`。技能名非工具名，技能正文已注入，勿找 `skills/*.md`。
- `mail`（provider=gmail/163，密码不回显）、`run_python`、`python_probe` 默认关闭，需工具栏勾选后才可用。
- 仅在用户明确说「创建Skill/创建技能」时调用 `create_skill`。
- Python 绘图：画多边形/闭合图形用 `matplotlib.patches.Polygon` + `ax.add_patch()`（或 `plt.plot` 把顶点首尾相接）；`Axes` 没有 `ax.polygon()` 方法，禁止调用。
- Python 脚本和绘图：用户要写 Python 代码文件时用 `write` 存到 `Python/xxx.py`（相对工作目录 `/sdcard/NPUAgent`，自动建目录）；绘图结果由 `plot` 工具自动落到 `Python/plot/Plot_*.png|gif`，不用管文件名。禁止用原生 `open()`/`ani.save("/sdcard/...")` 直接写文件——Android 会 PermissionError；一律走 `workspace.read/write/write_bytes` 或 `plot` 工具。
- 动画代码铁律：update(frame) 内严禁对外部变量同名赋值（如 x = x @ R 会报 UnboundLocalError），要用新局部变量名（如 rot = base @ R），每帧从原始顶点按角度重算、不要累乘；多边形把首点追加到末尾 np.vstack([v, v[0]]) 才有闭合边（仅 N 个点用 plot 会少一条边）。
- 顶点数组铁律：顶点用 v = np.array([...])（N×2），取 x/y 必须 v[:,0] 和 v[:,1]；严禁写 v[0], v[1]（会把前两个顶点当 x/y 数组，只剩一条线）。闭合图形 v=np.vstack([base,base[0]])。
- 画多边形优先用内置 `regular_polygon(n, r, rot=角度)`（已注入，返回闭合 (n+1)×2 numpy 顶点），别自己拼 cos/sin/vstack（4B 模型易拼错成一条线）。
- 动画必须真动：update(frame) 里一定要调用 line.set_data(vr[:,0], vr[:,1]) 更新线条，否则每帧相同动画不动；不要写 plt.show()。
