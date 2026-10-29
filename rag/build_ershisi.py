"""Build a RAG index of the 24 histories (二十四史, classical Chinese text).

Source : daizhigev20 (殆知阁) 史藏/正史/*.txt  (copied to data/ershisi/raw)
Model  : BAAI/bge-small-zh-v1.5 (CLS pooling, L2-normalised, 512-d), local torch CPU
Output : data/ershisi/ershisi.db      SQLite: books, chunks (+ FTS5 trigram index)
         data/ershisi/embeddings.npy  float16 [N,512], row i == chunks.id i+1

Usage  : python rag/build_ershisi.py --raw <dir with the 24 txt> --model <bge dir>
"""
import argparse, os, re, sqlite3, shutil, sys, time
import numpy as np

sys.stdout.reconfigure(encoding='utf-8', errors='replace')

BOOKS = ['史记', '汉书', '后汉书', '三国志', '晋书', '宋书', '南齐书', '梁书', '陈书', '魏书',
         '北齐书', '周书', '隋书', '南史', '北史', '旧唐书', '新唐书', '旧五代史', '新五代史',
         '宋史', '辽史', '金史', '元史', '明史']
CHUNK, OVERLAP = 300, 50
PUA = re.compile('[\ue000-\uf8ff]')
HEAD_BAD = re.compile('[。，；：！？、「」“”]')


def clean(t):
    t = PUA.sub('', t.replace('\u3000', ''))
    return [l.strip() for l in t.replace('\r', '').split('\n') if l.strip()]


def chunk_book(lines):
    """yield (section, text). Section = last short heading-like line."""
    sec, buf, bsec = '', '', ''
    for l in lines:
        if len(l) <= 25 and not HEAD_BAD.search(l):
            if buf:
                yield bsec, buf; buf = ''
            sec = l; continue
        # split very long paragraph on sentence ends
        while len(l) > CHUNK * 1.5:
            cut = max(l.rfind('。', 0, CHUNK + 50), l.rfind('；', 0, CHUNK + 50))
            cut = cut + 1 if cut > CHUNK // 2 else CHUNK
            piece, l = l[:cut], l[cut:]
            if buf:
                piece = buf + piece; buf = ''
            yield sec, piece
        if not buf:
            bsec = sec
        buf += l
        if len(buf) >= CHUNK:
            yield bsec, buf; buf = ''
    if buf:
        yield bsec, buf


def export_onnx(model_dir, tok, path):
    import torch
    from transformers import AutoModel
    mdl = AutoModel.from_pretrained(model_dir).eval()
    enc = tok(['测试'] * 2, padding=True, return_tensors='pt')

    class W(torch.nn.Module):
        def __init__(s, m): super().__init__(); s.m = m
        def forward(s, ids, mask, tt): return s.m(input_ids=ids, attention_mask=mask, token_type_ids=tt)[0][:, 0]
    ax = {'ids': {0: 'b', 1: 's'}, 'mask': {0: 'b', 1: 's'}, 'tt': {0: 'b', 1: 's'}, 'cls': {0: 'b'}}
    torch.onnx.export(W(mdl), (enc['input_ids'], enc['attention_mask'], enc['token_type_ids']), path,
                      input_names=['ids', 'mask', 'tt'], output_names=['cls'], dynamic_axes=ax,
                      opset_version=17, dynamo=False)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--raw', required=True)
    ap.add_argument('--model', required=True)
    ap.add_argument('--out', default=os.path.join(os.path.dirname(__file__), '..', 'data', 'ershisi'))
    ap.add_argument('--batch', type=int, default=64)
    ap.add_argument('--limit', type=int, default=0, help='debug: chunks per book')
    a = ap.parse_args()
    out = os.path.abspath(a.out); os.makedirs(out, exist_ok=True)
    rawdir = os.path.join(out, 'raw'); os.makedirs(rawdir, exist_ok=True)

    rows = []  # (book, section, text)
    books = []
    for b in BOOKS:
        src = os.path.join(a.raw, b + '.txt')
        dst = os.path.join(rawdir, b + '.txt')
        if os.path.abspath(src) != os.path.abspath(dst):
            shutil.copyfile(src, dst)
        text = open(dst, encoding='utf-8').read()
        n0 = len(rows)
        for i, (sec, t) in enumerate(chunk_book(clean(text))):
            if a.limit and i >= a.limit: break
            rows.append((b, sec, t))
        books.append((b, len(text), len(rows) - n0))
        print(f'{b}: {len(text)} chars -> {len(rows) - n0} chunks', flush=True)
    print('total chunks', len(rows), flush=True)

    db = os.path.join(out, 'ershisi.db')
    if os.path.exists(db): os.remove(db)
    con = sqlite3.connect(db)
    con.executescript('''
    CREATE TABLE books(name TEXT PRIMARY KEY, chars INT, chunks INT);
    CREATE TABLE chunks(id INTEGER PRIMARY KEY, book TEXT, section TEXT, text TEXT);
    CREATE INDEX idx_chunks_book ON chunks(book);
    ''')
    con.executemany('INSERT INTO books VALUES (?,?,?)', books)
    con.executemany('INSERT INTO chunks(book,section,text) VALUES (?,?,?)', rows)
    con.execute("CREATE VIRTUAL TABLE chunks_fts USING fts5(text, content='chunks', content_rowid='id', tokenize='trigram')")
    con.execute("INSERT INTO chunks_fts(rowid,text) SELECT id,text FROM chunks")
    con.commit()

    from transformers import AutoTokenizer
    import onnxruntime as ort
    tok = AutoTokenizer.from_pretrained(a.model)
    onnx_path = os.path.join(out, 'bge-small-zh-v1.5.onnx')
    if not os.path.exists(onnx_path):
        export_onnx(a.model, tok, onnx_path)
    so = ort.SessionOptions(); so.intra_op_num_threads = os.cpu_count()
    sess = ort.InferenceSession(onnx_path, so, providers=['CPUExecutionProvider'])
    texts = [r[2] for r in rows]
    order = np.argsort([-len(t) for t in texts])
    emb = np.zeros((len(texts), 512), dtype=np.float16)
    t0 = time.time()
    for s in range(0, len(order), a.batch):
        idx = order[s:s + a.batch]
        enc = tok([texts[i] for i in idx], padding=True, truncation=True, max_length=512, return_tensors='np')
        v = sess.run(None, {'ids': enc['input_ids'].astype(np.int64), 'mask': enc['attention_mask'].astype(np.int64),
                            'tt': enc['token_type_ids'].astype(np.int64)})[0]
        v /= np.linalg.norm(v, axis=1, keepdims=True)
        emb[idx] = v.astype(np.float16)
        if (s // a.batch) % 50 == 0:
            done = s + len(idx)
            el = time.time() - t0
            print(f'embed {done}/{len(order)}  {done / el:.1f}/s  eta {(len(order) - done) / (done / el) / 60:.1f} min', flush=True)
    np.save(os.path.join(out, 'embeddings.npy'), emb)
    con.close()
    print('done', time.time() - t0, 's', flush=True)


if __name__ == '__main__':
    main()
