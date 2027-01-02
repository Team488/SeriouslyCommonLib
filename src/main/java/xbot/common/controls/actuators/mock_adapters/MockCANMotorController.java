package xbot.common.controls.actuators.mock_adapters;

import java.util.HashMap;
import java.util.Map;

import org.wpilib.units.measure.Angle;
import org.wpilib.units.measure.AngularVelocity;
import org.wpilib.units.measure.Current;
import org.wpilib.units.measure.Velocity;
import org.wpilib.units.measure.Voltage;

import dagger.assisted.Assisted;
import dagger.assisted.AssistedFactory;
import dagger.assisted.AssistedInject;

import xbot.common.command.DataFrameRegistry;
import xbot.common.controls.actuators.ManagedCANMotorController;
import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.actuators.XCANMotorControllerPIDProperties;
import xbot.common.controls.configuration.AsyncCANRequestService;
import xbot.common.controls.configuration.CANConfigurationInputs;
import xbot.common.controls.configuration.CANDeviceConfigurationStatus;
import xbot.common.controls.configuration.ConfigurationApplyHandle;
import xbot.common.controls.configuration.ConfigurationApplyOutcome;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;
import xbot.common.controls.configuration.ConfigurationRevisionTracker;
import xbot.common.controls.io_inputs.XCANMotorControllerInputs;
import xbot.common.injection.DevicePolice;
import xbot.common.injection.electrical_contract.CANMotorControllerInfo;
import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig;
import xbot.common.properties.PowerDistributionProperties;
import xbot.common.properties.TunableFactory;
import xbot.common.resiliency.DeviceHealth;

import static org.wpilib.units.Units.Amps;
import static org.wpilib.units.Units.RPM;
import static org.wpilib.units.Units.Rotations;
import static org.wpilib.units.Units.Volts;

/**
 * Mock XCANMotorController for simulation. - Power and voltage is grouped. - The user is responsible for updating its
 * position and velocity.
 */
public class MockCANMotorController extends ManagedCANMotorController {
    public enum ControlMode {
        DutyCycle, Position, Velocity
    }

    private ControlMode controlMode = ControlMode.DutyCycle;
    private double power = 0.0;
    private Voltage voltage = Volts.zero();
    private Current current = Amps.zero();
    private Angle position = Rotations.zero();
    private Angle targetPosition = Rotations.zero();
    private AngularVelocity targetVelocity = RPM.zero();
    private AngularVelocity velocity = RPM.zero();
    public double p;
    public double i;
    public double d;
    public double s;
    public double f;
    public double g;
    public double maxPower;
    public double minPower;

    private final ConfigurationRevisionTracker configuration = new ConfigurationRevisionTracker(AsyncCANRequestService::isWorkerThread, () -> true);
    private final Map<Integer, XCANMotorControllerPIDProperties> desiredPidSlots = new HashMap<>();
    private MotorConfigurationUpdate.OutputSnapshot desiredOutputConfiguration;
    private MotorConfigurationUpdate.Range desiredVoltageRange;
    private MotorConfigurationUpdate.RampRates desiredOpenLoopRampRates;
    private MotorConfigurationUpdate.RampRates desiredClosedLoopRampRates;
    private Double desiredProfileAcceleration;
    private Double desiredProfileJerk;
    private Double desiredProfileMaxVelocity;
    private Double desiredUpdateFrequency;
    private boolean online = true;
    private boolean automaticConfigurationApply = true;
    private boolean disablingBarrier;
    private long connectionGeneration;

    @AssistedFactory
    public abstract static class MockCANMotorControllerFactory implements XCANMotorControllerFactory {
        public abstract MockCANMotorController create(@Assisted("info") CANMotorControllerInfo info, @Assisted("owningSystemPrefix") String owningSystemPrefix,
                @Assisted("pidTunablePrefix") String pidTunablePrefix, @Assisted("defaultPIDProperties") XCANMotorControllerPIDProperties defaultPIDProperties);
    }

