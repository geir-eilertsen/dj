package dj.domain;

import dj.domain.model.ArtistNames;
import dj.domain.model.Play;
import dj.domain.model.SongTitles;
import dj.domain.model.Track;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * How much recent plays on a player count against hearing a song or an artist again, so mixes
 * don't keep coming back to the same favourites. The queue only remembers the last few tracks;
 * this remembers what played earlier today and in the last days. A play counts fully when fresh
 * and half as much every {@link #SONG_HALF_LIFE_HOURS} hours for the song and every
 * {@link #ARTIST_HALF_LIFE_HOURS} hours for the artist: a song stays away for days, an artist for
 * the rest of the session.
 */
public final class RecentPlays {

    static final double SONG_HALF_LIFE_HOURS = 72;
    static final double ARTIST_HALF_LIFE_HOURS = 6;
    /** Plays older than this are ignored altogether. */
    public static final Duration MEMORY = Duration.ofDays(14);

    public static final RecentPlays NONE = new RecentPlays(Map.of(), Map.of());

    private final Map<String, Double> songs;
    private final Map<String, Double> artists;

    private RecentPlays(Map<String, Double> songs, Map<String, Double> artists) {
        this.songs = songs;
        this.artists = artists;
    }

    public static RecentPlays from(List<Play> plays, Instant now) {
        Map<String, Double> songs = new HashMap<>();
        Map<String, Double> artists = new HashMap<>();
        for (Play play : plays) {
            double ageHours = Math.max(0, Duration.between(play.startedAt(), now).toMinutes() / 60.0);
            songs.merge(songKey(play.track()), Math.pow(0.5, ageHours / SONG_HALF_LIFE_HOURS), Double::sum);
            artists.merge(ArtistNames.groupKey(play.track().artist()),
                    Math.pow(0.5, ageHours / ARTIST_HALF_LIFE_HOURS), Double::sum);
        }
        return new RecentPlays(songs, artists);
    }

    /**
     * Score multiplier for this track: 1 if not heard lately, smaller the more it (and, unless
     * {@code artistWanted}, its artist) was.
     */
    double factor(Track track, ScoringWeights weights, boolean artistWanted) {
        double song = songs.getOrDefault(songKey(track), 0.0);
        double artist = artistWanted ? 0 : artists.getOrDefault(ArtistNames.groupKey(track.artist()), 0.0);
        return Math.pow(weights.playedSong(), song) * Math.pow(weights.playedArtist(), artist);
    }

    private static String songKey(Track track) {
        return ArtistNames.key(track.artist()) + "|" + SongTitles.key(track.title());
    }
}
