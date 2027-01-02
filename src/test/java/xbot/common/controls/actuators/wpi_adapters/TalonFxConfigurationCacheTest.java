package xbot.common.controls.actuators.wpi_adapters;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import com.ctre.phoenix6.StatusCode;
import com.ctre.phoenix6.configs.TalonFXConfiguration;
import com.ctre.phoenix6.controls.ControlRequest;
import com.ctre.phoenix6.controls.DutyCycleOut;
import com.ctre.phoenix6.controls.MotionMagicVoltage;
import com.ctre.phoenix6.controls.PositionVoltage;
import com.ctre.phoenix6.controls.VelocityVoltage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import org.wpilib.units.measure.Angle;

import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.actuators.XCANMotorControllerPIDProperties;
import xbot.common.controls.configuration.AsyncCANRequestService;
import xbot.common.controls.configuration.CANConfigurationInputs;
import xbot.common.controls.configuration.ConfigurationApplyOutcome;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;
import xbot.common.injection.electrical_contract.CANBusId;
import xbot.common.injection.electrical_contract.TalonFxMotorControllerOutputConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.wpilib.units.Units.Rotations;

class TalonFxConfigurationCacheTest extends MotorConfigurationContractTest {
    private final FakeDevice device = new FakeDevice();
    private final TalonFxConfigurationCache cache = new TalonFxConfigurationCache(device, () -> false, () -> true);

    @Override
    protected TalonFxConfigurationCache configurationForContract() {
        return cache;
    }

    @Override
    protected xbot.common.controls.configuration.ConfigurationApplyHandle updateForContract(double value, ConfigurationApplyPolicy policy) {
        return update(value, policy);
    }

    @Override
    protected void settleForContract() {
        settle();
    }

    @Override
    protected boolean sendForContract(boolean position) {
        return (position ? cache.position(Rotations.of(1)) : cache.control(new DutyCycleOut(0.4))).isOK();
    }

    @Override
    protected void duringCallerForContract(Runnable action) {
        device.duringCaller = action;
    }

    @Override
    protected void beforeConnectionForContract(Runnable action) {
        device.beforeConnection = action;
    }

    @Override
    protected void afterWriteForContract(Runnable action) {
        device.afterWrite = action;
    }

    @Override
    protected int connectionChecksForContract() {
        return device.connectionChecks + device.resetChecks;
    }

    @Override
    protected int commandsForContract() {
        return device.controls + device.positions;
    }

