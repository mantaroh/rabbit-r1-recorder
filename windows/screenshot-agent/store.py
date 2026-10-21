"""Durable outbox: captures are committed before OCR or any network request."""
from contextlib import contextmanager
import json
from pathlib import Path
import sqlite3
import time
import uuid


class Store:
    def __init__(self, directory):
        Path(directory).mkdir(parents=True, exist_ok=True)
        self.path = Path(directory) / "outbox.sqlite3"
        with self.connect() as db:
            db.executescript("""
                PRAGMA journal_mode=WAL;
                CREATE TABLE IF NOT EXISTS captures (
                    id TEXT PRIMARY KEY, taken_at TEXT NOT NULL, metadata TEXT NOT NULL,
                    png BLOB, jpeg BLOB, ocr_text TEXT,
                    attempts INTEGER NOT NULL DEFAULT 0, retry_at REAL NOT NULL DEFAULT 0,
                    error TEXT, created REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS captures_retry ON captures(retry_at, created);
            """)
            # Outboxes written before the caption copy existed are upgraded in
            # place; their rows are sent with the original only.
            columns = {row["name"] for row in db.execute("PRAGMA table_info(captures)")}
            if "caption_jpeg" not in columns:
                db.execute("ALTER TABLE captures ADD COLUMN caption_jpeg BLOB")
            # Meeting audio. Rows stay unconfirmed until the start popup is
            # answered yes or left alone; only confirmed rows are ever sent.
            db.executescript("""
                CREATE TABLE IF NOT EXISTS audio_segments (
                    id TEXT PRIMARY KEY, device_id TEXT NOT NULL, started_at TEXT NOT NULL,
                    ended_at TEXT NOT NULL, wav BLOB NOT NULL, rms TEXT NOT NULL,
                    confirmed INTEGER NOT NULL DEFAULT 0,
                    attempts INTEGER NOT NULL DEFAULT 0, retry_at REAL NOT NULL DEFAULT 0,
                    error TEXT, created REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS audio_retry ON audio_segments(confirmed, retry_at, created);
            """)
        # A recording nobody confirmed before the app stopped was never agreed to.
        self.discard_unconfirmed_audio()

    @contextmanager
    def connect(self):
        db = sqlite3.connect(self.path, timeout=15)
        db.row_factory = sqlite3.Row
        try:
            with db:
                yield db
        finally:
            db.close()

    def add(self, taken_at, metadata, png):
        # Never identify by image content: identical screens at different times
        # are distinct records. Retries reuse this persisted identifier.
        record_id = "pc_" + uuid.uuid4().hex
        with self.connect() as db:
            db.execute("INSERT INTO captures(id,taken_at,metadata,png,created) VALUES(?,?,?,?,?)",
                       (record_id, taken_at, json.dumps(metadata), png, time.time()))
        return record_id

    def next(self):
        with self.connect() as db:
            return db.execute("SELECT * FROM captures WHERE retry_at<=? ORDER BY created LIMIT 1",
                              (time.time(),)).fetchone()

    def prepared(self, record_id, text, jpeg, caption_jpeg=None):
        with self.connect() as db:
            db.execute("UPDATE captures SET ocr_text=?, jpeg=?, caption_jpeg=?, png=NULL WHERE id=?",
                       (text, jpeg, caption_jpeg, record_id))

    def get(self, record_id):
        with self.connect() as db:
            return db.execute("SELECT * FROM captures WHERE id=?", (record_id,)).fetchone()

    def acknowledge(self, record_id):
        with self.connect() as db:
            db.execute("DELETE FROM captures WHERE id=?", (record_id,))

    def failed(self, record_id, attempts, error):
        delay = min(3600, 5 * 2 ** min(attempts, 10))
        with self.connect() as db:
            db.execute("UPDATE captures SET attempts=attempts+1,retry_at=?,error=? WHERE id=?",
                       (time.time() + delay, error[:200], record_id))

    def stats(self):
        with self.connect() as db:
            row = db.execute("SELECT COUNT(*) AS pending, COALESCE(SUM(LENGTH(png)),0)+COALESCE(SUM(LENGTH(jpeg)),0)+COALESCE(SUM(LENGTH(caption_jpeg)),0) AS bytes, SUM(error IS NOT NULL) AS errors FROM captures").fetchone()
            audio = db.execute("SELECT COUNT(*) FROM audio_segments").fetchone()[0]
            return dict(row, audio_pending=audio)

    def retry_now(self):
        with self.connect() as db:
            db.execute("UPDATE captures SET retry_at=0")
            db.execute("UPDATE audio_segments SET retry_at=0")

    def add_audio(self, device_id, started_at, ended_at, wav, rms, confirmed):
        record_id = "pca_" + uuid.uuid4().hex
        with self.connect() as db:
            db.execute("INSERT INTO audio_segments(id,device_id,started_at,ended_at,wav,rms,confirmed,created) VALUES(?,?,?,?,?,?,?,?)",
                       (record_id, device_id, started_at, ended_at, wav, rms, int(confirmed), time.time()))
        return record_id

    def confirm_audio(self):
        with self.connect() as db:
            db.execute("UPDATE audio_segments SET confirmed=1 WHERE confirmed=0")

    def discard_unconfirmed_audio(self):
        with self.connect() as db:
            return db.execute("DELETE FROM audio_segments WHERE confirmed=0").rowcount

    def next_audio(self):
        with self.connect() as db:
            return db.execute("SELECT * FROM audio_segments WHERE confirmed=1 AND retry_at<=? ORDER BY created LIMIT 1",
                              (time.time(),)).fetchone()

    def acknowledge_audio(self, record_id):
        with self.connect() as db:
            db.execute("DELETE FROM audio_segments WHERE id=?", (record_id,))

    def failed_audio(self, record_id, attempts, error):
        delay = min(3600, 5 * 2 ** min(attempts, 10))
        with self.connect() as db:
            db.execute("UPDATE audio_segments SET attempts=attempts+1,retry_at=?,error=? WHERE id=?",
                       (time.time() + delay, error[:200], record_id))
