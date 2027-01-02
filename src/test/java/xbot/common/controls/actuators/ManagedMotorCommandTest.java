package xbot.common.controls.actuators;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import org.wpilib.units.measure.Angle;

import xbot.common.controls.actuators.mock_adapters.MockCANMotorController;
import xbot.common.controls.configuration.AsyncCANRequestService;
import xbot.common.controls.configuration.WorkerSchedulingPolicy;
import xbot.common.injection.BaseCommonLibTest;
import xbot.common.injection.electrical_contract.CANBusId;
import xbot.common.injection.electrical_contract.CANMotorControllerInfo;
import xbot.common.logging.assertion.LoudRobotAssertionHandler;
import xbot.common.logging.assertion.RobotAssertionException;
import xbot.common.logging.assertion.RobotAssertionManager;
import xbot.common.logging.assertion.SilentRobotAssertionHandler;
import xbot.common.properties.PowerDistributionProperties;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.wpilib.units.Units.Rotations;
import static org.wpilib.units.Units.RotationsPerSecond;
import static org.wpilib.units.Units.Volts;

class ManagedMotorCommandTest extends BaseCommonLibTest {
    @Test
    void commandValidationPreservesAssertionPoliciesAndVendorSlotBounds() {
        try (var service = new AsyncCANRequestService(8, Duration.ofSeconds(1), new WorkerSchedulingPolicy(), true)) {
            service.start();
            var info = CANMotorControllerInfo.builder("CommandMotor").withCanBus(new CANBusId("can_s0"), 71).build();
            var component = getInjectorComponent();
            var motor = new MockCANMotorController(info, "CommandTest", tunableFactory, component.devicePolice(),
                    null, null, component.dataFrameRegistry(), new PowerDistributionProperties(), service);
            RobotAssertionManager.configure(new LoudRobotAssertionHandler());
            assertThrows(RobotAssertionException.class, () -> motor.setRawPositionTarget((Angle) null, XCANMotorController.MotorPidMode.Voltage, 0));
            assertThrows(RobotAssertionException.class,
                    () -> motor.setRawPositionTarget(Rotations.of(Double.NaN), XCANMotorController.MotorPidMode.Voltage, 0));
            assertThrows(RobotAssertionException.class, () -> motor.setRawVelocityTarget(RotationsPerSecond.of(1), null, 0));
            assertThrows(RobotAssertionException.class,
                    () -> motor.setRawVelocityTarget(RotationsPerSecond.of(1), XCANMotorController.MotorPidMode.Voltage, -1));
            assertThrows(RobotAssertionException.class, () -> motor.setRawVelocityTargetWithFeedForward(
                    RotationsPerSecond.of(1), XCANMotorController.MotorPidMode.Voltage, Double.POSITIVE_INFINITY, 0));
            assertThrows(RobotAssertionException.class, () -> motor.setPower(Double.NaN));
            assertThrows(RobotAssertionException.class, () -> motor.setVoltage(null));
            assertThrows(RobotAssertionException.class, () -> motor.setVoltage(Volts.of(Double.POSITIVE_INFINITY)));
            assertDoesNotThrow(() -> motor.setRawPositionTarget(Rotations.of(1), XCANMotorController.MotorPidMode.Voltage, 3));
            assertThrows(RobotAssertionException.class, () -> motor.setRawPositionTarget(Rotations.of(1), XCANMotorController.MotorPidMode.Voltage, 4));
            RobotAssertionManager.configure(new SilentRobotAssertionHandler());
            var before = motor.getConfigurationStatus();
            assertDoesNotThrow(() -> motor.setRawPositionTarget(Rotations.of(1), null, 0));
            assertEquals(before, motor.getConfigurationStatus(), "Rejected commands must not change configuration state");
            assertEquals(0, service.getMetrics().workerThreadCount());
        }
    }
}
