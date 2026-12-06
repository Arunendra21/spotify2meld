"""Destination: a Meld (Metrolist-family) backup file.

A Meld backup is a zip holding `song.db` (Room SQLite, schema v41 at time of writing)
and `settings.preferences_pb`. We copy the user's own backup, add rows for liked songs
and local playlists, and write a new backup the user restores inside Meld.
Nothing is sent to YouTube Music: rows are written straight into Meld's local database,
exactly like songs liked while Meld is not logged in to YouTube.
We deliberately do NOT write Meld's `spotify_match` table: Meld's own "Sync liked songs"
un-likes any local song whose recorded Spotify match it could not re-resolve (it stops at
3000 likes), and songs without a match row are left alone.

Re-running is safe: songs are keyed by video id, playlists get a deterministic id derived
from the Spotify playlist, and an existing imported playlist is rewritten rather than duplicated.
"""
from __future__ import annotations

import hashlib
import shutil
import sqlite3
import tempfile
import time
import zipfile
from dataclasses import dataclass, field
from datetime import timezone
from pathlib import Path
from typing import Callable

from .models import Library, Match, Track

DB_NAME = "song.db"
ID_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
KNOWN_VERSION = 41
REQUIRED = {
    "song": {"id", "title", "duration", "thumbnailUrl", "albumId", "albumName", "explicit", "liked",
             "likedDate", "totalPlayTime", "inLibrary", "isVideo"},
    "artist": {"id", "name", "channelId", "lastUpdateTime"},
    "song_artist_map": {"songId", "artistId", "position"},
    "playlist": {"id", "name", "browseId", "createdAt", "lastUpdateTime", "isEditable"},
    "playlist_song_map": {"playlistId", "songId", "position"},
}


def local_id(prefix: str, seed: str) -> str:
    """Same shape as Meld's generateLocalId(): prefix + 8 letters, but deterministic."""
    h = hashlib.sha256(("spotify2meld:" + seed).encode()).digest()
    return prefix + "".join(ID_CHARS[b % len(ID_CHARS)] for b in h[:8])


@dataclass
class BuildReport:
    liked_added: int = 0
    liked_already: int = 0
    liked_unmatched: list[Track] = field(default_factory=list)
    playlists_created: int = 0
    playlists_updated: int = 0
    playlist_tracks: int = 0
    playlist_unmatched: dict[str, list[Track]] = field(default_factory=dict)
    songs_inserted: int = 0
    db_version: int = 0


def _check_schema(con: sqlite3.Connection) -> int:
    version = con.execute("PRAGMA user_version").fetchone()[0]
    for table, cols in REQUIRED.items():
        have = {r[1] for r in con.execute(f"PRAGMA table_info(`{table}`)")}
        if not have:
            raise SystemExit(f"Backup has no `{table}` table. Is this a Meld backup?")
        if cols - have:
            raise SystemExit(f"Meld's database layout changed ({table} lacks {sorted(cols - have)}); update spotify2meld.")
    if version != KNOWN_VERSION:
        print(f"  note: backup database version is {version} (tested with {KNOWN_VERSION}); columns check out, continuing.")
    return version


def _ms(dt) -> int:
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return int(dt.timestamp() * 1000)


class _Writer:
    def __init__(self, con: sqlite3.Connection, report: BuildReport):
        self.con, self.r = con, report
        self.now = int(time.time() * 1000)

    def ensure_song(self, m: Match) -> None:
        if self.con.execute("SELECT 1 FROM song WHERE id=?", (m.video_id,)).fetchone():
            return
        self.con.execute(
            "INSERT INTO song (id, title, duration, thumbnailUrl, albumId, albumName, explicit, liked, "
            "totalPlayTime, isVideo) VALUES (?,?,?,?,?,?,?,0,0,?)",
            (m.video_id, m.title, m.duration_s or -1, m.thumbnail, m.album_id, m.album, int(m.explicit), int(m.is_video)),
        )
        for pos, a in enumerate(m.artists):
            aid = a["id"] if a.get("id") and a["id"].startswith("UC") else local_id("LA", a["name"].lower())
            self.con.execute(
                "INSERT OR IGNORE INTO artist (id, name, channelId, lastUpdateTime) VALUES (?,?,?,?)",
                (aid, a["name"], aid if aid.startswith("UC") else None, self.now),
            )
            self.con.execute(
                "INSERT OR IGNORE INTO song_artist_map (songId, artistId, position) VALUES (?,?,?)",
                (m.video_id, aid, pos),
            )
        self.r.songs_inserted += 1

    def like(self, m: Match, liked_ms: int) -> bool:
        row = self.con.execute("SELECT liked FROM song WHERE id=?", (m.video_id,)).fetchone()
        if row and row[0]:
            return False
        self.con.execute(
            "UPDATE song SET liked=1, likedDate=?, inLibrary=COALESCE(inLibrary, ?) WHERE id=?",
            (liked_ms, liked_ms, m.video_id),
        )
        return True


