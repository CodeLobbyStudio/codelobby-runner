package pl.codelobby.runner.model;

import codelobby.protocol.Wire;

import java.util.List;

/** Public static method signature; no executable code is evaluated by the runner JVM. */
public record JavaMethod(
        String className, String methodName, List<String> parameterTypes, String returnType) {
    public JavaMethod {
        if (className == null
                || className.length() > 240
                || !className.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")
                || methodName == null
                || !methodName.matches("[A-Za-z_$][A-Za-z0-9_$]{0,127}")
                || parameterTypes == null
                || parameterTypes.size() > 8)
            throw new IllegalArgumentException("Invalid isolated Java method");
        parameterTypes = List.copyOf(parameterTypes);
        parameterTypes.forEach(Wire::type);
        Wire.type(returnType);
    }
}
