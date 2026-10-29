"""Add a 2-char (bigram) inverted index to ershisi.db so 2-character names/terms (钱俶, 商鞅) are fast to look up.

FTS5 'trigram' only matches >=3 chars; a LIKE scan over 76k chunks costs ~180 ms. This builds
  bigrams(bg TEXT, id INT)  with a covering index, de-duplicated per chunk, queried by equality.
Idempotent.  python rag/add_bigram_index.py
"""
import os, sqlite3, sys, time

sys.stdout.reconfigure(encoding='utf-8', errors='replace')
DB = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'data', 'ershisi', 'ershisi.db')
con = sqlite3.connect(DB)
con.execute('DROP TABLE IF EXISTS bigrams')
con.execute('CREATE TABLE bigrams(bg TEXT NOT NULL, id INTEGER NOT NULL)')
t = time.time(); rows = []
for cid, text in con.execute('SELECT id, text FROM chunks'):
    seen = {text[i:i + 2] for i in range(len(text) - 1) if '\u4e00' <= text[i] <= '\u9fff' and '\u4e00' <= text[i + 1] <= '\u9fff'}
    rows.extend((bg, cid) for bg in seen)
    if len(rows) > 500000:
        con.executemany('INSERT INTO bigrams VALUES (?,?)', rows); rows = []
con.executemany('INSERT INTO bigrams VALUES (?,?)', rows)
con.execute('CREATE INDEX idx_bigrams ON bigrams(bg, id)')
con.commit()
n = con.execute('SELECT COUNT(*) FROM bigrams').fetchone()[0]
print(f'bigrams rows={n} in {time.time() - t:.1f}s')
t = time.time(); r = con.execute('SELECT COUNT(*) FROM bigrams WHERE bg=?', ('钱俶',)).fetchone()[0]
print('lookup 钱俶 ->', r, 'chunks', f'{(time.time() - t) * 1000:.2f} ms')
con.execute('VACUUM'); con.close()
