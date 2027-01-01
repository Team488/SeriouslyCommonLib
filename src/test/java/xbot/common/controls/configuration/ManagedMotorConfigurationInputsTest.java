package xbot.common.controls.configuration;

import java.time.Duration;
import java.util.Arrays;
import java.util.stream.LongStream;

import org.junit.jupiter.api.Test;
import org.littletonrobotics.junction.LogTable;

import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.actuators.XCANMotorControllerPIDProperties;
import xbot.common.controls.actuators.mock_adapters.MockCANMotorController;
import xbot.common.injection.BaseCommonLibTest;
import xbot.common.injection.electrical_contract.CANBusId;
import xbot.common.injection.electrical_contract.CANMotorControllerInfo;
import xbot.common.injection.electrical_contract.MotorControllerType;
import xbot.common.properties.PowerDistributionProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    private static CANMotorControllerInfo info(String name) {
        return CANMotorControllerInfo.builder(name).withType(MotorControllerType.TalonFx).withCanBus(CANBusId.Canivore, 23).build();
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
