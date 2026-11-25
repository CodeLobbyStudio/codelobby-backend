package pl.codelobby.lobby;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import pl.codelobby.lobby.dto.LobbyDetailsResponse.TaskProgress;

import java.util.HashMap;
import java.util.Map;

@Repository
class LobbyTaskProgressRepository {
    private final JdbcTemplate jdbc;

    LobbyTaskProgressRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void markOpened(Long lobbyTaskId, Long userId) {
        jdbc.update("""
                INSERT INTO lobby_task_openings (lobby_task_id, user_id)
                VALUES (?, ?)
                ON CONFLICT (lobby_task_id, user_id) DO NOTHING
                """, lobbyTaskId, userId);
    }

    Map<Long, Map<Long, TaskProgress>> findForLobby(Long lobbyId) {
        return jdbc.query("""
                SELECT progress.user_id, tasks.task_id, bool_or(progress.submitted) AS submitted
                FROM lobby_tasks tasks
                JOIN (
                    SELECT lobby_task_id, user_id, false AS submitted FROM lobby_task_openings
                    UNION ALL
                    SELECT lobby_task_id, user_id, true AS submitted FROM lobby_submissions
                ) progress ON progress.lobby_task_id = tasks.id
                WHERE tasks.lobby_id = ?
                GROUP BY progress.user_id, tasks.task_id
                """, rows -> {
            Map<Long, Map<Long, TaskProgress>> progress = new HashMap<>();
            while (rows.next()) {
                progress.computeIfAbsent(rows.getLong("user_id"), ignored -> new HashMap<>())
                        .put(rows.getLong("task_id"), rows.getBoolean("submitted")
                                ? TaskProgress.SUBMITTED : TaskProgress.OPENED);
            }
            return progress;
        }, lobbyId);
    }
}
