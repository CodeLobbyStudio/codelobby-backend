package pl.codelobby.task;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import pl.codelobby.auth.JwtService;
import pl.codelobby.auth.User;
import pl.codelobby.auth.UserRepository;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.lobby.Lobby;
import pl.codelobby.lobby.LobbyFlowService;
import pl.codelobby.lobby.LobbyJoinCodeService;
import pl.codelobby.task.dto.CreateTaskRequest;
import pl.codelobby.task.dto.TaskFileRequest;
import pl.codelobby.task.dto.TaskLanguageRequest;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** What an author does with tasks they already have: deleting one, copying it, finding it by its title. */
@SpringBootTest(properties = {"DB_PASSWORD=unused", "spring.jpa.open-in-view=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class TaskLifecycleIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired JwtService jwt;
    @Autowired TaskService tasks;
    @Autowired TaskRepository taskRows;
    @Autowired LobbyJoinCodeService lobbies;
    @Autowired LobbyFlowService flow;
    @Autowired TransactionTemplate transactions;
    User author, other;

    @BeforeEach
    void setUp() {
        // No RESTART IDENTITY: every test gets fresh user ids, so request budgets never carry over.
        jdbc.execute("TRUNCATE app_users, tags CASCADE");
        author = users.saveAndFlush(new User("author-life@example.test", "hash"));
        other = users.saveAndFlush(new User("other-life@example.test", "hash"));
    }

    // Deleting

    @Test
    void aDeletedTaskIsNowhereToBeFound() throws Exception {
        long kept = task(author, "Kept");
        long gone = task(author, "Gone");

        as(author, delete("/api/tasks/{id}", gone)).andExpect(status().isNoContent()).andExpect(content().string(""));

        as(author, get("/api/tasks/mine")).andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].id").value(kept));
        for (var request : List.of(get("/api/tasks/{id}", gone), get("/api/tasks/{id}/edit", gone),
                put("/api/tasks/{id}", gone).contentType(MediaType.APPLICATION_JSON).content(body("Back")),
                delete("/api/tasks/{id}", gone))) {
            as(author, request).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
        }
        as(author, post("/api/lobbies").contentType(MediaType.APPLICATION_JSON).content("""
                {"name":"New","taskIds":[%d,%d],"allowedLanguages":["JAVA"],"maxParticipants":5,"durationMinutes":30}
                """.formatted(kept, gone)))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM lobbies", Integer.class));
        // Someone else learns no more than about a task that never was.
        as(other, delete("/api/tasks/{id}", gone)).andExpect(status().isNotFound());
    }

    @Test
    void anOfficialTaskItsAuthorDeletesLeavesTheCatalog() throws Exception {
        long id = taskRows.saveAndFlush(new Task(7, "Binary Search", "Description", TaskType.OFFICIAL,
                TaskDifficulty.EASY, author)).getId();
        as(other, get("/api/tasks").param("query", "binary")).andExpect(jsonPath("$.page.totalElements").value(1));

        as(author, delete("/api/tasks/{id}", id)).andExpect(status().isNoContent());

        as(other, get("/api/tasks")).andExpect(jsonPath("$.page.totalElements").value(0));
        as(other, get("/api/tasks").param("query", "binary")).andExpect(jsonPath("$.page.totalElements").value(0));
        as(other, get("/api/tasks/{id}", id)).andExpect(status().isNotFound());
    }

    @Test
    void onlyTheAuthorDeletesATask() throws Exception {
        long id = task(author, "Mine");
        mvc.perform(delete("/api/tasks/{id}", id)).andExpect(status().isUnauthorized());
        as(other, delete("/api/tasks/{id}", id)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TASK_ACCESS_DENIED"));
        as(author, delete("/api/tasks/{id}", Long.MAX_VALUE)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
        as(author, get("/api/tasks/{id}", id)).andExpect(status().isOk());
    }

    @Test
    void lobbiesMadeWithADeletedTaskWorkToTheEnd() throws Exception {
        long id = task(author, "Used");
        Lobby lobby = lobbies.createLobby("Session", author, List.of(id), Set.of(ProgrammingLanguage.JAVA), 5, 30);
        flow.join(other, lobby.getJoinCode());

        as(author, delete("/api/tasks/{id}", id)).andExpect(status().isNoContent());

        flow.start(lobby.getId(), author.getId());
        as(other, get("/api/lobbies/{id}", lobby.getId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.tasks[0].taskId").value(id))
                .andExpect(jsonPath("$.tasks[0].title").value("Used"));
        as(other, post("/api/lobbies/{lobby}/tasks/{task}/workspace", lobby.getId(), id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Used"))
                .andExpect(jsonPath("$.files[0].content").value("class Solution {}"));
        flow.finish(lobby.getId(), author.getId());
        as(author, get("/api/lobbies/{id}", lobby.getId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.participantProgress[0].tasks['" + id + "']").value("OPENED"));
    }

    @Test
    void theCopyOfOnesDataSaysWhichTasksWereDeleted() throws Exception {
        task(author, "Kept");
        long gone = task(author, "Gone");
        tasks.deleteTask(gone, author.getId());

        as(author, get("/api/users/me/export")).andExpect(status().isOk())
                .andExpect(jsonPath("$.tasks.length()").value(2))
                .andExpect(jsonPath("$.tasks[0].deletedAt").isEmpty())
                .andExpect(jsonPath("$.tasks[1].title").value("Gone"))
                .andExpect(jsonPath("$.tasks[1].deletedAt").isNotEmpty());
    }

    @Test
    void anEditThatWaitedForTheDeletionDoesNotBringTheTaskBack() throws Exception {
        long id = task(author, "Task");
        assertEquals("TASK_NOT_FOUND", during(() -> tasks.deleteTask(id, author.getId()),
                () -> tasks.updateTask(id, author.getId(), request("Back"))));
        assertTrue(taskRows.findById(id).orElseThrow().isDeleted());
        assertEquals("Task", taskRows.findById(id).orElseThrow().getTitle());
    }

    // Copying

    @Test
    void aCopyHasEverythingTheOriginalHasAndALifeOfItsOwn() throws Exception {
        var method = new JavaMethod("Solution", "sum", List.of("int[]"), "int");
        long id = tasks.createTask(author.getId(), new CreateTaskRequest("Suma", "Opis zażółć", TaskDifficulty.HARD, List.of(
                new TaskLanguageRequest(ProgrammingLanguage.JAVA, List.of(
                        new TaskFileRequest("src/Solution.java", TaskFileType.EDITABLE, "class Solution {}"),
                        new TaskFileRequest("src/Helper.java", TaskFileType.READ_ONLY, "class Helper {}"),
                        new TaskFileRequest("tests/PublicTests.java", TaskFileType.VISIBLE_TEST, "class PublicTests {}"),
                        new TaskFileRequest("tests/HiddenTests.java", TaskFileType.HIDDEN_TEST, "class HiddenTests {}")),
                        new JavaPublicTests("PublicTests", List.of("p1"), method),
                        new JavaPublicTests("HiddenTests", List.of("h1", "h2"), method),
                        List.of(new JavaReference("Słaby", false, List.of(new JavaReference.File("src/Solution.java", "// slow"))),
                                new JavaReference("Dobry", true, List.of(new JavaReference.File("src/Solution.java", "// fast"))))),
                new TaskLanguageRequest(ProgrammingLanguage.CPP, List.of(
                        new TaskFileRequest("main.cpp", TaskFileType.EDITABLE, "// cpp"),
                        new TaskFileRequest("tests.cpp", TaskFileType.HIDDEN_TEST, "// tests"))))));
        jdbc.update("INSERT INTO tags(name, slug) VALUES ('Tablice', 'tablice')");
        jdbc.update("INSERT INTO task_tags(task_id, tag_id) SELECT ?, id FROM tags", id);

        var created = as(author, post("/api/tasks/{id}/duplicate", id)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.length()").value(1));
        long copy = JsonPath.<Number>read(json(created), "$.id").longValue();

        assertNotEquals(id, copy);
        var original = tasks.getTaskForEdit(id, author.getId());
        var copied = tasks.getTaskForEdit(copy, author.getId());
        assertEquals("Suma (kopia)", copied.title());
        assertEquals(original.description(), copied.description());
        assertEquals(TaskDifficulty.HARD, copied.difficulty());
        assertEquals(original.languages(), copied.languages());
        as(author, get("/api/tasks/{id}", copy)).andExpect(jsonPath("$.tags[0].slug").value("tablice"))
                .andExpect(jsonPath("$.catalogNumber").isEmpty());

        // Changing or deleting one leaves the other as it is.
        tasks.updateTask(copy, author.getId(), request("Inna"));
        tasks.deleteTask(copy, author.getId());
        assertEquals(original, tasks.getTaskForEdit(id, author.getId()));
    }

    @Test
    void copiesAreNumberedAmongTheAuthorsTasksThatAreNotDeleted() throws Exception {
        long id = task(author, "Suma");
        task(other, "Suma (kopia)");
        assertEquals("Suma (kopia)", titleOf(tasks.duplicateTask(id, author.getId())));
        long second = tasks.duplicateTask(id, author.getId());
        assertEquals("Suma (kopia 2)", titleOf(second));
        assertEquals("Suma (kopia 3)", titleOf(tasks.duplicateTask(id, author.getId())));
        // A deleted copy gives its title back.
        tasks.deleteTask(second, author.getId());
        assertEquals("Suma (kopia 2)", titleOf(tasks.duplicateTask(id, author.getId())));
    }

    @Test
    void aCopyOfALongTitleStillFits() {
        String title = "x".repeat(200);
        long id = task(author, title);
        assertEquals("x".repeat(192) + " (kopia)", titleOf(tasks.duplicateTask(id, author.getId())));
        assertEquals("x".repeat(190) + " (kopia 2)", titleOf(tasks.duplicateTask(id, author.getId())));
        // The cut never leaves a space before the suffix or half a character.
        assertEquals("a".repeat(191) + " (kopia)", TaskService.copyTitle("a".repeat(191) + " " + "b".repeat(8), Set.of()));
        assertEquals("a".repeat(191) + " (kopia)", TaskService.copyTitle("a".repeat(191) + "😀" + "b".repeat(7), Set.of()));
    }

    @Test
    void onlyTheAuthorCopiesATask() throws Exception {
        long id = task(author, "Mine");
        mvc.perform(post("/api/tasks/{id}/duplicate", id)).andExpect(status().isUnauthorized());
        as(other, post("/api/tasks/{id}/duplicate", id)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TASK_ACCESS_DENIED"));
        as(author, post("/api/tasks/{id}/duplicate", Long.MAX_VALUE)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
        tasks.deleteTask(id, author.getId());
        as(author, post("/api/tasks/{id}/duplicate", id)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM tasks", Integer.class));
    }

    @Test
    void anOfficialTasksCopyIsTheAuthorsOwn() {
        long id = taskRows.saveAndFlush(new Task(7, "Binary Search", "Description", TaskType.OFFICIAL,
                TaskDifficulty.EASY, author)).getId();
        Task copy = taskRows.findById(tasks.duplicateTask(id, author.getId())).orElseThrow();
        assertEquals(TaskType.CUSTOM, copy.getType());
        assertNull(copy.getCatalogNumber());
    }

    @Test
    void twoCopiesAskedForAtOnceGetTwoTitles() throws Exception {
        long id = task(author, "Suma");
        assertEquals("OK", during(() -> tasks.duplicateTask(id, author.getId()),
                () -> tasks.duplicateTask(id, author.getId())));
        assertEquals(Set.of("Suma", "Suma (kopia)", "Suma (kopia 2)"), taskRows.findTitlesOf(author.getId()));
    }

    // Finding by title

    @Test
    void findsTheAuthorsTasksByAPartOfTheTitle() throws Exception {
        task(author, "Żółw i zając");
        task(author, "Zolwie");
        task(author, "ŁAŃCUCH znaków");
        task(other, "Żółw kogoś innego");
        tasks.deleteTask(task(author, "Żółw usunięty"), author.getId());
        taskRows.saveAndFlush(new Task(7, "Żółw z katalogu", "Description", TaskType.OFFICIAL, TaskDifficulty.EASY, author));

        // The case and Polish letters do not matter, on either side; the newest come first.
        for (String title : List.of("żółw", "ZOLW", "ólw", "  Żół ", "zo\u0301łw")) {
            assertEquals(List.of("Zolwie", "Żółw i zając"), found(title), title);
        }
        assertEquals(List.of("ŁAŃCUCH znaków"), found("lancuch ZNAKÓW"));
        assertEquals(List.of(), found("żółwik"));
        // Nothing to look for: every task, as without the parameter.
        for (String title : List.of("", "   ")) assertEquals(3, found(title).size());
        assertEquals(3, found(null).size());
    }

    @Test
    void charactersWithAMeaningInPatternsAreLookedForAsTheyAre() throws Exception {
        task(author, "100% testów");
        task(author, "snake_case");
        task(author, "C:\\dane");
        task(author, "Zwykłe");

        assertEquals(List.of("100% testów"), found("%"));
        assertEquals(List.of("snake_case"), found("_"));
        assertEquals(List.of("C:\\dane"), found("\\"));
        assertEquals(List.of("snake_case"), found("E_C"));
        assertEquals(List.of(), found("s%e"));
    }

    @Test
    void foundTasksComeInPages() throws Exception {
        for (int number = 1; number <= 5; number++) task(author, "Pętla " + number);
        task(author, "Inne");
        as(author, get("/api/tasks/mine").param("title", "petla").param("page", "1").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.content[0].title").value("Pętla 3"))
                .andExpect(jsonPath("$.content[1].title").value("Pętla 2"))
                .andExpect(jsonPath("$.page.number").value(1))
                .andExpect(jsonPath("$.page.totalElements").value(5))
                .andExpect(jsonPath("$.page.totalPages").value(3));
        as(author, get("/api/tasks/mine").param("title", "x".repeat(201))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    private List<String> found(String title) throws Exception {
        var request = get("/api/tasks/mine");
        if (title != null) request.param("title", title);
        return JsonPath.read(json(as(author, request).andExpect(status().isOk())), "$.content[*].title");
    }

    private String titleOf(long id) {
        return taskRows.findById(id).orElseThrow().getTitle();
    }

    private long task(User owner, String title) {
        return tasks.createTask(owner.getId(), request(title));
    }

    private static CreateTaskRequest request(String title) {
        return new CreateTaskRequest(title, "Description", TaskDifficulty.EASY, List.of(
                new TaskLanguageRequest(ProgrammingLanguage.JAVA, List.of(
                        new TaskFileRequest("src/Solution.java", TaskFileType.EDITABLE, "class Solution {}"),
                        new TaskFileRequest("tests/HiddenTests.java", TaskFileType.HIDDEN_TEST, "class HiddenTests {}")))));
    }

    private static String body(String title) {
        return """
                {"title":"%s","description":"Description","languages":[{"language":"JAVA","files":[
                  {"path":"src/Solution.java","type":"EDITABLE","content":""},
                  {"path":"tests/HiddenTests.java","type":"HIDDEN_TEST","content":""}]}]}
                """.formatted(title);
    }

    private ResultActions as(User user, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer " + jwt.generateAccessToken(user)));
    }

    private static String json(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /** The second change is asked for while the first one's transaction is still open, and waits for it. */
    private String during(Runnable first, Runnable second) throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            var waiting = transactions.execute(status -> {
                first.run();
                var asked = pool.submit(() -> {
                    try {
                        second.run();
                        return "OK";
                    } catch (ApiException refused) {
                        return refused.getCode();
                    }
                });
                assertThrows(TimeoutException.class, () -> asked.get(400, TimeUnit.MILLISECONDS));
                return asked;
            });
            return waiting.get(20, TimeUnit.SECONDS);
        }
    }
}
