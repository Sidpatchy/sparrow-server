# Sparrow Server

An album-first Java 25 music server using Javalin, Log4j 2, Lucene, and SQLite
or PostgreSQL. It exposes an OpenSubsonic API plus edition, listening-history,
and album recommendation extensions. No Sparrow client is required.

## Run

Install a JDK 25 and put `ffmpeg` and `ffprobe` on `PATH`. For AcoustID lookup,
use an FFmpeg build with the `chromaprint` muxer (`ffmpeg -muxers`). From the repository root:

The build uses the sibling `sparrow-sonic` checkout (or the published
`com.sidpatchy.sparrow:sonic-core:0.1.0-SNAPSHOT` artifact in Maven Local).
Use `-PsparrowSonicDir=/path/to/sparrow-sonic` to build against a different checkout.

```sh
./gradlew test installDist
sparrow=./build/install/sparrow-server/bin/sparrow-server
export SPARROW_DB="$PWD/data/sparrow.sqlite"

# Import one owned edition per directory. Disc subdirectories are fine.
"$sparrow" import "/music/Aphrodite's Child/666 (2024)" "2024 reissue"
"$sparrow" import "/music/Aphrodite's Child/666 (original)" "Original CD"

# Set your own passwords. Usernames are persistent listener identities.
export SPARROW_USERS='{"alice":"replace-with-your-password"}'
"$sparrow" serve
```

Connect a Subsonic client to `http://127.0.0.1:4040` using salted-token
authentication. `SPARROW_HOST` and `SPARROW_PORT` override the loopback listener.
Use HTTPS at a reverse proxy when serving other machines.

For direct HTTPS without a reverse proxy, set `SPARROW_TLS_KEYSTORE` to a
PKCS#12 keystore containing the server certificate and private key, and
`SPARROW_TLS_KEYSTORE_PASSWORD_FILE` to a private file containing the keystore
password on one line. The configured port then serves HTTPS. Set
`SPARROW_TLS_ALLOW_HTTP=true` to also accept existing HTTP clients on the same
port, for example when a trusted private-network proxy still uses HTTP.
For a private CA or self-signed certificate, trust the issuing certificate on
each client and include the server's DNS name or IP address in the certificate
subject alternative names.

`SPARROW_USERS` bootstraps missing accounts; the alphabetically first username on
a fresh database becomes administrator. Password changes, accounts, and roles
persist in SQL. Later startups can omit `SPARROW_USERS`. Removing an environment
entry does not disable the persisted account; use the `deleteUser` API to
deactivate it. Deactivation retains all listening history.

Sparrow Sonic is disabled by default. Administrators can enable it in the
player's Server settings, pause/resume its single CPU worker, see analysis
coverage and errors, and retry failures. Existing six-value analysis is
available immediately after migration; opening/closing analysis is backfilled
by decoded audio identity. Existing track IDs, waveform caches and listening
history are retained. When enabled, the player exposes seedless Radio on Home
and Start Radio in the playing-track menu.

### Personal radio and listening events

Clients can discover `sparrowTasteProfile` v1 independently of the Sonic worker.
Send actual playback from across the music library, including manually selected,
queued, shuffled and replayed tracks. `POST /rest/reportSparrowListeningEvents`
accepts a form field `events` containing a JSON array of 1–128 observations:

```json
[{"eventId":"phone-812","trackId":"track-id","listenedMs":178000,"durationMs":180000,"occurredAt":1780000000000,"action":"complete","source":"manual","sessionId":"evening-16"}]
```

Keep the event ID and end timestamp stable on retries, and the session ID stable
across continuous playback. Include `stationId` only when known. A foreign or
missing station, unknown track or zero listening time contributes nothing.
Small clock differences (up to five minutes ahead) use server receipt time;
larger future timestamps are ignored without blocking the rest of the upload.
Radio weighs actual listening fractions, early skips, deliberate choices and
recency. Staying with a station provides a bounded signal for its original
anchor and the sound of the tracks heard; returning across distinct sessions
strengthens that signal. Generating a batch does not record a listen. Recent
dated scrobbles (including mapped Plex plays) supply weaker evidence where no
corresponding playback report exists. Ratings retain their independent role.

`getSparrowTasteProfile` returns only the signed-in listener’s reported totals
(`events`, distinct `tracks` and `sessions`, `listenedMs`, `radioMs`). Radio time
includes deliberate replays reported with an owned station ID.
`POST /rest/resetSparrowTasteProfile` clears those events and excludes earlier
plays and late retries from learning. It preserves ratings, history and station
revisions. The event data and reset cutoff are included in database backups.

