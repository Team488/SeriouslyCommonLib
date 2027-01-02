package xbot.common.controls.actuators.wpi_adapters;

import com.ctre.phoenix6.configs.TalonFXConfiguration;
import com.ctre.phoenix6.signals.FeedbackSensorSourceValue;
import com.ctre.phoenix6.signals.InvertedValue;
import org.junit.jupiter.api.Test;

import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.actuators.XCANMotorControllerPIDProperties;
import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig.InversionType;
import xbot.common.injection.electrical_contract.TalonFxMotorControllerOutputConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.wpilib.units.Units.Amps;
import static org.wpilib.units.Units.RotationsPerSecond;
import static org.wpilib.units.Units.Second;
import static org.wpilib.units.Units.Seconds;
import static org.wpilib.units.Units.Volts;

class TalonFxDesiredUpdateTest {
    @Test
    void sdkPatchPreservesUnownedSettingsAcrossOutputAndAllPidSlots() {
        var output = new TalonFxMotorControllerOutputConfig().withStatorCurrentLimit(null).withInversionType(InversionType.Inverted);
        output.supplyCurrentLimit = Amps.of(40);
        output.burstSupplyCurrentLimit = Amps.of(70);
        output.supplyCurrentBurstDuration = Seconds.of(1);
        output.feedbackCanCoderDeviceId = 12;
        var builder = MotorConfigurationUpdate.builder().withOutputConfig(output);
        for (int slot = 0; slot < 3; slot++) {
            builder.withPid(slot, new XCANMotorControllerPIDProperties(slot + 1, 2, 3, 4, 5, 6, 1, -1));
        }
        var config = new TalonFXConfiguration();
        config.CurrentLimits.StatorCurrentLimit = 33;
        config.Feedback.SensorToMechanismRatio = 4;
        config.Slot0.kA = 7;
        config.Slot1.kA = 8;
        config.Slot2.kA = 9;
        apply(builder.build(), config);
        assertEquals(InvertedValue.Clockwise_Positive, config.MotorOutput.Inverted);
        assertFalse(config.CurrentLimits.StatorCurrentLimitEnable);
        assertEquals(33, config.CurrentLimits.StatorCurrentLimit);
        assertEquals(70, config.CurrentLimits.SupplyCurrentLimit);
        assertEquals(40, config.CurrentLimits.SupplyCurrentLowerLimit);
        assertEquals(1, config.CurrentLimits.SupplyCurrentLowerTime);
        assertEquals(FeedbackSensorSourceValue.RemoteCANcoder, config.Feedback.FeedbackSensorSource);
        assertEquals(12, config.Feedback.FeedbackRemoteSensorID);
        assertEquals(4, config.Feedback.SensorToMechanismRatio);
        assertEquals(1, config.Slot0.kP);
        assertEquals(2, config.Slot1.kP);
        assertEquals(3, config.Slot2.kP);
        assertEquals(6, config.Slot2.kG);
        assertEquals(7, config.Slot0.kA);
        assertEquals(8, config.Slot1.kA);
        assertEquals(9, config.Slot2.kA);
    }

    @Test
    void sdkPatchChangesRangesRampsAndMotionWithoutResettingOtherGroups() {
        var config = new TalonFXConfiguration();
        config.TorqueCurrent.PeakForwardTorqueCurrent = 42;
        config.OpenLoopRamps.TorqueOpenLoopRampPeriod = 3;
        config.Slot0.kP = 7;
        var update = MotorConfigurationUpdate.builder().withPowerRange(-0.3, 0.5)
                .withVoltageRange(Volts.of(-4), Volts.of(6))
                .withOpenLoopRampRates(Seconds.of(0.2), Seconds.of(0.4))
                .withClosedLoopRampRates(Seconds.of(0.6), Seconds.of(0.8))
                .withTrapezoidalProfileAcceleration(RotationsPerSecond.per(Second).of(5))
                .withTrapezoidalProfileJerk(RotationsPerSecond.per(Second).per(Second).of(6))
                .withTrapezoidalProfileMaxVelocity(RotationsPerSecond.of(7)).build();
        apply(update, config);
        assertEquals(-0.3, config.MotorOutput.PeakReverseDutyCycle);
        assertEquals(0.5, config.MotorOutput.PeakForwardDutyCycle);
        assertEquals(-4, config.Voltage.PeakReverseVoltage);
        assertEquals(6, config.Voltage.PeakForwardVoltage);
        assertEquals(0.2, config.OpenLoopRamps.DutyCycleOpenLoopRampPeriod);
        assertEquals(0.4, config.OpenLoopRamps.VoltageOpenLoopRampPeriod);
        assertEquals(0.6, config.ClosedLoopRamps.DutyCycleClosedLoopRampPeriod);
        assertEquals(0.8, config.ClosedLoopRamps.VoltageClosedLoopRampPeriod);
        assertEquals(5, config.MotionMagic.MotionMagicAcceleration);
        assertEquals(6, config.MotionMagic.MotionMagicJerk);
        assertEquals(7, config.MotionMagic.MotionMagicCruiseVelocity);
        assertEquals(42, config.TorqueCurrent.PeakForwardTorqueCurrent);
        assertEquals(3, config.OpenLoopRamps.TorqueOpenLoopRampPeriod);
        assertEquals(7, config.Slot0.kP);
    }

    private void apply(MotorConfigurationUpdate update, TalonFXConfiguration config) {
        new TalonFxDesiredUpdate(update).changes.values().forEach(change -> change.apply().accept(config));
    }
}
