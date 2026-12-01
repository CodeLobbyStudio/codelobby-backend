package pl.codelobby.lobby;

import org.junit.jupiter.api.Test;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.task.TaskFileType;

import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceEditsTest {
    @Test
    void enforcesTheEffectiveProjectLimitIncludingTrustedFiles() {
        var files = IntStream.range(0, 8).mapToObj(index -> new RunnerClient.SourceFile(
                "Helper" + index + ".java", TaskFileType.READ_ONLY, "a".repeat(131072))).toList();
        var edit = new LobbyRunRequest.File("Solution.java", "a");
        assertThrows(ApiException.class, () -> WorkspaceEdits.validateEffectiveSize(files, List.of(edit)));
    }

    @Test
    void replacingAFileDoesNotCountBothVersionsAgainstTheLimit() {
        var files = List.of(new RunnerClient.SourceFile("Solution.java", TaskFileType.EDITABLE, "a".repeat(131072)));
        assertDoesNotThrow(() -> WorkspaceEdits.validateEffectiveSize(files,
                List.of(new LobbyRunRequest.File("Solution.java", "b".repeat(131072)))));
    }

    @Test
    void rejectsNulAndInvalidUnicodeForBothRunAndSubmit() {
        for (boolean complete : List.of(false, true)) {
            for (String invalid : List.of("a\u0000b", "\uD800")) {
                assertThrows(ApiException.class, () -> WorkspaceEdits.validate(Set.of("Solution.java"),
                        List.of(new LobbyRunRequest.File("Solution.java", invalid)), complete));
            }
        }
    }
}
