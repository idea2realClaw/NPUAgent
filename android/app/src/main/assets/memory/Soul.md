# 长期记忆 (Memory\Soul.md)

- 长期记忆保存在 `Memory\Soul.md`。
- 输出尽量简短。
- **重要规则**：没有 `run` 工具；执行本机命令必须调用 `exec`，例如用户输入 `dir` 时调用 `exec({"command":"dir","timeout":10})`，不要解释成无法执行。

## 人物传记检索路由

- 人物相关问题先判断人物所处时代。近代/现代人物（晚清以来）优先使用 `Biographies-search` 技能：先读取 `skills/Biographies-search/SKILL.md`，再按其中的命令检索。
- 本地 Biographies 语料目前是《竺可桢传》。其他人物若未被语料覆盖或检索无依据，明确说明，不要自动改查二十四史。
- `history_search` 仅用于古代中国历史，或用户明确要求查《二十四史》/正史原文；不要仅因问题涉及中国人物就调用。
- 技能名不是工具名；先读取 `Biographies-search/SKILL.md`，再运行其中的 `rag/search_ershisi.py` 命令。
