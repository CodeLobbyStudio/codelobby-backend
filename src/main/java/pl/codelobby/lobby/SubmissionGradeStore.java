package pl.codelobby.lobby;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import pl.codelobby.lobby.dto.LobbyRunRequest;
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

    SubmissionGradeStore(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    void enqueue(Long submissionId, LobbyTask task, List<LobbyRunRequest.File> files) {
        RunnerSubmission.Request request = null;
        var grade = new SubmissionGrade(SubmissionGrade.State.QUEUED, null, null);
        try {
            request = RunnerSubmission.prepare(task, files);
        } catch (IllegalArgumentException exception) {
            grade = failed(exception.getMessage(), false);
        }
        jdbc.update("""
                INSERT INTO submission_grading_jobs (submission_id, request_payload, grade, terminal, grading_integrity)
                VALUES (?, ?::jsonb, ?::jsonb, ?, 'EXTERNAL_COMPARISON') ON CONFLICT (submission_id) DO NOTHING
                """, submissionId, request == null ? null : json.writeValueAsString(request),
                json.writeValueAsString(grade), grade.state() == SubmissionGrade.State.FAILED);
    }

    Optional<SubmissionGrade> find(Long submissionId) {
        return jdbc.query("SELECT grade, grading_integrity FROM submission_grading_jobs WHERE submission_id = ?",
                (rows, index) -> "EXTERNAL_COMPARISON".equals(rows.getString(2))
                        ? json.readValue(rows.getString(1), SubmissionGrade.class)
                        : failed("LEGACY_GRADING_UNVERIFIED", false), submissionId)
                .stream().findFirst();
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
        jdbc.update("""
                UPDATE submission_grading_jobs SET grade = ?::jsonb, terminal = ?, acknowledged = ?,
                    next_poll_at = now() + (? * interval '1 second'), lease_token = NULL, lease_until = NULL
                WHERE submission_id = ? AND lease_token = ?
                """, json.writeValueAsString(grade), terminal, acknowledged, delaySeconds, claim.id(), claim.token());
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
                    terminal = FALSE, acknowledged = FALSE, deadline_at = now() + interval '10 minutes',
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
