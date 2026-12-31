# Releases

## v1.1.35 — Now Playing during crossfades

[Download the signed release](https://github.com/sneedster/harmonicast/releases/tag/v1.1.35).
Version code **101** updates v1.1.34 in place.

- During a Smart crossfade, the title, artist and cover art switch as soon as the next song fades in. The previous song finishes fading out in the background.
- The progress bar, rating buttons and Android media controls follow the song on screen. Tap **Next** during the overlap to finish the fade without restarting the intro.

## v1.1.34 — Search beyond Plex

[Download the signed release](https://github.com/sneedster/harmonicast/releases/tag/v1.1.34).
Version code **100** updates v1.1.33 in place.

- **Search connected music sources** now appears even when Plex finds matching tracks. You can look for a different recording or a missing song without changing your search.
- The same option is available to nearby guests and on room web and display screens when the host allows music requests.
- A connected music service is still required. Existing library results and the artist shortcut remain available.

## v1.1.33 — smart playback, ratings and Android Auto

[Download the signed release](https://github.com/sneedster/harmonicast/releases/tag/v1.1.33).
Version code **99** updates both v1.1.32 and v1.1.33-preview in place.

- Android Auto’s **For you** adds Forgotten favorites, Underplayed tracks and Never played. Open the phone’s three built-in smart playlists or one of your own to play or shuffle matches. **Mix presets** applies your chosen settings and starts listening.
- **Settings → Automatic mix → Minimum rating** defaults to **1.0 / 10**. Pick Off or a half-point step up to 10. Songs at the minimum and unrated songs pass this filter. The shuffle report shows how many tracks fell below it.
- The minimum covers automatic mixes, radio, smart playlists, shuffled collections and journey connections. Direct requests and ordinary albums and playlists in order still work. Upcoming automatic picks are checked again before playback.
- **Next** no longer lowers a Plex rating. A personal thumbs-down still deducts one point and skips automatic picks. Existing completion boosts, listening history and repeat protection continue to work. The app ignores old skip-penalty settings and leaves past ratings alone.
- [Smart transitions](docs/SMART_PLAYBACK.md) are on by default. Harmonicast uses Plex loudness measurements for overlaps of up to eight seconds by default. Adjacent album tracks play in order without a deliberate overlap. Volume leveling is optional and starts off.
- Queue recovery preserves repeated requests and playlist positions, handles rapid transport commands and retries temporary connection failures. The shuffle report shows which parts of the library are eligible.
- Explore artist and album mixes, Sonic Radio, sonic journeys, personal search with more results, saved smart playlists, editing for regular Plex playlists on owned servers and listening stats.
- [MilkDrop](docs/MILKDROP.md) includes 87 presets for Android TV and the paired browser display. Turn it on from the TV’s Appearance settings or the display controls.

See [Android validation](docs/ANDROID_VALIDATION.md) for the automated checks and remaining device tests.

## v1.1.33-preview — smart playback and MilkDrop

The [Android prerelease](https://github.com/sneedster/harmonicast/releases/tag/v1.1.33-preview)
uses version code **98**. Read the [smart playback guide](docs/SMART_PLAYBACK.md)
before testing. Android normally blocks downgrading to stable v1.1.32 (97).
The preview can update directly to v1.1.33 (99).

This build introduces adaptive transitions, ordered gapless albums, optional
volume leveling, queue recovery, artist and album mixes, Sonic Radio, sonic
journeys, paged personal search, saved smart playlists, editing of regular
Plex playlists on owned servers, listening stats and shuffle diagnostics.
It also includes [MilkDrop on Shield and the room display](docs/MILKDROP.md).
See [Android validation](docs/ANDROID_VALIDATION.md) before testing.

## v1.1.32 — whole-library shuffle

Version code **97**.

- Choose **Shuffle library** on Home, in Your library or under **For you** in
  Android Auto. Every position in the selected Plex library gets a turn in
  random order. Manual requests still play first. Unavailable tracks, recent
  plays, the current song and queued tracks are skipped.
- Use **Your automatic mix** to return to the saved rating balance. It now clears
  previous discovery filters. Discovery mixes sample beyond the first few pages.
- Select or remove a specific occurrence of a repeated song in Up next. Queued
  albums and playlists play before automatic picks. Switching libraries clears
  old navigation history and discards late search and playlist results.
- Use **Downloads → Shuffle** for a single pass through saved tracks.

**Avoid recent repeats** still defaults to one week. Set it to **Off** to
include recently played tracks in shuffle. This also affects automatic mixes.
See the [logic audit](docs/LOGIC_AUDIT_2026-12-18.md) for the comparison,
test coverage and phone checks.

All 476 Android tests passed. Debug lint reported zero errors and 39 warnings.
Debug and signed release assembly, release vital lint, the package identity
and the signing certificate check against v1.1.31 passed. A read-only Plex
sample returned 100 distinct tracks. Phone installation, listening and
physical Android Auto controls still need device testing.

## v1.1.31 — playlist requests and shared SoulSync

Version code: **96**.

- Give individual requests the same priority during playlist playback as during
  Random Mix. The current song finishes, requests play, and the playlist resumes
  in order. Restart playlists queued before the upgrade.
- Let approved shared Plex hosts use SoulSync for music requests, including in
  guest rooms when the owner permits it. The existing Plex setup album can point
  to a request relay that keeps the SoulSync administrator key on the server.

The full suite passed 454 Android tests. After the final settings copy edit,
57 targeted tests, debug lint, and signed release assembly passed. The relay's
three integration tests and live HTTPS and Plex configuration checks passed.
Device playback and a real shared guest acquisition through playback remain
unverified. See the [SoulSync setup guide](docs/SOULSYNC_SETUP.md).

## v1.1.30 — complete SoulSync acquisition

Version code: **95**.

- Send SoulSync requests through its native wishlist processor so verification,
  tagging and library import run before Plex queue fulfillment.
- Keep accepted requests tracked when processing is busy, handle paginated
  wishlists and require a playable Plex match before adding music to the queue.
- Check older transfer-only receipts against Plex without automatically replaying
  their submissions. Inspect SoulSync before retrying an unconfirmed old request.

Validation: all 452 Android tests in 65 classes passed with zero failures, errors
or skips. Debug lint passed with zero errors and 40 warnings; debug/signed release
assembly, release vital lint, APK metadata and signing continuity passed. An actual
public HTTPS adapter check submitted an already-wanted track and polled progress.
Device installation and acquisition through phone playback remain unverified.

## v1.1.29 — SoulSync music acquisition

Version code: **94**.

- Choose SoulSync or MusicGrabber in Settings → Music acquisition and in the
  paired browser setup. Existing MusicGrabber connections and request recovery
  remain supported.
- Submit SoulSync requests through its native API, track their progress, and wait
  for a matching playable track in Plex before adding it to the queue. Uncertain
  submissions and expired tracking are never automatically resubmitted.
- Keep SoulSync API keys encrypted on Android. SoulSync supports the owner's
  personal connection and guest requests through the owner's room; shared Plex
  credential publication and private bad-file replacement remain MusicGrabber-only.

Validation: all 449 Android tests in 65 isolated classes passed with zero failures,
errors, or skips. Debug lint reported zero errors and 43 existing warnings. Debug
assembly, signed release assembly, release vital lint, browser setup checks, APK
metadata, and same-certificate verification against published v1.1.28 passed.
No device installation, physical listening, TV, or Android Auto check was performed.

See the [SoulSync setup guide](docs/SOULSYNC_SETUP.md) and
[validation notes](docs/SOULSYNC_VALIDATION.md). A real SoulSync acquisition through
lossless download, import, Plex indexing, and phone playback remains unverified.

## v1.1.28 — Android Auto search

Version code: **93**, superseding the code 92 search preview.

- Return car search results through Plex's indexed lookup instead of the slow
  full-library filter. Wait briefly while typing and share one set of up to 40
  matches between the result count and pages.
- Grant search-result retrieval and authenticate the Google voice-search
  controller using its production signing history and package/UID ownership.

Validation: all 437 Android tests in 64 classes, debug lint, signed release
assembly, release vital lint, APK metadata and same-certificate checks. The signed
preview installed over v1.1.27 on the Pixel; Android Auto Desktop Head Unit search
returned three Alina Baraz tracks in about 0.8 seconds. Full spoken-command and
physical-car acceptance remain pending because the desktop tool could not open
its microphone. See [Android validation](docs/ANDROID_VALIDATION.md).

## v1.1.27 — Plex scrobbling and room reliability

Version code: **91**.

- Report online owner playback state and progress to Plex so its existing
  scrobbling integration can forward qualifying listens to Last.fm. Remove the
  separate completion mark-played call to avoid duplicate play counting.
- Restore nearby guest heartbeats after the host rejects a command. Rapid
  disconnect/reconnect behavior in a real car still needs device validation.
- Default room music acquisition on after verifying a configured backend and its
  permissions. Remember explicit opt-outs; preserve the owner's shared-room grant
  and recipient access restrictions. Downloads still require a request.

Validation: all 429 Android tests in 61 classes, independent code re-review and
DeepSeek release review, debug lint, signed release assembly, release vital lint,
APK metadata, and same-certificate checks passed. New-build Last.fm delivery,
rapid in-car guest reconnect behavior, physical
listening, and TV acceptance remain unverified. See [Android validation](docs/ANDROID_VALIDATION.md).

## v1.1.26 — guest rooms for Android Auto

Version code: **90**.

- Automatically open a guest room when Android Auto projection connects, using the existing Plex-access check and guest permissions.
- Close only the Auto-started room when projection disconnects, including cancelling a pending room-access check. Preserve rooms opened or opening manually.
- Respect manual room closure until the next Auto connection; repeated connection updates do not reopen sharing. Music acquisition remains off by default.

Validation: all 395 Android tests in 56 isolated classes, debug lint, signed release assembly, release vital lint, APK version, and same-certificate checks passed. Live Android Auto connection, passenger joining, phone installation, physical listening, and TV acceptance remain unverified for this release. See [Android validation](docs/ANDROID_VALIDATION.md).

## v1.1.25 — ratings on cached playback

Version code: **89**.

- Refresh metadata for songs already in the rolling queue cache so Now Playing retains current Plex ratings before any vote.
- Preserve cached audio and keep stream credentials out of stored cache metadata.

Validation: all 386 Android tests in 55 isolated classes, debug lint, signed release assembly, release vital lint, APK version, and same-certificate checks passed. Michael subsequently confirmed physical listening for v1.1.25. TV and Android Auto acceptance remain unverified. See [Android validation](docs/ANDROID_VALIDATION.md).

## v1.1.24 — Artist Radio that fills and automatic-mix recovery

Version code: **88**.

- Treat the Artist Radio sound match range as a starting target. Expand by 0.05 up to 0.30 when needed to find up to 20 fresh songs, while preserving the saved setting and original song/related-artist rules.
- Preserve the existing queue and station when starting Artist Radio finds no songs.
- Make explicit automatic-mix playback exit Artist Radio and refill normally, including after an empty radio attempt, while preserving manual requests.

Validation: all 385 Android tests in 55 classes, debug lint, signed release assembly, release vital lint, APK version and same-certificate checks passed. Read-only live Plex checks at target 0.10 returned songs for Lady Gaga, Prince, and Sinéad O’Connor. Phone installation, physical listening, TV, and Android Auto acceptance remain unverified. See [Android validation](docs/ANDROID_VALIDATION.md).

## v1.1.23 — Artist Radio and more varied automatic mixes

Version code: **87**.

- Artist Radio mixes the starting performer with directly related artists while matching the original song's sound. Continuation stays anchored to that original song, including after restarting the app or taking a Somewhere Different detour.
- Preserve manual requests when starting radio, replace the previous automatic tail, and avoid duplicate recordings. Settings → Artist Radio controls the sound match range; sparse stations stay short instead of widening automatically.
- Spread automatic mixes across albums throughout rolling queue refills, including fallback candidates, while retaining rated/unrated mix settings.

Sound matching is best effort: Plex does not expose BPM or energy in the inspected metadata, so exact tempo compatibility is not guaranteed. The full Android suite, read-only live Plex selection, and rendered settings checks passed. Physical listening, TV, and Android Auto acceptance remain unverified. See [Android validation](docs/ANDROID_VALIDATION.md).

## v1.1.22 — artwork that stays with your music

Version code: **86**, superseding the code 85 artwork preview.

- Keep Now Playing artwork when playback callbacks use cached audio metadata.
- Save private cover images alongside downloaded and rolling-cache tracks, preferring the selected Plex cover with embedded artwork as a fallback.
- Backfill covers for existing complete downloads while connected without downloading their audio again. Preserve saved covers when the rolling cache rotates or is cleared.
- Refresh native, media-session, and room artwork when a cover becomes available; keep Plex credentials and private file paths out of shared metadata.

Validation: all 363 Android tests across 53 isolated classes, debug lint, both Chromium guest/display suites, signed release assembly, release vital lint, APK version, and same-certificate checks passed. Physical-device artwork, real embedded-picture extraction, TV, Android Auto, and prolonged worker scheduling remain unverified. See [Android validation](docs/ANDROID_VALIDATION.md).

## v1.1.21 — more ways to listen

Version code: **84**, superseding the code 83 listening preview.

- Save named automatic mix presets and rediscover forgotten favorites, underplayed tracks, or music you have never played. Home mix cards show representative album artwork; Recently played shows track titles and artists.
- Download tracks, albums, and playlists for offline listening. A separate rolling queue cache preloads the current track and next 11 by default, with mobile data allowed, to keep complete cached tracks playing through coverage gaps. Cache rotation preserves manually saved downloads.
- Save named sound profiles with all ten equalizer bands, preamp, and enabled state.
- Add optional music-reactive TV backgrounds inspired by 1990s demos: plasma, starfield, and wireframe/copper effects with classic neon colors. Enable them in Settings → Appearance → TV visualizer; Off is the default.
- Take me somewhere different adds up to three tracks from a wider sonic neighborhood while preserving manual requests and ordinary radio continuation. Track Radio remains on Now Playing.

Validation: all 354 Android tests, debug lint, both browser guest/display suites, signed assembly, release vital lint, APK version, and same-certificate checks passed. The stable APK upgraded the Pixel preview to 1.1.21 (84). Pixel 10 Pro checks covered presets, rediscovery, sonic detours, artwork, downloads, and offline cold-start/next-track playback with a complete 12-track cache. Physical TV, Android Auto, prolonged background scheduling, and independent audio listening checks remain unverified. Final stable packaging checks are recorded in [Android validation](docs/ANDROID_VALIDATION.md).

## v1.1.20 — room access and playback hardening

Version code: **82**.

- Keep the live room code out of unauthenticated guest and display pages while retaining host-screen and QR invitations.
- Exclude saved Plex sign-in and queue data from Android backup and device transfer. Sign in again after moving to a new device.
- Reject oversized room HTTP request lines and headers without unbounded allocation.
- Resolve the next media item before publishing playback state, and return an error for unknown media item IDs instead of a fabricated item.
- Add regression coverage for blank track IDs in recent-play history and make the Android release test gate run each test class in isolation.

Validation: all 329 Android tests across 46 classes passed, with no failures, errors, or skips. Debug lint, both browser guest/display suites, signed release assembly, release vital lint, APK version, and same-certificate verification passed. No physical-device or Android Auto DHU check was performed for this release.

## v1.1.19 — equalizer and playback controls

Version code: **81**.

- Add a ten-band equalizer with a single interactive graph, built-in presets, and precise band controls.
- Adjust preamp separately, with live equalizer changes and settings saved on this device. The equalizer is off by default.
- Fix local playback controls failing to respond after connection discovery or controller disconnection.

Validation: all 328 Android tests and debug lint passed. Signed release assembly, release vital lint, APK version, and same-certificate verification passed. No physical-device installation was performed for this release.

## v1.1.18 — artist and album reading tabs

Version code: **80**.

- Keep a wide artist banner and Artist / Album tabs fixed while the selected text scrolls.
- Prefer Plex artist background art, with the artist thumbnail as fallback.
- Remember each tab’s scroll position and show separate missing-biography/review messages.
- Limit swipe-down dismissal to the header so reading cannot accidentally close the page.

Validation: all 280 Android tests passed with per-class isolation; debug lint, signed release assembly, release vital lint, APK version, and same-certificate checks passed. No physical-device installation was performed.

## v1.1.17 — track artists in Now Playing

Version code: **79**.

- Show track artists on every Now Playing surface, including compilation tracks; retain album artist for album organization and Media3 album metadata.
- Refresh older saved artist metadata when playback resumes or a queued track is selected.

Validation: all 276 Android tests passed with per-class isolation; debug assembly and lint passed. Browser guest/display/attract compilation checks passed. No physical-device or Android Auto DHU verification was performed for this change.

## v1.1.16 — shared-user ratings

Version code: **78**.

- Enable personal thumbs-up/down ratings and opt-in automatic ratings for shared Plex users, including phone, TV, and Android Auto controls. Writes use the signed-in user’s selected server token.
- Keep server-owner setup/acquisition permissions and room-guest reaction rules unchanged.

Validation: all 270 Android tests passed with per-class process isolation; debug lint passed. Shared-token rating requests and opt-in behavior are covered by automated tests. Live shared-account rating write/readback remains a user trial check.

## v1.1.15 — media-session privacy and Android Auto ratings

Version code: **77**.

- Fix a security issue that allowed unrelated Android apps to connect to HarmoniCast's media service and retrieve Plex credentials from media URLs. Controller access now validates package ownership and approved app, signing, or OS identities.
- Keep Plex credentials out of shared media metadata. Track and album artwork use app-owned image handles, and stream URLs remain private to local playback.
- Add Android Auto thumbs-up/down actions and display each track's Plex rating out of 10 (or Unrated) alongside the artist. Ratings refresh when changed; Auto determines button placement, including More.
- Preserve playback, artwork, queue selection, and pause/resume in Android Auto. Rating controls require a playing track and writable Plex source.

The P0 fix was verified on Pixel 10 Pro and the real Android Auto app through DHU: foreign modern/legacy controllers and package-spoofing attempts were rejected; 67 serialized MediaItems and 23 legacy descriptions had no credential markers; artwork and playback worked. See the [verification report](docs/security/media-session-p0-2026-09-20.md) for details and limitations.

Validation: all 270 Android tests passed with per-class process isolation; debug lint, release vital lint, signed release assembly, and APK signature checks passed. The signed 1.1.15 (77) APK installed over the existing Pixel app and launched successfully. See [Android validation](docs/ANDROID_VALIDATION.md) for the full record.

## v1.1.14 — continuous sonic radio and a steadier player

Version code: **76**.

- Track Radio refills from the last played song, deduplicates by artist/title, and avoids the last 100 radio-session plays.
- Settings > Track Radio adds a starting sonic-distance slider (default 0.25). Sparse batches widen by 0.05 at most twice, resetting each batch.
- Fetch up to 100 candidates for up to 20 distinct songs. Empty sonic results never switch to an unrelated automatic mix; clearing the queue ends radio.
- Player ratings sit beside playback status. Title, artist, and album use single-line scrolling overflow with consistent spacing.
- Horizontal skip gestures move only the artwork, keeping metadata and controls stationary. Portrait artwork uses available space while preserving controls.


Validation: 265 tests passed with class isolation; the final sizing adjustment also passed 13 focused layout/swipe tests and debug lint. Strict UI audit, signed release assembly, release vital lint, and APK signature verification passed. ADB update installed successfully on Pixel 10 Pro; package manager confirmed 1.1.14 (76). Michael accepted the updated player layout on Pixel; longer-term Track Radio listening evaluation continues.

## v1.1.13 — a richer room display and album browsing

Version code: **75**.

- Restored the house-jukebox room display with large artwork, playback controls, queue, search, fullscreen, and idle now-playing view.
- Tonight’s picks brings back four equal categories. Artwork and the grid adapt to the available space, with larger covers on bigger screens and a manageable number of choices.
- Browser guests get artwork, playback progress, and selectable Nocturne, Aurora, and Ember themes.
- Artist searches open albums first; select an album to see its tracks. Library and connected-source albums show cover art and browse chronologically, with unknown years last.
- Guests can join using the short local address and four-letter room code. Display controls retain a separate four-digit code, with clearer recovery for expired invitations.
- Fixed slow Plex queries that prevented picks from loading and blocked requests in the optional integration. Browser submissions show progress and allow more time for library verification.
- Moved optional integration instructions into a dedicated setup guide.

Validation: 248 Android tests passed with test-class isolation, debug lint, release lint, the signed release build, and strict UI audit. All three browser suites passed. Live Pixel checks verified artwork, album navigation, picks, and an accepted integration request; the responsive display was checked from phone size through 4K.

## v1.1.12 — remote Plex connections and startup update prompts

Version code: **74**.

- Plex connections use remote endpoints only, preferring direct access before Relay.
- Opening the app rediscovers the saved server's remote address using the existing login. Saved queue streams and artwork follow the current endpoint and token.
- Automatic update checks are enabled by default and run on each fresh launch. Existing opt-outs remain respected.
- An available update opens a clear Update now / Later prompt. Update now downloads and verifies the APK, then opens Android's installer. Long release notes keep actions visible; downloads support cancellation and retry.

Validation: all 238 tests passed with test-class process isolation, plus debug lint and the strict UI audit. The initial shared-process run hit Compose idle timeouts in the existing swipe suite; that suite also passed independently. Real Wi-Fi-to-cellular playback and Android installer acceptance remain device checks.

## v1.1.11 — shared Plex access and better library browsing

Version code: **73**.

- Owners can prepare a dedicated Plex sharing library and publish a separate non-admin MusicGrabber connection. Approved shared users discover it automatically.
- Download the portable setup ZIP from a computer through the phone's temporary setup page, then extract it into a Plex-accessible folder. No MusicGrabber source changes are needed.
- Music acquisition settings show connection and publication status clearly, with connection editing on demand and the configured server URL prefilled for shared setup.
- The optional integration recognizes existing library matches before submitting a request. See the [setup guide](docs/MUSICGRABBER_SETUP.md) for configuration.
- Android Auto artist and album browsing uses the full letter index. Search supports result pagination and punctuation variants such as Franco Unamerican / Franco Un-American.

Validation: 228 unit tests, debug lint, setup ZIP checks, rendered UI checks, and live Pixel owner/shared-user setup and acquisition checks. Android Auto changes still need a real head-unit check. Further acceptance details and limits are recorded in [the validation notes](docs/acquisition-library-auto-validation.md).

## v1.1.10 — smooth player swipes and stable controls

Version code: **72**.

- Swipe left for next or right for the same previous/restart action as the transport button.
- The player follows your finger, completes on release beyond halfway or with enough
  flick momentum, and springs back for shorter or cancelled drags.
- Two-line titles reserve their space. Portrait playback and discovery controls stay
  above navigation while artwork and metadata can scroll independently.

Pixel verification confirmed right swipes restart playback and return to the previous
track. Layout regression tests cover short portrait screens, the full navigation frame,
landscape, and stable button positions across title lengths. All 161 unit tests and
full debug lint passed.

## v1.1.9 — optional integration settings

- Added an optional MusicGrabber connection in Settings, with protected credentials,
  computer-assisted setup, session recovery, and request status.
- Connection and room permissions are documented in the
  [integration setup guide](docs/MUSICGRABBER_SETUP.md).
- At this release, shared read-only Plex libraries could not use the integration
  or host rooms.

Version code: **71**, superseding acquisition test candidates through code 70.

- Acquisition polling is paced, connection checks are cached, and the visible
  request status updates through Queued. Retry lookup is reserved for search failures.

Validation: 152 unit tests, debug lint, signed APK checks, and live Pixel acquisition
through MusicGrabber, Plex indexing, and queue insertion. Physical TV and live
Tailscale routing were not tested. Details are recorded in
[ANDROID_VALIDATION.md](docs/ANDROID_VALIDATION.md).

## v1.1.8 — organized Settings and music tuning

Version code: **65**. Pixel Settings navigation, replay-window persistence, Rooms/Back navigation, and playback state checks passed. The owner authorized publication after Pixel checks; no physical TV tests were run, as requested.

Validation: 115 tests, full debug lint, and signed release checks passed. Installed
over v1.1.7 on Pixel; unlocked-device checks are recorded in docs/ANDROID_VALIDATION.md.

- Settings is organized into Appearance, Playback, Automatic mix, Automatic ratings,
  Plex account, and About & updates. Larger displays keep categories beside details.
- Rooms opens directly from its shortcut, with consolidated hosting controls,
  playback transfer/take-back, and separate guest/display QR dialogs.
- Tune completion boosts, skip penalties, repeat-play influence, and automatic
  selection preference with simple stepped controls and calculated examples.
- Avoid recent repeats defaults to one week and is configurable in Automatic mix.
  Uses Plex last-played timestamps plus local playback starts, completions, and skips,
  independently of rating consent. Already queued automatic tracks are rechecked;
  manual requests and Track Radio remain available.
- Rating and selection-strength defaults preserve existing behavior. Automatic rating tuning requires explicit
  opt-in; selection tuning works independently. Settings stay local to each device.
- Rating updates serialize with explicit votes, and failed automatic writes do not
  prevent local listening history from being recorded.
- Existing consent, rated/unrated share, Plex setup, palettes, and queued tracks are
  preserved. New selection settings affect the next automatic batch.

## v1.1.7 — landscape player and live rating feedback

Version code: **64**.

- Phone landscape separates song details from progress and playback controls, with spacing that adapts to available height.
- Compact landscape navigation leaves more room for the player. Track Radio and Discover sit beneath artwork on short screens.
- Thumbs-up/down updates the visible rating after Plex confirms the change. Half-stars and a numeric rating make small changes visible.
- Rating feedback preserves playback position and survives later playback updates. Failed or delayed votes cannot incorrectly update another song's display.
- Automatic Plex rating changes remain opt-in and disabled by default.

The owner accepted the fixes on Pixel. Validation includes 78 tests, rendered portrait/landscape checks, full debug lint, and the signed release build.

## v1.1.6 — automatic Plex ratings require opt-in

Version code: **63**.

- Automatic Plex rating changes are now **off by default**, including for existing users upgrading.
- Enable them in **Settings → Automatic Plex ratings** if you want listening completions and skips to adjust your Plex song ratings.
- The setting explains how ratings change, that changes are saved to Plex and can replace your own ratings, and that disabling does not undo earlier changes.
- Explicit thumbs-up/down votes still change ratings. Automatic mixes, play counts and listening history continue to work.
- Configurable rating and selection weights are planned for a future update.

Validation: all 71 unit tests, debug lint, and signed release build. This update has not been device-tested.

## v1.1.5 — artist albums in search

Version code: **62**.

- Searching an artist, such as Tesla, shows clickable album entries.
- Includes subsequent pages of artist releases and removes duplicate album matches.
- Direct song-title matches remain available alongside albums.

The owner confirmed the fix on Pixel. All 68 unit tests passed.

## v1.1.4 — share Harmonicast

Version code: **61**.

- Settings → Share app displays a QR code pointing to harmonicast.app.
- Phones can share the website link through Android’s share sheet.
- Browser guests get a Get the Android app link and installation guidance.
- Installing remains optional for browser guests; the website links to the latest APK.

## v1.1.3 — TV navigation and live voice search

Version code: **60**.

- Subtle TV focus outlines and focus restoration across pages, dialogs and external screens.
- TV text fields open the keyboard on OK, and keyboard Search submits and dismisses it.
- Microphone buttons support spoken text; TV uses direct Android speech recognition.
- Search and library filters update automatically after a brief typing or speech pause.
- Album search matches open the existing album page instead of expanding into all tracks.
- Album pages label the return control Back and initially focus it on TV.

The owner accepted the Shield changes and confirmed spoken recognition.
Voice input uses the installed speech provider and may require microphone permission.

## v1.1.2 — in-app updates

Version code: **59**.

- Check GitHub for updates from Settings, with optional daily checks on launch.
- Read release notes, download a verified APK, and open Android’s installer.
- Verify checksum, package, signing certificate, Android compatibility and newer version code.
- Remove unused external-server and acquisition code.

Automatic checks are off by default. Installation requires user confirmation.
The owner confirmed successful in-app upgrades on both Pixel and Shield.

## v1.1.1 — artist release browsing

Version code: **58**.

- Artist library browsing now includes singles and EPs alongside albums.
- Preserves sorting, pagination, and library identity checks.
- Owner verified the fix on Pixel; regression tests cover singles-only artists and pagination.


## v1.1.0 — first public Android release

Version code: **57**. Signed GitHub APK from main is the supported distribution.

- Standalone Plex playback on phone, tablet, TV, and Android Auto.
- Nocturne redesign, selectable palettes, paged browsing and Auto artwork grids.
- Nearby rooms, bundled guest/display pages, native TV transfer and take-back.
- Playlist Play/Shuffle fixes, actual Auto connection detection, charging screen setting.
- Background wake handling, metadata preservation, and recovery improvements.

Install over the existing same-key APK to preserve Plex settings and local data.

## Release rules

Build with android/build-release.sh, verify signature/version, and publish the
non-prerelease vX.Y.Z tag from main with signed APK and SHA-256. Keep signing keys
and credentials out of Git.

## In-app update compatibility

Publish stable releases as `vX.Y.Z` with one signed `harmonicast-X.Y.Z.apk` asset.
Keep the application ID and signing key, and increase Android versionCode on every
release. The updater reads GitHub's SHA-256 asset digest and verifies the downloaded
package identity, signing certificate, Android compatibility and newer version code.
Drafts and prereleases are excluded. A signing-key change requires a separate migration.
