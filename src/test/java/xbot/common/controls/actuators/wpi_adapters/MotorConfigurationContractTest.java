package xbot.common.controls.actuators.wpi_adapters;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import xbot.common.controls.actuators.ManagedMotorConfiguration;
import xbot.common.controls.configuration.CANConfigurationInputs;
import xbot.common.controls.configuration.ConfigurationApplyHandle;
import xbot.common.controls.configuration.ConfigurationApplyOutcome;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;
import xbot.common.injection.BaseCommonLibTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The same lifecycle/recovery contract runs against both vendor caches, without normalizing their I/O algorithms. */
abstract class MotorConfigurationContractTest extends BaseCommonLibTest {
    protected abstract ManagedMotorConfiguration configurationForContract();

    protected abstract ConfigurationApplyHandle updateForContract(double value, ConfigurationApplyPolicy policy);

    protected abstract void settleForContract();

    protected abstract boolean sendForContract(boolean position);

    protected abstract void duringCallerForContract(Runnable action);

    protected abstract void beforeConnectionForContract(Runnable action);

    protected abstract void afterWriteForContract(Runnable action);

    protected abstract int connectionChecksForContract();

    protected abstract int commandsForContract();

    private void initializeReadyMotor() {
        updateForContract(1, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        settleForContract();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void logicalClosureDefersDisposalWithoutWaitingForAnActiveCaller(boolean position) throws Exception {
        initializeReadyMotor();
        var pending = updateForContract(2, ConfigurationApplyPolicy.CONTINUE_CONTROL);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        duringCallerForContract(() -> {
            entered.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError(failure);
            }
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            var caller = executor.submit(() -> sendForContract(position));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTimeout(Duration.ofSeconds(1), configurationForContract()::close);
                assertFalse(configurationForContract().closedAndCallersStopped());
                assertEquals(ConfigurationApplyOutcome.CANCELLED, pending.poll().orElseThrow().outcome());
            } finally {
                release.countDown();
            }
            assertTrue(caller.get(5, TimeUnit.SECONDS));
            assertTrue(configurationForContract().closedAndCallersStopped());
        } finally {
            release.countDown();
        }
    }

    @ParameterizedTest
    @CsvSource({ "false, false", "true, false", "false, true" })
    void callerAndConnectionFailuresReleaseTheDisposalGuard(boolean position, boolean connectionFailure) {
        initializeReadyMotor();
        var failure = new IllegalStateException("Injected caller failure");
        Runnable fail = () -> {
            throw failure;
        };
        if (connectionFailure) {
            beforeConnectionForContract(fail);
        } else {
            duringCallerForContract(fail);
        }
        assertSame(failure, assertThrows(IllegalStateException.class, () -> sendForContract(position)));
        configurationForContract().close();
        assertTrue(configurationForContract().closedAndCallersStopped());
    }

    @Test
    void callerCommandsAfterClosureNeverAccessTheTransport() {
        initializeReadyMotor();
        configurationForContract().close();
        int connectionChecks = connectionChecksForContract();
        int commands = commandsForContract();
        assertFalse(sendForContract(false));
        assertFalse(sendForContract(true));
        assertEquals(connectionChecks, connectionChecksForContract());
        assertEquals(commands, commandsForContract());
    }

    @Test
    void supersededDisablingUpdatesRecoverWithoutReplayingCommands() {
        initializeReadyMotor();
        var first = updateForContract(2, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        var latest = updateForContract(3, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        var superseded = first.poll().orElseThrow();
        assertEquals(ConfigurationApplyOutcome.SUPERSEDED, superseded.outcome());
        configurationForContract().invalidate();
        assertEquals(ConfigurationApplyOutcome.SUPERSEDED, latest.poll().orElseThrow().outcome());
        settleForContract();
        var inputs = new CANConfigurationInputs();
        configurationForContract().captureInputs(inputs);
        assertTrue(inputs.ready);
        assertTrue(inputs.synchronizedConfiguration);
        assertTrue(inputs.desiredRevision > latest.requestedRevision());
        assertEquals(inputs.desiredRevision, inputs.confirmedRevision);
        assertSame(superseded, first.poll().orElseThrow());
        assertEquals(0, commandsForContract());
        assertTrue(sendForContract(false));
        assertEquals(1, commandsForContract());
    }

    @Test
    void staleWriteCannotConfirmANewerRecoveryGeneration() {
        initializeReadyMotor();
        var pending = updateForContract(2, ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
        var wrote = new AtomicBoolean();
        afterWriteForContract(() -> {
            if (wrote.compareAndSet(false, true)) {
                configurationForContract().invalidate();
            }
        });
        for (int turn = 0; turn < 100 && !wrote.get(); turn++) {
            configurationForContract().step();
        }
        assertTrue(wrote.get());
        var inputs = new CANConfigurationInputs();
        configurationForContract().captureInputs(inputs);
        assertFalse(inputs.ready);
        assertTrue(inputs.connectionGeneration > 0);
        assertTrue(inputs.confirmedRevision < inputs.desiredRevision);
        assertEquals(ConfigurationApplyOutcome.SUPERSEDED, pending.poll().orElseThrow().outcome());
        settleForContract();
        configurationForContract().captureInputs(inputs);
        assertTrue(inputs.ready);
        assertEquals(inputs.desiredRevision, inputs.confirmedRevision);
        assertEquals(0, commandsForContract());
    }
}
