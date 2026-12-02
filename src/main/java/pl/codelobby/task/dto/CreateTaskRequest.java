package pl.codelobby.task.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import pl.codelobby.task.TaskDifficulty;

import java.util.List;

public record CreateTaskRequest(

        @NotBlank
        @NotNull
        @Size(max = 200)
        String title,

        @NotBlank
        @Size(max = 20000)
        String description,

        TaskDifficulty difficulty,

        @NotEmpty
        @Size(max = 3)
        @Valid
        List<@NotNull TaskLanguageRequest> languages
) {
}
