package xbot.common.controls.actuators.wpi_adapters;

import java.time.Duration;

import com.revrobotics.spark.SparkBase;
import com.revrobotics.spark.config.SparkMaxConfig;
import org.junit.jupiter.api.Test;

import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.actuators.XCANMotorControllerPIDProperties;
import xbot.common.controls.configuration.CANConfigurationInputs;
import xbot.common.controls.configuration.ConfigurationApplyHandle;
import xbot.common.controls.configuration.ConfigurationApplyOutcome;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SparkMaxConfigurationCacheTest extends MotorConfigurationContractTest {
    private final FakeDevice device = new FakeDevice();
    private final SparkMaxConfigurationCache cache = new SparkMaxConfigurationCache(device, new Object(), () -> false, () -> true, () -> 250_000_000L);
    private final CANConfigurationInputs inputs = new CANConfigurationInputs();

    @Override
    protected SparkMaxConfigurationCache configurationForContract() {
        return cache;
    }

    @Override
    protected ConfigurationApplyHandle updateForContract(double value, ConfigurationApplyPolicy policy) {
        return update(value, policy);
    }

    @Override
    protected void settleForContract() {
        settle();
    }

    @Override
    protected boolean sendForContract(boolean position) {
        return position ? cache.position(1) : control();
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
        assertTrue(control());
        var pending = update(2, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        cache.captureInputs(inputs);
        long revision = inputs.desiredRevision;
        int neutrals = device.neutrals;
        assertFalse(cache.control(SparkBase.ControlType.kVelocity, 0, 0, 0));
        assertEquals(neutrals + 1, device.neutrals);
        assertEquals(1, device.controls);
        assertTrue(cache.stop());
        assertEquals(neutrals + 2, device.neutrals);
        assertFalse(ready());
        assertEquals(revision, inputs.desiredRevision);
        assertTrue(pending.poll().isEmpty());
        device.online = false;
        device.neutralFails = true;
        assertFalse(cache.stop());
        assertEquals(neutrals + 3, device.neutrals, "Even an offline stop must attempt native neutral");
        assertFalse(ready());
        assertTrue(pending.poll().isEmpty());
    }

    @Test
    void loopGateOverridesReadyBackendAndStopCallsRemainTrackedThroughClosure() {
        update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        settle();
        int neutrals = device.neutrals;
        assertFalse(cache.control(SparkBase.ControlType.kDutyCycle, 0.4, 0, 0, false));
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

    @Test
    void unavailableDeviceCoalescesUpdatesAndRequiresSdkSuccess() {
        device.online = false;
        var first = update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        assertEquals(250_000_000L, cache.step());
        var latest = update(2, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        assertEquals(ConfigurationApplyOutcome.SUPERSEDED, first.poll().orElseThrow().outcome());
        assertFalse(control());
        assertEquals(0, device.writes);
        device.online = true;
        settle();
        assertTrue(latest.poll().orElseThrow().isApplied());
        assertConfiguration(pidUpdate(2));
        assertEquals(1, device.writes);
        assertEquals(0, device.controls);
        assertTrue(control());
    }

    @Test
    void lostReplyRetriesUntilSdkSuccessEvenIfFirstWriteApplied() {
        device.loseWriteReply = true;
        var pending = update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        cache.step();
        assertEquals(250_000_000L, cache.step());
        assertConfiguration(pidUpdate(1));
        assertTrue(pending.poll().isEmpty());
        assertFalse(ready());
        device.loseWriteReply = false;
        settle();
        assertEquals(2, device.writes);
        assertTrue(pending.poll().orElseThrow().isApplied());
        assertTrue(update(1, ConfigurationApplyPolicy.CONTINUE_CONTROL).poll().orElseThrow().isApplied());
        assertEquals(2, device.writes);
    }

    @Test
    void sdkSuccessIsTrustedEvenIfDeviceDidNotRetainConfiguration() {
        device.discardWrite = true;
        var pending = update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        settle();
        assertTrue(pending.poll().orElseThrow().isApplied());
        assertTrue(ready());
        assertEquals(1, device.writes);
        assertEquals(new SparkMaxConfig().flatten(), device.configuration.flatten());
        settle();
        assertEquals(1, device.writes);
    }

    @Test
    void liveUpdatesRemainReadyButDisablingUpdatesRequireSuccessAndFreshCommands() {
        update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        settle();
        assertTrue(control());
        var live = update(2, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        assertTrue(control());
        settle();
        assertTrue(live.poll().orElseThrow().isApplied());
        var disabling = update(3, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        assertFalse(control());
        assertFalse(cache.position(5));
        assertEquals(ConfigurationApplyOutcome.TIMED_OUT, disabling.await(Duration.ZERO).outcome());
        device.writeFails = true;
        settle();
        assertTrue(disabling.poll().isEmpty());
        device.writeFails = false;
        int controls = device.controls;
        settle();
        assertTrue(disabling.poll().orElseThrow().isApplied());
        assertEquals(controls, device.controls);
        assertEquals(0, device.positions);
        assertTrue(control());
    }

    @Test
    void staleWriteCannotConfirmNewRevision() {
        var first = update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        device.afterWrite = () -> {
            device.afterWrite = () -> {
            };
            update(2, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        };
        cache.step();
        cache.step();
        assertEquals(ConfigurationApplyOutcome.SUPERSEDED, first.poll().orElseThrow().outcome());
        assertFalse(ready());
        settle();
        assertConfiguration(pidUpdate(2));
        assertTrue(ready());
    }

    @Test
    void resetRestoresRetainedSdkPatchWithoutReplayingCommands() {
        var update = MotorConfigurationUpdate.builder().withPid(0, new XCANMotorControllerPIDProperties(1, 0, 0))
                .withPowerRange(-0.3, 0.6).build();
        cache.update(update, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        settle();
        control();
        device.configuration = new SparkMaxConfig();
        device.reset = true;
        assertFalse(control());
        settle();
        assertConfiguration(update);
        assertEquals(1, device.controls);
        assertEquals((double) (float) 0.6, cache.clampPower(1));
        assertEquals((double) (float) -0.3, cache.clampPower(-1));
    }

    @Test
    void neutralFailureExceptionsAndCloseNeverFabricateSuccess() {
        var pending = update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        device.neutralFails = true;
        settle();
        assertEquals(0, device.writes);
        device.neutralFails = false;
        device.writeThrows = true;
        settle();
        assertTrue(pending.poll().isEmpty());
        assertFalse(ready());
        cache.close();
        assertEquals(ConfigurationApplyOutcome.CANCELLED, pending.poll().orElseThrow().outcome());
        assertEquals(-1, cache.step());
        assertFalse(control());
    }

    @Test
    void olderNeutralCompletionCannotClearNewerDisablingBarrier() {
        update(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        device.afterNeutral = () -> {
            device.afterNeutral = () -> {
            };
            update(2, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        };
        cache.step();
        assertFalse(ready());
        cache.step();
        assertEquals(2, device.neutrals);
        settle();
        assertTrue(ready());
    }

    private ConfigurationApplyHandle update(double value, ConfigurationApplyPolicy policy) {
        return cache.update(pidUpdate(value), policy);
    }

    private MotorConfigurationUpdate pidUpdate(double value) {
        return MotorConfigurationUpdate.builder().withPid(0, new XCANMotorControllerPIDProperties(value, 0, 0)).build();
    }

    private void assertConfiguration(MotorConfigurationUpdate update) {
        assertEquals(SparkMaxDesiredUpdate.config(update).flatten(), device.configuration.flatten());
    }

    private boolean control() {
        return cache.control(SparkBase.ControlType.kDutyCycle, 0.4, 0, 0);
    }

    private boolean ready() {
        cache.captureInputs(inputs);
        return inputs.ready;
    }

    private void settle() {
        for (int i = 0; i < 20; i++) {
            cache.step();
        }
    }

    private static final class FakeDevice implements SparkMaxConfigurationCache.Transport {
        SparkMaxConfig configuration = new SparkMaxConfig();
        boolean online = true;
        boolean reset;
        boolean loseWriteReply;
        boolean writeFails;
        boolean neutralFails;
        boolean writeThrows;
        boolean discardWrite;
        int writes;
        int controls;
        int positions;
        int neutrals;
        int connectionChecks;
        int resetChecks;
        Runnable afterWrite = () -> {
        };
        Runnable afterNeutral = () -> {
        };
        Runnable duringCaller = () -> {
        };
        Runnable beforeConnection = () -> {
        };

        @Override
        public boolean connected() {
            beforeConnection.run();
            connectionChecks++;
            return online;
        }

        @Override
        public boolean resetOccurred() {
            resetChecks++;
            boolean result = reset;
            reset = false;
            return result;
        }

        @Override
        public boolean neutral() {
            neutrals++;
            afterNeutral.run();
            return !neutralFails;
        }

        @Override
        public boolean write(SparkMaxConfig config) {
            writes++;
            if (writeThrows) {
                throw new IllegalStateException("Injected transport failure");
            }
            if (!writeFails && !discardWrite) {
                configuration.apply(config);
            }
            afterWrite.run();
            return !writeFails && !loseWriteReply;
        }

        @Override
        public boolean control(SparkBase.ControlType type, double value, int slot, double feedForward) {
            controls++;
            duringCaller.run();
            return true;
        }

        @Override
        public boolean position(double rotations) {
            positions++;
            duringCaller.run();
            return true;
        }
    }
}
