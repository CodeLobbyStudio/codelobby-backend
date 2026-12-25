package pl.codelobby.lobby;

import jakarta.validation.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import pl.codelobby.auth.TestAccounts;
import pl.codelobby.auth.UserRepository;
import tools.jackson.databind.json.JsonMapper;

import java.io.OutputStream;
import java.io.PrintStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Tasks and finished sessions put on the test accounts from a file. */
@SpringBootTest(properties = "DB_PASSWORD=unused")
@ActiveProfiles("test")
@Testcontainers
class ShowLobbyIntegrationTest {

    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    private static final String PLAN = """
            {"tasks": [{"title": "Suma", "description": "Dodaj.", "difficulty": "EASY", "languages": [{"language": "JAVA",
              "files": [{"path": "src/Solution.java", "type": "EDITABLE", "content": "public class Solution {}"},
                {"path": "tests/PublicTests.java", "type": "VISIBLE_TEST", "content": "public class PublicTests {}"}],
              "javaPublicTests": {"mainClass": "PublicTests", "testIds": ["a"], "method":
                {"className": "Solution", "methodName": "suma", "parameterTypes": ["int"], "returnType": "int"}}}]}],
             "sessions": [{"name": "Kolokwium", "minutes": 30, "tasks": [0], "solutions": [
               {"participant": 1, "task": 0, "files": [{"path": "src/Solution.java", "content": "// oddane"}], "unfinished": false},
               {"participant": %d, "task": 0, "files": [{"path": "src/Solution.java", "content": "// szkic"}], "unfinished": true}]}]}
            """;
    private static final PrintStream NOWHERE = new PrintStream(OutputStream.nullOutputStream());

    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired TestAccounts accounts;
    @Autowired LobbyFlowService flow;
    @Autowired ShowLobby show;
    @Autowired JsonMapper json;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE app_users RESTART IDENTITY CASCADE");
    }

    @Test
    void playsTheSessionToItsEndAndLeavesTheGradingToTheServer() {
        accounts.create(2);
        show.play(plan(2), NOWHERE);

        long host = users.findByEmail(TestAccounts.HOST).orElseThrow().getId();
        var lobby = flow.listForMember(host).getFirst();
        assertEquals("Kolokwium", lobby.name());
        var details = flow.details(lobby.id(), host);
        assertEquals(LobbyStatus.FINISHED, details.status());
        assertTrue(details.evaluationRequested());
        assertFalse(details.resultsPublished());
        // The one left in the editor was handed in by the end of the session.
        assertEquals(List.of("// oddane", "// szkic"), flow.listSubmissions(lobby.id(), host).stream()
                .map(item -> flow.submissionReview(lobby.id(), item.id(), host).files().getFirst().content())
                .sorted().toList());
    }

    @Test
    void aSecondTimeLeavesWhatIsThere() {
        accounts.create(2);
        show.play(plan(2), NOWHERE);
        show.play(plan(2), NOWHERE);

        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM tasks", Long.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM lobbies", Long.class));
    }

    @Test
    void onlyTestAccountsTakePartAndABadPlanIsRefusedWhole() {
        assertThrows(IllegalStateException.class, () -> show.play(plan(2), NOWHERE));
        accounts.create(2);
        assertThrows(ConstraintViolationException.class, () -> show.play(plan(20), NOWHERE));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM tasks", Long.class));
    }

    private ShowLobby.Plan plan(int second) {
        return json.readValue(PLAN.formatted(second), ShowLobby.Plan.class);
    }
}