For graphical first-time setup, start a fresh server without `SPARROW_USERS` or
OIDC configuration. Sparrow prints a one-time setup code in the server console.
Open the web player or connect to the server from the Linux player, enter the
code, and create the administrator. The setup screen is disabled once an account
exists. The player opens Server administration so you can configure music folders,
scan the library, and optionally import from Plex. In the Plex wizard, choose
**Upload local database…** to upload a standalone snapshot (up to 8 GiB), or
enter a server-side snapshot path. The same inventory, preview and confirmation
process applies to either.

Passwords must be recoverable for salted-token compatibility, so Sparrow encrypts
them with AES-GCM. It creates a separate key alongside the SQLite database
(`<database filename>.key`), or at `data/postgres.key` for PostgreSQL. Alternatively
set `SPARROW_AUTH_KEY` to a base64-encoded 32-byte secret. **Keep that key with your
backups**; a different key cannot decrypt existing credentials.

Generate and revoke opaque OpenSubsonic API keys through the CLI:

```sh
"$sparrow" api-key alice phone
"$sparrow" revoke-api-key alice phone
```

## Authentik / OpenID Connect

Sparrow supports Authentik as a first-class OpenID Connect provider alongside
local accounts. It uses authorization code + S256 PKCE, verifies signed ID
tokens against the discovered JWKS, and supports provider-scoped OAuth access
tokens in the `Authorization: Bearer` header. OpenSubsonic clients do not need
to implement OIDC to use an Authentik account.

In Authentik, create an OAuth2/OpenID provider and application:

- Client type: **Confidential**. Configure an RSA signing key (RS256).
- Redirect URI (strict): `https://music.example.com/auth/oidc/callback`.
- Select `openid`, `profile`, and `email` scope mappings. Authentik's default
  profile mapping includes group membership.
- Use the per-application issuer mode (the default) and set an application access
  policy restricting who can sign in.

Configure Sparrow with the exact issuer shown in the provider's discovery
document (including its trailing slash if present):

```sh
export SPARROW_OIDC_ISSUER='https://auth.example.com/application/o/sparrow/'
export SPARROW_OIDC_CLIENT_ID='your-client-id'
export SPARROW_OIDC_CLIENT_SECRET='your-client-secret'
export SPARROW_OIDC_REDIRECT_URI='https://music.example.com/auth/oidc/callback'
export SPARROW_OIDC_ALLOWED_GROUP='sparrow-users'
export SPARROW_OIDC_ADMIN_GROUP='sparrow-admins'
export SPARROW_OIDC_CREDENTIAL_TTL_DAYS=30
```

Group matching uses exact names. The allowed group is optional; the admin
group controls the administrator role on each verified login or bearer
authentication. For a new **OIDC-only** instance, omit `SPARROW_USERS` and
configure the admin group. Members of the admin group must also belong to
the allowed group if one is set. Local accounts can coexist for fallback.
OIDC endpoints must use HTTPS; HTTP loopback is supported for development.

**Linking existing listeners:** Sparrow identifies an OIDC account by the
immutable `(issuer, sub)` tuple. It never links accounts based on email or
display username. Before the first credential-issuing login, open
`https://music.example.com/auth/oidc/login?kind=inspect` in your browser.
After SSO, the JSON response shows your verified `issuer` and `subject`
without creating a listener. An operator can then link that subject to an
existing Sparrow or Plex-import listener:

```sh
"$sparrow" oidc-link 'verified-subject-from-inspection' 'alice'
```

The listener's history, playlists, ratings, and edition preferences retain
their original identity. On linking, the old local password and legacy
non-expiring API keys are no longer accepted for that listener. An Authentik
username change does not change the Sparrow listener ID.

**Connecting a generic Subsonic client:**

1. Open `https://music.example.com/auth/oidc/login?kind=apiKey&label=phone`
   in a browser and complete Authentik SSO.
2. Copy the `apiKey` from the authenticated JSON response into a client
   supporting OpenSubsonic API-key authentication. For clients supporting only
   username/password or salted tokens, request `kind=appPassword` and enter
   the returned `username` and `password` instead. The app password is a
   Sparrow-issued device secret, not your Authentik password.

