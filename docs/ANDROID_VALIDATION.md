# Android validation

## v1.1.33 · 2026-12-18

The [stable release](https://github.com/sneedster/harmonicast/releases/tag/v1.1.33)
uses the Android tree at `dc379f4`. Packaging ran separately from the
debug build. Per-file checksums matched the same tracked Android sources
before and after packaging.

| Check | Result |
| --- | --- |
| Package | `io.github.sneedster.harmonicast` · `1.1.33` · version code 99 |
| SHA-256 of `harmonicast-1.1.33.apk` | `dbf15fc4d7f0810a04fac74cbf8d42690404d33392fcd36022ae0d3de564074f` |
| Android | 653 tests in 85 isolated classes with no failures, errors or skipped tests. Debug and signed release assembly passed. |
| Lint | Zero errors and 39 existing warnings, unchanged from v1.1.32. Release vital lint passed. |
| Companion | 16 script tests, 3 relay tests and 4 browser suites passed. The browser exercised acquisition, display recovery, kiosk and guest controls, and the 87-preset MilkDrop display. |
| APK | Signature verified with the same certificate as 1.1.32 (97) and 1.1.33-preview (98). The app is non-debuggable. Package manifest and permission declarations match 1.1.32 apart from the two version fields. ZIP integrity, alignment and bundled display assets passed. |

### Shuffle and ratings

A generated library with 40,299 positions contained unrated songs, explicit
zeroes, values on either side of the cutoff, recent plays and 318 missing
stream references. The test kept the weighted mix preference at All rated
and selected Shuffle library. It recreated the queue every 113 selections.
Every run matched its expected filtered permutation exactly, with no repeats.

| Minimum | Repeat filter | Unique picks / eligible | Picks at the minimum |
| --- | --- | ---: | ---: |
| 1.0 | One week | 29,136 / 29,136 | 2,913 |
| Off | Off | 39,981 / 39,981 | 3,075 rated zero |
| 10.0 | One week | 17,482 / 17,482 | 2,913 |

A separate read-only Plex sample selected 100 distinct eligible songs
across all ten equal ranges of the library and three queue instances.
The shuffle report then read 41 metadata pages. Its counts agreed with
an independent tally using the same projected metadata, default filters
and empty device history. These checks neither opened audio streams nor
changed server ratings.

The rating tests preserve unrated songs and the exact cutoff. They cover
upgrades with an old skip penalty, a single deduction for thumbs-down,
a delayed vote after a manual replay, preset changes, sparse results,
saved downloads, a change during refill and a prepared transition.
[The phone screenshot](validation/automatic-mix-1.1.33/minimum-rating.png)
comes from an Android UI test.

### Car controls and device checks

The 18 Android Auto browse and search tests exercise a connected Media3
browser. They cover the expanded **For you** folder, the shared smart
playlist examples, saved playlists and mix presets, guest privacy,
duplicate queue rows, playback from another page and search.

Use the [listening guide](SMART_PLAYBACK.md) for the remaining physical
phone, car and TV checks. The simulated sessions do not establish real
head-unit layout, uninterrupted audio or sound quality on a device.

## Smart playback preview · 2026-12-18

The [GitHub prerelease](https://github.com/sneedster/harmonicast/releases/tag/v1.1.33-preview)
uses the signed APK built from local Android sources at `66b333d` on
`feature/smart-mixing`, based on v1.1.32 at `497c4e3`. The public tag
contains a snapshot of the same Android source tree with updated documentation.
See the [smart playback guide](SMART_PLAYBACK.md) for controls and phone checks.

| Check | Result |
| --- | --- |
| Signed APK | `android/releases/harmonicast-1.1.33-preview.apk` |
| Package | `io.github.sneedster.harmonicast` · `1.1.33-preview` · version code 98 |
| APK SHA-256 | `92a04576489eddd111f46e7fd13f683ab33136745749b4c9e3ab5913f12fc77f` |
| Upgrade identity | `apksigner verify --print-certs` passed. The signing certificate matches the locally verified v1.1.32 APK (97). |
| Android checks | 628 tests in 84 isolated classes, no failures, errors or skips. Debug assembly, debug lint and signed release assembly with vital lint passed. |
| Lint | Zero errors and 39 warnings. The same warnings were present in v1.1.32. |
| Companion checks | 16 script tests, 3 relay tests and 4 browser suites for acquisition, display recovery, kiosk/guest controls and MilkDrop passed. |

The full unit suite ran on `1517fde`. Debug lint then flagged eleven uses
of a Media3 API on one queue control helper. The only code change after
those tests was adding `@OptIn(UnstableApi::class)` to that helper. Debug
lint and the signed release build ran on the annotated sources.

The queue helper's JVM instructions matched across the tested JAR and new
debug and release classes after normalizing constant pool indices and
spacing. The signed APK passed ZIP integrity and alignment
checks. The manifest matched v1.1.32 apart from version fields, including
all 16 permission declarations. The APK is non-debuggable.

To verify the prerelease download, save both release assets in one folder.
Run this command from that folder.

```bash
sha256sum -c harmonicast-1.1.33-preview.apk.sha256
```

To rebuild with the project’s release keystore configured, use Java 21 and
Android SDK 35. The release script runs the Android checks before signing.

```bash
VERSION_NAME=1.1.33-preview VERSION_CODE=98 ./android/build-release.sh
```

A separate rebuild can have a different digest. Use
version code **99 or higher** for the next stable release. The preview uses
the existing app ID and data. Android normally blocks installing v1.1.32 over
it because that release has a lower version code.

### Player and queue checks

- `SessionHandoffTest` plays generated 44.1 kHz, stereo, 16-bit WAV data through
  the service, ExoPlayer and the app’s audio processor under Robolectric. Two
  eight-second album tracks reached one simulated Android output in order.
  All 2,822,400 PCM bytes matched, including both sides of the join. The
  fixture uses silence for the initial 20 ms to accommodate Media3’s startup
  ramp. Both tracks received one completion each.
- A second test uses two players, controlled output clocks, a generated
  loudness profile and a connected Media3 browser. It checks simultaneous
  gain changes, adoption of the already playing decoder, retained position,
  controller pause and seek, visibility of only the current song, and private
  media URI removal. Further tests exercise missing analysis, slow startup,
  interruptions, retries, manual skips, setting changes and late requests.
- After prepare, Media3 forwarded the decoder's one-track view of the
  available buttons to a connected controller. Previous could disappear.
  A connected browser now makes three rapid skips through two identical
  entries, goes back and returns to the same song without consuming the
  queued successor. A separate check pauses and resumes an active blend,
  then uses Next and verifies the incoming intro never starts over.
- In a separate timing exercise on the same classes as the unit suite, seven
  handoff, gapless, late request and controller cases ran alongside the
  play-count check. All eight passed five rounds each, 40 cases total.
  A further round using the annotated debug classes passed all eight cases.
- A controller could restart audio on Next while paused. The regression
  test verifies silent navigation through Next, Previous and the app’s Next
  action, then checks that starting a collection plays exactly one song.
- The car browser previously returned 39 tracks for a 20-row request.
  Media3 logged an exception even though the original assertion passed.
  Three tests reproduced the error. The 15 Android Auto browse and search
  tests now pass. They check 20 and 19 rows in order, one-row pages, nested folders,
  smart lists and a page calculation that would overflow a 32-bit integer.
- A request committed just before Media3’s automatic item change exposed
  an ordering race. A 10 ms successor caused all five runs of a separate
  reproduction to stall before the repair. All five resumed the request
  afterward, as did eight ordinary-length runs. The checked-in tests cover
  both callback orders. The displaced track remains available in the queue.
- The timeline fixture now sends the real end-of-playback callback. It
  waits for one completed event in local history and checks one stopped
  report to the fake Plex server, with no separate scrobble request.
- A deliberately missing audio file used to yield a silent player and a skip
  entry when moving on. After the repair, two taps on Retry reopen the
  same song once and leave the following song queued. Choosing Next instead
  leaves the failed song out of skip history and automatic rating updates.
- The notification control test on simulated Android 9 and 15 exercises the
  actual Media3 Next action. A live action advances one track. Actions without
  the current session route leave both the playing track and queue intact.
  The legacy media browser still receives its binder. Physical controls need
  a separate check, particularly after reconnecting a headset or car.
- Play next previously allowed a waiting request to split an 88-track
  playlist after track 40. With the fix, restarting at the boundary yields
  track 41. A later request still takes priority. A seeded model in
  `PlaylistPagesTest` compares 180 operations against the full unpaged
  order, including duplicate tracks, edits, prefetching and restarts.
- A separate simulation ran five seeds with 20,000 operations each using
  just four song IDs to force duplicates. An independent queue model
  matched the app across 88,546 entries and 3,922 recreated queue instances.
  All 7,698 stale taps and 25,150 displaced preparations were rejected.
  This exercise used in-memory storage and no Plex connection.
- A separate concurrency exercise used eight clients of the same local
  queue in 25 rounds. Four producers submitted owner, guest and acquisition
  requests, including 1,000 duplicate deliveries. Four other clients
  competed to play, promote or remove entries. Each of 3,000 unique
  requests was accounted for exactly once. The run included 1,694 ordinary
  dequeues, 353 prepared handoffs and 953 removals, with an empty queue
  after each round. These counts depend on task scheduling.

### Read-only checks and offline replays

The following figures describe a snapshot of one Plex server. No real songs
were marked played, no playlist edits were sent to it, and no server setting
was changed.

- Live read-only shuffle requests drew 100 distinct tracks across all ten
  tenths of a 40,299-position section, using three queue instances. Four
  picks were rated and 96 were unrated. Individual sessions can vary.
- A separate local replay used one row per position with only rated, recent
  and playable flags. With the seven-day filter, the selector reached all
  40,184 eligible positions across 356 queue instances. With the filter off,
  it reached all 40,299 across 357 instances. Neither replay repeated a
  position before exhausting the pass. Neither included private phone history.
- An offline planner check used 160 loudness profiles and 25,440 possible
  ordered pairs, treating them as unrelated tracks. 158 profiles passed the
  planner’s input checks. The planner selected 24,368 overlaps with a 7.3 s
  median. None exceeded the 8 s setting or overlapped two regions classified
  as foreground. Checking all 11 settings from 2 to 12 seconds produced
  279,840 pairs and settings with 268,048 overlap plans. Over 5.6 million
  sampled gain pairs stayed in range, followed the intended direction and
  preserved the protected edges. Audibility needs a listening test.
- The personal track index returned 1,592 direct hits for a common search.
  An unplayed rule returned 37,214 matching positions. A 40,325-entry
  playlist spanned 41 projected pages. Three sonic routes returned 12, 18
  and 19 tracks. These operations used the server’s existing analysis.
- All 14 regular playlists agreed on ID, GUID, title, creation time, duration
  and count in the index and detail endpoints. Their update timestamps could
  differ on reads. The editor checks those stable fields and verifies exact
  occurrence IDs before moving or removing rows. All 28 sampled first and
  last pages had the expected offset, count and item IDs. Actual mutations
  were tested against fixtures only.

### Shield and PC visualizer checks

- The APK contains the renderer, all converted presets, both license notices
  and the updated room display. Each asset was compared byte for byte to
  the checkout. The renderer and converted presets were loaded directly
  under a policy that disallows dynamic code evaluation.
- A Chrome WebGL 2 session cycled through 87 distinct MilkDrop 1 presets
  before any repeat. The paired display browser test exercised on-demand
  loading, forward navigation, closing and reopening, reduced motion, and
  stopping level requests. Its local room fixture observed no outside
  requests or changes to playback.
- A separate Chrome run used the TV's inline page and synthesized PCM input.
  Screen pixel sums changed during playback and stayed constant on pause.
  Android tests cover the TV setting, bundled script and processor inputs.
  Physical Shield WebView availability, GPU load, frame rate, colors and
  D-pad navigation are still unverified. See the [MilkDrop guide](MILKDROP.md).

### Still needs a phone

The simulated output cannot measure physical audio gaps, speaker or Bluetooth
latency, focus during calls, battery use or car controls. Test a signed upgrade,
an ordered live album, unrelated songs on shuffle, lock-screen and car controls,
offline recovery, guest requests and room transfers. Use a disposable manual
playlist to check server edits from a second client. The [listening guide](SMART_PLAYBACK.md)
gives the order and expected behavior.

## v1.1.28 signed Android Auto search release — 2026-10-21

Packaged the search repair as stable v1.1.28, version code 93, superseding the
installed code 92 preview. Both checked-in version defaults agree.
`./android/build-release.sh` passed without skipping checks: 437 tests across 64
isolated classes, zero failures/errors/skips; debug lint with zero errors and 43
existing warnings; signed release assembly and release vital lint.
`git diff --check` passed.

APK metadata confirms `io.github.sneedster.harmonicast`, version 1.1.28 (93).
Signature verification passed and the certificate matches the published v1.1.27
APK, whose local bytes were checked against its GitHub asset digest.
Stable APK: `android/releases/harmonicast-1.1.28.apk`.
SHA-256: `4164fa7fb983ec75d0d9bc49c05e872c76376d84739a137c1c15f81a716b3346`.
The checksum asset uses the APK basename.

The stable package directly upgraded the Pixel's preview without clearing data;
installed version 1.1.28 (93) was checked and MainActivity launched. This restores
the plain semantic version name required by ordinary in-app update checks.
The preview's same search implementation returned all three Alina Baraz tracks
in about 0.8 seconds through the Android Auto Desktop Head Unit, as recorded below.
Full spoken-command and physical-car acceptance remain pending; the desktop tool
could not open its microphone. No new physical car or TV test was performed during
stable packaging.

## Android Auto search repair — local preview, 2026-10-21

Michael reported no matches from both the car's Search screen and voice search.
The original v1.1.27 (91) was reproduced on the Pixel 10 Pro through the Android
Auto Desktop Head Unit. Typed `alina baraz` requests entered `onSearch` and
`onGetSearchResult`, then repeatedly failed with `SocketTimeoutException` while
reading Plex response headers. The final query eventually returned three matches
after several minutes of queued work. The Google voice controller also connected as
`com.google.android.googlequicksearchbox` and was rejected by the caller policy.

The repair:

- Use Plex's indexed search with artist/album expansion for car results, bounded
  to 40 tracks. Avoid the all-tracks OR scan used by the old car search path.
- Debounce typing for 300 ms, cancel superseded lookups, and reuse one result
  snapshot for the result count and all pages. Complete obsolete legacy prefix
  requests without another Plex lookup. Clear snapshots on disconnect or profile
  reload and invalidate them when the library changes.
- Grant `COMMAND_CODE_LIBRARY_GET_SEARCH_RESULT` as well as search-start access.
  A real Media3 browser test reproduced `ERROR_PERMISSION_DENIED` before this fix.
  Media3's legacy bridge fetches internally, so this omission alone did not explain
  the reproduced Auto timeout.
- Admit the Google voice-search package only with UID/package ownership and a
  verified production signing lineage. The Pixel's APK verified with the public
  Google production root listed in [Android UAMP's caller allowlist](https://github.com/android/uamp/blob/main/common/src/main/res/xml/allowed_media_browser_callers.xml).
  Unrelated packages, wrong UIDs, wrong signers and multiple signers remain denied.

Read-only server checks found three Alina Baraz tracks using both the old filter
and indexed artist expansion. Phone search was refreshed and showed Alina Baraz
album matches while the original Auto search timed out.

Regression coverage includes production browser connection and callbacks,
notifications, pagination, empty results, the compatibility bridge's unpaged
request size, voice media-item resolution, prefix cancellation, shared count/page
snapshots, source invalidation and Google controller authentication including
signing-key rotation. The public test certificate contains no private key.

`VERSION_NAME=1.1.28-auto-search-preview VERSION_CODE=92 ./android/build-release.sh`
passed its complete gate: 437 tests across 64 isolated classes, zero failures,
errors or skips; debug lint with zero errors and 43 existing warnings; signed
assembly and release vital lint. APK signature verification passed with the same
certificate as the existing release. SHA-256:
`4128e9a4421f28b28d7ee71e9ca5ec90437585cf9e1b5c14f21215038d44e99e`.

Installed the signed preview over v1.1.27 on the Pixel without clearing app data.
In the Desktop Head Unit, typing `alina baraz` returned all three tracks in about
0.8 seconds: the final query logged at 1792645136.341, with three items returned
at 1792645137.107. Superseded prefixes completed with zero items, with no further
Plex reads for those obsolete queries. See the
[verified result screen](validation/android-auto-search-2026-10-21/alina-baraz-results.png).

Full spoken-command acceptance remains pending: the Desktop Head Unit failed to
open its PortAudio microphone input, including for prerecorded speech. Caller
authentication and voice media-item resolution passed the regression tests.
No physical car or TV test was performed. Stopped the temporary head-unit server
and removed the test ADB forwarding; playback was left paused. The preview is
installed locally, not published. A later stable package must exceed version code
92. The updater only compares plain semantic version names, so the preview phone
needs a direct stable installation before ordinary in-app update checks resume.

## v1.1.27 signed scrobbling and room follow-ups — 2026-10-17

Packaged the reviewed changes as v1.1.27, version code 91, using the existing
application ID and signing identity. Both checked-in version defaults agree.
`./android/build-release.sh` passed without skipping its release checks: 429
freshly executed tests across 61 classes, zero failures/errors/skips; debug lint
with zero errors and 43 existing warnings; signed assembly and release vital lint.
The existing deprecated TV-feature and Robolectric image-decoder diagnostics
remained nonfatal. `git diff --check` passed.

DeepSeek reviewed the final integrated source and release plan, then reviewed
the complete guest-client polling context and scrobbling-control evidence.
No introduced blocker remained. Conditional STOPPED-only concerns do not describe
the actual PLAYING progress path; new-build destination acceptance remains pending.
Two low-severity BLE suggestions (pending-call completion on disconnect and stale
scan callbacks) were verified byte-identical to the prior release, not introduced
by the one-line rejected-command heartbeat repair. Bounded reporting is best-effort;
backlog saturation and additional teardown tests remain follow-up coverage.

APK metadata confirms `io.github.sneedster.harmonicast`, version 1.1.27 (91).
Signature verification passed; certificate SHA-256 matches the downloaded published
v1.1.26 APK. Candidate: `android/releases/harmonicast-1.1.27.apk`.
SHA-256: `ca2918774db83593610a4ce83b714d467d3ee13a4723e9a47a24dfc5a774f522`.
The checksum asset uses the APK basename. No installation, new-build Last.fm
delivery, physical listening, real car guest-stability, or TV acceptance was
performed. The specific heartbeat regression is fixed; the reported rapid
disconnect/reconnect symptom is not yet established as resolved.

## Plex playback reporting and room follow-ups — local development, 2026-10-17

Added Plex timeline reporting for eligible online owner playback, including
play/pause/stop, track transitions, transferred native playback, and cached audio.
Delivery is serialized away from playback; playing reports are throttled to ten
seconds. Listening time excludes paused time and seek distance, and bounds credit
across missing samples. The service no longer also marks completed tracks played.
Offline queues, disconnected playback, joined guests, changed sources, and
read-only shared sources are excluded. No retrospective offline-scrobble queue
or separate Last.fm authentication was added.

Native-Plex control evidence preceded implementation: L Devine / Die On The
Dancefloor appeared on Last.fm after Plex Web timeline reporting published a
cloud scrobble. This established the missing reporting boundary; it does not
constitute live acceptance of the new Harmonicast build.

Room startup now verifies the configured acquisition backend and applies its
enabled default without requiring a Settings visit. Explicit refusals survive
new rooms and restarts; shared hosts still need the owner's room grant. Downloads
still require a request. The real gateway service fixture covers default-on and
explicit-refusal startup. A BLE client regression demonstrated lost heartbeats
after a rejected command; polling now resumes in that branch. This does not prove
the owner's rapid in-car disconnect/reconnect symptom is resolved.

After the eligibility fix, `./scripts/release-check.sh` passed with a freshly
executed unfiltered Android suite: 429 tests across 61 isolated classes, zero
failures, errors, or skips.
Debug assembly passed; debug lint reported zero errors and 43 existing warnings
(lint analysis executed again in the final gate). The known
Robolectric image-decoder diagnostic appeared without test failures.
`git diff --check` passed. Regression work included observed assertion failures
before the corresponding reporting, room-default, and heartbeat fixes.

The first independent review found an eligibility-history defect: queued observations
sampled offline or while joined as a guest could be delivered once eligibility
returned, and an eligible observation could include offline listening time.
The fix checks eligibility before sampling, discards ineligible listening/session
state, and binds queued observations to an eligibility epoch and playback target.
The worker retains its delivery-time checks. Seven new service regressions cover
offline/guest/source boundaries, blocked delivery, restored eligibility, fresh
sessions, and listening-time exclusion. The preceding 422-test binary/receipt is
superseded; the 429-test full gate above applies to the fixed source.

Debug output: `android/app/build/outputs/apk/debug/app-debug.apk`.
SHA-256: `2ca87eeff3529aa78d623f4bdcc85c5fed192e129546c031439ad4c1b6626d77`.
This is not a signed stable-release upgrade. This development snapshot predates
the release version bump from v1.1.26 (90). No commit, push, publication, installation, physical listening,
new-build Last.fm delivery, real Android Auto/guest stability, or TV acceptance
has been performed. Independent re-review passed with no introduced security or
logic findings, and the reviewed production-file hashes match the final source.
Additional service-destruction/profile-reload tests with in-flight delivery and
native-output teardown remain non-blocking lifecycle coverage suggestions.

## v1.1.26 stable Android Auto guest-room packaging — 2026-10-17

Packaged automatic guest-room startup for Android Auto projection as v1.1.26,
version code 90. Checked-in Gradle and release-helper defaults produce this version.

`./android/build-release.sh` passed the full release gate: 395 tests in 56 isolated
classes, zero failures, errors, or skips; debug assembly and lint with zero errors
and 43 existing warnings; signed release assembly and release vital lint.
`git diff --check` passed. APK metadata confirms the unchanged application ID,
version 1.1.26 and code 90. Signature verification passed, and the certificate
matches the downloaded published v1.1.25 APK.

The pre-commit review found an ownership leak after automatic gateway-start
failure. Ownership is now assigned per accepted start attempt and cleared on
startup failure. A ninth service regression exercises the real gateway's startup
exception path and proves a subsequent manual retry survives Auto disconnect.
The full 395-test suite passed after the fix; signed release packaging and lint
were then repeated against the fixed source.

Stable APK: `android/releases/harmonicast-1.1.26.apk`.
SHA-256: `515697bafd105783a084edf0bc3308164b33dde4082cf1b949ae9fa03fb66851`.
No installation, physical listening, live Android Auto connection, passenger join,
or physical TV acceptance was performed for this release. Michael's earlier
physical-listening confirmation applies to v1.1.25, not this new behavior.

## Android Auto guest-room auto-start — development

The media service starts a guest room on a new Android Auto projection connection,
using the existing Plex-access check. Projection disconnect cancels a pending
automatic start or closes the Auto-started room. Existing manual rooms and pending
manual starts are preserved. Closing a room during projection keeps it closed
until the next connection; duplicate projection updates do not reopen it.

`./scripts/release-check.sh` passed 394 tests in 56 isolated classes with zero
failures, errors, or skips, plus debug assembly and debug lint (zero errors and
43 existing warnings). Eight new Robolectric service-observer tests cover the
access gate, disconnect cleanup, manual-room preservation, repeated notifications,
manual closure/reconnection, and native-car/non-projection connections.
`git diff --check` passed. At this implementation checkpoint, no signed release,
installation, live Android Auto connection, or passenger guest-join test was
performed for this change.

## v1.1.25 stable cached-rating release packaging — 2026-10-13

Synchronized GitHub's rolling-cache metadata fix (`6d81da4`) into the local
checkout and packaged it as stable v1.1.25, version code 89. Cached songs now
refresh their metadata from the current queue snapshot, preserving Plex ratings
before a vote without redownloading existing audio. The retained regression
checks that the rating refreshes and the cached stream URI remains absent.
Checked-in Gradle and release-helper defaults produce 1.1.25 (89).

`./android/build-release.sh` passed the complete release gate: 386 tests in 55
isolated classes, zero failures, errors, or skips; debug assembly and lint with
zero errors and 43 existing warnings; signed release assembly and release vital
lint. `git diff --check` passed. APK metadata confirms the unchanged application
ID, version 1.1.25 and code 89. Signature verification passed, and the signing
certificate matches the downloaded published v1.1.24 APK.

Stable APK: `android/releases/harmonicast-1.1.25.apk`.
SHA-256: `913d5679fa9f932dc12801b459550686898e88a33c9e48eb72b94b4f3ebf7146`.
Phone installation, physical listening, TV, and Android Auto acceptance remain
unverified for this release.

Subsequent owner confirmation: Michael confirmed physical listening for v1.1.25
on 2026-10-17. This does not establish TV or Android Auto acceptance, or acceptance
of the new v1.1.26 automatic-room behavior.

## v1.1.24 stable radio recovery release packaging — 2026-10-10

The target-expansion and automatic-mix recovery fixes below are packaged as
stable v1.1.24, version code 88. Checked-in Gradle and release-helper defaults
now produce this version without overrides.

`./android/build-release.sh` passed the complete final gate: 385 tests in 55
isolated classes with zero failures, errors, or skips; debug lint with zero
errors and 43 existing warnings; signed release assembly and release vital lint.
`git diff --check` passed. APK metadata confirms the unchanged package ID,
version 1.1.24 and code 88. Signature verification passed, and the certificate
matches published v1.1.23. The rebuilt APK equals the previously verified candidate.

Stable APK: `android/releases/harmonicast-1.1.24.apk`.
SHA-256: `e3b712bc1595b20956069954064f5d29d390f26026e6d59a35a4cb40d8c28d37`.
Phone installation, physical listening, TV, and Android Auto interaction remain
unverified. Live Plex and native settings evidence is recorded below.

## Artist Radio target expansion and automatic-mix recovery — 2026-10-10

Michael clarified that the sound range is a starting target, not a hard cutoff.
Each batch now starts at the saved target and expands by 0.05 up to 0.30 until
20 distinct fresh songs qualify. The original seed, direct related-artist rule,
selected library, playable-stream checks, and recording deduplication remain.
Expansion never overwrites the preference. An empty start preserves the existing
queue/station. Explicit phone/TV and Android Auto automatic-mix starts clear radio
state and replace its automatic tail while preserving manual requests; ordinary
Next and background resumption retain radio continuity.

The complete Android suite passed 385 tests in 55 classes with zero failures,
errors, or skips using `./android/build-debug.sh :app:testDebugUnitTest :app:lintDebug`.
Debug assembly and lint passed (zero errors, 43 existing warnings). The radio
regressions cover bounded expansion, fresh-recording counts, restarting at the
target, preserving queues/stations on empty starts, exhausted-station retry, and
explicit automatic-mix recovery from both populated and empty radio states.
The final feedback-only follow-up passed all 30 focused radio tests and a fresh
debug lint/build check.

A temporary read-only probe exercised the actual LocalPlexClient against Music
library 1, starting at 0.10: Lady Gaga / Beautiful, Dirty, Rich queued 20 songs
across 10 artists at 0.25; Prince / Controversy queued nine across three artists
at 0.30; Sinéad O’Connor / Nothing Compares 2 U queued 20 across five artists at
0.30. The probe was removed; retained tests require no server connection.

The native Compose settings test passed and its phone screenshot was inspected.
DESIGN.md lint reports zero errors and one existing orphaned-token warning.
The scoped native static audit is clean. The broad repository audit still finds
23 findings in unchanged browser/marketing files, with none in the changed UI.
Signed candidate `android/releases/harmonicast-1.1.24.apk` was built with
`HARMONICAST_SKIP_RELEASE_CHECKS=1 VERSION_NAME=1.1.24 VERSION_CODE=88
./android/build-release.sh` after the checks above. Release assembly and vital
lint passed. The manifest confirms 1.1.24 (88), and apksigner verification confirms
the same signing certificate as published v1.1.23. SHA-256:
`e3b712bc1595b20956069954064f5d29d390f26026e6d59a35a4cb40d8c28d37`.
At this candidate checkpoint, version defaults remained at published v1.1.23;
the candidate used explicit build overrides and was uncommitted and unpublished.
Stable packaging is recorded above. Phone installation,
physical listening, TV, and Android Auto interaction remain unverified.

## Artist Radio with sound matching — 2026-10-10

Artist Radio intersects the seed performer's directly related artists with Plex's
sonic neighbors of the original track. The original seed survives continuation,
core recreation, and a Somewhere Different detour. Manual requests stay queued;
starting a station replaces the automatic tail. Candidate filtering rejects
unrelated artists, foreign libraries, missing/nonfinite distances, unavailable
streams, and duplicate recording copies. A sparse station stays short instead
of automatically widening its sound range.

All 379 tests in 55 classes passed with zero failures, errors, or skips using
`./android/build-debug.sh :app:testDebugUnitTest :app:lintDebug`. Debug assembly
and Android lint passed; lint reports zero errors and 43 warnings. This includes
the automatic-mix album-diversity corrections from the same review. The build
was local and uncommitted at this implementation gate; stable release packaging
is recorded below. No APK was installed for the implementation checks.

Read-only live checks exercised the actual LocalPlexClient against the selected
Plex music library at the default 0.25 range. Bob Sinclar / Vision of Paradise
returned 20 songs across four artists, followed by another 20 fresh songs.
Goldfrapp / Rocket returned four songs across two artists; New Order / Love Less
returned eight across five; Prince / Little Red Corvette returned three from the
seed artist. Those three smaller stations had no fresh second batch. The
temporary live probe was removed so the checked-in suite remains independent
of a server connection.

Plex exposed Similar artist tags and sonic distance but no BPM or energy fields
in the inspected metadata. Sound matching is best effort, not a verified tempo
guarantee. Physical listening and Android Auto interaction remain unverified.

Native Compose settings checks cover the renamed category, saved sound range,
default restoration, and scrolling. The rendered phone settings screenshot was
inspected. The strict audit scoped to Android source has zero findings; the
repository-wide audit reports 23 findings in unchanged browser/marketing files.
No claim of a clean repository-wide UI audit is made. UI ownership and the
station contract are recorded in DESIGN.md.
Design-document lint passed with zero errors and one existing orphaned-token
warning for colors.onSurface; shared theme tokens were not changed.

## Track artist across Now Playing — 2026-09-23 — v1.1.17 (79)

The Plex parser previously chose grandparentTitle before originalTitle. The
[Python PlexAPI track contract](https://python-plexapi.readthedocs.io/en/stable/modules/audio.html#plexapi.audio.Track)
identifies those as album artist and track artist respectively. The parser now
prefers a nonblank track artist, falls back to album artist, then Unknown artist.
Album collection browsing retains its Plex parentTitle and collection identity.

Surface audit: NocturnePlayer (phone/tablet), MainActivity player/mini-player/TV
metadata, nearby room summaries, and paired receiver text consume Song.artist
or Media3 artist. SessionMediaItems supplies artist and subtitle for Android
Auto, notification and lock screen, with albumArtist separate. GuestRoomRouter
supplies the same track artist to browser guest, display, and idle attract mode.
No layout changes were required.

All 276 tests in 38 classes passed with no failures/errors/skips using
`android/build-debug.sh --init-script /tmp/harmonicast-artist-tests.gradle
:app:testDebugUnitTest :app:lintDebug`; the init script sets forkEvery = 1 and
maxParallelForks = 1. Debug assembly and lint passed.

Regression coverage includes compilation metadata with differing artists, blank/
missing/null fields, album browse identity, persistence, legacy queue/resume
metadata, offline fallback/cancellation, Media3 IPC and guest/display API payloads.
The updated kiosk browser script uses the tracked public icon instead of the
separate marketing checkout and asserts compilation artist text in guest, display
and attract screens. Its full Chromium fixture run passed, including keyboard,
phone/desktop layouts, queue/search, empty/error/recovery and reduced motion.
The phone display screenshot was inspected. These are simulated room API results,
not a live Plex server or Android device trial.

Design document lint: zero errors, one existing orphaned-token warning. The
strict UI audit reports 13 baseline findings in unchanged browser HTML (12
actionless-button detections and an undocumented native-select ownership choice).
The display navigation/attract/search and guest vote handlers are exercised by
the passing browser script; no claim of a clean repository-wide UI audit is made.
Audit JSON: local ignored premium-audit.json.

Signed release assembly and release vital lint passed. APK manifest confirms
1.1.17 (79); apksigner verification passed and the certificate SHA-256 matches
the published 1.1.16 APK. SHA-256:
`f3e4d3ce1aa2035ddd89add63c314f9bb42bb57cd4809391dc5780dd4cbc2834`.
No device installation, physical playback or DHU verification was performed.


## v1.1.16 shared-user ratings release — 2026-09-20

All 270 tests in 38 classes passed, with zero failures, errors, or skips, using
`android/build-debug.sh --init-script /tmp/harmonicast-release-isolation.gradle
:app:testDebugUnitTest :app:lintDebug`. The temporary init script uses the same
per-class isolation documented for v1.1.15. Debug lint passed.

After that full gate, `HARMONICAST_SKIP_RELEASE_CHECKS=1
./android/build-release.sh` built the signed release. Release vital lint and
signature verification passed. The APK is version 1.1.16 (78), signed with the
existing HarmoniCast certificate. SHA-256:
`92b3e8be0df58d762cdae174040a42e91164f7bde142b090b8bff200aa5b53c4`.

ADB `install -r` updated the Pixel 10 Pro without clearing app data. PackageManager
confirmed 1.1.16 (78), and activity launch returned `Status: ok`.

The shared-account transport and settings coverage below applies unchanged.
Live shared-account write/readback and a fresh Android Auto DHU interaction
were not performed for this packaging release.

## Shared-user rating test build — 2026-09-20

52 focused tests passed across `LocalHarmonicastCoreTest`, `PlexAccessPolicyTest`,
`SettingsScreenTest`, and `AutoTrackRatingTest`; existing tests were updated,
with no new test methods. Checks cover shared-token reads/writes, manual up/down,
automatic completion/skip after opt-in and no automatic writes while off,
confirmed rating refresh, shared-host room reactions, owner-only capabilities,
and shared-user settings/tuning. Debug assembly and debug lint passed (zero
lint errors, 39 warnings). The strict UI audit had zero findings. The shared-user
rating settings screenshot was inspected for layout and enabled controls.

Command: `./android/build-debug.sh :app:testDebugUnitTest --tests
'*LocalHarmonicastCoreTest' --tests '*PlexAccessPolicyTest' --tests
'*SettingsScreenTest' --tests '*AutoTrackRatingTest' :app:lintDebug`.

The rating transport tests use an injected Plex HTTP fixture, not a live shared
account. Michael confirmed account-separated ratings in Plex; live shared-account
rating write/readback from this app and a fresh Android Auto DHU interaction
remain user trial checks. Controller authentication and metadata privacy code
are unchanged except the rating-button capability gate.

Signed test build `1.1.15-shared-ratings` (77) passed release vital lint and APK
signature verification with the existing certificate. ADB `install -r` succeeded
on Pixel 10 Pro, PackageManager confirmed the test version, and activity launch
returned `Status: ok`. App data was not cleared. APK SHA-256:
`dba25857c853d8184f0d140d1860018882af7e10b6f62589ebac146011dc1b85`.
This is a local trial build; the published v1.1.15 release is unchanged.

## v1.1.15 security and Android Auto release — 2026-09-20

All **270 tests in 38 classes passed**, with zero failures, errors, or skips,
using per-class process isolation. The initial shared-process release gate hit
the previously documented Compose idle timeouts in `TrackSwipePageTest`; the
isolated rerun changed no app or test code. A temporary Gradle init script set
`tasks.withType(Test).configureEach { forkEvery = 1; maxParallelForks = 1 }`.
The full `:app:testDebugUnitTest` and `:app:lintDebug` tasks then passed through
`android/build-debug.sh --init-script /tmp/harmonicast-release-isolation.gradle`.

After that successful full gate, `HARMONICAST_SKIP_RELEASE_CHECKS=1
./android/build-release.sh` built the signed release without repeating the
known shared-process runner issue. Release vital lint and APK signature
verification passed. No new tests were added for packaging this release.

The APK is `io.github.sneedster.harmonicast`, version **1.1.15 (77)**, minimum
SDK 26, target SDK 35, signed with the existing HarmoniCast certificate:
`dfc39bdbf60bed1f1fb1135b9a19a007fd194b001fd2461e8ff046415b7f13f8`.
APK SHA-256: `9fb290c4b8943a98d7201340bb12312ac0c9fb4ac5de3edd9168060b75b01e83`.

ADB `install -r` successfully updated the connected Pixel 10 Pro; PackageManager
confirmed 1.1.15 / 77 and the activity launch returned `Status: ok`. No app data
was cleared. Runtime controller rejection, metadata privacy, artwork, playback,
and actual Android Auto DHU checks were completed immediately before release
packaging against the same implementation in the version-76 security build;
see the [P0 verification report](security/media-session-p0-2026-09-20.md).
The packaging changes only advance the version and update release records.
This does not claim another physical-car, Shield, or listening acceptance run.
Plex authorization was not rotated or revoked.

## v1.1.14 player and radio release checks

The full Android suite passed 265 tests with per-class process isolation, plus
debug lint and strict UI audit. A final portrait artwork sizing adjustment reserves
space for artist/album labels on shorter screens; focused layout/swipe tests cover
all metadata visibility, status/rating alignment, stable controls while dragging
artwork, and portrait/landscape navigation. All 13 focused layout/swipe tests and
debug lint passed after that final adjustment. Signed release assembly and release
vital lint passed; apksigner verified the APK.

ADB installed `harmonicast-1.1.14.apk` with `install -r` successfully on Pixel 10
Pro. The package manager confirmed versionName 1.1.14 and versionCode 76. No app
data was cleared. Michael accepted the updated player layout and authorized
publication. Longer-term Track Radio listening evaluation continues; this does not
claim a completed live radio-refill audition.
APK SHA-256: `a1634c06e2929eece705216a9c52a296b9191efaedfc049fcf6a500a2c094e57`.

## Continuous Track Radio and distance settings — 2026-09-16

Debug assembly, debug lint, and 48 targeted tests passed across TrackRadioTest,
RadioContinuationTest, LocalHarmonicastCoreTest, AppProfileTest, and the new
SettingsScreen slider test. Strict UI audit returned zero findings. The Compose
phone render was visually checked; [screenshot](experiments/track-radio-settings.png)
shows the test setting of 0.15 (the shipping default remains 0.25).

Coverage verifies persisted distance, invalid-value recovery, 100-candidate
fetches yielding at most 20 distinct picks, widening based on distinct counts,
two-step ceiling/reset, last-played seeding across core recreation, recent-track
exclusions, no unrelated fallback on empty results, retained seed for retry,
serialized refills, manual requests during refill, and session reset on clear/source
change. The slider saves 0.15 and Restore default returns it to 0.25.

These changes have not been installed on the phone. Continuous audible playback,
network-loss recovery, Android Auto, and TV acceptance remain device checks.
[Read-only server experiment](experiments/sonic-distance-2026-09-16.md) records actual
sonic distances and duplicate copies observed before this implementation.

## Track Radio duplicate guard — 2026-09-16

Track Radio requests up to 20 tracks from Plex's sonic `metadata/nearest` endpoint
with `maxDistance=0.25`, as described in the [official Plex API](https://developer.plex.tv/pms/).
It does not fill short responses with repeats or fall back to artist/genre matching.
The new guard compares Plex IDs and normalized artist/title pairs against the
playing song, existing queue, and accepted candidates. Album names do not make
copies distinct; explicit live/remix title qualifiers remain distinct. Missing
artist/title tags fall back to ID comparison. Existing manual queue entries are
preserved. This does not retroactively clean an existing queue.

Regression coverage includes four album copies yielding one suggestion, seed and
queued aliases, case/spacing/typographic punctuation, explicit versions and covers,
missing tags, repeated radio requests, and persisted queue flags/order. Debug
assembly and the targeted TrackRadio/LocalHarmonicastCore tests passed (30 tests).
The phone's installed release is not debuggable, so its private queue could not
be inspected through ADB. Duplicate library copies are a plausible cause, not a
confirmed diagnosis of that device's queue. No new APK has been installed yet.

## Accepted baseline

The owner accepted release testing on 2026-09-07. Phone and Shield observations
covered Nocturne browsing and playback, playlist actions, saved palettes and native
TV transfer/take-back. Android Auto DHU checks covered library grids, browsing,
playback, and projection connect/disconnect. Browser guest checks covered joining,
searching, requesting, queue synchronization and fullscreen display.

These observations do not establish uninterrupted audible playback under every
battery policy, network-error recovery, spoken voice acceptance, or the complete
Auto-disconnect-to-TV sequence. Those limits remain explicit.

## v1.1.1

Artist browsing includes singles and EPs. The owner confirmed the fix on Pixel.
The signed version 1.1.1 (58) installed successfully on Shield; no additional
Shield play-through was performed for that patch. Android unit tests, debug lint,
release build, APK signature and version checks passed.

## Repeatable checks

Run `scripts/release-check.sh` for debug assembly, unit tests and lint. Run
`android/build-release.sh` for release checks and the signed APK. Keep device
installation, launch and end-to-end playback verification distinct in reports.

## In-app updater

2026-09-07: implemented Settings update checks, optional daily launch checks,
release notes, user-requested APK downloads and Android installer handoff.
Checks reject a wrong package, signer, version, download URL or missing checksum.
All 66 unit tests, debug lint and signed release assembly passed. Installed on
Pixel and verified App updates controls and a live GitHub check returning
"You're up to date" for 1.1.1. Automatic checks remain off. The owner subsequently confirmed successful in-app
upgrades to v1.1.2 on Pixel and Shield, with no Google Play Protect block.


## TV focus and voice input (working build)

2026-09-07: added theme-colored focus outlines, per-page/dialog/window focus
restoration, explicit OK-to-edit text fields, and separate microphone buttons
using the installed Android speech recognizer. The Shield exposes that recognizer.
The owner rejected the first thick focus ring and reported that its nested
microphone could not be activated; the revised design uses a thin outline and a
sibling microphone button so the text editor cannot consume its D-pad events.

Device acceptance for the revised build remains pending. Check with the remote:

- Move through a text field without opening the keyboard; press OK to edit,
  dismiss the keyboard, and move down again.
- Move right to the microphone, press OK, speak a query, and cancel/retry; ensure
  focus returns to the microphone and recognized text reaches the field.
- Open and dismiss a dialog, return from an external screen, and return from
  album/playlist details; focus should return to the previous control.
- Check focus visibility on cards, buttons, sliders and text fields across palettes.


### Shield recognition follow-up

The owner reported the system voice dialog opened but heard no speech, and that
Google Assistant also failed. Removed the abandoned `family.strong.rhondavoice`
diagnostic app from Shield. Google remained the selected assistant/recognizer;
its microphone permission was granted and system microphone mute flags were off.
Logs showed Google authentication failures, but their relationship to recognition
is unproven. Prior Rhonda device notes recorded successful direct SpeechRecognizer
capture and a system recognition activity that failed to return text.

TV input now uses SpeechRecognizer directly, with a runtime microphone permission,
15-second limit, cancellation/cleanup, and visible recognition errors. Phones retain
the system recognition activity. Spoken acceptance on the Shield remains pending.


### Live search follow-up

The owner confirmed direct TV voice input transcribed successfully. Search and
library filtering had still required explicit submission. Both now automatically
search after a 300ms pause in typed or recognized text; clearing the query resets
results, and Search cancels older requests and ignores stale responses. Playlist
filtering already updates immediately. Device acceptance of live search is pending.


### Album search navigation and keyboard submission

Music search now presents matching albums as artwork/title/artist/year rows that
open the same album page as Library browsing. Album matches no longer expand into
tracks for this screen; track-oriented playback and guest search retain their
existing expansion behavior. Direct song matches remain under Songs. The album
metadata/no-expansion regression is covered in LocalPlexClientTest.

The keyboard Search action now submits and hides the keyboard, including on TV.
Both changes await the owner's Shield acceptance.


Album-page return controls now say Back regardless of whether the page came from
Search or Library. On TV, opening an album places initial focus on Back; loading
tracks does not repeat that focus request. Shield acceptance remains pending.


## v1.1.3 release acceptance

The owner accepted the final Shield Back-button behavior and authorized publication.
The preceding working-build notes preserve intermediate checks and their limits;
spoken recognition was owner-confirmed. Final release checks cover all 67 tests,
lint, signed APK metadata and signature.

## Artist search album follow-up — 2026-09-07

Owner reported searching Tesla on the phone still showed expanded song rows.
The Pixel was already on v1.1.4/code61; the gap was artist expansion, not a
missing app update. Main Search now combines album-title matches with albums
from matching artists, follows artist album pagination, deduplicates collection
IDs, and retains direct song-title matches without expanding artist tracks.
Track-oriented guest/playback searches retain their existing behavior.
Removed the unused artist-track lookup from the Search view model.

Regression coverage checks Tesla artist albums across pages, duplicate album
matches, direct songs and absence of artist track expansion. All 68 unit tests
passed; debug and signed release builds and release vital lint succeeded.
Installed the signed local fix over v1.1.4 on Pixel 10 Pro with app data preserved.
Owner confirmation of Tesla results and album navigation remains pending.
No public release or Shield installation was performed for this follow-up.

The owner subsequently confirmed the Tesla fix on Pixel and authorized v1.1.5
publication (version code 62).
Release checks for v1.1.5 passed: 68 tests, full debug lint, signed release
build, APK version metadata and signing-certificate continuity with v1.1.4.

## Automatic Plex rating consent — 2026-09-08

Added a persistent, device-local Settings opt-in, disabled for fresh installs and
existing installs without an explicit choice. Completion and skip rating writes
check this preference, including a recheck after fetching Plex metadata. Settings
explains rating effects, Plex persistence, existing-rating replacement, opt-out
limits, and the separate explicit thumbs-up/down behavior.

Validation: debug APK build, all 71 unit tests, and debug lint passed. Regression
tests cover default-off upgrades, opt-in writes, persistence, service opt-out,
opt-out during metadata fetch, read-only sources, and explicit votes while off.
No device installation or visual/device acceptance was performed; not published.
Future configurable weights are recorded in ROADMAP.md. Project Memory tools
were unavailable; shared-memory sync of this milestone and decision remains pending.

The owner authorized publication as v1.1.6 (code 63). Release checks passed:
71 tests, full debug lint, signed release build and release vital lint. APK
version metadata and signing-certificate continuity with v1.1.5 were verified.
No device installation was performed.

## Phone landscape and live ratings — 2026-09-08

Separated song metadata from progress/transport in NocturnePlayer. Landscape
uses a compact navigation rail/header, fits artwork to available height, and
places Track Radio/Discover below artwork on short displays. Metadata scrolls
independently if needed; portrait keeps the stacked layout.

Confirmed Plex vote writes now update the current playback snapshot and publish
a change event. Playback callbacks preserve that rating. Failed votes leave the
display unchanged; delayed votes cannot overwrite or skip a different current
track. Both native star displays show half stars plus the numeric Plex rating.

Validation: 78 tests, debug assembly, full debug lint, signed local release
assembly and release vital lint passed. Four native-rendered Compose tests cover
portrait, landscape, short landscape, full landscape navigation, and visible
rating changes. Core tests cover successful/failed/delayed vote responses.

Installed signed 1.1.6-player-test (code 63) on Pixel 10 Pro over wireless ADB.
Observed full metadata, ratings, progress and all transport buttons in landscape
and portrait. Screenshots showed the same paused song changing from 4.7 to 5.7;
the agent did not issue a live vote. Restored automatic rotation to its original
enabled state. Wireless ADB was re-enabled at the owner's request and verified.
No Shield installation and no public release for these changes. Device owner
acceptance remains pending. Project Memory sync of the v1.1.6 opt-in decision
and release is now complete.

The owner accepted the Pixel layout and rating fixes and authorized publication
as v1.1.7 (version code 64) on 2026-09-08.
Release checks for v1.1.7 passed: 78 tests, full debug lint, signed release
build and release vital lint. Verified APK version metadata and signing
certificate continuity with v1.1.6.


## Settings redesign and tuning — v1.1.8 candidate, 2026-09-09

Implemented six Settings categories, adaptive hub/detail and two-pane layouts,
a separate Rooms destination, compact room sharing dialogs, and four device-local
music tuning controls. The existing Plex rating opt-in gates rating tuning;
selection tuning is independent. Defaults reproduce the previous formulas.

Validation completed:

- 98 unit/Compose tests passed, including 20 new tuning/integration/UI tests.
- Full debug lint, debug assembly, signed release assembly, and release vital lint passed.
- Native-rendered Compose checks cover phone hub, consent-gated ratings, automatic
  mix, Rooms, short landscape examples, tablet/Ember, and TV two-pane navigation.
- Tests cover saved-state restoration, read-only restrictions, rating-write failures,
  concurrent automatic/explicit votes, storage errors, and deterministic selection.
- Verified APK package, version 1.1.8/code 65, and signing-certificate continuity
  with v1.1.7. Candidate SHA-256:
  a490cdb4a8520606a143554dffadd8ff02b886b0082bd59ff88b8ed84eea98c6.
- Installed the signed candidate on Pixel 10 Pro over v1.1.7 with `adb install -r`;
  package metadata confirms version 1.1.8/code 65.

The Pixel was locked, so interactive Settings/playback verification and owner
acceptance remain pending. The owner explicitly requested no TV device testing;
no Shield installation or physical TV tests were performed. Automated TV layout
checks ran locally, not on the TV. No live Plex rating changes were issued.
No new physical Android Auto or room-transfer acceptance is claimed. Public release
is pending Pixel review; v1.1.7 remains the published release.


### Replay-window follow-up — 2026-09-09

The owner requested excluding songs played within the last week from automatic
mixes, including skips that do not receive a Plex completion scrobble. Added
Settings → Automatic mix → Avoid recent repeats, defaulting to 1 week with Off,
1 day, 3 days, 1 week, 2 weeks, and 30 days options.

Automatic candidates use the newer of Plex `lastViewedAt` and durable local
play/start/skip timestamps. Existing available local history is imported on upgrade;
the recent-track index is retained by age rather than the 500-event display-history
limit. It remains independent of automatic-rating consent. Source changes retain
server-scoped timestamps; sign-out clears local history. Skips on another host or in
another app require Plex to record them to become visible here.

All candidate pools respect the cutoff. Bounded oldest-first pages top up random
samples dominated by recent tracks. Automatic queue entries are checked again
against current local history and fresh Plex metadata when dequeued. Explicit
requests, Track Radio, and Previous retain their behavior. Starting a new random
mix discards the forward playback-history lane; exhaustion displays a message and
never relaxes the exclusion window.

Validation: 115 tests, full debug lint, signed release assembly, and release vital
lint passed. New regressions cover boundary dates, persistence, history migration,
more than 500 recent tracks, opt-out/read-only playback, queue freshness, requests
arriving during metadata fetch, fallback filtering, bounded top-up, library changes,
sign-out, forward-history reset, and the Settings control. The phone layout was
rendered and visually inspected. No physical TV tests were run, per owner request.

The updated signed v1.1.8/code 65 candidate replaced the earlier candidate on Pixel
with `adb install -r`. Signature continuity and APK metadata were verified. SHA-256:
43fc79eb76048d04fddb1f0a7c9ec52a1a50a885d03e8bd7db019d9a416b282b.
At installation the Pixel was locked; the interactive checks below supersede that status.
The earlier candidate hash above is superseded. No live Plex votes or completion
scrobbles were issued as part of these checks.

### Unlocked Pixel checks — 2026-09-09

Verified the signed candidate on the unlocked Pixel 10 Pro. The six-category
Settings hub renders with the existing Ember palette. Automatic mix shows the
default 1-week replay window; changing it to 2 weeks and back to 1 week works,
and the value persists after leaving and reopening the page. Rooms opens as a
separate destination, and Android Back restores the Automatic mix detail page.
The library shelves loaded successfully on returning to Home.

Temporarily disabled automatic rating changes, resumed the existing paused song,
observed the playing-state Pause control, and paused it again. Restored automatic
rating changes to On and verified the paused-state Play control. The existing
queued track was preserved. This checks playback state transitions, not audible
output or live random-queue exclusion; exclusion is covered by the automated
regressions above. No physical TV checks were performed. The owner subsequently authorized committing, pushing, and publishing v1.1.8.
The release uses the same signed APK verified on the Pixel.

### MusicGrabber acquisition candidate — 2026-09-11

The local signed test candidate is `android/releases/harmonicast-1.1.9-acquisition.apk`
(version code 66). It has not been published. The next public build must use a
higher version code for devices that install this candidate.

Controlled-response validation covers account login and identity validation,
remembered and token-only sessions, coordinated renewal, rejected credentials,
advanced API-key and anonymous validation, disconnect, staged setup, pairing
expiry/lockout, Host/Origin checks, guest-token rejection, and credential isolation.
The setup gateway is exercised over localhost sockets. Robolectric covers the
phone/TV Settings controls and setup-session survival across Activity recreation.

Acquisition regressions cover failed completed imports, delayed Plex indexing,
existing Plex matches, durable queue receipts and normal manual queue order,
ambiguous submissions without replay, submission survival after picker closure,
guest quota reservations, room permission and requester ownership, and fulfillment
after room closure. Changing to a shared Plex library blocks new acquisition and
pauses accepted tracking until the original account and owner library return.
MusicBrainz fixtures cover pagination, singles, canonical recording selection,
caching, and empty versus failed responses.

The bundled computer setup, browser guest, and display pages passed the Playwright
controlled-response smoke script at `scripts/acquisition-browser-test.cjs`, including
credential clearing, artist browsing, immediate track submission, request feedback,
and live room disablement. Guest and display modal screenshots were visually
inspected. Screenshots are under `android/app/build/reports/acquisition-browser/`.

Builds use the Java 21 wrapper with a writable local Gradle cache:

```bash
GRADLE_USER_HOME="$PWD/.gradle" ./android/build-debug.sh \
  :app:testDebugUnitTest :app:lintDebug \
  -I /tmp/harmonicast-test-init.gradle \
  -Pkotlin.compiler.execution.strategy=in-process
```

The temporary Gradle init file selects the existing cached Robolectric SDK 35 jar
in offline mode to avoid writes to the sandbox's read-only home cache. It is an
environment workaround, not an application change.

No Android device was attached for this run. Physical phone/TV installation,
Bluetooth transport, playback transfer, and a real MusicGrabber/Plex/Tailscale
acquisition remain unverified in this environment. Tests use controlled service
responses and do not demonstrate live download or Plex indexing behavior.
MusicGrabber's single-line import parser cannot safely represent a hyphenated
artist name; those submissions display an error instead of silently changing the
artist. No service installation instructions are included.

Final debug assembly, all **140 tests** (zero failures/errors/skips), and full debug
lint passed. Lint reports **0 errors and 35 warnings**. The signed release build
uses `android/build-release.sh` with `VERSION_NAME=1.1.9-acquisition`,
`VERSION_CODE=66`, and `HARMONICAST_SKIP_RELEASE_CHECKS=1` because the full debug
checks above already passed; release vital lint still runs during assembly.

Signed assembly and release vital lint passed. `apksigner verify --print-certs`
confirms the same signing certificate as v1.1.8, and `aapt dump badging` confirms
package `io.github.sneedster.harmonicast`, version `1.1.9-acquisition`, code 66.
The candidate is eligible to update that signed installation; installation itself
was not exercised. APK SHA-256:
`ce9b05533a79c68e3537c5407d98b140c161e2b79cc070f6f5d3a7621e9fdd70`.

### Connected Pixel follow-up — 2026-09-11

The Pixel 10 Pro was connected after the candidate report above. Installed the
signed APK successfully with `adb install -r`; the installed package reports
`1.1.9-acquisition`, version code 66. Launched the app and verified the Settings
hub and Music acquisition page on the unlocked device. The existing Plex session
and paused playback state remained present.

Computer-assisted setup opened with a private-network address, pairing code, and
QR shortcut. The desktop fetched the bundled page directly from the Pixel over
the LAN with HTTP 200. Closing setup restored the settings form, retained the
unconfigured connection state, and closed the setup listener. No credentials
were entered and no downloads or playback operations were triggered. This
supersedes the earlier no-device limitation for installation, launch, Settings
navigation, and setup gateway open/reachability/cancellation only. Live service
login/acquisition, Bluetooth, playback transfer, and TV checks remain outstanding.

### Connection recovery and official catalogue results — 2026-09-11

Candidate `1.1.9-acquisition.2`, code 67, adds one bounded retry for transient
MusicGrabber GET transport failures. POST transport remains single-attempt;
uncertain submissions are never replayed by the HTTP client. MusicBrainz retains
its own paced retry loop. Connection errors distinguish timeout, address lookup,
TLS, and connection failures. A Plex duplicate-check failure identifies Plex and
explicitly states that no download was submitted.

MusicBrainz search and release-group browsing restrict eligibility to official
albums, EPs, and singles. Track browsing verifies the release metadata, and every
submission revalidates the canonical recording's official release membership,
including selections previously cached by search. MusicGrabber still receives
only one artist/title line, with playlist creation and placement disabled.
The implementation follows the MusicBrainz recording/release-group search fields
and lookup filters documented at https://musicbrainz.org/doc/MusicBrainz_API/Search
and https://musicbrainz.org/doc/MusicBrainz_API.

All 147 tests passed (zero failures/errors/skips), debug assembly passed, and lint
reports zero errors and 35 warnings. New real-socket tests exercise dropped GET
responses, bounded recovery, non-replayed POSTs, and 401 handling. Additional tests
cover Plex preflight isolation and official-release filtering/revalidation. A live
MusicBrainz lookup confirmed the original Andy Allder/DJ Choci recording has an
Official Album release. That metadata check does not validate acquisition.

On the Pixel, the saved MusicGrabber URL/account remained present. A read-only
connection test succeeded, then a later idle read reproduced the old generic
failure; the original exception was not logged, so a stale connection remains a
hypothesis rather than a confirmed diagnosis. Wireless ADB connected using the
existing authorization. No new debugging pairing was needed.

Signed release assembly and signature verification passed. Installed code 67 over
code 66 on the Pixel via the existing Wi-Fi ADB connection. The saved account
survived the update, and initial connection validation and a subsequent explicit
Test connection both showed Connected without re-entering credentials.
Candidate SHA-256:
`d18586ad72bde7791fed0acfb30d10972d9e880c86c0155dcd65ef780f6cfa4c`.

### Direct submission correction — 2026-09-11

The code 67 live retry reproduced the underlying acquisition failure: Plex timed
out during the pre-submission duplicate check. MusicGrabber read-only validation
succeeded and no download was submitted. The owner then explicitly removed the
requirement for a Plex duplicate check, delegating duplicate handling to
MusicGrabber.

Code 68 (`1.1.9-acquisition.3`) supersedes that preflight behavior. Eligible
recording selection submits artist/title directly to MusicGrabber without querying
Plex. Plex is used only after completion to locate the playable track. Verification
uses track-only search, stops at the first match, and falls back to recent tracks.
A verification outage retains the accepted import ID and waiting-for-Plex state;
it does not resubmit the download. Tests cover submission with unavailable Plex,
the exact artist/title payload, durable normal queue insertion, and Plex recovery.

Final direct-submission regression run: 148 tests passed, no failures/errors/skips;
debug assembly and full debug lint passed. No pre-submission Plex lookup remains.

Code 68 signed assembly and signature verification passed, and the APK installed
successfully over Wi-Fi ADB. Retried the original Andy Allder/DJ Choci “Dead Can
Dance” recording. MusicGrabber logged HTTP 200 for `/api/bulk-import-async` and
subsequent status polling of import `9895399c`; the Pixel displayed “Acquiring
track…”. This confirms live submission now proceeds without the Plex preflight.
APK SHA-256:
`eb7ef80c29aca1f1d678ce6c7724b7cde7885b8c2761854608f9c3e3fe48a368`.

MusicGrabber's live queue showed the exact submitted artist/title and its own
“Downloading · Checking for duplicates” stage. The Pixel continued status tracking
after leaving the picker and showed Connected in settings, with the new request
listed as Acquiring. Earlier failed attempts remain visible as history. Download
completion, Plex verification, and final queue insertion for this live request
were still pending at handoff. No release was published.

## MusicGrabber polling reduction — 2026-09-11

Candidate 1.1.9-acquisition.4 (69) reduces the acquisition polling cycle from five
to thirty seconds, spaces account GET calls by five seconds, and caches automatic
health checks for five minutes on success or one minute on failure. Concurrent
explicit health checks share one request. Room controls no longer force a check
on every opening. Submission POSTs remain unreplayed.

Controlled-response validation: Java 21 debug assembly, 150 unit tests (zero
failures/errors/skips), and lint passed (zero errors, 35 warnings). New tests cover
health cache expiry, explicit retry after failure, and concurrent check coalescing.
No additional live download was submitted for this change.

Read-only MusicGrabber diagnosis: current Settings shows Skip duplicates enabled.
The saved database and WAL were copied locally for read-only inspection; no saved
skip_dupes override was found. This does not establish the historical UI value.
Current container code defaults it to true, but the user recalls enabling it after
reset. The local tag fallback scans the whole library into a memory-only cache,
permits concurrent rebuilds, and timestamps the cache before the scan completes.
This is a plausible upstream slowdown, not a measured proof of the active bottleneck.
No MusicGrabber configuration or database was changed.

The signed candidate installed successfully over wireless ADB on Pixel
10.11.12.41:5555; package manager confirms version 1.1.9-acquisition.4 / code 69,
and the activity accepted launch. APK signature verification passed. SHA-256:
`c37f6bb30ed7e367cb1df5dd02d33bf5e83b01eac253e65c97ed1ad3103420ee`.
Live download completion and subsequent Plex queue insertion remain unverified.

## Acquisition status display — candidate 1.1.9-acquisition.5

The native phone/TV acquisition picker now tracks the submitted request by ID and
updates its visible header from the existing status poll. Search failures and
submission messages are separate; only search failures offer Retry lookup.
This also applies to the shared native nearby-room picker. No service polling
interval or submission/retry policy changed.

Controlled-response validation: Java 21 via android/build-debug.sh, debug and
signed release assembly, all 152 unit tests passed (zero failures/errors/skips),
lint zero errors and 37 warnings. Two new Compose regression tests exercise the
Acquiring → Waiting for Plex → Queued transition without resubmission and ensure
Retry lookup only appears for a lookup failure. A stale Kotlin incremental-cache
failure was resolved by rebuilding with -Pkotlin.incremental=false.

Installed over the existing signed app on the wireless Pixel; package manager
confirms version 1.1.9-acquisition.5 / code 70. APK:
android/releases/harmonicast-1.1.9-acquisition.5.apk
SHA-256: 3a80ba7b46e268ef9b147ca3424cd1e88bb03aa4b048baaf70b9b67bdc5d55d5.

Live Pixel/MusicGrabber validation: browsed Bowling for Soup → the official 1985
single → 1985 and submitted once. The same pinned header visibly changed from
1985 — Acquiring track… to 1985 — Queued without reopening the dialog. Retry lookup
was absent. MusicGrabber completed at 2026-09-12 03:32:17.900 UTC with Already
exists, using the previously verified FLAC; no additional download was needed.
The previous fresh-download test and this status-display test are distinct.

## Public release v1.1.9

Version name 1.1.9 / code 71 supersedes the acquisition candidates. Final Java 21
build through android/build-debug.sh completed debug and signed release assembly,
152 unit tests (zero failures/errors/skips), and lint (zero errors, 37 warnings).
The signed APK's package/version and existing Harmonicast certificate were checked.
Installed successfully over the test candidate on the wireless Pixel.

APK: android/releases/harmonicast-1.1.9.apk
SHA-256: f5e57368033ea676a11cdf99871035d7473c5189a8c7a75484acbb7760746dfa.
Stable GitHub release: https://github.com/sneedster/harmonicast/releases/tag/v1.1.9.


## Shared Plex capability slice — 2026-09-12

Command: `android/build-debug.sh :app:testDebugUnitTest :app:lintDebug`.
Final steady-source run: BUILD SUCCESSFUL in 51 seconds. 172 tests passed,
zero failures/errors/skips. Lint completed with zero errors; existing warning-level
findings remain in the generated report. The initial sandbox run could not write
the Gradle cache; validation used authorized access to the existing local cache.
An intermediate run overlapped a source edit and produced stale-position lint
errors; the final unchanged-source run above passed.

Coverage added: owner/shared/missing/invalid-source capability matrix; joined-guest
exclusion and overlapping client lifecycle; acquisition coordinator rejects joined
owners without posting; shared LocalHarmonicastCore with GuestRoomRouter supports
browse/request/vote and duplicate rejection; shared votes suppress Plex requests
and skip only automatic tracks; native eligibility accepts shared profiles and
rejects cleared profiles; Compose shared Rooms controls are enabled.

Visually inspected `android/app/build/reports/settings-layout/phone-shared-rooms.png`:
390 x 760 phone layout, readable copy and reachable Open room control, matching
existing Material/Settings primitives. Full existing Compose tests also passed.
The frontend strict static audit returned no findings (artifact in
`/tmp/harmonicast-shared-ui-audit.json`); it is not runtime accessibility evidence.

Runnable debug candidate: `android/app/build/outputs/apk/debug/app-debug.apk`.
No release published. Live owner/approved/unapproved Plex sharing proof, delegated
MusicGrabber access, definitive library-revocation teardown, actual service/network
startup on a shared account, cross-device Bluetooth/native transfer, and Android
Auto acceptance remain outstanding. No physical TV testing performed.


## Shared Plex continuation — live room guard and proof kit, 2026-09-12

Final command: `android/build-debug.sh :app:testDebugUnitTest :app:lintDebug`.
BUILD SUCCESSFUL in 32 seconds; 185 tests, zero failures/errors/skips. Lint completed
with zero errors and 37 warnings. APK: `android/app/build/outputs/apk/debug/app-debug.apk`.
No release or version bump was performed.

Added coverage verifies selected-user token use, server identity and exact music
section checks, wrong server/type/missing section, malformed-response distinction,
401/403 versus transient failures, initial failure versus an established room's
outage tolerance, cancellation/timeouts, stale source responses and teardown, guest
mode transitions, old guest/display capability rejection, and pending UI state.
A Robolectric test opens a real loopback GuestRoomGateway socket with a synthetic
shared source, verifies both LAN and nearby-router paths before/after denial, then
closes the listener. Another real HTTP test confirms Plex 403 status survives as a
typed error without exposing response-body details. These are not physical-device
or deployed Plex acceptance results.

Inspected `phone-room-access-check.png` in `android/app/build/reports/settings-layout/`:
existing 390 x 760 phone layout, readable pending summary, unchanged Open room label,
and disabled opening action. The complete Compose suite passes. The frontend strict
static audit reports zero findings in `/tmp/harmonicast-shared-phase2-ui-audit.json`.

Proof kit verification: `PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s
scripts/tests -p 'test_plex_sharing_probe.py' -v`: 12 tests pass. They cover transport
redirect refusal/response bounds, hidden-token CLI output, disabled-only dummy
contract, URL/path validation, explicit account control, exact item binding, malformed
and oversized records, duplicate JSON fields, bounded/paged discovery, repeated and
truncated pages, resource-token selection, and exclusive sanitized report writing.
A complete CLI run is exercised with synthetic responses. FFprobe verifies the
packaged synthetic FLAC is exactly two seconds and has the expected album tags.

The user confirmed that the test library/accounts are not yet prepared. The kit and
manual evidence worksheet are ready; live single-item discovery, direct-read
isolation, provenance, share removal with valid reused tokens, library fallback,
managed Home accounts, physical Bluetooth/native transfer, and Android Auto remain
outstanding. Production delegated MusicGrabber discovery/publication/login is not
implemented. Config-library exclusion from Android source selection remains pending;
the kit directs users to keep test media out of the playback library.
## Shared Plex owner preparation — 2026-09-12

`android/build-debug.sh :app:testDebugUnitTest :app:lintDebug` completed successfully:
200 tests, zero failures/errors/skips; debug APK assembled. Lint has zero errors
and 37 warnings. The setup tests cover live-owner gating, stale source/guest
rejection, empty-record review, reuse without another write, uncertain creation
recovery, conflicting metadata, failed read-back, duplicate libraries, overlapping
music folders, strict disabled records, bounded responses, and blocked redirects.
Compose tests cover folder validation, disabled fields/actions while busy,
cancellation, sanitized retry errors, and the distinction between Library ready
and enabled acquisition. The display entry network test expectation was corrected
to match the existing router's 404 for display-inaccessible operations; the router
authorization policy was not changed by this preparation work.

Inspected the rendered phone readiness state at
`android/app/build/reports/settings-layout/shared-plex-ready.png`. The existing
Settings suite also passed with the new action in the acquisition category.
The premium static UI audit reported no findings; it does not establish physical
device accessibility or live-server behavior. Bundled FLAC bytes match the tested
media asset. No live Plex library creation or Android metadata write was performed
during this implementation; these mutations need acceptance against the server.
Real MusicGrabber credential publication and recipient integration remain pending.

## Artist discovery tabs — 2026-09-23

- Fixed wide artist banner and Artist / Album tabs; only the selected body scrolls.
- Live Plex Music artist metadata confirmed separate art and thumb fields, including
  artists with no background. Background art is preferred, then thumbnail.
- Passed: android/build-debug.sh :app:testDebugUnitTest --tests '*ArtistDiscoveryLayoutTest'
  --tests '*LocalPlexClientTest' (36 tests).
- Compose/Robolectric verifies fixed banner/tab bounds during long biography scroll,
  independent tab positions, empty states, and short landscape reachability.
  Rendered and inspected 390x760 and 760x360 placeholder states in
  android/app/build/reports/artist-discovery/.
- Premium static audit: zero findings. git diff --check passed.
- No physical-device installation or real-image rendering was performed.

## v1.1.18 publication validation — 2026-09-23

- Version 1.1.18 (80); unchanged application ID and signing certificate compared
  with the downloaded published v1.1.17 APK.
- All 280 tests passed (zero failures/errors/skips) using the documented per-class
  isolation with android/build-debug.sh; debug assembly and lint passed.
- android/build-release.sh passed signed assembly and release vital lint after
  the complete isolated gate. No tests were skipped by the release workflow.
- apksigner verified the signature; aapt verified package/version/minimum SDK.
- APK SHA-256: 0fdae4ad148759337c6fdbe8606ccbc8f6c9bda91999a0e69afe7cfdfd9d5796.
- No physical-device installation was performed.

## Listening features preview — 2026-10-03

Signed `1.1.21-listening-preview` (code 83) upgraded the Pixel 10 Pro from
v1.1.20/code 82 with `adb install -r`, retaining account, palette and EQ settings.
This is a local preview; it has not been published.

- Complete Android release gate: 354 tests, zero failures/errors/skips; debug lint
  has zero errors and 41 warnings. Signed assembly and release vital lint pass.
- Physical phone UI: mix preset save/apply/remove, sound profile save/apply/remove
  with bypass-state restoration, live underplayed mix, and a three-track sonic
  detour. Temporary test presets were removed and usual discovery mode restored.
- Downloaded a complete 20 MB track through the new player menu from the existing
  Plex source. Completed audio appears in Downloads; no partial track was exposed.
- Cold-started the app with both Wi-Fi and mobile data disabled. Media3 reported
  PLAYING with advancing position and no player error; paused afterward. The test
  automatically restored both connections and verified their enabled state.
- Rolling cache: verified 12 completed tracks / 374 MB while the existing explicit
  20 MB download remained saved. Cold-started without Wi-Fi or mobile data;
  Android reported `Active default network: none`. The current cached track
  (A Number and a Name) played, then Next loaded Dust Bowl from the ordinary
  automatic queue; Media3 remained PLAYING, error=null, position 3352 → 6362 ms.
  Playback was paused and both connections restored. Automatic Plex ratings were
  temporarily disabled for test skips and restored afterward.
- Home: matching square mix cards, representative album collage previews and
  track-title history verified on the phone. Corrected inclusive Plex query bounds
  that admitted never-played entries into underplayed/forgotten previews. Added
  album/artist thumbnail fallback and a favorites-only artwork fallback when
  no 90-day candidates exist; actual rediscovery rules remain unchanged.
- Queue-cache status ignores cancelled/pruned generations, reports actionable
  current failures and permits retry without deleting saved audio.
- Fixed the discovered offline playlist error message to point to available
  downloads instead of displaying a raw Plex hostname. Also corrected singular
  download counts and preserved rated/unrated balance in rediscovery presets.
- Final APK SHA-256: `fe13e16e7a1f292078d90d5f7cf87aafd5b3fa82936a03dfdc452784bf594829`.

The demoscene TV scenes (plasma, starfield, wireframe) have native Compose rendering
and control/layout coverage. Physical TV frame pacing and remote behavior,
Android Auto, and prolonged background download scheduling remain unverified.


## v1.1.21 stable release packaging — 2026-10-03

The listening features above are packaged as stable v1.1.21, version code 84,
which supersedes the locally installed code 83 preview. The checked-in release
helper and Gradle defaults now produce this version without overrides.

`android/build-release.sh` passed the complete release gate: 354 tests in 52
classes, zero failures/errors/skips, debug lint with zero errors and 41 warnings,
signed release assembly, and release vital lint. Both Chromium guest/display
regression suites passed. APK manifest checks confirm the application ID,
version name and version code; apksigner verifies the signature and the certificate
matches v1.1.20. APK SHA-256: `4c6564eff89b41541a2d7e508360d91fcb6bf3978c599c4f8967423f04e6aa00`.

The stable APK installed over the Pixel preview with `adb install -r`; package
manager confirmed 1.1.21 (84) and MainActivity launch returned Status: ok.
A stable-build Home screenshot confirmed the retained Ember palette, four mix
collages, configured library access, and paused current track.
Physical listening/queue-cache evidence remains the preview validation above;
this packaging check does not add TV, Android Auto, prolonged background
scheduling, or independent sound-auditing acceptance.

## Plex artwork cache preview — 2026-10-05

The Now Playing regression was reproduced against v1.1.21: a minimal player
callback resolved an uncached track through Plex with its cover, but resolved a
cached track through the audio-only index and lost its artwork reference. The
fix preserves artwork independently of the stream URL, retains a credential-free
Plex image path in the offline index, and stores a bounded private JPEG cover.
Plex's selected cover is preferred; embedded artwork is the fallback. Existing
complete audio can receive covers without another audio request. Artwork failure
keeps audio playable and is throttled before another repair attempt.

- `VERSION_NAME=1.1.22-artwork-preview VERSION_CODE=85 ./android/build-release.sh`
  passed the complete gate: 363 tests in 53 classes, zero failures/errors/skips,
  debug lint with zero errors and 41 warnings, signed assembly and release vital
  lint. Nine new artwork regressions cover callbacks, current credentials,
  legacy cache backfill, source isolation, promotion/removal, cancellation,
  retry throttling, optional embedded pictures and private room image transport.
- The backfill worker test serves Plex metadata and cover pixels from a local
  HTTP fixture, verifies no audio endpoint request, and compares the existing
  audio bytes before and after. Embedded-picture tests model Android's optional
  retriever API; they do not establish real codec/tag extraction on a device.
- Chromium kiosk/guest and display-recovery suites passed using the existing
  Playwright runtime and `/usr/bin/chromium`. Guest image/request/vote behavior,
  keyboard navigation, narrow/wide layouts and recovery states remain covered.
  Inspected the rendered guest-phone and wireframe-player-TV states. The strict
  static audit scoped to the native Android sources reported zero findings.
- `git diff --check` passed. APK manifest checks confirm the unchanged app ID,
  version `1.1.22-artwork-preview` and code 85. `apksigner` verifies the signature
  and the certificate matches the stable v1.1.21 APK.
- Preview: `android/releases/harmonicast-1.1.22-artwork-preview.apk`.
  SHA-256: `21693b66bcced68b038ae40bcaee1ca929eedabe4f7b896b211b711fd1a527c4`.

This preview has not been installed or published; no Android device was attached.
Next acceptance is an upgrade on the phone followed by live Plex Now Playing,
cover backfill for existing audio, and a cold offline start with embedded artwork.
Physical TV, Android Auto and prolonged worker scheduling remain unverified.

## v1.1.22 stable artwork release packaging — 2026-10-05

The artwork fix above is packaged as stable v1.1.22, version code 86, which
supersedes the code 85 preview. The checked-in release helper and Gradle defaults
produce this version without overrides.

`android/build-release.sh` passed the complete release gate: 363 tests in 53
isolated classes, zero failures/errors/skips, debug lint with zero errors and
41 warnings, signed release assembly, and release vital lint. Both Chromium
guest/display suites passed. `git diff --check` passed.

APK manifest checks confirm `io.github.sneedster.harmonicast`, version 1.1.22
and code 86. `apksigner` verifies the signature and the certificate matches the
published v1.1.21 APK, whose local SHA-256 matches GitHub's release asset digest.
Stable APK: `android/releases/harmonicast-1.1.22.apk`.
SHA-256: `55314b16da0abf51c7017fbfca95f96189fa665b9934401abb925d57a0316e90`.

No physical-device installation or artwork acceptance was performed for this
stable package. Live Plex covers, old-cache backfill, real embedded-picture
extraction, TV, Android Auto and prolonged worker scheduling remain unverified.

## v1.1.23 stable Artist Radio and automatic-mix release — 2026-10-10

Both the reviewed automatic-mix album-diversity fixes and Artist Radio are
packaged as stable v1.1.23, version code 87. The checked-in Gradle defaults and
release helper produce this version without overrides.

`android/build-release.sh` passed its complete gate: 379 tests in 55 isolated
classes with zero failures, errors, or skips; debug lint with zero errors and
43 warnings; signed release assembly and release vital lint. Both Chromium
guest/display suites passed, and `git diff --check` passed. Read-only live Plex
selection and the native settings checks are detailed above.

APK metadata confirms `io.github.sneedster.harmonicast`, version 1.1.23 and code
87. Signature verification passed; the certificate matches the published
v1.1.22 APK, whose local SHA-256 matches GitHub's asset digest.
Stable APK: `android/releases/harmonicast-1.1.23.apk`.
SHA-256: `60759d3eeecc7989cdcbc683896c5b8734314a9d13b63272af06052298983fbc`.

No physical-device installation, listening acceptance, TV, or Android Auto
trial was performed for this release. Sound matching remains best effort,
with no strict tempo guarantee; sparse stations can exhaust their matches.
