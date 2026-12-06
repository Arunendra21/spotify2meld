"""Source readers. Each one turns some export of a user's library into a models.Library."""
from pathlib import Path

from ..models import Library
from .exportify import read_exportify
from .spotify_export import read_spotify_export


def load_source(path: Path) -> Library:
    """Detect the export type inside `path` (a folder or a single file) and read it."""
    path = Path(path)
    files = [path] if path.is_file() else list(path.rglob("*"))
    if any(f.name == "YourLibrary.json" or f.name.startswith("Playlist") and f.suffix == ".json" for f in files):
        return read_spotify_export(path if path.is_dir() else path.parent)
    if any(f.suffix.lower() == ".csv" for f in files):
        return read_exportify(path)
    raise SystemExit(
        f"Could not find a Spotify export in {path}.\n"
        "Expected YourLibrary.json / Playlist1.json (Spotify 'Download your data') "
        "or .csv files from Exportify."
    )
