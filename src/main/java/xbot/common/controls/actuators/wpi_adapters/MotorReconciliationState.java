package xbot.common.controls.actuators.wpi_adapters;

import java.util.function.BooleanSupplier;

import xbot.common.controls.configuration.CANConfigurationInputs;
import xbot.common.controls.configuration.ConfigurationRevisionTracker;

/**
 * Shared bookkeeping only, guarded by the owning cache's existing state monitor. Native I/O and worker waits must not
 * hold that monitor. Vendor-specific dirty fields and verification stay in their caches; loop/replay gates stay
 * separate.
 */
final class MotorReconciliationState {
    final ConfigurationRevisionTracker revisions;
    volatile boolean ready;
    volatile boolean closed;
    boolean connected;
    boolean neutralPending = true;
    long generation;
    long neutralRevision;
    String detail = "Awaiting initial configuration";
    private int activeCallerOperations;

    MotorReconciliationState(BooleanSupplier workerThread, BooleanSupplier running) {
        revisions = new ConfigurationRevisionTracker(workerThread, running);
    }

    boolean enterCallerOperation() {
        if (closed) {
            return false;
        }
        activeCallerOperations++;
        return true;
    }

    void leaveCallerOperation() {
        activeCallerOperations--;
    }

    boolean closedAndCallersStopped() {
        return closed && activeCallerOperations == 0;
    }

    void disable() {
        ready = false;
        neutralPending = true;
        neutralRevision++;
    }

    void invalidate() {
        disable();
        generation++;
        revisions.invalidate();
        detail = "Configuration unknown after disconnect, reset, or invalidation";
    }

    /** Returns whether the vendor cache must rebuild its dirty/verification state. */
    boolean observeConnection(boolean online, boolean reset) {
        boolean invalidated = !closed && ((connected && !online) || reset);
        if (invalidated) {
            invalidate();
        }
        connected = online;
        if (!online) {
            ready = false;
        }
        return invalidated;
    }

    void confirmNeutral(long operationGeneration, long operationNeutralRevision, boolean success) {
        if (!closed && success && generation == operationGeneration && neutralRevision == operationNeutralRevision) {
            neutralPending = false;
        }
        if (!success) {
            detail = "Neutral request unconfirmed";
        }
    }

    boolean confirm(long operationGeneration, long operationRevision, boolean verified) {
        boolean currentOperation = !closed && generation == operationGeneration && revisions.revision() == operationRevision;
        if (!currentOperation || neutralPending || !verified) {
            return false;
        }
        revisions.confirm(operationRevision);
        ready = true;
        detail = "Configuration confirmed";
        return true;
    }

    boolean synchronizedConfiguration(boolean hasDirty) {
        return !closed && revisions.confirmedRevision() == revisions.revision() && !neutralPending && !hasDirty;
    }

    void captureInputs(CANConfigurationInputs inputs, boolean hasDirty) {
        inputs.supported = true;
        inputs.healthy = connected;
        inputs.ready = ready;
        inputs.synchronizedConfiguration = synchronizedConfiguration(hasDirty);
        inputs.desiredRevision = revisions.revision();
        inputs.confirmedRevision = revisions.confirmedRevision();
        inputs.connectionGeneration = generation;
        inputs.detail = detail;
    }

    void close() {
        closed = true;
        ready = false;
        revisions.close();
    }
}
