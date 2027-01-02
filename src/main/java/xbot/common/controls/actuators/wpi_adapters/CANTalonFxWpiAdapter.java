package xbot.common.controls.actuators.wpi_adapters;

import java.util.List;

import com.ctre.phoenix6.BaseStatusSignal;
import com.ctre.phoenix6.StatusSignal;
import com.ctre.phoenix6.controls.ControlRequest;
import com.ctre.phoenix6.controls.DutyCycleOut;
import com.ctre.phoenix6.controls.MotionMagicVelocityVoltage;
import com.ctre.phoenix6.controls.MotionMagicVoltage;
import com.ctre.phoenix6.controls.PositionDutyCycle;
import com.ctre.phoenix6.controls.PositionVoltage;
import com.ctre.phoenix6.controls.VelocityDutyCycle;
import com.ctre.phoenix6.controls.VelocityVoltage;
import com.ctre.phoenix6.controls.VoltageOut;
import com.ctre.phoenix6.hardware.TalonFX;

import org.wpilib.units.measure.Angle;
import org.wpilib.units.measure.AngularVelocity;
import org.wpilib.units.measure.Current;
import org.wpilib.units.measure.Voltage;

import dagger.assisted.Assisted;
import dagger.assisted.AssistedFactory;
import dagger.assisted.AssistedInject;

import xbot.common.command.DataFrameRegistry;
import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.actuators.ManagedCANMotorController;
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

/** TalonFX wrapper with retained desired configuration and worker-owned confirmation. */
public class CANTalonFxWpiAdapter extends ManagedCANMotorController implements AutoCloseable {
    @AssistedFactory
    public abstract static class CANTalonFxWpiAdapterFactory implements XCANMotorControllerFactory {
        public abstract CANTalonFxWpiAdapter create(
                @Assisted("info") CANMotorControllerInfo info,
                @Assisted("owningSystemPrefix") String owningSystemPrefix,
                @Assisted("pidTunablePrefix") String pidTunablePrefix,
                @Assisted("defaultPIDProperties") XCANMotorControllerPIDProperties defaultPIDProperties);
    }

    private final TalonFX internalTalonFx;
    private final StatusSignal<Angle> rotorPositionSignal;
    private final StatusSignal<AngularVelocity> rotorVelocitySignal;
    private final StatusSignal<Voltage> motorVoltageSignal;
    private final StatusSignal<Current> statorCurrentSignal;
    private final TalonFxConfigurationCache configurationCache;

    @AssistedInject
    public CANTalonFxWpiAdapter(
            @Assisted("info") CANMotorControllerInfo info,
            @Assisted("owningSystemPrefix") String owningSystemPrefix,
            TunableFactory tunableFactory,
            DevicePolice police,
            @Assisted("pidTunablePrefix") String pidTunablePrefix,
            @Assisted("defaultPIDProperties") XCANMotorControllerPIDProperties defaultPIDProperties,
            DataFrameRegistry dataFrameRegistry,
            PowerDistributionProperties pdProperties,
            AsyncCANRequestService requests) {
        super(new CANMotorControllerInfo(info.name(), info.type(),
                info.busId().equals(CANBusId.Canivore) ? CANBusId.Canivore : CANBusId.fromPort(info.busId().toWpiCANPort()),
                info.deviceId(), info.pdhPort(), info.outputConfig()), owningSystemPrefix, tunableFactory, police,
                pidTunablePrefix, defaultPIDProperties, dataFrameRegistry, pdProperties, requests);
        internalTalonFx = new TalonFX(info.deviceId(), busId.toPhoenixCANBus());
        rotorPositionSignal = internalTalonFx.getRotorPosition(false);
        rotorVelocitySignal = internalTalonFx.getRotorVelocity(false);
        motorVoltageSignal = internalTalonFx.getMotorVoltage(false);
        statorCurrentSignal = internalTalonFx.getStatorCurrent(false);
        var transport = new TalonFxConfigurationTransport(internalTalonFx, commandLock, List.of(rotorPositionSignal, rotorVelocitySignal));
        configurationCache = new TalonFxConfigurationCache(transport, AsyncCANRequestService::isWorkerThread, requests::isStarted, commandLock,
                requests::unavailableRetryDelayNanos);
        setConfiguration(info.outputConfig());
        captureInitialConfiguration(true);
        motorSupport.registerMaintenance(akitName, busId, this, "TalonFX " + info.deviceId() + " (" + info.name() + ")",
                configurationCache, internalTalonFx::close);
    }

    @Override
    protected int getSupportedPidSlotCount() {
        return 3;
    }

