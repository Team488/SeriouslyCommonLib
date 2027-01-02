package xbot.common.controls.actuators.wpi_adapters;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import com.ctre.phoenix6.StatusCode;
import com.ctre.phoenix6.configs.TalonFXConfiguration;
import com.ctre.phoenix6.controls.ControlRequest;
import com.ctre.phoenix6.signals.InvertedValue;

import org.wpilib.units.measure.Angle;

import xbot.common.controls.actuators.ManagedMotorConfiguration;
import xbot.common.controls.configuration.CANConfigurationInputs;
import xbot.common.controls.configuration.CANDeviceConfigurationStatus;
import xbot.common.controls.configuration.ConfigurationApplyHandle;
import xbot.common.controls.configuration.ConfigurationApplyOutcome;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;
import xbot.common.controls.configuration.ConfigurationRevisionTracker;

/**
 * Desired-state reconciler. Only the bus worker touches the reusable native buffer. The short state lock never
 * surrounds native configuration I/O.
 */
final class TalonFxConfigurationCache implements ManagedMotorConfiguration {
    static final long RETRY_NANOS = 250_000_000L;

    interface Transport {
        StatusCode write(TalonFXConfiguration buffer);

        StatusCode neutral();

        StatusCode setFrequency(double hertz);

        boolean connected();

        boolean resetOccurred();

        StatusCode control(ControlRequest request);

        StatusCode position(Angle position);
    }

    private final Transport transport;
    private final Object commandLock;
    private final LongSupplier retryDelay;
    private final MotorReconciliationState state;
    private final TalonFXConfiguration desiredConfig = new TalonFXConfiguration();
    private TalonFXConfiguration writeConfig;
    private long writeRevision = -1;
    private final Map<String, TalonFxDesiredUpdate.Change> desired = new LinkedHashMap<>();
    private boolean dirty;
    private boolean frequencyDirty;
    private boolean ownsFrequency;
    private double frequency;
    private Runnable wake = () -> {
    };

    TalonFxConfigurationCache(Transport transport, BooleanSupplier workerThread, BooleanSupplier running) {
        this(transport, workerThread, running, new Object());
    }

    TalonFxConfigurationCache(Transport transport, BooleanSupplier workerThread, BooleanSupplier running, Object commandLock) {
        this(transport, workerThread, running, commandLock, () -> RETRY_NANOS);
    }

    TalonFxConfigurationCache(Transport transport, BooleanSupplier workerThread, BooleanSupplier running, Object commandLock,
            LongSupplier retryDelay) {
        this.transport = transport;
        this.commandLock = commandLock;
        this.retryDelay = retryDelay;
        state = new MotorReconciliationState(workerThread, running);
    }

    StatusCode control(ControlRequest request) {
        return control(request, true);
    }

    StatusCode control(ControlRequest request, boolean controlAllowed) {
        synchronized (commandLock) {
            if (!enterCallerOperation()) {
                return StatusCode.InvalidParamValue;
            }
            try {
                checkConnection();
                if (!controlAllowed || !ready()) {
                    transport.neutral();
                    return StatusCode.InvalidParamValue;
                }
                return transport.control(request);
            } finally {
                leaveCallerOperation();
            }
        }
    }

    @Override
    public boolean stop() {
        synchronized (commandLock) {
            if (!enterCallerOperation()) {
                return false;
            }
            try {
                return transport.neutral().isOK();
            } finally {
                leaveCallerOperation();
            }
        }
    }

    StatusCode position(Angle position) {
        synchronized (commandLock) {
            if (!enterCallerOperation()) {
                return StatusCode.InvalidParamValue;
            }
            try {
                checkConnection();
                return ready() ? transport.position(position) : StatusCode.InvalidParamValue;
            } finally {
                leaveCallerOperation();
            }
        }
    }

    private synchronized boolean enterCallerOperation() {
        return state.enterCallerOperation();
    }

    private synchronized void leaveCallerOperation() {
        state.leaveCallerOperation();
    }

    /** Logical closure rejects new callers; existing callers must finish before native disposal. */
    @Override
    public synchronized boolean closedAndCallersStopped() {
        return state.closedAndCallersStopped();
    }

    private void checkConnection() {
        boolean connected = transport.connected();
        boolean reset = transport.resetOccurred();
        synchronized (this) {
            if (state.observeConnection(connected, reset)) {
                markOwnedDirty();
                wake.run();
            }
        }
    }

    @Override
    public synchronized void setWake(Runnable wake) {
        this.wake = wake;
    }

    synchronized ConfigurationApplyHandle update(TalonFxDesiredUpdate update, Double updateFrequency, ConfigurationApplyPolicy policy) {
        if (state.closed) {
            return ConfigurationRevisionTracker.completed(ConfigurationApplyOutcome.CANCELLED, "Device configuration is closed");
        }
        boolean changed = false;
        for (var entry : update.changes.entrySet()) {
            var previous = desired.get(entry.getKey());
            if (previous == null || !Objects.equals(previous.value(), entry.getValue().value())) {
                desired.put(entry.getKey(), entry.getValue());
                entry.getValue().apply().accept(desiredConfig);
                dirty = true;
                changed = true;
            }
        }
        if (updateFrequency != null && (!ownsFrequency || Double.compare(frequency, updateFrequency) != 0)) {
            ownsFrequency = true;
            frequency = updateFrequency;
            frequencyDirty = true;
            changed = true;
        }
        if (changed) {
            state.revisions.changed();
            state.detail = "Desired configuration pending";
        }
        if (policy == ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED) {
            if (!changed) {
                state.revisions.invalidate();
            }
            state.disable();
            markOwnedDirty();
        }
        wake.run();
        return state.revisions.observe();
    }

