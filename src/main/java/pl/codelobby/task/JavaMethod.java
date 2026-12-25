package pl.codelobby.task;

import java.util.List;
import java.util.regex.Pattern;

/**
 * The method the tests call. Its types are Java's own or classes the task brings in its read-only files
 * ("ListNode"); which of them the engine knows, the engine says. A method that returns void changes its
 * first argument, and that is its answer. The name "new" stands for a class the participant designs: a
 * case calls its constructor and methods by name (Cases.calls).
 */
public record JavaMethod(
        String className, String methodName, List<String> parameterTypes, String returnType) {
    private static final Pattern TYPE = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]{0,127}(?:\\[\\]){0,8}");
    private static final String NOTHING = "void";
    private static final String CALLS = "new";

    public JavaMethod {
        if (className == null
                || className.length() > 240
                || !className.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")
                || methodName == null
                || !methodName.matches("[A-Za-z_$][A-Za-z0-9_$]{0,127}")
                || parameterTypes == null
                || parameterTypes.size() > 8
                || parameterTypes.stream().anyMatch(type -> !supported(type))
                || !(supported(returnType) || NOTHING.equals(returnType) && !parameterTypes.isEmpty())
                || methodName.equals(CALLS)
                        && (!parameterTypes.equals(List.of("List", "List")) || !"List".equals(returnType)))
            throw new IllegalArgumentException("Invalid isolated Java method");
        parameterTypes = List.copyOf(parameterTypes);
    }

    private static boolean supported(String type) {
        return type != null && TYPE.matcher(type).matches() && !type.startsWith(NOTHING + "[") && !type.equals(NOTHING);
    }
}
