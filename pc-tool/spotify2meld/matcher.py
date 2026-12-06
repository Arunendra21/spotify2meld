"""Cross-platform track matcher: Spotify track -> YouTube Music song (video id).

Search goes through ytmusicapi with no login (the same public search Meld uses).
Results are scored on title, artist, album and duration, with penalties for
version mismatches (live, remix, sped up, ...). Only exact/high-confidence
matches are used automatically; 'possible' matches go to review.csv.
Every result is cached in SQLite so an interrupted run resumes where it stopped.
"""
from __future__ import annotations

import json
import re
import sqlite3
import time
import unicodedata
from pathlib import Path

from rapidfuzz import fuzz

from .models import Match, Track

EXACT, HIGH, POSSIBLE = 0.92, 0.80, 0.60
AUTO_TIERS = ("exact", "high", "manual")

# Words that mean "a different recording" when only one side has them.
HARD_MARKERS = [
    "live", "remix", "acoustic", "instrumental", "karaoke", "cover", "sped up", "speed up",
    "slowed", "reverb", "nightcore", "8d", "demo", "unplugged", "lofi", "lo-fi", "mashup",
    "extended", "reprise", "orchestral", "piano version", "bass boosted", "tribute",
]
# Parenthetical noise that does not change the recording.
SOFT_PATTERNS = [
    r"\bremaster(ed)?( \d{4})?( version)?\b", r"\b\d{4} remaster(ed)?\b", r"\bradio edit\b",
    r"\bfrom [^)\]]*\b", r"\boriginal (motion picture )?soundtrack\b", r"\bofficial (audio|video)\b",
    r"\bexplicit\b", r"\bclean\b", r"\bmono\b", r"\bstereo\b", r"\bsingle version\b", r"\balbum version\b",
]
FEAT_RE = re.compile(r"[\(\[]?\b(feat\.?|ft\.?|featuring|with)\b[^)\]]*[\)\]]?", re.I)


def _ascii(s: str) -> str:
    return unicodedata.normalize("NFKD", s).encode("ascii", "ignore").decode() or s


def markers(s: str) -> set[str]:
    low = s.lower()
    return {m for m in HARD_MARKERS if re.search(rf"\b{re.escape(m)}\b", low)}


def norm_title(s: str) -> str:
    s = s.lower()
    s = FEAT_RE.sub(" ", s)
    for p in SOFT_PATTERNS:
        s = re.sub(p, " ", s)
    s = re.sub(r"\s-\s.*$", " ", s)  # "Song - 2011 Remaster" style suffixes
    s = _ascii(s)
    s = re.sub(r"[^\w\s]", " ", s)
    return re.sub(r"\s+", " ", s).strip()


def norm_name(s: str) -> str:
    s = _ascii(s.lower())
    s = re.sub(r"^the\s+", "", s)
    s = re.sub(r"[^\w\s]", " ", s)
    return re.sub(r"\s+", " ", s).strip()


def artist_similarity(src: list[str], cand: list[str]) -> float:
    """1.0 when a candidate artist is the same name as a source artist. Exports sometimes join
    several artists into one string ("A, B & C"), so a candidate artist whose every word appears
    in that string also counts. A longer name that merely starts with the real one
    ("Eagles Experience" vs "Eagles") does not."""
    s_norm = [norm_name(a) for a in src if a]
    c_norm = [norm_name(a) for a in cand if a]
    if not s_norm or not c_norm:
        return 0.0
    best = max(_sim(a, b) for a in s_norm for b in c_norm)
    pieces = {norm_name(p) for a in src for p in re.split(r",|&| and | x |;|/", a, flags=re.I) if p.strip()}
    if any(c in pieces for c in c_norm):
        best = 1.0
    return best


def query_title(title: str) -> str:
    """Title as a search query: drop '- 2011 Remaster' style suffixes and soft parentheticals."""
    t = re.sub(r"\s-\s(.*)$", lambda m: "" if any(re.search(p, m.group(1).lower()) for p in SOFT_PATTERNS) else " " + m.group(1), title)
    t = re.sub(r"[\(\[]([^)\]]*)[\)\]]", lambda m: "" if any(re.search(p, m.group(1).lower()) for p in SOFT_PATTERNS) else m.group(0), t)
    return re.sub(r"\s+", " ", t).strip()


def _sim(a: str, b: str) -> float:
    if not a or not b:
        return 0.0
    if a == b:
        return 1.0
    return max(fuzz.ratio(a, b), fuzz.token_sort_ratio(a, b) * 0.97) / 100


