package pl.codelobby;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The migrations after V33 run on a database people already use: nothing is lost, old rows get defaults. */
@Testcontainers
class MigrationsOnExistingDataIntegrationTest {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @BeforeEach
    void aDatabaseInUse() throws SQLException {
        flyway(null).clean();
        flyway("33").migrate();
        execute("""
                INSERT INTO app_users(id,email,password_hash) VALUES (1,'host@example.com','hash'),(2,'student@example.com','hash');
                INSERT INTO tasks(id,title,description,type,author_id) VALUES (1,'Task','Description','CUSTOM',1);
                INSERT INTO lobbies(id,name,join_code,status,host_id,duration_minutes)
                    VALUES (1,'Waiting','ABCD2345','WAITING',1,120),(2,'Finished','PQRZ6789','FINISHED',1,5);
                INSERT INTO lobby_members(lobby_id,user_id,role)
                    VALUES (1,1,'HOST'),(1,2,'PARTICIPANT'),(2,1,'HOST'),(2,2,'PARTICIPANT');
                INSERT INTO lobby_languages(lobby_id,language) VALUES (1,'JAVA'),(2,'JAVA');
                INSERT INTO lobby_tasks(id,lobby_id,task_id,position,title_snapshot,description_snapshot)
                    VALUES (1,1,1,0,'Task','Description'),(2,2,1,0,'Task','Description');
                INSERT INTO lobby_task_files(lobby_task_id,language,path,file_type,content)
                    VALUES (1,'JAVA','Solution.java','EDITABLE',''),(2,'JAVA','Solution.java','EDITABLE','');
                INSERT INTO lobby_submissions(id,lobby_task_id,user_id,submitted_at,files) VALUES (1,2,2,now(),'[]');
                INSERT INTO auth_sessions(id,user_id,token_hash,created_at,last_used_at,expires_at)
                    VALUES (1,1,'hash',now(),now(),now() + interval '30 days');
                """);
        flyway(null).migrate();
    }

    @Test
    void sessionsMayLastFourHoursAndOldOnesKeepTheirLength() throws SQLException {
        assertEquals(List.of("120", "5"), strings("SELECT duration_minutes FROM lobbies ORDER BY id"));
        execute("UPDATE lobbies SET duration_minutes = 240 WHERE id = 1");
        assertThrows(SQLException.class, () -> execute("UPDATE lobbies SET duration_minutes = 241 WHERE id = 1"));
        assertThrows(SQLException.class, () -> execute("UPDATE lobbies SET duration_minutes = 4 WHERE id = 1"));
    }

    @Test
    void aWaitingLobbyTakesItsContentsAlongAndOneWithWorkStays() throws SQLException {
        execute("DELETE FROM lobbies WHERE id = 1");
        for (String table : List.of("lobbies", "lobby_languages", "lobby_tasks", "lobby_task_files", "lobby_submissions")) {
            assertEquals(List.of("1"), strings("SELECT count(*) FROM " + table), table);
        }
        assertEquals(List.of("2"), strings("SELECT count(*) FROM lobby_members"));
        assertThrows(SQLException.class, () -> execute("DELETE FROM lobbies WHERE id = 2"));
        assertEquals(List.of("Finished"), strings("SELECT name FROM lobbies"));
    }

    @Test
    void noTaskIsDeletedByTheMigration() throws SQLException {
        assertEquals(List.of("1"), strings("SELECT count(*) FROM tasks WHERE deleted_at IS NULL"));
    }

    @Test
    void peopleStaySignedInOnDevicesWithoutAName() throws SQLException {
        assertEquals(List.of("hash"), strings(
                "SELECT token_hash FROM auth_sessions WHERE device IS NULL AND revoked_at IS NULL AND expires_at > now()"));
    }

    @Test
    void providersAccountsWaitForTheNextSignIn() throws SQLException {
        assertEquals(List.of("0"), strings("SELECT count(*) FROM user_identities"));
        execute("INSERT INTO user_identities(user_id,provider,subject,created_at,last_used_at) VALUES (1,'GOOGLE','g-1',now(),now())");
        // One account here for one there, and one of each provider for an account.
        for (String second : List.of("(2,'GOOGLE','g-1',now(),now())", "(1,'GOOGLE','g-2',now(),now())",
                "(2,'FACEBOOK','1',now(),now())", "(2,'GITHUB',' ',now(),now())")) {
            assertThrows(SQLException.class, () -> execute(
                    "INSERT INTO user_identities(user_id,provider,subject,created_at,last_used_at) VALUES " + second), second);
        }
        execute("INSERT INTO user_identities(user_id,provider,subject,created_at,last_used_at) VALUES (2,'GITHUB','g-1',now(),now())");
    }

    private static Flyway flyway(String target) {
        var configuration = Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration").cleanDisabled(false);
        if (target != null) configuration.target(target);
        return configuration.load();
    }

    private static void execute(String sql) throws SQLException {
        try (Connection connection = postgres.createConnection(""); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static List<String> strings(String sql) throws SQLException {
        try (Connection connection = postgres.createConnection(""); Statement statement = connection.createStatement();
             ResultSet results = statement.executeQuery(sql)) {
            List<String> values = new ArrayList<>();
            while (results.next()) values.add(results.getString(1));
            return values;
        }
    }
}
