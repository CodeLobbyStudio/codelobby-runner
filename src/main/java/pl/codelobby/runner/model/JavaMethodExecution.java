package pl.codelobby.runner.model;

/** Host-only generator entry point and participant method signature. */
public record JavaMethodExecution(String mainClass, JavaMethod method) implements ExecutionProfile {
    public JavaMethodExecution {
        java.util.Objects.requireNonNull(method, "method");
    }
}
