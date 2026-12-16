package pl.codelobby.runner.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExecutionQueueTests {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private final AtomicLong clock = new AtomicLong();

    @Test
    void boundsActiveCapacityAndReleasesItAfterSuccess() throws Exception {
        var queue = new ExecutionQueue(0, clock::get);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var running = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            entered.countDown();
            await(release);
            return "run";
        }));
        var thread = new Thread(running);
        thread.start();
        try {
            await(entered);
            assertThatThrownBy(() -> queue.execute(TIMEOUT, remaining -> "other operation"))
                    .isInstanceOf(RunQueueFullException.class);
        } finally {
            release.countDown();
        }
        assertThat(running.get(5, TimeUnit.SECONDS)).isEqualTo("run");
        var nextResult = queue.execute(TIMEOUT, remaining -> "other operation");
        assertThat(nextResult).isEqualTo("other operation");
        thread.join(1000);
    }

    @Test
    void sharesFifoOrderAndGivesEveryOperationItsWholeBudgetAfterWaiting() throws Exception {
        var queue = new ExecutionQueue(2, clock::get);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        List<Duration> budgets = Collections.synchronizedList(new ArrayList<>());
        var first = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            order.add("run");
            budgets.add(remaining);
            entered.countDown();
            await(release);
            return "run";
        }));
        var second = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            order.add("another caller");
            budgets.add(remaining);
            return 2;
        }));
        var third = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            order.add("third caller");
            budgets.add(remaining);
            return true;
        }));
        var firstThread = new Thread(first);
        var secondThread = new Thread(second);
        var thirdThread = new Thread(third);
        firstThread.start();
        try {
            await(entered);
            secondThread.start();
            awaitQueueWait(secondThread);
            thirdThread.start();
            awaitQueueWait(thirdThread);
            assertThatThrownBy(() -> queue.execute(TIMEOUT, remaining -> "overflow"))
                    .isInstanceOf(RunQueueFullException.class);
            clock.set(Duration.ofSeconds(5).toNanos());
        } finally {
            release.countDown();
        }
        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("run");
        assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(2);
        assertThat(third.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(order).containsExactly("run", "another caller", "third caller");
        assertThat(budgets).containsExactly(TIMEOUT, TIMEOUT, TIMEOUT);
        firstThread.join(1000);
        secondThread.join(1000);
        thirdThread.join(1000);
    }

    @Test
    void asynchronousWorkMayWaitLongerThanItsRunBudgetAndStillGetsTheWholeBudget() throws Exception {
        var queue = new ExecutionQueue(1, 1, clock::get);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            entered.countDown();
            await(release);
            return "first";
        }));
        var firstThread = new Thread(first);
        firstThread.start();
        await(entered);
        var queued = queue.reserve(TIMEOUT, Duration.ofMinutes(30));
        var second = new FutureTask<>(() -> queued.execute(remaining -> remaining));
        var secondThread = new Thread(second);
        secondThread.start();
        awaitQueueWait(secondThread);
        clock.set(Duration.ofMinutes(10).toNanos());
        release.countDown();

        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("first");
        assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(TIMEOUT);
        queue.requireAvailable();
        firstThread.join(1000);
        secondThread.join(1000);
    }

    @Test
    void timeSpentQueuedNeverPushesARunningJobPastItsDeadlineOrQuarantinesTheEngine() throws Exception {
        var queue = new ExecutionQueue(1, 1, clock::get);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            entered.countDown();
            await(release);
            return "first";
        }));
        var firstThread = new Thread(first);
        firstThread.start();
        await(entered);
        var queued = queue.reserve(TIMEOUT);
        var second = new FutureTask<>(() -> queued.execute(remaining -> {
            // Waited 50 s of 60 s in the queue, then runs for 30 s: still within its own budget.
            clock.addAndGet(Duration.ofSeconds(30).toNanos());
            return List.of(remaining, queued.remainingTime());
        }));
        var secondThread = new Thread(second);
        secondThread.start();
        awaitQueueWait(secondThread);
        clock.set(Duration.ofSeconds(50).toNanos());
        release.countDown();

        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("first");
        assertThat(second.get(5, TimeUnit.SECONDS)).containsExactly(TIMEOUT, Duration.ofSeconds(30));
        queue.requireAvailable();
        String next = queue.execute(TIMEOUT, remaining -> "next");
        assertThat(next).isEqualTo("next");
        firstThread.join(1000);
        secondThread.join(1000);
    }

    @Test
    void expiresQueuedWorkBeforeInvokingItAndAllowsNewWork() throws Exception {
        var queue = new ExecutionQueue(1, clock::get);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var invoked = new AtomicBoolean();
        var first = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            entered.countDown();
            await(release);
            return "first";
        }));
        var second = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            invoked.set(true);
            return "expired";
        }));
        var firstThread = new Thread(first);
        var secondThread = new Thread(second);
        firstThread.start();
        try {
            await(entered);
            secondThread.start();
            awaitQueueWait(secondThread);
            clock.set(TIMEOUT.toNanos());
        } finally {
            release.countDown();
        }
        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("first");
        assertThatThrownBy(() -> second.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(RunDeadlineExceededException.class);
        assertThat(invoked).isFalse();
        var nextResult = queue.execute(TIMEOUT, remaining -> "new work");
        assertThat(nextResult).isEqualTo("new work");
        firstThread.join(1000);
        secondThread.join(1000);
    }

    @Test
    void releasesTimedOutWaitingCapacityWithoutQuarantiningActiveWork() throws Exception {
        var queue = new ExecutionQueue(1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var first = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            entered.countDown();
            await(release);
            return "first";
        }));
        var thread = new Thread(first);
        thread.start();
        try {
            await(entered);
            for (int attempt = 0; attempt < 2; attempt++) {
                assertThatThrownBy(() -> queue.execute(Duration.ofMillis(20), remaining -> calls.incrementAndGet()))
                        .isInstanceOf(RunDeadlineExceededException.class);
            }
        } finally {
            release.countDown();
        }
        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("first");
        assertThat(calls).hasValue(0);
        var nextResult = queue.execute(TIMEOUT, remaining -> "next");
        assertThat(nextResult).isEqualTo("next");
        thread.join(1000);
    }

    @Test
    void quarantinesWaitingAndFutureCallersAfterUnconfirmedExecutionFailure() throws Exception {
        var queue = new ExecutionQueue(1, clock::get);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var invoked = new AtomicBoolean();
        var failure = new IllegalStateException("Engine termination unconfirmed");
        var first = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            entered.countDown();
            await(release);
            throw failure;
        }));
        var second = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            invoked.set(true);
            return "must not run";
        }));
        var firstThread = new Thread(first);
        var secondThread = new Thread(second);
        firstThread.start();
        try {
            await(entered);
            secondThread.start();
            awaitQueueWait(secondThread);
        } finally {
            release.countDown();
        }
        assertThatThrownBy(() -> first.get(5, TimeUnit.SECONDS)).hasCause(failure);
        assertThatThrownBy(() -> second.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(ExecutionUnavailableException.class);
        assertThatThrownBy(() -> queue.execute(TIMEOUT, remaining -> "new caller"))
                .isInstanceOf(ExecutionUnavailableException.class);
        assertThat(invoked).isFalse();
        firstThread.join(1000);
        secondThread.join(1000);
    }

    @Test
    void releasesCapacityAfterValidationFailure() {
        var queue = new ExecutionQueue(0, clock::get);
        var failure = new RequestValidationException(ValidationErrorCode.INVALID_REQUEST, "Invalid operation");
        assertThatThrownBy(() -> queue.execute(TIMEOUT, remaining -> { throw failure; })).isSameAs(failure);
        var nextResult = queue.execute(TIMEOUT, remaining -> "accepted");
        assertThat(nextResult).isEqualTo("accepted");
    }

    @Test
    void restoresInterruptFlagAndReleasesWaitingCapacity() throws Exception {
        var queue = new ExecutionQueue(1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        var first = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            entered.countDown();
            await(release);
            return "first";
        }));
        var second = new FutureTask<>(() -> {
            try {
                return queue.execute(TIMEOUT, remaining -> "must not run");
            } finally {
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        var firstThread = new Thread(first);
        var secondThread = new Thread(second);
        firstThread.start();
        try {
            await(entered);
            secondThread.start();
            awaitQueueWait(secondThread);
            secondThread.interrupt();
            assertThatThrownBy(() -> second.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ExecutionUnavailableException.class);
            assertThat(interrupted).isTrue();
            assertThatThrownBy(() -> queue.execute(Duration.ofMillis(20), remaining -> "waiting"))
                    .isInstanceOf(RunDeadlineExceededException.class);
        } finally {
            release.countDown();
        }
        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("first");
        var nextResult = queue.execute(TIMEOUT, remaining -> "next");
        assertThat(nextResult).isEqualTo("next");
        firstThread.join(1000);
        secondThread.join(1000);
    }

    @Test
    void rejectsInvalidArgumentsBeforeConsumingCapacity() {
        assertThatThrownBy(() -> new ExecutionQueue(0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExecutionQueue(9, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatCode(() -> new ExecutionQueue(8, 16)).doesNotThrowAnyException();
        assertThatCode(() -> new ExecutionQueue(3, 0)).doesNotThrowAnyException();
        assertThatThrownBy(() -> new ExecutionQueue(2, Integer.MAX_VALUE - 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExecutionQueue(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExecutionQueue(Integer.MAX_VALUE)).isInstanceOf(IllegalArgumentException.class);
        var queue = new ExecutionQueue(0);
        assertThatThrownBy(() -> queue.execute(Duration.ZERO, remaining -> "invalid"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> queue.execute(Duration.ofSeconds(-1), remaining -> "invalid"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> queue.execute(TIMEOUT, null)).isInstanceOf(NullPointerException.class);
        assertThatCode(() -> queue.execute(TIMEOUT, remaining -> "valid")).doesNotThrowAnyException();
    }

    @Test
    void acceptsNewWorkAfterAConfirmedHostCompilerTimeout() {
        var queue = new ExecutionQueue(0);
        assertThatThrownBy(() -> queue.execute(TIMEOUT, remaining -> {
            throw new HostCompilationTimeoutException();
        })).isInstanceOf(HostCompilationTimeoutException.class);
        assertThatCode(() -> queue.execute(TIMEOUT, remaining -> "next")).doesNotThrowAnyException();
    }

    @Test
    void runsTwoOperationsTogetherAndStartsPendingWorkWhenOneFinishes() throws Exception {
        var queue = new ExecutionQueue(2, 1);
        var bothEntered = new CountDownLatch(2);
        var firstRelease = new CountDownLatch(1);
        var secondRelease = new CountDownLatch(1);
        var pendingEntered = new CountDownLatch(1);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var first = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            bothEntered.countDown();
            await(firstRelease);
            active.decrementAndGet();
            return "first";
        }));
        var second = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            bothEntered.countDown();
            await(secondRelease);
            active.decrementAndGet();
            return "second";
        }));
        var pending = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            pendingEntered.countDown();
            active.decrementAndGet();
            return "pending";
        }));
        var firstThread = new Thread(first);
        var secondThread = new Thread(second);
        var pendingThread = new Thread(pending);
        firstThread.start();
        secondThread.start();
        try {
            await(bothEntered);
            pendingThread.start();
            awaitQueueWait(pendingThread);
            assertThatThrownBy(() -> queue.execute(TIMEOUT, remaining -> "overflow"))
                    .isInstanceOf(RunQueueFullException.class);
            firstRelease.countDown();
            await(pendingEntered);
            assertThat(second.isDone()).isFalse();
        } finally {
            firstRelease.countDown();
            secondRelease.countDown();
        }
        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("first");
        assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo("second");
        assertThat(pending.get(5, TimeUnit.SECONDS)).isEqualTo("pending");
        assertThat(peak).hasValue(2);
        assertThat(active).hasValue(0);
        var reused = queue.execute(TIMEOUT, remaining -> "reused");
        assertThat(reused).isEqualTo("reused");
    }

    @Test
    void quarantinesNewWorkWithoutCancellingAnotherActiveOperation() throws Exception {
        var queue = new ExecutionQueue(2, 1);
        var entered = new CountDownLatch(2);
        var fail = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var invoked = new AtomicBoolean();
        var broken = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            entered.countDown();
            await(fail);
            throw new IllegalStateException("Termination unconfirmed");
        }));
        var healthy = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            entered.countDown();
            await(finish);
            return "healthy";
        }));
        var waiting = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            invoked.set(true);
            return "must not run";
        }));
        new Thread(broken).start();
        new Thread(healthy).start();
        var waitingThread = new Thread(waiting);
        try {
            await(entered);
            waitingThread.start();
            awaitQueueWait(waitingThread);
            fail.countDown();
            assertThatThrownBy(() -> broken.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> waiting.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ExecutionUnavailableException.class);
            assertThatThrownBy(() -> queue.execute(TIMEOUT, remaining -> "new"))
                    .isInstanceOf(ExecutionUnavailableException.class);
            assertThat(healthy.isDone()).isFalse();
        } finally {
            fail.countDown();
            finish.countDown();
        }
        assertThat(healthy.get(5, TimeUnit.SECONDS)).isEqualTo("healthy");
        assertThat(invoked).isFalse();
    }

    @Test
    void exclusiveMeasurementWaitsForInFlightWorkAndHoldsBackNewcomersWithoutRejectingThem() throws Exception {
        var queue = new ExecutionQueue(2, 0, clock::get);
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        var interactiveEntered = new CountDownLatch(1);
        var releaseInteractive = new CountDownLatch(1);
        var measurementEntered = new CountDownLatch(1);
        var releaseMeasurement = new CountDownLatch(1);
        var active = new AtomicInteger();
        var peakDuringMeasurement = new AtomicInteger();
        var inFlight = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            active.incrementAndGet();
            events.add("interactive start");
            interactiveEntered.countDown();
            await(releaseInteractive);
            events.add("interactive end");
            active.decrementAndGet();
            return "interactive";
        }));
        var measurement = new FutureTask<>(() -> queue.executeExclusive(TIMEOUT, remaining -> {
            peakDuringMeasurement.set(active.incrementAndGet());
            events.add("measurement start");
            measurementEntered.countDown();
            await(releaseMeasurement);
            events.add("measurement end");
            active.decrementAndGet();
            return "measured";
        }));
        // Admitted while the measurement waits: a slot is free, but it must not overtake the measurement.
        var newcomer = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            active.incrementAndGet();
            events.add("newcomer");
            active.decrementAndGet();
            return "newcomer";
        }));
        var inFlightThread = new Thread(inFlight);
        var measurementThread = new Thread(measurement);
        var newcomerThread = new Thread(newcomer);
        inFlightThread.start();
        try {
            await(interactiveEntered);
            measurementThread.start();
            awaitQueueWait(measurementThread);
            newcomerThread.start();
            awaitQueueWait(newcomerThread);
            assertThat(events).containsExactly("interactive start");

            releaseInteractive.countDown();
            await(measurementEntered);
            awaitQueueWait(newcomerThread);
            assertThat(newcomer.isDone()).isFalse();
            releaseMeasurement.countDown();
        } finally {
            releaseInteractive.countDown();
            releaseMeasurement.countDown();
        }
        assertThat(inFlight.get(5, TimeUnit.SECONDS)).isEqualTo("interactive");
        assertThat(measurement.get(5, TimeUnit.SECONDS)).isEqualTo("measured");
        assertThat(newcomer.get(5, TimeUnit.SECONDS)).isEqualTo("newcomer");
        assertThat(events).containsExactly(
                "interactive start", "interactive end", "measurement start", "measurement end", "newcomer");
        assertThat(peakDuringMeasurement).hasValue(1);
        inFlightThread.join(1000);
        measurementThread.join(1000);
        newcomerThread.join(1000);
    }

    @Test
    void interactiveWorkDuringARankingWaitsForOneMeasurementOnlyAndIsNeverRejected() throws Exception {
        // No pending capacity at all: ranking admissions must not consume the interactive queue.
        var queue = new ExecutionQueue(1, 0, clock::get);
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        var measurements = 3;
        var entered = new ArrayList<CountDownLatch>();
        var releases = new ArrayList<CountDownLatch>();
        for (int index = 0; index < measurements; index++) {
            entered.add(new CountDownLatch(1));
            releases.add(new CountDownLatch(1));
        }
        var ranking = new FutureTask<>(() -> {
            for (int index = 0; index < measurements; index++) {
                int round = index;
                queue.executeExclusive(TIMEOUT, remaining -> {
                    events.add("measurement " + round);
                    entered.get(round).countDown();
                    await(releases.get(round));
                    return round;
                });
            }
            return "ranked";
        });
        var interactive = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            events.add("interactive");
            return "run";
        }));
        var rankingThread = new Thread(ranking);
        var interactiveThread = new Thread(interactive);
        rankingThread.start();
        try {
            await(entered.get(0));
            interactiveThread.start();
            awaitQueueWait(interactiveThread);
            releases.get(0).countDown();
            assertThat(interactive.get(5, TimeUnit.SECONDS)).isEqualTo("run");
            await(entered.get(1));
            releases.get(1).countDown();
            await(entered.get(2));
            releases.get(2).countDown();
        } finally {
            releases.forEach(CountDownLatch::countDown);
        }
        assertThat(ranking.get(5, TimeUnit.SECONDS)).isEqualTo("ranked");
        assertThat(events).containsExactly("measurement 0", "interactive", "measurement 1", "measurement 2");
        rankingThread.join(1000);
        interactiveThread.join(1000);
    }

    @Test
    void pendingAdmissionsWaitForAFreeSlotAcrossEightActiveOperations() throws Exception {
        var queue = new ExecutionQueue(8, 1, clock::get);
        var allEntered = new CountDownLatch(8);
        var release = new CountDownLatch(1);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var running = new ArrayList<FutureTask<String>>();
        for (int index = 0; index < 8; index++) {
            running.add(new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                allEntered.countDown();
                await(release);
                active.decrementAndGet();
                return "slot";
            })));
        }
        var pending = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> "pending"));
        var pendingThread = new Thread(pending);
        running.forEach(task -> new Thread(task).start());
        try {
            await(allEntered);
            pendingThread.start();
            awaitQueueWait(pendingThread);
            assertThat(pending.isDone()).isFalse();
            assertThatThrownBy(() -> queue.execute(TIMEOUT, remaining -> "overflow"))
                    .isInstanceOf(RunQueueFullException.class);
        } finally {
            release.countDown();
        }
        assertThat(pending.get(5, TimeUnit.SECONDS)).isEqualTo("pending");
        for (var task : running) {
            assertThat(task.get(5, TimeUnit.SECONDS)).isEqualTo("slot");
        }
        assertThat(peak).hasValue(8);
        pendingThread.join(1000);
    }

    @Test
    void exclusiveAndInternalRankingWorkIsNotRejectedForPendingCapacity() throws Exception {
        var queue = new ExecutionQueue(1, 0, clock::get);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var held = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            entered.countDown();
            await(release);
            return "held";
        }));
        var measurement = new FutureTask<>(() -> queue.executeExclusive(TIMEOUT, remaining -> "measured"));
        var heldThread = new Thread(held);
        var measurementThread = new Thread(measurement);
        heldThread.start();
        try {
            await(entered);
            measurementThread.start();
            awaitQueueWait(measurementThread);
        } finally {
            release.countDown();
        }
        assertThat(held.get(5, TimeUnit.SECONDS)).isEqualTo("held");
        assertThat(measurement.get(5, TimeUnit.SECONDS)).isEqualTo("measured");
        assertThat(queue.<String>executeInternal(TIMEOUT, remaining -> "compiled")).isEqualTo("compiled");
        assertThat(queue.<String>execute(TIMEOUT, remaining -> "next")).isEqualTo("next");
        heldThread.join(1000);
        measurementThread.join(1000);
    }

    @Test
    void exclusiveMeasurementExpiresWhileWaitingWithoutBlockingLaterWork() throws Exception {
        var queue = new ExecutionQueue(1, 1, clock::get);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var invoked = new AtomicBoolean();
        var held = new FutureTask<>(() -> queue.execute(TIMEOUT, remaining -> {
            entered.countDown();
            await(release);
            return "held";
        }));
        var measurement = new FutureTask<>(() -> queue.executeExclusive(Duration.ofSeconds(1), remaining -> {
            invoked.set(true);
            return "late";
        }));
        var heldThread = new Thread(held);
        var measurementThread = new Thread(measurement);
        heldThread.start();
        try {
            await(entered);
            measurementThread.start();
            awaitQueueWait(measurementThread);
            clock.set(Duration.ofSeconds(2).toNanos());
        } finally {
            release.countDown();
        }
        assertThat(held.get(5, TimeUnit.SECONDS)).isEqualTo("held");
        assertThatThrownBy(() -> measurement.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(RunDeadlineExceededException.class);
        assertThat(invoked).isFalse();
        assertThat(queue.<String>execute(TIMEOUT, remaining -> "next")).isEqualTo("next");
        heldThread.join(1000);
        measurementThread.join(1000);
    }

    @Test
    void measuresTheShareOfAllWorkersTimeThatInteractiveWorkUsed() {
        var queue = new ExecutionQueue(2, 4, clock::get);
        // One „Uruchom” busy for a minute on one of two workers, within two minutes: a quarter.
        queue.execute(TIMEOUT, remaining -> clock.addAndGet(Duration.ofMinutes(1).toNanos()));
        clock.addAndGet(Duration.ofMinutes(1).toNanos());
        assertThat(queue.snapshot().interactiveShare()).isCloseTo(0.25, org.assertj.core.data.Offset.offset(0.001));
        // Grading does not count, and old runs leave the five-minute window.
        queue.executeInternal(TIMEOUT, remaining -> clock.addAndGet(Duration.ofMinutes(1).toNanos()));
        clock.addAndGet(Duration.ofMinutes(5).toNanos());
        assertThat(queue.snapshot().interactiveShare()).isZero();
    }

    /** A queued grading job that records its start and holds its slot until released. */
    private Thread grading(ExecutionQueue queue, String name, List<String> order, CountDownLatch release)
            throws InterruptedException {
        var admission = queue.reserve(TIMEOUT, Duration.ofMinutes(30));
        var thread = new Thread(() -> admission.execute(remaining -> {
            order.add(name);
            await(release);
            return name;
        }));
        thread.start();
        return thread;
    }

    private Thread interactive(ExecutionQueue queue, String name, List<String> order, CountDownLatch release) {
        var thread = new Thread(() -> queue.execute(TIMEOUT, remaining -> {
            order.add(name);
            await(release);
            return name;
        }));
        thread.start();
        return thread;
    }

    private static void awaitOrder(List<String> order, int size) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (order.size() < size && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(order).hasSize(size);
    }

    @Test
    void interactiveWorkOvertakesQueuedGradingWhileGradingKeepsASlot() throws Exception {
        var queue = new ExecutionQueue(2, 4, clock::get);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        var first = new CountDownLatch(1);
        var rest = new CountDownLatch(1);
        var g1 = grading(queue, "g1", order, first);
        var g2 = grading(queue, "g2", order, rest);
        awaitOrder(order, 2);
        var g3 = grading(queue, "g3", order, rest);
        awaitQueueWait(g3);
        var run = interactive(queue, "run", order, rest);
        awaitQueueWait(run);
        // „Uruchom” is rejected neither by full grading capacity nor queued behind it.
        first.countDown();
        awaitOrder(order, 3);
        assertThat(order.get(2)).isEqualTo("run");
        rest.countDown();
        for (var thread : List.of(g1, g2, g3, run)) thread.join(5000);
        assertThat(order).containsExactly("g1", "g2", "run", "g3");
    }

    @Test
    void gradingAlwaysGetsASlotBackWhenNoneOfItRuns() throws Exception {
        var queue = new ExecutionQueue(2, 4, clock::get);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        var first = new CountDownLatch(1);
        var rest = new CountDownLatch(1);
        var r1 = interactive(queue, "r1", order, rest);
        var r2 = interactive(queue, "r2", order, first);
        awaitOrder(order, 2);
        var g1 = grading(queue, "g1", order, rest);
        awaitQueueWait(g1);
        var r3 = interactive(queue, "r3", order, rest);
        awaitQueueWait(r3);
        first.countDown();
        awaitOrder(order, 3);
        // No grading is running, so the free slot goes to grading even though „Uruchom” waits.
        assertThat(order.get(2)).isEqualTo("g1");
        rest.countDown();
        for (var thread : List.of(r1, r2, g1, r3)) thread.join(5000);
    }

    @Test
    void aSingleSlotAlternatesBetweenGradingAndInteractiveWork() throws Exception {
        var queue = new ExecutionQueue(1, 4, clock::get);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        var release = new CountDownLatch(1);
        var g1 = grading(queue, "g1", order, release);
        awaitOrder(order, 1);
        var g2 = grading(queue, "g2", order, new CountDownLatch(0));
        awaitQueueWait(g2);
        var r1 = interactive(queue, "r1", order, new CountDownLatch(0));
        awaitQueueWait(r1);
        var r2 = interactive(queue, "r2", order, new CountDownLatch(0));
        awaitQueueWait(r2);
        release.countDown();
        for (var thread : List.of(g1, g2, r1, r2)) thread.join(5000);
        assertThat(order).containsExactly("g1", "r1", "g2", "r2");
    }

    @Test
    void quietWorkWaitsForAPauseThenRunsAloneBeforeNewcomers() throws Exception {
        var queue = new ExecutionQueue(2, 4, clock::get);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        var first = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        var quietRelease = new CountDownLatch(1);
        var g1 = grading(queue, "g1", order, first);
        awaitOrder(order, 1);
        var quiet = queue.reserveQuiet(TIMEOUT, Duration.ofMinutes(30), Duration.ofMinutes(3));
        var quietThread = new Thread(() -> quiet.execute(remaining -> {
            order.add("quiet");
            await(quietRelease);
            return "quiet";
        }));
        quietThread.start();
        awaitQueueWait(quietThread);
        // A free slot still goes to grading: the quiet check waits for a natural pause.
        var g2 = grading(queue, "g2", order, second);
        awaitOrder(order, 2);
        assertThat(order.get(1)).isEqualTo("g2");
        first.countDown();
        second.countDown();
        awaitOrder(order, 3);
        assertThat(order.get(2)).isEqualTo("quiet");
        // While it runs alone, newcomers wait.
        var g3 = grading(queue, "g3", order, new CountDownLatch(0));
        awaitQueueWait(g3);
        assertThat(order).hasSize(3);
        quietRelease.countDown();
        for (var thread : List.of(g1, g2, g3, quietThread)) thread.join(5000);
        assertThat(order).containsExactly("g1", "g2", "quiet", "g3");
    }

    @Test
    void quietWorkClaimsTheEngineWhenNoPauseComesWithinItsPatience() throws Exception {
        var queue = new ExecutionQueue(2, 4, clock::get);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        var first = new CountDownLatch(1);
        var g1 = grading(queue, "g1", order, first);
        awaitOrder(order, 1);
        var quiet = queue.reserveQuiet(TIMEOUT, Duration.ofMinutes(30), Duration.ofMinutes(3));
        var quietThread = new Thread(() -> quiet.execute(remaining -> {
            order.add("quiet");
            return "quiet";
        }));
        quietThread.start();
        awaitQueueWait(quietThread);
        clock.addAndGet(Duration.ofMinutes(3).toNanos());
        // A slot is free, but the quiet check ran out of patience: newcomers wait behind it.
        var g2 = grading(queue, "g2", order, new CountDownLatch(0));
        awaitQueueWait(g2);
        assertThat(order).containsExactly("g1");
        first.countDown();
        for (var thread : List.of(g1, g2, quietThread)) thread.join(5000);
        assertThat(order).containsExactly("g1", "quiet", "g2");
        assertThat(queue.snapshot()).isEqualTo(new ExecutionQueue.Snapshot(2, 0, 0, 0, 0, 0.0));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static void awaitQueueWait(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(thread.getState()).isEqualTo(Thread.State.TIMED_WAITING);
    }
}
