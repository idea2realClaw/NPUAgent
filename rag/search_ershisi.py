"""24 histories RAG search (hybrid dense + FTS5, RRF) with selectable query-encoder backend.

Library:  from rag.search_ershisi import Searcher;  Searcher('npu').search('赤壁之战', k=5)
CLI    :  python rag/search_ershisi.py "查询" [-k 5] [--book 三国志] [--backend npu|cpu] [--json]
The doc embeddings were produced once on CPU (embeddings.npy); NPU is used for the query side (and for re-indexing).
"""
import argparse, json, os, sqlite3, sys
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from encoder import Encoder, DATA

QP = '为这个句子生成表示以用于检索相关文章：'  # bge-zh query instruction
_PUNCT = str.maketrans({c: ' ' for c in '，。、；：！？,.;:!?（）()「」“”"\'《》'})


class Searcher:
    def __init__(self, backend='npu'):
        self.enc = Encoder(backend)
        self.con = sqlite3.connect(os.path.join(DATA, 'ershisi.db'), check_same_thread=False)  # callers serialise (rag_server LOCK)
        self.emb = np.load(os.path.join(DATA, 'embeddings.npy')).astype(np.float32)
        self.book_ids = {}

    def _book_mask(self, book):
        if book not in self.book_ids:
            self.book_ids[book] = np.array([r[0] - 1 for r in self.con.execute('SELECT id FROM chunks WHERE book=?', (book,))])
        return self.book_ids[book]

    def search(self, query, k=5, book=None, dense_k=50):
        q = self.enc.encode([QP + query])[0]
        sims = self.emb @ q
        if book:
            ids = self._book_mask(book)
            m = np.full(len(sims), -9.0, np.float32); m[ids] = sims[ids]; sims = m
        dense = (np.argsort(-sims)[:dense_k] + 1).tolist()
        # FTS5 trigram only indexes >=3-char terms; 2-char names/events use the bigrams table (rag/add_bigram_index.py).
        terms = [t for t in query.translate(_PUNCT).split() if len(t) >= 2]
        sparse = []
        long_t = [t for t in terms if len(t) >= 3]; short_t = [t for t in terms if len(t) == 2]
        hits = {}  # id -> number of query terms it contains (more terms = better)
        if long_t:
            sql = 'SELECT c.id FROM chunks_fts f JOIN chunks c ON c.id=f.rowid WHERE chunks_fts MATCH ?'
            args = [' OR '.join('"%s"' % t.replace('"', '') for t in long_t)]
            if book: sql += ' AND c.book=?'; args.append(book)
            for r in self.con.execute(sql + ' ORDER BY rank LIMIT ?', args + [200]):
                hits[r[0]] = hits.get(r[0], 0) + 1
        for t in short_t:
            args = [t] + ([book] if book else [])
            sql2 = 'SELECT b.id FROM bigrams b' + (' JOIN chunks c ON c.id=b.id' if book else '') + ' WHERE b.bg=?' + (' AND c.book=?' if book else '') + ' LIMIT 400'
            for r in self.con.execute(sql2, args):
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
        self.enc.close()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('query'); ap.add_argument('-k', type=int, default=5); ap.add_argument('--book')
    ap.add_argument('--backend', default=os.environ.get('RAG_BACKEND', 'npu'), choices=['npu', 'cpu'])
    ap.add_argument('--json', action='store_true')
    a = ap.parse_args()
    s = Searcher(a.backend)
    try:
        res = s.search(a.query, a.k, a.book)
    finally:
        s.close()
    if a.json:
        sys.stdout.buffer.write(json.dumps(dict(backend=a.backend, results=res), ensure_ascii=False).encode('utf-8'))
    else:
        sys.stdout.reconfigure(encoding='utf-8', errors='replace')
        for r in res:
            print(f"[{r['book']} · {r['section']}] cos={r['cos']:.3f}{' +kw' if r['keyword_hit'] else ''}\n  {r['text']}\n")


if __name__ == '__main__':
    main()
