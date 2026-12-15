package pl.codelobby.runner.core;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Shared process-local admission with priorities. Work someone waits for synchronously (a participant's
 * „Uruchom”, a host preparing a ranking) starts before queued grading, FIFO within its class; grading
 * keeps at least one slot whenever it waits, so it never starves. Admissions beyond the active capacity
 * wait (up to the pending capacity of their class) for a slot within their own budget.
 *
 * <p>An exclusive admission (one quiet speed-ranking measurement) starts only when nothing else is in
 * flight and runs alone. While it waits it holds back everything that arrived after it (writer
 * preference) instead of letting it overtake; it releases the engine as soon as that measurement ends.
 *
 * <p>A quiet admission (confirming a time-limit verdict on an otherwise idle engine) also runs alone,
 * but it first waits for a natural pause: it starts only when nothing else is running or waiting. If no
 * pause comes within its patience, it claims the engine like an exclusive measurement.
 */
public final class ExecutionQueue {

    /** Upper bound for concurrently dispatched engine operations (Judge0 workers). */
    public static final int MAX_ACTIVE = 8;

    private final int activeCapacity;
    private final int totalCapacity;
    private final ReentrantLock lock = new ReentrantLock(true);
    private final Condition changed = lock.newCondition();
    private final ArrayDeque<Admission> waiting = new ArrayDeque<>();
    private final LongSupplier nanoTime;
    private int active;
    private int runningBatch;
    private int admittedBatch;
    private int admittedInteractive;
    private boolean quarantined;
    private boolean aloneRunning;
    private boolean lastStartedInteractive;
    /** Finished interactive runs of the last minutes: [end, duration] in nanoseconds. */
    private final ArrayDeque<long[]> interactiveUse = new ArrayDeque<>();
    private final long created;

    public ExecutionQueue(int pendingCapacity) {
        this(1, pendingCapacity, System::nanoTime);
    }

    public ExecutionQueue(int activeCapacity, int pendingCapacity) {
        this(activeCapacity, pendingCapacity, System::nanoTime);
    }

    ExecutionQueue(int pendingCapacity, LongSupplier nanoTime) {
        this(1, pendingCapacity, nanoTime);
    }

