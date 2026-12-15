#!/usr/bin/env python3
"""模拟 WebUI 真实路径：/v1/chat/completions 多轮对话，验证默认 prompt 缓存行为。"""
import json
import time
import urllib.request

URL = "http://127.0.0.1:18182/v1/chat/completions"

BASE = (
    "人工智能与神经网络技术的发展正在深刻改变软件开发与计算的方方面面。"
    "大语言模型通过在海量语料上进行预训练，学会了丰富的语言知识与推理能力，"
    "能够完成问答、摘要、翻译、代码生成等多种任务。模型的推理过程通常分为两个阶段："
    "第一阶段是预填充，也就是对输入的提示词进行并行编码，计算每个位置的注意力键值缓存；"
    "第二阶段是解码，逐个自回归地生成输出词元。在端侧设备上，高通 Hexagon 数字信号处理器"
    "通过 NPU 硬件加速矩阵运算，可以显著降低功耗并提升生成速度。"
    "量化技术将浮点权重压缩为四比特或八比特整数，在几乎不损失精度的前提下大幅减少内存占用，"
    "使得数十亿参数规模的模型能够在移动设备的有限内存中运行。"
)
LONG_SYS = (BASE * 6)[:5500]


def call(messages, extra=None, stream=False):
    payload = {
        "model": "qwen35",
        "messages": messages,
        "max_tokens": 1,
        "temperature": 0,
        "stream": stream,
    }
    if extra:
        payload.update(extra)
    req = urllib.request.Request(
        URL,
        data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
        headers={"Content-Type": "application/json"},
    )
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=900) as r:
        body = json.load(r)
    wall = time.time() - t0
    usage = body.get("usage", {})
    timings = body.get("timings", {})
    return {
        "prompt_tokens": usage.get("prompt_tokens") or timings.get("prompt_n"),
        "cached": timings.get("prompt_n"),
        "prefill_s": round((timings.get("prompt_ms") or 0) / 1000, 3),
        "wall_s": round(wall, 3),
    }


def main():
    sys_msg = {"role": "system", "content": "你是一个助手。\n" + LONG_SYS}

    print("=== chat/completions 多轮对话（与 WebUI 完全一致，未显式传 cache_prompt） ===")
    # 第1轮
    msgs = [sys_msg, {"role": "user", "content": "问题一：什么是量化？"}]
    r = call(msgs)
    print(f"  轮1: prompt_tokens={r['prompt_tokens']} prefill={r['prefill_s']}s wall={r['wall_s']}s", flush=True)

    # 第2轮：追加 assistant + 新 user（前缀完全不变）
    msgs.append({"role": "assistant", "content": "量化是把浮点权重压缩成低位宽整数。"})
    msgs.append({"role": "user", "content": "问题二：什么是注意力机制？"})
    r = call(msgs)
    print(f"  轮2: prompt_tokens={r['prompt_tokens']} prefill={r['prefill_s']}s wall={r['wall_s']}s", flush=True)

    # 第3轮
    msgs.append({"role": "assistant", "content": "注意力机制让模型动态关注相关位置。"})
    msgs.append({"role": "user", "content": "问题三：什么是 prefill？"})
    r = call(msgs)
    print(f"  轮3: prompt_tokens={r['prompt_tokens']} prefill={r['prefill_s']}s wall={r['wall_s']}s", flush=True)

    print("\n=== 对照：显式 cache_prompt=true ===")
    msgs2 = [sys_msg, {"role": "user", "content": "问题一：什么是量化？"}]
    r = call(msgs2, extra={"cache_prompt": True})
    print(f"  冷启动: prompt_n={r['cached']} prefill={r['prefill_s']}s wall={r['wall_s']}s", flush=True)
    msgs2.append({"role": "assistant", "content": "量化是把浮点权重压缩成低位宽整数。"})
    msgs2.append({"role": "user", "content": "问题二：什么是注意力机制？"})
    r = call(msgs2, extra={"cache_prompt": True})
    print(f"  轮2追加: prompt_n={r['cached']} prefill={r['prefill_s']}s wall={r['wall_s']}s", flush=True)


if __name__ == "__main__":
    main()
