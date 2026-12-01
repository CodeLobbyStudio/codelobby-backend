package pl.codelobby.task.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import pl.codelobby.task.JavaPublicTests;
import pl.codelobby.task.ProgrammingLanguage;

import java.util.List;

public record TaskLanguageRequest (

        @NotNull
        ProgrammingLanguage language,

        @NotEmpty
        @Size(max = 50)
        @Valid
        List<@NotNull TaskFileRequest> files,

        @Valid
        JavaPublicTests javaPublicTests,

        @Valid
        JavaPublicTests javaHiddenTests
) {
    public TaskLanguageRequest(ProgrammingLanguage language, List<TaskFileRequest> files, JavaPublicTests tests) {
        this(language, files, tests, null);
    }

    public TaskLanguageRequest(ProgrammingLanguage language, List<TaskFileRequest> files) {
        this(language, files, null, null);
    }
}
