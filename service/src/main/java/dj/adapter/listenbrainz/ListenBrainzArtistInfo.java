package dj.adapter.listenbrainz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dj.domain.model.ArtistNames;
import dj.domain.model.ArtistProfile;
import dj.domain.port.ArtistInfoSource;
import dj.domain.port.TopTracksSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Artist tags, similar artists and top tracks from open data, no key needed: MusicBrainz finds
 * the artist and its style tags, ListenBrainz knows which artists are listened to together and
 * which recordings are played most.
 *
 * <p>Artists are found by exact name (or alias); of several namesakes the best search match wins.
 * Found artists and every similar artist are remembered by name, so top tracks and similar
 * artists' lookups don't search again. MusicBrainz allows about one request a second and
 * ListenBrainz about three, so requests to each are spaced; a "busy" answer is retried.
 */
public class ListenBrainzArtistInfo implements ArtistInfoSource, TopTracksSource {

    public static final URI MUSICBRAINZ = URI.create("https://musicbrainz.org/ws/2/");
    public static final URI LISTENBRAINZ = URI.create("https://api.listenbrainz.org/1/");
    public static final URI LISTENBRAINZ_LABS = URI.create("https://labs.api.listenbrainz.org/");
    /** ListenBrainz's own choice for its similar-artist radio. */
    static final String SIMILARITY_ALGORITHM =
            "session_based_days_7500_session_300_contribution_5_threshold_10_limit_100_filter_True_skip_30";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String USER_AGENT = "dj/0.1 (+https://github.com/geir-eilertsen/dj)";
    private static final int SEARCH_RESULTS = 10;
    private static final int MAX_TAGS = 20;
    private static final int MAX_ATTEMPTS = 3;
    /** Tags that say something about listeners or services, not music. */
    private static final Set<String> IGNORED_TAGS = Set.of(
            "seen live", "favorites", "favourites", "favorite", "favourite", "albums i own",
            "spotify", "spotify boycott", "tidal");

    private final HttpClient http;
    private final URI musicBrainz;
    private final URI listenBrainz;
    private final URI labs;
    private final Pace musicBrainzPace;
    private final Pace listenBrainzPace;
    private final Duration retryAfter;
    private final Clock clock;
    /** MusicBrainz ids by artist name key. */
    private final Map<String, String> ids = new ConcurrentHashMap<>();