    @AssistedInject
    public MockCANMotorController(@Assisted("info") CANMotorControllerInfo info, @Assisted("owningSystemPrefix") String owningSystemPrefix,
            TunableFactory tunableFactory, DevicePolice police, @Assisted("pidTunablePrefix") String pidTunablePrefix,
            @Assisted("defaultPIDProperties") XCANMotorControllerPIDProperties defaultPIDProperties, DataFrameRegistry dataFrameRegistry,
            PowerDistributionProperties pdProperties, AsyncCANRequestService requests) {
        super(info, owningSystemPrefix, tunableFactory, police, pidTunablePrefix, defaultPIDProperties, dataFrameRegistry,
                pdProperties, requests, requests.isReplay() || requests.isStarted());
        setConfiguration(info.outputConfig());
        captureInitialConfiguration(true);
        motorSupport.registerInputs(akitName, this::captureConfigurationInputs);
    }

    @Override
    public DeviceHealth getHealth() {
        boolean healthy = loopManaged ? motorSupport.healthy() : online;
        return healthy ? DeviceHealth.Healthy : DeviceHealth.Unhealthy;
    }

    @Override
    public void setPower(double power) {
        if (!isValidPowerRequest(power)) {
            return;
        }
        if (power == 0 || !isReadyForControl()) {
            neutralize();
            return;
        }
        controlMode = ControlMode.DutyCycle;
        this.power = Math.clamp(power, -1.0, 1.0);
        this.voltage = Volts.of(Math.clamp(power * 12.0, -12.0, 12.0));
        this.current = Amps.of(Math.clamp(power, -1.0, 1.0));
    }

    /*
     * Set the internal power of the motor controller without changing the controlMode. Useful for simulating an internal
     * pid on a motor controller.
     */
    public void setPowerInternal(double power) {
        this.power = Math.clamp(power, -1.0, 1.0);
    }

    @Override
    public double getPower() {
        return this.power;
    }

    public Angle getRawPosition_internal() {
        return this.position;
    }

    @Override
    public void setRawPosition(Angle position) {
        if (isReadyForControl()) {
            this.position = position;
        }
    }

    @Override
    public void setRawPositionTarget(Angle rawPosition, MotorPidMode mode, int slot) {
        if (!isValidTarget(rawPosition, mode, slot, 0)) {
            return;
        }
        if (!isReadyForControl()) {
            neutralize();
            return;
        }
        controlMode = ControlMode.Position;
        this.targetPosition = rawPosition;
    }

    public Angle getTargetPosition() {
        return convertRawAngleToScaledAngle(targetPosition);
    }

    public Angle getRawTargetPosition() {
        return targetPosition;
    }

    public AngularVelocity getRawVelocity_internal() {
        return velocity;
    }

    public void setVelocity(AngularVelocity velocity) {
        this.velocity = convertScaledVelocityToRawVelocity(velocity);
    }

    public void setRawVelocity(AngularVelocity rawVelocity) {
        this.velocity = rawVelocity;
    }

    @Override
    public void setRawVelocityTarget(AngularVelocity rawVelocity, MotorPidMode mode, int slot) {
        if (!isValidTarget(rawVelocity, mode, slot, 0)) {
            return;
        }
        if (!isReadyForControl()) {
            neutralize();
            return;
        }
        controlMode = ControlMode.Velocity;
        this.targetVelocity = rawVelocity;
    }

    @Override
    public void setRawVelocityTargetWithFeedForward(AngularVelocity rawVelocity, MotorPidMode mode, double feedForward, int slot) {
        if (isValidTarget(rawVelocity, mode, slot, feedForward)) {
            setRawVelocityTarget(rawVelocity, mode, slot);
        }
    }

    public AngularVelocity getRawTargetVelocity() {
        return targetVelocity;
    }

    @Override
    public void setVoltage(Voltage voltage) {
        if (!isValidVoltageRequest(voltage)) {
            return;
        }
        if (voltage.in(Volts) == 0 || !isReadyForControl()) {
            neutralize();
            return;
        }
        this.voltage = voltage;
        this.power = Math.clamp(voltage.in(Volts) / 12.0, -1.0, 1.0);
        this.current = Amps.of(voltage.in(Volts) / 12.0);
    }

    @Override
    public boolean isInverted() {
        return desiredOutputConfiguration != null
                && desiredOutputConfiguration.inversionType() == CANMotorControllerOutputConfig.InversionType.Inverted;
    }

