# Listening features

## Smart playback and discovery in v1.1.33

See [Smart playback](SMART_PLAYBACK.md) for transition settings, playlist and
queue behavior, album and artist mixes, Sonic Radio, journey previews, advanced
library filters, local listening history and the shuffle report. That guide
also covers the new Android Auto **For you** menu, the minimum rating for
automatic picks and the remaining phone, car and TV checks.

## Whole-library shuffle and queue controls in v1.1.32

- **Shuffle library** draws a randomized order across the selected Plex library.
  It keeps your repeat window, skips unavailable tracks and preserves requests.
  To include recent plays, set **Avoid recent repeats** to **Off**. Starting
  with v1.1.33, set **Minimum rating** to **Off** to include all ratings.
  Both settings also affect weighted automatic mixes.
- A fresh **Your automatic mix** action restores the weighted mix after any of
  the discovery modes. Starting shuffle leaves the saved rating balance intact.
- **Downloads → Shuffle** plays saved downloads once in random order.
- Selecting or deleting a repeated queue row in the app affects that occurrence. Albums
  and playlists added to the queue go ahead of automatic picks. **Play next**
  puts the selected collection first.

## Listening features introduced in v1.1.21

- **Settings > Automatic mix:** built-in and named mix presets; forgotten favorites
  (rating at least 7, known play at least 90 days ago), underplayed tracks (1–3 Plex
  plays), and never played (no recorded Plex play or retained local play).
  Rediscovery queries inspect at most four 100-track pages; an empty result means
  no eligible candidates in that bounded search, not proof about the entire library.
  Selection presets never enable automatic Plex rating changes.
- **Home > Rediscover your collection:** start a rediscovery mix while preserving
  manual requests. Settings mode changes affect the next automatic batch.
- **Home > Downloads:** explicit album, complete playlist, or current-track audio
  downloads. Wi-Fi-only defaults on; unmetered Ethernet also qualifies. Downloads
  use persistent background jobs, bounded retry, per-track progress and cancellation.
  At most 500 tracks per submitted batch, 256 MB per track, and 5 GB total. Audio
  and selected Plex covers remain private and excluded from backups. Covers use
  bounded JPEG copies, with embedded file artwork as a fallback. Existing audio-only
  downloads gain covers while connected without another audio download, respecting
  their Wi-Fi preference. Missing covers are retried at most once every six hours;
  an artwork failure never removes playable audio. Account
  and library changes hide other scopes; sign-out deletes all saved audio and covers. Account
  token rotation creates a new scope. Play downloads uses a finite local queue.
  Offline play/skip timestamps remain local; Plex scrobbles and rating writes are
  skipped during this queue and are not replayed automatically later.
- **Downloads > Queue cache:** enabled by default with a 12-track window (current
  plus next 11) and mobile data allowed, as requested for driving. Window choices
  are 5, 12, 25 or 50; mobile data can be disabled separately from saved downloads.
  Completed cache files rotate out as the queue advances, with a 512 MB cache cap
  inside the 5 GB total limit. Saving an already cached track promotes it without
  another download. Cache pruning never deletes saved downloads. Normal automatic
  mixes maintain an upcoming tail while connected; manual requests retain their
  order and Artist Radio retains its separate continuation. Cached queue entries use
  metadata captured during preloading and still enforce the locally known replay
  window. Local file playback does not wait for rating writes over a slow link.
  Connection recovery restarts queue top-up; interrupted jobs retry via WorkManager.
  A stream that fails after a complete cached file arrives retries from that file
  at the same playback position. Offline coverage lasts only as far as complete
  cached/saved files, and storage or Plex failures can leave a partial window.
- **Settings > Equalizer:** named device-local sound profiles include all ten band
  gains, preamp, and enabled state. Output-device selection is manual.
- **TV Settings > Appearance:** audio-reactive plasma, starfield and rotating
  wireframe scenes, with optional cyan/magenta neon. Off by default. Pause and
  Android reduced motion stop animation. The preview adds [MilkDrop](MILKDROP.md)
  for Android TV and the paired browser display. The same PCM processor feeds the visualizer
  in normal and received playback; no microphone permission is needed for visualization.
