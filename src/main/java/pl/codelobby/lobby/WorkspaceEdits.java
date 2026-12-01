package pl.codelobby.lobby;

import org.springframework.http.HttpStatus;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.lobby.dto.LobbyRunRequest;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

final class WorkspaceEdits {
    private WorkspaceEdits() {
    }

    static void validate(Set<String> editablePaths, List<LobbyRunRequest.File> edits, boolean complete) {
        var remaining = new HashSet<>(editablePaths);
        long submittedBytes = 0;
        var encoder = StandardCharsets.UTF_8.newEncoder();
        for (LobbyRunRequest.File edit : edits) {
            int size = edit.content().getBytes(StandardCharsets.UTF_8).length;
            submittedBytes += size;
            if (!remaining.remove(edit.path()) || !encoder.canEncode(edit.content())
                    || size > 131072 || submittedBytes > 1048576
                    || edit.content().indexOf(0) >= 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_RUN_FILES",
                        "Each submitted file must be a unique editable path within the size limits");
            }
        }
        if (complete && !remaining.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INCOMPLETE_SUBMISSION",
                    "Submit every editable file in the workspace");
        }
    }

    static void validateEffectiveSize(List<RunnerClient.SourceFile> sources, List<LobbyRunRequest.File> edits) {
        var sizes = new HashMap<String, Integer>();
        sources.forEach(file -> sizes.put(file.path(), file.content().getBytes(StandardCharsets.UTF_8).length));
        edits.forEach(file -> sizes.put(file.path(), file.content().getBytes(StandardCharsets.UTF_8).length));
        if (sizes.values().stream().mapToLong(Integer::longValue).sum() > 1048576) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_RUN_FILES", "The effective project exceeds 1 MiB");
        }
    }
}
