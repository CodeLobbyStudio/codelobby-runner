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

The Java manifest can contain 200 test cases across all suites. File and project
limits are 256 KiB per UTF-8 file and 2 MiB after overlay. Decoded vectors are
bounded to 32 MiB per request and a single array to 200,000 elements.

The default Judge0 profile still accepts reports up to 1 MB. For more data, add
`-f compose.large-tests.yaml` after the existing development Compose files,
set `MAX_MAX_FILE_SIZE=4096` in the private Judge0 config, and keep
`MAX_FILE_SIZE=1024`. Launch Runner with `JUDGE0_LARGE_HOST_REPORTS=true`.
The host case generator can then report up to 4,000,000 compressed bytes per
suite. Participant executions keep the ordinary file size limit. The existing
private artifact key and cleanup endpoint are required in both profiles.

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

## Speed ranking pilot

Enable `RUNNER_SPEED_RANKING_ENABLED=true` on a dedicated Runner with Submit
enabled. Use `compose.speed-ranking.yaml` after the standard Compose files
and set `CODELOBBY_SPEED_CPU` to the logical CPU reserved for the benchmark
engine. The overlay confines Isolate's cgroup subtree to that CPU. Reserve its
physical core on the Linux host and keep the SMT sibling free of competing
workloads. A pinned WSL guest CPU supports local verification. Production
qualification needs representative independent sessions on the target hardware.
Instead of a dedicated Runner, a Runner can set `JUDGE0_RANKING_URL` to that
engine's origin. Ranking jobs then use it, while Run, Submit, freeze and
reference checks keep `JUDGE0_URL`. Ranking jobs then use their own single-slot
admission queue and never wait for, or block, Run and Submit.

The authenticated freeze endpoint validates the reference solution on the
frozen cases before returning the private snapshots. Frozen Run and Submit
decode the same cases and retain external comparison. A ranked Submit performs
correctness grading immediately. Its official timing comes from the lobby job.

The ranking worker runs one job at a time and compiles each distinct
effective project once. It uses the frozen hidden suite as the performance
workload when present, otherwise the public suite. Identical projects share
measurements. The worker rechecks outputs during each benchmark execution.
CPU measurements cover the contestant sandbox including JVM startup and
serialization. The reference is measured before and after each randomized
round. An unstable reference or an unverified result makes the table unavailable.

Without a dedicated engine, a job shares the ordinary execution queue. Compiling
and rechecking use ordinary admission. Each measured round takes exclusive
admission only while it runs: it waits until no other execution is in flight,
runs alone and releases the engine. Work that arrives while a measurement waits
queues behind it instead of failing, so Run and Submit wait at most about one
measurement. The 50-minute job budget covers this waiting.

The scorer uses 24 valid rounds, reference-normalized median intervals and a
margin fixed from a separate calibration of 12 stable pairs of reference runs.
Calibration makes up to 48 attempts. Scoring can discard up to 48 rounds
without changing the 24-round sample size. Both stages discard blocks whose
reference times differ by more than 22%. The joint interval target is 98%
under the assumptions of the order-statistic intervals. It is not a measured
98% rate across tasks or machines. A reported rank range retains every place
consistent with the confirmed comparisons.
