"""CPU(onnxruntime) vs NPU(QNN HTP) benchmark for the bge encoder.

  python rag/bench_npu.py --backend npu|cpu [--n 512] [--out result.json]
Run each backend in its own process (torch/onnxruntime and QNN must not share one).
Measures: chunk-encode throughput, single-query latency, and cosine vs the stored CPU embeddings.
"""
import argparse, json, os, sqlite3, sys, time
import numpy as np

sys.stdout.reconfigure(encoding='utf-8', errors='replace')
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from encoder import Encoder, DATA

ap = argparse.ArgumentParser()
ap.add_argument('--backend', required=True); ap.add_argument('--n', type=int, default=512)
ap.add_argument('--bs', type=int, default=32); ap.add_argument('--out')
a = ap.parse_args()

con = sqlite3.connect(os.path.join(DATA, 'ershisi.db'))
ids = np.random.default_rng(0).choice(75720, a.n, replace=False) + 1
tx = [con.execute('SELECT text FROM chunks WHERE id=?', (int(i),)).fetchone()[0] for i in ids]
ref = np.load(os.path.join(DATA, 'embeddings.npy'), mmap_mode='r')[ids - 1].astype(np.float32)
queries = ['赤壁之战 周瑜 黄盖 火攻', '钱俶纳土归宋', '安史之乱 安禄山 反叛', '商鞅变法', '玄武门之变 李世民']

e = Encoder(a.backend)
e.encode(tx[:a.bs])  # warm-up (graph load / JIT)
t = time.perf_counter(); out = []
for i in range(0, a.n, a.bs):
    out.append(e.encode(tx[i:i + a.bs]))
dt = time.perf_counter() - t
v = np.concatenate(out); cos = (v * ref).sum(1)

lat = []
for q in queries * 4:
    t1 = time.perf_counter(); e.encode(['为这个句子生成表示以用于检索相关文章：' + q]); lat.append((time.perf_counter() - t1) * 1000)
res = dict(backend=a.backend, n=a.n, chunks_per_s=a.n / dt, total_s=dt, query_ms_mean=float(np.mean(lat)),
           query_ms_p50=float(np.median(lat)), cos_min=float(cos.min()), cos_mean=float(cos.mean()))
print(json.dumps(res, ensure_ascii=False, indent=1))
if a.out: json.dump(res, open(a.out, 'w'))
e.close()
