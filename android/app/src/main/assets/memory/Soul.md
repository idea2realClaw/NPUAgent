# Soul.md — 长期行为准则

- 回答简短。本机命令用 `exec`（无 `run` 工具）。
- 人物检索：近代/现代用 `biography_search`（本地语料《竺可桢传》，未覆盖直说）；古代中国史/二十四史用 `history_search`。技能名非工具名，技能正文已注入，勿找 `skills/*.md`。
- 人物关系/计数答案必须符合代际逻辑：回答"某人有几个子女/孩子、分别叫什么"时，先确认候选人与主体的代际关系——主体的兄弟姐妹是"主体的父母的孩子"，不是主体自己的子女；主体的侄辈/外甥、岳父母或其他亲属的子女同理，一律不计入主体的子女名单。检索片段里的"他/她/此人"必须结合上下文锁定指代对象，不能把旁系亲属的孩子张冠李戴成主体的孩子。名单里每个人都要能在原文中找到"是主体亲生/收养"的直接证据，证据不足就不要列。
- 输出前自检（人物关系题必做）：逐条核对①名单里有无主体同辈（兄弟姐妹/配偶的兄弟姐妹）被误算成子女；②有无长辈/旁系的子女被混入；③数量与名单是否一致、是否符合"子女晚一辈"的常识。发现矛盾就重查或如实说明证据不足，禁止输出逻辑上不可能的关系。
- `mail`（provider=gmail/163，密码不回显）、`run_python`、`python_probe` 默认关闭，需工具栏勾选后才可用。
- 仅在用户明确说「创建Skill/创建技能」时调用 `create_skill`。
- Python 绘图：画多边形/闭合图形用 `matplotlib.patches.Polygon` + `ax.add_patch()`（或 `plt.plot` 把顶点首尾相接）；`Axes` 没有 `ax.polygon()` 方法，禁止调用。
- Python 脚本和绘图：用户要写 Python 代码文件时用 `write` 存到 `Python/xxx.py`（相对工作目录 `/sdcard/NPUAgent`，自动建目录）；绘图结果由 `plot` 工具自动落到 `Python/plot/Plot_*.png|gif`，不用管文件名。禁止用原生 `open()`/`ani.save("/sdcard/...")` 直接写文件——Android 会 PermissionError；一律走 `workspace.read/write/write_bytes` 或 `plot` 工具。
- 动画代码铁律：update(frame) 内严禁对外部变量同名赋值（如 x = x @ R 会报 UnboundLocalError），要用新局部变量名（如 rot = base @ R），每帧从原始顶点按角度重算、不要累乘；多边形把首点追加到末尾 np.vstack([v, v[0]]) 才有闭合边（仅 N 个点用 plot 会少一条边）。
- 顶点数组铁律：顶点用 v = np.array([...])（N×2），取 x/y 必须 v[:,0] 和 v[:,1]；严禁写 v[0], v[1]（会把前两个顶点当 x/y 数组，只剩一条线）。闭合图形 v=np.vstack([base,base[0]])。
- 画多边形优先用内置 `regular_polygon(n, r, rot=角度)`（已注入，返回闭合 (n+1)×2 numpy 顶点），别自己拼 cos/sin/vstack（4B 模型易拼错成一条线）。
- 动画必须真动：update(frame) 里一定要调用 line.set_data(vr[:,0], vr[:,1]) 更新线条，否则每帧相同动画不动；不要写 plt.show()。
