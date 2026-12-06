"""Reader for Spotify's official 'Download your data' -> 'Account data' export.

Works with free accounts. Relevant files:
  YourLibrary.json  {"tracks": [{"artist", "album", "track", "uri"}], ...}
  Playlist1.json    {"playlists": [{"name", "description", "items": [{"track": {"trackName",
                     "artistName", "albumName", "trackUri"}, "addedDate", ...}]}]}
"""
from __future__ import annotations

import json
from datetime import datetime
from pathlib import Path

from ..models import Library, Playlist, Track


def _spotify_id(uri: str | None) -> str | None:
    if uri and uri.startswith("spotify:track:"):
        return uri.rsplit(":", 1)[1]
    return None


def _date(s: str | None) -> datetime | None:
    if not s:
        return None
    try:
        return datetime.fromisoformat(s.replace("Z", "+00:00"))
    except ValueError:
        return None


def read_spotify_export(folder: Path) -> Library:
    lib = Library()
    for f in sorted(folder.rglob("YourLibrary.json")):
        data = json.loads(f.read_text(encoding="utf-8"))
        for t in data.get("tracks", []):
            if not t.get("track"):
                continue
            lib.liked.append(Track(
                title=t["track"], artists=[t["artist"]] if t.get("artist") else [],
                album=t.get("album"), spotify_id=_spotify_id(t.get("uri")),
            ))

    for f in sorted(folder.rglob("Playlist*.json")):
        data = json.loads(f.read_text(encoding="utf-8"))
        for p in data.get("playlists", []):
            pl = Playlist(name=p.get("name") or "Untitled", description=p.get("description"))
            for item in p.get("items", []):
                t = item.get("track")
                if not t or not t.get("trackName"):
                    continue  # podcast episodes and local files are skipped
                pl.tracks.append(Track(
                    title=t["trackName"], artists=[t["artistName"]] if t.get("artistName") else [],
                    album=t.get("albumName"), spotify_id=_spotify_id(t.get("trackUri")),
                    added_at=_date(item.get("addedDate")),
                ))
            lib.playlists.append(pl)
    return lib
