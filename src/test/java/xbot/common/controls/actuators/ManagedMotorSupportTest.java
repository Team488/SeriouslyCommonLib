package xbot.common.controls.actuators;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import xbot.common.controls.configuration.AsyncCANRequestService;
import xbot.common.controls.configuration.CANConfigurationInputs;
import xbot.common.controls.configuration.ConfigurationApplyHandle;
import xbot.common.controls.configuration.ConfigurationApplyOutcome;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;
import xbot.common.controls.configuration.ConfigurationRevisionTracker;
import xbot.common.injection.BaseCommonLibTest;
import xbot.common.injection.electrical_contract.CANBusId;
import xbot.common.logging.assertion.LoudRobotAssertionHandler;
import xbot.common.logging.assertion.RobotAssertionException;
import xbot.common.logging.assertion.RobotAssertionManager;
import xbot.common.logging.assertion.SilentRobotAssertionHandler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagedMotorSupportTest extends BaseCommonLibTest {
    enum GateReason {
        REQUEST, INVALIDATE, DISABLE, INPUT
    }

    @ParameterizedTest
    @EnumSource(GateReason.class)
    void closingGateImmediatelyReplacesActiveOutputWithoutConfirmingSettings(GateReason reason) {
        try (var service = new AsyncCANRequestService(); var support = new ManagedMotorSupport(service, true)) {
            var backend = new Backend();
            service.start();
            support.registerMaintenance("StopMotor", new CANBusId("can_s0"), this, "StopMotor", backend, () -> {
            });
            support.requestApply(ConfigurationApplyPolicy.CONTINUE_CONTROL);
            backend.confirm();
            service.refreshDataFrame();
            assertTrue(support.ready());
            backend.power = 0.7;
            int stops = backend.stops;
            switch (reason) {
                case REQUEST -> assertTrue(support.requestApply(ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED).poll().isEmpty());
                case INVALIDATE -> support.invalidateConfiguration();
                case DISABLE -> support.disableControl();
                case INPUT -> {
                    backend.invalidate();
                    service.refreshDataFrame();
                }
                default -> throw new AssertionError("Unexpected gate reason: " + reason);
            }
            assertEquals(0, backend.power);
            assertEquals(stops + 1, backend.stops);
            assertFalse(support.ready());
            assertFalse(support.synchronizedConfiguration());
        }
    }

    @Test
    void replayClosesGateWithoutSendingNativeStopRequests() {
        try (var service = new AsyncCANRequestService(8, Duration.ofSeconds(1), new xbot.common.controls.configuration.WorkerSchedulingPolicy(), true);
                var support = new ManagedMotorSupport(service, true)) {
            var backend = new Backend();
            service.start();
            support.registerMaintenance("ReplayStopMotor", new CANBusId("can_s0"), this, "ReplayStopMotor", backend, () -> {
            });
            support.requestApply(ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
            support.disableControl();
            support.invalidateConfiguration();
            assertEquals(0, backend.stops);
            assertFalse(support.ready());
        }
    }

    @Test
    void startupPolicyUsesPublishedReadinessAndRejectedRequestsPreserveIt() {
        RobotAssertionManager.configure(new SilentRobotAssertionHandler());
        try (var service = new AsyncCANRequestService(); var support = new ManagedMotorSupport(service, true)) {
            var backend = new Backend();
            service.start();
            support.registerMaintenance("PolicyMotor", new CANBusId("can_s0"), this, "PolicyMotor", backend, () -> {
            });
            var initial = support.requestApply(ConfigurationApplyPolicy.CONTINUE_CONTROL);
            assertEquals(ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED, backend.lastPolicy);
            assertFalse(support.ready());
            backend.confirm();
            assertFalse(support.ready(), "Raw confirmation must not publish readiness");
            service.refreshDataFrame();
            assertTrue(initial.poll().orElseThrow().isApplied());
            assertTrue(support.ready());
            support.requestApply(ConfigurationApplyPolicy.CONTINUE_CONTROL);
            assertEquals(ConfigurationApplyPolicy.CONTINUE_CONTROL, backend.lastPolicy);
            var rejection = support.reject("Rejected update", ConfigurationApplyOutcome.INVALID_REQUEST);
            assertTrue(support.ready());
            service.refreshDataFrame();
            assertEquals(ConfigurationApplyOutcome.INVALID_REQUEST, rejection.poll().orElseThrow().outcome());
            assertTrue(support.ready());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void activeCallerDefersDisposalAndExplicitRetryDisposesOnlyOnce(boolean loud) {
        RobotAssertionManager.configure(loud ? new LoudRobotAssertionHandler() : new SilentRobotAssertionHandler());
        try (var service = new AsyncCANRequestService(); var support = new ManagedMotorSupport(service, true)) {
            var backend = new Backend();
            backend.callersStopped = false;
            var disposals = new AtomicInteger();
            service.start();
            support.registerMaintenance("CallerMotor", new CANBusId("can_s0"), this, "CallerMotor", backend, disposals::incrementAndGet);
            if (loud) {
                assertThrows(RobotAssertionException.class, support::close);
            } else {
                assertTimeout(Duration.ofSeconds(1), support::close);
            }
            assertTrue(backend.closed);
            assertEquals(0, disposals.get());
            backend.callersStopped = true;
            support.close();
            support.close();
            assertEquals(1, disposals.get());
        }
    }

    @Test
    void runningMaintenanceDefersDisposalWithoutBlockingItsClosureCallback() throws Exception {
        RobotAssertionManager.configure(new SilentRobotAssertionHandler());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var service = new AsyncCANRequestService();
                var support = new ManagedMotorSupport(service, true, Duration.ofMillis(20))) {
            var backend = new Backend();
            backend.operation = () -> {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
                return 250_000_000L;
            };
            var disposals = new AtomicInteger();
            service.start();
            support.registerMaintenance("WorkerMotor", new CANBusId("can_s0"), this, "WorkerMotor", backend, disposals::incrementAndGet);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTimeout(Duration.ofSeconds(1), support::close);
                assertTrue(backend.closed);
                assertEquals(0, disposals.get());
            } finally {
                release.countDown();
            }
            // A same-lane task establishes that the previous maintenance operation and its callback have finished.
            assertEquals(7, service.submit(new CANBusId("can_s0"), this, "after-close", () -> 7).await(Duration.ofSeconds(5)).value());
            support.close();
            assertEquals(1, disposals.get());
        } finally {
            release.countDown();
        }
    }

    @Test
    void registrationRejectionClosesStateAndStillAllowsExplicitNativeCleanup() {
        RobotAssertionManager.configure(new SilentRobotAssertionHandler());
        try (var service = new AsyncCANRequestService(); var support = new ManagedMotorSupport(service, true)) {
            var backend = new Backend();
            var disposals = new AtomicInteger();
            service.close();
            support.registerMaintenance("RejectedMotor", new CANBusId("can_s0"), this, "RejectedMotor", backend, disposals::incrementAndGet);
            assertTrue(backend.closed);
            assertFalse(support.ready());
            assertEquals(0, disposals.get());
            support.close();
            assertEquals(1, disposals.get());
        }
    }

    @Test
    void duplicateRegistrationPreservesTheOriginalBackendAndDisposalOwner() {
        RobotAssertionManager.configure(new SilentRobotAssertionHandler());
        try (var service = new AsyncCANRequestService(); var support = new ManagedMotorSupport(service, true)) {
            var original = new Backend();
            var replacement = new Backend();
            var originalDisposals = new AtomicInteger();
            var replacementDisposals = new AtomicInteger();
            service.start();
            support.registerMaintenance("OriginalMotor", new CANBusId("can_s0"), this, "OriginalMotor", original, originalDisposals::incrementAndGet);
            support.registerMaintenance("ReplacementMotor", new CANBusId("can_s1"), this, "ReplacementMotor", replacement,
                    replacementDisposals::incrementAndGet);
            support.close();
            assertTrue(original.closed);
            assertFalse(replacement.closed);
            assertEquals(1, originalDisposals.get());
            assertEquals(0, replacementDisposals.get());
            assertEquals(1, service.getMetrics().workerThreadCount());
        }
    }

    private static final class Backend implements ManagedMotorConfiguration {
        private final ConfigurationRevisionTracker revisions = new ConfigurationRevisionTracker(() -> false, () -> true);
        private boolean ready;
        private volatile boolean closed;
        private boolean callersStopped = true;
        private ConfigurationApplyPolicy lastPolicy;
        private LongSupplier operation = () -> 250_000_000L;
        private double power;
        private int stops;

        @Override
        public boolean stop() {
            stops++;
            power = 0;
            return !closed;
        }

        @Override
        public ConfigurationApplyHandle request(ConfigurationApplyPolicy policy) {
            lastPolicy = policy;
            if (policy == ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED) {
                invalidate();
            }
            return revisions.observe();
        }

        @Override
        public void invalidate() {
            ready = false;
            revisions.invalidate();
        }

        void confirm() {
            revisions.confirm(revisions.revision());
            ready = true;
        }

        @Override
        public void captureInputs(CANConfigurationInputs inputs) {
            inputs.supported = true;
            inputs.healthy = !closed;
            inputs.ready = ready && !closed;
            inputs.synchronizedConfiguration = ready && !closed;
            inputs.desiredRevision = revisions.revision();
            inputs.confirmedRevision = revisions.confirmedRevision();
        }

        @Override
        public long step() {
            return closed ? -1 : operation.getAsLong();
        }

        @Override
        public void setWake(Runnable wake) {
        }

        @Override
        public boolean closedAndCallersStopped() {
            return closed && callersStopped;
        }

        @Override
        public void close() {
            closed = true;
            ready = false;
            revisions.close();
        }
    }
}
