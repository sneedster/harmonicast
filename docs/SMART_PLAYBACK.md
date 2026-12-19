# Smart playback

[Harmonicast v1.1.33](https://github.com/sneedster/harmonicast/releases/tag/v1.1.33) includes these controls. To update from v1.1.32 or v1.1.33-preview, open **Settings → About & updates → Check for updates**.

| [Playback settings](#choose-the-transition) | [Shuffle report](#see-what-shuffle-can-actually-reach) | [Connect to next song](#queue-and-discovery) |
| --- | --- | --- |
| ![Smart mode with an eight-second maximum and volume leveling off](validation/smart-playback-2026-12-18/smart-transitions.png) | ![Shuffle progress and an example library eligibility check](validation/smart-playback-2026-12-18/shuffle-check.png) | ![Journey preview with one new song before the queued destination](validation/smart-playback-2026-12-18/connect-next.png) |

These screens use sample data from the Android interface tests. See [Android validation](ANDROID_VALIDATION.md) for the build and measured results.

## Start with two listening tests

1. On Home, choose **Shuffle library**. Let a pair of unrelated songs change on their own, then open the player’s **More listening actions → Why this song?**. Under **How it started**, look for the measured overlap or a reason the player kept the songs separate. The same result appears in **Settings → Playback**. Next, tap **Next** midway through an audible mix. The incoming song should continue from where you heard it.
2. Open **Library → Albums** and play a live album, DJ set or continuous recording in order. Let two tracks run across a boundary. Check that applause, a sustained note or the beat carries through in order. The explanation should say the tracks were in album order. Tapping a track in an album starts there. The **+** beside it adds only that song to the queue.

An immediate selection, restore, ordinary skip or a transition that could not be prepared might have no handoff result. A result describes what the player did. It cannot detect a gap added by the file, codec, Bluetooth connection or output device.

## Choose the transition

| In Settings → Playback | What the player does |
| --- | --- |
| **Smart** (default) | Looks for quieter parts of the outgoing ending and incoming introduction using Plex loudness data. Protects ordered albums and repeated tracks. A second player runs only when the recordings support an overlap. |
| **Maximum overlap** | Defaults to 8 seconds. Set 2–12 seconds. The usable time can be shorter or zero. |
| **Gapless** | Prepares the next item in the same Media3 timeline and lets it start without a deliberate pause or overlap. |
| **Off** | Waits until a track ends to load its successor. |
| **Level volume** | Off by default. Uses available Plex gain and peak data to reduce louder tracks. Uses album gain for albums played in order. Never increases gain above unity. |

Smart mode uses the recordings’ measured levels. It does not try to align beats or tempos. It preserves adjacent album tracks across disc boundaries. Tracks shorter than 20 seconds, missing or mismatched analysis, hard endings with no safe overlap and late preparation all favor an ordinary gapless join when possible. Missing analysis never blocks playback. A seek, a new head of the queue or a playback transfer can invalidate prepared audio. A pause freezes an audible blend. If you change settings during a blend, the current mix finishes before the new settings take effect.

The settings apply to local playback on the phone, tablet or TV, including Android Auto. Playback transferred to a room receiver uses the receiver’s own playback path. A saved download can play without a network connection. The app does not fetch new loudness data during explicit offline playback.

## Skip without changing a rating

Use **Next** to pass on a track. The skip still counts for history and repeat protection. A personal **thumbs down** lowers the rating by one point, stopping at zero, and moves past an automatic pick. The resulting skip costs no extra points. Switching off optional completion boosts leaves your votes in effect. Installing the update leaves existing Plex ratings alone.

In **Settings → Automatic mix → Minimum rating**, choose Off or a value from 0.5 to 10 in half-point steps. [See the setting on the phone](validation/automatic-mix-1.1.33/minimum-rating.png). At the default of **1.0 / 10**, a rating of 0 or 0.9 excludes a song from automatic picks. Exactly 1.0 and unrated songs pass this filter. Choosing a preset leaves this minimum in place.

The filter covers automatic mixes, radio, sonic detours, journey connections, smart playlists and shuffles. It also applies to upcoming automatic picks already in the queue. Direct requests, ordinary albums and playlists played in order, and selected journey endpoints stay available. Offline playback uses ratings saved on this device. A change on another device takes effect once Harmonicast sees the new rating.

## See what shuffle can actually reach

Open **Queue → Shuffle report** or **Home → Listening stats → Shuffle**.

- **Positions checked** counts every examined Plex position, including those queued ahead or excluded. It does not count completed songs. Shuffle remembers its place after a restart. Finishing a pass or changing the library size begins a new order. Plex edits during a pass can change which recording sits at a position. Different releases of the same recording can have separate Plex IDs.
- **Check library** reads metadata for the entire selected section and leaves the shuffle order alone. It can use mobile data. The report separates the current song, queued tracks, songs below the minimum rating, recent local plays, recent Plex plays, repeated IDs and rows without a usable stream reference. This metadata check cannot verify whether the server can read each audio file.
- **Last shuffle batch** is the smaller set the player actually examined for the last committed refill. If the quick picks all fail, libraries of up to 100,000 tracks can use larger metadata pages to keep looking in the same order. Larger libraries can continue in bounded batches on the next shuffle request.
- **Settings → Automatic mix → Avoid recent repeats** defaults to one week. Off removes the recent-play filter. Current and queued tracks are still excluded. The rated-song balance only affects the weighted mix.

## Queue and discovery

**Play now** starts the chosen track or collection. Pending individual requests follow that first song and precede the rest of the selection. **Play next** puts the entire collection ahead of the existing queue, even across multiple pages. **Add to queue** keeps other collections in order ahead of automatic picks. Up next shows how many tracks still have to load. A new request brings the waiting requests to the front, then playback continues where the playlist left off.

Next and Previous run in tap order. While paused, both change tracks silently. After three seconds of playback, Previous returns to the start of the current song. Choosing Play or Shuffle on a new collection starts it. An explicit selection supersedes pending transport operations. If a song ends and a temporary connection error prevents reading the next entry, the player retries after 1, 3 and 8 seconds while the same playback is still active. A manual skip needs an explicit retry. New playback, a pause, a seek or a profile change cancels stale retries. If part of a saved playlist order is lost, Up next reports that it needs reopening and keeps the available songs.

If the selected audio file fails to open or stops with an error, **Retry** reopens that song and keeps the next entry in place. **Next** moves on. Leaving a song that the player could not play has no effect on skip history or automatic ratings.

- **Home → Artist mix** or **Album mix** combines 2–8 selections. Choose 20, 40, 60 or 100 songs, an optional per-artist or per-album limit, and whether to include recent plays. Preview and remix before playing. A small pool may yield a shorter mix.
- **Home → Sonic journey** connects two songs through the selected server’s sonic analysis. Preview the path, play it, or add it to the queue. When it begins with the current song, **Continue** leaves that song playing and replaces the mix after pending requests. **Add to queue** keeps the mix and adds the remaining songs without repeating the first one. The server determines the route and length.
- **Connect to next song** in Sonic journey previews the path from the current song to the next queued entry. Check the number and duration of the extra songs, then tap **Insert**. The current song keeps playing, and the destination and the rest of the queue stay in order. The shortcut is available during online personal playback when it can connect two different tracks without delaying a request or interrupting an ordered album or another journey. A new request or changed destination can invalidate the preview.
- **Player → More listening actions → Start Sonic Radio** uses sonic neighbors. **Artist Radio** keeps its artist restrictions. Sonic features depend on the server having analyzed the relevant songs. No path or an unavailable server can leave a mix empty.

## Search, filtering and playlists

**Search** on the personal player loads additional songs, albums and artists independently. The car, voice transport and guest interfaces keep separate bounded searches.

**Library → Smart → Filter library** combines text, release years, album genre, track mood, ratings, play counts and relative dates. Choose **Match all** or **Match any**, sort, and **Show songs**. Save the rules on this device or start with one of the three examples. Open a list again to pick up newly matching songs. At playback start, the player freezes the matching IDs, so listening to an unplayed list cannot shift the remaining songs. Shuffle uses the entire result. A row tap starts at that song if it still matches. A smart run ends when its queue is exhausted.

**Library → Playlists** shows playlists from Plex. On an owned server, the **+** creates a regular playlist with a first song. **Edit playlist** can add a song, rename the list, move entries up or down, or remove one occurrence of a repeated song. Moves save immediately. Removal asks for confirmation and leaves the audio in the library. If someone else edits the list, refresh it before retrying. Plex-managed smart playlists, shared servers and guests have no editing controls here. Editing a Plex playlist does not rewrite an already queued snapshot.

## Android Auto

Open **For you** to start Shuffle library, Play automatic mix, Forgotten favorites, Underplayed tracks or Never played. Open **New and unplayed**, **Favorites I’ve missed**, **The ’90s** or one of your saved smart playlists and choose **Play matches** or **Shuffle matches**. Your saved lists also remain under Plex playlists. **Mix presets** starts playback using a built-in or saved preset. The chosen mix settings stay in effect after the drive.

Browse albums or playlists and choose Play, Shuffle or a track to start from. The car’s queue uses separate handles for repeated entries. Next and Previous stay available when the next track loads. The car can request smaller pages inside a folder, including a **More tracks** folder.

## Listening history

**Home → Listening stats** shows seven calendar days including today, the preceding week, top artists, songs, albums and selection sources. **History** can include skips. It retains up to 500 events on this device, so older days may be incomplete. Clearing display history leaves the local repeat window and Plex history intact. The app does not backfill listening history from other players. **Why this song?** explains the recorded selection source when available. Older entries can have less detail.

## MilkDrop on Shield and the PC

On Android TV choose **Settings → Appearance → TV visualizer → MilkDrop**. On the PC pair the room display and choose **MilkDrop** beside Next. The [MilkDrop guide](MILKDROP.md) shows the controls, how each screen receives music and a browser screenshot. The phone player keeps its existing appearance.

## Phone and car acceptance

- Check natural fades, continuous albums, hard starts, pauses and seeking with wired and Bluetooth output. Compare Smart, Gapless and Off. Try a call or navigation prompt during a mix and watch battery use with the screen off.
- Queue the same song twice. Remove the second copy, add a guest request while a transition is preparing and press Next a few times quickly. Go back, then forward. Check that the next waiting track stays in place. Try it again while paused and confirm playback stays silent. Check the order again after restarting the app.
- On shuffle, try **Sonic journey → Connect to next song**. Insert a path and check that the original destination appears just once, followed by the rest of the queue.
- During a long playlist, cross the 40-track boundary. Interrupt connectivity, try a retry and restore it. Check downloaded playback separately. Only complete saved or cached files can play without connectivity.
- Test edits on a disposable manual Plex playlist first. Verify the result from another Plex client. Automated edit tests use local fixtures and never modify the live library.
- In a parked car, check **For you** for the three built-in smart playlists and any lists saved on this phone. Start a discovery mix, open a smart playlist, and try a preset. Check controls, metadata, the Playlists and Queue pages, and resuming after disconnect. Test room transfer and take-back separately. Device behavior and audible results require these checks.
