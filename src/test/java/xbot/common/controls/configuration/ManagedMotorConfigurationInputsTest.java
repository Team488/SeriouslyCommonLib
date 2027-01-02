package xbot.common.controls.configuration;

import java.time.Duration;
import java.util.Arrays;
import java.util.stream.LongStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.littletonrobotics.junction.LogTable;

import org.wpilib.hardware.bus.CANPort;
import org.wpilib.units.Units;

import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.actuators.XCANMotorController;
import xbot.common.controls.actuators.XCANMotorControllerPIDProperties;
import xbot.common.controls.actuators.mock_adapters.MockCANMotorController;
import xbot.common.controls.actuators.wpi_adapters.CANSparkMaxWpiAdapter;
import xbot.common.controls.actuators.wpi_adapters.CANTalonFxWpiAdapter;
import xbot.common.controls.io_inputs.XCANMotorControllerInputs;
import xbot.common.injection.BaseCommonLibTest;
import xbot.common.injection.DeviceAddress;
import xbot.common.injection.electrical_contract.CANBusId;
import xbot.common.injection.electrical_contract.CANMotorControllerInfo;
import xbot.common.injection.electrical_contract.MotorControllerType;
import xbot.common.logging.assertion.RobotAssertionManager;
import xbot.common.logging.assertion.SilentRobotAssertionHandler;
import xbot.common.properties.PowerDistributionProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagedMotorConfigurationInputsTest extends BaseCommonLibTest {
    @Test
    void undefinedInitialPidAndOutputRangeAreOwnedBeforeFirstReadiness() {
        try (var service = getInjectorComponent().asyncCANRequestService()) {
            service.start();
            var motor = (MockCANMotorController) getInjectorComponent().motorControllerFactory().create(info("Initial"), "Owner", null, null);
            assertFalse(motor.isReadyForControl());
            assertEquals(-1, motor.minPower);
            assertEquals(1, motor.maxPower);
            for (int slot = 0; slot < 4; slot++) {
                var pid = motor.getDesiredPidProperties(slot);
                assertEquals(0, pid.p());
                assertEquals(0, pid.i());
                assertEquals(0, pid.d());
                assertEquals(0, pid.velocityFeedForward());
            }
            motor.setPidDirectly(4, 0, 0);
            motor.setPowerRange(-0.2, 0.3);
            var pending = motor.updateConfiguration(MotorConfigurationUpdate.builder().withPowerRange(-0.2, 0.3).build(),
                    ConfigurationApplyPolicy.CONTINUE_CONTROL);
            motor.setPower(0.2);
            assertEquals(0, motor.getPower());
            assertFalse(motor.isReadyForControl());
            captureFrame(service);
            assertTrue(motor.isReadyForControl());
            assertTrue(motor.isConfigurationSynchronized());
            assertTrue(pending.poll().orElseThrow().isApplied());
            assertEquals(4, motor.getDesiredPidProperties(0).p());
            assertEquals(-0.2, motor.minPower);
            assertEquals(0.3, motor.maxPower);
            motor.setPower(0.2);
            assertEquals(0.2, motor.getPower());
        }
    }

    @Test
    void initialTunablesAreCapturedForEverySlotBeforePeriodicRuns() {
        try (var service = getInjectorComponent().asyncCANRequestService()) {
            service.start();
            var initial = new XCANMotorControllerPIDProperties(2, 3, 4, 5, 6, 7, 0.6, -0.4);
            var motor = (MockCANMotorController) getInjectorComponent().motorControllerFactory().create(info("Tuned"), "Owner", "Pid", initial);
            for (int slot = 0; slot < 4; slot++) {
                assertEquals(initial, motor.getDesiredPidProperties(slot));
            }
            assertEquals(-0.4, motor.minPower);
            assertEquals(0.6, motor.maxPower);
            assertFalse(motor.isReadyForControl());
            captureFrame(service);
            assertTrue(motor.isReadyForControl());
            assertTrue(motor.isConfigurationSynchronized());
        }
    }

    @Test
    void mockReplayUsesRecordedConfirmationAndRequiresAFreshCommandAfterGating() {
        try (var service = new AsyncCANRequestService(16, Duration.ofSeconds(2), new WorkerSchedulingPolicy(), true)) {
            var component = getInjectorComponent();
            var motor = new MockCANMotorController(info("ReplayMock"), "Owner", tunableFactory, component.devicePolice(),
                    null, null, component.dataFrameRegistry(), new PowerDistributionProperties(), service);
            service.start();
            assertFalse(motor.isReadyForControl());
            var configuration = confirmedStartup(6, "Initial mock defaults confirmed");
            loadFrame(service, configuration);
            assertTrue(motor.isReadyForControl());
            motor.setPower(0.2);
            var live = motor.requestApply(ConfigurationApplyPolicy.CONTINUE_CONTROL);
            assertTrue(motor.isReadyForControl());
            var pending = motor.requestApply(ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
            assertFalse(motor.isReadyForControl());
            assertTrue(pending.poll().isEmpty());
            assertEquals(ConfigurationApplyOutcome.TIMED_OUT, pending.await(Duration.ZERO).outcome());
            configuration.requestIds = new long[] { 7, 8 };
            configuration.requestedRevisions = new long[] { 6, 6 };
            configuration.outcomeConfirmedRevisions = new long[] { 6, 6 };
            configuration.outcomes = new String[] { "APPLIED", "APPLIED" };
            configuration.outcomeDetails = new String[] { "Live request confirmed", "Disabling request confirmed" };
            loadFrame(service, configuration);
            assertTrue(live.poll().orElseThrow().isApplied());
            assertTrue(pending.poll().orElseThrow().isApplied());
            assertTrue(motor.isReadyForControl());
            assertEquals(0, motor.getPower(), "Confirmation must not replay the earlier command");
            motor.setPower(0.3);
            assertEquals(0.3, motor.getPower());
            assertEquals(0, service.getMetrics().workerThreadCount());
        }
    }

    @Test
    void talonReplayConstructsVendorDeviceButUsesRecordedInputsAndReadiness() throws ReflectiveOperationException {
        try (var service = new AsyncCANRequestService(16, Duration.ofSeconds(2), new WorkerSchedulingPolicy(), true);
                var motor = new CANTalonFxWpiAdapter(info("ReplayTalon"), "Owner",
                        getInjectorComponent().tunableFactory(), getInjectorComponent().devicePolice(), null, null,
                        getInjectorComponent().dataFrameRegistry(), new PowerDistributionProperties(), service)) {
            service.start();
            assertFalse(service.isStarted());
            assertNotNull(motor.getInternalTalonFx());
            assertEquals(23, motor.getInternalTalonFx().getDeviceID());
            assertFalse(motor.isReadyForControl());
            loadFrame(service, confirmedStartup(5, "Initial defaults confirmed"));
            assertTrue(motor.isReadyForControl());
            assertTrue(motor.isConfigurationSynchronized());
            assertRecordedMotorInputs(motor);
            motor.setPower(0.2);
            motor.setVoltage(Units.Volts.of(1));
            motor.setRawPositionTarget(Units.Rotations.of(1), XCANMotorController.MotorPidMode.Voltage, 0);
            motor.setRawVelocityTarget(Units.RotationsPerSecond.of(1), XCANMotorController.MotorPidMode.Voltage, 0);
            motor.setRawPosition(Units.Rotations.of(0));
            motor.refreshDataFrame();
            var live = motor.requestApply(ConfigurationApplyPolicy.CONTINUE_CONTROL);
            assertTrue(motor.isReadyForControl());
            assertTrue(live.poll().isEmpty());
            var pending = motor.requestApply(ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
            assertFalse(motor.isReadyForControl());
            assertTrue(pending.poll().isEmpty());
            assertEquals(ConfigurationApplyOutcome.TIMED_OUT, pending.await(Duration.ofMillis(5)).outcome());
            assertEquals(0, service.getMetrics().workerThreadCount());
        }
    }

    private static CANMotorControllerInfo info(String name) {
        return CANMotorControllerInfo.builder(name).withType(MotorControllerType.TalonFx).withCanBus(CANBusId.Canivore, 23).build();
    }

    @ParameterizedTest
    @CsvSource({ "unsupported,can_s0", "can_s2,can_s2", "*,*" })
    void talonRegistersItsEffectiveBusWithoutRejectingMaintenance(String requestedBus, String expectedBus) {
        try (var service = getInjectorComponent().asyncCANRequestService()) {
            service.start();
            try (var motor = new CANTalonFxWpiAdapter(CANMotorControllerInfo.builder("NativeTalonBus")
                    .withType(MotorControllerType.TalonFx).withCanBus(new CANBusId(requestedBus), 25).build(), "Owner",
                    getInjectorComponent().tunableFactory(), getInjectorComponent().devicePolice(), null, null,
                    getInjectorComponent().dataFrameRegistry(), new PowerDistributionProperties(), service)) {
                assertEquals(new CANBusId(expectedBus), motor.busId);
                assertSame(motor, getInjectorComponent().devicePolice().findDevice(DeviceAddress.can(motor.busId, 25)).orElseThrow());
                assertNotNull(motor.getInternalTalonFx());
                assertTrue(motor.requestApply(ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED).poll().isEmpty());
                assertTrue(service.getMetrics(motor.busId).running());
                assertEquals(0, service.getMetrics(motor.busId).rejectedTotal());
            }
        }
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(com.revrobotics.sim.REVSimExtension.class)
    void sparkReplayUsesRecordedConfirmationAndRejectsUnsupportedBatchesWithoutGating() throws ReflectiveOperationException {
        try (var service = new AsyncCANRequestService(16, Duration.ofSeconds(2), new WorkerSchedulingPolicy(), true);
                var motor = new CANSparkMaxWpiAdapter(CANMotorControllerInfo.builder("ReplaySpark")
                        .withCanBus(CANBusId.fromPort(org.wpilib.hardware.bus.CANPort.CAN_S0), 24).build(), "Owner",
                        getInjectorComponent().tunableFactory(), getInjectorComponent().devicePolice(), null, null,
                        getInjectorComponent().dataFrameRegistry(), new PowerDistributionProperties(), service)) {
            service.start();
            assertNotNull(motor.getInternalSparkMax());
            assertFalse(service.isStarted());
            assertFalse(motor.isReadyForControl());
            var configuration = confirmedStartup(6, "Initial Spark defaults confirmed");
            loadFrame(service, configuration);
            assertTrue(motor.isReadyForControl());
            assertRecordedMotorInputs(motor);
            motor.setPower(0.2);
            motor.setVoltage(Units.Volts.of(1));
            motor.setRawPositionTarget(Units.Rotations.of(1), XCANMotorController.MotorPidMode.Voltage, 3);
            motor.setRawVelocityTargetWithFeedForward(Units.RotationsPerSecond.of(1), XCANMotorController.MotorPidMode.Voltage, 1, 3);
            motor.setRawPosition(Units.Rotations.zero());
            motor.refreshDataFrame();
            String[] diagnostic = new String[1];
            RobotAssertionManager.configure(new SilentRobotAssertionHandler() {
                @Override
                protected void handlePlatformException(RuntimeException exception) {
                    diagnostic[0] = exception.getMessage();
                }
            });
            var rejected = motor.updateConfiguration(MotorConfigurationUpdate.builder()
                    .withPid(0, new XCANMotorControllerPIDProperties(9, 0, 0))
                    .withVoltageRange(Units.Volts.of(-5), Units.Volts.of(5)).build(), ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
            assertTrue(diagnostic[0].contains("Voltage output ranges"));
            assertTrue(motor.isReadyForControl());
            configuration.requestIds = new long[] { 7 };
            configuration.requestedRevisions = new long[] { 0 };
            configuration.outcomeConfirmedRevisions = new long[] { -1 };
            configuration.outcomes = new String[] { "UNSUPPORTED" };
            configuration.outcomeDetails = new String[] { diagnostic[0] };
            loadFrame(service, configuration);
            assertEquals(ConfigurationApplyOutcome.UNSUPPORTED, rejected.poll().orElseThrow().outcome());
            assertEquals(6, motor.getConfigurationStatus().desiredRevision());
            var pending = motor.requestApply(ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
            assertFalse(motor.isReadyForControl());
            assertTrue(pending.poll().isEmpty());
            assertEquals(ConfigurationApplyOutcome.TIMED_OUT, pending.await(Duration.ZERO).outcome());
            configuration.requestIds = new long[] { 8 };
            configuration.requestedRevisions = new long[] { 7 };
            configuration.outcomeConfirmedRevisions = new long[] { 7 };
            configuration.outcomes = new String[] { "APPLIED" };
            configuration.outcomeDetails = new String[] { "Disabling update confirmed" };
            configuration.desiredRevision = 7;
            configuration.confirmedRevision = 7;
            loadFrame(service, configuration);
            assertTrue(pending.poll().orElseThrow().isApplied());
            assertTrue(motor.isReadyForControl());
            assertEquals(0, service.getMetrics().workerThreadCount());
        }
    }

    private void assertRecordedMotorInputs(XCANMotorController motor) throws ReflectiveOperationException {
        var field = XCANMotorController.class.getDeclaredField("inputs");
        field.setAccessible(true);
        var inputs = (XCANMotorControllerInputs) field.get(motor);
        inputs.angle = Units.Rotations.of(3);
        inputs.angularVelocity = Units.RotationsPerSecond.of(2);
        inputs.voltage = Units.Volts.of(4);
        inputs.current = Units.Amps.of(4);
        inputs.dutyCycle = 0.5;
        motor.refreshDataFrame();
        assertEquals(3, motor.getRawPosition().in(Units.Rotations));
        assertEquals(2, motor.getRawVelocity().in(Units.RotationsPerSecond));
        assertEquals(4, motor.getVoltage().in(Units.Volts));
        assertEquals(4, motor.getCurrent().in(Units.Amps));
        assertEquals(0.5, motor.getPower());
    }

    @ParameterizedTest
    @CsvSource({ "can_s0,CAN_S0", "*,CAN_S0", "unsupported,CAN_S0", "can_s2,CAN_S2" })
    @org.junit.jupiter.api.extension.ExtendWith(com.revrobotics.sim.REVSimExtension.class)
    void nativeSparkSimulationUsesTheEffectiveBusAndConfirmsBatches(String requestedBus, CANPort expectedPort) throws InterruptedException {
        try (var service = getInjectorComponent().asyncCANRequestService()) {
            service.start();
            try (var motor = new CANSparkMaxWpiAdapter(CANMotorControllerInfo.builder("NativeSpark")
                    .withCanBus(new CANBusId(requestedBus), 62).build(), "Owner",
                    getInjectorComponent().tunableFactory(), getInjectorComponent().devicePolice(), null, null,
                    getInjectorComponent().dataFrameRegistry(), new PowerDistributionProperties(), service)) {
                assertNotNull(motor.getInternalSparkMax());
                assertEquals(CANBusId.fromPort(expectedPort), motor.busId);
                assertSame(motor, getInjectorComponent().devicePolice().findDevice(DeviceAddress.can(motor.busId, 62)).orElseThrow());
                var handle = motor.updateConfiguration(MotorConfigurationUpdate.builder()
                        .withPid(3, new XCANMotorControllerPIDProperties(0.2, 0.3, 0.4))
                        .withPowerRange(-0.4, 0.5).build(), ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
                assertFalse(motor.isReadyForControl());
                long start = System.nanoTime();
                while (handle.poll().isEmpty() && System.nanoTime() - start < Duration.ofSeconds(5).toNanos()) {
                    org.wpilib.simulation.SimHooks.stepTimingAsync(0.02);
                    captureFrame(service);
                    Thread.sleep(5);
                }
                assertTrue(handle.poll().isPresent(), motor.getConfigurationStatus().detail());
                assertTrue(handle.poll().orElseThrow().isApplied());
                assertTrue(motor.isReadyForControl());
                assertEquals((double) (float) 0.2, motor.getInternalSparkMax().configAccessor.closedLoop
                        .getP(com.revrobotics.spark.ClosedLoopSlot.kSlot3));
                var pending = motor.requestApply(ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
                assertFalse(motor.isReadyForControl());
                assertTrue(pending.poll().isEmpty());
            }
        }
    }

    private static CANConfigurationInputs confirmedStartup(int revision, String detail) {
        var inputs = new CANConfigurationInputs();
        inputs.supported = true;
        inputs.healthy = true;
        inputs.ready = true;
        inputs.synchronizedConfiguration = true;
        inputs.desiredRevision = revision;
        inputs.confirmedRevision = revision;
        inputs.requestIds = LongStream.rangeClosed(1, revision).toArray();
        inputs.requestedRevisions = inputs.requestIds.clone();
        inputs.outcomeConfirmedRevisions = new long[revision];
        Arrays.fill(inputs.outcomeConfirmedRevisions, revision);
        inputs.outcomes = new String[revision];
        Arrays.fill(inputs.outcomes, "SUPERSEDED");
        inputs.outcomes[revision - 1] = "APPLIED";
        inputs.outcomeDetails = new String[revision];
        Arrays.fill(inputs.outcomeDetails, "");
        inputs.outcomeDetails[revision - 1] = detail;
        return inputs;
    }

    private static void captureFrame(AsyncCANRequestService service) {
        assertTrue(service.refreshDataFrame((key, inputs) -> inputs.toLog(new LogTable(0))));
    }

    private static void loadFrame(AsyncCANRequestService service, CANConfigurationInputs configuration) {
        var table = new LogTable(0);
        configuration.toLog(table);
        assertTrue(service.refreshDataFrame((key, inputs) -> inputs.fromLog(table)));
    }
}