    public ListenBrainzArtistInfo() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
                MUSICBRAINZ, LISTENBRAINZ, LISTENBRAINZ_LABS,
                Duration.ofMillis(1100), Duration.ofMillis(350), Duration.ofSeconds(5), Clock.systemUTC());
    }

    ListenBrainzArtistInfo(HttpClient http, URI musicBrainz, URI listenBrainz, URI labs,
                           Duration musicBrainzInterval, Duration listenBrainzInterval, Duration retryAfter,
                           Clock clock) {
        this.http = http;
        this.musicBrainz = musicBrainz;
        this.listenBrainz = listenBrainz;
        this.labs = labs;
        this.musicBrainzPace = new Pace(musicBrainzInterval, clock);
        this.listenBrainzPace = new Pace(listenBrainzInterval, clock);
        this.retryAfter = retryAfter;
        this.clock = clock;
    }

    @Override
    public Optional<ArtistProfile> fetch(String artistName) {
        Optional<JsonNode> artist = search(artistName);
        if (artist.isEmpty()) {
            return Optional.empty();
        }
        String id = artist.get().path("id").asText();
        ids.put(ArtistNames.key(artistName), id);
        List<ArtistProfile.SimilarArtist> similar = parseSimilar(get(listenBrainzPace,
                URI.create(labs + "similar-artists/json?artist_mbids=" + id + "&algorithm=" + SIMILARITY_ALGORITHM))
                .orElse(JSON.createArrayNode()));
        return Optional.of(new ArtistProfile(artistName, parseTags(artist.get(), artistName), similar, clock.instant()));
    }

    @Override
    public List<String> topTracks(String artistName, int limit) {
        String id = ids.get(ArtistNames.key(artistName));
        if (id == null) {
            Optional<JsonNode> artist = search(artistName);
            if (artist.isEmpty()) {
                return List.of();
            }
            id = artist.get().path("id").asText();
            ids.put(ArtistNames.key(artistName), id);
        }
        return get(listenBrainzPace, URI.create(listenBrainz + "popularity/top-recordings-for-artist/" + id))
                .map(response -> parseTopTracks(response, limit))
                .orElse(List.of());
    }

    /** The artist from a MusicBrainz search whose name or alias is this one, best match first. */
    private Optional<JsonNode> search(String artistName) {
        String query = "artist:\"" + artistName.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        return get(musicBrainzPace, URI.create(musicBrainz + "artist/?fmt=json&limit=" + SEARCH_RESULTS
                + "&query=" + URLEncoder.encode(query, StandardCharsets.UTF_8)))
                .flatMap(response -> bestMatch(response, artistName));
    }

    static Optional<JsonNode> bestMatch(JsonNode response, String artistName) {
        String wanted = ArtistNames.key(artistName);
        List<JsonNode> matches = new ArrayList<>();
        for (JsonNode artist : response.path("artists")) {
            if (ArtistNames.key(artist.path("name").asText("")).equals(wanted) || hasAlias(artist, wanted)) {
                matches.add(artist);
            }
        }
        // Of namesakes, the best search score, then the most tagged (the better known).
        return matches.stream().max(Comparator
                .<JsonNode>comparingInt(a -> a.path("score").asInt(0))
                .thenComparingInt(a -> tagVotes(a)));
    }

    private static boolean hasAlias(JsonNode artist, String wanted) {
        for (JsonNode alias : artist.path("aliases")) {
            if (ArtistNames.key(alias.path("name").asText("")).equals(wanted)) {
                return true;
            }
        }
        return false;
    }

    private static int tagVotes(JsonNode artist) {
        int votes = 0;
        for (JsonNode tag : artist.path("tags")) {
            votes += Math.max(0, tag.path("count").asInt(0));
        }
        return votes;
    }

    /** Tags weighted by votes, the most voted 1. */
    static List<ArtistProfile.Tag> parseTags(JsonNode artist, String artistName) {
        String artistKey = ArtistNames.key(artistName);
        List<JsonNode> tags = new ArrayList<>();
        artist.path("tags").forEach(tags::add);
        tags.removeIf(t -> t.path("count").asInt(0) < 1);
        tags.sort(Comparator.comparingInt((JsonNode t) -> t.path("count").asInt(0)).reversed());
        double most = tags.isEmpty() ? 1 : tags.getFirst().path("count").asInt();
        List<ArtistProfile.Tag> parsed = new ArrayList<>();
        for (JsonNode tag : tags) {
            String name = tag.path("name").asText("").strip().toLowerCase();
            if (name.isEmpty() || IGNORED_TAGS.contains(name) || ArtistNames.key(name).equals(artistKey)) {
                continue;
            }
            parsed.add(new ArtistProfile.Tag(name, tag.path("count").asInt() / most));
            if (parsed.size() == MAX_TAGS) {
                break;
            }
        }
        return parsed;
    }

    /** Similar artists weighted by ListenBrainz's score, the most similar 1. */
    List<ArtistProfile.SimilarArtist> parseSimilar(JsonNode response) {
        double best = 0;
        for (JsonNode artist : response) {
            best = Math.max(best, artist.path("score").asDouble(0));
        }
        List<ArtistProfile.SimilarArtist> similar = new ArrayList<>();
        for (JsonNode artist : response) {
            String name = artist.path("name").asText("");
            double score = artist.path("score").asDouble(0);
            if (name.isBlank() || score <= 0) {
                continue;
            }
            similar.add(new ArtistProfile.SimilarArtist(name, score / best));
            String id = artist.path("artist_mbid").asText("");
            if (!id.isEmpty()) {
                ids.putIfAbsent(ArtistNames.key(name), id);
            }
        }
        return similar;
    }

    /** Recording titles, most played first, each title once. */
    static List<String> parseTopTracks(JsonNode response, int limit) {
        Set<String> seen = new LinkedHashSet<>();
        List<String> titles = new ArrayList<>();
        for (JsonNode recording : response) {
            String name = recording.path("recording_name").asText("").strip();
            if (!name.isEmpty() && seen.add(name.toLowerCase()) && titles.size() < limit) {
                titles.add(name);
            }
        }
        return titles;
    }

    /** @return the response, or empty if there is nothing at this address (unknown artist) */
    private Optional<JsonNode> get(Pace pace, URI uri) {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .GET()
                .build();
        try {
            for (int attempt = 1; ; attempt++) {
                pace.await();
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                int status = response.statusCode();
                if (status == 200) {
                    return Optional.of(parse(response.body(), uri));
                }
                if (status == 404) {
                    return Optional.empty();
                }
                if ((status == 503 || status == 429) && attempt < MAX_ATTEMPTS) {
                    Thread.sleep(retryAfter.toMillis() * attempt);
                    continue;
                }
                throw new IllegalStateException(uri.getHost() + " returned HTTP " + status);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(uri.getHost() + " request failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
    }

    private static JsonNode parse(String body, URI uri) {
        try {
            return JSON.readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException(uri.getHost() + " returned something other than JSON", e);
        }
    }

    /** Keeps requests to one service at least {@code interval} apart. */
    private static final class Pace {

        private final Duration interval;
        private final Clock clock;
        private long nextAt;

        Pace(Duration interval, Clock clock) {
            this.interval = interval;
            this.clock = clock;
        }

        synchronized void await() throws InterruptedException {
            long now = clock.millis();
            if (now < nextAt) {
                Thread.sleep(nextAt - now);
                now = nextAt;
            }
            nextAt = now + interval.toMillis();
        }
    }
}
