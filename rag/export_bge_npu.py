"""Export bge-small-zh-v1.5 as a STATIC-shape, NPU-friendly ONNX.

Inputs  : ids int32 [B,S], amask float32 [B,S] (1=token, 0=pad)   (token_type_ids are all-zero -> folded)
Output  : cls float32 [B,512]   (raw CLS hidden state; L2-normalise on host)
Attention uses an explicit additive mask and a hand-written encoder (no SDPA / IsNaN / dynamic shapes),
numerically equal to transformers' BertModel.
"""
import argparse, math, sys
import torch, torch.nn as nn
from transformers import AutoModel

ap = argparse.ArgumentParser()
ap.add_argument('--model', required=True); ap.add_argument('--out', required=True)
ap.add_argument('--batch', type=int, default=8); ap.add_argument('--seq', type=int, default=512)
a = ap.parse_args()

hf = AutoModel.from_pretrained(a.model, attn_implementation='eager').eval()
c = hf.config; H, NH = c.hidden_size, c.num_attention_heads; D = H // NH


class Layer(nn.Module):
    def __init__(s, l):
        super().__init__(); s.l = l
    def forward(s, x, bias):
        at = s.l.attention; B, S, _ = x.shape
        q = at.self.query(x).view(B, S, NH, D).transpose(1, 2)
        k = at.self.key(x).view(B, S, NH, D).transpose(1, 2)
        v = at.self.value(x).view(B, S, NH, D).transpose(1, 2)
        p = torch.softmax(torch.matmul(q, k.transpose(-1, -2)) * (1.0 / math.sqrt(D)) + bias, dim=-1)
        ctx = torch.matmul(p, v).transpose(1, 2).reshape(B, S, H)
        x = at.output.LayerNorm(at.output.dense(ctx) + x)
        h = s.l.intermediate.dense(x); h = h * 0.5 * (1.0 + torch.erf(h / math.sqrt(2.0)))
        return s.l.output.LayerNorm(s.l.output.dense(h) + x)


class Enc(nn.Module):
    def __init__(s, m):
        super().__init__(); e = m.embeddings; s.e = e
        s.layers = nn.ModuleList(Layer(l) for l in m.encoder.layer)
    def forward(s, ids, amask):
        ids = ids.long(); B, S = ids.shape
        pos = torch.arange(S).unsqueeze(0)
        x = s.e.word_embeddings(ids) + s.e.position_embeddings(pos) + s.e.token_type_embeddings.weight[0]
        x = s.e.LayerNorm(x)
        bias = (1.0 - amask).view(B, 1, 1, S) * -10000.0
        for l in s.layers: x = l(x, bias)
        return x[:, 0]


m = Enc(hf).eval()
ids = torch.randint(100, 20000, (a.batch, a.seq), dtype=torch.int32); am = torch.ones(a.batch, a.seq)
am[:, a.seq // 2:] = 0
with torch.no_grad():
    ref = hf(input_ids=ids.long(), attention_mask=am.long()).last_hidden_state[:, 0]
    mine = m(ids, am)
cos = torch.nn.functional.cosine_similarity(ref, mine).min().item()
print('rewrite vs HF min cos', cos); assert cos > 0.99999
torch.onnx.export(m, (ids, am), a.out, input_names=['ids', 'amask'], output_names=['cls'], opset_version=17, dynamo=False)
import onnx, onnxsim
mod, ok = onnxsim.simplify(onnx.load(a.out)); assert ok
onnx.save(mod, a.out)
print('ops', sorted({n.op_type for n in mod.graph.node})); print('saved', a.out)
