"""spotify2meld command line.

  python -m spotify2meld match  <spotify-export-folder-or-csv>   # find songs on YouTube Music
  (optional) edit work/review.csv                                 # fix uncertain matches
  python -m spotify2meld build --backup Meld.backup --out Meld-with-spotify.backup
"""
from __future__ import annotations

import argparse
import csv
import json
import re
import sys
from collections import Counter
from pathlib import Path

from .models import Library, Match, Track

REVIEW_FIELDS = ["key", "decision", "tier", "score", "spotify_title", "spotify_artist", "spotify_album", "used_in",
                 "option1", "option1_id", "option2", "option2_id", "option3", "option3_id"]
VIDEO_ID_RE = re.compile(r"(?:v=|youtu\.be/|^)([A-Za-z0-9_-]{11})(?:[&?#].*)?$")


def _usage(lib: Library) -> dict[str, list[str]]:
    used: dict[str, list[str]] = {}
    for t in lib.liked:
        used.setdefault(t.key, []).append("Liked Songs")
    for p in lib.playlists:
        for t in p.tracks:
            if p.name not in used.setdefault(t.key, []):
                used[t.key].append(p.name)
    return used


def _read_decisions(path: Path) -> dict[str, str]:
    if not path.exists():
        return {}
    with path.open(newline="", encoding="utf-8") as fh:
        return {r["key"]: r["decision"].strip() for r in csv.DictReader(fh) if r.get("decision", "").strip()}


def cmd_match(args) -> None:
    from .matcher import Matcher
    from .sources import load_source

    work = Path(args.work)
    work.mkdir(parents=True, exist_ok=True)
    lib = load_source(Path(args.source))
    (work / "library.json").write_text(json.dumps(lib.to_json(), indent=1, ensure_ascii=False), encoding="utf-8")
    tracks = lib.all_tracks()
    print(f"Found {len(lib.liked)} liked songs and {len(lib.playlists)} playlists "
          f"({sum(len(p.tracks) for p in lib.playlists)} playlist entries), {len(tracks)} unique songs.")

    m = Matcher(work / "matches.db", delay=args.delay)
    tiers: Counter = Counter()
    try:
        for i, (key, t) in enumerate(tracks.items(), 1):
            was_cached = m.cached(key) is not None
            res = m.match(t)
            tiers[res["tier"]] += 1
            if not was_cached or i % 50 == 0 or i == len(tracks):
                best = res["best"]
                shown = f'{best["title"]} - {", ".join(a["name"] for a in best["artists"])}' if best else "no result"
                print(f"[{i}/{len(tracks)}] {res['tier']:<8} {t.title} - {', '.join(t.artists)}  =>  {shown}")
    except KeyboardInterrupt:
        print("\nStopped. Progress is saved; run the same command again to continue.")
        sys.exit(130)

    _write_review(work, lib, m)
    auto = tiers["exact"] + tiers["high"]
    print(f"\nMatched automatically: {auto}/{len(tracks)}  (exact {tiers['exact']}, high {tiers['high']})")
    print(f"Needs your review:     {tiers['possible']}  (possible)")
    print(f"Not found:             {tiers['none']}")
    print(f"\nReview file: {work / 'review.csv'}  - optional, see README. Then run `build`.")


def _write_review(work: Path, lib: Library, m) -> None:
    path = work / "review.csv"
    old = _read_decisions(path)
    used = _usage(lib)
    rows = []
    for key, t in lib.all_tracks().items():
        res = m.cached(key)
        if not res or res["tier"] == "exact":
            continue
        row = {
            "key": key, "decision": old.get(key, ""), "tier": res["tier"],
            "score": res["best"]["score"] if res["best"] else "",
            "spotify_title": t.title, "spotify_artist": ", ".join(t.artists), "spotify_album": t.album or "",
            "used_in": " | ".join(used.get(key, [])),
        }
        for i, c in enumerate(res["candidates"][:3], 1):
            row[f"option{i}"] = f'{c["title"]} - {", ".join(a["name"] for a in c["artists"])}' \
                                f' [{c.get("album") or ("video" if c["is_video"] else "")}] ({c["score"]})'
            row[f"option{i}_id"] = c["video_id"]
        rows.append(row)
    order = {"possible": 0, "none": 1, "high": 2}
    rows.sort(key=lambda r: (order.get(r["tier"], 3), r["spotify_artist"].lower()))
    with path.open("w", newline="", encoding="utf-8") as fh:
        wr = csv.DictWriter(fh, fieldnames=REVIEW_FIELDS)
        wr.writeheader()
        wr.writerows(rows)


