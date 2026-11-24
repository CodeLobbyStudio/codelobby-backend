package pl.codelobby.lobby;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.task.ProgrammingLanguage;
import pl.codelobby.task.TaskFileType;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class TaskPracticeControllerTest {
    private final RunnerClient runner = mock(RunnerClient.class);
    private final TaskPracticeController practice = new TaskPracticeController(runner);

    @Test
    void sendsTheSameRunContractAsLobbyAndKeepsTestSourceServerSide() {
        var workspace = practice.workspace();
        assertEquals(List.of("src/Solution.java", "src/Accumulator.java", "src/Example.java"),
                workspace.files().stream().map(file -> file.path()).toList());
        assertEquals(List.of("positive", "empty"), workspace.publicTests().stream()
                .map(TaskPracticeController.PublicTest::testId).toList());

        var edited = new LobbyRunRequest.File("src/Solution.java", "public class Solution {}");
        practice.run(new LobbyRunRequest(workspace.taskVersionId(), ProgrammingLanguage.JAVA, List.of(edited)));

        var captured = ArgumentCaptor.forClass(RunnerClient.Run.class);
        verify(runner).run(captured.capture());
        var run = captured.getValue();
        assertEquals(workspace.taskVersionId(), run.taskVersionId());
        assertEquals(List.of(edited), run.files());
        assertEquals(List.of("positive", "empty"), run.tests().testIds());
        assertEquals(List.of("tests/PublicTests.java"), run.taskFiles().stream()
                .filter(file -> file.type() == TaskFileType.VISIBLE_TEST)
                .map(RunnerClient.SourceFile::path).toList());
    }

    @Test
    void rejectsVersionsAndEditsThatDoNotBelongToThePracticeWorkspace() {
        String version = practice.workspace().taskVersionId();
        var overrideTest = new LobbyRunRequest.File("tests/PublicTests.java", "public class PublicTests {}");
        var overrideReadOnly = new LobbyRunRequest.File("src/Example.java", "public class Example {}");
        for (var edit : List.of(overrideTest, overrideReadOnly)) {
            assertEquals("INVALID_RUN_FILES", assertThrows(ApiException.class,
                    () -> practice.run(new LobbyRunRequest(version, ProgrammingLanguage.JAVA, List.of(edit)))).getCode());
        }
        assertEquals("TASK_VERSION_MISMATCH", assertThrows(ApiException.class,
                () -> practice.run(new LobbyRunRequest("old", ProgrammingLanguage.JAVA, List.of()))).getCode());
        verifyNoInteractions(runner);
    }
}
