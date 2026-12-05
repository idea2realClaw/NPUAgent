"""24 histories RAG search (hybrid dense + char-level FTS5, RRF) with selectable query-encoder backend.

Library:  from rag.search_ershisi import Searcher;  Searcher('npu').search('赤壁之战', k=5)
CLI    :  python rag/search_ershisi.py "查询" [-k 5] [--book 三国志] [--backend npu|cpu] [--json]
The doc embeddings were produced once on CPU (embeddings.npy); NPU is used for the query side (and for re-indexing).
"""
import argparse, json, os, sqlite3, sys
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from encoder import Encoder, DATA
from ftsutil import phrase

QP = '为这个句子生成表示以用于检索相关文章：'  # bge-zh query instruction
_PUNCT = str.maketrans({c: ' ' for c in '，。、；：！？,.;:!?（）()「」“”"\'《》'})


class Searcher:
    def __init__(self, backend='npu', data_dir=DATA, db_name='ershisi.db', enc=None):
        # enc=None -> own a fresh encoder (CLI mode). rag_server passes one shared encoder
        # so several indexes can coexist without creating a second NPU/QNN context.
        self.owns_enc = enc is None
        self.enc = enc if enc is not None else Encoder(backend)
        self.data_dir = os.path.abspath(data_dir)
        self.con = sqlite3.connect(os.path.join(self.data_dir, db_name), check_same_thread=False)  # callers serialise (rag_server LOCK)
        # stay float16 + mmap (77 MB, paged on demand) instead of a 155 MB float32 copy; scored chunk-wise
        self.emb = np.load(os.path.join(self.data_dir, 'embeddings.npy'), mmap_mode='r')
        self.book_ids = {}

    def _book_mask(self, book):
        if book not in self.book_ids:
            self.book_ids[book] = np.array([r[0] - 1 for r in self.con.execute('SELECT id FROM chunks WHERE book=?', (book,))])
        return self.book_ids[book]

    def _scores(self, q, chunk=2048):  # small blocks stay in cache: fp16->fp32 conversion is the slow part on ARM
        out = np.empty(len(self.emb), np.float32)
        for i in range(0, len(out), chunk):
            out[i:i + chunk] = self.emb[i:i + chunk].astype(np.float32) @ q
        return out

    def search(self, query, k=5, book=None, dense_k=50):
        q = self.enc.encode([QP + query])[0]
        sims = self._scores(q)
        if book:
            ids = self._book_mask(book)
            m = np.full(len(sims), -9.0, np.float32); m[ids] = sims[ids]; sims = m
        dense = (np.argsort(-sims)[:dense_k] + 1).tolist()
        # Char-level contentless FTS5 (rag/ftsutil.py): any term of >=2 chars is a phrase query (rag/slim_ershisi.py builds it).
        terms = [t for t in query.translate(_PUNCT).split() if len(t) >= 2]
        sparse = []
        hits = {}  # id -> number of query terms it contains (more terms = better)
        for t in terms:
            sql = 'SELECT f.rowid FROM cfts f' + (' JOIN chunks c ON c.id=f.rowid' if book else '') + ' WHERE cfts MATCH ?' + (' AND c.book=?' if book else '')
            for r in self.con.execute(sql + ' ORDER BY rank LIMIT 400', [phrase(t)] + ([book] if book else [])):
                hits[r[0]] = hits.get(r[0], 0) + 1
        if hits:
            # rank keyword candidates by #terms matched, then by dense similarity
            sparse = sorted(hits, key=lambda i: (-hits[i], -float(sims[i - 1])))[:dense_k]
        score = {}
        for lst in (dense, sparse):
            for r, i in enumerate(lst):
                score[i] = score.get(i, 0) + 1 / (60 + r)
        out = []
        for i in sorted(score, key=score.get, reverse=True)[:k]:
            b, s, t = self.con.execute('SELECT book,section,text FROM chunks WHERE id=?', (i,)).fetchone()
            out.append(dict(id=i, book=b, section=s, text=t, cos=float(sims[i - 1]), keyword_hit=i in sparse))
        return out

    def close(self):
        if self.owns_enc:
            self.enc.close()
        self.con.close()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('query'); ap.add_argument('-k', type=int, default=5); ap.add_argument('--book')
    ap.add_argument('--backend', default=os.environ.get('RAG_BACKEND', 'npu'), choices=['npu', 'cpu'])
    ap.add_argument('--json', action='store_true')
    ap.add_argument('--data', default=DATA, help='directory containing db and embeddings')
    ap.add_argument('--db', default='ershisi.db', help='SQLite index filename')
    a = ap.parse_args()
    # QNN writes C-level logs to fd 1, including a late "failed to close queue" line.
    # Mute fd 1 for the whole run and emit our own result on the saved descriptor.
    devnull = os.open(os.devnull, os.O_WRONLY)
    real_stdout = os.dup(1)
    os.dup2(devnull, 1)
    s = Searcher(a.backend, a.data, a.db)
    try:
        res = s.search(a.query, a.k, a.book)
    finally:
        s.close()
    if a.json:
        payload = json.dumps(dict(backend=a.backend, results=res), ensure_ascii=False).encode('utf-8')
    else:
        payload = ''.join(
            f"[{r['book']} · {r['section']}] cos={r['cos']:.3f}{' +kw' if r['keyword_hit'] else ''}\n  {r['text']}\n\n"
            for r in res
        ).encode('utf-8')
    mv = memoryview(payload)
    while mv:
        mv = mv[os.write(real_stdout, mv):]
    os.close(real_stdout)
    os.close(devnull)
    # fd 1 stays redirected to devnull until normal exit, so QNN finalizer logs cannot
    # pollute stdout. Do NOT use os._exit here: it skips QNN queue cleanup and deadlocks
    # the next process (observed: "failed to close queue" then hung QNNContext creation).


if __name__ == '__main__':
    main()
