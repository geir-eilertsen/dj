package dj.adapter.listenbrainz;

import com.sun.net.httpserver.HttpServer;
import dj.domain.model.ArtistProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs the adapter against a fake MusicBrainz and ListenBrainz that answer per path. */
class ListenBrainzArtistInfoTest {

    private static final Instant NOW = Instant.parse("2026-12-04T12:00:00Z");
    private static final String OPETH = "c14b4180-dc87-481e-b17a-64e4150f90f6";

    private static final String OPETH_SEARCH = """
            {"count":1,"artists":[{"id":"%s","score":100,"name":"Opeth",
             "tags":[{"count":8,"name":"death metal"},{"count":25,"name":"progressive metal"},
                     {"count":2,"name":"seen live"},{"count":4,"name":"opeth"},{"count":0,"name":"spam"}]}]}
            """.formatted(OPETH);
    private static final String OPETH_SIMILAR = """
            [{"artist_mbid":"pt-id","name":"Porcupine Tree","score":2568},
             {"artist_mbid":"kt-id","name":"Katatonia","score":1284}]""";

    private HttpServer fake;
    private final Map<String, String> responses = new ConcurrentHashMap<>();
    private final Map<String, Queue<Integer>> statuses = new ConcurrentHashMap<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();

    @BeforeEach
    void start() throws IOException {
        fake = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fake.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();
            requests.add(path + (query == null ? "" : "?" + URLDecoder.decode(query, StandardCharsets.UTF_8)));
            Queue<Integer> queued = statuses.get(path);
            int status = queued != null && !queued.isEmpty() ? queued.poll() : responses.containsKey(path) ? 200 : 404;
            byte[] body = responses.getOrDefault(path, "{}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        fake.start();
    }

    @AfterEach
    void stop() {
        fake.stop(0);
    }

    @Test
    void combinesMusicBrainzTagsWithListenBrainzSimilarArtists() {
        responses.put("/mb/artist/", OPETH_SEARCH);
        responses.put("/labs/similar-artists/json", OPETH_SIMILAR);

        ArtistProfile profile = source().fetch("Opeth").orElseThrow();

        assertEquals(new ArtistProfile("Opeth",
                List.of(new ArtistProfile.Tag("progressive metal", 1.0), new ArtistProfile.Tag("death metal", 0.32)),
                List.of(new ArtistProfile.SimilarArtist("Porcupine Tree", 1.0), new ArtistProfile.SimilarArtist("Katatonia", 0.5)),
                NOW), profile);
        assertTrue(requests.getFirst().contains("query=artist:\"Opeth\""), requests.getFirst());
        assertTrue(requests.get(1).contains("artist_mbids=" + OPETH), requests.get(1));
    }

    @Test
    void picksTheNamesakeThatMatchesBest() {
        responses.put("/mb/artist/", """
                {"artists":[
                  {"id":"hotline","score":100,"name":"Hotline TNT","tags":[{"count":9,"name":"shoegaze"}]},
                  {"id":"italian","score":93,"name":"TNT","tags":[{"count":1,"name":"hardstyle"}]},
                  {"id":"norwegian","score":100,"name":"TNT","tags":[{"count":2,"name":"hard rock"}]},
                  {"id":"hungarian","score":100,"name":"TNT","tags":[{"count":1,"name":"pop"}]}]}""");
        responses.put("/labs/similar-artists/json", "[]");

        ArtistProfile profile = source().fetch("TNT").orElseThrow();

        assertEquals(List.of(new ArtistProfile.Tag("hard rock", 1.0)), profile.tags());
        assertTrue(requests.get(1).contains("artist_mbids=norwegian"), requests.get(1));
    }

    @Test
    void findsArtistsByAliasAndEscapesQuotes() {
        responses.put("/mb/artist/", """
                {"artists":[{"id":"x","score":100,"name":"Dread Zeppelin","aliases":[{"name":"The \\"Zep\\""}]}]}""");
        responses.put("/labs/similar-artists/json", "[]");

        assertTrue(source().fetch("The \"Zep\"").isPresent());
        assertTrue(requests.getFirst().contains("artist:\"The \\\"Zep\\\"\""), requests.getFirst());
    }

    @Test
    void anArtistNobodyKnowsIsEmpty() {
        responses.put("/mb/artist/", """
                {"artists":[{"id":"x","score":80,"name":"Somebody Else"}]}""");

        assertTrue(source().fetch("Nobody Knows").isEmpty());
        assertEquals(1, requests.size());
    }

    @Test
    void topTracksReuseTheArtistsIdAndListEachTitleOnce() {
        responses.put("/mb/artist/", OPETH_SEARCH);
        responses.put("/labs/similar-artists/json", OPETH_SIMILAR);
        responses.put("/lb/popularity/top-recordings-for-artist/" + OPETH, """
                [{"recording_name":"Windowpane","total_listen_count":791478},
                 {"recording_name":"Harvest","total_listen_count":663396},
                 {"recording_name":"windowpane","total_listen_count":1000},
                 {"recording_name":"Coil","total_listen_count":553247}]""");
        ListenBrainzArtistInfo source = source();
        source.fetch("Opeth");

        assertEquals(List.of("Windowpane", "Harvest"), source.topTracks("Opeth", 2));
        assertEquals(3, requests.size());
    }

    @Test
    void similarArtistsNeedNoSearchForTheirTopTracks() {
        responses.put("/mb/artist/", OPETH_SEARCH);
        responses.put("/labs/similar-artists/json", OPETH_SIMILAR);
        responses.put("/lb/popularity/top-recordings-for-artist/kt-id", """
                [{"recording_name":"July"}]""");
        ListenBrainzArtistInfo source = source();
        source.fetch("Opeth");

        assertEquals(List.of("July"), source.topTracks("katatonia", 5));
        assertEquals(1, requests.stream().filter(r -> r.startsWith("/mb/")).count());
    }

    @Test
    void retriesWhenMusicBrainzIsBusy() {
        responses.put("/mb/artist/", OPETH_SEARCH);
        responses.put("/labs/similar-artists/json", OPETH_SIMILAR);
        statuses.put("/mb/artist/", new ArrayDeque<>(List.of(503)));

        assertTrue(source().fetch("Opeth").isPresent());
        assertEquals(2, requests.stream().filter(r -> r.startsWith("/mb/")).count());
    }

    @Test
    void failsWhenAServiceKeepsRefusing() {
        responses.put("/mb/artist/", OPETH_SEARCH);
        statuses.put("/mb/artist/", new ArrayDeque<>(List.of(503, 503, 503)));

        assertThrows(IllegalStateException.class, () -> source().fetch("Opeth"));
    }

    private ListenBrainzArtistInfo source() {
        String base = "http://127.0.0.1:" + fake.getAddress().getPort();
        return new ListenBrainzArtistInfo(HttpClient.newHttpClient(),
                URI.create(base + "/mb/"), URI.create(base + "/lb/"), URI.create(base + "/labs/"),
                Duration.ZERO, Duration.ZERO, Duration.ZERO, Clock.fixed(NOW, ZoneOffset.UTC));
    }
}
