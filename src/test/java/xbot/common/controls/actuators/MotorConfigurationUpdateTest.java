package xbot.common.controls.actuators;

import org.junit.jupiter.api.Test;

import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig;
import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig.InversionType;
import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig.NeutralMode;
import xbot.common.injection.electrical_contract.SparkMaxMotorControllerOutputConfig;
import xbot.common.injection.electrical_contract.TalonFxMotorControllerOutputConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.wpilib.units.Units.Amps;
import static org.wpilib.units.Units.Hertz;
import static org.wpilib.units.Units.Milliseconds;
import static org.wpilib.units.Units.RotationsPerSecond;
import static org.wpilib.units.Units.Second;
import static org.wpilib.units.Units.Seconds;
import static org.wpilib.units.Units.Volts;

class MotorConfigurationUpdateTest {
    @Test
    void snapshotsOutputAndBuilderStateWithoutReplacingUnspecifiedFields() {
        var output = new TalonFxMotorControllerOutputConfig().withStatorCurrentLimit(Amps.of(42))
                .withSupplyCurrentLimit(Amps.of(20), Amps.of(35), Milliseconds.of(250)).withRemoteCanCoderFeedback(12)
                .withInversionType(InversionType.Inverted).withNeutralMode(NeutralMode.Brake);
        var builder = MotorConfigurationUpdate.builder().withOutputConfig(output).withPid(2, new XCANMotorControllerPIDProperties(3, 2, 1));
        var update = builder.build();
        output.statorCurrentLimit = Amps.of(100);
        output.inversionType = InversionType.Normal;
        builder.withPid(2, new XCANMotorControllerPIDProperties(9, 0, 0));

        assertTrue(update.isValid());
        assertEquals(42, update.outputConfig().statorCurrentLimitAmps());
        assertEquals(0.25, update.outputConfig().supplyCurrentBurstDurationSeconds());
        assertEquals(12, update.outputConfig().feedbackCanCoderDeviceId());
        assertEquals(InversionType.Inverted, update.outputConfig().inversionType());
        assertEquals(3, update.pidSlots().get(2).p());
        assertThrows(UnsupportedOperationException.class, () -> update.pidSlots().clear());
        assertNull(update.powerRange());
        assertNull(update.voltageRange());
        assertNull(update.openLoopRampRates());
        assertEquals(100, builder.build().outputConfig().statorCurrentLimitAmps());
    }

    @Test
    void convertsEveryUnitFieldToImmutablePrimitiveValues() {
        var update = MotorConfigurationUpdate.builder().withPowerRange(-0.2, 0.8).withVoltageRange(Volts.of(-4), Volts.of(9))
                .withOpenLoopRampRates(Milliseconds.of(50), Seconds.of(2)).withClosedLoopRampRates(Seconds.of(3), Seconds.of(4))
                .withTrapezoidalProfileAcceleration(RotationsPerSecond.per(Second).of(5))
                .withTrapezoidalProfileJerk(RotationsPerSecond.per(Second).per(Second).of(6))
                .withTrapezoidalProfileMaxVelocity(RotationsPerSecond.of(7)).withPositionAndVelocityUpdateFrequency(Hertz.of(80)).build();

        assertTrue(update.isValid());
        assertEquals(new MotorConfigurationUpdate.Range(-0.2, 0.8), update.powerRange());
        assertEquals(new MotorConfigurationUpdate.Range(-4, 9), update.voltageRange());
        assertEquals(new MotorConfigurationUpdate.RampRates(0.05, 2), update.openLoopRampRates());
        assertEquals(new MotorConfigurationUpdate.RampRates(3, 4), update.closedLoopRampRates());
        assertEquals(5, update.trapezoidalProfileAcceleration());
        assertEquals(6, update.trapezoidalProfileJerk());
        assertEquals(7, update.trapezoidalProfileMaxVelocity());
        assertEquals(80, update.positionAndVelocityUpdateFrequency());
    }

