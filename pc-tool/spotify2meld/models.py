"""Platform-neutral library model shared by every source and destination."""
from __future__ import annotations

import hashlib
from dataclasses import asdict, dataclass, field
from datetime import datetime


@dataclass
class Track:
    title: str
    artists: list[str]
    album: str | None = None
    duration_s: int | None = None
    isrc: str | None = None
    spotify_id: str | None = None  # bare id, not the spotify:track: URI
    added_at: datetime | None = None

    @property
    def key(self) -> str:
        """Stable identity used for caching matches and review decisions."""
        if self.spotify_id:
            return f"sp:{self.spotify_id}"
        raw = f"{self.title.lower().strip()}|{(self.artists[0] if self.artists else '').lower().strip()}"
        return "tx:" + hashlib.sha1(raw.encode()).hexdigest()[:16]

    def to_json(self) -> dict:
        d = asdict(self)
        d["added_at"] = self.added_at.isoformat() if self.added_at else None
        return d

    @classmethod
    def from_json(cls, d: dict) -> "Track":
        d = dict(d)
        d["added_at"] = datetime.fromisoformat(d["added_at"]) if d.get("added_at") else None
        return cls(**d)


@dataclass
class Playlist:
    name: str
    tracks: list[Track] = field(default_factory=list)
    description: str | None = None
    source_id: str | None = None  # e.g. Spotify playlist id when known

    @property
    def key(self) -> str:
        return self.source_id or ("name:" + self.name.strip().lower())


@dataclass
class Library:
    liked: list[Track] = field(default_factory=list)
    playlists: list[Playlist] = field(default_factory=list)

    def all_tracks(self) -> dict[str, Track]:
        out: dict[str, Track] = {}
        for t in self.liked:
            out.setdefault(t.key, t)
        for p in self.playlists:
            for t in p.tracks:
                out.setdefault(t.key, t)
        return out

    def to_json(self) -> dict:
        return {
            "liked": [t.to_json() for t in self.liked],
            "playlists": [
                {"name": p.name, "description": p.description, "source_id": p.source_id,
                 "tracks": [t.to_json() for t in p.tracks]}
                for p in self.playlists
            ],
        }

    @classmethod
    def from_json(cls, d: dict) -> "Library":
        return cls(
            liked=[Track.from_json(t) for t in d["liked"]],
            playlists=[
                Playlist(name=p["name"], description=p.get("description"), source_id=p.get("source_id"),
                         tracks=[Track.from_json(t) for t in p["tracks"]])
                for p in d["playlists"]
            ],
        )


@dataclass
class Match:
    """A chosen destination track (YouTube Music video id) for one source track."""
    video_id: str
    title: str
    artists: list[dict]  # [{"name":..., "id":...}]
    album: str | None
    album_id: str | None
    duration_s: int | None
    thumbnail: str | None
    explicit: bool
    is_video: bool
    score: float
    tier: str  # exact | high | possible | none | manual
