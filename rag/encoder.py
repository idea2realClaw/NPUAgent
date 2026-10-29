"""bge-small-zh-v1.5 text encoder with selectable backend.

  backend='npu' : QNN HTP context binaries (static shapes, fp16)
                    b8_s{128,384,512}  -> batch encoding of chunks (8 rows per call)
                    b1_s64             -> single short query (no wasted batch slots)
  backend='cpu' : onnxruntime on the dynamic ONNX (reference / fallback)

encode(texts) -> float32 [N,512], L2-normalised.  Run from the ARM64 venv (qai_appbuilder).
Texts are routed to the smallest compiled static sequence length that fits.
"""
import os
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(HERE, '..', 'data', 'ershisi')
MODEL_DIR = os.environ.get('BGE_MODEL', r'C:\Temp\ershisi\model')
CPU_ONNX = os.path.join(DATA, 'bge-small-zh-v1.5.onnx')
NPU_DIR = os.path.join(DATA, 'npu')
NPU_B = 8  # batch of the b8 binaries


def _bins():
    """{(batch, seq): path} for every compiled binary present."""
    out = {}
    if os.path.isdir(NPU_DIR):
        for f in os.listdir(NPU_DIR):
            if f.startswith('bge_small_zh_b') and f.endswith('_fp16.bin'):
                b, s = f[len('bge_small_zh_b'):-len('_fp16.bin')].split('_s')
                out[(int(b), int(s))] = os.path.join(NPU_DIR, f)
    return out


class Encoder:
    def __init__(self, backend='npu'):
        from transformers import AutoTokenizer
        self.backend = backend
        self.tok = AutoTokenizer.from_pretrained(MODEL_DIR)
        if backend == 'npu':
            from qai_appbuilder import QNNContext, QNNConfig, Runtime, LogLevel, ProfilingLevel, PerfProfile
            QNNConfig.Config(Runtime.HTP, LogLevel.ERROR, ProfilingLevel.OFF)
            self._perf = PerfProfile
            self.bins = _bins()
            if not self.bins:
                raise FileNotFoundError(f'no NPU binaries in {NPU_DIR}')
            self.ctx = {k: QNNContext(f'bge_b{k[0]}_s{k[1]}', p) for k, p in sorted(self.bins.items())}
            PerfProfile.SetPerfProfileGlobal(PerfProfile.BURST)
        else:
            import onnxruntime as ort
            so = ort.SessionOptions(); so.intra_op_num_threads = os.cpu_count()
            self.sess = ort.InferenceSession(CPU_ONNX, so, providers=['CPUExecutionProvider'])

    def close(self):
        if self.backend == 'npu':
            self._perf.RelPerfProfileGlobal(); self.ctx.clear()

    def _call(self, key, ids, am):
        b, S = key
        n, s = ids.shape
        out = np.zeros((n, 512), np.float32)
        for i in range(0, n, b):
            k = min(b, n - i)
            b_ids = np.zeros((b, S), np.int32); b_am = np.zeros((b, S), np.float32)
            b_ids[:k, :s] = ids[i:i + k]; b_am[:k, :s] = am[i:i + k]
            b_am[k:, 0] = 1.0  # keep padded rows well-defined
            r = self.ctx[key].Inference([b_ids, b_am])[0]
            out[i:i + k] = np.asarray(r, np.float32).reshape(b, 512)[:k]
        return out

    def _run_npu(self, ids, am):
        n, s = ids.shape
        # a lone short query -> the batch-1 binary; everything else -> smallest batch-8 seq bucket that fits
        if n == 1 and (1, 64) in self.ctx and s <= 64:
            return self._call((1, 64), ids, am)
        seqs = sorted(S for (b, S) in self.ctx if b == NPU_B)
        S = next(x for x in seqs if x >= s)
        return self._call((NPU_B, S), ids, am)

    def _run_cpu(self, ids, am):
        r = self.sess.run(None, {'ids': ids.astype(np.int64), 'mask': am.astype(np.int64),
                                 'tt': np.zeros_like(ids, dtype=np.int64)})[0]
        return r.astype(np.float32)

    def encode(self, texts, max_len=512):
        enc = self.tok(list(texts), padding=True, truncation=True, max_length=max_len, return_tensors='np')
        ids, am = enc['input_ids'], enc['attention_mask']
        v = self._run_npu(ids, am.astype(np.float32)) if self.backend == 'npu' else self._run_cpu(ids, am)
        return v / np.linalg.norm(v, axis=1, keepdims=True)
