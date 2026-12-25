package pl.codelobby.task;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class JavaMethodTest {
    @ParameterizedTest
    @ValueSource(strings = {"int", "ListNode", "ListNode[]", "TreeMap", "Wezel_2[][]"})
    void takesJavasOwnTypesAndTheTasks(String type) {
        assertEquals(type, new JavaMethod("Solution", "f", List.of(type), type).returnType());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "List<Integer>", "a.b.Node", "int[", "1a", "void[]", "węzeł"})
    void refusesWhatIsNoTypeByName(String type) {
        assertThrows(IllegalArgumentException.class, () -> new JavaMethod("Solution", "f", List.of(type), "int"));
        assertThrows(IllegalArgumentException.class, () -> new JavaMethod("Solution", "f", List.of("int"), type));
    }

    @Test
    void aMethodThatReturnsNothingNeedsAnArgumentToChange() {
        assertEquals("void", new JavaMethod("Solution", "f", List.of("int[]"), "void").returnType());
        assertThrows(IllegalArgumentException.class, () -> new JavaMethod("Solution", "f", List.of(), "void"));
        assertThrows(IllegalArgumentException.class, () -> new JavaMethod("Solution", "f", List.of("void"), "int"));
    }

    @Test
    void aDesignedClassIsCalledByTwoLists() {
        assertDoesNotThrow(() -> new JavaMethod("Kolejka", "new", List.of("List", "List"), "List"));
        assertThrows(IllegalArgumentException.class, () -> new JavaMethod("Kolejka", "new", List.of("int"), "List"));
        assertThrows(IllegalArgumentException.class, () -> new JavaMethod("Kolejka", "new", List.of("List", "List"), "int"));
    }
}
