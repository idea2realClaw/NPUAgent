"""Shared full-text helpers: character-level contentless FTS5 for classical Chinese.

Every CJK/alnum character becomes its own token (everything else -> 'x'), so any term of >=1 chars is a PHRASE
query ("钱 俶"). One small index replaces the old trigram FTS (needs a content copy, >=3 chars only) + bigram table.
"""
import sqlite3


def split_chars(s):
    return ' '.join(c if ('\u4e00' <= c <= '\u9fff' or c.isalnum()) else 'x' for c in s if not c.isspace())


def phrase(term):
    return '"' + split_chars(term).replace('"', '') + '"'


def build_fts(con, rows):
    """rows: iterable of (id, text). Creates contentless table `cfts` (rowid == chunks.id)."""
    con.execute('DROP TABLE IF EXISTS cfts')
    con.execute("CREATE VIRTUAL TABLE cfts USING fts5(t, content='', tokenize='unicode61')")
    con.executemany('INSERT INTO cfts(rowid,t) VALUES (?,?)', ((i, split_chars(t)) for i, t in rows))
    con.execute("INSERT INTO cfts(cfts) VALUES('optimize')")
    con.commit()
