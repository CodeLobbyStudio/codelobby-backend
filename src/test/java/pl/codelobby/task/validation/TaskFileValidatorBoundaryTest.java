package pl.codelobby.task.validation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import pl.codelobby.task.ProgrammingLanguage;
import pl.codelobby.task.TaskFile;
import pl.codelobby.task.TaskFileType;
import pl.codelobby.task.TaskLanguage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class TaskFileValidatorBoundaryTest {
    private final TaskFileValidator validator = new TaskFileValidator();

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "../secret", "src/../secret", "src/./Main.java", "src//Main.java",
            "/tmp/Main.java", "src/", "C:/Main.java", "src\\Main.java", "src/a b.java", "src/a\0.java",
            "src/name.", "CON", "con.java", "src/NUL.txt", "aux.java", "PRN", "COM1", "com9.java",
            "LPT1.txt", "lpt9", "src/żółć.java"})
    void rejectsUnsafeOrNonPortablePaths(String path) {
        assertThrows(IllegalArgumentException.class, () -> validator.validatePath(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {"src/Solution.java", ".config/settings", "src/a-b_c.1.java", "COM10.java", "LPT10.txt"})
    void acceptsPortableRelativePaths(String path) {
        assertDoesNotThrow(() -> validator.validatePath(path));
    }

    @Test
    void enforcesThePathLengthBoundary() {
        assertDoesNotThrow(() -> validator.validatePath("a".repeat(240)));
        assertThrows(IllegalArgumentException.class, () -> validator.validatePath("a".repeat(241)));
    }

    @Test
    void rejectsMissingCollectionsAndMalformedFileEntries() {
        assertThrows(IllegalArgumentException.class, () -> validator.validateFiles(null));
        assertThrows(IllegalArgumentException.class, () -> validator.validateFiles(List.of()));
        for (TaskFile invalid : Arrays.asList(null,
                file("src/Main.java", null, ""),
                file("src/Main.java", TaskFileType.EDITABLE, null))) {
            assertThrows(IllegalArgumentException.class, () -> validator.validateFiles(
                    Arrays.asList(invalid, file("tests/Test.java", TaskFileType.VISIBLE_TEST, ""))));
        }
    }

    @Test
    void acceptsFiftyFilesButRejectsTheFiftyFirst() {
        var files = new ArrayList<>(IntStream.range(0, 50).mapToObj(index -> file(
                "src/File" + index + ".java", index == 0 ? TaskFileType.EDITABLE : TaskFileType.HIDDEN_TEST, "")).toList());
        assertDoesNotThrow(() -> validator.validateFiles(files));
        files.add(file("src/Extra.java", TaskFileType.READ_ONLY, ""));
        assertThrows(IllegalArgumentException.class, () -> validator.validateFiles(files));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ą", "😀"})
    void measuresIndividualFilesInUtf8Bytes(String character) {
        int bytesPerCharacter = character.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        String boundary = character.repeat(256 * 1024 / bytesPerCharacter);
        assertDoesNotThrow(() -> validator.validateFiles(withEditableContent(boundary)));
        assertThrows(IllegalArgumentException.class, () -> validator.validateFiles(withEditableContent(boundary + character)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\uD800", "\uDC00", "text\uD800x", "\uDC00\uD800"})
    void rejectsUnpairedSurrogatesRatherThanReplacingThem(String malformed) {
        assertThrows(IllegalArgumentException.class, () -> validator.validateFiles(withEditableContent(malformed)));
    }

    @Test
    void enforcesTheAggregateBoundaryEvenWhenEveryFileFits() {
        String content = "ą".repeat(128 * 1024);
        var files = new ArrayList<>(IntStream.range(0, 8).mapToObj(index -> file(
                "src/File" + index + ".java", index == 0 ? TaskFileType.EDITABLE : TaskFileType.HIDDEN_TEST, content)).toList());
        assertDoesNotThrow(() -> validator.validateFiles(files));
        files.add(file("src/Extra.java", TaskFileType.READ_ONLY, "a"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateFiles(files));
    }

    @Test
    void acceptsEitherTestVisibilityAndEmptyFileContents() {
        for (TaskFileType testType : List.of(TaskFileType.VISIBLE_TEST, TaskFileType.HIDDEN_TEST)) {
            assertDoesNotThrow(() -> validator.validateFiles(List.of(
                    file("src/Main.java", TaskFileType.EDITABLE, ""),
                    file("tests/Test.java", testType, ""))));
        }
    }

    @Test
    void validatesRequiredFilesAndDuplicatePathsIndependentlyForEveryLanguage() {
        TaskLanguage java = language(ProgrammingLanguage.JAVA);
        TaskLanguage cpp = language(ProgrammingLanguage.CPP);
        assertDoesNotThrow(() -> validator.validateTaskLanguages(List.of(java, cpp)),
                "The same path in two different languages is valid");
        cpp.addFile("SRC/MAIN.TXT", TaskFileType.READ_ONLY, "");
        assertThrows(IllegalArgumentException.class, () -> validator.validateTaskLanguages(List.of(java, cpp)));
        TaskLanguage missingTests = new TaskLanguage(null, ProgrammingLanguage.CPP);
        missingTests.addFile("src/main.txt", TaskFileType.EDITABLE, "");
        assertThrows(IllegalArgumentException.class, () -> validator.validateTaskLanguages(List.of(java, missingTests)));
        TaskLanguage missingEditable = new TaskLanguage(null, ProgrammingLanguage.CPP);
        missingEditable.addFile("tests/test.txt", TaskFileType.VISIBLE_TEST, "");
        assertThrows(IllegalArgumentException.class, () -> validator.validateTaskLanguages(List.of(java, missingEditable)));
    }

    @Test
    void rejectsMissingNullAndDuplicateLanguages() {
        TaskLanguage java = language(ProgrammingLanguage.JAVA);
        assertThrows(IllegalArgumentException.class, () -> validator.validateTaskLanguages(null));
        assertThrows(IllegalArgumentException.class, () -> validator.validateTaskLanguages(List.of()));
        assertThrows(IllegalArgumentException.class, () -> validator.validateTaskLanguages(Arrays.asList(java, null)));
        assertThrows(IllegalArgumentException.class, () -> validator.validateTaskLanguages(List.of(new TaskLanguage(null, null))));
        assertThrows(IllegalArgumentException.class, () -> validator.validateTaskLanguages(List.of(java, language(ProgrammingLanguage.JAVA))));
    }

    private TaskLanguage language(ProgrammingLanguage language) {
        var variant = new TaskLanguage(null, language);
        variant.addFile("src/main.txt", TaskFileType.EDITABLE, "");
        variant.addFile("tests/test.txt", TaskFileType.HIDDEN_TEST, "");
        return variant;
    }

    private List<TaskFile> withEditableContent(String content) {
        return List.of(file("src/Main.java", TaskFileType.EDITABLE, content),
                file("tests/Test.java", TaskFileType.VISIBLE_TEST, ""));
    }

    private TaskFile file(String path, TaskFileType type, String content) {
        return new TaskFile(null, path, type, content);
    }
}
