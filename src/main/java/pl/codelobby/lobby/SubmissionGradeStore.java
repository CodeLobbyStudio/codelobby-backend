package pl.codelobby.lobby;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.lobby.dto.LobbySubmissionGrade;
import pl.codelobby.lobby.dto.SubmissionGrade;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.UUID;

@Repository
class SubmissionGradeStore {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final SpeedRankingStore rankings;

    SubmissionGradeStore(JdbcTemplate jdbc, JsonMapper json, SpeedRankingStore rankings) {
        this.jdbc = jdbc;
        this.json = json;
        this.rankings = rankings;
    }

    void enqueue(Long submissionId, LobbyTask task, List<LobbyRunRequest.File> files) {
        RunnerSubmission.Request request = null;
        var grade = new SubmissionGrade(SubmissionGrade.State.QUEUED, null, null);
        try {
            request = RunnerSubmission.prepare(task, files).withLimits(rankings.limits(task.getId()));
        } catch (IllegalArgumentException exception) {
            grade = failed(exception.getMessage(), false);
        }
        // Waiting for the Runner has its own long limit; the 10-minute grading limit starts when the
        // Runner accepts the job, so a burst of submissions cannot expire while it is still queued.
        jdbc.update("""
                INSERT INTO submission_grading_jobs (submission_id, request_payload, grade, terminal, grading_integrity,
                    deadline_at)
                VALUES (?, ?::jsonb, ?::jsonb, ?, 'EXTERNAL_COMPARISON', now() + interval '2 hours')
                ON CONFLICT (submission_id) DO NOTHING
                """, submissionId, request == null ? null : json.writeValueAsString(request),
                json.writeValueAsString(grade), grade.state() == SubmissionGrade.State.FAILED);
    }

    Optional<SubmissionGrade> find(Long submissionId) {
        return jdbc.query("SELECT grade, grading_integrity FROM submission_grading_jobs WHERE submission_id = ?",
                (rows, index) -> read(rows.getString(1), rows.getString(2)), submissionId)
                .stream().findFirst();
    }

    /** Every submission of a lobby with its grade, in one query, for the host's results. */
    List<LobbySubmissionGrade> forLobby(long lobbyId) {
        return jdbc.query("""
                SELECT s.id, g.grade, g.grading_integrity FROM lobby_submissions s
                JOIN lobby_tasks t ON t.id = s.lobby_task_id
                LEFT JOIN submission_grading_jobs g ON g.submission_id = s.id
                WHERE t.lobby_id = ? ORDER BY s.id
                """, (rows, index) -> new LobbySubmissionGrade(rows.getLong(1),
                rows.getString(2) == null ? null : read(rows.getString(2), rows.getString(3))), lobbyId);
    }

    private SubmissionGrade read(String grade, String integrity) {
        return "EXTERNAL_COMPARISON".equals(integrity)
                ? json.readValue(grade, SubmissionGrade.class)
                : failed("LEGACY_GRADING_UNVERIFIED", false);
    }

