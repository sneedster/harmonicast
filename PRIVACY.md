# Privacy

Harmonicast is a standalone Android Plex music player. The project operates
no central account service and includes no advertising, analytics, telemetry,
or third-party crash-reporting SDK.

The app connects to Plex for sign-in, server/library discovery, metadata, artwork,
audio, and supported rating/play-history updates. Plex's privacy policy and terms
apply. The selected Plex server may be local or remotely reachable.

The device stores Plex credentials, server/library selection, preferences, queue,
playback state, and listening information. Android media controls and Android Auto
receive track metadata and artwork. Sign out to remove the personal source;
clear storage or uninstall to remove all local app data. Plex-side data is managed
separately.

Harmonicast can request gain, loudness measurements and sonic
matches from the selected Plex server. It calculates overlaps on the device.
It does not send audio to a third-party analysis service. The shuffle report
can read metadata for the entire selected library, which can use mobile data.

The optional MilkDrop TV visualizer uses a short window of local playback
samples. The paired room display receives eight frequency levels from the
host while its visualizer is active. It receives no raw audio or stream
address. Visualization needs no microphone or external preset service.

Saved Harmonicast smart playlists store names and rules privately on this
device. Plex receives the filters when they run. Large pending selections
store numeric Plex track IDs in the app’s private, non-backed-up files.
Signing out clears saved rules and the active queue. Android Auto can display
saved list names when browsing personal playlists. **For you** also shows
saved smart playlist and mix preset names. Editing a regular Plex
playlist changes the server copy. Reordering an entry takes effect immediately.

Listening stats use up to 500 finishes and skips on this device. The display
history excludes stream URLs, artwork URLs, credentials and participant IDs.
Clearing it leaves recent-play timestamps used for repeat protection and any
Plex-side history intact. A different account or sign-out clears those local
timestamps. A library switch clears the display history.

Starting with v1.1.33, skipping a track never writes a rating to Plex.
Personal votes and optional completion boosts can still
change your Plex ratings. The minimum rating for automatic selections is a
local preference. Changing it leaves your Plex ratings untouched.

Offline downloads and the rolling queue cache store complete audio, cover images and track
metadata in private app storage, excluded from Android backup and device transfer.
The queue cache defaults to 12 tracks and allows mobile data; its window and mobile
preloading can be changed in Downloads. Manually saved downloads default to Wi-Fi
only. Switching Plex account or library hides other download scopes; signing out
deletes all saved audio and covers. Clearing the rolling cache preserves manually saved tracks
and their covers. Artwork is fetched from the selected Plex server, with embedded
file artwork used as a fallback; no new third-party artwork service is contacted.
Offline download playback keeps play/skip history locally and does not replay Plex
rating or history updates later. Sound profiles and visualizer settings stay on
this device. TV visualizations analyze playback audio locally and do not record
microphone audio or send audio analysis to a service.

Opening a room temporarily enables nearby discovery and a local HTTP guest/display
interface. Starting with v1.1.26, an Android Auto projection connection also
opens a room automatically after verifying Plex access. Disconnecting closes an
Auto-started room, but preserves a room opened manually beforehand. You can close
the room in Rooms without disconnecting Auto. Existing Bluetooth permissions and
local-network reachability are still required for their respective transports.
Guests see shared metadata, requests, votes, and playback state.
Invitation links/QR codes grant temporary access; treat them as access credentials.
Ending a room revokes access. Native transfer sends current audio through the host
to the chosen receiver. Guests/receivers do not receive the host's Plex token.
Network visibility depends on local network security. No public room relay is
provided, and the app does not sell personal data.

Update checks connect to GitHub for public release metadata. Automatic checks
are enabled by default and run on each fresh launch; existing opt-outs are
preserved. You can turn automatic checks off in Settings → About & updates →
Check automatically on launch, or use Check for updates to check manually. APKs
are downloaded only on request. GitHub receives normal connection information
such as IP address and the app version in the update-check user agent; no Plex
credentials or listening data are sent. Downloads stay in the app cache.

Voice input starts only when you select a microphone button. On TV, Harmonicast
requests microphone permission and uses Android’s installed speech-recognition
provider. That provider may send audio to its own service under its privacy policy.
Harmonicast does not store voice recordings; recognized text becomes a search or
filter query sent to the selected Plex server. Listening stops on completion,
cancellation, leaving the app, or after a short timeout.

Music acquisition is optional. When configured, Harmonicast connects to the user's
MusicGrabber service with account credentials or an explicitly selected API key.
Passwords, API keys, and session tokens are encrypted locally with Android
Keystore. Remember login is enabled by default; disabling it retains only the
session token and requires another sign-in after expiration. Disconnect removes
local credentials and attempts to revoke the app's session.

External music searches send the chosen search text and catalogue identifiers to
MusicBrainz. Acquisition sends the selected artist/title to MusicGrabber. The app
stores request metadata and import identifiers to recover progress and avoid
submitting or queuing a request twice. Plex remains the playback source; acquired
tracks must appear in the selected library before they enter the queue. Changing
the account, service, or library suspends incompatible pending requests.

Computer-assisted setup temporarily opens a separate HTTP page on the device's
private Wi-Fi/Ethernet address. It uses a pairing code and a short-lived capability,
requires confirmation on Android before saving, and closes after completion,
cancellation, or five minutes. This page uses the private network's transport
security; its code and browser session must be treated as temporary credentials.
Login values are sent in request bodies, never URLs, and are not saved to browser
storage or returned by the setup API. No public relay or hosted setup service is used.

Room acquisition defaults on only after a configured MusicGrabber connection and
its acquisition permissions have been verified. An explicit host opt-out is
remembered across rooms and restarts; shared-library hosts also require the
owner's published room-acquisition grant. No acquisition starts without a request.
Guest requests use the host's configured MusicGrabber account and are attributed
to the requesting participant. Guests never receive service credentials. Accepted
requests may finish and enter the host's queue after room acquisition is disabled
or the room closes. Recipient opt-outs and the owner's shared-access restrictions
remain in force.

During eligible online owner playback, Harmonicast sends the track identifier,
play/pause/stop state, playback position, duration, and accumulated listening time
to the selected Plex server. Plex can forward qualifying listens through its
configured scrobbling integrations, including Last.fm. Harmonicast does not need
separate Last.fm credentials. Explicit offline queues, disconnected playback,
shared read-only sources, and joined guest sessions do not submit these reports;
offline listens are not automatically replayed later.

Questions: [GitHub issues](https://github.com/sneedster/harmonicast/issues).
Harmonicast is not affiliated with or endorsed by Plex.
