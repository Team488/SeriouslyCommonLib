package xbot.common.controls.actuators;

import org.wpilib.units.AngularAccelerationUnit;
import org.wpilib.units.Measure;
import org.wpilib.units.measure.AngularAcceleration;
import org.wpilib.units.measure.AngularVelocity;
import org.wpilib.units.measure.Frequency;
import org.wpilib.units.measure.Time;
import org.wpilib.units.measure.Velocity;
import org.wpilib.units.measure.Voltage;

import xbot.common.command.DataFrameRegistry;
import xbot.common.controls.configuration.AsyncCANRequestService;
import xbot.common.controls.configuration.CANDeviceConfigurationStatus;
import xbot.common.controls.configuration.ConfigurationApplyHandle;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;
import xbot.common.injection.DevicePolice;
import xbot.common.injection.electrical_contract.CANMotorControllerInfo;
import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig;
import xbot.common.properties.PowerDistributionProperties;
import xbot.common.properties.TunableFactory;
import xbot.common.resiliency.DeviceHealth;

import static org.wpilib.units.Units.Volts;

/**
 * Common managed motor API. Vendor adapters retain atomic update validation/mapping and native control construction. No
 * virtual configuration methods run from this constructor; capture initial settings after subclass initialization.
 * Legacy motor adapters can continue extending {@link XCANMotorController} directly.
 */
public abstract class ManagedCANMotorController extends XCANMotorController {
    protected final Object commandLock = new Object();
    protected final ManagedMotorSupport motorSupport;
    protected final boolean replay;
    protected final boolean loopManaged;

    protected ManagedCANMotorController(CANMotorControllerInfo info, String owningSystemPrefix, TunableFactory tunableFactory,
            DevicePolice police, String pidTunablePrefix, XCANMotorControllerPIDProperties defaultPIDProperties,
            DataFrameRegistry dataFrameRegistry, PowerDistributionProperties pdProperties, AsyncCANRequestService requests) {
        this(info, owningSystemPrefix, tunableFactory, police, pidTunablePrefix, defaultPIDProperties, dataFrameRegistry,
                pdProperties, requests, true);
    }

    protected ManagedCANMotorController(CANMotorControllerInfo info, String owningSystemPrefix, TunableFactory tunableFactory,
            DevicePolice police, String pidTunablePrefix, XCANMotorControllerPIDProperties defaultPIDProperties,
            DataFrameRegistry dataFrameRegistry, PowerDistributionProperties pdProperties, AsyncCANRequestService requests,
            boolean loopManaged) {
        super(info, owningSystemPrefix, tunableFactory, police, pidTunablePrefix, defaultPIDProperties, dataFrameRegistry, pdProperties);
        this.loopManaged = loopManaged;
        replay = requests.isReplay();
        motorSupport = new ManagedMotorSupport(requests, loopManaged);
    }

    protected final String configurationValidationError(MotorConfigurationUpdate update, ConfigurationApplyPolicy policy) {
        return update == null ? "Motor configuration update is required"
                : !update.isValid() ? update.validationError() : policy == null ? "Configuration apply policy is required" : null;
    }

    @Override
    protected final void updateConfigurationWhileUnhealthy() {
        updateConfigurationFromTunables();
    }

    @Override
    public void setConfiguration(CANMotorControllerOutputConfig outputConfig) {
        updateConfiguration(MotorConfigurationUpdate.builder().withOutputConfig(outputConfig).build(), ConfigurationApplyPolicy.CONTINUE_CONTROL);
    }

    @Override
    public void setPidDirectly(XCANMotorControllerPIDProperties pid, int slot) {
        updateConfiguration(MotorConfigurationUpdate.builder().withPid(slot, pid).build(), ConfigurationApplyPolicy.CONTINUE_CONTROL);
    }

    @Override
    public void setPowerRange(double minPower, double maxPower) {
        updateConfiguration(MotorConfigurationUpdate.builder().withPowerRange(minPower, maxPower).build(), ConfigurationApplyPolicy.CONTINUE_CONTROL);
    }

