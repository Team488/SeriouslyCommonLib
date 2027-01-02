package xbot.common.controls.actuators;

import java.time.Duration;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import org.wpilib.units.measure.Angle;
import org.wpilib.util.Alert;

import xbot.common.controls.actuators.mock_adapters.MockCANMotorController;
import xbot.common.controls.actuators.wpi_adapters.CANSparkMaxWpiAdapter;
import xbot.common.controls.actuators.wpi_adapters.CANTalonFxWpiAdapter;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.wpilib.units.Units.Rotations;
import static org.wpilib.units.Units.RotationsPerSecond;
import static org.wpilib.units.Units.Volts;

class ManagedMotorCommandTest extends BaseCommonLibTest {
    enum Vendor {
        TALON, SPARK, MOCK
    }

    @ParameterizedTest
    @EnumSource(value = Vendor.class, names = { "TALON", "SPARK" })
    @org.junit.jupiter.api.extension.ExtendWith(com.revrobotics.sim.REVSimExtension.class)
    void gatedReplayAcceptsExplicitStopsButNotZeroClosedLoopTargets(Vendor vendor) throws Exception {
        try (var service = new AsyncCANRequestService(8, Duration.ofSeconds(1), new WorkerSchedulingPolicy(), true)) {
            service.start();
            var motor = (ManagedCANMotorController) create(vendor, service);
            try {
                var field = ManagedMotorSupport.class.getDeclaredField("commandAlert");
                field.setAccessible(true);
                var alert = (Alert) field.get(motor.motorSupport);
                assertFalse(motor.isReadyForControl());
                motor.setPower(0.4);
                assertTrue(alert.get());
                motor.setPowerRange(0.2, 0.7);
                motor.setPower(0);
                assertFalse(alert.get(), "Zero power must bypass the gate and a nonzero minimum output");
                motor.setRawVelocityTarget(RotationsPerSecond.zero(), XCANMotorController.MotorPidMode.Voltage, 0);
                assertTrue(alert.get(), "A zero velocity target is still closed-loop control, not a stop");
                motor.setVoltage(Volts.zero());
                assertFalse(alert.get());
                assertFalse(motor.isReadyForControl());
                assertEquals(0, service.getMetrics().workerThreadCount());
            } finally {
                ((AutoCloseable) motor).close();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Vendor.class)
    void commandValidationPreservesAssertionPoliciesAndVendorSlotBounds(Vendor vendor) {
        try (var service = new AsyncCANRequestService(8, Duration.ofSeconds(1), new WorkerSchedulingPolicy(), true)) {
            service.start();
            XCANMotorController motor = create(vendor, service);
            try {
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
                int slots = vendor == Vendor.TALON ? 3 : 4;
                assertDoesNotThrow(() -> motor.setRawPositionTarget(Rotations.of(1), XCANMotorController.MotorPidMode.Voltage, slots - 1));
                assertThrows(RobotAssertionException.class, () -> motor.setRawPositionTarget(Rotations.of(1), XCANMotorController.MotorPidMode.Voltage, slots));
                RobotAssertionManager.configure(new SilentRobotAssertionHandler());
                var before = motor.getConfigurationStatus();
                assertDoesNotThrow(() -> motor.setRawPositionTarget(Rotations.of(1), null, 0));
                assertEquals(before, motor.getConfigurationStatus(), "Rejected commands must not change configuration state");
                assertEquals(0, service.getMetrics().workerThreadCount());
            } finally {
                if (motor instanceof AutoCloseable closeable) {
                    assertDoesNotThrow(closeable::close);
                }
            }
        }
    }

    private XCANMotorController create(Vendor vendor, AsyncCANRequestService service) {
        var info = CANMotorControllerInfo.builder("CommandMotor").withCanBus(new CANBusId("can_s0"), 41).build();
        var component = getInjectorComponent();
        return switch (vendor) {
            case TALON -> new CANTalonFxWpiAdapter(info, "CommandTest", tunableFactory, component.devicePolice(),
                    null, null, component.dataFrameRegistry(), new PowerDistributionProperties(), service);
            case SPARK -> new CANSparkMaxWpiAdapter(info, "CommandTest", tunableFactory, component.devicePolice(),
                    null, null, component.dataFrameRegistry(), new PowerDistributionProperties(), service);
            case MOCK -> new MockCANMotorController(info, "CommandTest", tunableFactory, component.devicePolice(),
                    null, null, component.dataFrameRegistry(), new PowerDistributionProperties(), service);
        };
    }
}
