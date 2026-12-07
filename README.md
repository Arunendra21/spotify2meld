# spotify2meld

Move your Spotify library into [Meld](https://github.com/FrancescoGrazioso/Meld), the open source Android music player, so your liked songs and playlists live inside Meld itself.

I switched to Meld and got tired of rebuilding my playlists by hand, one search at a time. This app does the boring part. You log in, pick what you want to bring over, and a few minutes later Meld has your liked songs and every playlist with the same name and the same song order as on Spotify.

Nothing is posted to YouTube Music and nothing on your Spotify account is changed. Your Spotify library is only read.

## What it copies

| From Spotify | Ends up in Meld as |
|---|---|
| Liked Songs | Meld liked songs (same order, newest first) |
| Your playlists | Meld local playlists with the same names and order |
| Playlists you follow | Meld local playlists (copies, they will not auto update) |
| Podcasts and local files | Skipped |

Works with free and Premium Spotify accounts.

## How it works

1. **Read.** The app reads your Spotify library through the same web player API that Spotify's own website uses. You log in on Spotify's real login page inside the app, or the app reuses the Spotify login you already have inside Meld.
2. **Match.** Every song is searched on YouTube Music (public search, no Google account needed) and the results are scored. The score looks at title, artists, album and duration, and it punishes version differences like live, remix, sped up, slowed, acoustic or karaoke. A different artist is never accepted automatically, so you will not end up with a tribute band covering your favourite song.
3. **Write.** The app takes a backup file you made in Meld, adds your songs and playlists to it, and saves a new backup in Downloads. You restore that file in Meld and you are done.

Meld does not let other apps write into it directly (Android keeps every app's data private), which is why the last step goes through Meld's own Backup and Restore screen.

## Install

1. Download `Spotify2Meld.apk` from the [Releases](../../releases) page.
2. Open it on your phone. Android will ask you to allow installs from your browser or file manager. Allow it once.
3. Requires Android 8.0 or newer.

## Using it

### 1. Make a Meld backup
In Meld open **Settings > Backup & restore > Backup** and save the file anywhere.

In spotify2meld tap **Choose Meld backup file** and pick it. Everything already in Meld is kept.

If Meld is logged in to Spotify (Settings > Integrations > Spotify), the app finds that login inside the backup and uses it. You can skip step 2.

If your Meld library is completely empty you can tick **My Meld library is empty, start fresh** instead of choosing a backup.

### 2. Log in to Spotify (only if Meld is not logged in)
Tap **Log in to Spotify** and log in on Spotify's page. The app never sees your password. If the page shows "Oops, something went wrong", tap **Try the computer version of the page** at the top and log in again.

### 3. Choose what to copy
After login the app shows how many liked songs and playlists it found. Untick Liked Songs or open **Choose playlists** if you only want some of them.

### 4. Start the transfer
Tap **Start transfer**. You can leave the app, open other apps or lock the phone. A notification shows the progress and has a Stop button.

- A library of a thousand songs usually takes a few minutes.
- If you stop it or lose internet, tap Start transfer again later. Songs that were already matched are remembered, so it continues where it stopped.

### 5. Check the uncertain songs
Some songs have no clear match (rare remixes, regional releases, songs that are not on YouTube Music). The app lists them with its best guess. Tick the ones that are right and tap Continue. Anything you leave unticked is skipped instead of being replaced by a wrong song.

### 6. Restore in Meld
The new backup is saved as `Downloads/Meld-with-Spotify-<date>.backup`. In Meld open **Settings > Backup & restore > Restore** and pick it. Meld restarts with your songs.

Do not use Meld between making the backup in step 1 and restoring in step 6. Restoring replaces Meld's library with the copy inside the backup, so anything you change in between is lost.

### Running it again
You can run the whole thing again whenever your Spotify library changes. Songs are never duplicated and each playlist is updated in place, because every copied playlist keeps a fixed id based on its Spotify playlist.

## Things to know

- **Stay logged out of YouTube Music inside Meld** if you do not want your likes to show up there. When Meld is logged in to YouTube Music, liking a song in Meld also likes it on YouTube Music, and Meld's YouTube sync removes local likes that are not in your YouTube Music likes.
- **Meld's own "Sync liked songs" for Spotify** can stay on. It only adds likes, and this app does not write Meld's Spotify match table, so Meld will not unlike anything that was copied here.
- **Battery savers.** Some phones (Xiaomi, Redmi, POCO, Oppo, Vivo, Realme, OnePlus) close background apps aggressively. If the notification disappears halfway, set the app's battery usage to "No restrictions" and, on Xiaomi, turn on Autostart.
- **Missing songs.** After a transfer, tap **Show songs that were not copied** to see exactly what was skipped and in which playlist.

## Troubleshooting

| Problem | What to do |
|---|---|
| "Oops, something went wrong" on the Spotify login page | Tap "Try the computer version of the page", or log in to Spotify inside Meld and pick a fresh Meld backup instead |
| "Spotify changed its web player" | Log in again. The app picks up the new version of Spotify's web player during login |
| Playlists missing in Meld | Make sure you restored the new `Meld-with-Spotify` file, not the original backup |
| "That file is not a Meld backup" | Make the backup from Meld's Backup & restore screen, not from Android's system backup |
| "Meld's database layout changed" | Meld changed its storage format in an update. Open an issue and include your Meld version |
| Transfer stops when the screen is off | See the battery saver note above |

## PC version

There is also a small command line version in [`pc-tool/`](pc-tool) for people who prefer doing it on a computer. It reads the official Spotify data export (Account privacy > Download your data) or CSV files from Exportify, so you do not have to log in anywhere.

```bash
cd pc-tool
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt

# 1. find every song on YouTube Music (can be stopped and resumed)
.venv/bin/python -m spotify2meld match "path/to/Spotify Account Data"

# 2. optional: fix uncertain matches in work/review.csv

# 3. write a new Meld backup
.venv/bin/python -m spotify2meld build --backup Meld.backup --out Meld-with-spotify.backup
```

In `work/review.csv` you can set the `decision` column for each uncertain song: `1`, `2` or `3` picks that option, `n` skips the song, and a YouTube Music link or video id uses exactly that song.

## Building from source

You need JDK 17 and the Android SDK (platform 35).

```bash
git clone https://github.com/Arunendra21/spotify2meld.git
cd spotify2meld
echo "sdk.dir=/path/to/Android/Sdk" > local.properties
./gradlew testDebugUnitTest      # unit tests
./gradlew assembleRelease        # app/build/outputs/apk/release/app-release.apk
```

The release build is signed with the debug key so it can be installed directly. Use your own keystore if you publish builds yourself.

## Project layout

```
app/src/main/java/app/spotify2meld/
  core/Model.kt          Track, Playlist, Library and match results
  core/Matcher.kt        scoring: title, artists, album, duration, version markers
  core/YouTubeMusic.kt   YouTube Music search and result parsing
  core/Spotify.kt        reads liked songs and playlists from Spotify's web player API
  core/PrefsProto.kt     reads Meld's settings file (to reuse its Spotify login)
  LoginActivity.kt       Spotify login page
  MeldBackup.kt          writes songs, likes and playlists into a Meld backup
  MatchCache.kt          remembers matches so a stopped transfer can resume
  Transfer.kt            runs the read, match, build and save steps
  TransferService.kt     keeps it running in the background with a notification
  MainActivity.kt        the main screen
app/src/test/            unit tests (matching, parsing, backup writer)
pc-tool/                 command line version for a computer
```

### How the matching score works

Each YouTube Music result gets a score from 0 to 1:

- title similarity counts for 55 percent, artist similarity for 35 percent and album for 10 percent
- "feat." parts, "Remastered 2011", "From the movie ..." and similar noise are ignored
- if the result is a different version (live, remix, sped up, acoustic and so on) it loses a lot of points
- if the length differs by more than 7 seconds it loses points, more than 30 seconds and it is basically rejected
- if the artist does not match, the score is capped below the "possible" line

Scores of 0.92 and above count as exact, 0.80 and above as high. Both are copied automatically. Between 0.60 and 0.80 the song goes to the check list, and anything lower is skipped.

## Privacy

- Your Spotify password is typed into Spotify's own page. The app only keeps the login token Spotify hands back, in memory, and it is gone when the app closes.
- Your library and matches stay on your phone. The only servers the app talks to are Spotify (to read your library), YouTube Music (to search songs) and GitHub (to fetch the current Spotify web player query versions that Meld publishes).
- The app has no analytics and no ads.

## Limitations

- It relies on Spotify's web player API, which is not an official public API. Spotify changes it from time to time and the app may need an update when that happens.
- Copied playlists are snapshots. Changes you make later on Spotify are not synced, but you can run the app again to refresh them.
- Album saves and followed artists are not copied yet.
- Tested with Meld's database version 41.

## Credits

- [Meld](https://github.com/FrancescoGrazioso/Meld) and [Metrolist](https://github.com/MetrolistGroup/Metrolist), whose source showed how Meld stores its library and how to talk to Spotify's web player. Parts of the Spotify client are based on Meld's code.
- [ytmusicapi](https://github.com/sigma67/ytmusicapi) for documenting the YouTube Music search format.

## License

GPL-3.0, see [LICENSE](LICENSE). This project reuses code from Meld, which is GPL-3.0 licensed.

This project is not affiliated with Spotify, YouTube, Google or the Meld developers.
