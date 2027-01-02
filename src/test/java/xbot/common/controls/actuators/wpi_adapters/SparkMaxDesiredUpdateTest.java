package xbot.common.controls.actuators.wpi_adapters;

import org.junit.jupiter.api.Test;

import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.actuators.XCANMotorControllerPIDProperties;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.wpilib.units.Units.Hertz;
import static org.wpilib.units.Units.Seconds;
import static org.wpilib.units.Units.Volts;

class SparkMaxDesiredUpdateTest {
    @Test
    void rejectsValuesNotRepresentableBySdkBeforeDesiredStateChanges() {
        assertTrue(SparkMaxDesiredUpdate.representable(MotorConfigurationUpdate.builder()
                .withOpenLoopRampRates(Seconds.zero(), Seconds.zero()).build()));
        assertTrue(SparkMaxDesiredUpdate.representable(MotorConfigurationUpdate.builder()
                .withOpenLoopRampRates(Seconds.of(0.3), Seconds.zero()).build()));
        assertFalse(SparkMaxDesiredUpdate.representable(MotorConfigurationUpdate.builder()
                .withOpenLoopRampRates(Seconds.of(Double.MIN_VALUE), Seconds.zero()).build()));
        assertFalse(SparkMaxDesiredUpdate.representable(MotorConfigurationUpdate.builder()
                .withOpenLoopRampRates(Seconds.of(Double.MAX_VALUE), Seconds.zero()).build()));
        assertFalse(SparkMaxDesiredUpdate.representable(MotorConfigurationUpdate.builder()
                .withPid(0, new XCANMotorControllerPIDProperties(Double.MAX_VALUE, 0, 0)).build()));
    }

    @Test
    void unsupportedSettingsRejectWholeBatches() {
        assertNotNull(SparkMaxDesiredUpdate.unsupported(MotorConfigurationUpdate.builder()
                .withPid(0, new XCANMotorControllerPIDProperties(1, 0, 0)).withVoltageRange(Volts.of(-5), Volts.of(5)).build()));
        assertNotNull(SparkMaxDesiredUpdate.unsupported(MotorConfigurationUpdate.builder()
                .withOpenLoopRampRates(Seconds.of(1), Seconds.of(1)).build()));
        assertNotNull(SparkMaxDesiredUpdate.unsupported(MotorConfigurationUpdate.builder()
                .withPositionAndVelocityUpdateFrequency(Hertz.of(2000)).build()));
    }
}
