# Harmonicast architecture

## Personal playback

The Android app owns its queue, playback, preferences and local listening state.
It connects directly to Plex for authentication, library browsing, streaming,
artwork and supported rating/history updates. Shared users can listen, host
rooms and rate tracks on their own accounts. Server history updates and manual
playlist edits are limited to owner sources. Android Auto controls this same
local playback through Media3.

### Smart playback

The app queue is authoritative. Each occurrence has its own local identifier.
Before a prepared track starts, the service checks the queue generation,
the first occurrence, the minimum rating and repeat eligibility again.
An ordered join uses a private Media3 item.
A measured overlap starts a separate player near the ending. Once its clock
advances at nonzero gain, the app takes the song from the queue and switches
Now Playing, artwork and the Android media session to that player. The
outgoing player finishes its fade in the background. Its history entry and
the measured overlap are recorded when the fade ends. A room receiver does
not participate in this local handoff.

Plex playlist runs keep repeated occurrences. Local smart lists freeze the
matching track IDs at launch. Large orders live under the app’s no-backup
directory. Only a page of metadata is fetched at a time. A continuation
counts preceding collection entries. Play next also records that the rest
of the collection precedes existing requests. The next individual request
restores request priority in the same write that updates the queue. Profile
changes clear incompatible state and invalidate old work.

### Automatic picks and personal votes

The player records each selection’s origin. A generated playlist can keep its
order in the same queue as requests while still respecting the minimum rating.
Unrated tracks pass this check. An explicit zero is a rating. Changing the
minimum during a shuffle refill discards the stale result and retries without
advancing the saved shuffle order. A mix preset leaves the minimum unchanged.

Ordinary skips update history and repeat protection locally. An explicit vote
and an optional completion boost are separate operations. The app updates
queued and downloaded copies after Plex accepts a rating. When a down-vote
finishes, only a matching automatic track can trigger the skip.

Android Auto uses stable playback actions for the two original mixes. It
resolves saved smart playlists and presets by ID when playback starts.
Changes to saved lists and presets invalidate the corresponding car folders.
The car and phone use the same selection logic.

See [Smart playback](SMART_PLAYBACK.md) for controls and failure behavior.

## Nearby rooms

Sharing is temporary. Rooms can be opened manually or automatically when the media
service observes a new Android Auto projection connection. Automatic starts reuse
the same live Plex-access check and room permissions. Only an Auto-started room
(including a pending access check) closes on projection disconnect; a pre-existing
manual room is preserved. Repeated projection notifications do not reopen a room
that was closed manually or expired. Media-browser connections alone do not open
sharing. The host advertises a room only while enabled.
Native guests use nearby discovery and room-scoped capabilities. Browser guests
and displays use the HTTP gateway and bundled pages hosted by the Android device.
Keep these room endpoints separate from Plex credentials and owner-only controls.
Ending sharing revokes room access and disconnects guests.

Requests take priority over upcoming playlist tracks and the automatic mix, with
fairness between participants. The current song finishes and the playlist then
resumes in its original or shuffled order.
Restart a playlist queued before this change to record its track provenance.
Guests can request and vote over the nearby connection. Plex configuration and
playback ownership stay with the host device.

## Native TV transfer

The owner can offer playback to a nearby receiver and take it back. Audio flows
through the host without revealing its Plex token. Transfer needs reachable local
Wi-Fi or Ethernet. Active Android Auto projection retains playback authority
until it disconnects.

## Browse and persistence

Plex collection queries use bounded pages, selected-library identity checks and
artist filters that include albums, singles and EPs. Profile and playback state
live in Android storage; a temporary room connection does not replace the home
Plex configuration. Signing out clears token-bearing local playback state.

GitHub signed APKs are the supported distribution. Keep release signing keys and
local SDK configuration outside Git.

## Optional music acquisition

The process-wide acquisition coordinator owns MusicBrainz catalogue lookups,
provider authentication, durable requests, job polling, and Plex
verification. It starts with the app/media service and resumes persisted work
when the process returns; it does not schedule a separate Android background job.
Playback remains Plex-only. Shared libraries need a verified delegated grant
for acquisition; room hosting is independent of that grant.

AcquisitionProvider adapters own service authentication, input validation, submission,
health checks, and progress mapping. AcquisitionAccount owns encrypted storage,
connection identity, read pacing, and bounded session refresh. The coordinator
owns catalogue selection, access checks, durable request state, Plex verification,
and queue admission. MusicGrabber and SoulSync use this same coordinator. Old
credentials without a provider field keep MusicGrabber and their original identity.
SoulSync connections bind pending work to a key fingerprint and use Bearer API-key
authentication; no session login or logout is sent. SoulSync tracking expiry checks
Plex before marking an unmatched request unconfirmed, without replaying its POST.
See [SoulSync setup](SOULSYNC_SETUP.md) for scope and recovery details.

