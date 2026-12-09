"""Store only explicitly received items. Public identifiers never refer to file paths."""

import hashlib
import re
import sqlite3
import time
from contextlib import contextmanager
from pathlib import Path

from pydantic import BaseModel, ConfigDict, Field

MAX_BYTES = 16 * 1024 * 1024
MAX_IMAGE_BYTES = 5 * 1024 * 1024
ID = re.compile(r"[0-9a-f]{64}")
INLINE_IMAGES = {"image/jpeg", "image/png", "image/webp", "image/gif"}
OTHER_MEDIA = {
    "image/heic", "video/mp4", "video/quicktime", "audio/ogg", "audio/opus",
    "audio/wav", "audio/mpeg", "audio/aac", "audio/mp4",
}
COLUMNS = "id, mime_type, length(data) AS size, added_ms, source_ms"


class PhoneStatus(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    connected: bool
    battery: int | None = Field(ge=0, le=100)
    automatic: bool
    syncing: bool
    local_count: int = Field(ge=0)


class Catalogue:
    def __init__(self, path: Path):
        self.path = path
        path.parent.mkdir(parents=True, exist_ok=True)
        with self.connect() as db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS media (
                    id TEXT PRIMARY KEY, mime_type TEXT NOT NULL, data BLOB NOT NULL,
                    added_ms INTEGER NOT NULL, source_ms INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS media_time ON media(source_ms DESC, id DESC);
                CREATE TABLE IF NOT EXISTS phone (
                    id INTEGER PRIMARY KEY CHECK(id=1), snapshot TEXT NOT NULL,
                    received_ms INTEGER NOT NULL
                );
            """)

    @contextmanager
    def connect(self):
        db = sqlite3.connect(self.path, timeout=5)
        db.row_factory = sqlite3.Row
        try:
            with db:
                yield db
        finally:
            db.close()

    def ingest(self, data: bytes, mime: str, source_ms: int):
        if not data or len(data) > MAX_BYTES or mime not in INLINE_IMAGES | OTHER_MEDIA:
            raise ValueError("unsupported_media")
        signatures = {
            "image/jpeg": data.startswith(b"\xff\xd8\xff"),
            "image/png": data.startswith(b"\x89PNG\r\n\x1a\n"),
            "image/webp": data[:4] == b"RIFF" and data[8:12] == b"WEBP",
            "image/gif": data[:6] in (b"GIF87a", b"GIF89a"),
        }
        if mime in INLINE_IMAGES and (not signatures[mime] or len(data) > MAX_IMAGE_BYTES):
            raise ValueError("unsupported_image")
        digest = hashlib.sha256(data).hexdigest()
        now = time.time_ns() // 1_000_000
        with self.connect() as db:
            db.execute("INSERT OR IGNORE INTO media VALUES (?, ?, ?, ?, ?)",
                       (digest, mime, data, now, source_ms))
            return dict(db.execute(f"SELECT {COLUMNS} FROM media WHERE id = ?", (digest,)).fetchone())

    def list(self, limit: int, kind: str | None, before: str | None):
        filters, params = [], []
        if kind is not None:
            filters.append("mime_type LIKE ?")
            params.append(kind + "/%")
        if before is not None:
            if not ID.fullmatch(before):
                raise ValueError("unknown_cursor")
            filters.append("(source_ms, id) < (SELECT source_ms, id FROM media WHERE id = ?)")
            params.append(before)
        where = " WHERE " + " AND ".join(filters) if filters else ""
        with self.connect() as db:
            if before is not None and not db.execute("SELECT id FROM media WHERE id = ?", (before,)).fetchone():
                raise ValueError("unknown_cursor")
            rows = db.execute(f"SELECT {COLUMNS} FROM media{where} ORDER BY source_ms DESC, id DESC LIMIT ?",
                              (*params, limit + 1)).fetchall()
        return [dict(row) for row in rows[:limit]], rows[limit - 1]["id"] if len(rows) > limit else None

    def get(self, media_id: str | None = None):
        with self.connect() as db:
            if media_id is None:
                return db.execute(
                    "SELECT * FROM media WHERE mime_type LIKE 'image/%' "
                    "ORDER BY source_ms DESC, id DESC LIMIT 1"
                ).fetchone()
            if not ID.fullmatch(media_id):
                return None
            return db.execute("SELECT * FROM media WHERE id = ?", (media_id,)).fetchone()

    def write_status(self, status: PhoneStatus):
        with self.connect() as db:
            db.execute("INSERT OR REPLACE INTO phone VALUES (1, ?, ?)",
                       (status.model_dump_json(), time.time_ns() // 1_000_000))

    def status(self):
        with self.connect() as db:
            row = db.execute("SELECT snapshot, received_ms FROM phone WHERE id = 1").fetchone()
        if row is None:
            return {}, None
        return PhoneStatus.model_validate_json(row["snapshot"]).model_dump(), row["received_ms"]
