package xbot.common.controls.actuators.wpi_adapters;

import com.revrobotics.spark.SparkBase;
import com.revrobotics.spark.SparkMax;

import org.wpilib.units.measure.Angle;
import org.wpilib.units.measure.AngularVelocity;
import org.wpilib.units.measure.Current;
import org.wpilib.units.measure.Voltage;

import dagger.assisted.Assisted;
import dagger.assisted.AssistedFactory;
import dagger.assisted.AssistedInject;

import xbot.common.command.DataFrameRegistry;
import xbot.common.controls.actuators.ManagedCANMotorController;
import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.actuators.XCANMotorControllerPIDProperties;
import xbot.common.controls.configuration.AsyncCANRequestService;
import xbot.common.controls.configuration.ConfigurationApplyHandle;
import xbot.common.controls.configuration.ConfigurationApplyOutcome;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;
import xbot.common.controls.io_inputs.XCANMotorControllerInputs;
import xbot.common.injection.DevicePolice;
import xbot.common.injection.electrical_contract.CANBusId;
import xbot.common.injection.electrical_contract.CANMotorControllerInfo;
import xbot.common.properties.PowerDistributionProperties;
import xbot.common.properties.TunableFactory;

import static org.wpilib.units.Units.Amps;
import static org.wpilib.units.Units.RPM;
import static org.wpilib.units.Units.Rotations;
import static org.wpilib.units.Units.Volts;

/** SparkMax wrapper with retained desired parameters and worker-owned confirmation. */
public class CANSparkMaxWpiAdapter extends ManagedCANMotorController implements AutoCloseable {
    @AssistedFactory
    public abstract static class CANSparkMaxWpiAdapterFactory implements XCANMotorControllerFactory {
        public abstract CANSparkMaxWpiAdapter create(@Assisted("info") CANMotorControllerInfo info, @Assisted("owningSystemPrefix") String owningSystemPrefix,
                @Assisted("pidTunablePrefix") String pidTunablePrefix, @Assisted("defaultPIDProperties") XCANMotorControllerPIDProperties defaultPIDProperties);
    }

    private final SparkMax internalSparkMax;
    private final SparkMaxConfigurationCache configurationCache;

    @AssistedInject
    public CANSparkMaxWpiAdapter(@Assisted("info") CANMotorControllerInfo info, @Assisted("owningSystemPrefix") String owningSystemPrefix,
            TunableFactory tunableFactory, DevicePolice police, @Assisted("pidTunablePrefix") String pidTunablePrefix,
            @Assisted("defaultPIDProperties") XCANMotorControllerPIDProperties defaultPIDProperties, DataFrameRegistry dataFrameRegistry,
            PowerDistributionProperties pdProperties, AsyncCANRequestService requests) {
        super(new CANMotorControllerInfo(info.name(), info.type(), CANBusId.fromPort(info.busId().toWpiCANPort()),
                info.deviceId(), info.pdhPort(), info.outputConfig()), owningSystemPrefix, tunableFactory, police,
                pidTunablePrefix, defaultPIDProperties, dataFrameRegistry, pdProperties, requests);
        internalSparkMax = new SparkMax(busId.toWpiCANPort(), info.deviceId(), SparkMax.MotorType.kBrushless);
        var transport = new SparkMaxConfigurationTransport(internalSparkMax);
        configurationCache = new SparkMaxConfigurationCache(transport, commandLock,
                AsyncCANRequestService::isWorkerThread, requests::isStarted, requests::unavailableRetryDelayNanos);
        setConfiguration(info.outputConfig());
        captureInitialConfiguration(true);
        motorSupport.registerMaintenance(akitName, busId, this,
                "SparkMax " + info.deviceId() + " (" + info.name() + ")", configurationCache, internalSparkMax::close);
    }

