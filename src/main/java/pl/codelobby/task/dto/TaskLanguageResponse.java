package pl.codelobby.task.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import pl.codelobby.task.JavaPublicTests;
import pl.codelobby.task.JavaReference;
import pl.codelobby.task.ProgrammingLanguage;

import java.util.List;

public record TaskLanguageResponse(
        ProgrammingLanguage language,
        List<TaskFileResponse> files,
        @JsonInclude(JsonInclude.Include.NON_NULL) JavaPublicTests javaPublicTests,
        @JsonInclude(JsonInclude.Include.NON_NULL) JavaPublicTests javaHiddenTests,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<JavaReference> javaReferences
) {
}
