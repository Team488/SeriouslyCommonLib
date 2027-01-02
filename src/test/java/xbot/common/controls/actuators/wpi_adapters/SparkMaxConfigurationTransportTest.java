package xbot.common.controls.actuators.wpi_adapters;

import com.revrobotics.PersistMode;
import com.revrobotics.REVLibError;
import com.revrobotics.ResetMode;
import com.revrobotics.sim.REVSimExtension;
import com.revrobotics.spark.ClosedLoopSlot;
import com.revrobotics.spark.SparkBase;
import com.revrobotics.spark.SparkMax;
import com.revrobotics.spark.config.SparkMaxConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import org.wpilib.hardware.bus.CANPort;

import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.actuators.XCANMotorControllerPIDProperties;
import xbot.common.injection.BaseCommonLibTest;
import xbot.common.injection.electrical_contract.CANMotorControllerOutputConfig;
import xbot.common.injection.electrical_contract.SparkMaxMotorControllerOutputConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.wpilib.units.Units.Amps;
import static org.wpilib.units.Units.Hertz;
import static org.wpilib.units.Units.RPM;
import static org.wpilib.units.Units.RotationsPerSecond;
import static org.wpilib.units.Units.Second;
import static org.wpilib.units.Units.Seconds;

@ExtendWith(REVSimExtension.class)
class SparkMaxConfigurationTransportTest extends BaseCommonLibTest {
    @ParameterizedTest
    @CsvSource({ "0, 0", "0.3, 0.7", "2, 4" })
    void nativeSimulationRoundTripsSdkSettingsWithoutTouchingUnownedSettings(double openRamp, double closedRamp) {
        try (var spark = new SparkMax(CANPort.CAN_S0, 61, SparkMax.MotorType.kBrushless)) {
            var transport = new SparkMaxConfigurationTransport(spark);
            var seed = new SparkMaxConfig();
            seed.closedLoop.dFilter(0.6, ClosedLoopSlot.kSlot1);
            seed.signals.faultsPeriodMs(17).warningsPeriodMs(17);
            seed.voltageCompensation(11);
            assertEquals(REVLibError.kOk, spark.configure(seed, ResetMode.kNoResetSafeParameters, PersistMode.kNoPersistParameters));
            var output = new SparkMaxMotorControllerOutputConfig().withSmartCurrentLimit(Amps.of(30), Amps.of(40), RPM.of(100));
            output.inversionType = CANMotorControllerOutputConfig.InversionType.Inverted;
            output.neutralMode = CANMotorControllerOutputConfig.NeutralMode.Brake;
            var builder = MotorConfigurationUpdate.builder().withOutputConfig(output).withPowerRange(-0.3, 0.7)
                    .withOpenLoopRampRates(Seconds.of(openRamp), Seconds.zero())
                    .withClosedLoopRampRates(Seconds.of(closedRamp), Seconds.zero())
                    .withTrapezoidalProfileAcceleration(RotationsPerSecond.per(Second).of(5))
                    .withTrapezoidalProfileMaxVelocity(RotationsPerSecond.of(6))
                    .withPositionAndVelocityUpdateFrequency(Hertz.of(50));
            for (int slot = 0; slot < 4; slot++) {
                builder.withPid(slot, new XCANMotorControllerPIDProperties(0.1 + slot, 0.2, 0.3, 0.4, 0.5, 0.6, 1, -1));
            }
            var desired = SparkMaxDesiredUpdate.config(builder.build());
            assertTrue(transport.write(desired));
            for (var slot : ClosedLoopSlot.values()) {
                assertEquals((double) (float) (0.1 + slot.value), spark.configAccessor.closedLoop.getP(slot));
                assertEquals((double) (float) 0.2, spark.configAccessor.closedLoop.getI(slot));
                assertEquals((double) (float) 0.3, spark.configAccessor.closedLoop.getD(slot));
                assertEquals((double) (float) 0.4, spark.configAccessor.closedLoop.feedForward.getkS(slot));
                assertEquals((double) (float) 0.5, spark.configAccessor.closedLoop.feedForward.getkV(slot));
                assertEquals((double) (float) 0.6, spark.configAccessor.closedLoop.feedForward.getkG(slot));
                assertEquals((double) (float) -0.3, spark.configAccessor.closedLoop.getMinOutput(slot));
                assertEquals((double) (float) 0.7, spark.configAccessor.closedLoop.getMaxOutput(slot));
            }
            assertEquals(30, spark.configAccessor.getSmartCurrentLimit());
            assertEquals(40, spark.configAccessor.getSmartCurrentFreeLimit());
            assertEquals(100, spark.configAccessor.getSmartCurrentRPMLimit());
            assertEquals(300, spark.configAccessor.closedLoop.maxMotion.getMaxAcceleration());
            assertEquals(360, spark.configAccessor.closedLoop.maxMotion.getCruiseVelocity());
            assertEquals(20, spark.configAccessor.signals.getPrimaryEncoderPositionPeriodMs());
            assertEquals((double) (float) 0.6, spark.configAccessor.closedLoop.getDFilter(ClosedLoopSlot.kSlot1));
            assertEquals(17, spark.configAccessor.signals.getFaultsPeriodMs());
            assertEquals(17, spark.configAccessor.signals.getWarningsPeriodMs());
            assertEquals(11, spark.configAccessor.getVoltageCompensation());
            assertEquals(openRamp, spark.configAccessor.getOpenLoopRampRate(), 1e-6);
            assertEquals(closedRamp, spark.configAccessor.getClosedLoopRampRate(), 1e-6);
        }
    }

    @Test
    void sdkPatchesPreservePreviouslyConfiguredCurrentLimits() {
        try (var spark = new SparkMax(CANPort.CAN_S0, 61, SparkMax.MotorType.kBrushless)) {
            var transport = new SparkMaxConfigurationTransport(spark);
            var seed = new SparkMaxConfig();
            seed.smartCurrentLimit(30, 40, 100);
            seed.closedLoop.outputRange(-0.3, 0.7);
            assertEquals(REVLibError.kOk, spark.configure(seed, ResetMode.kNoResetSafeParameters, PersistMode.kNoPersistParameters));
            assertTrue(transport.write(SparkMaxDesiredUpdate.config(MotorConfigurationUpdate.builder().withPowerRange(-0.5, 0.6).build())));
            assertEquals(30, spark.configAccessor.getSmartCurrentLimit());
            assertEquals(40, spark.configAccessor.getSmartCurrentFreeLimit());
            assertEquals(100, spark.configAccessor.getSmartCurrentRPMLimit());
            assertEquals((double) (float) -0.5, spark.configAccessor.closedLoop.getMinOutput());
            assertEquals((double) (float) 0.6, spark.configAccessor.closedLoop.getMaxOutput());
        }
    }

    @Test
    void publicSdkCommandsSupportSlotsNeutralAndEncoderPosition() {
        try (var spark = new SparkMax(CANPort.CAN_S0, 61, SparkMax.MotorType.kBrushless)) {
            var transport = new SparkMaxConfigurationTransport(spark);
            assertTrue(transport.control(SparkBase.ControlType.kDutyCycle, 0.4, 0, 0));
            assertTrue(transport.control(SparkBase.ControlType.kPosition, 2, 3, 0.5));
            assertFalse(transport.control(SparkBase.ControlType.kPosition, 2, 4, 0.5));
            assertTrue(transport.neutral());
            assertTrue(transport.position(2));
        }
    }
}