def build(
    backup_in: Path,
    backup_out: Path,
    library: Library,
    resolve: Callable[[Track], Match | None],
    include_liked: bool = True,
    playlist_names: set[str] | None = None,
    newest_first: bool = True,
) -> BuildReport:
    report = BuildReport()
    if Path(backup_in).resolve() == Path(backup_out).resolve():
        raise SystemExit("Output must be a new file; your original backup is never modified.")

    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        with zipfile.ZipFile(backup_in) as z:
            names = z.namelist()
            if DB_NAME not in names:
                raise SystemExit(f"{backup_in} has no {DB_NAME}; make the backup from Meld's Backup & restore screen.")
            for n in (DB_NAME, DB_NAME + "-wal", DB_NAME + "-shm"):
                if n in names:
                    z.extract(n, tmp)

        con = sqlite3.connect(tmp / DB_NAME)
        con.execute("PRAGMA wal_checkpoint(TRUNCATE)")  # fold any WAL pages into song.db
        report.db_version = _check_schema(con)
        con.execute("PRAGMA foreign_keys=ON")
        w = _Writer(con, report)

        with con:  # one transaction: all or nothing
            if include_liked:
                n = len(library.liked)
                for i, t in enumerate(library.liked):
                    m = resolve(t)
                    if not m:
                        report.liked_unmatched.append(t)
                        continue
                    w.ensure_song(m)
                    if t.added_at:
                        ms = _ms(t.added_at)
                    else:  # keep Spotify's order: first item = most recently liked
                        ms = w.now - (i if newest_first else n - i) * 1000
                    if w.like(m, ms):
                        report.liked_added += 1
                    else:
                        report.liked_already += 1

            for pl in library.playlists:
                if playlist_names is not None and pl.name not in playlist_names:
                    continue
                pid = local_id("LP", pl.key)
                exists = con.execute("SELECT 1 FROM playlist WHERE id=?", (pid,)).fetchone()
                if exists:
                    con.execute("DELETE FROM playlist_song_map WHERE playlistId=?", (pid,))
                    con.execute("UPDATE playlist SET name=?, lastUpdateTime=? WHERE id=?", (pl.name, w.now, pid))
                    report.playlists_updated += 1
                else:
                    con.execute(
                        "INSERT INTO playlist (id, name, browseId, createdAt, lastUpdateTime, isEditable) "
                        "VALUES (?,?,NULL,?,?,1)", (pid, pl.name, w.now, w.now),
                    )
                    report.playlists_created += 1
                pos = 0
                for t in pl.tracks:
                    m = resolve(t)
                    if not m:
                        report.playlist_unmatched.setdefault(pl.name, []).append(t)
                        continue
                    w.ensure_song(m)
                    con.execute(
                        "INSERT INTO playlist_song_map (playlistId, songId, position) VALUES (?,?,?)",
                        (pid, m.video_id, pos),
                    )
                    pos += 1
                report.playlist_tracks += pos
                thumb = con.execute(
                    "SELECT s.thumbnailUrl FROM playlist_song_map m JOIN song s ON s.id=m.songId "
                    "WHERE m.playlistId=? ORDER BY m.position LIMIT 1", (pid,)).fetchone()
                if thumb and thumb[0]:
                    con.execute("UPDATE playlist SET thumbnailUrl=COALESCE(thumbnailUrl, ?) WHERE id=?", (thumb[0], pid))

        bad = con.execute("PRAGMA foreign_key_check").fetchall()
        ok = con.execute("PRAGMA integrity_check").fetchone()[0]
        con.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        con.close()
        if bad or ok != "ok":
            raise SystemExit(f"Database check failed ({ok}, {len(bad)} foreign-key problems); nothing written.")

        # New zip: every original entry except the database files, plus the updated song.db.
        part = Path(str(backup_out) + ".part")
        with zipfile.ZipFile(backup_in) as zin, zipfile.ZipFile(part, "w", zipfile.ZIP_DEFLATED) as zout:
            for item in zin.infolist():
                if item.filename in (DB_NAME, DB_NAME + "-wal", DB_NAME + "-shm"):
                    continue
                zout.writestr(item, zin.read(item.filename))
            zout.write(tmp / DB_NAME, DB_NAME)
        shutil.move(part, backup_out)
    return report
