package pl.codelobby.task;

import java.util.List;
import java.util.Set;

public record JavaMethod(
        String className, String methodName, List<String> parameterTypes, String returnType) {
    private static final Set<String> TYPES =
            Set.of(
                    "int",
                    "long",
                    "boolean",
                    "double",
                    "String",
                    "int[]",
                    "long[]",
                    "boolean[]",
                    "double[]",
                    "String[]");

    public JavaMethod {
        if (className == null
                || className.length() > 240
                || !className.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")
                || methodName == null
                || !methodName.matches("[A-Za-z_$][A-Za-z0-9_$]{0,127}")
                || parameterTypes == null
                || parameterTypes.size() > 8
                || !TYPES.contains(returnType)
                || parameterTypes.stream().anyMatch(type -> type == null || !TYPES.contains(type)))
            throw new IllegalArgumentException("Invalid isolated Java method");
        parameterTypes = List.copyOf(parameterTypes);
    }
}
