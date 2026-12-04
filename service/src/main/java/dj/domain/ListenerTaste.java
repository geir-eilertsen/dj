package dj.domain;

import dj.domain.model.ArtistNames;
import dj.domain.model.Play;
import dj.domain.model.Taste;
import dj.domain.model.Track;
import dj.domain.port.FeedbackStore;
import dj.domain.port.LibraryPort;
import dj.domain.port.PlayHistory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Works out which artists a listener likes: those played most on this player lately, or, with
 * too little history there, those with the most plays in the library. A mood started from
 * scratch has no seeds, so this is what keeps it close to the listener's own music. Music DJ
 * suggested counts far less than music the listener chose, so DJ's picks don't become the taste.
 */
public final class ListenerTaste {

    static final int ARTISTS = 10;
    static final Duration LOOKBACK = Duration.ofDays(90);
    static final double HALF_LIFE_DAYS = 30;
    /** Below this many artists played on the player, the library's play counts decide. */
    static final int MIN_ARTISTS = 3;
    /** Weight of a play DJ suggested, relative to one the listener chose. */
    static final double DJ_PICK = TimeOfDaySeeds.DJ_PICK;

    private final PlayHistory history;
    private final FeedbackStore feedback;
    private final LibraryPort library;
    private final Clock clock;

    public ListenerTaste(PlayHistory history, FeedbackStore feedback, LibraryPort library, Clock clock) {
        this.history = Objects.requireNonNull(history);
        this.feedback = Objects.requireNonNull(feedback);
        this.library = Objects.requireNonNull(library);
        this.clock = Objects.requireNonNull(clock);
    }

    public Taste of(String playerId) {
        Instant now = clock.instant();
        Map<String, String> names = new HashMap<>();
        Map<String, Double> scores = new HashMap<>();
        List<Play> plays = history.playsOn(playerId, now.minus(LOOKBACK));
        Set<String> suggested = plays.isEmpty() ? Set.of() : feedback.suggestedSince(playerId, now.minus(LOOKBACK));
        for (Play play : plays) {
            double ageDays = Duration.between(play.startedAt(), now).toHours() / 24.0;
            double weight = suggested.contains(play.track().url()) ? DJ_PICK : 1;
            add(play.track().artist(), weight * Math.pow(0.5, ageDays / HALF_LIFE_DAYS), names, scores);
        }
        if (scores.size() < MIN_ARTISTS) {
            names.clear();
            scores.clear();
            for (Track track : library.allTracks()) {
                add(track.artist(), track.playCount(), names, scores);
            }
        }
        List<Map.Entry<String, Double>> best = scores.entrySet().stream()
                .filter(e -> e.getValue() > 0)
                .sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder()))
                .limit(ARTISTS)
                .toList();
        Map<String, Double> artists = new LinkedHashMap<>();
        best.forEach(e -> artists.put(names.get(e.getKey()), e.getValue() / best.getFirst().getValue()));
        return new Taste(artists);
    }

    private static void add(String artist, double score, Map<String, String> names, Map<String, Double> scores) {
        String key = ArtistNames.key(artist);
        if (key.isEmpty()) {
            return;
        }
        names.putIfAbsent(key, artist);
        scores.merge(key, score, Double::sum);
    }
}
