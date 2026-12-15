"""24 histories RAG search (hybrid dense + char-level FTS5, RRF) with selectable query-encoder backend.

Library:  from rag.search_ershisi import Searcher;  Searcher('npu').search('赤壁之战', k=5)
CLI    :  python rag/search_ershisi.py "查询" [-k 5] [--book 三国志] [--backend npu|cpu] [--json]
The doc embeddings were produced once on CPU (embeddings.npy); NPU is used for the query side (and for re-indexing).
"""
import argparse, json, os, sqlite3, sys
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from encoder import Encoder, DATA
from ftsutil import phrase, split_chars

QP = '为这个句子生成表示以用于检索相关文章：'  # bge-zh query instruction
_PUNCT = str.maketrans({c: ' ' for c in '，。、；：！？,.;:!?（）()「」“”"\'《》'})
# 朝代字 -> 史书名片段。查询里出现"明宪宗/唐太宗/宋太祖"这类"朝代+庙号"时，
# 据此把对应史书的命中段落加权，避免 bm25 因词频/文档长度把《旧唐书》《元史》
# 排到《明史》前面。仅当查询含"朝/帝/宗/祖"等帝王称谓特征时才启用，避免误伤。
_DYNASTY_BOOK = {
    '明': '明史', '宋': '宋史', '元': '元史', '唐': '唐书', '晋': '晋书',
    '隋': '隋书', '魏': '魏书', '辽': '辽史', '金': '金史', '汉': '汉书',
}
_REGAL_HINT = ('帝', '宗', '祖', '皇', '朝', '皇帝')


