"""Retrieval-quality check: NPU query encoder vs CPU query encoder against the same index.
Reports top-k overlap and whether the top-1 hit is identical. Run in one process only for CPU+NPU *search*;
(onnxruntime CPU and QNN are fine together, torch is not imported here).
"""
import os, sys, time
sys.stdout.reconfigure(encoding='utf-8', errors='replace')
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from search_ershisi import Searcher

QS = ['赤壁之战 周瑜 黄盖 火攻', '钱俶 纳土归宋', '安史之乱 安禄山 反叛', '商鞅变法', '玄武门之变 李世民', '诸葛亮 隆中对',
      '项羽 鸿门宴 刘邦', '岳飞 被害 秦桧', '靖难之役 朱棣', '王安石 变法 新法', '张骞 出使西域', '霍去病 匈奴 河西',
      '朱元璋 称帝 建立明朝', '成吉思汗 铁木真 统一蒙古', '唐太宗 魏征 谏言', '曹操 官渡之战 袁绍']
cpu, npu = Searcher('cpu'), Searcher('npu')
ov5, ov10, top1 = [], [], 0
for q in QS:
    a = [r['id'] for r in cpu.search(q, 10)]; b = [r['id'] for r in npu.search(q, 10)]
    ov5.append(len(set(a[:5]) & set(b[:5])) / 5); ov10.append(len(set(a) & set(b)) / 10); top1 += a[0] == b[0]
    print(f'{q:<22} top5 overlap {ov5[-1]:.1f}  top10 {ov10[-1]:.1f}  top1 same={a[0] == b[0]}')
print(f'\nmean top5 overlap {sum(ov5)/len(QS):.3f}  top10 {sum(ov10)/len(QS):.3f}  top1 identical {top1}/{len(QS)}')
for name, s in (('cpu', cpu), ('npu', npu)):
    t = time.perf_counter()
    for q in QS: s.search(q, 5)
    print(f'{name}: end-to-end search {(time.perf_counter()-t)/len(QS)*1000:.1f} ms/query (encode+dense+FTS)')