    ExecutionQueue(int activeCapacity, int pendingCapacity, LongSupplier nanoTime) {
        if (activeCapacity < 1 || activeCapacity > MAX_ACTIVE || pendingCapacity < 0
                || (long) activeCapacity + pendingCapacity > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "Active capacity must be between 1 and " + MAX_ACTIVE + " and total capacity must fit an integer");
        }
        this.activeCapacity = activeCapacity;
        this.totalCapacity = activeCapacity + pendingCapacity;
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.created = nanoTime.getAsLong();
    }

    public int activeCapacity() {
        return activeCapacity;
    }

    /** How far back the share of interactive work is measured. */
    static final long SHARE_WINDOW_NANOS = 5L * 60 * 1_000_000_000;

    /**
     * What the queue holds right now, for capacity estimates. {@code interactiveShare} is the part of all
     * workers' time that „Uruchom” and other interactive work used in the last five minutes.
     */
    public record Snapshot(int workers, int running, int waitingInteractive, int waitingGrading, int waitingQuiet,
            double interactiveShare) {}

    public Snapshot snapshot() {
        lock.lock();
        try {
            int interactive = 0;
            int grading = 0;
            int quiet = 0;
            for (var admission : waiting) {
                switch (admission.mode) {
                    case INTERACTIVE -> interactive++;
                    case QUIET -> quiet++;
                    default -> grading++;
                }
            }
            return new Snapshot(activeCapacity, active, interactive, grading, quiet, interactiveShare());
        } finally {
            lock.unlock();
        }
    }

    /** Caller holds the lock. Busy time of interactive work in the window, over all workers' time. */
    private double interactiveShare() {
        long now = nanoTime.getAsLong();
        long start = Math.max(created, now - SHARE_WINDOW_NANOS);
        while (!interactiveUse.isEmpty() && interactiveUse.peekFirst()[0] < start) {
            interactiveUse.pollFirst();
        }
        long span = now - start;
        if (span <= 0) {
            return 0;
        }
        long busy = 0;
        for (var use : interactiveUse) {
            busy += Math.min(use[1], use[0] - start);
        }
        return Math.min(1.0, busy / ((double) span * activeCapacity));
    }

    /** Fails fast once an unconfirmed engine failure has stopped new work. */
    public void requireAvailable() {
        lock.lock();
        try {
            if (quarantined) {
                throw new ExecutionUnavailableException();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Reserve queued grading before publishing an accepted asynchronous job. The owner must execute or
     * close it. Rejected only when every active slot and the whole pending queue of grading are taken.
     */
    public Admission reserve(Duration timeout) {
        return reserve(timeout, timeout, Mode.BATCH, 0);
    }

    /**
     * Asynchronous work nobody waits on synchronously: it may wait up to {@code maxWait} for a slot and
     * then gets the whole {@code timeout} to run, so a long burst never expires while it is queued.
     */
    public Admission reserve(Duration timeout, Duration maxWait) {
        return reserve(timeout, maxWait, Mode.BATCH, 0);
    }

    /**
     * Runs alone on an idle engine: waits up to {@code maxWait}, first for a natural pause and after
     * {@code patience} by holding back new work until the engine drains. Never rejected for capacity.
     */
    public Admission reserveQuiet(Duration timeout, Duration maxWait, Duration patience) {
        long claim = Objects.requireNonNull(patience, "patience").toNanos();
        if (claim < 0) {
            throw new IllegalArgumentException("Patience must not be negative");
        }
        return reserve(timeout, maxWait, Mode.QUIET, claim);
    }

    /** Someone waits for the answer (Run, ranking preparation): starts before queued grading. */
    public <T> T execute(Duration timeout, Function<Duration, T> operation) {
        Objects.requireNonNull(operation, "operation");
        try (var admission = reserve(timeout, timeout, Mode.INTERACTIVE, 0)) {
            return admission.execute(operation);
        }
    }

    /**
     * Unmeasured engine work of the single speed-ranking worker (compiling and rechecking programs):
     * the grading class and its FIFO order, but it waits rather than being rejected for pending
     * capacity, because the one ranking worker adds at most one such admission.
     */
    public <T> T executeInternal(Duration timeout, Function<Duration, T> operation) {
        Objects.requireNonNull(operation, "operation");
        try (var admission = reserve(timeout, timeout, Mode.INTERNAL, 0)) {
            return admission.execute(operation);
        }
    }

    /**
     * One quiet measured execution: waits until no other execution is in flight, runs alone, then
     * releases the engine. Work that arrived after it waits behind it instead of overtaking it or
     * being rejected. Like {@link #executeInternal}, it is never rejected for pending capacity.
     */
    public <T> T executeExclusive(Duration timeout, Function<Duration, T> operation) {
        Objects.requireNonNull(operation, "operation");
        try (var admission = reserve(timeout, timeout, Mode.EXCLUSIVE, 0)) {
            return admission.execute(operation);
        }
    }

    private Admission reserve(Duration timeout, Duration maxWait, Mode mode, long patience) {
        long budget = Objects.requireNonNull(timeout, "timeout").toNanos();
        long waitBudget = Objects.requireNonNull(maxWait, "maxWait").toNanos();
        if (budget <= 0 || waitBudget <= 0) {
            throw new IllegalArgumentException("Execution timeout must be positive");
        }
        lock.lock();
        try {
            if (quarantined) {
                throw new ExecutionUnavailableException();
            }
            if ((mode == Mode.BATCH && admittedBatch >= totalCapacity)
                    || (mode == Mode.INTERACTIVE && admittedInteractive >= totalCapacity)) {
                throw new RunQueueFullException();
            }
            var admission = new Admission(nanoTime.getAsLong(), budget, waitBudget, mode, patience);
            waiting.addLast(admission);
            if (mode == Mode.BATCH) admittedBatch++;
            if (mode == Mode.INTERACTIVE) admittedInteractive++;
            return admission;
        } finally {
            lock.unlock();
        }
    }

    /**
     * The one admission allowed to start next (it still needs a free engine). Caller holds the lock.
     * Exclusive work and quiet work that ran out of patience keep their place in arrival order and hold
     * back everything behind them. Otherwise waiting interactive work goes first, unless grading waits
     * with no slot of its own (with a single slot: after an interactive start); then the oldest grading. A patient quiet admission goes only when nothing
     * else waits.
     */
    private Admission next() {
        long now = nanoTime.getAsLong();
        Admission oldestInteractive = null;
        Admission oldestGrading = null;
        Admission oldestQuiet = null;
        for (var admission : waiting) {
            if (admission.claimsEngine(now)) {
                // Work that arrived earlier still goes first; nothing that arrived later overtakes it.
                if (oldestInteractive == null && oldestGrading == null) return admission;
                break;
            }
            switch (admission.mode) {
                case INTERACTIVE -> {
                    if (oldestInteractive == null) oldestInteractive = admission;
                }
                case QUIET -> {
                    if (oldestQuiet == null) oldestQuiet = admission;
                }
                default -> {
                    if (oldestGrading == null) oldestGrading = admission;
                }
            }
        }
        // Grading keeps a slot of its own; with a single slot it alternates with interactive work.
        boolean gradingTurn = runningBatch == 0 && (activeCapacity > 1 || lastStartedInteractive);
        if (oldestGrading != null && (oldestInteractive == null || gradingTurn)) return oldestGrading;
        if (oldestInteractive != null) return oldestInteractive;
        return oldestQuiet;
    }

    public final class Admission implements AutoCloseable {
        private final long started;
        private final long budget;
        private final long waitBudget;
        private final Mode mode;
        private final long patience;
        private final AtomicBoolean used = new AtomicBoolean();
        private State state = State.RESERVED;
        /** Set once at dispatch; read without the lock by deadline timers. */
        private volatile boolean dispatched;
        private volatile long dispatchedAt;

        private Admission(long started, long budget, long waitBudget, Mode mode, long patience) {
            this.started = started;
            this.budget = budget;
            this.waitBudget = waitBudget;
            this.mode = mode;
            this.patience = patience;
        }

        public <T> T execute(Function<Duration, T> operation) {
            Objects.requireNonNull(operation, "operation");
            if (!used.compareAndSet(false, true)) {
                throw new IllegalStateException("Execution reservation can only be used once");
            }
            try {
                lock.lockInterruptibly();
                try {
                    if (state == State.CLOSED) {
                        throw new IllegalStateException("Execution reservation is closed");
                    }
                    state = State.WAITING;
                    while (true) {
                        if (quarantined || state == State.CLOSED) {
                            throw new ExecutionUnavailableException();
                        }
                        long remaining = remainingNanos();
                        if (next() == this && mayStart()) {
                            waiting.remove(this);
                            active++;
                            if (batch()) runningBatch++;
                            if (alone()) aloneRunning = true;
                            lastStartedInteractive = mode == Mode.INTERACTIVE;
                            // Queue time never shortens the run: a long queue must not push a
                            // running job past its deadline, which would quarantine the engine.
                            dispatchedAt = nanoTime.getAsLong();
                            dispatched = true;
                            state = State.RUNNING;
                            changed.signalAll();
                            break;
                        }
                        // A patient quiet admission wakes when its patience ends, to claim the engine.
                        long untilClaim = mode == Mode.QUIET && !claimsEngine(nanoTime.getAsLong())
                                ? Math.max(1, started + patience - nanoTime.getAsLong()) : remaining;
                        changed.awaitNanos(Math.min(remaining, untilClaim));
                    }
                } finally {
                    lock.unlock();
                }
                var timeLeft = Duration.ofNanos(remainingNanos());
                try {
                    return operation.apply(timeLeft);
                } catch (RequestValidationException | HostCompilationTimeoutException exception) {
                    throw exception;
                } catch (RuntimeException | Error exception) {
                    lock.lock();
                    try {
                        // Admission release is not proof of engine termination or cleanup.
                        quarantined = true;
                        changed.signalAll();
                    } finally {
                        lock.unlock();
                    }
                    throw exception;
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new ExecutionUnavailableException();
            } finally {
                lock.lock();
                try {
                    if (state == State.RUNNING) {
                        active--;
                        if (batch()) runningBatch--;
                        if (alone()) aloneRunning = false;
                        if (mode == Mode.INTERACTIVE) {
                            long now = nanoTime.getAsLong();
                            interactiveUse.addLast(new long[] {now, now - dispatchedAt});
                        }
                    }
                    release();
                } finally {
                    lock.unlock();
                }
            }
        }

        /**
         * Monotonic budget. Waiting for a slot may use the whole wait budget; once dispatched, the
         * operation gets its whole run budget, counted from dispatch.
         */
        public Duration remainingTime() {
            return Duration.ofNanos(remainingNanos());
        }

        /** Stop new work when termination is unconfirmed. Running capacity is not released here. */
        public void quarantine() {
            lock.lock();
            try {
                quarantined = true;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        /** Closing an unused or waiting reservation cancels it. Running work retains capacity. */
        @Override
        public void close() {
            lock.lock();
            try {
                if (state != State.RUNNING) {
                    release();
                }
            } finally {
                lock.unlock();
            }
        }

        private boolean batch() {
            return mode == Mode.BATCH || mode == Mode.INTERNAL;
        }

        private boolean alone() {
            return mode == Mode.EXCLUSIVE || mode == Mode.QUIET;
        }

        /** Holds back the work behind it: exclusive always, quiet once its patience ran out. */
        private boolean claimsEngine(long now) {
            return mode == Mode.EXCLUSIVE || (mode == Mode.QUIET && now - started >= patience);
        }

        /** Work that runs alone needs an idle engine; other work a free slot and nothing alone running. */
        private boolean mayStart() {
            return alone() ? active == 0 : !aloneRunning && active < activeCapacity;
        }

        private void release() {
            if (state != State.CLOSED) {
                waiting.remove(this);
                state = State.CLOSED;
                if (mode == Mode.BATCH) admittedBatch--;
                if (mode == Mode.INTERACTIVE) admittedInteractive--;
                changed.signalAll();
            }
        }

        private long remainingNanos() {
            long remaining = dispatched ? budget - (nanoTime.getAsLong() - dispatchedAt)
                    : waitBudget - (nanoTime.getAsLong() - started);
            if (remaining <= 0) {
                throw new RunDeadlineExceededException();
            }
            return remaining;
        }
    }

    private enum Mode {
        /** Someone waits for the answer synchronously. */
        INTERACTIVE,
        /** Queued grading. */
        BATCH,
        /** The ranking worker's unmeasured work: grading class, never rejected. */
        INTERNAL,
        /** One ranking measurement: runs alone, holds back what arrived after it. */
        EXCLUSIVE,
        /** Confirms a verdict alone: waits for a pause, then claims the engine. */
        QUIET
    }

    private enum State {
        RESERVED,
        WAITING,
        RUNNING,
        CLOSED
    }
}
