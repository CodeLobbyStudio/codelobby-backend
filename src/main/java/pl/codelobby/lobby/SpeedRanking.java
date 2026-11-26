package pl.codelobby.lobby;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.lobby.dto.LobbyRunRequest.File;
import pl.codelobby.lobby.dto.LobbyWorkspaceResponse;
import pl.codelobby.task.ProgrammingLanguage;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Private Runner envelopes and the sanitized lobby ranking. */
final class SpeedRanking {
    private SpeedRanking() {}

    record Frozen(RunnerSubmission.Request request, Map<String, String> suites) {
        @Override public String toString() { return "Frozen[<redacted>]"; }
    }

    record Preparation(@NotBlank @Size(max = 128) String taskVersionId, @NotNull ProgrammingLanguage language,
            @NotNull @Size(max = 50) List<@NotNull @Valid File> files,
            @Size(max = 4) Map<String, @NotNull @Size(max = 50) List<@NotNull @Valid File>> references) {}

    /**
     * A place for one reference solution: the key the Runner reports it under (the anchor is always
     * MEDIUM), the author's label (null for lobbies made before tasks had references) and whether it
     * is the anchor.
     */
    public record Slot(String key, String label, boolean anchor) {}

    record ReferenceCheck(Frozen reference, Map<String, List<LobbyRunRequest.File>> references) {
        @Override public String toString() { return "ReferenceCheck[<redacted>]"; }
    }

    record Request(String id, Frozen reference, List<Entrant> entrants,
            Map<String, List<LobbyRunRequest.File>> references) {
        @Override public String toString() { return "SpeedRankingRequest[<redacted>]"; }
    }

    record SingleReferenceRequest(String id, Frozen reference, List<Entrant> entrants) {
        @Override public String toString() { return "SingleReferenceRequest[<redacted>]"; }
    }

    record Entrant(long submissionId, List<LobbyRunRequest.File> files) {}

    record Job(String id, Result result) {}

    /**
     * How a program compares with the anchor reference at the margin minimumRatio: FASTER or SLOWER
     * by more than the margin, EQUIVALENT within it (TOST), otherwise UNDECIDED. Results stored before
     * the Runner reported it have none (null).
     */
    static final Set<String> RELATIONS = Set.of("FASTER", "EQUIVALENT", "SLOWER", "UNDECIDED");

    record Entry(long submissionId, int bestRank, int worstRank, double cpuMs,
            double relativeTime, double lower, double upper, String relation) {
        Entry(long submissionId, int bestRank, int worstRank, double cpuMs,
                double relativeTime, double lower, double upper) {
            this(submissionId, bestRank, worstRank, cpuMs, relativeTime, lower, upper, null);
        }
    }

    public record Reference(String level, double cpuMs, double relativeTime, double lower, double upper,
            @JsonInclude(JsonInclude.Include.NON_NULL) String relation) {
        public Reference(String level, double cpuMs, double relativeTime, double lower, double upper) {
            this(level, cpuMs, relativeTime, lower, upper, null);
        }
    }

