"""Query the 24-histories RAG index (hybrid: bge dense + char-level FTS5, RRF fusion).

  python rag/query_ershisi.py "赤壁之战 周瑜 黄盖" [-k 5] [--book 三国志]
"""
import argparse, os, sqlite3, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import numpy as np

sys.stdout.reconfigure(encoding='utf-8', errors='replace')
D = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'data', 'ershisi')
MODEL = os.environ.get('BGE_MODEL', r'C:\Temp\ershisi\model')
QP = '为这个句子生成表示以用于检索相关文章：'  # bge-zh query instruction


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('query'); ap.add_argument('-k', type=int, default=5)
    ap.add_argument('--book')
    a = ap.parse_args()

    import onnxruntime as ort
    from transformers import AutoTokenizer
    tok = AutoTokenizer.from_pretrained(MODEL)
    sess = ort.InferenceSession(os.path.join(D, 'bge-small-zh-v1.5.onnx'), providers=['CPUExecutionProvider'])
    enc = tok([QP + a.query], padding=True, truncation=True, max_length=512, return_tensors='np')
    q = sess.run(None, {'ids': enc['input_ids'].astype(np.int64), 'mask': enc['attention_mask'].astype(np.int64),
                        'tt': enc['token_type_ids'].astype(np.int64)})[0][0]
    q /= np.linalg.norm(q)

    con = sqlite3.connect(os.path.join(D, 'ershisi.db'))
    emb = np.load(os.path.join(D, 'embeddings.npy'), mmap_mode='r')
    sims = np.asarray(emb, dtype=np.float32) @ q
    if a.book:
        ids = np.array([r[0] - 1 for r in con.execute('SELECT id FROM chunks WHERE book=?', (a.book,))])
        mask = np.full(len(sims), -9.0, dtype=np.float32); mask[ids] = sims[ids]; sims = mask
    dense = (np.argsort(-sims)[:50] + 1).tolist()

    sparse = []
    terms = [t for t in a.query.replace('，', ' ').replace('、', ' ').split() if len(t) >= 2]
    if terms:
        from ftsutil import phrase
        m = ' OR '.join(phrase(t) for t in terms)
        sql = 'SELECT c.id FROM cfts f JOIN chunks c ON c.id=f.rowid WHERE cfts MATCH ?'
        args = [m]
        if a.book: sql += ' AND c.book=?'; args.append(a.book)
        sparse = [r[0] for r in con.execute(sql + ' ORDER BY rank LIMIT 50', args)]

    score = {}
    for lst in (dense, sparse):
        for r, i in enumerate(lst):
            score[i] = score.get(i, 0) + 1 / (60 + r)
    for i in sorted(score, key=score.get, reverse=True)[:a.k]:
        b, s, t = con.execute('SELECT book,section,text FROM chunks WHERE id=?', (i,)).fetchone()
        print(f'[{b} · {s}] cos={sims[i - 1]:.3f}{" +kw" if i in sparse else ""}\n  {t}\n')


if __name__ == '__main__':
    main()