    public ControlMode getControlMode() {
        return controlMode;
    }

    @Override
    public ConfigurationApplyHandle updateConfiguration(MotorConfigurationUpdate update, ConfigurationApplyPolicy policy) {
        String error = configurationValidationError(update, policy);
        if (error != null) {
            return motorSupport.reject(error, ConfigurationApplyOutcome.INVALID_REQUEST);
        }
        policy = motorSupport.effectivePolicy(policy);
        boolean changed = differs(update.outputConfig(), desiredOutputConfiguration);
        changed |= update.powerRange() != null && (Double.compare(update.powerRange().min(), minPower) != 0
                || Double.compare(update.powerRange().max(), maxPower) != 0);
        changed |= differs(update.voltageRange(), desiredVoltageRange);
        changed |= differs(update.openLoopRampRates(), desiredOpenLoopRampRates);
        changed |= differs(update.closedLoopRampRates(), desiredClosedLoopRampRates);
        changed |= differs(update.trapezoidalProfileAcceleration(), desiredProfileAcceleration);
        changed |= differs(update.trapezoidalProfileJerk(), desiredProfileJerk);
        changed |= differs(update.trapezoidalProfileMaxVelocity(), desiredProfileMaxVelocity);
        changed |= differs(update.positionAndVelocityUpdateFrequency(), desiredUpdateFrequency);
        for (var entry : update.pidSlots().entrySet()) {
            changed |= !entry.getValue().equals(desiredPidSlots.get(entry.getKey()));
        }
        if (policy == ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED) {
            disablingBarrier = true;
            neutralize();
            if (!changed) {
                configuration.invalidate();
            }
        }
        if (changed) {
            if (update.outputConfig() != null) {
                desiredOutputConfiguration = update.outputConfig();
            }
            if (update.powerRange() != null) {
                minPower = update.powerRange().min();
                maxPower = update.powerRange().max();
            }
            if (update.voltageRange() != null) {
                desiredVoltageRange = update.voltageRange();
            }
            if (update.openLoopRampRates() != null) {
                desiredOpenLoopRampRates = update.openLoopRampRates();
            }
            if (update.closedLoopRampRates() != null) {
                desiredClosedLoopRampRates = update.closedLoopRampRates();
            }
            if (update.trapezoidalProfileAcceleration() != null) {
                desiredProfileAcceleration = update.trapezoidalProfileAcceleration();
            }
            if (update.trapezoidalProfileJerk() != null) {
                desiredProfileJerk = update.trapezoidalProfileJerk();
            }
            if (update.trapezoidalProfileMaxVelocity() != null) {
                desiredProfileMaxVelocity = update.trapezoidalProfileMaxVelocity();
            }
            if (update.positionAndVelocityUpdateFrequency() != null) {
                desiredUpdateFrequency = update.positionAndVelocityUpdateFrequency();
            }
            for (var entry : update.pidSlots().entrySet()) {
                var pid = entry.getValue();
                desiredPidSlots.put(entry.getKey(), pid);
                p = pid.p();
                i = pid.i();
                d = pid.d();
                s = pid.staticFeedForward();
                f = pid.velocityFeedForward();
                g = pid.gravityFeedForward();
            }
            configuration.changed();
        }
        return observeResult(requestApplyRaw(ConfigurationApplyPolicy.CONTINUE_CONTROL),
                policy == ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
    }

    private static boolean differs(Object requested, Object existing) {
        return requested != null && !requested.equals(existing);
    }

    @Override
    public ConfigurationApplyHandle requestApply(ConfigurationApplyPolicy policy) {
        if (policy == null) {
            String error = "Configuration apply policy is required";
            return motorSupport.reject(error, ConfigurationApplyOutcome.INVALID_REQUEST);
        }
        policy = motorSupport.effectivePolicy(policy);
        return observeResult(requestApplyRaw(policy), policy == ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
    }

    private ConfigurationApplyHandle observeResult(ConfigurationApplyHandle result, boolean disablesControl) {
        return motorSupport.observe(result, disablesControl);
    }

    private ConfigurationApplyHandle requestApplyRaw(ConfigurationApplyPolicy policy) {
        if (policy == ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED) {
            configuration.invalidate();
            disablingBarrier = true;
            neutralize();
        }
        if (automaticConfigurationApply || rawSynchronized()) {
            completeConfigurationApply();
        }
        return configuration.observe();
    }

    /** Disable automatic confirmation to test pending requests; advance explicitly with completeConfigurationApply(). */
    public void setAutomaticConfigurationApply(boolean enabled) {
        automaticConfigurationApply = enabled;
    }

    public void completeConfigurationApply() {
        if (online && !replay) {
            configuration.confirm(configuration.revision());
            disablingBarrier = false;
        }
    }

    /** A reconnect preserves desired settings but requires confirmation in the new connection generation. */
    public void setOnline(boolean online) {
        if (this.online != online) {
            this.online = online;
            connectionGeneration++;
            invalidateConfiguration();
            if (online && automaticConfigurationApply) {
                completeConfigurationApply();
            }
        }
    }

    @Override
    public void invalidateConfiguration() {
        motorSupport.disableControl();
        configuration.invalidate();
        if (loopManaged) {
            motorSupport.observe(configuration.observe(), true);
        }
        disablingBarrier = true;
        neutralize();
    }

    @Override
    public boolean isConfigurationSynchronized() {
        return loopManaged ? motorSupport.synchronizedConfiguration() : rawSynchronized();
    }

    private boolean rawSynchronized() {
        return online && configuration.revision() == configuration.confirmedRevision();
    }

    @Override
    public boolean isReadyForControl() {
        return loopManaged ? motorSupport.ready() : online && !disablingBarrier;
    }

    @Override
    public CANDeviceConfigurationStatus getConfigurationStatus() {
        if (loopManaged) {
            return motorSupport.status();
        }
        return new CANDeviceConfigurationStatus(true, configuration.revision(), configuration.confirmedRevision(), connectionGeneration,
                isConfigurationSynchronized(),
                !online ? "Mock motor offline" : isConfigurationSynchronized() ? "Configuration confirmed" : "Confirmation pending");
    }

    private void captureConfigurationInputs(CANConfigurationInputs target) {
        target.supported = true;
        target.healthy = online;
        target.ready = online && !disablingBarrier;
        target.synchronizedConfiguration = rawSynchronized();
        target.desiredRevision = configuration.revision();
        target.confirmedRevision = configuration.confirmedRevision();
        target.connectionGeneration = connectionGeneration;
        target.detail = !online ? "Mock motor offline" : rawSynchronized() ? "Configuration confirmed" : "Confirmation pending";
    }

    public MotorConfigurationUpdate.OutputSnapshot getDesiredOutputConfiguration() {
        return desiredOutputConfiguration;
    }

    public XCANMotorControllerPIDProperties getDesiredPidProperties(int slot) {
        return desiredPidSlots.get(slot);
    }

    public MotorConfigurationUpdate.Range getDesiredVoltageRange() {
        return desiredVoltageRange;
    }

    public MotorConfigurationUpdate.RampRates getDesiredOpenLoopRampRates() {
        return desiredOpenLoopRampRates;
    }

    public MotorConfigurationUpdate.RampRates getDesiredClosedLoopRampRates() {
        return desiredClosedLoopRampRates;
    }

    public Double getDesiredProfileAcceleration() {
        return desiredProfileAcceleration;
    }

    public Double getDesiredProfileJerk() {
        return desiredProfileJerk;
    }

    public Double getDesiredProfileMaxVelocity() {
        return desiredProfileMaxVelocity;
    }

    public Double getDesiredUpdateFrequency() {
        return desiredUpdateFrequency;
    }

    private void neutralize() {
        controlMode = ControlMode.DutyCycle;
        power = 0;
        voltage = Volts.zero();
        current = Amps.zero();
    }

    @Override
    protected void updateInputs(XCANMotorControllerInputs inputs) {
        inputs.angle = getRawPosition_internal();
        inputs.angularVelocity = getRawVelocity_internal();
        inputs.voltage = voltage;
        inputs.current = current;
        inputs.dutyCycle = power;
    }
}