Account login uses MusicGrabber's session API and fetches `/api/auth/me` to bind
requests to the actual account ID. Keystore-encrypted credentials are separate
from ordinary preferences. Remembered login permits one serialized re-login after
an authentication rejection; invalid credentials require user intervention.
Advanced API-key mode is explicit and never an automatic fallback.

Accepted requests survive dismissal of the picker, room teardown, and process
restart. Uncertain submissions retain a separate state and are never replayed;
the owner can dismiss their tracking after checking MusicGrabber. Account, service,
and Plex-library identities prevent recovery against a different destination.
Import completion examines track outcomes as well as the overall job state. The
selected Plex library must contain a matching track before queue admission.

Queue writes serialize across local core instances. Acquisition fulfillment
commits the queue and a durable request-ID receipt together, then updates the
request record; recovery cannot enqueue the same fulfillment twice. Acquisitions
use the ordinary manual-request fairness rules. Pending guest acquisitions reserve
slots in the existing five-request allowance, including ordinary track requests.

A room-scoped permission defaults on after a configured acquisition connection
passes an access check; explicit host refusals persist across rooms/restarts and
shared hosts still require the owner's published room grant. Startup checks the
connection without requiring a Settings visit. The gateway enforces the permission
for browser, display, and Bluetooth operations. Only safe catalogue/request DTOs cross that
boundary. Bluetooth uses bounded pages and full recording IDs for submission;
display labels may be shortened to fit transport limits.

Computer setup uses a separate temporary listener and capability, with one paired
browser, a five-minute lifetime, failed-pairing limits, and Host/Origin validation.
Login candidates stay staged until confirmation on Android. Cancelled or replaced
candidates have their sessions revoked where possible. The setup listener uses
the same private-network HTTP trust boundary as local rooms and never accepts room
capabilities. Its lifecycle is retained in a ViewModel across activity recreation.

MusicGrabber's bulk single input currently splits on the first hyphen-like
separator and limits each line to 200 characters. Harmonicast rejects ambiguous
artist names or multiline/oversized selections rather than silently acquiring a
different track. MusicGrabber service installation and account management remain
outside Harmonicast.

MusicBrainz acquisition results require an official Album, EP, or Single release.
Selection revalidates eligibility and submits only artist/title. MusicGrabber owns
duplicate checking; Harmonicast performs no Plex lookup before submission. Plex
track-only lookup happens after import completion to locate the playable item,
stopping at the first match and using recent tracks only as a fallback.

MusicGrabber background tracking uses a 30-second polling cycle and spaces account
GET calls at least five seconds apart. Automatic connection checks cache success
for five minutes and failure for one minute; concurrent checks share one result.
Opening room controls uses that cache. Explicit Test connection can refresh it.
The polling loop backs off to at most five minutes when a cycle throws.

## Shared Plex capability foundation (development)

`PlexAccessPolicy` separates hosting, native playback offering, Plex writes, manual
acquisition management, and submission. Shared source ownership is never upgraded.
The UI, media service, native receiver, and acquisition coordinator reuse this
policy. `NearbyGuestParticipation` tracks live client participation in process and
prevents nested hosting and personal acquisition while joined; it is not persisted.
Receiver pairing remains explicit and retains the existing local-network and lease
checks. Receiver source replacement stops output; profile reload tears down hosted
rooms, and the room monitor checks source/participation changes every ten seconds.

`GuestControl.roomVote` preserves owner voting and allows shared-host guest reactions
without Plex writes. Shared down votes can skip automatic tracks, while manual
requests remain queued. The room router retains deduplication and sanitized DTOs.
Delegated configuration discovery, credentials, and live revocation enforcement are
still pending the proof described in `SHARED_PLEX_ACCESS_PLAN.md`.

### Verified room lifetime

`LocalPlexClient.canAccessMusicLibrary` checks the actual server machine identifier
and selected music section with the saved source token. `PlexRequestFailure`
retains HTTP status without response bodies or URLs. `PlexRoomAccessGuard` binds
verification to a source and serializes checks with a timeout. A pending startup
cannot be reused after teardown, source replacement, or joining a nearby room.

The media service verifies before opening its gateway, reports pending access in
the existing room summary, and rechecks roughly every minute. A confirmed denial
or missing selected section revokes access and stops playback/output; transient
failures preserve an existing room but cannot create a newly authorized room.
Source/guest changes are also checked locally at ten-second lifecycle intervals
and on each routed request. GuestRoomRouter guards both LAN and nearby operations,
rechecks before queue admission and after suspended responses, and native host
transfer uses the same room guard. This does not bypass server-side restrictions
or upgrade shared sources to owner authority. Real-device propagation remains an
acceptance check; automated tests use synthetic responses and real loopback sockets.

The developer-only `scripts/plex_sharing_probe.py` collects phase 1 evidence. It is
not part of Android's production delegated-acquisition path and publishes nothing.
