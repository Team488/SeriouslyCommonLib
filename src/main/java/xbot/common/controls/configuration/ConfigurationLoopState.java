package xbot.common.controls.configuration;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import xbot.common.logging.assertion.RobotAssertionManager;

/**
 * Publishes configuration observations only at input-frame boundaries. Live workers never change the caller's view
 * mid-loop; replay consumes the same frames without workers. Caller-order IDs survive asynchronous revision changes.
 */
public final class ConfigurationLoopState {
    private final BooleanSupplier replay;
    private final BooleanSupplier running;
    private final ArrayList<LoopHandle> pending = new ArrayList<>();
    private final CANConfigurationInputs inputs = new CANConfigurationInputs();
    private long nextRequestId;
    private long publishedGeneration;
    private long publishedRevision;
    private long publishedConfirmedRevision = -1;
    private boolean publishedSupported;
    private boolean publishedReady;
    private boolean publishedSynchronized;
    private String publishedDetail = inputs.detail;
    private boolean disablingBarrier;
    private boolean closed;
    private boolean hasBeenReady;
    private LoopHandle latestAccepted;

    public ConfigurationLoopState(BooleanSupplier replay, BooleanSupplier running) {
        this.replay = replay;
        this.running = running;
    }

    public CANConfigurationInputs inputs() {
        return inputs;
    }

    /** Callers explicitly distinguish accepted work from rejection, which must not replace the protected revision. */
    public synchronized ConfigurationApplyHandle observe(ConfigurationApplyHandle delegate, boolean disablesControl, boolean accepted) {
        LoopHandle handle = new LoopHandle(++nextRequestId, delegate);
        if (closed) {
            handle.cancel();
            return handle;
        }
        if (accepted && disablesControl) {
            disablingBarrier = true;
        }
        if (accepted) {
            latestAccepted = handle;
        }
        pending.add(handle);
        return handle;
    }

    /** Discard a collector's partial writes and publish a gated frame with the last validated revisions. */
    synchronized void captureFailure(String detail) {
        disablingBarrier = true;
        publishedDetail = detail;
        inputs.supported = publishedSupported;
        inputs.healthy = false;
        inputs.ready = false;
        inputs.synchronizedConfiguration = false;
        inputs.desiredRevision = publishedRevision;
        inputs.confirmedRevision = publishedConfirmedRevision;
        inputs.connectionGeneration = publishedGeneration;
        inputs.detail = detail;
        inputs.clearOutcomes();
    }

    /** Capture after the device's raw state, before logging. Called only on the robot thread. */
    public synchronized void captureOutcomes() {
        int count = 0;
        for (int i = 0; i < pending.size(); i++) {
            LoopHandle handle = pending.get(i);
            handle.capturedResult = handle.delegate.poll();
            if (!handle.announced || handle.capturedResult.isPresent()) {
                count++;
            }
        }
        if (inputs.requestIds.length != count) {
            inputs.requestIds = new long[count];
            inputs.requestedRevisions = new long[count];
            inputs.outcomeConfirmedRevisions = new long[count];
            inputs.outcomes = new String[count];
            inputs.outcomeDetails = new String[count];
        }
        int index = 0;
        for (int i = 0; i < pending.size(); i++) {
            LoopHandle handle = pending.get(i);
            var result = handle.capturedResult;
            if (!handle.announced || result.isPresent()) {
                inputs.requestIds[index] = handle.id;
                inputs.requestedRevisions[index] = handle.delegate.requestedRevision();
                inputs.outcomeConfirmedRevisions[index] = result.isPresent() ? result.get().confirmedRevision() : -1;
                inputs.outcomes[index] = result.isPresent() ? result.get().outcome().name() : "PENDING";
                inputs.outcomeDetails[index] = result.isPresent() ? result.get().detail() : "";
                index++;
            }
        }
    }

