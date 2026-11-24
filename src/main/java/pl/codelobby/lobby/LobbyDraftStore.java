package pl.codelobby.lobby;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Optional;

@Repository
class LobbyDraftStore {
    private static final TypeReference<List<LobbyRunRequest.File>> FILES = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    LobbyDraftStore(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    void open(long taskId, long userId, List<LobbyRunRequest.File> files) {
        jdbc.update("""
                INSERT INTO lobby_task_drafts (lobby_task_id, user_id, files)
                VALUES (?, ?, ?::jsonb) ON CONFLICT DO NOTHING
                """, taskId, userId, json.writeValueAsString(files));
    }

    Optional<Draft> find(long taskId, long userId) {
        return jdbc.query("""
                SELECT user_id, revision, files FROM lobby_task_drafts WHERE lobby_task_id = ? AND user_id = ?
                """, (row, index) -> new Draft(row.getLong(1), row.getLong(2), json.readValue(row.getString(3), FILES)),
                taskId, userId).stream().findFirst();
    }

    boolean save(long taskId, long userId, long revision, List<LobbyRunRequest.File> files) {
        return jdbc.update("""
                UPDATE lobby_task_drafts SET files = ?::jsonb, revision = revision + 1
                WHERE lobby_task_id = ? AND user_id = ? AND revision = ?
                """, json.writeValueAsString(files), taskId, userId, revision) == 1;
    }

    List<Draft> unsubmitted(long taskId) {
        return jdbc.query("""
                SELECT d.user_id, d.revision, d.files FROM lobby_task_drafts d
                WHERE d.lobby_task_id = ? AND NOT EXISTS (
                    SELECT 1 FROM lobby_submissions s WHERE s.lobby_task_id = d.lobby_task_id AND s.user_id = d.user_id
                )
                """, (row, index) -> new Draft(row.getLong(1), row.getLong(2), json.readValue(row.getString(3), FILES)),
                taskId);
    }

    void remove(long taskId, long userId) {
        jdbc.update("DELETE FROM lobby_task_drafts WHERE lobby_task_id = ? AND user_id = ?", taskId, userId);
    }

    record Draft(long userId, long revision, List<LobbyRunRequest.File> files) {}
}
