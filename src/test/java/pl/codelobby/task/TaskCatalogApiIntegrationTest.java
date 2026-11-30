package pl.codelobby.task;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import pl.codelobby.auth.JwtService;
import pl.codelobby.auth.User;
import pl.codelobby.auth.UserRepository;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"DB_PASSWORD=unused", "spring.jpa.open-in-view=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class TaskCatalogApiIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired TaskRepository tasks;
    @Autowired TagRepository tags;
    @Autowired JwtService jwt;
    User author, other;
    String token, otherToken;
    Task binary, arrays, own, foreign;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE app_users, tags CASCADE");
        author = users.saveAndFlush(new User("catalog@example.test", "hash"));
        other = users.saveAndFlush(new User("other@example.test", "hash"));
        token = jwt.generateAccessToken(author);
        otherToken = jwt.generateAccessToken(other);
        Tag search = tags.saveAndFlush(new Tag("Search", "search"));
        binary = task(42, "Binary search", TaskDifficulty.MEDIUM, author, search);
        arrays = task(7, "Array sum", TaskDifficulty.EASY, other, null);
        own = task(null, "Private binary search", null, author, search);
        foreign = task(null, "Foreign binary search", null, other, search);
    }

    @Test
    void filtersOfficialCatalogByNumberTitleTypoAndCombinedFilters() throws Exception {
        assertEquals(List.of(arrays.getId(), binary.getId()), ids(read("/api/tasks", token)));
        for (String query : List.of("42", "  BiNaRy  ", "binry")) {
            assertEquals(List.of(binary.getId()), ids(mvc.perform(get("/api/tasks")
                            .header("Authorization", "Bearer " + token).param("query", query))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()));
        }
        String filtered = mvc.perform(get("/api/tasks").header("Authorization", "Bearer " + token)
                        .param("query", "binary").param("difficulty", "MEDIUM").param("tag", "search"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.page.totalElements").value(1))
                .andReturn().getResponse().getContentAsString();
        assertEquals(List.of(binary.getId()), ids(filtered));
        mvc.perform(get("/api/tasks").header("Authorization", "Bearer " + token)
                        .param("query", "999999999999999999999999999999999"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content").isEmpty());
        mvc.perform(get("/api/tasks").header("Authorization", "Bearer " + token)
                        .param("difficulty", "EASY").param("tag", "search"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content").isEmpty());
    }

    @Test
    void paginatesFromZeroWithStableOrderAndAcceptsBoundarySizes() throws Exception {
        mvc.perform(get("/api/tasks").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.page.number").value(0))
                .andExpect(jsonPath("$.page.size").value(20));
        mvc.perform(get("/api/tasks").header("Authorization", "Bearer " + token)
                        .param("page", "1").param("size", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].id").value(binary.getId()))
                .andExpect(jsonPath("$.page.totalElements").value(2));
        mvc.perform(get("/api/tasks").header("Authorization", "Bearer " + token)
                        .param("page", "20").param("size", "100"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content").isEmpty())
                .andExpect(jsonPath("$.page.totalElements").value(2));
    }

    @ParameterizedTest
    @ValueSource(strings = {"page=-1", "size=0", "size=101", "page=no", "size=no",
            "difficulty=UNKNOWN", "page=2147483647&size=100"})
    void rejectsInvalidPaginationAndFilters(String query) throws Exception {
        mvc.perform(get("/api/tasks?" + query).header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").isNotEmpty());
    }

    @Test
    void scopesPrivateListsAndDetailsToTheAuthenticatedAuthor() throws Exception {
        assertEquals(List.of(own.getId()), ids(read("/api/tasks/mine", token)));
        assertEquals(List.of(foreign.getId()), ids(read("/api/tasks/mine", otherToken)));
        read("/api/tasks/" + binary.getId(), otherToken);
        read("/api/tasks/" + own.getId(), token);
        mvc.perform(get("/api/tasks/" + own.getId()).header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("TASK_ACCESS_DENIED"));
        mvc.perform(get("/api/tasks/" + Long.MAX_VALUE).header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
        mvc.perform(get("/api/tasks/not-an-id").header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        for (String path : List.of("/api/tasks", "/api/tasks/mine", "/api/tasks/" + binary.getId())) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void returnsOnlySafeDtosWithoutMutatingTasksOrFiles() throws Exception {
        var before = jdbc.queryForList("SELECT * FROM task_files ORDER BY id");
        var tasksBefore = jdbc.queryForList("SELECT * FROM tasks ORDER BY id");
        for (String path : List.of("/api/tasks", "/api/tasks/mine", "/api/tasks/" + own.getId())) {
            String json = read(path, token);
            for (String secret : List.of("private-source-913", "HiddenTests.java", "HIDDEN_TEST", "passwordHash", "author")) {
                assertFalse(json.contains(secret), path + " leaked " + secret);
            }
            if (path.endsWith(own.getId().toString())) {
                Map<String, Object> dto = JsonPath.read(json, "$");
                assertEquals(Set.of("id", "catalogNumber", "title", "description", "difficulty", "tags", "languages"), dto.keySet());
            }
        }
        assertEquals(tasksBefore, jdbc.queryForList("SELECT * FROM tasks ORDER BY id"));
        assertEquals(before, jdbc.queryForList("SELECT * FROM task_files ORDER BY id"));
    }

    private Task task(Integer number, String title, TaskDifficulty difficulty, User owner, Tag tag) {
        Task task = new Task(number, title, "Description", number == null ? TaskType.CUSTOM : TaskType.OFFICIAL, difficulty, owner);
        if (tag != null) task.addTag(tag);
        TaskLanguage java = task.addLanguage(ProgrammingLanguage.JAVA);
        java.addFile("src/Solution.java", TaskFileType.EDITABLE, "// TODO");
        java.addFile("tests/HiddenTests.java", TaskFileType.HIDDEN_TEST, "private-source-913");
        return tasks.saveAndFlush(task);
    }

    private String read(String path, String bearer) throws Exception {
        return mvc.perform(get(path).header("Authorization", "Bearer " + bearer))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private List<Long> ids(String json) {
        List<Number> values = JsonPath.read(json, "$.content[*].id");
        return values.stream().map(Number::longValue).toList();
    }
}
