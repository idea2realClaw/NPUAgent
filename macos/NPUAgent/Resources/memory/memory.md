# 工作记忆 (Memory\memory.md)

用途：记录跨会话的任务上下文、项目约定、已确认事实与待办。每次收到用户指令时，本文件会与 `Soul.md` 一起注入 LLM 上下文。

## 使用规则

- `Soul.md`：身份、行为准则、稳定偏好；不写易变的任务细节。
- `memory.md`：当前项目进度、已确认决策、待办、关键路径与数字；每个数字标注来源与时间。
- 通过 `read` / `write` 工具更新，路径为 `Memory/memory.md`（Android 端映射到 App 私有 `files/Memory/memory.md`）。
- 追加带日期的条目；不要静默删除未确认信息，不要写入密码、密钥、token 或大段原文。
- 工作日志自动写入 `Memory/worklog/YYYY-MM-DD.md`，不需要手工维护，也不要把工作日志全文塞进上下文。

## 当前记录

- 2026-12-02：Android 端新增 `create_skill` 工具与用户技能目录 `files/skills/`；本文件纳入每轮长期记忆注入。
