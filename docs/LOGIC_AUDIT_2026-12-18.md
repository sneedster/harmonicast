# Harmonicast logic audit

December 18, 2026 · Baseline Android v1.1.31 (96), GitHub main at `46fa93c`

The audit used a debug build based on v1.1.31. The [v1.1.32 release notes](../RELEASES.md)
cover the subsequent signed build for testing on a device.

## Follow-up in v1.1.33

The release separates ordinary navigation from rating a song. The previous
build could send a second rating change for the skip triggered by a thumbs
down. A controlled test went from 5.0 to 4.0 to 3.7. With v1.1.33 the same
vote stops at 4.0 and the automatic track advances once. Pressing Next alone
leaves the rating untouched, including when upgrading with a saved skip penalty.

The new [minimum rating](SMART_PLAYBACK.md#skip-without-changing-a-rating)
filters automatic selections before they start. Changing it while a refill
was reading Plex could leave an empty queue. The fix retries that refill
from the saved shuffle position. In a separate sparse test only the last
two of 2,503 positions qualified. The shuffle and the report found both.

The car’s **For you** folder used to contain just two actions. It now includes
the three rediscovery mixes, the three smart playlist examples, personal
smart playlists and a presets folder. Browse tests use the same Media3
commands a head unit can send, including selections with only a media ID.
See [Android validation](ANDROID_VALIDATION.md) for measured coverage and
the device checks that remain.

## Follow-up in v1.1.33-preview

The following sections record the preview, the original audit and v1.1.32
behavior. The [smart playback guide](SMART_PLAYBACK.md) describes current
controls and listening behavior.

- Relative transport commands now run in order. The service checks the identity
  of each queued occurrence again before a gapless transition or mix can take
  it. Choosing a new song cancels old transport work. A failed lookup can be
  retried without dropping the pending request.
- Preparing a decoder could disable Previous on a connected controller.
  The service now keeps its own queue controls available after track changes.
  Car browse responses also respect the requested page size, including
  smaller pages inside the queue and long playlists.
- Phone and TV searches can page through each personal index. Long playlists
  retain order across pages. Saved smart lists and ordinary playlists can
  start from a selected result. Voice and Android Auto searches remain bounded.
- A sparse shuffle that finds nothing in the initial batch can now check the
  rest of the permutation with compact metadata pages for libraries of up to
  100,000 tracks. Larger libraries retain the bounded scan. The shuffle report
  separates positions checked, queued picks and exclusions. Listening stats
  cover actual completions and skips.
- Smart transitions use Plex loudness analysis when available. Album playback
  stays in sequence, and volume leveling is optional. No server-side analysis
  job, media conversion or changes to the library are required.
- Sonic journeys can insert connecting songs before the exact next queue
  entry. A new request takes priority. The preview shows how much music the
  path would add and checks the destination again before inserting anything.
- Leaving an unavailable track no longer counts as a skip for history or
  automatic ratings. Retry reopens that track. A media button from a stale
  session can no longer advance the current queue via the anonymous
  [legacy browser lookup](security/media-session-p0-2026-09-20.md).

## What made random feel narrow

There was no equal-probability, whole-library action. The automatic mix tries to fill eight out of ten slots from rated tracks by default. It then gives higher ratings more weight and spreads albums. With only 5% of a collection rated, 80% of slots directed to that group would give a typical rated track **76 times** the opportunity of an unrated track before rating weights, album spacing and exclusions. The percentages in this example are hypothetical.

There were two additional problems. The **Your automatic mix** card could retain a previously selected discovery filter, and every discovery refill started with the same four sorted pages. In particular, a large Never played pool could keep drawing from the same alphabetical prefix. The ordinary weighted mix already asked Plex for fresh random samples. Its 100-row requests did not by themselves prove a fixed set of 100 songs.

### Controlled comparison

This experiment used the app's two selectors with 10,000 generated tracks. Each track had a different album, 500 had a rating of 10 and the rest were unrated. The weighted mix received fresh samples of 100 per pool, with no duplicates inside a sample, for each batch of five. Both selectors started with seed 314159. Repeat protection was off to isolate the effect of the rating preference.

| First 1,000 picks | Rated | Unrated | Distinct tracks | Repeat picks |
| --- | ---: | ---: | ---: | ---: |
| Default rated share of 8 in 10 | 800 | 200 | 605 | 395 |
| Shuffle library | 53 | 947 | 1,000 | 0 |

These figures describe the fixture. The actual proportion of rated music, repeat window and album distribution on the listener's server can change the result. In particular, the default week of repeat protection can exclude a previously selected song.

## Changes for v1.1.32

| Area | Change | Regression coverage |
| --- | --- | --- |
| Shuffle library | Separate Home, Library and Android Auto actions. Shuffle a permutation of the entire selected section's row positions, bypassing rating slots, rating weights and album preference. Keep the repeat window and request priority. | LibraryShuffleTest, AndroidAutoSearchTest, SettingsScreenTest |
| Mode changes | Carry an explicit mode to the service, reset the automatic tail once, and reject late results after the mode, profile or queue changes. | LibraryShuffleTest, RadioContinuationTest |
| Rediscovery | Start with a fresh sample of the filtered section. Use bounded older pages for sparse results. Keep strict history and rating checks. | ListeningFeaturesTest, ReplayWindowTest |
| Queue | Handle repeated entries individually in the app. Remove a tapped queue entry when selecting it. Put newly queued albums and playlists ahead of prefetched tracks. Replace a collection and its offline flag in one commit. | LocalHarmonicastCoreTest, SettingsScreenTest, AndroidAutoSearchTest |
| Navigation | Discard forward history for an explicit collection start. Clear previous and forward entries on profile reload. Keep ordinary Previous and Next behavior. | PlaybackHistoryTest |
| Profiles and search | Keep each server's credentials and result together. Discard stale server, artist and playlist responses. Clear old search and playlist views on source changes, retain direct track hits if album expansion fails and guard delayed writes from an old profile. | PlexSelectionTest, ReplayWindowTest, AppProfileTest, manual checks below |
| Offline | Shuffle saved downloads independently of the online mix. The explicit queue remains finite. | OfflineListeningTest for queue behavior, manual check for the new button |

### Scope and limits

- A **position** is a Plex library entry. Multiple releases of the same recording can appear. If Plex changes its sort order or the library is edited during a pass, positions can move. A changed count starts a fresh pass. An explicit restart can discard already queued picks, which are counted as visited.
- The saved shuffle state consists of size, seed and cursor. The app reads a stable title-sorted listing at individual offsets, up to four concurrently. It keeps the full sequence of positions in memory only during selection. It does not copy the complete music catalog or create a permanent Plex playlist. The server must provide an accurate total and honor offsets. A two-million-row safety limit bounds memory.
- A normal rolling refill needs one section row per successful pick. Exclusions or a size change may require more. Plex metadata refreshes, artwork and audio cache requests are separate. With a very sparse eligible set, each large-library scan stops after the larger of 32 positions or twice the requested count. An empty partial scan offers another shuffle. A failed request leaves the cursor available for retry.
- The one-week repeat window is unchanged. It counts local starts and skips as well as Plex play dates, even if automatic ratings are off. For a fully unrestricted history window, select **Settings → Automatic mix → Avoid recent repeats → Off**. Manual requests and the current song still take precedence.
- Audio processing, sound quality, streaming transport, rating consent, server configuration, acquisition providers and release signing were outside the logic changes. The initial audit used generated data. The release checks below also exercised a real Plex library without starting playback.

## Other audit findings

| Area | Assessment and next test |
| --- | --- |
| Library and search | Browsing is paged. Direct indexed song search and Android Auto search remain limited to 40 results. Direct album/artist query results start with the first page. Album expansion can be slow for broad artist matches. Add explicit continuation and a canceled-search test before widening the initial queries. |
| Playlists | Browsing uses 100-row pages and advances past unavailable entries. Full playback still requests the entire playlist, which can be expensive. Check large smart playlists on the target server before claiming they never truncate. |
| Radio and ratings | Artist Radio deliberately uses an artist constraint and a sonic-distance threshold, remembers 100 radio tracks and can stop on a sparse collection. Automatic Plex rating changes remain opt-in. Use Shuffle library when you want the entire collection. |
| Downloads and cache | Explicit saves and rolling cache have separate ownership. Test storage pressure, offline restarts and transitions between Wi-Fi and mobile data on real hardware. |
| Rooms and acquisition | Browser fixtures and local service tests can validate UI, request ordering and relay responses. Nearby Bluetooth handoff, real guest devices, and a live acquisition followed by Plex indexing remain external checks. |
| Session and updates | Keep the existing [device-test caveats](CODE_REVIEW_RESPONSE_2026-09-27.md) for media buttons, local transport, and room discovery. Check upgrades with the signed release APK. The audit's debug APK cannot update a release installation in place. |
| Concurrent controls | The service ignores another advance while one is already running. Check rapid changes between modes and collections over a slow link. A skipped command may require another tap. |
| External queue selection | The app sends both the row and track ID when playing from its queue. An external controller that supplies only a track ID cannot identify which occurrence to remove. Check duplicate selections in an actual vehicle before promising the same behavior there. |

### Lint findings to revisit

The artwork provider exports read-only image handles and converts them to JPEG. The media browser checks controller access, but service start actions use a separate path. Review those actions before a wider release. The native room handoff also holds a wake lock with no timeout. Test long handoffs, disconnects and battery use before changing that behavior. The ViewModel receives the application context at the current call site. A generic context field still triggers lint. Other warnings include dependency versions, optional hardware declarations, old XML layouts, drawables and unused resources.

## Plexamp comparison after the preview changes

[Plex’s feature list](https://www.plex.tv/plexamp/) spans multiple platforms
and subscription tiers. The table compares everyday Android listening tasks
with the Android preview. Similar controls do not establish identical audio
results or recommendations.

| Listening task | What the preview supports | What remains |
| --- | --- | --- |
| Let music flow | Smart overlap based on measured intros and endings, gapless ordered albums and optional gain leveling | Verify how the transitions sound on the phone, including Bluetooth, audio interruptions and screen-off operation. |
| Discover music | Whole-library shuffle, weighted mixes, separate Artist and Sonic Radio, a three-song detour, mixes from 2–8 artists or albums, and sonic journeys between two picks or into the queue | The preview does not cover the full Guest DJ range, Sonic Sage or continuous Album Radio. [Plex sonic analysis](https://support.plex.tv/articles/sonic-analysis-music/) is needed for sonic routes. |
| Keep control of the queue | Stable entries for repeated songs, ordered transport actions, request priority, retries, and playback from a chosen collection row | Test hardware controls and reconnects in the car. A paused or interrupted blend needs a real-device check. |
| Find and organize songs | Personal search with more pages, advanced filters, local smart playlists and owner edits to manual Plex playlists | Saved rules stay on this device. Validate edits on a disposable playlist. In-car, guest and voice searches stay bounded. |
| Understand selections | Selection reasons, recent history, weekly trends and a shuffle eligibility report | History is limited to 500 events on this device. It cannot reconstruct listening across all Plex clients. |
| Use other outputs | Android Auto, TV, room sharing, receiver transfer, downloaded music and a rolling cache | This preview does not add lyrics, Chromecast, AirPlay or desktop clients. |

### Original assessment at v1.1.32

| Capability | Harmonicast v1.1.32 | Priority at initial review |
| --- | --- | --- |
| Shuffle, stations, autoplay | Separate library shuffle, weighted mixes, rediscovery modes, Artist Radio and automatic continuation. | Verify long sessions on a real large library first. |
| Library and playlist control | Browse Plex playlists, play or queue collections and individual tracks. No equivalent in-app smart playlist builder. | Add filterable song browsing and saved rules with a visible matching-track count. |
| Sonic discovery | Artist Radio and a three-track sonic detour. No equivalent multi-artist or multi-album mix builder, Sonic Adventure or complete Guest DJ set. | Add multiple seeds with explicit artist and track limits, then test sparse libraries. |
| Listening history | Recent tracks, repeat protection and adaptive ratings. No equivalent listening-statistics dashboard. | Show why a song was selected and how many distinct tracks were heard in the last week. |
| Offline and driving | Saved downloads, offline shuffle, rolling cache and Android Auto. | Validate real reconnects and vehicle controls. |
| Other features | Lyrics, casting and desktop clients remain outside this pass. | Keep separate from queue reliability. |

## Validation during the initial audit

- **Android tests.** The Gradle rerun passed all 476 tests in 67 isolated classes. An extra experiment running all classes in one JVM hit a Robolectric Compose idle timeout in AcquisitionPickerTest. Both picker tests passed in a separate Gradle worker. The combined run also logged resource cleanup warnings from the test environment. Keep per-class isolation enabled.
- **Lint run.** The first debug lint run completed with zero errors and 39 warnings. Final production analysis also found no errors. A second full Gradle validation run did not finish within the hour.
- **Build.** The debug APK assembled with Java 21 and Android SDK 35. Android build tools confirmed the package, version 1.1.31 (96) and a valid debug signature. The version was intentionally left at the base checkout's value. This APK is for testing and cannot upgrade a release installation.
- **Test reliability.** An initial Gradle run reported five failures across four classes. Two local HTTP fixtures stopped listening before a cold client started, a reflection test still used the previous method signature, and two room cases collided with an occupied port. The HTTP fixtures now close after the client returns. The timeline test uses the new signature. Room tests allocate a free port, leaving the app's port 8788 unchanged. The four corrected classes, Android Auto guest-room tests and three new selection tests passed together, 35 tests in all.
- **Synthetic ordering.** The Kotlin permutation visited each position once for 39,055 and 100,003 positions. With 5,000 deterministic seeds on 1,000 rows, the ten consecutive blocks of 100 received 548, 506, 456, 492, 511, 521, 483, 504, 491 and 488 first picks. This is a repeatable check for gross bias.
- **Synthetic queue.** A local harness served 39,055 distinct entries through the Plex HTTP interface, with one in twenty rated and the weighted setting at All rated. The repeat window was off to isolate selection. The harness recreated the core every 113 picks while retaining storage. All 39,055 entries appeared once across 346 core instances, including 1,953 rated and 37,102 unrated tracks. This exercises selection and queue persistence with generated JSON. It does not measure network latency, server sort stability or actual listening.
- **Default repeat settings.** In a 503-entry fixture, a manual request played first. Every one of the 373 eligible automatic tracks appeared once. The 130 excluded rows covered unavailable files, Plex play dates, recent local history, the current song and the manual request. This run published each selected track to local playback state and recreated the core every 37 automatic selections.
- **Browser.** All three project Playwright scripts passed against their local fixtures. These cover acquisition setup and search, guest entry and recovery, the kiosk display, focus, layout and stale results.
- **Python.** All 16 sharing-probe tests and three SoulSync relay tests passed locally. No live acquisition or server configuration changes were made.

Run `scripts/release-check.sh` with Java 21 and SDK 35 for the Android debug build, unit tests and lint. Use `python -B -m unittest discover -s scripts/tests` and `python -B -m unittest discover -s services/soulsync-relay` for Python. The scripts matching `scripts/*browser-test.cjs` use Node with Playwright on `NODE_PATH` and an installed Chromium executable in `CHROMIUM_PATH`.

## Follow-up checks for v1.1.32

The full debug build, tests and lint completed on the versioned sources. All
476 tests passed in 67 isolated classes with no failures, errors or skips.
Debug lint reported zero errors and 39 warnings.

For a read-only check against a large Plex library, the app's queue code
requested random positions and rechecked each track's metadata. The first
100 picks returned 100 distinct track IDs across all ten equal ranges of the
title-sorted library. The queue was recreated twice during the sample.

A separate local run used anonymous flags for each position in that library.
With the seven-day window on, it picked every eligible position exactly once
and left recent plays out. With the window off, it picked every position once.
This tests the selection logic on a fixed snapshot. It does not include a
phone's local skip history, concurrent library edits, or actual audio playback.

## Acceptance on a device

1. Note the active repeat window and current queue. Queue two requests, start **Shuffle library**, and confirm both requests stay ahead of automatic picks. Check the next 30 entries for distinct Plex IDs, including unrated music.
2. Start **Never played**, then **Your automatic mix**. Verify the settings selection returns to **Your usual mix**. Set the rated share to All rated, then start **Shuffle library** and confirm it still reaches unrated tracks. Restore the prior preference.
3. Use a playlist with a deliberate repeat. Remove the later occurrence and play the earlier one from Up next. Check that the remaining order survives. After Previous, explicitly play another album and confirm the new album starts.
4. Restart the app during shuffle. Check continuation and measure cold start and skip times on both LAN and mobile. Switch libraries or sign out during a load and verify no old artwork, queue, history or results return.
5. Turn off connectivity. In **Downloads**, shuffle saved tracks and allow the queue to finish. Reconnect, then start **For you → Shuffle library** in Android Auto. Check actual vehicle controls separately from browser tests.
