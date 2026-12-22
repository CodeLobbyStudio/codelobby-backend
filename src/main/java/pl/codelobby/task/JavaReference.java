package pl.codelobby.task;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * A reference solution of a Java task for the speed ranking: the author's own version of the files
 * the participant edits, with a short label ("Słaby", "Średni", "Dobry"). Exactly one reference of
 * a task is the anchor every time is measured against.
 */
public record JavaReference(
        @NotBlank @Size(max = 40) String label,
        boolean anchor,
        @NotNull @Size(max = 50) List<@NotNull @Valid File> files
) {
    public static final int MAX_PER_TASK = 5;

    public record File(@NotBlank @Size(max = 240) String path, @NotNull @Size(max = 262144) String content) {}
}