    boolean hasPending(long lobbyId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM lobby_submissions s JOIN lobby_tasks t ON t.id = s.lobby_task_id
                    LEFT JOIN submission_grading_jobs g ON s.id = g.submission_id
                    WHERE t.lobby_id = ? AND NOT coalesce(g.terminal, false)
                )
                """, Boolean.class, lobbyId));
    }

    /** Atomic claim across backend instances; the token fences stale HTTP replies. */
    Optional<Claim> claim() {
        UUID token = UUID.randomUUID();
        return jdbc.query("""
                WITH due AS (
                    SELECT candidate.submission_id FROM submission_grading_jobs candidate
                    JOIN lobby_submissions owner ON owner.id = candidate.submission_id
                    WHERE NOT candidate.terminal AND candidate.grading_integrity = 'EXTERNAL_COMPARISON'
                      AND candidate.next_poll_at <= now()
                      AND (candidate.lease_until IS NULL OR candidate.lease_until < now())
                      AND NOT EXISTS (
                          SELECT 1 FROM lobby_submissions previous
                          JOIN submission_grading_jobs pending ON pending.submission_id = previous.id
                          WHERE previous.user_id = owner.user_id AND previous.id < owner.id
                            AND NOT pending.terminal AND pending.grading_integrity = 'EXTERNAL_COMPARISON'
                      )
                    ORDER BY candidate.next_poll_at, candidate.submission_id
                    FOR UPDATE OF candidate SKIP LOCKED LIMIT 1
                )
                UPDATE submission_grading_jobs jobs
                SET lease_token = ?, lease_until = now() + interval '30 seconds'
                FROM due
                JOIN lobby_submissions submission ON submission.id = due.submission_id
                LEFT JOIN lobby_task_speed_rankings ranking ON ranking.lobby_task_id = submission.lobby_task_id
                WHERE jobs.submission_id = due.submission_id
                RETURNING jobs.submission_id, jobs.request_payload, jobs.acknowledged, jobs.deadline_at,
                    CASE WHEN NOT jobs.acknowledged THEN ranking.frozen_suites END
                """, (rows, index) -> new Claim(rows.getLong(1), token,
                json.readValue(rows.getString(2), RunnerSubmission.Request.class), rows.getBoolean(3),
                rows.getTimestamp(4).toInstant(), FrozenSuiteReports.read(rows.getString(5))), token).stream().findFirst();
    }

    void save(Claim claim, SubmissionGrade grade, boolean acknowledged, int delaySeconds) {
        boolean terminal = grade.state() == SubmissionGrade.State.FINISHED || grade.state() == SubmissionGrade.State.FAILED;
        // The ten-minute grading limit starts when the Runner starts the job. While the job waits in the
        // Runner's own queue it keeps the long queue limit, so a burst of submissions cannot expire there.
        jdbc.update("""
                UPDATE submission_grading_jobs SET grade = ?::jsonb, terminal = ?, acknowledged = ?,
                    deadline_at = CASE
                        WHEN ? AND coalesce(grade->>'state', '') <> 'RUNNING' THEN now() + interval '10 minutes'
                        WHEN ? AND NOT acknowledged THEN now() + interval '2 hours'
                        ELSE deadline_at END,
                    next_poll_at = now() + (? * interval '1 second'), lease_token = NULL, lease_until = NULL
                WHERE submission_id = ? AND lease_token = ?
                """, json.writeValueAsString(grade), terminal, acknowledged,
                grade.state() == SubmissionGrade.State.RUNNING, acknowledged, delaySeconds, claim.id(),
                claim.token());
    }

    /** Submissions of the lobby whose grading failed in a way worth trying again. */
    java.util.List<Long> retryableFailures(long lobbyId) {
        return jdbc.queryForList("""
                SELECT s.id FROM lobby_submissions s
                JOIN lobby_tasks t ON t.id = s.lobby_task_id
                JOIN submission_grading_jobs g ON g.submission_id = s.id
                WHERE t.lobby_id = ? AND g.terminal AND g.grade->>'state' = 'FAILED'
                  AND coalesce((g.grade->'error'->>'retryable')::boolean, FALSE)
                ORDER BY s.id
                """, Long.class, lobbyId);
    }

    /** The lobby's finished grading jobs that can run again (they keep their frozen request). */
    java.util.List<Long> gradedOnce(long lobbyId) {
        return jdbc.queryForList("""
                SELECT s.id FROM lobby_submissions s
                JOIN lobby_tasks t ON t.id = s.lobby_task_id
                JOIN submission_grading_jobs g ON g.submission_id = s.id
                WHERE t.lobby_id = ? AND g.terminal AND g.request_payload IS NOT NULL
                ORDER BY s.id
                """, Long.class, lobbyId);
    }

    /** Caller holds the submission row lock, so concurrent retries create one new attempt. */
    void retry(Long submissionId) {
        var request = jdbc.query("""
                SELECT request_payload FROM submission_grading_jobs
                WHERE submission_id = ? AND terminal AND request_payload IS NOT NULL
                """, (rows, index) -> json.readValue(rows.getString(1), RunnerSubmission.Request.class), submissionId)
                .stream().findFirst().orElseThrow();
        jdbc.update("""
                UPDATE submission_grading_jobs SET request_payload = ?::jsonb, grade = ?::jsonb,
                    terminal = FALSE, acknowledged = FALSE, deadline_at = now() + interval '2 hours',
                    next_poll_at = now(), lease_token = NULL, lease_until = NULL WHERE submission_id = ?
                """, json.writeValueAsString(request.newAttempt()), json.writeValueAsString(
                new SubmissionGrade(SubmissionGrade.State.QUEUED, null, null)), submissionId);
    }

    static SubmissionGrade failed(String code, boolean retryable) {
        return new SubmissionGrade(SubmissionGrade.State.FAILED, null, new SubmissionGrade.Error(code, retryable));
    }

    record Claim(Long id, UUID token, RunnerSubmission.Request request, boolean acknowledged, Instant deadline,
                 Map<String, String> frozenSuites) {}
}
