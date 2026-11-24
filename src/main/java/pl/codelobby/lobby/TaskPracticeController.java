package pl.codelobby.lobby;

import jakarta.validation.Valid;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.lobby.dto.LobbyRunResponse;
import pl.codelobby.lobby.dto.LobbyWorkspaceResponse;
import pl.codelobby.task.JavaMethod;
import pl.codelobby.task.JavaPublicTests;
import pl.codelobby.task.ProgrammingLanguage;
import pl.codelobby.task.TaskFileType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequestMapping("/api/tasks/practice/sum")
public class TaskPracticeController {

    // Bump this when the shipped starter files or public tests change.
    private static final String VERSION = "practice-sum-v3-isolated";
    private static final List<PublicTest> PUBLIC_TESTS = List.of(
            new PublicTest("positive", "Liczby dodatnie", "[1, 2, 3]", "6"),
            new PublicTest("empty", "Pusta tablica", "[]", "0"));
    private static final JavaPublicTests SUITE = new JavaPublicTests("PublicTests",
            PUBLIC_TESTS.stream().map(PublicTest::testId).toList(),
            new JavaMethod("Solution", "sum", List.of("int[]"), "int"));

    private final RunnerClient runner;
    private final List<RunnerClient.SourceFile> files = List.of(
            source("src/Solution.java", TaskFileType.EDITABLE),
            source("src/Accumulator.java", TaskFileType.EDITABLE),
            source("src/Example.java", TaskFileType.READ_ONLY),
            source("tests/PublicTests.java", TaskFileType.VISIBLE_TEST));

    public TaskPracticeController(RunnerClient runner) {
        this.runner = runner;
    }

    @GetMapping("/workspace")
    public PracticeWorkspace workspace() {
        var visibleFiles = files.stream()
                .filter(file -> file.type() == TaskFileType.EDITABLE || file.type() == TaskFileType.READ_ONLY)
                .map(file -> new LobbyWorkspaceResponse.File(file.path(), file.type(), file.content()))
                .toList();
        return new PracticeWorkspace(VERSION, "Suma elementów",
                "Uzupełnij statyczną metodę sum(int[] values), która zwraca sumę liczb. Dla pustej tablicy zwróć 0.",
                ProgrammingLanguage.JAVA, visibleFiles, PUBLIC_TESTS);
    }

    @PostMapping("/run")
    public LobbyRunResponse run(@Valid @RequestBody LobbyRunRequest request) {
        return runner.run(RunnerClient.Run.prepare(VERSION, files, SUITE, request));
    }

    private static RunnerClient.SourceFile source(String path, TaskFileType role) {
        try {
            var resource = new ClassPathResource("practice/sum/" + path);
            return new RunnerClient.SourceFile(path, role, resource.getContentAsString(StandardCharsets.UTF_8));
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to load practice task file " + path, exception);
        }
    }

    public record PracticeWorkspace(String taskVersionId, String title, String description, ProgrammingLanguage language,
                                    List<LobbyWorkspaceResponse.File> files, List<PublicTest> publicTests) {
    }

    public record PublicTest(String testId, String title, String input, String expectedOutput) {
    }
}
