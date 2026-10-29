"""Shrink an existing ershisi.db in place: replace chunks_fts (trigram, ~184 MB) + bigrams (+index, ~590 MB)
with one char-level contentless FTS5 index (~60 MB).  ~0.9 GB -> ~0.16 GB.  Idempotent.
  python rag/slim_ershisi.py [path/to/ershisi.db]
"""
import os, sqlite3, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ftsutil import build_fts

DB = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'data', 'ershisi', 'ershisi.db')
con = sqlite3.connect(DB)
before = os.path.getsize(DB) / 1048576
t = time.time()
build_fts(con, con.execute('SELECT id, text FROM chunks'))
for stmt in ('DROP TABLE IF EXISTS chunks_fts', 'DROP TABLE IF EXISTS bigrams'):
    con.execute(stmt)
con.commit(); con.execute('VACUUM'); con.close()
print(f'{before:.0f} MB -> {os.path.getsize(DB) / 1048576:.0f} MB in {time.time() - t:.1f}s')