    /** Apply only the just-logged live frame, or the replay-loaded frame. No hardware reads or wall-clock decisions. */
    public synchronized void publish() {
        if (closed) {
            return;
        }
        int count = inputs.requestIds.length;
        if (inputs.requestedRevisions.length != count || inputs.outcomeConfirmedRevisions.length != count
                || inputs.outcomes.length != count || inputs.outcomeDetails.length != count) {
            invalidFrame("Mismatched configuration replay event arrays");
            return;
        }
        for (int i = 0; i < count; i++) {
            LoopHandle handle = find(inputs.requestIds[i]);
            if (handle == null) {
                invalidFrame("Configuration replay request order differs from the recording");
                return;
            }
            if (inputs.outcomes[i] == null || inputs.outcomeDetails[i] == null) {
                invalidFrame("Null configuration replay outcome");
                return;
            }
            if (handle.announced && handle.requested != inputs.requestedRevisions[i]) {
                invalidFrame("Configuration replay request revision changed");
                return;
            }
            for (int previous = 0; previous < i; previous++) {
                if (inputs.requestIds[previous] == inputs.requestIds[i]) {
                    invalidFrame("Duplicate configuration replay request ID");
                    return;
                }
            }
            if (!"PENDING".equals(inputs.outcomes[i])) {
                try {
                    ConfigurationApplyOutcome outcome = ConfigurationApplyOutcome.valueOf(inputs.outcomes[i]);
                    if (outcome == ConfigurationApplyOutcome.APPLIED
                            && (inputs.requestedRevisions[i] < 0 || inputs.outcomeConfirmedRevisions[i] < inputs.requestedRevisions[i])) {
                        invalidFrame("Configuration replay success does not confirm its requested revision");
                        return;
                    }
                } catch (IllegalArgumentException failure) {
                    invalidFrame("Unknown configuration replay outcome");
                    return;
                }
            }
        }
        if (inputs.connectionGeneration < publishedGeneration || inputs.desiredRevision < publishedRevision) {
            invalidFrame("Configuration replay state regressed");
            return;
        }
        boolean validRevisions = inputs.confirmedRevision >= -1 && inputs.confirmedRevision <= inputs.desiredRevision;
        boolean validSynchronization = !inputs.synchronizedConfiguration || inputs.confirmedRevision == inputs.desiredRevision;
        if (!validRevisions || !validSynchronization) {
            invalidFrame("Inconsistent configuration replay revisions");
            return;
        }
        publishedGeneration = inputs.connectionGeneration;
        publishedRevision = inputs.desiredRevision;
        publishedConfirmedRevision = inputs.confirmedRevision;
        publishedSupported = inputs.supported;
        publishedReady = inputs.ready;
        publishedSynchronized = inputs.synchronizedConfiguration;
        publishedDetail = inputs.detail;
        for (int i = 0; i < count; i++) {
            LoopHandle handle = find(inputs.requestIds[i]);
            handle.requested = inputs.requestedRevisions[i];
            handle.announced = true;
            if (!"PENDING".equals(inputs.outcomes[i])) {
                ConfigurationApplyOutcome outcome = ConfigurationApplyOutcome.valueOf(inputs.outcomes[i]);
                handle.result = Optional.of(new ConfigurationApplyResult(outcome, handle.requested,
                        inputs.outcomeConfirmedRevisions[i], inputs.outcomeDetails[i]));
            }
        }
        for (int i = pending.size() - 1; i >= 0; i--) {
            if (pending.get(i).result.isPresent()) {
                pending.remove(i);
            }
        }
        // Recovery can satisfy the barrier without changing a superseded request's historical result.
        boolean latestRevisionConfirmed = latestAccepted == null || (latestAccepted.announced
                && latestAccepted.requested >= 0 && inputs.confirmedRevision >= latestAccepted.requested);
        if (inputs.ready && inputs.synchronizedConfiguration && latestRevisionConfirmed) {
            disablingBarrier = false;
        }
        hasBeenReady |= ready();
        notifyAll();
    }

    private void invalidFrame(String detail) {
        disablingBarrier = true;
        publishedDetail = detail;
        inputs.ready = false;
        inputs.synchronizedConfiguration = false;
        inputs.detail = detail;
        RobotAssertionManager.fail(detail);
    }

