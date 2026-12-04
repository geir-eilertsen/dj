package dj.domain;

import dj.domain.model.Skip;
import dj.domain.model.Track;
import dj.domain.port.FeedbackStore;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Test fake for {@link FeedbackStore}. */
final class InMemoryFeedbackStore implements FeedbackStore {

    record Suggestion(String playerId, String url, Instant at) {
    }

    final List<Suggestion> suggestions = new ArrayList<>();
    final List<Skip> skips = new ArrayList<>();
    final Map<String, String> reasons = new HashMap<>();

    @Override
    public void recordSuggested(String playerId, List<Track> tracks, Map<String, String> reasonsByUrl, Instant at) {
        tracks.forEach(t -> suggestions.add(new Suggestion(playerId, t.url(), at)));
        reasons.putAll(reasonsByUrl);
    }

    @Override
    public Optional<String> reasonFor(String playerId, String url) {
        return Optional.ofNullable(reasons.get(url));
    }

    @Override
    public boolean wasSuggested(String playerId, String url, Instant since) {
        return suggestions.stream().anyMatch(s -> s.playerId().equals(playerId) && s.url().equals(url) && !s.at().isBefore(since));
    }

    @Override
    public Set<String> suggestedSince(String playerId, Instant since) {
        return suggestions.stream()
                .filter(s -> s.playerId().equals(playerId) && !s.at().isBefore(since))
                .map(Suggestion::url)
                .collect(Collectors.toSet());
    }

    @Override
    public void recordSkip(Skip skip) {
        skips.add(skip);
    }

    @Override
    public List<Skip> skipsSince(Instant since) {
        return skips.stream().filter(s -> !s.at().isBefore(since)).toList();
    }
}