    @Test
    void gatedCommandsAndExplicitStopsReplaceOutputWithoutConfirmingPendingSettings() {
        update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        settle();
        assertTrue(cache.control(new DutyCycleOut(0.4)).isOK());
        var pending = update(2, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        var before = cache.status();
        int neutrals = device.neutrals;
        assertFalse(cache.control(new VelocityVoltage(0)).isOK());
        assertEquals(neutrals + 1, device.neutrals);
        assertEquals(1, device.controls);
        assertTrue(cache.stop());
        assertEquals(neutrals + 2, device.neutrals);
        assertEquals(before, cache.status());
        assertTrue(pending.poll().isEmpty());
        assertFalse(cache.ready());
        device.connected = false;
        device.neutralFails = true;
        assertFalse(cache.stop());
        assertEquals(neutrals + 3, device.neutrals, "Even an offline stop must attempt native neutral");
        assertFalse(cache.ready());
        assertTrue(pending.poll().isEmpty());
    }

    @Test
    void loopGateOverridesReadyBackendAndStopCallsRemainTrackedThroughClosure() {
        update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        settle();
        int neutrals = device.neutrals;
        assertFalse(cache.control(new DutyCycleOut(0.4), false).isOK());
        assertEquals(neutrals + 1, device.neutrals);
        assertEquals(0, device.controls);
        device.afterNeutral = () -> {
            assertFalse(Thread.holdsLock(cache));
            cache.close();
            assertFalse(cache.closedAndCallersStopped());
        };
        assertTrue(cache.stop());
        assertTrue(cache.closedAndCallersStopped());
        assertFalse(cache.stop());
        assertEquals(neutrals + 2, device.neutrals);
    }

    static Stream<Integer> slots() {
        return Stream.of(0, 1, 2);
    }

    @ParameterizedTest
    @MethodSource("slots")
    void confirmsPidSlotsAndSkipsEqualUpdates(int slot) {
        var desired = MotorConfigurationUpdate.builder().withPid(slot, new XCANMotorControllerPIDProperties(1, 0, 0)).build();
        update(desired, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        settle();
        assertTrue(cache.ready());
        assertEquals(1, switch (slot) {
            case 0 -> device.configuration.Slot0.kP;
            case 1 -> device.configuration.Slot1.kP;
            default -> device.configuration.Slot2.kP;
        });
        int writes = device.writes;
        var same = update(desired, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        settle();
        assertEquals(writes, device.writes);
        assertTrue(same.poll().orElseThrow().isApplied());
    }

    @Test
    void missingDeviceRetainsChangesAndRequiresConfirmationBeforeReadiness() {
        device.connected = false;
        var first = update(1, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        assertEquals(TalonFxConfigurationCache.RETRY_NANOS, cache.step());
        assertFalse(cache.ready());
        var latest = update(2, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        assertEquals(ConfigurationApplyOutcome.SUPERSEDED, first.poll().orElseThrow().outcome());
        assertEquals(0, device.writes);
        device.connected = true;
        settle();
        assertTrue(latest.poll().orElseThrow().isApplied());
        assertEquals(2, device.configuration.Slot0.kP);
        assertTrue(cache.ready());
    }

    @Test
    void lostReplyRetriesUntilSdkSuccessAndUnrequestedSettingsUseSdkDefaults() {
        device.configuration.Feedback.SensorToMechanismRatio = 4;
        device.configuration.TorqueCurrent.PeakForwardTorqueCurrent = 42;
        device.configuration.Slot0.kA = 7;
        device.loseWriteReply = true;
        var pending = update(feedbackUpdate(12), ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        cache.step();
        assertEquals(TalonFxConfigurationCache.RETRY_NANOS, cache.step());
        assertEquals(1, device.writes);
        assertTrue(pending.poll().isEmpty());
        assertFalse(cache.ready());
        device.loseWriteReply = false;
        settle();
        assertEquals(2, device.writes);
        assertTrue(pending.poll().orElseThrow().isApplied());
        var defaults = new TalonFXConfiguration();
        assertEquals(defaults.Feedback.SensorToMechanismRatio, device.configuration.Feedback.SensorToMechanismRatio);
        assertEquals(defaults.TorqueCurrent.PeakForwardTorqueCurrent, device.configuration.TorqueCurrent.PeakForwardTorqueCurrent);
        assertEquals(defaults.Slot0.kA, device.configuration.Slot0.kA);
        assertEquals(12, device.configuration.Feedback.FeedbackRemoteSensorID);
    }

    @Test
    void disablingCurrentLimitRetainsPreviouslyOwnedLimitForRecovery() {
        var output = new TalonFxMotorControllerOutputConfig().withStatorCurrentLimit(org.wpilib.units.Units.Amps.of(33));
        update(MotorConfigurationUpdate.builder().withOutputConfig(output).build(), ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        settle();
        output.withStatorCurrentLimit(null);
        update(MotorConfigurationUpdate.builder().withOutputConfig(output).build(), ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        settle();
        device.configuration.CurrentLimits.StatorCurrentLimit = 1;
        cache.invalidate();
        settle();
        assertFalse(device.configuration.CurrentLimits.StatorCurrentLimitEnable);
        assertEquals(33, device.configuration.CurrentLimits.StatorCurrentLimit);
    }

    @Test
    void retainedMusicSettingSurvivesOtherUpdatesAndReset() {
        cache.update(TalonFxDesiredUpdate.music(true), null, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        settle();
        update(2, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        settle();
        device.configuration = new TalonFXConfiguration();
        device.reset = true;
        cache.step();
        settle();
        assertTrue(device.configuration.Audio.AllowMusicDurDisable);
        assertEquals(2, device.configuration.Slot0.kP);
    }

    @Test
    void sdkSuccessConfirmsStartupLiveAndDisablingWritesWithoutReads() {
        var startup = update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        settle();
        assertTrue(startup.poll().orElseThrow().isApplied());
        assertEquals(1, device.writes);
        var live = update(2, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        for (int i = 0; i < 20 && live.poll().isEmpty(); i++) {
            cache.step();
        }
        assertTrue(live.poll().orElseThrow().isApplied());
        assertEquals(2, device.writes);
        device.loseWriteReply = true;
        var uncertain = update(3, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        for (int i = 0; i < 20 && uncertain.poll().isEmpty(); i++) {
            cache.step();
        }
        assertTrue(uncertain.poll().isEmpty());
        assertTrue(cache.ready());
        device.loseWriteReply = false;
        settle();
        assertTrue(uncertain.poll().orElseThrow().isApplied());
        var disabling = update(4, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        assertFalse(cache.ready());
        for (int i = 0; i < 20 && disabling.poll().isEmpty(); i++) {
            cache.step();
        }
        assertTrue(disabling.poll().orElseThrow().isApplied());
        assertEquals(4, device.configuration.Slot0.kP);
    }

    @Test
    void failedWriteNeverFabricatesConfirmation() {
        var handle = update(2, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        device.writeFails = true;
        cache.step();
        assertEquals(TalonFxConfigurationCache.RETRY_NANOS, cache.step());
        assertEquals(1, device.writes);
        for (int i = 0; i < 10; i++) {
            cache.step();
        }
        assertTrue(handle.poll().isEmpty());
        assertFalse(cache.ready());
        assertTrue(device.writes > 1);
        device.writeFails = false;
        settle();
        assertTrue(handle.poll().orElseThrow().isApplied());
    }

    @Test
    void liveUpdatesStayReadyButDisablingBarrierCannotBeBypassedOrTimedOutOpen() {
        update(1, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        settle();
        update(2, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        assertTrue(cache.ready());
        var disabled = update(3, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        assertFalse(cache.ready());
        cache.request(ConfigurationApplyPolicy.CONTINUE_CONTROL);
        assertEquals(ConfigurationApplyOutcome.TIMED_OUT, disabled.await(Duration.ZERO).outcome());
        assertFalse(cache.ready());
        int neutralBefore = device.neutrals;
        settle();
        assertTrue(device.neutrals > neutralBefore);
        assertTrue(cache.ready());
        assertEquals(3, device.configuration.Slot0.kP);
    }

    @Test
    void staleWriteCannotConfirmNewRevisionOrRecoveryGeneration() {
        var once = new AtomicBoolean();
        update(1, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        device.afterWrite = () -> {
            if (once.compareAndSet(false, true)) {
                update(2, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
            }
        };
        cache.step();
        cache.step();
        assertFalse(cache.synchronizedConfiguration());
        device.afterWrite = () -> {
        };
        device.afterWrite = cache::invalidate;
        cache.step();
        cache.step();
        assertFalse(cache.ready());
        device.afterWrite = () -> {
        };
        settle();
        assertEquals(2, device.configuration.Slot0.kP);
        assertTrue(cache.ready());
    }

    @Test
    void resetRestoresLatestSettingsAndFrequencyWithoutMotionReplay() {
        cache.update(new TalonFxDesiredUpdate(pidUpdate(3)), 50.0, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        settle();
        assertEquals(50, device.frequency);
        device.configuration = new TalonFXConfiguration();
        device.reset = true;
        device.frequency = 0;
        cache.step();
        assertFalse(cache.ready());
        settle();
        assertTrue(cache.ready());
        assertEquals(3, device.configuration.Slot0.kP);
        assertEquals(50, device.frequency);
        assertTrue(device.neutrals >= 2);
    }

    @Test
    void neutralFailureBlocksAllWritesAndShutdownCancelsObservers() {
        var handle = update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        device.neutralFails = true;
        assertEquals(TalonFxConfigurationCache.RETRY_NANOS, cache.step());
        assertEquals(0, device.writes);
        cache.close();
        assertEquals(ConfigurationApplyOutcome.CANCELLED, handle.poll().orElseThrow().outcome());
        assertFalse(cache.ready());
        assertEquals(-1, cache.step());
    }

    @Test
    void allMotionModesAndOneShotResetsRequireFreshCallsAfterRecovery() {
        ControlRequest[] commands = { new DutyCycleOut(0.1), new PositionVoltage(1), new VelocityVoltage(1), new MotionMagicVoltage(1) };
        for (ControlRequest command : commands) {
            assertFalse(cache.control(command).isOK());
        }
        assertFalse(cache.position(Rotations.of(4)).isOK());
        update(1, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        settle();
        assertEquals(0, device.controls);
        assertEquals(0, device.positions);
        assertTrue(cache.control(commands[0]).isOK());
        device.reset = true;
        assertFalse(cache.control(commands[1]).isOK());
        settle();
        assertEquals(1, device.controls);
        assertTrue(cache.control(commands[2]).isOK());
        assertTrue(cache.position(Rotations.of(2)).isOK());
        assertEquals(2, device.controls);
        assertEquals(1, device.positions);
    }

    @Test
    void disablingUnchangedSettingsStartsNewConfirmationAndClosedUpdatesAreCancelled() {
        update(1, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        settle();
        var barrier = update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        assertTrue(barrier.poll().isEmpty());
        assertFalse(cache.ready());
        settle();
        assertTrue(barrier.poll().orElseThrow().isApplied());
        cache.close();
        var afterClose = update(5, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        assertEquals(ConfigurationApplyOutcome.CANCELLED, afterClose.poll().orElseThrow().outcome());
    }

    @Test
    void nativeExceptionKeepsPendingConfigurationGatedAndRetryable() {
        var pending = update(2, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        device.afterWrite = () -> {
            throw new IllegalStateException("Injected transport failure");
        };
        cache.step();
        assertEquals(TalonFxConfigurationCache.RETRY_NANOS, cache.step());
        assertFalse(cache.ready());
        assertTrue(pending.poll().isEmpty());
        device.afterWrite = () -> {
        };
        settle();
        assertTrue(pending.poll().orElseThrow().isApplied());
    }

    @Test
    void olderNeutralCompletionCannotClearNewerDisablingBarrier() {
        update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        var once = new AtomicBoolean();
        device.afterNeutral = () -> {
            if (once.compareAndSet(false, true)) {
                update(2, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
            }
        };
        cache.step();
        assertFalse(cache.ready());
        assertEquals(0, device.writes);
        cache.step();
        assertEquals(2, device.neutrals);
        settle();
        assertEquals(2, device.configuration.Slot0.kP);
    }

    @Test
    void serviceAdvancesConfigurationWithoutPeriodicAndShutdownCancelsOfflineWaiters() {
        try (var service = new AsyncCANRequestService()) {
            var asynchronous = new TalonFxConfigurationCache(device, AsyncCANRequestService::isWorkerThread, service::isStarted);
            var registration = service.registerMaintenance(CANBusId.Canivore, asynchronous, "configuration",
                    asynchronous::step, asynchronous::close);
            assertTrue(registration.isAccepted());
            asynchronous.setWake(registration::wake);
            var pending = asynchronous.update(new TalonFxDesiredUpdate(pidUpdate(2)), null, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
            service.start();
            assertTrue(pending.await(Duration.ofSeconds(5)).isApplied());
            assertTrue(asynchronous.ready());
            device.connected = false;
            assertTrue(service.submit(CANBusId.Canivore, asynchronous, "offline-observation", () -> {
                asynchronous.observeUnavailable();
                return true;
            }).await(Duration.ofSeconds(5)).isSuccess());
            asynchronous.invalidate();
            var offline = asynchronous.request(ConfigurationApplyPolicy.CONTINUE_CONTROL);
            service.close();
            assertEquals(ConfigurationApplyOutcome.CANCELLED, offline.poll().orElseThrow().outcome());
            assertFalse(asynchronous.ready());
            assertFalse(asynchronous.control(new DutyCycleOut(0.5)).isOK());
        }
    }

    @Test
    void steadyStateAndFailedWriteRetriesDoNotAllocateLibraryObjects() {
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        org.junit.jupiter.api.Assumptions.assumeTrue(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);
        update(1, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        settle();
        assertNoRecurringAllocation(bean);
        cache.invalidate();
        device.writeFails = true;
        assertNoRecurringAllocation(bean);
        device.connected = false;
        cache.step();
        assertNoRecurringAllocation(bean);
    }

    private void assertNoRecurringAllocation(com.sun.management.ThreadMXBean bean) {
        var inputs = new CANConfigurationInputs();
        for (int i = 0; i < 50_000; i++) {
            cache.step();
            cache.captureInputs(inputs);
        }
        long id = Thread.currentThread().threadId();
        long before = bean.getThreadAllocatedBytes(id);
        for (int i = 0; i < 50_000; i++) {
            cache.step();
            cache.captureInputs(inputs);
        }
        long allocated = bean.getThreadAllocatedBytes(id) - before;
        assertTrue(allocated <= 1024, "Recurring allocation across 50,000 worker turns: " + allocated);
    }

    private xbot.common.controls.configuration.ConfigurationApplyHandle update(double value,
            ConfigurationApplyPolicy policy) {
        return update(pidUpdate(value), policy);
    }

    private xbot.common.controls.configuration.ConfigurationApplyHandle update(MotorConfigurationUpdate update,
            ConfigurationApplyPolicy policy) {
        return cache.update(new TalonFxDesiredUpdate(update), null, policy);
    }

    private MotorConfigurationUpdate pidUpdate(double value) {
        return MotorConfigurationUpdate.builder().withPid(0, new XCANMotorControllerPIDProperties(value, 0, 0)).build();
    }

    private MotorConfigurationUpdate feedbackUpdate(int id) {
        var output = new TalonFxMotorControllerOutputConfig();
        output.feedbackCanCoderDeviceId = id;
        return MotorConfigurationUpdate.builder().withOutputConfig(output).build();
    }

    private void settle() {
        for (int i = 0; i < 100 && !cache.synchronizedConfiguration(); i++) {
            cache.step();
        }
        assertTrue(cache.synchronizedConfiguration(), cache.status().toString());
    }

    private static class FakeDevice implements TalonFxConfigurationCache.Transport {
        TalonFXConfiguration configuration = new TalonFXConfiguration();
        volatile boolean connected = true;
        volatile boolean reset;
        boolean writeFails;
        boolean loseWriteReply;
        boolean neutralFails;
        int writes;
        int neutrals;
        int controls;
        int positions;
        int connectionChecks;
        int resetChecks;
        double frequency;
        Runnable afterWrite = () -> {
        };
        Runnable afterNeutral = () -> {
        };
        Runnable duringCaller = () -> {
        };
        Runnable beforeConnection = () -> {
        };

        @Override
        public StatusCode write(TalonFXConfiguration source) {
            writes++;
            if (!writeFails) {
                configuration = source.clone();
            }
            afterWrite.run();
            return writeFails || loseWriteReply ? StatusCode.RxTimeout : StatusCode.OK;
        }

        @Override
        public StatusCode neutral() {
            neutrals++;
            afterNeutral.run();
            return neutralFails ? StatusCode.RxTimeout : StatusCode.OK;
        }

        @Override
        public StatusCode setFrequency(double hertz) {
            frequency = hertz;
            return StatusCode.OK;
        }

        @Override
        public boolean connected() {
            beforeConnection.run();
            connectionChecks++;
            return connected;
        }

        @Override
        public boolean resetOccurred() {
            resetChecks++;
            boolean result = reset;
            reset = false;
            return result;
        }

        @Override
        public StatusCode control(ControlRequest request) {
            controls++;
            duringCaller.run();
            return StatusCode.OK;
        }

        @Override
        public StatusCode position(Angle position) {
            positions++;
            duringCaller.run();
            return StatusCode.OK;
        }
    }
}