- **Now Playing > More listening actions > Take me somewhere different:** up to three tracks from a wider
  sonic neighborhood, excluding the nearest 100 and queue/session duplicates.
  Manual requests stay first; ordinary radio then resumes from the original seed.
  No matches reports a recoverable empty result and leaves the queue unchanged.
- **Now Playing > Artist Radio:** starts a station anchored to the current song and its performer. It mixes that
  performer with directly related artists, requires close sonic matches, and
  spreads artists and albums. Manual requests stay first; the previous automatic
  tail is replaced only when radio finds matches. Refills keep the original seed
  and start at the saved sound target, widening in 0.05 steps up to 0.30 if needed
  to fill 20 tracks. The target preference stays unchanged. Empty starts preserve
  the queue, and starting your automatic mix leaves radio mode while keeping
  manual requests. Sound matching is best effort, not an exact BPM filter. The redundant
  Home panel was removed. Automatic mix and the three rediscovery modes use
  matching square Home cards.
- **Home artwork:** each mix card samples up to four distinct covers from eligible
  candidates. Artwork previews do not change playback or ratings. The gradient and
  icon remain usable offline or when no eligible cover is found. Rediscovery artwork
  uses the same strict play-count/date bounds as the mixes and a bounded four-page
  search; album or artist thumbnails fill in when a track thumbnail is absent.
  If Forgotten favorites has no eligible covers yet, its artwork samples the
  highest-rated favorites; this visual fallback does not broaden playback rules.
- **Home > Recently played:** individual track titles and artists, ordered by play
  history, with album artwork. Local listening to downloaded tracks is included.

## Playback reporting and room follow-ups (v1.1.27)

Eligible online owner playback now reports Plex timeline state, position, duration,
and accumulated listening time. Playing reports are throttled to ten seconds;
pause/stop/track changes report immediately and delivery does not hold up local
playback. Plex, not a second Harmonicast Last.fm client, decides when to scrobble.
The old completion mark-played call is no longer sent. Explicit offline playback,
disconnected playback, read-only shared sources, and joined guests do not report;
there is no retrospective offline-scrobble queue.

Room acquisition defaults on after startup verifies a configured MusicGrabber
backend and permissions. Explicit refusals persist, including across new rooms
and restarts; shared-library hosts still need the owner's room-acquisition grant.
No request means no acquisition. A rejected BLE command now resumes status polling
instead of silently stopping guest heartbeats. This specific regression is not
proof that the reported rapid car reconnects are resolved.

## Validation

Automated coverage exercises preset persistence and consent isolation, rediscovery
history boundaries, offline metadata isolation and playback without Plex, queue
cache rotation/promotion/cancellation/network constraints/budgets/refill, sound
profile restoration, audio-band analysis, detour continuity, and phone/TV Compose
screens. Native screenshots are under android/app/build/listening-features-screenshots.
The complete Android unit/Compose suite passed on 2026-10-03: 354 tests after the
Home artwork/track-history and rolling-cache follow-ups, with no failures or skips. The Settings fixture
explicitly resets the phone/TV feature flag before each screen. Some subsequent
combined Settings runs still hit an intermittent initial-composition idle timeout;
focused navigation/layout checks and the live phone screens passed.
On the Pixel 10 Pro, the signed preview upgraded v1.1.20 without clearing data.
Live checks covered saving/applying/removing mix and sound presets, an underplayed
mix, a three-track sonic detour, a completed 20 MB download from the configured Plex
server, and cold-start playback with Wi-Fi and mobile data disabled. A rolling cache
of 12 completed tracks (374 MB) retained the separate saved track; with Android
reporting no active default network, cold-start playback and Next to another cached
queue track both advanced without a player error. Media3 reported
PLAYING with advancing position and no player error; sound was not independently
audited. Network settings and the original EQ settings were restored, and temporary
test presets were removed.
Long-running background scheduling, Android Auto, and physical TV remote behavior
and frame pacing still need device acceptance.

The design token lint reports no errors and one orphan-token warning. The generic
premium UI audit reports 23 findings in unchanged browser/marketing files; it does
not validate native Compose screens. Native layout verification uses the Android
Compose tests and screenshots instead.

Plex sonic nearest requests follow https://developer.plex.tv/pms/. Background
scheduling follows Android WorkManager; completed files play through existing Media3.
