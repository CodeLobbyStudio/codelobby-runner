# Isolated Java grading

The production Run/Submit adapters use JAVA_METHOD. Host test programs generate
typed cases in their own Judge0 sandbox. A second sandbox receives participant
sources, the invocation harness and arguments. It receives **no host sources,
expected outputs or case IDs**. Runner compares returned primitive values/arrays
with expected values outside both sandboxes.

The participant may overwrite its output file. That file supplies untrusted values,
never verdicts. Old JSON records claiming ACCEPTED are rejected. Only Runner
constructs verdicts, counts and gradingIntegrity=EXTERNAL_COMPARISON.
Legacy JAVA_MAIN requests fail closed in production adapters.

## Host tests

Use the bundled codelobby.testing.Cases library. Do not call Solution from the
generator: participant classes are deliberately absent there.

```java
import codelobby.testing.Cases;

public class PublicTests {
    public static void main(String[] args) throws Exception {
        try (var tests = new Cases()) {
            tests.equal("public-1", 3, "codelobby");
            tests.equal("public-2", 0, "xyz");
        }
    }
}
```

Declare the invoked method in each suite:

```json
{
  "profile": "JAVA_METHOD",
  "mainClass": "PublicTests",
  "method": {
    "className": "Solution",
    "methodName": "countVowels",
    "parameterTypes": ["String"],
    "returnType": "int"
  }
}
```

The method must be public and static. Supported types are int, long, boolean,
double, String and their one-dimensional arrays. Up to eight parameters are allowed.
Use explicit Java types in tests: 5L for long and 5.0 for double.
For a single String[] parameter, pass (Object) array to avoid Java varargs expansion.
Comparison is exact and typed, including array contents; no floating-point tolerance
or arbitrary object deserialization is supported. NaN/infinity are rejected.

Test IDs/order must match the authenticated suite manifest. Public diagnostics are
bounded; hidden diagnostics remain null. Case generators and participant processes
have separate runtime limits and share the request deadline and compiler budget.
The cleanup receipt must be verified before another stage starts.

Participant compilation is reused across suites. Benchmarks reuse captured
participant classes with the same argument vectors, recheck external equality,
exclude host generation/compilation, and retain two warmup/five measured rounds.
Reported CPU/memory cover the participant sandbox, including invocation/serialization.

Transport is a bounded primitive binary protocol compressed with gzip. Report size
is bounded by the engine's existing capture limit; decoded vectors are bounded
to 32 MiB per request, arrays to 200,000 elements and compiled artifacts to 8 MiB.
No engine image change or new credential is required. The existing private artifact
key and cleanup endpoint are required for Run as well as Submit.

## Migration and verification

Replace direct Solution calls/report-writing code with Cases.equal and add method
metadata. Create new task/lobby snapshots; do not mutate pinned historical tasks.
The backend rejects results without EXTERNAL_COMPARISON and marks historical
shared-sandbox grades unverified while retaining their audit data.

Retired co-resident evaluators remain internal for legacy regression tests;
they are not registered as production Run/Submit beans.

```powershell
.\mvnw.cmd verify
# With local Judge0 and its existing artifact key in CODELOBBY_ARTIFACT_KEY:
$env:CODELOBBY_TEST_ISOLATED_JUDGE0 = 'true'
.\mvnw.cmd '-Dtest=IsolatedJavaExecutorIntegrationTests' test
```

The live test uses a newly generated hidden ID/input, checks a correct solution
including a real benchmark, rejects an incorrect solution and rejects a program
which overwrites the report and halts with exit code zero.