Native clients can also use Authentik's device authorization flow. Configure
a default device-code flow for the Authentik brand
([Authentik instructions](https://docs.goauthentik.io/add-secure-apps/providers/oauth2/device_code/)).
`POST /auth/oidc/device` with `{"kind":"apiKey","label":"desktop"}` returns a
verification URL, user code, secret `deviceId`, and polling interval.
After displaying the verification URL and code, poll
`POST /auth/oidc/device/token` with `{"deviceId":"..."}`. Respect the returned
interval and `Retry-After` header. HTTP 202 means approval is pending; HTTP
200 returns the issued device credential once. Authentik client credentials
remain on the server.

When configured, Sparrow advertises `sparrowOidc` v1 in standard extension
discovery; `/auth/oidc/status` exposes the enabled provider and login path.

Device secrets are shown once, expire after the configured lifetime (30 days
by default), and can be revoked individually. A compatible client can use
`POST /auth/credentials` with a verified Authentik bearer access token and JSON
`{"kind":"apiKey","label":"phone"}`. `GET /auth/credentials` lists credential
metadata, and `DELETE /auth/credentials/{id}` revokes an owned credential.
Operators can revoke all credentials (or those with a matching label):

```sh
"$sparrow" revoke-oidc-credentials alice phone
```

Bearer access is introspected and checked against Authentik on each request.
Device credentials deliberately work without contacting Authentik until they
expire. A verified subsequent sign-in that fails the allowed-group check
revokes that listener's device credentials. For immediate revocation without a
new sign-in, revoke credentials or deactivate the Sparrow account. Authentik
identity mappings and device credentials are included in database backups;
retain the separate account encryption key for app-password recovery.

## Import and identity

Import reads files without modifying them. It starts with embedded tags, including
MusicBrainz release-group, release, recording, and release-track IDs. A release
group ID groups editions across folders; otherwise Sparrow uses album artist and
album title. Each imported directory gets its own edition ID even if two
directories have the same release ID. Album year defaults to the original year
tag, then the edition year. `display-year GROUP_ID 1972` sets a library display
override without changing either source date; use `auto` to clear it.

On initial import Sparrow looks up tagged release IDs in MusicBrainz, or searches
by album title and artist. It compares candidate tracklists with local disc/track
positions, titles, durations and embedded recording IDs. Ambiguous releases stay
unresolved. Set `SPARROW_ACOUSTID_KEY` to your AcoustID application key to enable
fingerprint matching when tags don't settle the release. The fingerprint and
duration go to AcoustID; audio files stay local. Set `SPARROW_OFFLINE=true` for
tags-only import. `SPARROW_MUSICBRAINZ_URL` supports a self-hosted `/ws/2` service;
`SPARROW_USER_AGENT` can supply MusicBrainz with an operator contact.

The lookup result, including an accepted release snapshot or reason for an
unresolved match, is kept in SQL. Ordinary browsing and rescans do not refresh
it. `identify EDITION_DIRECTORY` explicitly runs identification again, including
after an offline import or provider failure.

Now Playing’s **Show lyrics** uses embedded lyrics or same-name `.lrc` files
first. For tracks without local lyrics, the server sends the title, artist,
album, and duration to LRCLIB, then Karalyr if LRCLIB has no matching result.
Results are cached on the server; the player also caches viewed lyrics and
fetches lyrics for explicit music downloads for offline listening. Set
`SPARROW_LYRICS_ONLINE=false` to disable new external lookups. It defaults to
off when `SPARROW_OFFLINE=true`.

Repeat `import` on the same directory to rescan. Sparrow keeps both a whole-file
SHA-256 and a versioned decoded-audio SHA-256 (sample rate, channel layout, and
signed 32-bit PCM). A tag-only edit or unambiguous rename keeps the track ID;
an audio replacement gets a different ID. Exact matches are scoped to the owned
edition so identical audio on two albums doesn't merge their play histories.
On upgrading a v1 database, rescan once before retagging to establish audio
hashes for existing files. If you move
the **edition directory**, use `relocate EDITION_ID NEW_DIRECTORY`; the old path
must no longer exist. Separate copies can then be distinguished from moves.
Availability reflects the last completed scan. A failed read rolls back the
import. Cover art is saved locally from `cover`, `folder`, or `front` JPEG/PNG files
or from embedded artwork.

## Migrate from Plex

Use a consistent **Plex library database backup**, not the main database copied
away from a live WAL. The importer opens it read-only. Use a stable source name
across successive backups of the same Plex server.

Inspect both sides of the migration before choosing users:

```sh
"$sparrow" plex-accounts /backups/plex-library.db home-plex
```

This reports Plex account IDs and names (when available), music play and owned
playlist counts, local Sparrow profiles (including Authentik-linked profiles),
and any previously saved mappings for that source. Create your local profiles
or link Authentik accounts before importing. Map the **Plex account ID** to
the exact **Sparrow username**, which is the stable local listener identity
even if the Authentik display username differs. No names or email addresses
are matched automatically.

If mount points changed, also map Plex path prefixes to local directories.
Example `mapping.json`:

```json
{
  "source": "home-plex",
  "users": {"1": "alice", "42": "bob"},
  "paths": {"/old/media/Music": "/srv/music"}
}
```

```sh
"$sparrow" plex-import /backups/plex-library.db mapping.json --dry-run
"$sparrow" plex-media  /backups/plex-library.db mapping.json --dry-run
"$sparrow" plex-media  /backups/plex-library.db mapping.json
"$sparrow" plex-import /backups/plex-library.db mapping.json
```

`plex-media` is optional. It imports accessible album directories (including disc
subfolders) and reports missing, scattered, or shared directories for manual
import. It doesn't move files. `plex-import` imports history even if **none of
the music is on disk**. Preview rolls back all imported records and mappings.
Only explicitly mapped Plex accounts are imported; omitted accounts are reported
as unmapped and can be added later. The importer rejects unknown Plex account
IDs, unknown local profile names, and attempts to redirect an already-imported
account to a different listener.

For an intentional migration before accounts have been provisioned, use
`plex-import ... --allow-unprovisioned` (also supported with `--dry-run`).
That reserves the exact specified listener name; a later local account or
explicit `oidc-link` can use it. Already saved reservations remain usable on
retries without that flag. `plex-accounts` displays them as `reserved`.

Each dated or undated Plex play keeps its source ID, original fields, and listener.
Rerunning the import adds new plays only. A link to a local track requires a
matching path and title with no competing match for the Plex GUID. Rerun after
importing the audio to establish links. Original ratings, lifetime counts, and
unclassified settings are preserved separately; year-in-review only counts dated
events. Lifetime track counts use the larger of Plex's aggregate and its
corresponding event count rather than adding both.

Owned track playlists preserve order and repeated entries. Standard playlist
responses expose the playable entries. Editing an imported playlist creates a
live editable version using its linked, available tracks, preserving the original
Plex definition and unmatched entries in the per-user archive. Plex's dynamic
rules aren't executed.
The JSON import report distinguishes newly imported, already imported, unmapped
and unlinked records.

## Web player

Build the sibling `sparrow-player` repository with `./gradlew :composeApp:wasmJsBrowserDistribution`,
then set `SPARROW_PLAYER_DIR` to its `composeApp/build/dist/wasmJs/productionExecutable`
directory before starting Sparrow. The static UI is served at `/player/` on the
same origin as the API. Opening the server root (`/`) in a browser redirects to
`/player/`; requests that do not explicitly accept HTML keep the usual 404.
Point this variable at the built distribution (not a
source tree or database directory). The server remains usable with other clients
when no web distribution is configured.

For an unattended deployment, set `SPARROW_MUSIC_ROOTS` to the mounted music
directory and `SPARROW_SCAN_ON_START=true` to begin scanning asynchronously
when the server starts, even before the first administrator is created.

## Opt-in player diagnostics and MCP

Players discovering `sparrowDiagnostics` v1 can opt in under **Settings →
Support → Automatic diagnostics**. Reports go only to the signed-in Sparrow
host. They contain recent operation-only log lines (up to 120), UTC timing,
app build, platform, connection route, reason, and a random device identifier.
The server associates each report with the authenticated listener. Raw URLs,
credentials, media names, search terms and exception messages are excluded.
Reports wait locally if the host is unreachable; normal playback has priority.
Administrators can read reports at **Settings → Server → Diagnostic reports**.
The host limits reports to 256 recent entries, 14 days from receipt, and
rate-limits new reports per listener. Database backups follow the operator's
backup retention policy.

`mcp/sparrow_mcp.py` is the initial Sparrow Model Context Protocol server.
It is a dependency-free Python 3 stdio adapter, with two read-only tools:

- `list_diagnostic_reports` — page through recent report metadata.
- `get_diagnostic_report` — fetch one report and its timeline by ID.

Run it on the MCP client's machine with `SPARROW_MCP_URL` set to the server
base URL and `SPARROW_MCP_API_KEY` set to a Sparrow administrator API key.
For example, configure the client's stdio server with command `python3` and
argument `/path/to/sparrow-server/mcp/sparrow_mcp.py`, passing those environment
variables through its secret configuration. The key is an administrator
credential; keep it outside source control. Use HTTPS remotely, or an
explicit private-network address such as a Tailscale IP. Credentials are
sent in the form body and are never printed by the adapter. The adapter
exposes only the two report-reading operations; no server mutation tools
or arbitrary database access are available.
Administrators can override these defaults in Settings → Server, including
whether automatic scans fetch online metadata and how many album scans run in
parallel (1–4). The scan report tracks discovery,
indexing, waveform generation and online refresh, with persistent per-item
errors. Incremental scans skip successfully indexed directories with unchanged
file signatures; use **Full verification scan** to recheck file contents.
An inaccessible directory is reported without retiring its existing tracks.
Under Provider settings, administrators can update MusicBrainz and AcoustID
endpoints, the metadata user agent, public sharing URL, AcoustID and Fanart.tv
keys, and server-side jukebox availability. Environment values are defaults;
saved values override them. Provider keys are encrypted using the account
encryption key and are never returned by the settings API.
The Services section also supports relocating stored podcast audio by copying
and verifying downloaded episodes before switching the directory, and
configuring OpenID Connect. Authentication configuration changes require a
local administrator; the discovery document is checked before a new provider
is applied, and the client secret is write-only and encrypted at rest.

Startup deployment wiring (`SPARROW_HOST`, `SPARROW_PORT`, `SPARROW_DB`,
`SPARROW_POSTGRES_URL`, `PGUSER`, `PGPASSWORD`, `SPARROW_AUTH_KEY`, and
`SPARROW_PLAYER_DIR`) still comes from the process environment or container
configuration. It needs a separate validated migration/restart or key rotation
workflow before it can be changed from the running player.

## API

The versioned [OpenAPI 3.1 specification](openapi.yaml) documents all implemented
HTTP endpoints, request parameters, response schemas, security requirements,
error envelopes, and Sparrow extensions. It is also served without authentication
at `http://127.0.0.1:4040/openapi.yaml`. Import it into your API client or OpenAPI
viewer. It includes every method listed in the OpenSubsonic API overview,
standard extensions, and Sparrow-specific endpoints. Video-only methods
document the audio server's not-found behavior.

GET and form POST under `/rest/` support XML (default), `f=json`, `f=jsonp`
with a callback, and the `.view` suffix. `getOpenSubsonicExtensions` is public.
Authenticated calls use `u`, `s`, and `t` (hex MD5 of password + salt), `u` and
`p` for legacy clients, or `apiKey`. Transcode negotiation takes JSON POST.

- Browse via `getArtists`, `getArtist`, `getAlbum`, `getSong`, `getMusicFolders`,
  `getIndexes`, and `getMusicDirectory`. `getAlbumList` and `getAlbumList2` support
  alphabetical, newest, random, year, genre, starred, highest, frequent, and recent
  lists. Each album ID denotes exactly one owned edition. Genre tags are read
  during import; `getGenres`, `getSongsByGenre` and `getRandomSongs` expose them.
- `search3` uses a rebuildable in-memory Lucene index, with independent artist,
  edition and song pagination. The server checks the catalog revision so imports
  performed by a separate CLI process are visible without a restart.
- `stream` supports direct play (`format=raw`) and FFmpeg output (`format=mp3`,
  `opus`, or `flac`; `maxBitRate` in kbps for lossy formats). The `transcodeOffset`
  and `transcoding` extensions provide seeking and client profile negotiation.
  `sparrowDownloadTranscoding` adds `downloadSparrowAudio` (`id`, `format=opus|mp3`,
  `maxBitRate=32..320` in kbps). It requires the download role, applies the
  listener's bitrate cap and supports byte ranges over completed encodes. Encodes
  share a 4 GiB temporary cache. `download` continues to return the original.
  `sparrowManagedDownloads` adds `cacheSparrowAudio` (`id`, `format=raw|opus|mp3`,
  `maxBitRate=32..320`), requiring both stream and download permissions and
  respecting the streaming bitrate cap. All three download endpoints share a
  server-wide bandwidth budget and admission limit. `SPARROW_DOWNLOAD_MAX_KBPS`
  defaults to 2048 aggregate kilobits per second (range 64–1,000,000);
  `SPARROW_DOWNLOAD_MAX_ACTIVE` defaults to 2 simultaneous transfers (range
  1–16). The budget drops to one quarter during playback streams, one eighth
  during interactive requests and one sixteenth after slow foreground requests
  or output backpressure, with a 64 kbps progress floor. Configure the ceiling
  below the host's usable upload bandwidth; the server cannot infer an ISP's
  uplink speed from its Ethernet interface. Completed encodes are reused and
  cache misses run one low-priority encoder at a time. Full capacity returns
  HTTP 429 with `Retry-After`. Administrators can inspect the live budget and
  anonymous aggregate counters with `getSparrowTransferStatus`.
  `hls.m3u8` serves adaptive AAC audio HLS and `download` serves original audio
  to authorized listeners. `getCoverArt`
  serves stored covers and optional thumbnails. `scrobble` stores timestamped submissions;
  `submission=false` does not count as a listen. Retries with the same listener,
  track, and timestamp count once. For offline scrobbles, submit the original
  `time` in Unix milliseconds.
- **`sparrowEditions` v1:** `getSparrowAlbumGroups?artistId=…` lists album groups.
  `getSparrowAlbumGroup?id=…` returns edition summaries and the resolved
  edition's ordered tracklist in `albumGroup.album`. Use `getAlbum` to view any
  other edition and `setSparrowPreferredEdition?id=GROUP_ID&editionId=EDITION_ID`
  to make it the authenticated listener's default. Without an available preferred
  edition, resolution picks the earliest imported edition with available tracks.
- `getSparrowRecognition?id=EDITION_ID` exposes the saved provider evidence.
- **`sparrowMetadata` v1:** Album results include known release-group types, original
  release dates, and actual artist portrait IDs. Scan `artist.jpg`, `artist.jpeg`
  or `artist.png` in an edition folder or a matching artist ancestor folder.
  Unknown release types are left unclassified. Rescan existing libraries to
  import these fields and source audio resolution.
  Administrators can use `getSparrowMetadata` and `setSparrowMetadata` to inspect
  detected values, patch scoped overrides (`artist`, `release`, `edition`,
  `track`), upload a portrait, or revert individual fields. Overrides are
  separate from detected tags and recognition results and are included in backups.
  Catalog edits never write files. File write-back is disabled by default;
  `setSparrowMetadataSettings` can enable explicit single-track FLAC and MP3
  tag writes through `getSparrowTagPreview` and `writeSparrowTags`. The server
   validates the preview, verifies unchanged audio, and atomically replaces the
   individual file. Artist, release and edition edits remain catalog-only.
 - **`sparrowMetadataEditor` v1:** The player exposes **Edit album**, **Change cover**,
   and **Fix match** on the item you're viewing. `setSparrowMetadataBatch` saves
   several catalog edits together, and `uploadSparrowArtwork` stores JPEG, PNG
   or GIF images for albums and artists. MusicBrainz match search and preview
   do not change the catalog. Applying or removing a match preserves local IDs,
   manual edits, and music files, and takes precedence over automatic matching.
  - **`sparrowOnlineArtwork` v1:** Online scans enrich missing release types from
   MusicBrainz release-group IDs, or unique artist/title matches. Missing edition
   artwork uses the Cover Art Archive (exact release first, then other releases
   in its group), other local editions, or a corroborated digital tracklist match.
   Artist images use linked Wikimedia/Wikidata, fanart.tv (optional
   `SPARROW_FANART_KEY`), Spotify and Deezer artist sources. Images and their
   source references are stored in the catalog; local art and manual choices take
   precedence. `refreshSparrowMetadata` (POST, admin) starts a background refresh;
   optional `scope=artist|edition` and `id` retrieve artwork alternatives for one
   item. Check `getScanStatus` for completion and `getSparrowMetadata` for options.
   Use `artworkOption` or `revertArtwork=true` in `setSparrowMetadata` to select
   or reset a cached choice. `SPARROW_OFFLINE=true` prevents automatic enrichment;
   explicit refreshes and the CLI `enrich [artist|edition ID]` request online data.
 - **`sparrowArtistMerge` v1:** Administrators can group artist identities under
   a primary artist (`setSparrowArtistMerge`, POST with `id` and `mergeId`), or
   separate a previously merged identity (`id` and `separateId`). The catalog
   presents one artist and discography; original artist IDs, MusicBrainz matches,
   release groups, tracks and listening history are unchanged. The old artist
   ID and artist names still resolve in browsing and search. Retrieve merged
   identities using `getSparrowArtistMerge?id=PRIMARY_ID`.
- **`sparrowStatistics` v1:** `getSparrowYearInReview?year=2024` returns album,
  artist and track counts in the authenticated listener's UTC year;
  `getSparrowListeningStats` includes undated lifetime counts.
 - **`sparrowListeningCharts` v1:** `getSparrowListeningChart` ranks artists,
   release groups, or tracks for the authenticated listener. All time uses the
   greater of Plex's event counts and lifetime counters for each source GUID,
   plus Sparrow plays; dated periods use dated events only. `releaseFrom` and
   `releaseTo` filter by original release year. Unmatched history remains visible.
   `getSparrowListeningActivity` returns imported Plex track-type activity
   buckets; timespan resolutions can overlap and must not be summed together.
 - **`sparrowPlexImport` v1:** The administrator import wizard stages a
   read-only server-side snapshot, inventories all tables, selects music
   libraries, maps accounts and paths, previews a rollback-only import, and
   commits explicitly. The complete source database is preserved in backup-safe
   chunks with its SHA-256, including tables not yet interpreted by Sparrow.
   `plex-export-snapshot CHECKSUM NEW_FILE` reconstructs and verifies the file.
   Plex external artwork, analysis bundles, audio and companion databases are
   not contained in the snapshot. The import reads play events, lifetime
   counters, ratings, skip and resume settings, music identities, playlists,
   and track-type activity summaries. Unmatched and ambiguous links are
   reported. If paths differ, a unique artist/album/title/track-number/duration
   match can link the recording. SSH or filesystem access is only required to
   place the snapshot on the server; the subsequent workflow is graphical.
 - **`sparrowWaveforms` v1:** waveform metadata is generated during scan and
   backfilled on startup, persisted by decoded audio hash and analysis version,
   and supplied inline in track responses. `getSparrowWaveform` reads the
   stored result; it never launches a decoder.
- **`sparrowExperience` v1:** `getSparrowLibraryOverview` reports available
  catalog counts, `getSparrowRecentPlays` merges dated local and Plex plays for
  the authenticated listener, and `getSparrowWaveform?id=TRACK_ID` returns
  96 normalized audio amplitude peaks, a 512-point relative RMS loudness
  envelope, and known sample rate and bit depth.
- `createPlaylist`, `updatePlaylist`, `deletePlaylist`, `getPlaylists`, and
  `getPlaylist` support writable private/public playlists. `star`, `unstar`,
  `getStarred`, `getStarred2`, and `setRating` share one per-listener rating:
  four and five stars are favourites, including linked Plex ratings. `star`
  sets five stars if the item is not already a favourite, and `unstar` clears
  a favourite's rating. Legacy standalone stars count as five stars when no
  explicit rating exists. `getSong` includes listener-specific play counts and
  scales linked Plex ratings to Subsonic's five-point scale.
  `getSparrowPlexArchive?type=history|settings|playlists|entries`
  exposes the original per-user records with `size` and `offset`.
- **`sonicSimilarity` v1:** `getSonicSimilarTracks` and `findSonicPath` use local
  frequency-band energy and loudness measurements produced during import.
  `getSparrowGuestDJ?id=TRACK_ID` chooses the next **whole album** by comparing
  its opener with the seed, respecting the listener's edition preference and
  returning a concrete ordered tracklist.
- `savePlayQueue` / `getPlayQueue` and `indexBasedQueue` preserve ordered track IDs
  and duplicate entries. Bookmark methods preserve track positions. `reportPlayback`
  and `getNowPlaying` expose playback timelines; `ignoreScrobble=true` is intended
  for clients that submit their own history.
- `getLyrics` and `songLyrics` v1/v2 expose embedded lyrics and `.lrc` sidecars
  (rescan to import them), including Enhanced LRC word timestamps and UTF-8 cue
  offsets. Use `<trackname>.<language>.lrc`,
  `<trackname>.<language>.translation.lrc` or
  `<trackname>.<language>.pronunciation.lrc` for additional layers. Unknown
  lyric end times and vocal-agent attribution are omitted.
- `getScanStatus` and administrator-only `startScan` rescan registered editions
  asynchronously. **`sparrowManagement` v1** lets administrators read discovery
  roots with `getSparrowLibrarySettings` and replace them with a form POST to
  `setSparrowLibrarySettings` (repeated `root` parameters). These paths are on
  the server, and are included in database backups. If `SPARROW_MUSIC_ROOTS`
  is set, its colon-separated list takes precedence and is read-only through
  the API. Removing a root does not remove previously registered editions or
  listening history. Missing/unmounted roots are not interpreted as deliberate
  deletion.
- **`sparrowPlayerSettings` v1:** `getSparrowSource` returns a persistent server
  identifier and advertised local/remote endpoints. Administrators can replace
  the advertised URLs using `setSparrowSource` (form POST); players can check
  `getSparrowServerIdentity` before authenticating through another endpoint.
  `getSparrowPlayerPreferences` returns server defaults overlaid with the
  listener's explicit preferences. `setSparrowPlayerPreferences` patches
  repeated `preference=name=value` form values. Administrators can target
  another `username` or `defaults=true`. These settings are included in the
  database backup; device-specific download choices and files remain local.
- User management, radio stations, chat, and public audio shares use the
  standard endpoints. Share URLs return M3U playlists and scoped audio streams;
  set `SPARROW_PUBLIC_URL` when using a reverse proxy.
- For server-local playback, enable `SPARROW_JUKEBOX=true`, install `ffplay`,
  configure the server's audio device, and grant the jukebox role.

RSS podcasts support subscriptions, refresh, episode downloads, playback and
retained listening history. `SPARROW_PODCAST_DIR` sets the episode cache location
(default `podcasts` alongside the account key). Back up downloaded audio
separately if you want to retain files whose enclosure URLs may disappear.
The library is audio-only: video listings are empty, and video info/captions
return not-found. The server advertises supported extension versions through
`getOpenSubsonicExtensions`.

### Search

Use `search3` for independent artist, album, and track results. It searches
artist names, album titles, album artists, edition labels, track titles, and
track artists. Lucene tokenizes the query case-insensitively; every query token
must match a prefix in the same indexed document. Search results are ordered
by relevance within their category.

For example, request the first ten matching editions of *666*, without artist
or track results:

```text
GET /rest/search3.view?query=Aphrodite%20666&artistCount=0&albumCount=10&albumOffset=0&songCount=0&f=json
```

Include the usual `u`, `s`, and `t` authentication parameters. To request the
next page set `albumOffset=10`. Each category has its own count (default 20,
maximum 500) and offset (default 0). The response contains `searchResult3.artist`,
`searchResult3.album`, and `searchResult3.song` arrays. A blank query lists
all indexed items with the same pagination. Album results refer to concrete
editions, while `getSparrowAlbumGroups` provides the grouped artist discography.
Legacy `search2` uses the same index; `search` supports older artist, album,
title and any substring filters. Modern search does not implement typo tolerance
or a separate album-group search endpoint.

## PostgreSQL

SQLite is the default. To use PostgreSQL, point every server/CLI invocation at
the same dedicated database. The user needs schema creation privileges on first
run. Example:

```sh
export SPARROW_POSTGRES_URL='jdbc:postgresql://localhost:5432/sparrow'
export PGUSER=sparrow
export PGPASSWORD='replace-with-your-password'
"$sparrow" serve
```

## Database backups

```sh
"$sparrow" backup /backups/sparrow-2026-12-07.sqlite
"$sparrow" verify /backups/sparrow-2026-12-07.sqlite
"$sparrow" restore /backups/sparrow-2026-12-07.sqlite /recovery/sparrow.sqlite
```

Backup takes a consistent SQLite snapshot while the server is running. Backup
and restore verify the database format, integrity, and foreign keys. Destination
directories must exist; existing destination files are refused. To serve a
restored database, set `SPARROW_DB` to the new file. PostgreSQL `backup` takes a
repeatable-read snapshot into the same portable SQLite format. With PostgreSQL
configured, `restore BACKUP` imports it transactionally into an **empty** Sparrow
database. `restore BACKUP NEW_FILE` always produces a standalone SQLite file.
Snapshots include covers, recognition results, analyses, Plex archives,
preferences, accounts (encrypted), and listening history. Back up the music and
account encryption key separately. Generated HLS audio and transcode decisions
are temporary and are not part of the database backup.

## License

Sparrow Server is licensed under the [GNU Affero General Public License, version 3 only](LICENSE) (`AGPL-3.0-only`).
