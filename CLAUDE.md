# dj: AI music suggestions for Lyrion Music Server

When a player's queue is about to run out, LMS's "Don't Stop The Music" (DSTM) asks our
plugin for more tracks; the plugin asks the Java suggestion service, which picks tracks
from the LMS library. Later: acoustic similarity, listening history, LLM reranking,
natural-language requests and explanations.

## Household systems map

dj is one of the household's systems. Who owns which fact, how the systems
talk, and what dj must never do: the Household systems map,
https://claude.ai/artifact/EjP2MSvovHUynzgsPJhGEp. Read it before changing what
this repo does; when its job changes, the map changes in the same step.

## Environment (host "media", 192.168.3.118)

- LMS 9.1.1 runs in Docker (`lmscommunity/lyrionmusicserver`, container `lms`),
  compose file `/home/lms/docker-compose.yml`, **`network_mode: host`**.
  HTTP/JSON-RPC on `:9000`, CLI `:9090`. Not ours: never edit `/home/lms` without asking.
- Host ↔ container paths: `/home/lms/config` → `/config`, `/home/lms/music` → `/music`.
- Third-party plugins live in `/home/lms/config/cache/InstalledPlugins/Plugins/`
  (owned by uid 499, the container user; writing there needs sudo).
- Players (all squeezelite): Kino `85:12:72:08:18:41` (this host),
  Kjøkken `b8:27:eb:d5:88:ba`, Geir PC `b0:3c:dc:72:f2:72`, Loftstue `88:a2:9e:c6:16:cf`.
- **The library has no local files** (as of 2026-10-12): ~745 `spotify:track:` and ~306
  `tidal://` library imports; the only genres are "Spotify" and "TIDAL". Consequences:
  bliss-analyser can't analyse them, genre metadata is useless, and the audio itself always
  needs the internet. "Playback must never depend on the internet" therefore means: the
  *suggestion path* must never depend on a cloud service.
- Host has JDK 21 + Maven 3.8 (apt) and `gh`. User `geir` is in the `docker` group (run
  docker as `sg docker -c ...` in shells that predate the group change). No passwordless sudo.
- Repo: https://github.com/geir-eilertsen/dj (public; never commit secrets).

## Architecture