    @Override
    public ConfigurationApplyHandle updateConfiguration(MotorConfigurationUpdate update, ConfigurationApplyPolicy policy) {
        String error = configurationValidationError(update, policy);
        if (error != null) {
            return motorSupport.reject(error, ConfigurationApplyOutcome.INVALID_REQUEST);
        }
        String unsupported = SparkMaxDesiredUpdate.unsupported(update);
        if (unsupported != null) {
            return motorSupport.reject(unsupported, ConfigurationApplyOutcome.UNSUPPORTED);
        }
        if (!SparkMaxDesiredUpdate.representable(update)) {
            return motorSupport.reject("SparkMax configuration values must be representable by the SDK",
                    ConfigurationApplyOutcome.INVALID_REQUEST);
        }
        synchronized (commandLock) {
            ConfigurationApplyPolicy effectivePolicy = motorSupport.effectivePolicy(policy);
            return motorSupport.observe(configurationCache.update(update, effectivePolicy),
                    effectivePolicy == ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        }
    }

    private void send(SparkBase.ControlType type, double value, int slot, double feedForward) {
        boolean ready = isReadyForControl();
        motorSupport.recordCommandStatus(replay ? ready : configurationCache.control(type, value, slot, feedForward, ready));
    }

    private void stop() {
        motorSupport.recordCommandStatus(replay || configurationCache.stop());
    }

    @Override
    public void setPower(double power) {
        if (isValidPowerRequest(power)) {
            if (power == 0) {
                stop();
            } else {
                send(SparkBase.ControlType.kDutyCycle, configurationCache.clampPower(power), 0, 0);
            }
        }
    }

    @Override
    public double getPower() {
        return replay ? inputs.dutyCycle : internalSparkMax.getAppliedOutput().get();
    }

    public Angle getRawPosition_internal() {
        return Rotations.of(internalSparkMax.getEncoder().getPosition().get());
    }

    @Override
    public void setRawPosition(Angle position) {
        motorSupport.recordCommandStatus(isReadyForControl() && (replay || configurationCache.position(position.in(Rotations))));
    }

    @Override
    public void setRawPositionTarget(Angle rawPosition, MotorPidMode mode, int slot) {
        if (!isValidTarget(rawPosition, mode, slot, 0)) {
            return;
        }
        sendTarget(rawPosition.in(Rotations), mode, slot, 0, true);
    }

    public AngularVelocity getRawVelocity_internal() {
        return RPM.of(internalSparkMax.getEncoder().getVelocity().get());
    }

    @Override
    public void setRawVelocityTarget(AngularVelocity rawVelocity, MotorPidMode mode, int slot) {
        if (!isValidTarget(rawVelocity, mode, slot, 0)) {
            return;
        }
        sendTarget(rawVelocity.in(RPM), mode, slot, 0, false);
    }

    @Override
    public void setRawVelocityTargetWithFeedForward(AngularVelocity rawVelocity, MotorPidMode mode, double feedForward, int slot) {
        if (!isValidTarget(rawVelocity, mode, slot, feedForward)) {
            return;
        }
        sendTarget(rawVelocity.in(RPM), mode, slot, feedForward, false);
    }

    private void sendTarget(double value, MotorPidMode mode, int slot, double feedForward, boolean position) {
        if (!isValidTarget(value, mode, slot, feedForward)) {
            return;
        }
        SparkBase.ControlType type = switch (mode) {
            case DutyCycle, Voltage -> position ? SparkBase.ControlType.kPosition : SparkBase.ControlType.kVelocity;
            case TrapezoidalVoltage -> position ? SparkBase.ControlType.kMAXMotionPositionControl : SparkBase.ControlType.kMAXMotionVelocityControl;
        };
        send(type, value, slot, feedForward);
    }

    @Override
    public void setVoltage(Voltage voltage) {
        if (isValidVoltageRequest(voltage)) {
            if (voltage.in(Volts) == 0) {
                stop();
            } else {
                send(SparkBase.ControlType.kVoltage, voltage.in(Volts), 0, 0);
            }
        }
    }

    public Voltage getVoltage_internal() {
        return Volts.of(internalSparkMax.getAppliedOutput().get() * internalSparkMax.getBusVoltage().get());
    }

    private Current getCurrent_internal() {
        return Amps.of(internalSparkMax.getOutputCurrent().get());
    }

    @Override
    public boolean isInverted() {
        return configurationCache.inverted();
    }

    @Override
    protected void updateInputs(XCANMotorControllerInputs inputs) {
        motorSupport.updateConfigurationAlert();
        if (!replay) {
            inputs.angle = getRawPosition_internal();
            inputs.angularVelocity = getRawVelocity_internal();
            inputs.voltage = getVoltage_internal();
            inputs.current = getCurrent_internal();
            inputs.dutyCycle = internalSparkMax.getAppliedOutput().get();
        }
    }

    /** Available during desktop replay; unsupported CAN buses silently fall back to CAN_S0. */
    public SparkMax getInternalSparkMax() {
        return internalSparkMax;
    }

    @Override
    public void close() {
        motorSupport.close();
    }

}
