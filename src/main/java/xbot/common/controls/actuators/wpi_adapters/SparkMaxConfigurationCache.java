package xbot.common.controls.actuators.wpi_adapters;

import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import com.revrobotics.spark.SparkBase;
import com.revrobotics.spark.config.SparkMaxConfig;

import xbot.common.controls.actuators.ManagedMotorConfiguration;
import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.configuration.CANConfigurationInputs;
import xbot.common.controls.configuration.ConfigurationApplyHandle;
import xbot.common.controls.configuration.ConfigurationApplyOutcome;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;
import xbot.common.controls.configuration.ConfigurationRevisionTracker;

/** Worker-owned synchronous SDK apply with immediate caller-side output gates. */
final class SparkMaxConfigurationCache implements ManagedMotorConfiguration {
    interface Transport {
        boolean connected();

        boolean resetOccurred();

        boolean neutral();

        boolean write(SparkMaxConfig config);

        boolean control(SparkBase.ControlType type, double value, int slot, double feedForward);

        boolean position(double rotations);
    }

    private final Transport transport;
    private final Object commandLock;
    private final LongSupplier retryDelay;
    private final MotorReconciliationState state;
    private final SparkMaxConfig desired = new SparkMaxConfig();
    private SparkMaxConfig writeConfig;
    private long writeRevision = -1;
    private boolean ownsConfiguration;
    private boolean dirty;
    private boolean inverted;
    private double minPower = -1;
    private double maxPower = 1;
    private Runnable wake = () -> {
    };

    SparkMaxConfigurationCache(Transport transport, Object commandLock, BooleanSupplier workerThread,
            BooleanSupplier running, LongSupplier retryDelay) {
        this.transport = transport;
        this.commandLock = commandLock;
        this.retryDelay = retryDelay;
        state = new MotorReconciliationState(workerThread, running);
    }

    @Override
    public synchronized void setWake(Runnable wake) {
        this.wake = wake;
    }

    synchronized ConfigurationApplyHandle update(MotorConfigurationUpdate update, ConfigurationApplyPolicy policy) {
        if (state.closed) {
            return ConfigurationRevisionTracker.completed(ConfigurationApplyOutcome.CANCELLED, "Device configuration is closed");
        }
        String before = desired.flatten();
        desired.apply(SparkMaxDesiredUpdate.config(update));
        boolean changed = !before.equals(desired.flatten());
        ownsConfiguration |= changed;
        if (update.outputConfig() != null) {
            inverted = update.outputConfig().inversionType() == xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig.InversionType.Inverted;
        }
        if (update.powerRange() != null) {
            minPower = (float) update.powerRange().min();
            maxPower = (float) update.powerRange().max();
        }
        if (changed) {
            dirty = true;
            state.revisions.changed();
            state.detail = "Desired configuration pending";
        }
        if (policy == ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED) {
            if (!changed) {
                state.revisions.invalidate();
            }
            disable();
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
            state.revisions.invalidate();
            disable();
        }
        wake.run();
        return state.revisions.observe();
    }

    private void disable() {
        state.disable();
        prepareRecovery();
    }

    private void prepareRecovery() {
        dirty = ownsConfiguration;
    }

    @Override
    public synchronized void invalidate() {
        if (!state.closed) {
            state.invalidate();
            prepareRecovery();
            wake.run();
        }
    }

    private void checkConnection() {
        boolean online = transport.connected();
        boolean reset = transport.resetOccurred();
        synchronized (this) {
            if (state.observeConnection(online, reset)) {
                prepareRecovery();
                wake.run();
            }
        }
    }

    boolean control(SparkBase.ControlType type, double value, int slot, double feedForward) {
        return control(type, value, slot, feedForward, true);
    }

    boolean control(SparkBase.ControlType type, double value, int slot, double feedForward, boolean controlAllowed) {
        synchronized (commandLock) {
            if (!enterCallerOperation()) {
                return false;
            }
            try {
                checkConnection();
                boolean ready;
                synchronized (this) {
                    ready = state.ready;
                }
                if (!controlAllowed || !ready) {
                    transport.neutral();
                    return false;
                }
                return transport.control(type, value, slot, feedForward);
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
                return transport.neutral();
            } finally {
                leaveCallerOperation();
            }
        }
    }

    boolean position(double rotations) {
        synchronized (commandLock) {
            if (!enterCallerOperation()) {
                return false;
            }
            try {
                checkConnection();
                synchronized (this) {
                    if (!state.ready) {
                        return false;
                    }
                }
                return transport.position(rotations);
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

    synchronized double clampPower(double power) {
        return Math.clamp(power, minPower, maxPower);
    }

    synchronized boolean inverted() {
        return inverted;
    }

    @Override
    public synchronized void captureInputs(CANConfigurationInputs inputs) {
        state.captureInputs(inputs, dirty);
    }

    @Override
    public long step() {
        try {
            return attempt();
        } catch (RuntimeException failure) {
            synchronized (this) {
                if (state.ready) {
                    invalidate();
                } else {
                    state.neutralPending = true;
                }
                state.detail = "Native configuration operation threw; retry pending";
            }
            return retryDelay.getAsLong();
        }
    }

    private long attempt() {
        synchronized (this) {
            if (state.closed) {
                return -1;
            }
        }
        synchronized (commandLock) {
            checkConnection();
        }
        long operationGeneration;
        long operationNeutralRevision;
        synchronized (this) {
            if (!state.connected) {
                state.detail = "Device unavailable";
                return retryDelay.getAsLong();
            }
            operationGeneration = state.generation;
            operationNeutralRevision = state.neutralPending ? state.neutralRevision : -1;
        }
        if (operationNeutralRevision >= 0) {
            boolean success;
            synchronized (commandLock) {
                success = transport.neutral();
            }
            synchronized (this) {
                state.confirmNeutral(operationGeneration, operationNeutralRevision, success);
            }
            return success ? 0 : retryDelay.getAsLong();
        }
        long revision;
        SparkMaxConfig write;
        synchronized (this) {
            revision = state.revisions.revision();
            if (dirty && writeRevision != revision) {
                writeConfig = new SparkMaxConfig().apply(desired);
                writeRevision = revision;
            }
            write = dirty ? writeConfig : null;
        }
        if (write != null) {
            boolean success = transport.write(write);
            synchronized (this) {
                if (state.closed || state.generation != operationGeneration || state.revisions.revision() != revision) {
                    return 0;
                }
                if (!success) {
                    state.detail = "SDK configuration apply failed; retry pending";
                    return retryDelay.getAsLong();
                }
                dirty = false;
            }
            return 0;
        }
        synchronized (commandLock) {
            synchronized (this) {
                state.confirm(operationGeneration, revision, !dirty);
            }
        }
        return retryDelay.getAsLong();
    }

    @Override
    public synchronized void close() {
        state.close();
        dirty = false;
    }
}
