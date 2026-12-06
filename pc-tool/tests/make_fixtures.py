"""Build a fake Meld backup (from Meld's real schema v41) and a sample Spotify export."""
import json, sqlite3, sys, zipfile
from pathlib import Path

schema_json, out = Path(sys.argv[1]), Path(sys.argv[2])
out.mkdir(parents=True, exist_ok=True)
d = json.loads(schema_json.read_text())["database"]
db = out / "song.db"; db.unlink(missing_ok=True)
con = sqlite3.connect(db)
for e in d["entities"]:
    con.execute(e["createSql"].replace("${TABLE_NAME}", e["tableName"]))
    for i in e.get("indices", []):
        con.execute(i["createSql"].replace("${TABLE_NAME}", e["tableName"]))
for v in d.get("views", []):
    con.execute(v["createSql"].replace("${VIEW_NAME}", v["viewName"]))
for q in d["setupQueries"]:
    con.execute(q)
con.execute("PRAGMA user_version=41")
# a song the user already liked in Meld
con.execute("INSERT INTO song (id,title,duration,liked,likedDate,totalPlayTime) VALUES ('J7p4bzqLvCw','Blinding Lights',202,1,1700000000000,0)")
con.commit(); con.close()
with zipfile.ZipFile(out / "Meld_test.backup", "w") as z:
    z.write(db, "song.db"); z.writestr("settings.preferences_pb", b"\x00fake-settings")
db.unlink()

exp = out / "spotify_export"; exp.mkdir(exist_ok=True)
lib = {"tracks": [
    {"artist": "The Weeknd", "album": "After Hours", "track": "Blinding Lights", "uri": "spotify:track:0VjIjW4GlUZAMYd2vXMi3b"},
    {"artist": "Arijit Singh", "album": "Aashiqui 2", "track": "Tum Hi Ho", "uri": "spotify:track:56zZ48jdyY2oDXHVnwg5Di"},
    {"artist": "Queen", "album": "A Night At The Opera (2011 Remaster)", "track": "Bohemian Rhapsody - Remastered 2011", "uri": "spotify:track:7tFiyTwD0nx5a1eklYtX2J"},
    {"artist": "Ed Sheeran", "album": "÷ (Deluxe)", "track": "Shape of You", "uri": "spotify:track:7qiZfU4dY1lWllzX7mPBI3"},
    {"artist": "Daft Punk", "album": "Random Access Memories", "track": "Get Lucky (feat. Pharrell Williams and Nile Rodgers)", "uri": "spotify:track:69kOkLUCkxIZYexIgSG8rq"},
    {"artist": "Nobody Real Artist Xyz", "album": "Nope", "track": "Qwzxv Imaginary Song 4471", "uri": "spotify:track:000000000000000000000a"}]}
(exp / "YourLibrary.json").write_text(json.dumps(lib))
pl = {"playlists": [
    {"name": "Road Trip", "lastModifiedDate": "2026-01-01", "items": [
        {"track": {"trackName": "Kesariya", "artistName": "Pritam", "albumName": "Brahmastra", "trackUri": "spotify:track:6VBhH7CyP56BXjp8VsDFPZ"}, "episode": None, "localTrack": None, "addedDate": "2026-01-01"},
        {"track": {"trackName": "Hotel California - 2013 Remaster", "artistName": "Eagles", "albumName": "Hotel California (2013 Remaster)", "trackUri": "spotify:track:40riOy7x9W7GXjyGp4pjAv"}, "episode": None, "localTrack": None, "addedDate": "2026-01-02"},
        {"track": {"trackName": "Tum Hi Ho", "artistName": "Arijit Singh", "albumName": "Aashiqui 2", "trackUri": "spotify:track:56zZ48jdyY2oDXHVnwg5Di"}, "episode": None, "localTrack": None, "addedDate": "2026-01-03"},
        {"track": None, "episode": {"episodeName": "Some podcast"}, "localTrack": None, "addedDate": "2026-01-04"}]},
    {"name": "Unplugged", "items": [
        {"track": {"trackName": "Layla - Acoustic; Live at MTV Unplugged", "artistName": "Eric Clapton", "albumName": "Unplugged (Live)", "trackUri": "spotify:track:1MkBsTjM1pKdMDVfWGl5Sz"}, "addedDate": "2026-02-01"}]}]}
(exp / "Playlist1.json").write_text(json.dumps(pl))
print("fixtures in", out)
