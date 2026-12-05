"""bge-small-zh-v1.5 text encoder with selectable backend.

  backend='npu' : QNN HTP context binaries (static shapes, fp16)
                    b8_s{128,384,512}  -> batch encoding of chunks (8 rows per call)
                    b1_s64             -> single short query (no wasted batch slots)
  backend='cpu' : onnxruntime on the dynamic ONNX (reference / fallback)

encode(texts) -> float32 [N,512], L2-normalised.  Run from the ARM64 venv (qai_appbuilder).
Texts are routed to the smallest compiled static sequence length that fits.
"""
import contextlib
import gc
import os
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(HERE, '..', 'data', 'ershisi')
MODEL_DIR = os.environ.get('BGE_MODEL', os.path.join(DATA, 'tokenizer'))  # query time only needs tokenizer.json
CPU_ONNX = os.path.join(DATA, 'bge-small-zh-v1.5.onnx')
NPU_DIR = os.path.join(DATA, 'npu')
NPU_B = 8  # batch of the b8 binaries


@contextlib.contextmanager
def _quiet_stdout():
    """Mute fd 1 while QNN builds a context: it prints a harmless [SetBufName] line to stdout.

    Python-level redirect_stdout cannot catch C-level writes, so duplicate fd 1 to /dev/null.
    """
    try:
        devnull = os.open(os.devnull, os.O_WRONLY)
        saved = os.dup(1)
        os.dup2(devnull, 1)
    except Exception:
        yield
        return
    try:
        yield
    finally:
        try:
            os.dup2(saved, 1)
        finally:
            os.close(saved)
            os.close(devnull)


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
    def __init__(self, backend='npu', lazy=True):
        # `tokenizers` alone (Rust) instead of transformers, which drags in torch (~260 MB RSS); identical WordPiece ids.
        from tokenizers import Tokenizer
        self.backend = backend
        self.tok = Tokenizer.from_file(os.path.join(MODEL_DIR, 'tokenizer.json'))
        self.tok.enable_padding(pad_id=0, pad_token='[PAD]')
        self.tok.enable_truncation(512)
        if backend == 'npu':
            from qai_appbuilder import QNNContext, QNNConfig, Runtime, LogLevel, ProfilingLevel, PerfProfile
            with _quiet_stdout():
                QNNConfig.Config(Runtime.HTP, LogLevel.ERROR, ProfilingLevel.OFF)
                self._perf = PerfProfile
                self.bins = _bins()
                if not self.bins:
                    raise FileNotFoundError(f'no NPU binaries in {NPU_DIR}')
                self._QNNContext = QNNContext
                self.ctx = {}
                # lazy: each QNN context costs ~50 MB RSS; queries normally only need b1_s64, the b8 ones load on demand.
                for k in sorted(self.bins):
                    if not lazy or k == (1, 64):
                        self._load(k)
                PerfProfile.SetPerfProfileGlobal(PerfProfile.BURST)
        else:
            import onnxruntime as ort
            so = ort.SessionOptions(); so.intra_op_num_threads = os.cpu_count()
            self.sess = ort.InferenceSession(CPU_ONNX, so, providers=['CPUExecutionProvider'])

    def _load(self, key):
        if key not in self.ctx:
            with _quiet_stdout():
                self.ctx[key] = self._QNNContext(f'bge_b{key[0]}_s{key[1]}', self.bins[key])
        return self.ctx[key]

    def close(self):
        if self.backend == 'npu':
            with _quiet_stdout():
                self._perf.RelPerfProfileGlobal()
                self.ctx.clear()
                gc.collect()  # QNN releases its queues here; keep that log off JSON stdout

    def _call(self, key, ids, am):
        b, S = key
        n, s = ids.shape
        out = np.zeros((n, 512), np.float32)
        for i in range(0, n, b):
            k = min(b, n - i)
            b_ids = np.zeros((b, S), np.int32); b_am = np.zeros((b, S), np.float32)
            b_ids[:k, :s] = ids[i:i + k]; b_am[:k, :s] = am[i:i + k]
            b_am[k:, 0] = 1.0  # keep padded rows well-defined
            r = self._load(key).Inference([b_ids, b_am])[0]
            out[i:i + k] = np.asarray(r, np.float32).reshape(b, 512)[:k]
        return out

    def _run_npu(self, ids, am):
        n, s = ids.shape
        # a lone short query -> the batch-1 binary; everything else -> smallest batch-8 seq bucket that fits
        if n == 1 and (1, 64) in self.bins and s <= 64:
            return self._call((1, 64), ids, am)
        seqs = sorted(S for (b, S) in self.bins if b == NPU_B)
        S = next(x for x in seqs if x >= s)
        return self._call((NPU_B, S), ids, am)

    def _run_cpu(self, ids, am):
        r = self.sess.run(None, {'ids': ids.astype(np.int64), 'mask': am.astype(np.int64),
                                 'tt': np.zeros_like(ids, dtype=np.int64)})[0]
        return r.astype(np.float32)

    def encode(self, texts, max_len=512):
        self.tok.enable_truncation(max_len)
        enc = self.tok.encode_batch(list(texts))
        ids = np.array([e.ids for e in enc], dtype=np.int64); am = np.array([e.attention_mask for e in enc], dtype=np.int64)
        v = self._run_npu(ids, am.astype(np.float32)) if self.backend == 'npu' else self._run_cpu(ids, am)
        return v / np.linalg.norm(v, axis=1, keepdims=True)
