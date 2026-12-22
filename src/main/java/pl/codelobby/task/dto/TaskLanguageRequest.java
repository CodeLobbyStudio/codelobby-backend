package pl.codelobby.task.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import pl.codelobby.task.JavaPublicTests;
import pl.codelobby.task.JavaReference;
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
        JavaPublicTests javaHiddenTests,

        /** Reference solutions for the speed ranking; null or empty when the task has none. */
        @Size(max = JavaReference.MAX_PER_TASK)
        List<@NotNull @Valid JavaReference> javaReferences
) {
    public TaskLanguageRequest(ProgrammingLanguage language, List<TaskFileRequest> files,
            JavaPublicTests publicTests, JavaPublicTests hiddenTests) {
        this(language, files, publicTests, hiddenTests, null);
    }

    public TaskLanguageRequest(ProgrammingLanguage language, List<TaskFileRequest> files, JavaPublicTests tests) {
        this(language, files, tests, null, null);
    }

    public TaskLanguageRequest(ProgrammingLanguage language, List<TaskFileRequest> files) {
        this(language, files, null, null, null);
    }
}
