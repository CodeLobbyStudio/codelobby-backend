package pl.codelobby.lobby;

import pl.codelobby.lobby.dto.LobbyRunRequest;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Private Runner envelopes and the sanitized lobby ranking. */
final class SpeedRanking {
    private SpeedRanking() {}

    record Frozen(RunnerSubmission.Request request, Map<String, String> suites) {
        @Override public String toString() { return "Frozen[<redacted>]"; }
    }

    record Request(String id, Frozen reference, List<Entrant> entrants) {
        @Override public String toString() { return "SpeedRankingRequest[<redacted>]"; }
    }

    record Entrant(long submissionId, List<LobbyRunRequest.File> files) {}

    record Job(String id, Result result) {}

    record Entry(long submissionId, int bestRank, int worstRank, double cpuMs,
            double relativeTime, double lower, double upper) {}

    record Result(int rounds, int discardedRounds, Double minimumRatio, List<Entry> entries, String reason) {
        private static final Set<String> ENGINE_REASONS = Set.of("REFERENCE_FAILED", "SOLUTION_RECHECK_FAILED",
                "REFERENCE_UNSTABLE", "ARCHIVE_BUDGET_EXCEEDED", "RANKING_INPUT_REJECTED", "RANKING_ENGINE_UNAVAILABLE");

        static Result unavailable(String reason) {
            return new Result(0, 0, null, List.of(), reason);
        }

        boolean valid(Set<Long> ids) {
            if (entries == null || rounds < 0 || rounds > 24 || discardedRounds < 0 || discardedRounds > 48) return false;
            if (reason != null) return ENGINE_REASONS.contains(reason) && entries.isEmpty() && minimumRatio == null;
            if (rounds != 24 || minimumRatio == null || !positive(minimumRatio) || minimumRatio < 1
                    || minimumRatio > 1.22 || entries.size() != ids.size()) return false;
            var missing = new java.util.HashSet<>(ids);
            for (var entry : entries) {
                if (entry == null || !missing.remove(entry.submissionId()) || entry.bestRank() < 1
                        || entry.worstRank() < entry.bestRank() || entry.worstRank() > ids.size()
                        || !positive(entry.cpuMs()) || !positive(entry.lower())
                        || !positive(entry.relativeTime()) || !positive(entry.upper())
                        || entry.lower() > entry.relativeTime() || entry.relativeTime() > entry.upper()) return false;
            }
            return missing.isEmpty();
        }

        private static boolean positive(double value) {
            return Double.isFinite(value) && value > 0;
        }
    }

    public record View(long taskId, String taskVersionId, String title, String status, List<String> editableFiles,
            int rounds, int discardedRounds, Double minimumRatio, List<Row> entries, String reason) {}

    public record Row(long userId, int bestRank, int worstRank, double cpuMs,
            double relativeTime, double lower, double upper) {}
}