    @Test
    void nullStatorLimitDisablesOnlyThatLimitAndRemainsSnapshotted() {
        var output = new TalonFxMotorControllerOutputConfig().withStatorCurrentLimit(null);
        var update = MotorConfigurationUpdate.builder().withOutputConfig(output).build();
        output.statorCurrentLimit = Amps.of(60);

        assertTrue(update.isValid());
        assertTrue(update.outputConfig().talonFx());
        assertNull(update.outputConfig().statorCurrentLimitAmps());
        assertEquals(40, update.outputConfig().supplyCurrentLimitAmps());
        assertEquals(70, update.outputConfig().burstSupplyCurrentLimitAmps());
        assertEquals(1, update.outputConfig().supplyCurrentBurstDurationSeconds());
    }

    @Test
    void invalidBuildsAreDataAndNeverThrowOrEraseUnknownOutputFields() {
        MotorConfigurationUpdate[] invalid = {
                MotorConfigurationUpdate.builder().withOutputConfig(null).build(),
                MotorConfigurationUpdate.builder().withOutputConfig(new CANMotorControllerOutputConfig() {
                }).build(),
                MotorConfigurationUpdate.builder().withPowerRange(1, -1).build(),
                MotorConfigurationUpdate.builder().withVoltageRange(Volts.of(Double.NaN), Volts.of(1)).build(),
                MotorConfigurationUpdate.builder().withPid(4, new XCANMotorControllerPIDProperties()).build(),
                MotorConfigurationUpdate.builder().withPid(0, null).build(),
                MotorConfigurationUpdate.builder().withPid(0, new XCANMotorControllerPIDProperties(Double.POSITIVE_INFINITY, 0, 0)).build(),
                MotorConfigurationUpdate.builder().withOpenLoopRampRates(Seconds.of(-1), Seconds.zero()).build(),
                MotorConfigurationUpdate.builder().withClosedLoopRampRates(null, Seconds.zero()).build(),
                MotorConfigurationUpdate.builder().withTrapezoidalProfileAcceleration(null).build(),
                MotorConfigurationUpdate.builder().withTrapezoidalProfileJerk(null).build(),
                MotorConfigurationUpdate.builder().withTrapezoidalProfileMaxVelocity(null).build(),
                MotorConfigurationUpdate.builder().withPositionAndVelocityUpdateFrequency(Hertz.zero()).build(),
                MotorConfigurationUpdate.builder()
                        .withOutputConfig(new TalonFxMotorControllerOutputConfig().withSupplyCurrentLimit(null, Amps.of(70), Seconds.of(1))).build(),
                MotorConfigurationUpdate.builder()
                        .withOutputConfig(new TalonFxMotorControllerOutputConfig().withSupplyCurrentLimit(Amps.of(40), null, Seconds.of(1))).build(),
                MotorConfigurationUpdate.builder()
                        .withOutputConfig(new TalonFxMotorControllerOutputConfig().withSupplyCurrentLimit(Amps.of(40), Amps.of(70), null)).build()
        };
        for (var update : invalid) {
            assertFalse(update.isValid());
            assertFalse(update.validationError().isBlank());
        }
    }

    @Test
    void sparkCurrentLimitsAreImmutableAndInvalidValuesAreRejected() {
        var output = new SparkMaxMotorControllerOutputConfig().withSmartCurrentLimit(Amps.of(30));
        var update = MotorConfigurationUpdate.builder().withOutputConfig(output).build();
        output.sparkStallCurrentLimit = Amps.of(100);
        assertTrue(update.isValid());
        assertEquals(30, update.outputConfig().sparkCurrentLimits().stallAmps());
        assertEquals(30, update.outputConfig().sparkCurrentLimits().freeAmps());
        assertFalse(MotorConfigurationUpdate.builder().withOutputConfig(
                new SparkMaxMotorControllerOutputConfig().withSmartCurrentLimit(Amps.of(Double.NaN))).build().isValid());
        assertFalse(MotorConfigurationUpdate.builder().withOutputConfig(
                new SparkMaxMotorControllerOutputConfig().withSmartCurrentLimit(null)).build().isValid());
    }
}
