"""Resident hybrid RAG search service (one shared NPU/QNN query encoder, multiple indexes).

  python rag/rag_server.py [--port 18691] [--backend npu|cpu] [--data data/ershisi] [--db ershisi.db]
GET /search?q=...&k=5&book=...[&data=...&db=...] -> {"backend","ms","results":[...]}
GET /health                     -> {"ok":true,"backend":...,"indexes":[...]}
Binds 127.0.0.1 only.

Only ONE QNN HTP context can exist per process: a second process trying to create one
deadlocks. So both the 24-histories and biography indexes are served here, sharing the
single encoder. `data`/`db` select the index; omitted = the startup index (24 histories).
"""
import argparse, json, os, sys, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse
import threading

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..'))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
ap = argparse.ArgumentParser()
ap.add_argument('--port', type=int, default=18691)
ap.add_argument('--backend', default='npu', choices=['npu', 'cpu'])
ap.add_argument('--data', default=os.path.join('data', 'ershisi'), help='startup index directory (relative to repo root or absolute)')
ap.add_argument('--db', default='ershisi.db', help='SQLite index filename')
A = ap.parse_args()

from search_ershisi import Searcher
try:
    BASE = Searcher(A.backend, A.data, A.db)          # owns the only encoder / QNN context
    BACKEND = A.backend
except Exception as e:  # NPU unavailable -> fall back so search still works
    print('NPU init failed, falling back to CPU:', repr(e)[:200], flush=True)
    BASE = Searcher('cpu'); BACKEND = 'cpu'

LOCK = threading.Lock()  # one QNN context -> serialise
INDEXES = {(os.path.abspath(A.data), A.db): BASE}
print(f'rag_server ready backend={BACKEND} port={A.port}', flush=True)


def get_index(data, db):
    """Return a Searcher for (data, db), reusing the shared encoder. Restrict to repo root."""
    data = os.path.abspath(os.path.join(ROOT, data)) if not os.path.isabs(data) else os.path.abspath(data)
    if os.path.commonpath([ROOT, data]) != ROOT:
        raise ValueError('data must be inside the project root')
    db = os.path.basename(db or 'ershisi.db')  # never allow path traversal via db
    key = (data, db)
    with LOCK:
        if key not in INDEXES:
            INDEXES[key] = Searcher(BACKEND, data, db, enc=BASE.enc)
        return INDEXES[key]


class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass

    def _send(self, code, obj):
        b = json.dumps(obj, ensure_ascii=False).encode('utf-8')
        self.send_response(code); self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(b))); self.end_headers(); self.wfile.write(b)

    def do_GET(self):
        u = urlparse(self.path); q = parse_qs(u.query)
        if u.path == '/health':
            return self._send(200, dict(ok=True, backend=BACKEND,
                                        indexes=[dict(data=d, db=b) for d, b in INDEXES]))
        if u.path == '/search':
            query = (q.get('q') or [''])[0].strip()
            if not query:
                return self._send(400, dict(error='q is required'))
            k = max(1, min(int(q.get('k', ['5'])[0]), 10)); book = (q.get('book') or [''])[0] or None
            data = (q.get('data') or [''])[0] or A.data
            db = (q.get('db') or [''])[0] or A.db
            t = time.perf_counter()
            try:
                s = get_index(data, db)          # takes LOCK only when creating a new index
                with LOCK:
                    res = s.search(query, k, book)
            except Exception as e:
                return self._send(500, dict(error=repr(e)))
            return self._send(200, dict(backend=BACKEND, ms=round((time.perf_counter() - t) * 1000, 1), results=res))
        self._send(404, dict(error='not found'))


ThreadingHTTPServer(('127.0.0.1', A.port), H).serve_forever()