def score(track: Track, cand: dict) -> float:
    ct = cand.get("title") or ""
    title_sim = _sim(norm_title(track.title), norm_title(ct))

    artist_sim = artist_similarity(track.artists, [a["name"] for a in (cand.get("artists") or []) if a.get("name")])

    album = (cand.get("album") or {}).get("name") if isinstance(cand.get("album"), dict) else None
    if track.album and album:
        album_sim = _sim(norm_title(track.album), norm_title(album))
        s = 0.55 * title_sim + 0.35 * artist_sim + 0.10 * album_sim
    else:
        s = (0.55 * title_sim + 0.35 * artist_sim) / 0.90

    # Version mismatch: e.g. source is studio, candidate is "Live" or "Sped Up".
    sm, cm = markers(track.title + " " + (track.album or "")), markers(ct + " " + (album or ""))
    extra, missing = cm - sm, markers(track.title) - cm
    s -= min(0.45, 0.30 * len(extra)) + min(0.30, 0.20 * len(missing))

    d = cand.get("duration_seconds")
    if track.duration_s and d:
        diff = abs(track.duration_s - d)
        if diff <= 2:
            s += 0.05
        elif diff > 30:
            s -= 0.5
        elif diff > 7:
            s -= 0.25
    if artist_sim < 0.75:
        s = min(s, 0.59)  # never auto-accept a different artist, however similar the title
    if cand.get("resultType") == "video":
        s -= 0.03  # prefer audio tracks over music videos
    return max(0.0, min(1.0, s))


def tier(s: float) -> str:
    if s >= EXACT:
        return "exact"
    if s >= HIGH:
        return "high"
    if s >= POSSIBLE:
        return "possible"
    return "none"


def to_match(cand: dict, s: float, t: str) -> Match:
    album = cand.get("album") if isinstance(cand.get("album"), dict) else None
    thumbs = cand.get("thumbnails") or []
    thumb = thumbs[-1]["url"] if thumbs else None
    if thumb:
        thumb = re.sub(r"=w\d+-h\d+", "=w544-h544", thumb)
    return Match(
        video_id=cand["videoId"], title=cand.get("title") or "",
        artists=[{"name": a.get("name"), "id": a.get("id")} for a in (cand.get("artists") or []) if a.get("name")],
        album=album.get("name") if album else None, album_id=album.get("id") if album else None,
        duration_s=cand.get("duration_seconds"), thumbnail=thumb,
        explicit=bool(cand.get("isExplicit")), is_video=cand.get("resultType") == "video",
        score=round(s, 3), tier=t,
    )


class Matcher:
    def __init__(self, cache_path: Path, delay: float = 0.35):
        from ytmusicapi import YTMusic  # imported lazily so tests can run offline

        self.yt = YTMusic()
        self.delay = delay
        self.db = sqlite3.connect(cache_path)
        self.db.execute(
            "CREATE TABLE IF NOT EXISTS matches (key TEXT PRIMARY KEY, query TEXT, best TEXT, "
            "candidates TEXT, tier TEXT, updated REAL)"
        )
        self.db.commit()

    def cached(self, key: str) -> dict | None:
        row = self.db.execute("SELECT best, candidates, tier FROM matches WHERE key=?", (key,)).fetchone()
        if not row:
            return None
        return {"best": json.loads(row[0]) if row[0] else None, "candidates": json.loads(row[1]), "tier": row[2]}

    def _search(self, query: str, flt: str) -> list[dict]:
        for attempt in range(4):
            try:
                time.sleep(self.delay)
                return [r for r in self.yt.search(query, filter=flt, limit=8) if r.get("videoId")]
            except Exception as e:  # network hiccup or throttling: back off and retry
                wait = 2 ** attempt * 2
                print(f"    search failed ({e.__class__.__name__}); retrying in {wait}s")
                time.sleep(wait)
        return []

    def match(self, track: Track) -> dict:
        hit = self.cached(track.key)
        if hit is not None:
            return hit
        artist = track.artists[0] if track.artists else ""
        query = f"{query_title(track.title)} {artist}".strip()
        scored = [(score(track, c), c) for c in self._search(query, "songs")]
        if not scored or max(s for s, _ in scored) < HIGH:
            scored += [(score(track, c), c) for c in self._search(query, "videos")]
        scored.sort(key=lambda x: x[0], reverse=True)
        cands = [to_match(c, s, tier(s)).__dict__ for s, c in scored[:3]]
        best = cands[0] if cands else None
        result = {"best": best, "candidates": cands, "tier": best["tier"] if best else "none"}
        self.db.execute(
            "INSERT OR REPLACE INTO matches VALUES (?,?,?,?,?,?)",
            (track.key, query, json.dumps(best) if best else None, json.dumps(cands), result["tier"], time.time()),
        )
        self.db.commit()
        return result

    def song_by_id(self, video_id: str) -> Match | None:
        """Metadata for a video id the user typed into review.csv."""
        try:
            d = self.yt.get_song(video_id)["videoDetails"]
        except Exception:
            return None
        return Match(
            video_id=video_id, title=d.get("title", ""),
            artists=[{"name": d.get("author", ""), "id": d.get("channelId")}],
            album=None, album_id=None, duration_s=int(d.get("lengthSeconds") or 0) or None,
            thumbnail=(d.get("thumbnail", {}).get("thumbnails") or [{}])[-1].get("url"),
            explicit=False, is_video=d.get("musicVideoType") != "MUSIC_VIDEO_TYPE_ATV",
            score=1.0, tier="manual",
        )
