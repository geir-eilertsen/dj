package dj.adapter.sqlite;

import dj.domain.model.ArtistProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqliteArtistProfileStoreTest {

    private static final Instant FETCHED = Instant.parse("2026-10-12T10:00:00Z");

    @TempDir
    Path dir;

    private final ArtistProfile opeth = new ArtistProfile("Opeth",
            List.of(new ArtistProfile.Tag("progressive metal", 1.0), new ArtistProfile.Tag("death metal", 0.7)),
            List.of(new ArtistProfile.SimilarArtist("Katatonia", 0.9), new ArtistProfile.SimilarArtist("Porcupine Tree", 0.6)),
            FETCHED);

    @Test
    void findsSavedProfilesByNormalisedName() {
        SqliteArtistProfileStore store = new SqliteArtistProfileStore(dir.resolve("dj.db"));

        store.save(opeth);

        assertEquals(opeth, store.find("OPETH").orElseThrow());
        assertEquals(1, store.size());
    }

    @Test
    void survivesARestart() {
        Path db = dir.resolve("sub/dir/dj.db");
        new SqliteArtistProfileStore(db).save(opeth);

        SqliteArtistProfileStore reopened = new SqliteArtistProfileStore(db);

        assertEquals(opeth, reopened.find("Opeth").orElseThrow());
    }

    @Test
    void replacesAnExistingProfile() {
        Path db = dir.resolve("dj.db");
        SqliteArtistProfileStore store = new SqliteArtistProfileStore(db);
        store.save(opeth);

        ArtistProfile refreshed = ArtistProfile.unknown("Opeth", FETCHED.plusSeconds(60));
        store.save(refreshed);

        assertEquals(refreshed, store.find("Opeth").orElseThrow());
        assertTrue(new SqliteArtistProfileStore(db).find("Opeth").orElseThrow().isUnknown());
    }

    @Test
    void marksLastFmProfilesStaleButKeepsThem() throws Exception {
        Path db = dir.resolve("dj.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement st = c.createStatement()) {
            st.executeUpdate("CREATE TABLE artist (key TEXT PRIMARY KEY, name TEXT NOT NULL, fetched_at INTEGER NOT NULL)");
            st.executeUpdate("CREATE TABLE artist_tag (artist_key TEXT NOT NULL, position INTEGER NOT NULL, tag TEXT NOT NULL,"
                    + " weight REAL NOT NULL, PRIMARY KEY (artist_key, position))");
            st.executeUpdate("CREATE TABLE similar_artist (artist_key TEXT NOT NULL, position INTEGER NOT NULL,"
                    + " name TEXT NOT NULL, match REAL NOT NULL, PRIMARY KEY (artist_key, position))");
            st.executeUpdate("INSERT INTO artist VALUES ('opeth', 'Opeth', " + FETCHED.toEpochMilli() + ")");
            st.executeUpdate("INSERT INTO artist_tag VALUES ('opeth', 0, 'progressive metal', 1.0)");
            st.executeUpdate("PRAGMA user_version = 1");
        }
        assertTrue(Files.exists(db));

        ArtistProfile migrated = new SqliteArtistProfileStore(db).find("Opeth").orElseThrow();

        assertEquals(Instant.EPOCH, migrated.fetchedAt());
        assertEquals(List.of(new ArtistProfile.Tag("progressive metal", 1.0)), migrated.tags());
        // Only once: profiles fetched after the upgrade stay fresh.
        SqliteArtistProfileStore store = new SqliteArtistProfileStore(db);
        store.save(opeth);
        assertEquals(FETCHED, new SqliteArtistProfileStore(db).find("Opeth").orElseThrow().fetchedAt());
    }
}
