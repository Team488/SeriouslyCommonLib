package xbot.common.controls.actuators;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import org.wpilib.hardware.bus.CANPort;

import xbot.common.controls.actuators.mock_adapters.MockCANMotorController;
import xbot.common.controls.configuration.ConfigurationApplyHandle;
import xbot.common.controls.configuration.ConfigurationApplyOutcome;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;
import xbot.common.injection.BaseCommonLibTest;
import xbot.common.injection.electrical_contract.CANMotorControllerInfo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compile-checked examples from the contributor usage guide, executed without real hardware. */
class CANConfigurationUsageTest extends BaseCommonLibTest {
    @Test
    void documentedUpdatePollingAndBoundedWaitUseTheSameConfirmation() {
        XCANMotorController motor = getInjectorComponent().motorControllerFactory().create(
                CANMotorControllerInfo.builder("Usage").withCanBus(CANPort.CAN_S0, 1).build(),
                "Usage", null, null);
        var mock = (MockCANMotorController) motor;
        var desiredPid = new XCANMotorControllerPIDProperties(1, 0, 0);
        motor.setPidDirectly(desiredPid, 0);
        motor.setPowerRange(-0.5, 0.5);
        mock.setAutomaticConfigurationApply(false);
        ConfigurationApplyHandle pendingConfiguration = motor.updateConfiguration(
                MotorConfigurationUpdate.builder().withPid(0, desiredPid).withPowerRange(-0.5, 0.5).build(),
                ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        assertTrue(pendingConfiguration.poll().isEmpty());
        assertFalse(motor.isReadyForControl());
        assertEquals(ConfigurationApplyOutcome.TIMED_OUT, pendingConfiguration.await(Duration.ZERO).outcome());
        mock.completeConfigurationApply();
        var result = pendingConfiguration.poll();
        assertTrue(result.orElseThrow().isApplied());
        assertTrue(motor.isReadyForControl());
        assertTrue(motor.applyAndWait(Duration.ofMillis(250), ConfigurationApplyPolicy.CONTINUE_CONTROL).isApplied());
    }
}