class Searcher:
    def __init__(self, backend='npu', data_dir=DATA, db_name='ershisi.db', enc=None):
        # enc=None -> own a fresh encoder (CLI mode). rag_server passes one shared encoder
        # so several indexes can coexist without creating a second NPU/QNN context.
        self.owns_enc = enc is None
        self.data_dir = os.path.abspath(data_dir)
        self.con = sqlite3.connect(os.path.join(self.data_dir, db_name), check_same_thread=False)  # callers serialise (rag_server LOCK)
        # stay float16 + mmap (77 MB, paged on demand) instead of a 155 MB float32 copy; scored chunk-wise.
        # embeddings.npy is optional: Android-exported SQLite indexes are FTS5-only (no vectors).
        emb_path = os.path.join(self.data_dir, 'embeddings.npy')
        self.emb = np.load(emb_path, mmap_mode='r') if os.path.exists(emb_path) else None
        self.keyword_only = self.emb is None
        # Encoder is only needed for dense scoring; skip it entirely in keyword-only mode
        # (also avoids needing qai_appbuilder just to do FTS5 search).
        self.enc = enc if enc is not None else (None if self.keyword_only else Encoder(backend))
        self.book_ids = {}

    def _book_mask(self, book):
        if book not in self.book_ids:
            self.book_ids[book] = np.array([r[0] - 1 for r in self.con.execute('SELECT id FROM chunks WHERE book=?', (book,))])
        return self.book_ids[book]

    def _match_term(self, t, book, limit=400, hinted=()):
        """FTS5 match for one query term, with graceful fallbacks.

        The index is character-level; phrase(t) requires the characters to be
        ADJACENT. Historical queries are often typed as '朝代+庙号' (明宪宗) while
        the source writes only the temple name (宪宗). Returns (rowids, weight):
          2 = exact phrase in a hinted book (most relevant),
          2 = exact phrase globally,
          1 = loose char-AND fallback (no exact phrase anywhere).
        When hinted books are given, we ALSO query each of them separately so a
        high-frequency term like 宪宗 (dominated by 唐/元 in bm25) still surfaces
        the 明史 passage instead of being cut off by the global top-N.
        """
        base = ('SELECT f.rowid FROM cfts f'
                + (' JOIN chunks c ON c.id=f.rowid' if book else '')
                + ' WHERE cfts MATCH ?'
                + (' AND c.book=?' if book else ''))
        params = [book] if book else []
        ph = phrase(t)
        rows = list(self.con.execute(base + ' ORDER BY rank LIMIT ?', [ph] + params + [limit]))
        if rows:
            out = [r[0] for r in rows]
            # additionally pull the same phrase from each hinted book (book-rank),
            # so the target dynasty's own passages cannot be buried by bm25.
            if hinted and not book:
                for hb in hinted:
                    hr = self.con.execute(
                        'SELECT f.rowid FROM cfts f JOIN chunks c ON c.id=f.rowid'
                        ' WHERE cfts MATCH ? AND c.book=? ORDER BY rank LIMIT ?',
                        [ph, hb, limit])
                    for r in hr:
                        if r[0] not in out:
                            out.append(r[0])
            return out, 2
        # fallback: every char present anywhere (order-independent)
        and_q = ' AND '.join(split_chars(t).split())
        if not and_q:
            return [], 0
        rows = list(self.con.execute(base + ' ORDER BY rank LIMIT ?', [and_q] + params + [limit]))
        return [r[0] for r in rows], 1

    def _scores(self, q, chunk=2048):  # small blocks stay in cache: fp16->fp32 conversion is the slow part on ARM
        if self.keyword_only:  # no vectors -> no dense channel
            return np.zeros(self.con.execute('SELECT count(*) FROM chunks').fetchone()[0], np.float32)
        out = np.empty(len(self.emb), np.float32)
        for i in range(0, len(out), chunk):
            out[i:i + chunk] = self.emb[i:i + chunk].astype(np.float32) @ q
        return out

    def search(self, query, k=5, book=None, dense_k=50):
        if self.keyword_only:
            # FTS5-only index: skip the NPU/CPU query encoder entirely.
            sims = self._scores(None)
            dense = []
        else:
            q = self.enc.encode([QP + query])[0]
            sims = self._scores(q)
            if book:
                ids = self._book_mask(book)
                m = np.full(len(sims), -9.0, np.float32); m[ids] = sims[ids]; sims = m
            dense = (np.argsort(-sims)[:dense_k] + 1).tolist()
        # Char-level contentless FTS5 (rag/ftsutil.py). Terms of >=2 chars.
        #
        # Historical names are usually typed as "朝代+庙号" (明宪宗 / 唐太宗) but the
        # source text writes only the temple name (宪宗). Handle that in two ways:
        #   1) split a leading dynasty char off the term -> use it as a BOOK hint,
        #      search the remainder as an exact phrase (宪宗, 856 hits incl. 明史);
        #   2) if a term still has 0 phrase hits, fall back to char-AND.
        raw_terms = [t for t in query.translate(_PUNCT).split() if len(t) >= 2]
        regal = any(r in query for r in _REGAL_HINT)
        hinted = {b for ch, b in _DYNASTY_BOOK.items() if ch in query} if regal else set()
        terms = []
        for t in raw_terms:
            # "明宪宗" -> book hint 明史 + search "宪宗"; "唐太宗" -> 唐书 + "太宗"
            if regal and len(t) >= 3 and t[0] in _DYNASTY_BOOK:
                hinted.add(_DYNASTY_BOOK[t[0]])
                if len(t) - 1 >= 2:
                    terms.append(t[1:])       # 宪宗 / 太宗
                continue
            terms.append(t)
        sparse = []
        hits = {}       # id -> weighted score
        book_hits = {}  # id -> 1 when chunk's book matches a dynasty/book hint
        for t in terms:
            ids, weight = self._match_term(t, book, hinted=hinted)  # exact=2, AND fallback=1
            for i in ids:
                hits[i] = hits.get(i, 0) + weight
        if hits:
            # Score signals, strongest first:
            #   section-title match (e.g. 本纪第十三宪宗一 for "宪宗") = +3
            #   dynasty/book hint match (明宪宗 -> 明史)                 = +2
            # A section heading naming the queried person is almost always the
            # most relevant chunk; bm25 alone under-ranks these long 本纪 passages.
            sec_bonus = {}
            try:
                for i in hits:
                    b, sec = self.con.execute('SELECT book,section FROM chunks WHERE id=?', (i,)).fetchone()
                    if any(t in (sec or '') for t in terms if len(t) >= 2):
                        sec_bonus[i] = 3
                    if hinted and not book and any(h in b for h in hinted):
                        book_hits[i] = 2
            except Exception:
                pass
            sparse = sorted(hits, key=lambda i: (-(hits[i] + sec_bonus.get(i, 0) + book_hits.get(i, 0)),
                                                 -float(sims[i - 1])))[:dense_k]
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
        if self.owns_enc and self.enc is not None:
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
