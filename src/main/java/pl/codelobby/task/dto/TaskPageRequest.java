package pl.codelobby.task.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

public record TaskPageRequest(
        /** A part of the title to look for; none or blank gives every task. */
        @Size(max = 200)
        String title,

        @Min(0)
        Integer page,

        @Min(1)
        @Max(100)
        Integer size
) {
}
