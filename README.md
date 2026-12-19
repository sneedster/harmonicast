# Harmonicast

Standalone Plex music playback for Android phones, tablets, TV, and Android Auto.
Plex and access to a Plex Music library are required. Android 8.0 (API 26) or later.

## Install

Download the signed APK from the [latest release](https://github.com/sneedster/harmonicast/releases/latest).
Install over the existing signed app to retain personal-mode settings and data.
Choose **Sign in with Plex**, then your server and Music library. TV setup shows
a QR code for Plex sign-in on your phone. Shared libraries support listening.
Shared-library users can host rooms, pair a playback device and rate tracks
under their own account. Harmonicast only reports playback history to Plex for
server owners. Automatic ratings require a separate opt-in.

Starting in v1.1.32, choose **Shuffle library** on Home for a random pass through
your selected Plex music library. **Your automatic mix** still favors rated music
by default. See the [logic audit](docs/LOGIC_AUDIT_2026-12-18.md) for the comparison
and remaining device checks.

The [smart playback preview](docs/SMART_PLAYBACK.md) adds adaptive transitions,
ordered album playback, smart playlists, sonic journeys, listening history and
an on-demand shuffle report. The guide includes a short phone and car test plan.
[MilkDrop](docs/MILKDROP.md) adds 87 classic presets on Android TV and the
paired browser display. [Download v1.1.33-preview](https://github.com/sneedster/harmonicast/releases/tag/v1.1.33-preview)
to try these features. Android normally blocks installing v1.1.32 over the preview.

## Features

- Nocturne browsing/player UI with persistent Nocturne, Aurora, and Ember palettes.
- Albums, singles, EPs, artists, biographies, live search, and paged Plex playlists.
- Voice input through Android speech recognition and remote-friendly TV focus.
- Whole-library shuffle, request-first queues, configurable automatic mix, adaptive ratings, and Artist Radio.
- Android Auto library browsing, artwork grids, playback, thumbs up/down, and track ratings (controls may appear under More).
- Temporary nearby rooms, requests/votes, and bundled browser guest/display pages.
- Owner-controlled native room playback transfer and take-back.
- Optional **Stay awake while charging** while Harmonicast is open.
- Saved mix presets, rediscovery mixes, explicit offline audio
  downloads, a rolling queue cache for patchy reception, named sound profiles, TV demoscene backgrounds, and sonic detours.
  See [listening features and validation limits](docs/LISTENING_FEATURES.md).

Rooms are for nearby guests. Native transfer needs a reachable local Wi-Fi/Ethernet
network. Internet guest control is outside scope. Active Android Auto projection
retains playback authority until disconnected. Artist Radio depends on Plex support.

## Settings and music tuning

Settings includes **Appearance**, **Playback**, **Equalizer**, **Automatic mix**,
**Artist Radio**, **Automatic ratings**, **Music acquisition**, **Plex account**, and **About & updates**. Phones open a page
per category. Larger displays keep the category list beside the selected page.
The mini-player remains available.

### 10-band equalizer

Open **Settings → Equalizer** for ten fixed frequency bands from 31.5 Hz to
16 kHz. Drag a point up to boost that range or down to cut it, up to ±12 dB.
All ten points stay together on one graph with a smooth connecting line. Each
band adjusts independently; tap a band and use minus/plus for precise changes.
Choose Flat, Bass lift, Warm, Vocal, Bright or Lively as a starting preset.
**Preamp** controls overall EQ level without automatic volume reductions.
**Reset to flat** centers all bands and preamp; switching EQ off keeps the settings.
TV remote left/right selects a control and up/down adjusts the selected band.

Settings save on this device and apply to local or received playback. The earlier
curve-editor preview starts flat/off on upgrade. See [implementation and validation](docs/EQUALIZER.md).

### Rooms

Use **Rooms** to join or host a room, share guest/display QR codes, or transfer and
take back playback. The Settings hub also links to Rooms.

Starting with v1.1.26, connecting Android Auto projection automatically opens
a guest room after the usual Plex-access check. Disconnecting closes only the room
started by Auto; a room already open or opening manually stays open. You can end
the automatic room in Rooms; it stays closed until the next Auto connection.
Nearby Bluetooth discovery needs its existing permissions, and browser guests
still need a reachable shared local network.

Starting with v1.1.27, room music acquisition defaults on after a
configured MusicGrabber connection passes its access check. Turning it off is
remembered across rooms and app restarts. Shared-library hosts still need the
owner's room-acquisition grant. Nothing downloads without a request.

For browser guests, choose **Invite guests**. Type the short local address shown
on the host (for example, `http://192.168.1.20:8788`) and enter the room's four-letter
code. Both devices need the same Wi-Fi. No long invitation URL is required; QR
scanning and shared links remain optional. An old browser tab asks for the current
room code when its previous access expires.

For a screen without a camera, choose **Open room display** on the host. Connect
the other device to the same Wi-Fi, type the short local address shown in its
browser, and enter the four-digit display code. QR scanning remains optional.

### Shuffle library and automatic mix

Choose **Shuffle library** on Home, the shuffle icon in Your library, or **For you → Shuffle library** in Android Auto. This draws from the whole selected Plex music library. Every track position gets one turn in a randomized pass. Ratings, play counts and album preferences do not affect the order. Unavailable tracks, recent plays, the current song and queued tracks are skipped. Existing requests play first.

Choose **Your automatic mix** on Home to return to weighted picks. By default, eight slots in ten favor rated songs. **Settings → Automatic mix** controls that balance and how strongly to favor higher ratings. Equalizing the weights alone keeps the rated/unrated split. Choosing a different Home mix exits the previous discovery filter.

For saved files only, use **Downloads → Shuffle**. It stops when those files run out.

**Avoid recent repeats** defaults to **1 week**. Available options are Off, 1 day,
3 days, 1 week, 2 weeks, and 30 days.

- Automatic tracks are excluded using the newer of Plex
  last-played time and local play/skip history, including tracks already queued
  when they come up. Skips count even with automatic ratings off.
- Explicit requests, Artist Radio, and Previous remain available.
- If a batch is empty, the mix stops and keeps the repeat window in effect. When
  shuffle has more positions to check, a second tap continues the search.
- Skips on other devices and apps are only known when Plex records them.

### Automatic ratings

**Automatic ratings** requires explicit opt-in before its completion, skip, and
repeat-play controls can be adjusted.

- Changes are saved to Plex and can replace existing ratings.
- Turning the feature off does not undo past changes.
- Defaults preserve the earlier tuning.

### Device preferences

Preferences stay local to each device. During native transfer, the controlling
host's preferences apply.

Music tuning and the Settings layout were introduced in v1.1.8.

For the optional connection in **Settings → Music acquisition**, see the
[MusicGrabber setup guide](docs/MUSICGRABBER_SETUP.md) or the
[SoulSync setup guide](docs/SOULSYNC_SETUP.md) (available starting with v1.1.29).

## Share the app

Use **Settings → About & updates → Share app** for a QR code linking to [harmonicast.app](https://harmonicast.app).
Phones also offer a share-link action. Browser guest pages include **Get the Android app**;
guests can continue using the browser without installing anything.

## App updates

Use **Settings → About & updates → Check for updates** to check GitHub Releases.
Automatic checks run on each fresh launch by default; an existing opt-out is
preserved. Available updates offer **Update now** or **Later**, and downloading
is always your choice. You can turn automatic checks off in Settings. Harmonicast verifies the APK checksum, package, newer version code
and matching signing certificate before opening Android’s installer. If prompted,
allow Harmonicast to install apps, then return and tap **Install update**. Installing
restarts the app; same-key updates preserve settings and local data.

## Background playback

If music stops with the screen off, use **Settings → Playback → Background playback settings**
to review Android battery optimization. Uninterrupted playback under every OEM
battery policy is not guaranteed. See [validation notes](docs/ANDROID_VALIDATION.md).

## Build and release

Use Java 21 and Android SDK 35 through the checked-in wrapper helper:

```sh
./android/build-debug.sh
./scripts/release-check.sh
./android/build-release.sh
```

Set JAVA_HOME and ANDROID_HOME for another workstation. Do not use Java 25 with
this Kotlin toolchain. Signed builds require your own ignored signing.properties
and keystore; android/create-release-keystore.sh helps create them. Keep the same
signing key for upgrades. Release APKs are written to android/releases/.
Releases use vX.Y.Z tags from main.

[Privacy](PRIVACY.md) · [Releases](RELEASES.md) · [Roadmap](ROADMAP.md)

Harmonicast is not affiliated with Plex. Licensed under AGPL-3.0-or-later.
