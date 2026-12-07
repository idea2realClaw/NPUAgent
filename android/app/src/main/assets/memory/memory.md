# memory.md — 长期项目事实

- 长期记忆分两份，每轮注入：`Soul.md`（行为准则）、`memory.md`（本文件，项目事实/路径）。用 `write` 更新 `Memory/Soul.md` 或 `Memory/memory.md`。
- 工作目录/Memory 根：`/sdcard/NPUAgent/Memory`；`read`/`write`/`edit` 用 `Memory/...` 相对路径。工作日志自动写 `Memory/worklog/YYYY-MM-DD.md`。
- GPS 轨迹数据在 `GPSTrack/GPSTrack_YYYY_MM_DD_N.gpx`（GPX 1.1，位于 `/sdcard/NPUAgent/GPSTrack/`；日期为记录起始日，N 为当天第 N 次记录，关闭再开启 GPS 才新建下一个文件）。
- 大文件（GPX/日志）不要整文件读入：Python 里用 `workspace.read_range(path, start_line, line_count=200)` 分段，`nextLine=-1` 为读完，或 `for line in workspace.iter_lines(path)`；不要用 `workspace.read` 拉全文。
- 不写密码/密钥/token、大段原文或易变任务细节。
