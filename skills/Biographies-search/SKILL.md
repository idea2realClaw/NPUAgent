---
name: Biographies-search
description: Search the local Biographies RAG for near-modern and modern people (late Qing onward), especially 竺可桢. Prefer this over history24-search for modern biographies. The current local corpus contains 竺可桢传; report when it does not cover another person.
mode: both
tags: rag, Biographies, NPU, biography, 竺可桢
---

# Biographies-search

## When to use

For a person-related question, first determine whether the person is near-modern or modern (late Qing onward). Prefer this skill for those people, especially 竺可桢. The current local index is specifically 《竺可桢传》; if the corpus does not cover another person or results do not support the answer, say so instead of silently switching to 二十四史. Only use history24-search when the person is ancient or the user explicitly requests 二十四史/正史 sources.

## Search command

Run from the LocalLLMTest project root with the `exec` tool:

```powershell
python rag/search_ershisi.py "竺可桢 子女 家庭" -k 5 --backend npu --data data/Biographies --db Biographies.db --json
```

Use relevant query terms and inspect the returned passages before answering. Cite the returned book and section/page. Do not invent information when no supporting passage is found.

`Biographies-search` is a skill, not a tool. Read and follow this file, then run the search command with `exec`.