    /**
     * seed: of the per-round random order, when the Runner reports it; unmeasured: accepted submissions
     * without a place, as they did not end well every time they were measured.
     */
    record Result(int rounds, int discardedRounds, Double minimumRatio, List<Entry> entries, String reason,
            List<Reference> references, Long seed, List<Long> unmeasured) {
        private static final Set<String> ENGINE_REASONS = Set.of("REFERENCE_FAILED", "SOLUTION_RECHECK_FAILED",
                "REFERENCE_UNSTABLE", "ARCHIVE_BUDGET_EXCEEDED", "RANKING_INPUT_REJECTED", "RANKING_ENGINE_UNAVAILABLE");

        Result {
            references = references == null ? List.of() : references;
            unmeasured = unmeasured == null ? List.of() : unmeasured;
        }

        Result(int rounds, int discardedRounds, Double minimumRatio, List<Entry> entries, String reason,
                List<Reference> references, Long seed) {
            this(rounds, discardedRounds, minimumRatio, entries, reason, references, seed, List.of());
        }

        Result(int rounds, int discardedRounds, Double minimumRatio, List<Entry> entries, String reason,
                List<Reference> references) {
            this(rounds, discardedRounds, minimumRatio, entries, reason, references, null);
        }

        Result(int rounds, int discardedRounds, Double minimumRatio, List<Entry> entries, String reason) {
            this(rounds, discardedRounds, minimumRatio, entries, reason, List.of());
        }

        static Result unavailable(String reason) {
            return new Result(0, 0, null, List.of(), reason);
        }

        boolean valid(Set<Long> ids) {
            return valid(ids, Set.of());
        }

        boolean valid(Set<Long> ids, Set<String> variants) {
            if (entries == null || rounds < 0 || rounds > 24 || discardedRounds < 0 || discardedRounds > 48) return false;
            if (reason != null) return ENGINE_REASONS.contains(reason) && entries.isEmpty()
                    && references.isEmpty() && minimumRatio == null;
            if (rounds < 1 || minimumRatio == null || !positive(minimumRatio) || minimumRatio < 1
                    || minimumRatio > 1.22 || entries.isEmpty() || entries.size() + unmeasured.size() != ids.size()) return false;
            var missing = new java.util.HashSet<>(ids);
            if (!missing.containsAll(unmeasured)) return false;
            unmeasured.forEach(missing::remove);
            for (var entry : entries) {
                if (entry == null || !missing.remove(entry.submissionId()) || entry.bestRank() < 1
                        || entry.worstRank() < entry.bestRank() || entry.worstRank() > ids.size()
                        || !positive(entry.cpuMs()) || !positive(entry.lower())
                        || !positive(entry.relativeTime()) || !positive(entry.upper())
                        || entry.lower() > entry.relativeTime() || entry.relativeTime() > entry.upper()
                        || !relation(entry.relation())) return false;
            }
            var expected = new java.util.HashSet<>(variants);
            if (!variants.isEmpty() || !references.isEmpty()) expected.add("MEDIUM");
            for (var reference : references) {
                if (reference == null || !expected.remove(reference.level()) || !positive(reference.cpuMs())
                        || !positive(reference.lower()) || !positive(reference.relativeTime()) || !positive(reference.upper())
                        || reference.lower() > reference.relativeTime() || reference.relativeTime() > reference.upper()
                        || !relation(reference.relation())) return false;
                if ("MEDIUM".equals(reference.level()) && (reference.lower() != 1
                        || reference.relativeTime() != 1 || reference.upper() != 1
                        || (reference.relation() != null && !"EQUIVALENT".equals(reference.relation())))) return false;
            }
            return missing.isEmpty() && expected.isEmpty();
        }

        private static boolean relation(String value) {
            return value == null || RELATIONS.contains(value);
        }

        private static boolean positive(double value) {
            return Double.isFinite(value) && value > 0;
        }
    }

    public record View(long taskId, String taskVersionId, String title, String status, List<String> editableFiles,
            int rounds, int discardedRounds, Double minimumRatio, List<Row> entries, String reason,
            List<Reference> references, List<Slot> slots,
            @JsonInclude(JsonInclude.Include.NON_NULL) Editor editor,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long seed) {}

    public record Editor(List<LobbyWorkspaceResponse.File> project, Map<String, List<LobbyRunRequest.File>> savedReferences) {}

    /**
     * One ranked participant. The host gets every user id; a participant sees the others
     * without theirs (the frontend numbers them) and their own row marked as mine.
     */
    public record Row(@JsonInclude(JsonInclude.Include.NON_NULL) Long userId, boolean mine, int bestRank,
            int worstRank, double cpuMs, double relativeTime, double lower, double upper,
            @JsonInclude(JsonInclude.Include.NON_NULL) String relation) {}
}