    @Override
    public ConfigurationApplyHandle updateConfiguration(MotorConfigurationUpdate update, ConfigurationApplyPolicy policy) {
        String error = configurationValidationError(update, policy);
        if (error != null) {
            return motorSupport.reject(error, ConfigurationApplyOutcome.INVALID_REQUEST);
        }
        if (update.pidSlots().containsKey(3)) {
            return motorSupport.reject("TalonFX supports PID slots 0 through 2", ConfigurationApplyOutcome.INVALID_REQUEST);
        }
        if (update.outputConfig() != null && update.outputConfig().sparkCurrentLimits() != null) {
            return motorSupport.reject("Spark current limits cannot be applied to TalonFX", ConfigurationApplyOutcome.INVALID_REQUEST);
        }
        TalonFxDesiredUpdate desired = new TalonFxDesiredUpdate(update);
        synchronized (commandLock) {
            ConfigurationApplyPolicy effectivePolicy = motorSupport.effectivePolicy(policy);
            return motorSupport.observe(configurationCache.update(desired,
                    update.positionAndVelocityUpdateFrequency(), effectivePolicy),
                    effectivePolicy == ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        }
    }

    public void setEnableMusicDuringDisable(boolean enabled) {
        synchronized (commandLock) {
            ConfigurationApplyPolicy policy = motorSupport.effectivePolicy(ConfigurationApplyPolicy.CONTINUE_CONTROL);
            motorSupport.observe(configurationCache.update(TalonFxDesiredUpdate.music(enabled), null, policy),
                    policy == ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        }
    }

    private void send(ControlRequest request) {
        boolean ready = isReadyForControl();
        motorSupport.recordCommandStatus(replay ? ready : configurationCache.control(request, ready).isOK());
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
                send(new DutyCycleOut(power));
            }
        }
    }

    @Override
    public double getPower() {
        return replay ? inputs.dutyCycle : internalTalonFx.getThrottle();
    }

    @Override
    public void setVoltage(Voltage voltage) {
        if (isValidVoltageRequest(voltage)) {
            if (voltage.baseUnitMagnitude() == 0) {
                stop();
            } else {
                send(new VoltageOut(voltage));
            }
        }
    }

    @Override
    public void setRawPosition(Angle position) {
        motorSupport.recordCommandStatus(isReadyForControl() && (replay || configurationCache.position(position).isOK()));
    }

    @Override
    public void setRawPositionTarget(Angle position, MotorPidMode mode, int slot) {
        if (!isValidTarget(position, mode, slot, 0)) {
            return;
        }
        send(switch (mode) {
            case DutyCycle -> new PositionDutyCycle(position).withSlot(slot);
            case Voltage -> new PositionVoltage(position).withSlot(slot);
            case TrapezoidalVoltage -> new MotionMagicVoltage(position).withSlot(slot);
        });
    }

    @Override
    public void setRawVelocityTarget(AngularVelocity velocity, MotorPidMode mode, int slot) {
        if (!isValidTarget(velocity, mode, slot, 0)) {
            return;
        }
        send(switch (mode) {
            case DutyCycle -> new VelocityDutyCycle(velocity).withSlot(slot);
            case Voltage -> new VelocityVoltage(velocity).withSlot(slot);
            case TrapezoidalVoltage -> new MotionMagicVelocityVoltage(velocity).withSlot(slot);
        });
    }

    @Override
    public void setRawVelocityTargetWithFeedForward(AngularVelocity velocity, MotorPidMode mode, double feedForward, int slot) {
        if (!isValidTarget(velocity, mode, slot, feedForward)) {
            return;
        }
        send(switch (mode) {
            case DutyCycle -> new VelocityDutyCycle(velocity).withSlot(slot).withFeedForward(feedForward);
            case Voltage -> new VelocityVoltage(velocity).withSlot(slot).withFeedForward(feedForward);
            case TrapezoidalVoltage -> new MotionMagicVelocityVoltage(velocity).withSlot(slot).withFeedForward(feedForward);
        });
    }

    public Angle getRawPosition_internal() {
        return rotorPositionSignal.getValue();
    }

    public AngularVelocity getRawVelocity_internal() {
        return rotorVelocitySignal.getValue();
    }

    @Override
    public boolean isInverted() {
        return configurationCache.inverted();
    }

    @Override
    protected void updateInputs(XCANMotorControllerInputs inputs) {
        motorSupport.updateConfigurationAlert();
        if (replay) {
            return;
        }
        BaseStatusSignal.refreshAll(rotorPositionSignal, rotorVelocitySignal, motorVoltageSignal, statorCurrentSignal);
        if (!internalTalonFx.isConnected()) {
            configurationCache.observeUnavailable();
        }
        inputs.angle = getRawPosition_internal();
        inputs.angularVelocity = getRawVelocity_internal();
        inputs.voltage = motorVoltageSignal.getValue();
        inputs.current = statorCurrentSignal.getValue();
        inputs.dutyCycle = internalTalonFx.getThrottle();
    }

    /** Available during desktop replay; external configuration changes are not retained by the wrapper. */
    public TalonFX getInternalTalonFx() {
        return internalTalonFx;
    }

    @Override
    public void close() {
        motorSupport.close();
    }

}
