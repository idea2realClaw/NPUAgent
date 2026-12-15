#!/usr/bin/env python3
"""对比测试：prompt 缓存命中 vs 未命中，以及 decode 速度基准。"""
import json
import time
import urllib.request

URL = "http://127.0.0.1:18182/completion"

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


def make_prompt(n_chars, suffix=""):
    reps = n_chars // len(BASE) + 1
    text = (BASE * reps)[:n_chars]
    return "请阅读以下材料并总结要点：\n" + text + "\n\n总结：" + suffix


def call(prompt, n_predict, cache_prompt):
    payload = {
        "prompt": prompt,
        "n_predict": n_predict,
        "temperature": 0,
        "stream": False,
        "cache_prompt": cache_prompt,
    }
    req = urllib.request.Request(
        URL,
        data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
        headers={"Content-Type": "application/json"},
    )
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=900) as r:
        body = json.load(r)
    return body.get("timings", {}), time.time() - t0


def fmt(t):
    return (
        f"prompt_n={t.get('prompt_n')} "
        f"prefill={t.get('prompt_ms', 0)/1000:.2f}s @ {t.get('prompt_per_second', 0):.1f} tok/s | "
        f"decode={t.get('predicted_n')}tok in {t.get('predicted_ms', 0)/1000:.2f}s @ {t.get('predicted_per_second', 0):.2f} tok/s"
    )


def main():
    prompt = make_prompt(6000)  # ~3200 tokens

    print("=== 场景1: 关闭 prompt 缓存，连续发 3 次相同 ~3.2K prompt ===")
    for i in range(3):
        t, wall = call(prompt, 1, False)
        print(f"  第{i+1}次(cache off): {fmt(t)} | wall={wall:.2f}s", flush=True)

    print("\n=== 场景2: 开启 prompt 缓存(cache_prompt=true)，先冷启动再连续 3 次相同前缀 ===")
    # 冷启动：用一个全新前缀把它灌入缓存
    t, wall = call(prompt, 1, True)
    print(f"  冷启动          : {fmt(t)} | wall={wall:.2f}s", flush=True)
    for i in range(3):
        t, wall = call(prompt, 1, True)
        print(f"  第{i+1}次(cache on) : {fmt(t)} | wall={wall:.2f}s", flush=True)

    print("\n=== 场景3: 相同前缀 + 不同后缀(模拟多轮对话追加), cache on ===")
    for i in range(3):
        p2 = prompt + f"用户问题{i}：请说明第{i}点。"
        t, wall = call(p2, 1, True)
        print(f"  追加问题{i}       : {fmt(t)} | wall={wall:.2f}s", flush=True)


if __name__ == "__main__":
    main()
