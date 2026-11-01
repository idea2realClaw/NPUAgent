"""Build a single-PDF hybrid RAG index using the shared bge-small-zh encoder (QNN HTP/NPU).

The PDF text should first be extracted as UTF-8 (e.g. pdftotext -layout -enc UTF-8 input.pdf output.txt).
Example:
  python rag/build_pdf_rag.py --text C:/Temp/book.txt --out data/Biographies --title '竺可桢传' --source-pdf C:/path/book.pdf
Creates <out>/Biographies.db, embeddings.npy, source.txt, and metadata.json.
"""
import argparse
import json
import os
import re
import sqlite3
import sys
import time

import numpy as np

sys.stdout.reconfigure(encoding='utf-8', errors='replace')
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from encoder import Encoder
from ftsutil import build_fts

CHUNK_CHARS = 360
OVERLAP_CHARS = 60
CJK = r'\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff'
CJK_GAP = re.compile(rf'(?<=[{CJK}])\s+(?=[{CJK}])')
PAGE_NUMBER = re.compile(r'^\s*(?:\d{1,4}|[ivxlcdm]{1,8})\s*$', re.I)
SENTENCE_END = '。！？；!?;'


def clean_page(page):
    lines = [line.strip() for line in page.splitlines()]
    while lines and not lines[0]:
        lines.pop(0)
    while lines and not lines[-1]:
        lines.pop()
    if lines and PAGE_NUMBER.fullmatch(lines[0]):
        lines.pop(0)
    if lines and PAGE_NUMBER.fullmatch(lines[-1]):
        lines.pop()

    paragraphs, buf = [], []
    for line in lines:
        if not line:
            if buf:
                paragraphs.append(' '.join(buf))
                buf = []
            continue
        # Join PDF line wraps; restore spaces only where Latin/digit words need them.
        buf.append(re.sub(r'[ \t]+', ' ', line))
    if buf:
        paragraphs.append(' '.join(buf))
    text = '\n'.join(paragraphs)
    text = CJK_GAP.sub('', text)
    text = re.sub(r'[ \t]+', ' ', text)
    return text.strip()


def split_page(text):
    if not text:
        return []
    out = []
    start = 0
    while start < len(text):
        end = min(start + CHUNK_CHARS, len(text))
        if end < len(text):
            # Prefer a sentence/paragraph boundary in the latter half of the chunk.
            low = start + CHUNK_CHARS // 2
            cuts = [text.rfind(mark, low, end) for mark in SENTENCE_END + '\n']
            cut = max(cuts)
            if cut >= low:
                end = cut + 1
        piece = text[start:end].strip()
        if piece:
            out.append(piece)
        if end >= len(text):
            break
        start = max(start + 1, end - OVERLAP_CHARS)
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--text', required=True, help='UTF-8 text extracted from the PDF')
    ap.add_argument('--out', required=True, help='output directory, e.g. data/Biographies')
    ap.add_argument('--title', default='PDF', help='book/title shown in search results')
    ap.add_argument('--source-pdf', default='', help='original PDF path (metadata only)')
    ap.add_argument('--batch', type=int, default=8)
    a = ap.parse_args()
    if a.batch != 8:
        ap.error('the available NPU context binaries use batch size 8; --batch must be 8')

    outdir = os.path.abspath(a.out)
    os.makedirs(outdir, exist_ok=True)
    with open(a.text, 'r', encoding='utf-8-sig') as f:
        raw = f.read()
    # Preserve physical PDF page numbers (blank pages must not shift later citations).
    pages = raw.split('\f')
    rows = []
    nonempty_pages = 0
    for page_no, page in enumerate(pages, 1):
        text = clean_page(page)
        if not text:
            continue
        nonempty_pages += 1
        for piece in split_page(text):
            rows.append((a.title, f'p.{page_no}', piece))
    if not rows:
        raise RuntimeError('No text chunks were extracted; check the PDF-to-text output.')
    print(f'Extracted {len(rows)} chunks from {nonempty_pages} non-empty pages ({sum(len(r[2]) for r in rows):,} chars).', flush=True)

    db_path = os.path.join(outdir, 'Biographies.db')
    if os.path.exists(db_path):
        os.remove(db_path)
    con = sqlite3.connect(db_path)
    con.executescript('''
        CREATE TABLE books(name TEXT PRIMARY KEY, chars INT, chunks INT);
        CREATE TABLE chunks(id INTEGER PRIMARY KEY, book TEXT, section TEXT, text TEXT);
        CREATE INDEX idx_chunks_book ON chunks(book);
    ''')
    con.execute('INSERT INTO books VALUES (?,?,?)', (a.title, sum(len(r[2]) for r in rows), len(rows)))
    con.executemany('INSERT INTO chunks(book,section,text) VALUES (?,?,?)', rows)
    con.commit()
    build_fts(con, con.execute('SELECT id, text FROM chunks').fetchall())

    # Use the same compiled bge-small-zh-v1.5 FP16 QNN HTP encoder as the 24-histories RAG.
    enc = Encoder('npu')
    try:
        order = np.argsort([-len(row[2]) for row in rows])
        emb = np.zeros((len(rows), 512), dtype=np.float16)
        t0 = time.time()
        for st in range(0, len(order), a.batch):
            idx = order[st:st + a.batch]
            vectors = enc.encode([rows[int(i)][2] for i in idx], max_len=512)
            emb[idx] = vectors.astype(np.float16)
            done = min(st + a.batch, len(order))
            if st == 0 or done == len(order) or done % 200 < a.batch:
                elapsed = time.time() - t0
                rate = done / max(elapsed, 0.001)
                eta = (len(order) - done) / max(rate, 0.001)
                print(f'NPU HTP embeddings {done}/{len(order)} ({rate:.1f} chunks/s, ETA {eta:.0f}s)', flush=True)
        np.save(os.path.join(outdir, 'embeddings.npy'), emb)
    finally:
        enc.close()
        con.close()

    source_copy = os.path.join(outdir, 'source.txt')
    with open(source_copy, 'w', encoding='utf-8', newline='\n') as f:
        f.write(raw)
    metadata = {
        'title': a.title,
        'source_pdf': a.source_pdf,
        'pages_extracted': nonempty_pages,
        'chunks': len(rows),
        'chunk_chars': CHUNK_CHARS,
        'overlap_chars': OVERLAP_CHARS,
        'embedding_model': 'BAAI/bge-small-zh-v1.5',
        'embedding_backend': 'QNN HTP (NPU), FP16 context binaries',
        'embedding_shape': list(emb.shape),
        'embedding_dtype': 'float16',
        'keyword_index': 'character-level contentless FTS5 (cfts)',
    }
    with open(os.path.join(outdir, 'metadata.json'), 'w', encoding='utf-8') as f:
        json.dump(metadata, f, ensure_ascii=False, indent=2)
    print(f'RAG ready: {db_path}; embeddings={emb.shape}, float16', flush=True)


if __name__ == '__main__':
    main()
