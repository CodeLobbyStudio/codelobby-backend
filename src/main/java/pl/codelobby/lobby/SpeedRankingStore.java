package pl.codelobby.lobby;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
class SpeedRankingStore {
    private static final TypeReference<Map<String, List<LobbyRunRequest.File>>> VARIANTS = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    SpeedRankingStore(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    void prepare(long task, RunnerSubmission.Request reference, Map<String, String> suites) {
        prepare(task, reference, suites, Map.of());
    }

    void prepare(long task, RunnerSubmission.Request reference, Map<String, String> suites,
            Map<String, List<LobbyRunRequest.File>> variants) {
        jdbc.update("""
                INSERT INTO lobby_task_speed_rankings (lobby_task_id, job_id, reference_request, frozen_suites, reference_variants)
                VALUES (?, ?, ?::jsonb, ?::jsonb, ?::jsonb)
                ON CONFLICT (lobby_task_id) DO UPDATE SET job_id = excluded.job_id,
                    reference_request = excluded.reference_request, frozen_suites = excluded.frozen_suites,
                    reference_variants = excluded.reference_variants
                """, task, UUID.randomUUID(), json.writeValueAsString(reference), json.writeValueAsString(suites),
                json.writeValueAsString(variants));
    }

    /** What solutions of this task may use: the usual limits, or more when its references need it. */
    RunnerSubmission.Limits limits(long taskId) {
        return jdbc.query("SELECT reference_request->>'limits' FROM lobby_task_speed_rankings WHERE lobby_task_id = ?",
                (row, index) -> json.readValue(row.getString(1), RunnerSubmission.Limits.class), taskId)
                .stream().findFirst().map(RunnerSubmission.Limits::atLeastUsual)
                .orElse(RunnerSubmission.Limits.USUAL);
    }

    Map<String, List<LobbyRunRequest.File>> referenceFiles(long taskId) {
        return jdbc.query("""
                SELECT reference_request->'submissionFiles', reference_variants
                FROM lobby_task_speed_rankings WHERE lobby_task_id = ?
                """, (row, index) -> {
            var files = new java.util.HashMap<>(json.readValue(row.getString(2), VARIANTS));
            files.put("MEDIUM", json.readValue(row.getString(1), new TypeReference<List<LobbyRunRequest.File>>() {}));
            return Map.copyOf(files);
        }, taskId).stream().findFirst().orElseGet(Map::of);
    }

    Optional<Status> status(long task) {
        return jdbc.query("""
                SELECT r.acknowledged, r.result,
                    EXISTS (
                          SELECT 1 FROM lobby_submissions s JOIN lobby_tasks st ON st.id = s.lobby_task_id
                          LEFT JOIN submission_grading_jobs g ON s.id = g.submission_id
                          WHERE st.lobby_id = t.lobby_id AND (
                              NOT coalesce(g.terminal, false) OR (s.lobby_task_id = r.lobby_task_id AND (
                                  g.grade->>'state' IS DISTINCT FROM 'FINISHED'
                                  OR g.grading_integrity IS DISTINCT FROM 'EXTERNAL_COMPARISON')))
                    ) AS pending,
                    EXISTS (
                        SELECT 1 FROM lobby_submissions s JOIN submission_grading_jobs g ON s.id = g.submission_id
                        WHERE s.lobby_task_id = r.lobby_task_id AND g.terminal
                          AND (g.grade->>'state' = 'FAILED' OR g.grading_integrity IS DISTINCT FROM 'EXTERNAL_COMPARISON')
                    ) AS blocked
                FROM lobby_task_speed_rankings r JOIN lobby_tasks t ON t.id = r.lobby_task_id
                WHERE r.lobby_task_id = ?
                """, (rows, index) -> new Status(rows.getBoolean(1),
                rows.getString(2) == null ? null : json.readValue(rows.getString(2), SpeedRanking.Result.class),
                rows.getBoolean(3), rows.getBoolean(4)), task).stream().findFirst();
    }

    String publicSuite(long task) {
        return jdbc.query("""
                SELECT frozen_suites->>'public-suite' FROM lobby_task_speed_rankings WHERE lobby_task_id = ?
                """, (rows, index) -> rows.getString(1), task).stream().findFirst().orElse(null);
    }

    boolean existsForLobby(long lobby) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM lobby_task_speed_rankings r
                    JOIN lobby_tasks t ON r.lobby_task_id = t.id WHERE t.lobby_id = ?)
                """, Boolean.class, lobby));
    }

    /**
     * Rankings of the lobby that ended without a result (UNAVAILABLE) are measured again:
     * a new job, a new time window.
     */
    int resetUnavailable(long lobby) {
        return jdbc.update("""
                UPDATE lobby_task_speed_rankings r SET result = NULL, job_id = gen_random_uuid(), acknowledged = FALSE,
                    started_at = NULL, next_poll_at = now(), lease_token = NULL, lease_until = NULL
                FROM lobby_tasks t
                WHERE t.id = r.lobby_task_id AND t.lobby_id = ? AND r.result IS NOT NULL
                  AND r.result->>'reason' IS NOT NULL
                """, lobby);
    }

    /** Every ranking of the lobby is measured again ("Uruchom testy ponownie"): a new job, a new window. */
    int resetAll(long lobby) {
        return jdbc.update("""
                UPDATE lobby_task_speed_rankings r SET result = NULL, job_id = gen_random_uuid(), acknowledged = FALSE,
                    started_at = NULL, next_poll_at = now(), lease_token = NULL, lease_until = NULL
                FROM lobby_tasks t
                WHERE t.id = r.lobby_task_id AND t.lobby_id = ?
                """, lobby);
    }

    Map<Long, Long> owners(long task) {
        var users = new java.util.HashMap<Long, Long>();
        jdbc.query("SELECT id, user_id FROM lobby_submissions WHERE lobby_task_id = ?",
                rows -> { users.put(rows.getLong(1), rows.getLong(2)); }, task);
        return users;
    }

    Optional<Claim> claim() {
        UUID token = UUID.randomUUID();
        return jdbc.query("""
                WITH due AS (
                    SELECT r.lobby_task_id
                    FROM lobby_task_speed_rankings r
                    JOIN lobby_tasks t ON t.id = r.lobby_task_id JOIN lobbies l ON l.id = t.lobby_id
                    WHERE r.result IS NULL AND l.status = 'FINISHED' AND l.results_published_at IS NULL
                      AND l.evaluation_requested_at IS NOT NULL
                      AND r.next_poll_at <= now() AND (r.lease_until IS NULL OR r.lease_until < now())
                      AND NOT EXISTS (
                          SELECT 1 FROM lobby_submissions s LEFT JOIN submission_grading_jobs g ON g.submission_id = s.id
                          WHERE s.lobby_task_id = r.lobby_task_id AND (
                              g.submission_id IS NULL OR NOT g.terminal OR g.grade->>'state' IS DISTINCT FROM 'FINISHED'
                              OR g.grading_integrity IS DISTINCT FROM 'EXTERNAL_COMPARISON')
                      )
                    ORDER BY r.next_poll_at, r.lobby_task_id
                    FOR UPDATE OF r, l SKIP LOCKED LIMIT 1
                )
                UPDATE lobby_task_speed_rankings r
                SET lease_token = ?, lease_until = now() + interval '40 seconds', started_at = coalesce(r.started_at, now())
                FROM due WHERE r.lobby_task_id = due.lobby_task_id
                RETURNING r.lobby_task_id, r.job_id, r.reference_request, r.frozen_suites, r.started_at, r.acknowledged,
                    r.reference_variants
                """, (rows, index) -> new Claim(rows.getLong(1), token, rows.getString(2),
                json.readValue(rows.getString(3), RunnerSubmission.Request.class),
                FrozenSuiteReports.read(rows.getString(4)),
                rows.getTimestamp(5).toInstant(), rows.getBoolean(6),
                json.readValue(rows.getString(7), VARIANTS)), token).stream().findFirst();
    }

    List<SpeedRanking.Entrant> entrants(long task) {
        return jdbc.query("""
                SELECT s.id, s.files FROM lobby_submissions s
                JOIN submission_grading_jobs g ON g.submission_id = s.id
                WHERE s.lobby_task_id = ? AND g.terminal AND g.grade->>'state' = 'FINISHED'
                  AND g.grade->'result'->>'status' = 'ACCEPTED' AND g.grading_integrity = 'EXTERNAL_COMPARISON'
                ORDER BY s.id
                """, (rows, index) -> new SpeedRanking.Entrant(rows.getLong(1),
                json.readValue(rows.getString(2), new TypeReference<List<LobbyRunRequest.File>>() {})), task);
    }

    void save(Claim claim, SpeedRanking.Result result, boolean acknowledged, int seconds) {
        jdbc.update("""
                UPDATE lobby_task_speed_rankings SET result = ?::jsonb, acknowledged = ?,
                    next_poll_at = now() + (? * interval '1 second'), lease_token = NULL, lease_until = NULL
                WHERE lobby_task_id = ? AND lease_token = ?
                """, result == null ? null : json.writeValueAsString(result), acknowledged, seconds,
                claim.task(), claim.token());
    }

    record Status(boolean acknowledged, SpeedRanking.Result result, boolean pendingGrades, boolean blockedGrades) {}
    record Claim(long task, UUID token, String jobId, RunnerSubmission.Request reference, Map<String, String> suites,
            Instant startedAt, boolean acknowledged, Map<String, List<LobbyRunRequest.File>> variants) {}
}
