"""Resident hybrid RAG search service (NPU query encoder).

  python rag/rag_server.py [--port 18691] [--backend npu|cpu] [--data data/ershisi] [--db ershisi.db]
GET /search?q=...&k=5&book=...  -> {"backend","ms","results":[{book,section,text,cos,keyword_hit}]}
GET /health                     -> {"ok":true,"backend":...}
Binds 127.0.0.1 only. `--data data/Biographies --db Biographies.db` serves the PDF biography index.
"""
import argparse, json, os, sys, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse
import threading

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
ap = argparse.ArgumentParser()
ap.add_argument('--port', type=int, default=18691)
ap.add_argument('--backend', default='npu', choices=['npu', 'cpu'])
ap.add_argument('--data', default=os.path.join(os.path.dirname(__file__), '..', 'data', 'ershisi'), help='index directory')
ap.add_argument('--db', default='ershisi.db', help='SQLite index filename')
A = ap.parse_args()

from search_ershisi import Searcher
try:
    S = Searcher(A.backend, A.data, A.db)
    BACKEND = A.backend
except Exception as e:  # NPU unavailable -> fall back so search still works
    print('NPU init failed, falling back to CPU:', repr(e)[:200], flush=True)
    S = Searcher('cpu'); BACKEND = 'cpu'
LOCK = threading.Lock()  # one QNN context -> serialise
print(f'rag_server ready backend={BACKEND} port={A.port}', flush=True)


class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass

    def _send(self, code, obj):
        b = json.dumps(obj, ensure_ascii=False).encode('utf-8')
        self.send_response(code); self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(b))); self.end_headers(); self.wfile.write(b)

    def do_GET(self):
        u = urlparse(self.path); q = parse_qs(u.query)
        if u.path == '/health':
            return self._send(200, dict(ok=True, backend=BACKEND))
        if u.path == '/search':
            query = (q.get('q') or [''])[0].strip()
            if not query:
                return self._send(400, dict(error='q is required'))
            k = max(1, min(int(q.get('k', ['5'])[0]), 10)); book = (q.get('book') or [''])[0] or None
            t = time.perf_counter()
            try:
                with LOCK:
                    res = S.search(query, k, book)
            except Exception as e:
                return self._send(500, dict(error=repr(e)))
            return self._send(200, dict(backend=BACKEND, ms=round((time.perf_counter() - t) * 1000, 1), results=res))
        self._send(404, dict(error='not found'))


ThreadingHTTPServer(('127.0.0.1', A.port), H).serve_forever()