    @Override
    public void setVoltageRange(Voltage minVoltage, Voltage maxVoltage) {
        updateConfiguration(MotorConfigurationUpdate.builder().withVoltageRange(minVoltage, maxVoltage).build(), ConfigurationApplyPolicy.CONTINUE_CONTROL);
    }

    @Override
    public void setOpenLoopRampRates(Time dutyCyclePeriod, Time voltagePeriod) {
        updateConfiguration(MotorConfigurationUpdate.builder().withOpenLoopRampRates(dutyCyclePeriod, voltagePeriod).build(),
                ConfigurationApplyPolicy.CONTINUE_CONTROL);
    }

    @Override
    public void setClosedLoopRampRates(Time dutyCyclePeriod, Time voltagePeriod) {
        updateConfiguration(MotorConfigurationUpdate.builder().withClosedLoopRampRates(dutyCyclePeriod, voltagePeriod).build(),
                ConfigurationApplyPolicy.CONTINUE_CONTROL);
    }

    @Override
    public void setTrapezoidalProfileAcceleration(AngularAcceleration acceleration) {
        updateConfiguration(MotorConfigurationUpdate.builder().withTrapezoidalProfileAcceleration(acceleration).build(),
                ConfigurationApplyPolicy.CONTINUE_CONTROL);
    }

    @Override
    public void setTrapezoidalProfileJerk(Velocity<AngularAccelerationUnit> jerk) {
        updateConfiguration(MotorConfigurationUpdate.builder().withTrapezoidalProfileJerk(jerk).build(), ConfigurationApplyPolicy.CONTINUE_CONTROL);
    }

    @Override
    public void setTrapezoidalProfileMaxVelocity(AngularVelocity velocity) {
        updateConfiguration(MotorConfigurationUpdate.builder().withTrapezoidalProfileMaxVelocity(velocity).build(),
                ConfigurationApplyPolicy.CONTINUE_CONTROL);
    }

    @Override
    public void setPositionAndVelocityUpdateFrequency(Frequency frequency) {
        updateConfiguration(MotorConfigurationUpdate.builder().withPositionAndVelocityUpdateFrequency(frequency).build(),
                ConfigurationApplyPolicy.CONTINUE_CONTROL);
    }

    @Override
    public ConfigurationApplyHandle requestApply(ConfigurationApplyPolicy policy) {
        synchronized (commandLock) {
            return motorSupport.requestApply(policy);
        }
    }

    @Override
    public void invalidateConfiguration() {
        synchronized (commandLock) {
            motorSupport.invalidateConfiguration();
        }
    }

    @Override
    public boolean isReadyForControl() {
        return motorSupport.ready();
    }

    @Override
    public boolean isConfigurationSynchronized() {
        return motorSupport.synchronizedConfiguration();
    }

    @Override
    public CANDeviceConfigurationStatus getConfigurationStatus() {
        return motorSupport.status();
    }

    @Override
    public DeviceHealth getHealth() {
        return motorSupport.healthy() ? DeviceHealth.Healthy : DeviceHealth.Unhealthy;
    }

    protected final boolean isValidTarget(Measure<?> target, MotorPidMode mode, int slot, double feedForward) {
        return isValidTarget(target == null ? Double.NaN : target.baseUnitMagnitude(), mode, slot, feedForward);
    }

    protected final boolean isValidTarget(double value, MotorPidMode mode, int slot, double feedForward) {
        boolean validModeAndSlot = mode != null && slot >= 0 && slot < getSupportedPidSlotCount();
        boolean finiteTarget = Double.isFinite(value) && Double.isFinite(feedForward);
        if (!validModeAndSlot || !finiteTarget) {
            motorSupport.rejectCommand("Invalid motor target, PID mode, or slot");
            return false;
        }
        return true;
    }

    @Override
    protected boolean isValidPowerRequest(double power) {
        if (!Double.isFinite(power)) {
            motorSupport.rejectCommand("Motor power must be finite");
            return false;
        }
        return super.isValidPowerRequest(power);
    }

    @Override
    protected boolean isValidVoltageRequest(Voltage voltage) {
        if (voltage == null || !Double.isFinite(voltage.in(Volts))) {
            motorSupport.rejectCommand("Motor voltage must be finite");
            return false;
        }
        return super.isValidVoltageRequest(voltage);
    }

}