    private LoopHandle find(long id) {
        for (int i = 0; i < pending.size(); i++) {
            if (pending.get(i).id == id) {
                return pending.get(i);
            }
        }
        return null;
    }

    public synchronized boolean ready() {
        return !closed && !disablingBarrier && publishedReady;
    }

    public synchronized boolean hasBeenReady() {
        return hasBeenReady;
    }

    public synchronized void disableControl() {
        disablingBarrier = true;
    }

    public synchronized boolean synchronizedConfiguration() {
        return !closed && !disablingBarrier && publishedSynchronized;
    }

    public synchronized CANDeviceConfigurationStatus status() {
        return new CANDeviceConfigurationStatus(publishedSupported, publishedRevision, publishedConfirmedRevision,
                publishedGeneration, synchronizedConfiguration(), publishedDetail);
    }

    /** Shutdown retains cancellation for pending handles and releases waiters without replacing historical results. */
    public synchronized void close() {
        closed = true;
        captureFailure("Device or service closed");
        for (int index = 0; index < pending.size(); index++) {
            pending.get(index).cancel();
        }
        pending.clear();
        notifyAll();
    }

    private final class LoopHandle implements ConfigurationApplyHandle {
        private final long id;
        private final ConfigurationApplyHandle delegate;
        private long requested = -1;
        private boolean announced;
        private Optional<ConfigurationApplyResult> result = Optional.empty();
        private Optional<ConfigurationApplyResult> capturedResult = Optional.empty();

        LoopHandle(long id, ConfigurationApplyHandle delegate) {
            this.id = id;
            this.delegate = delegate;
        }

        private void cancel() {
            result = Optional.of(new ConfigurationApplyResult(ConfigurationApplyOutcome.CANCELLED, requested,
                    publishedConfirmedRevision, "Device or service closed"));
        }

        @Override
        public long requestedRevision() {
            synchronized (ConfigurationLoopState.this) {
                return requested;
            }
        }

        @Override
        public Optional<ConfigurationApplyResult> poll() {
            synchronized (ConfigurationLoopState.this) {
                return result;
            }
        }

        @Override
        public ConfigurationApplyResult await(Duration timeout) {
            synchronized (ConfigurationLoopState.this) {
                if (AsyncCANRequestService.isWorkerThread()) {
                    return transientResult(ConfigurationApplyOutcome.REJECTED, "CAN workers cannot wait for configuration inputs");
                }
                long budget;
                try {
                    if (timeout == null || timeout.isNegative()) {
                        return transientResult(ConfigurationApplyOutcome.INVALID_REQUEST, "A finite nonnegative timeout is required");
                    }
                    budget = timeout.toNanos();
                } catch (ArithmeticException failure) {
                    return transientResult(ConfigurationApplyOutcome.INVALID_REQUEST, "Timeout exceeds supported duration");
                }
                if (result.isPresent()) {
                    return result.get();
                }
                if (replay.getAsBoolean()) {
                    return transientResult(ConfigurationApplyOutcome.TIMED_OUT, "Confirmation inputs pending; reconciliation continues");
                }
                if (!running.getAsBoolean()) {
                    return transientResult(ConfigurationApplyOutcome.REJECTED, "CAN service is not running");
                }
                long start = System.nanoTime();
                while (result.isEmpty()) {
                    long remaining = budget - (System.nanoTime() - start);
                    if (remaining <= 0) {
                        return transientResult(ConfigurationApplyOutcome.TIMED_OUT, "Confirmation inputs pending; reconciliation continues");
                    }
                    try {
                        ConfigurationLoopState.this.wait(remaining / 1_000_000, (int) (remaining % 1_000_000));
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        return transientResult(ConfigurationApplyOutcome.INTERRUPTED, "Confirmation input wait interrupted");
                    }
                }
                return result.get();
            }
        }

        private ConfigurationApplyResult transientResult(ConfigurationApplyOutcome outcome, String detail) {
            return new ConfigurationApplyResult(outcome, requested, publishedConfirmedRevision, detail);
        }
    }
}
