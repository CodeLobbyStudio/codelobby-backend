package pl.codelobby.task;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

public record JavaPublicTests(
        @NotNull
        @Size(max = 240)
        @Pattern(regexp = "[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")
        String mainClass,
        @NotNull
        @Size(max = 200)
        List<@NotNull @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}") String> testIds,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        JavaMethod method
) {
    public JavaPublicTests(String mainClass, List<String> testIds) { this(mainClass,testIds,null); }

    @jakarta.validation.constraints.AssertTrue
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isCaseManifestValid() {
        return testIds != null && (!testIds.isEmpty() || method != null);
    }
}