def make_resolver(work: Path, m, decisions: dict[str, str]):
    manual_cache: dict[str, Match | None] = {}

    def resolve(t: Track) -> Match | None:
        res = m.cached(t.key)
        if res is None:
            raise SystemExit(f"'{t.title}' has not been matched yet. Run `match` first.")
        d = decisions.get(t.key, "").lower()
        if d in ("n", "no", "skip", "x"):
            return None
        if d in ("1", "2", "3", "y", "yes"):
            idx = 0 if d in ("y", "yes") else int(d) - 1
            if idx < len(res["candidates"]):
                c = dict(res["candidates"][idx])
                c["tier"] = "manual"
                return Match(**c)
            return None
        if d:
            vid = VIDEO_ID_RE.search(decisions[t.key].strip())
            if not vid:
                print(f"  ! review.csv: could not read '{decisions[t.key]}' for {t.title}; skipping it")
                return None
            vid = vid.group(1)
            if vid not in manual_cache:
                manual_cache[vid] = m.song_by_id(vid)
            return manual_cache[vid]
        best = res["best"]
        return Match(**best) if best and best["tier"] in ("exact", "high") else None

    return resolve


def cmd_build(args) -> None:
    from .matcher import Matcher
    from .meld_backup import build

    work = Path(args.work)
    lib_path = work / "library.json"
    if not lib_path.exists():
        raise SystemExit("No library found. Run `match` first.")
    lib = Library.from_json(json.loads(lib_path.read_text(encoding="utf-8")))
    m = Matcher(work / "matches.db")
    resolve = make_resolver(work, m, _read_decisions(work / "review.csv"))

    out = Path(args.out)
    rep = build(Path(args.backup), out, lib, resolve, include_liked=not args.no_liked,
                playlist_names=set(args.playlist) if args.playlist else None,
                newest_first=not args.oldest_first)

    with (work / "not_transferred.csv").open("w", newline="", encoding="utf-8") as fh:
        wr = csv.writer(fh)
        wr.writerow(["where", "title", "artist", "album"])
        for t in rep.liked_unmatched:
            wr.writerow(["Liked Songs", t.title, ", ".join(t.artists), t.album or ""])
        for name, ts in rep.playlist_unmatched.items():
            for t in ts:
                wr.writerow([name, t.title, ", ".join(t.artists), t.album or ""])

    skipped_pl = sum(len(v) for v in rep.playlist_unmatched.values())
    print(f"Meld database version: {rep.db_version}")
    print(f"Liked songs: {rep.liked_added} added, {rep.liked_already} were already liked, "
          f"{len(rep.liked_unmatched)} not transferred")
    print(f"Playlists:   {rep.playlists_created} created, {rep.playlists_updated} refreshed, "
          f"{rep.playlist_tracks} tracks placed, {skipped_pl} not transferred")
    print(f"New songs added to Meld's database: {rep.songs_inserted}")
    print(f"\nWrote {out}\nList of songs not transferred: {work / 'not_transferred.csv'}")
    print("\nNext: copy the new file to your phone, then in Meld open Settings → Backup & restore → Restore.")


def main(argv=None) -> None:
    ap = argparse.ArgumentParser(prog="spotify2meld", description="Copy a Spotify library into the Meld Android app.")
    ap.add_argument("--work", default="work", help="folder for progress, review and reports (default: ./work)")
    sub = ap.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("match", help="read a Spotify export and find each song on YouTube Music")
    p.add_argument("source", help="folder from Spotify 'Download your data', or Exportify .csv file(s)")
    p.add_argument("--delay", type=float, default=0.35, help="seconds between searches (default 0.35)")
    p.set_defaults(func=cmd_match)

    b = sub.add_parser("build", help="write a new Meld backup containing your Spotify library")
    b.add_argument("--backup", required=True, help="a backup made in Meld (Settings → Backup & restore)")
    b.add_argument("--out", required=True, help="where to write the new backup")
    b.add_argument("--no-liked", action="store_true", help="skip liked songs")
    b.add_argument("--playlist", action="append", help="only this playlist (repeatable); default: all")
    b.add_argument("--oldest-first", action="store_true",
                   help="treat the export's liked-songs order as oldest first (default: newest first)")
    b.set_defaults(func=cmd_build)

    args = ap.parse_args(argv)
    args.func(args)
