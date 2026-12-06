"""Reader for CSV files exported by Exportify (https://exportify.app / exportify.net).

Exportify CSVs carry duration and ISRC, which makes matching more accurate.
A file whose name contains "liked" becomes Liked Songs; every other file becomes a playlist
named after the file. Also accepts any CSV that has at least title + artist columns.
"""
from __future__ import annotations

import csv
from datetime import datetime
from pathlib import Path

from ..models import Library, Playlist, Track

TITLE_COLS = ("Track Name", "track name", "Title", "title", "Song", "song")
ARTIST_COLS = ("Artist Name(s)", "Artist Name", "artist name(s)", "Artist", "artist", "Artists")
ALBUM_COLS = ("Album Name", "album name", "Album", "album")
URI_COLS = ("Track URI", "track uri", "URI", "Spotify URI")
DUR_COLS = ("Duration (ms)", "duration_ms", "Track Duration (ms)")
ISRC_COLS = ("ISRC", "isrc")
ADDED_COLS = ("Added At", "added at", "Date Added")


def _get(row: dict, cols) -> str | None:
    for c in cols:
        v = row.get(c)
        if v not in (None, ""):
            return v.strip()
    return None


def _artists(raw: str | None) -> list[str]:
    if not raw:
        return []
    # Exportify joins multiple artists with "," ; some tools use ";"
    sep = ";" if ";" in raw else ","
    return [a.strip() for a in raw.split(sep) if a.strip()]


def _read_csv(f: Path) -> list[Track]:
    tracks = []
    with f.open(newline="", encoding="utf-8-sig") as fh:
        for row in csv.DictReader(fh):
            title = _get(row, TITLE_COLS)
            if not title:
                continue
            uri = _get(row, URI_COLS)
            dur = _get(row, DUR_COLS)
            added = _get(row, ADDED_COLS)
            try:
                added_dt = datetime.fromisoformat(added.replace("Z", "+00:00")) if added else None
            except ValueError:
                added_dt = None
            tracks.append(Track(
                title=title,
                artists=_artists(_get(row, ARTIST_COLS)),
                album=_get(row, ALBUM_COLS),
                duration_s=round(int(dur) / 1000) if dur and dur.isdigit() else None,
                isrc=_get(row, ISRC_COLS),
                spotify_id=uri.rsplit(":", 1)[1] if uri and uri.startswith("spotify:track:") else None,
                added_at=added_dt,
            ))
    return tracks


def read_exportify(path: Path) -> Library:
    lib = Library()
    files = [path] if path.is_file() else sorted(path.rglob("*.csv"))
    for f in files:
        tracks = _read_csv(f)
        if "liked" in f.stem.lower():
            lib.liked.extend(tracks)
        else:
            lib.playlists.append(Playlist(name=f.stem.replace("_", " ").strip(), tracks=tracks))
    return lib
