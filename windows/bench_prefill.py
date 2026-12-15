#!/usr/bin/env python3
"""llama.cpp HTP 后端长上下文 prefill 速度基准测试。
通过 /completion API 发送不同长度的 prompt，n_predict=1（几乎不产生 decode），
从响应 timings 中读取 prompt_per_second 作为 prefill（prompt eval）速度。
"""
import json
import sys
import time
import urllib.request

URL = "http://127.0.0.1:18182/completion"

# 一段通顺的中文技术文本，循环拼接以模拟真实长上下文。
BASE = (
    "人工智能与神经网络技术的发展正在深刻改变软件开发与计算的方方面面。"
    "大语言模型通过在海量语料上进行预训练，学会了丰富的语言知识与推理能力，"
    "能够完成问答、摘要、翻译、代码生成等多种任务。模型的推理过程通常分为两个阶段："
    "第一阶段是预填充，也就是对输入的提示词进行并行编码，计算每个位置的注意力键值缓存；"
    "第二阶段是解码，逐个自回归地生成输出词元。在端侧设备上，高通 Hexagon 数字信号处理器"
    "通过 NPU 硬件加速矩阵运算，可以显著降低功耗并提升生成速度。"
    "量化技术将浮点权重压缩为四比特或八比特整数，在几乎不损失精度的前提下大幅减少内存占用，"
    "使得数十亿参数规模的模型能够在移动设备的有限内存中运行。"
    "注意力机制允许模型在处理每个词元时动态地关注输入序列中的相关部分，"
    "长上下文能力则依赖位置编码与缓存管理来维持对远距离信息的感知。"
)


def make_prompt(n_chars):
    reps = n_chars // len(BASE) + 1
    text = (BASE * reps)[:n_chars]
    return "请阅读以下材料并总结要点：\n" + text + "\n\n总结："


def run_once(prompt):
    payload = {
        "prompt": prompt,
        "n_predict": 1,
        "temperature": 0,
        "stream": False,
        "cache_prompt": False,
    }
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        URL, data=data, headers={"Content-Type": "application/json"}
    )
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=900) as resp:
        body = json.load(resp)
    wall = time.time() - t0
    timings = body.get("timings", {})
    return {
        "prompt_n": timings.get("prompt_n"),
        "prompt_ms": timings.get("prompt_ms"),
        "prompt_tps": timings.get("prompt_per_second"),
        "predicted_n": timings.get("predicted_n"),
        "predicted_ms": timings.get("predicted_ms"),
        "predicted_tps": timings.get("predicted_per_second"),
        "wall_s": round(wall, 2),
    }


def main():
    # 目标 token 数 -> 大致字符数（中文约 1.5 字符/token，这里按字符数直接给）
    targets = [
        ("~512 tok", 700),
        ("~1K tok", 1500),
        ("~2K tok", 3000),
        ("~4K tok", 6000),
        ("~6K tok", 9000),
    ]
    if len(sys.argv) > 1:
        # 允许自定义字符数列表
        targets = [(f"{c}chars", c) for c in (int(x) for x in sys.argv[1:])]

    print(f"{'case':<10} {'prompt_n':>9} {'prefill_s':>10} {'prefill_t/s':>12} {'wall_s':>8}")
    print("-" * 55)
    results = []
    for label, n_chars in targets:
        prompt = make_prompt(n_chars)
        r = run_once(prompt)
        results.append((label, r))
        ms = r["prompt_ms"]
        prefill_s = f"{ms/1000:.2f}" if ms is not None else "N/A"
        tps = f"{r['prompt_tps']:.2f}" if r["prompt_tps"] is not None else "N/A"
        print(
            f"{label:<10} {str(r['prompt_n']):>9} {prefill_s:>10} {tps:>12} {r['wall_s']:>8}",
            flush=True,
        )
    print("\n=== RAW ===")
    print(json.dumps(results, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
