package xbot.common.controls.configuration;

import java.time.Duration;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import xbot.common.concurrent.RevisionObservation;
import xbot.common.concurrent.RevisionResult;
import xbot.common.concurrent.RevisionTracker;

/** Adapts generic revision tracking to CAN outcomes and bounded waits. Does not perform hardware I/O. */
public final class ConfigurationRevisionTracker {
    private final BooleanSupplier workerThread;
    private final BooleanSupplier running;
    private final RevisionTracker revisions = new RevisionTracker();
    private Observation current;

    public ConfigurationRevisionTracker(BooleanSupplier workerThread, BooleanSupplier running) {
        this.workerThread = workerThread;
        this.running = running;
        current = new Observation(revisions.observe());
    }

    /** Commits a different desired revision and completes any older pending observer as superseded. */
    public synchronized long changed() {
        long previous = revisions.desiredRevision();
        long revision = revisions.advance();
        if (revision != previous) {
            current = new Observation(revisions.observe());
            notifyAll();
        }
        return revision;
    }

    public synchronized ConfigurationApplyHandle observe() {
        return current;
    }

    public synchronized long revision() {
        return revisions.desiredRevision();
    }

    public synchronized long confirmedRevision() {
        return revisions.confirmedRevision();
    }

    public synchronized void confirm(long expectedRevision) {
        if (revisions.confirm(expectedRevision)) {
            notifyAll();
        }
    }

    /** Invalidates previous confirmation even when desired numeric values did not change. */
    public synchronized void invalidate() {
        long previous = revisions.desiredRevision();
        if (revisions.invalidate() != previous) {
            current = new Observation(revisions.observe());
            notifyAll();
        }
    }

    public synchronized void close() {
        revisions.close();
        notifyAll();
    }

    public static ConfigurationApplyHandle completed(ConfigurationApplyOutcome outcome, String detail) {
        ConfigurationRevisionTracker tracker = new ConfigurationRevisionTracker(() -> false, () -> true);
        synchronized (tracker) {
            // APPLIED can only be produced by confirmation, not fabricated by a public factory.
            tracker.current.result = Optional.of(new ConfigurationApplyResult(
                    outcome == ConfigurationApplyOutcome.APPLIED ? ConfigurationApplyOutcome.INVALID_REQUEST : outcome,
                    tracker.current.requested, tracker.confirmedRevision(), detail));
            return tracker.current;
        }
    }

    private static ConfigurationApplyResult configurationResult(RevisionResult result) {
        ConfigurationApplyOutcome outcome;
        String detail;
        switch (result.outcome()) {
            case CONFIRMED:
                outcome = ConfigurationApplyOutcome.APPLIED;
                detail = "Configuration confirmed";
                break;
            case SUPERSEDED:
                outcome = ConfigurationApplyOutcome.SUPERSEDED;
                detail = "Replaced by newer desired settings";
                break;
            case CANCELLED:
                outcome = ConfigurationApplyOutcome.CANCELLED;
                detail = "Device or service closed";
                break;
            default:
                outcome = ConfigurationApplyOutcome.FAILED;
                detail = "Unknown revision outcome";
                break;
        }
        return new ConfigurationApplyResult(outcome, result.requestedRevision(), result.confirmedRevision(), detail);
    }

    private final class Observation implements ConfigurationApplyHandle {
        private final long requested;
        private final RevisionObservation observation;
        private Optional<ConfigurationApplyResult> result = Optional.empty();

        Observation(RevisionObservation observation) {
            this.observation = observation;
            this.requested = observation.requestedRevision();
        }

        @Override
        public long requestedRevision() {
            return requested;
        }

        @Override
        public Optional<ConfigurationApplyResult> poll() {
            synchronized (ConfigurationRevisionTracker.this) {
                if (result.isEmpty()) {
                    result = observation.poll().map(ConfigurationRevisionTracker::configurationResult);
                }
                return result;
            }
        }

        @Override
        public ConfigurationApplyResult await(Duration timeout) {
            synchronized (ConfigurationRevisionTracker.this) {
                if (workerThread.getAsBoolean()) {
                    return transientResult(ConfigurationApplyOutcome.REJECTED, "CAN workers cannot block awaiting configuration");
                }
                if (timeout == null || timeout.isNegative()) {
                    return transientResult(ConfigurationApplyOutcome.INVALID_REQUEST, "A nonnegative finite timeout is required");
                }
                long budget;
                try {
                    budget = timeout.toNanos();
                } catch (ArithmeticException exception) {
                    return transientResult(ConfigurationApplyOutcome.INVALID_REQUEST, "Timeout exceeds supported duration");
                }
                if (poll().isPresent()) {
                    return result.get();
                }
                if (!running.getAsBoolean()) {
                    return transientResult(ConfigurationApplyOutcome.REJECTED, "CAN service is not running");
                }
                long start = System.nanoTime();
                while (poll().isEmpty()) {
                    long remaining = budget - (System.nanoTime() - start);
                    if (remaining <= 0) {
                        return transientResult(ConfigurationApplyOutcome.TIMED_OUT, "Confirmation wait timed out; reconciliation continues");
                    }
                    try {
                        long millis = remaining / 1_000_000;
                        int nanos = (int) (remaining % 1_000_000);
                        ConfigurationRevisionTracker.this.wait(millis, nanos);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        return transientResult(ConfigurationApplyOutcome.INTERRUPTED, "Confirmation wait interrupted; reconciliation continues");
                    }
                }
                return result.get();
            }
        }

        private ConfigurationApplyResult transientResult(ConfigurationApplyOutcome outcome, String detail) {
            return new ConfigurationApplyResult(outcome, requested, confirmedRevision(), detail);
        }
    }
}