### LMS plugin (`/plugin`, Perl, `Plugins::DJ`)
- Thin. Registers a DSTM handler `PLUGIN_DJ_DSTM` in `postinitPlugin` (same pattern as
  CDrummond's lms-blissmixer, which is the reference for structure/conventions).
- Handler signature (verified in `Slim/Plugin/DontStopTheMusic/Plugin.pm`, branch public/9.1):
  `registerHandler($id, sub { my ($client, $cb) = @_; ... })`, then `$cb->($client, \@urls)`.
- **The callback must be called exactly once on every path.** DSTM sets
  `pluginData(active => 1)` before calling us and only clears it in the callback; never
  calling back wedges DSTM for that player until LMS restarts. On error/timeout call
  `$cb->($client, [])`. DSTM then falls back to RandomPlay (if enabled).
- Async only: `Slim::Networking::SimpleAsyncHTTP->new($ok, $err, { timeout => N })`. Never block.
- DSTM de-dupes returned URLs against the queue itself.
- Prefs namespace `plugin.dj`: `service_url`, `timeout`.
- Distribution: LMS repository file `repo.xml` (raw GitHub URL), zip on GitHub release
  `plugin-v<version>`; `tools/release-plugin.sh` builds both (install.xml at the zip's top,
  SHA-1 checked by LMS). Bump `install.xml` `<version>` per release. The service image is
  `geireilertsen/dj` on Docker Hub (amd64 + arm64), pushed by GitHub Actions
  (`.github/workflows/image.yml`) on every push to main touching `service/`: tags `latest`,
  the pom.xml version, `sha-<commit>`; secrets `DOCKERHUB_USERNAME`, `DOCKERHUB_TOKEN`.
  Bump the pom version per release. By hand: `docker buildx --builder dj-builder ... --push service`.

### Suggestion service (`/service`, Java 21, Maven, plain Java, no framework)
Hexagonal: `dj.domain` has no framework dependencies (JDK only); adapters live in `dj.adapter.*`;
wiring in `dj.App` (manual constructor injection; no DI container).

Ports (`dj.domain.port`):
- `LibraryPort.allTracks()`: every track with year and play count, from LMS JSON-RPC
  `/jsonrpc.js` (never LMS's SQLite files). Adapter `LmsLibrary` caches a snapshot (TTL).
  `titles` has no random sort; tag `O` = play count. LMS exposes no last-played time.
- `PlaybackContextPort`: player name, playing or not, and the whole queue *as LMS reports it*
  (tracks played straight from TIDAL/Spotify have negative ids but real artist/title).
  Adapter `LmsPlaybackContext` (`status`, own 2 s client: it's on the mix path).
- `ArtistProfileStore` / `ArtistInfoSource`: artist tags + similar artists. Adapters
  `SqliteArtistProfileStore` (`dj.db` schema v2, mirrored in memory) and `ListenBrainzArtistInfo`, no key:
  MusicBrainz search `artist:"name"` (exact name or alias; namesakes: best score, then most tag
  votes) gives the MBID and tags (votes / most votes), ListenBrainz labs `similar-artists`
  (session-based algorithm, score / best) the similar artists; MBIDs cached by name, similar
  artists' too. MusicBrainz 1.1 s spacing, ListenBrainz 350 ms; 503/429 retried twice.
  Schema v2 set every Last.fm profile's `fetched_at` to 0: kept, refreshed as looked up.
- `TopTracksSource`: ListenBrainz `popularity/top-recordings-for-artist/<mbid>` (same adapter).
- **Last.fm is gone** (2026-12-04): since 2026-12-01 its API needs a paid Pro subscription
  (error 33 "Pro Required") for every read method.
- `CatalogPort`: song → playable streaming track. Adapter `LmsTidalCatalog` searches through
  LMS's TIDAL plugin (OPML: Search → query → Songs, `menu:1` gives "Title\nArtist"); needs a
  player id (any connected one); exact artist + `SongTitles` match, so covers/karaoke fail.
- `DiscoveryStore`: discovered tracks (TrackId = URL) + artists played from streaming.
  Adapter `SqliteDiscoveryStore` (`discovery.db`, in memory).
- `PlayHistory` / `FeedbackStore`: DJ's own listening log, suggestions and skips.
  Adapter `SqlitePlayHistory` (`history.db`, schema v3).
- `MoodStore`: per-player moods (every set is a row; clear stamps `cleared_at`; forget stamps
  `forgotten_at` on every row with that text, case-insensitive in Java, which hides it from recent
  moods only: a mood that's on stays on, setting it again brings it back).
  Adapter `SqliteMoodStore` (`mood.db`, schema v2).
- `MoodInterpreter`: request text → `Mood.Style(tags, artists, fromYear, toYear)`, choosing
  tags from the 150 most common among artists' top 8 MusicBrainz tags. Adapter
  `ClaudeMoodInterpreter` (same settings as `ClaudeLlm`); `NoMoodInterpreter` without a key.
  Domain fallback `MoodKeywords` (known tags, library artists ≥4 chars, decades incl. "80-tallet").
- `PlayerActivityPort`: what each player plays now, queue position, queue slices.
  Adapter `LmsPlayerActivity`.
- `PhotoReader`: photos of the moment + local time → `PhotoReading(mood, why)`. Adapter `ClaudePhotoReader`
  (same model and settings as `ClaudeLlm`, 20 s timeout; scene over faces, never guess age/identity/health;
  mood ≤10 words, one direction, in `DJ_LLM_LANGUAGE`; photos never stored or logged). `NoPhotoReader`
  without a key. Domain `PhotoMoods` (1-4 photos) sets the reading's text via `MoodService.set`.
- `ConcertSource`: upcoming concerts from one provider, which describes itself (`ConcertProvider`: id, name,
  coverage, `onByDefault`; regional ones are off by default so nobody crawls a site of no use to them).
  Adding a provider = an adapter + one line in `App` (priority order). Adapter `TicketmasterConcerts` (Discovery API: `attractions.json`
  exact-name match, most upcoming events wins; then `events.json?attractionId=`, music only; skips
  cancelled, dateless and duplicate date+venue listings; 250 ms spacing; key never in messages).
  Adapter `MadnessLiveConcerts` (madnesslive.es, Spanish promoter, no API): crawls the PrestaShop
  listing `/es/12-entradas` (+ `rel=next`) and each show page, 1 req/s, once per max age; title
  "A + B + C (City)" = bill (artist matches anywhere on it), "Banda" feature = headliner, first line
  of the short description = Spanish date, second = venue; "CANCELADO:" skipped; no times (door times,
  mistyped). Failed crawl keeps the last catalogue, retries after 10 min. Off by default.
  Adapter `FolkenConcerts` (folken.no, Stavanger club, tickets via Linticket, ~not on Ticketmaster): one
  request, the front page's programme (`<li class="list-item" data-type='Konsert'>`: title, "6 November"
  or "5 February 2027" (no year = this year unless over a month ago), time, show link); title = bill
  ("A (S) + support: B", "Series #4: Act", " - UTSOLGT!" / "UTSOLGT!" stripped; acts also matched without
  brackets, so "KARPE (DIEM) ..." is Karpe); "AVLYST"/"cancelled" skipped. Off by default. Linticket's
  robots.txt blocks AI crawlers: don't scrape it. Crawlers share `dj.adapter.web` (`PoliteHttp`: pacing +
  user agent; `Crawled`: once per max age, keep last on failure, retry after 10 min; `Html.text`).
  `ConcertProviders` (domain): every provider in priority order (Ticketmaster first), unavailable ones
  listed with a reason (no key), and the listener's ticks (`ConcertProviderChoices`; an unavailable
  provider keeps its choice).
- `ConcertStore`: latest lookup per artist **and provider** (empty ones too). Adapter `SqliteConcertStore`
  (`concerts.db`, schema v3, in memory; also implements `ConcertProviderChoices`).
- `SimilarityPort`: acoustic neighbours. Stub (`NoSimilarity`); Bliss can't analyse streams.
- `LlmPort`: picks and orders candidates given a `MixBrief` (context, fresh, mood), returning
  `Pick(id, reason)`. Adapter `ClaudeLlm`
  (Anthropic Java SDK, `claude-haiku-5-5`, effort low, **thinking disabled** - measured: thinking
  on = 3.3-5.6 s, off = 2.1-2.8 s, same quality; JSON-schema output `{"picks":[{id,reason}]}`;
  no SDK retries; refusal/max_tokens/errors throw -> fallback; `warmUp()` lists models at start).
  Prompt: weekday + time, last 8 queued tracks with tags, candidate lines
  `id | artist | title | album | year | tags | library/new`. `NoLlm` when no key.

Name matching: `ArtistNames.key()` (case, accents, punctuation, "the", "&"),
`ArtistNames.groupKey()` (side projects/line-ups, "feat.": variety rules only),
`SongTitles.key()` (strips remaster/live/mix/demo/version/EP/feat. tags, keeps "(Pt.1)").

Core flow (`MixService`, settings in `MixSettings`):
0. Mood: `MoodService.current` (set via `/mood`, lasts 4 h, Start DJ clears it; a non-fresh
   mix ends it when most of the last 5 queued tracks weren't DJ suggestions since it was set).
1. Context from LMS. A **fresh** start (`fresh=1`, or a stopped player) with a mood has no
   seeds: the mood alone leads. Seeds: if fresh without a mood (Start DJ from scratch),
   `TimeOfDaySeeds` (5 songs this player played ±90 min of now, same weekday/weekend type,
   last 8 weeks, 14-day half-life; DJ's own suggestions weigh 0.2, one seed per artist); else request seeds (library or queue ids), else the last
   5 queued tracks. Unknown seed and mood artists are looked up on demand (`ArtistEnricher.ensure`,
   max `DJ_SEED_LOOKUP_MS`); streamed artists trigger background `Discoverer.discoverAround`.
2. `CandidateScorer` ranks the library and, separately, discovered tracks (relevance floor
   `DISCOVERY_MIN_RELEVANCE` 0.25): similar artist + tag cosine + play count + year + jitter;
   excludes queued songs and other versions of them, one version per song; recent artists
   ×0.3 (not artists the mood names); mood: its artists and tags are 75% of the artist score
   (`ScoringWeights.mood`; 100% with no seeds, where the listener's taste then multiplies an artist's
   mood score by up to ×2 (`ScoringWeights.taste`): `ListenerTaste` = top 10 artists played on the
   player in 90 days (30-day half-life, DJ's own suggestions weigh 0.2), or the library's play counts with <3 artists; the LLM is
   told them too), seed-year closeness scaled down to match,
   tracks outside the mood's years ×0.4; Christmas songs (`ChristmasSongs`: title/album words in
   EN/NO/DA/SV/DE/ES, "jul…" spelled out to spare July/Julie/Julia/Jules) are dropped unless in
   season (first Sunday of Advent to 6 Jan, player's local date), the mood asks for them, or a
   seed is one; skip penalties (song ×0.4, artist ×0.85 per skip, 60-day half-life); recent
   plays on the player (`RecentPlays`, 14 days: song ×0.2 per play, 72 h half-life; artist ×0.5 per
   play, 6 h half-life; not artists the mood names), so DJ's own picks don't keep coming back; artist
   spreading. Library and discovered lists are interleaved (`DJ_DISCOVERY_SHARE` 0.4 →
   L L D L D).
3. LLM picks by ID only under a timeout; `TrackSelection` discards unknown IDs, dedupes, caps
   at one track per artist group per 5, tops up from candidate order. Reasons are kept only
   for picked tracks.
4. Suggestions (with reasons) are recorded per player for skip detection and `/why`.

Background jobs (`App`): `HistoryRecorder.poll` every 10 s (logs plays after 30 s; a
suggested track left with >15 s to go or jumped over = skip). Every 24 h: `ArtistEnricher`
then `Discoverer.discoverAll` (top 5 songs not in the library per library/listened artist,
top 3 for each one's 3 closest similar artists not in the library; skips namesakes whose
online top 20 contains none of ≥2 library songs; aborts after 5 failures in a row).

Concerts (`ConcertFinder`, off the mix path): asks each enabled provider separately and merges on read
(one show per date+city, the first provider's listing), so unticking hides a provider's shows at once and
ticking one asks only that one; a failing provider falls back to its last lookup. Stores every country, shows only `DJ_CONCERT_COUNTRIES`
(default `europe` = `ConcertFinder.EUROPE`; ISO codes, `europe`, or `all`), filtered on read so a change
needs no lookups, and dates from today (listener's zone); "X feat. Y" is looked up as X. `forArtist` uses a lookup up to
`DJ_CONCERT_MAX_AGE_HOURS` old, else asks (falls back to the stale one on failure). `scanAll` (2 min after
start, every max age, and right after the ticks change) refreshes library artists by play count, then
listened artists, per provider where older than half the max age; a provider failing 5 times in a row
is skipped for the rest of that scan (`gaveUp`). Plugin: track info folder "Upcoming concerts (N)"
(cache only; a miss starts a lookup), Material pop-up on `newsong` merged with the reason (next 3,
once per artist per player per 12 h), DJ menu "Upcoming concerts" (fixed item 4). Plugin caches
concerts 12 h in the `dj` cache (`concerts:<generation>:<lc artist>`; failures 10 min); settings page
"Concert sources" ticks come from and go to `/concerts/providers` (async `Settings::handler`), and a save
bumps the `concert_generation` pref so cached concerts are forgotten.

HTTP API (`dj.adapter.http`): `GET /mix?player=<mac>&seed=<id,id,..>&count=<n>&fresh=1` →
`{"source","tracks":[{"id","url","title","artist","album","reason"?}]}`;
`GET /why?player=&url=` (404 if DJ gave no reason); `GET /mood?player=` →
`{"current","recent"}`; `POST /mood` (`player`, `text`; query or form) → the understood mood;
`POST /mood/clear?player=`; `POST /mood/forget` (`player`, `text`) → `{"recent"}`;
`POST /mood/photo` (JSON `{player, photos:[data URLs]}`, ≤5 MB each) → `{"mood","why"}` (503 without a key); `GET /concerts?artist=` → `{"artist","concerts":[{date,time?,title,venue,city,country,url?}]}`
(504 after `DJ_CONCERT_LOOKUP_MS`); `GET /concerts` → `{"artists":[{artist,concerts}]}`;
`GET /concerts/providers` → `{"providers":[{id,name,coverage,enabled,unavailable?}]}`;
`POST /concerts/providers` (`enabled=id,id`, may be empty) → the same; `GET /health`; `GET /status`.

Config via env vars: `LMS_URL` (`http://localhost:9000`), `DJ_PORT` (9010),
`DJ_CANDIDATES` (50), `DJ_LLM_TIMEOUT_MS` (3000), `DJ_LIBRARY_TTL_MINUTES` (15),
`DJ_DATA_DIR` (`data`; `/data` in Docker, volume `dj-data`), `DJ_ENRICH_INTERVAL_HOURS` (24), `DJ_ARTIST_MAX_AGE_DAYS` (30),
`DJ_SEED_LOOKUP_MS` (1500), `DJ_DISCOVERY_SHARE` (0.4; 0 disables discovery),
`TICKETMASTER_API_KEY` (`.env`), `DJ_CONCERT_COUNTRIES` (`europe`), `DJ_CONCERT_LOOKUP_MS` (4000), `DJ_CONCERT_MAX_AGE_HOURS` (24),
`ANTHROPIC_API_KEY` (`.env`; must be a **workspace-scoped** key, an unscoped one gets 400),
`DJ_LLM_MODEL` (`claude-haiku-5-5`), `DJ_LLM_LANGUAGE` (English), `DJ_LLM_TIMEOUT_MS` (5000).
Plugin timeout default 10 s (prefs migration 1 raised saved 5 s values).

Runs in Docker next to LMS with `network_mode: host` (plugin → `http://localhost:9010`,
service → `http://localhost:9000`).

## Conventions
- Per-language idioms; no global style. Perl: LMS plugin style (tabs, `use strict`,
  `Slim::Utils::Log` category `plugin.dj`, strings in `strings.txt` with TAB-indented lines).
  Java: standard Java conventions, 4-space indent, records for value types, JUnit 5.
- Domain code must not import adapter packages or third-party libraries.
- Tests: `cd service && mvn test`. Domain tests use hand-written fakes, not mocks.
- Small, focused git commits.
- The plugin is meant for the community (LMS's plugin list): no personal paths, players or
  regions in user-facing text; the repository listing (category `playlists`, description) lives
  in `tools/release-plugin.sh`. Inclusion in LMS's list: PR adding our `repo.xml` URL to
  `include.json` in LMS-Community/lms-plugin-repository, after a forums.lyrion.org thread and
  some user testing (their policy).
- Ask before installing system packages or touching the running LMS (restarts, copying the
  plugin, changing player prefs).

## Roadmap
- **Done:** step 1 skeleton; step 2 Last.fm similarity + history scoring; Start DJ button +
  icon (`tools/Icon.java`); artist spreading/cap; song-version dedupe; following streamed
  music; TIDAL discovery (~40%); per-player time-of-day starts; skip penalties; Christmas filter;
  concerts in Europe (Ticketmaster, Madness Live!, Folken; sources ticked in the plugin settings);
  forgetting recent moods.
- **Next ideas:** a "why this track?" endpoint showing score parts.
- **Not possible (2026-10-14): Bandsintown.** Its API keys are per artist only (refused for us by
  email); the site is behind a Cloudflare bot wall; its widget's `js_app_id` isn't ours to use.
- **Dropped (user's decision, 2026-10-13): Spotify as a fallback catalogue.** Spotty has no
  search command; its menu search (`spotty items`, untyped) saves every query in the user's
  Spotify search history (`spotify_recent_search`, max 50; only typed searches skip it, and
  those are reachable only through an untyped one). The alternative needs the user's own
  Spotify developer app. Discovery stays TIDAL-only.
- **Step 3 (done):** Claude Haiku picks/orders with reasons; "Why this track?" in the DJ menu.
  Local Ollama was dropped: the server has 3 GB RAM and no GPU. An `OllamaLlm` for a LAN
  machine could still implement `LlmPort`. Reasons also show in track info and as a
  Material Skin pop-up on `newsong` (plugin caches them 30 days). Idea: let skips and
  reasons feed back into the prompt.
- **Step 4 (done):** moods. DJ menu: "Play a mood…" (OPML `search` item, `cachesearch 0`),
  recent moods (passthrough text), "Clear mood". Setting one starts a fresh mix of 10.
  Each recent mood opens "Play" / "Forget" (static `items`; Forget goes back to the DJ menu with `nextWindow => 'parent'`: Material counts the result as a window, so `grandparent` lands on home).
  "Mood from photos…" (fixed item 5) is a `weblink` to the plugin's page `plugins/DJ/photo.html` (Material
  opens it in a dialog): the page scales photos to 1568 px JPEG in the browser and posts them to the raw
  handler `plugins/DJ/photomood`, which forwards to `/mood/photo` (45 s) and starts a fresh mix of 10.
  Webcam (`getUserMedia`) only on https/localhost; on plain http the page offers file input only.
  The camera is a full-screen viewfinder in the page, modelled on geir-eilertsen/rack's `camera.js` (a file
  input's camera app may get the page killed on Android): back camera first, camera list + switch, 1x/2x/4x
  zoom and light only where the track reports them, frames off the stream, a refusal remembered for a day.
  Templates must be ASCII only: LMS encodes a template's UTF-8 a second time (strings.txt text is fine).
  LMS re-reads a changed template at most hourly (`STAT_TTL` 3600) unless restarted.
  Ideas: discover around mood artists not in the library; per-mood skip learning.
- Local audio + bliss-analyser would make `SimilarityPort` real.

## Gotchas
- Browsers block cameras (`getUserMedia`) on plain-http pages, and LMS is http: webcam capture on the
  photo page needs LMS behind https (or Chrome's insecure-origin flag). Phones get their camera via the
  file input regardless.
- Restarting LMS while discovery runs makes TIDAL searches fail; the run aborts after 5 and
  retries those artists 10 min later / next run. Prefer restarting LMS when discovery is idle
  (`/status` → `lastDiscovery` set).
- The user plays a lot straight from TIDAL (not the library): never assume seeds are library
  tracks.
- Same-named artists (TNT: Norwegian rock, Italian hardstyle, Hungarian pop) can be mixed up;
  see the namesake pick in `ListenBrainzArtistInfo` and the namesake guard in `Discoverer`.
- MusicBrainz answers 503 "busy" above about one request a second, also for curl by hand.
- Testing with `player=test` logs "Could not read status for test": LMS drops the connection
  for unknown players. Harmless; real players are fine.
- Time-of-day history is per player by the user's choice (not household-wide).
- The user's UI is Material Skin (also used on their phone). Its section is "Apps", not
  "My Apps" (classic UI). Home screen items are per device.
- `!` commands in Claude Code can't prompt for a sudo password; long commands pasted into a
  terminal can wrap and break. Prefer short commands or scripts.
- The DJ menu is rebuilt by LMS for every step and items are found by position: keep fixed
  items first, mood-dependent ones after. Pinned recent moods follow the position, not the text.
- When LMS's own random mix is active on a player (`randomplay: 1` in `status`), DSTM does
  not call any mixer. Clear the queue to return to DJ.