    @Override
    public synchronized ConfigurationApplyHandle request(ConfigurationApplyPolicy policy) {
        if (state.closed) {
            return ConfigurationRevisionTracker.completed(ConfigurationApplyOutcome.CANCELLED, "Device configuration is closed");
        }
        if (policy == ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED) {
            state.disable();
            markOwnedDirty();
            state.revisions.invalidate();
        }
        wake.run();
        return state.revisions.observe();
    }

    @Override
    public synchronized void invalidate() {
        if (!state.closed) {
            invalidateState();
            wake.run();
        }
    }

    synchronized void observeUnavailable() {
        if (!state.closed && (state.connected || state.ready)) {
            invalidateState();
        }
        state.connected = false;
        state.ready = false;
    }

    private void invalidateState() {
        state.invalidate();
        markOwnedDirty();
    }

    private void markOwnedDirty() {
        dirty = !desired.isEmpty();
        frequencyDirty = ownsFrequency;
    }

    boolean ready() {
        return state.ready && !state.closed;
    }

    synchronized boolean synchronizedConfiguration() {
        return state.synchronizedConfiguration(hasDirty());
    }

    synchronized CANDeviceConfigurationStatus status() {
        return new CANDeviceConfigurationStatus(true, state.revisions.revision(), state.revisions.confirmedRevision(), state.generation,
                synchronizedConfiguration(), state.detail);
    }

    @Override
    public synchronized void captureInputs(CANConfigurationInputs target) {
        state.captureInputs(target, hasDirty());
    }

    synchronized boolean inverted() {
        var change = desired.get("inversion");
        return change != null && change.value() == InvertedValue.Clockwise_Positive;
    }

    /** One SDK transport operation per turn; configuration serialization is owned by the SDK. */
    @Override
    public long step() {
        try {
            return attempt();
        } catch (RuntimeException failure) {
            synchronized (this) {
                if (state.ready) {
                    invalidateState();
                } else {
                    state.neutralPending = true;
                }
                state.detail = "Native configuration operation threw; retry pending";
            }
            return retryDelay.getAsLong();
        }
    }

    private long attempt() {
        if (state.closed) {
            return -1;
        }
        synchronized (commandLock) {
            checkConnection();
        }
        synchronized (this) {
            if (!state.connected) {
                state.ready = false;
                state.detail = "Device unavailable";
                return retryDelay.getAsLong();
            }
        }
        long operationGeneration;
        long operationNeutralRevision;
        boolean neutral;
        synchronized (this) {
            operationGeneration = state.generation;
            operationNeutralRevision = state.neutralRevision;
            neutral = state.neutralPending;
        }
        if (neutral) {
            StatusCode result = transport.neutral();
            synchronized (this) {
                state.confirmNeutral(operationGeneration, operationNeutralRevision, result.isOK());
            }
            return result.isOK() ? 0 : retryDelay.getAsLong();
        }
        TalonFXConfiguration write;
        long operationRevision;
        synchronized (this) {
            operationRevision = state.revisions.revision();
            if (dirty && writeRevision != operationRevision) {
                writeConfig = desiredConfig.clone();
                writeRevision = operationRevision;
            }
            write = dirty ? writeConfig : null;
        }
        if (write != null) {
            StatusCode result = transport.write(write);
            synchronized (this) {
                if (state.closed || state.generation != operationGeneration || operationRevision != state.revisions.revision()) {
                    return 0;
                }
                if (!result.isOK()) {
                    state.detail = "SDK configuration apply failed; retry pending";
                    return retryDelay.getAsLong();
                }
                dirty = false;
            }
            return 0;
        }
        double requestedFrequency;
        boolean applyFrequency;
        synchronized (this) {
            applyFrequency = frequencyDirty;
            requestedFrequency = frequency;
        }
        if (applyFrequency) {
            StatusCode result = transport.setFrequency(requestedFrequency);
            synchronized (this) {
                if (result.isOK() && operationGeneration == state.generation && operationRevision == state.revisions.revision()) {
                    frequencyDirty = false;
                } else {
                    state.detail = "Status frequency unconfirmed";
                }
            }
            return result.isOK() ? 0 : retryDelay.getAsLong();
        }
        synchronized (commandLock) {
            synchronized (this) {
                state.confirm(operationGeneration, state.revisions.revision(), !hasDirty());
            }
        }
        // Continue checking cached connectivity/reset information even without a robot-loop callback.
        return retryDelay.getAsLong();
    }

    private boolean hasDirty() {
        return frequencyDirty || dirty;
    }

    @Override
    public synchronized void close() {
        state.close();
        dirty = false;
    }
}
