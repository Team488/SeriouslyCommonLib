package xbot.common.controls.configuration;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.littletonrobotics.junction.LogTable;

import xbot.common.advantage.AKitLogger;
import xbot.common.concurrent.BackgroundServiceRegistry;
import xbot.common.injection.electrical_contract.CANBusId;
import xbot.common.logging.assertion.LoudRobotAssertionHandler;
import xbot.common.logging.assertion.RobotAssertionManager;
import xbot.common.logging.assertion.SilentRobotAssertionHandler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class AsyncCANRequestServiceTest {
    private static final CANBusId BUS = new CANBusId("can_s0");
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void rejectedRegistryRegistrationCannotAcceptOrStartWork() {
        RobotAssertionManager.configure(new SilentRobotAssertionHandler());
        var registry = new BackgroundServiceRegistry();
        registry.close();
        try (var service = new AsyncCANRequestService(new WorkerSchedulingPolicy(), registry)) {
            assertEquals(CANRequestOutcome.REJECTED,
                    service.submit(BUS, this, "unowned", () -> fail("Unowned service must not execute requests"))
                            .await(Duration.ZERO).outcome());
            assertFalse(service.registerMaintenance(BUS, this, "unowned",
                    () -> fail("Unowned service must not execute maintenance")).isAccepted());
            service.start();
            assertFalse(service.isStarted());
            assertEquals(0, service.getMetrics().workerThreadCount());
        }
    }

    @Test
    void collectorFailuresGateOnlyTheFailedDeviceAndDiscardPartialFrames() {
        var diagnostic = new AtomicReference<RuntimeException>();
        RobotAssertionManager.configure(new SilentRobotAssertionHandler() {
            @Override
            protected void handlePlatformException(RuntimeException exception) {
                diagnostic.set(exception);
            }
        });
        try (var service = new AsyncCANRequestService()) {
            var failed = new ConfigurationLoopState(service::isReplay, service::isStarted);
            var other = new ConfigurationLoopState(service::isReplay, service::isStarted);
            var tracker = new ConfigurationRevisionTracker(() -> false, service::isStarted);
            tracker.confirm(0);
            var failCapture = new AtomicBoolean();
            service.registerConfiguration("Failed", failed, inputs -> {
                inputs.supported = true;
                inputs.healthy = true;
                inputs.ready = true;
                inputs.synchronizedConfiguration = true;
                inputs.desiredRevision = 2;
                inputs.confirmedRevision = 2;
                inputs.connectionGeneration = 4;
                if (failCapture.get()) {
                    inputs.desiredRevision = 99;
                    inputs.confirmedRevision = 99;
                    inputs.connectionGeneration = 99;
                    inputs.requestIds = new long[] { 99 };
                    throw new IllegalStateException("Collector failed");
                }
            });
            service.registerConfiguration("Other", other, inputs -> {
                inputs.ready = true;
                inputs.synchronizedConfiguration = true;
                inputs.desiredRevision = tracker.revision();
                inputs.confirmedRevision = tracker.confirmedRevision();
            });
            service.start();
            assertTrue(service.refreshDataFrame((key, inputs) -> {
            }));
            assertTrue(failed.ready());
            tracker.changed();
            final var pending = other.observe(tracker.observe(), true, true);
            tracker.confirm(1);
            failCapture.set(true);
            var failureFrame = new LogTable(0);
            assertTrue(service.refreshDataFrame((key, inputs) -> {
                if (key.endsWith("/Failed")) {
                    inputs.toLog(failureFrame);
                }
            }));
            assertFalse(failed.ready());
            assertFalse(failed.synchronizedConfiguration());
            assertFalse(failed.inputs().healthy);
            assertEquals(2, failed.status().desiredRevision());
            assertEquals(2, failed.status().confirmedRevision());
            assertEquals(4, failed.status().connectionGeneration());
            assertEquals(0, failed.inputs().requestIds.length);
            assertFalse(failureFrame.get("ReadyForControl", true));
            assertNotNull(diagnostic.get());
            assertTrue(other.ready());
            assertTrue(pending.poll().orElseThrow().isApplied());
            failCapture.set(false);
            assertTrue(service.refreshDataFrame((key, inputs) -> {
            }));
            assertTrue(failed.ready());

            RobotAssertionManager.configure(new LoudRobotAssertionHandler());
            failCapture.set(true);
            var reported = assertThrows(RuntimeException.class, () -> service.refreshDataFrame((key, inputs) -> {
            }));
            assertEquals("Collector failed", reported.getCause().getMessage());
            assertFalse(failed.ready(), "Gate before reporting through the controlled-test policy");
        } finally {
            RobotAssertionManager.configure(new SilentRobotAssertionHandler());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "null-key", "null-collector", "duplicate-key", "duplicate-state" })
    void rejectedRegistrationsPreserveAlreadyOwnedState(String rejection) {
        RobotAssertionManager.configure(new SilentRobotAssertionHandler());
        try (var service = new AsyncCANRequestService()) {
            var state = new ConfigurationLoopState(service::isReplay, service::isStarted);
            state.inputs().ready = true;
            state.inputs().synchronizedConfiguration = true;
            state.inputs().confirmedRevision = 0;
            var captures = new AtomicInteger();
            assertTrue(service.registerConfiguration("Drive", state, inputs -> captures.incrementAndGet()));
            assertTrue(service.refreshDataFrame((key, inputs) -> {
            }));
            boolean accepted = switch (rejection) {
                case "null-key" -> service.registerConfiguration(null, state, inputs -> {
                });
                case "null-collector" -> service.registerConfiguration("Other", state, null);
                case "duplicate-key" -> service.registerConfiguration("Drive", state, inputs -> {
                });
                default -> service.registerConfiguration("Other", state, inputs -> {
                });
            };
            assertFalse(accepted);
            assertTrue(state.ready());
            assertTrue(service.refreshDataFrame((key, inputs) -> {
            }));
            assertEquals(2, captures.get());
            assertTrue(state.ready());
            var candidate = new ConfigurationLoopState(service::isReplay, service::isStarted);
            assertFalse(service.registerConfiguration("Drive", candidate, inputs -> {
            }));
            var rejected = candidate.observe(
                    ConfigurationRevisionTracker.completed(ConfigurationApplyOutcome.INVALID_REQUEST, "Candidate"), false, false);
            assertEquals(ConfigurationApplyOutcome.CANCELLED, rejected.await(Duration.ZERO).outcome());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "stop", "close", "worker-close", "collector-close" })
    void shutdownPreventsFurtherInputCollectionAndPublication(String shutdown) {
        try (var service = new AsyncCANRequestService()) {
            var closeDuringCapture = new AtomicBoolean();
            var captures = new AtomicInteger();
            var otherCaptures = new AtomicInteger();
            service.registerConfiguration("First", new ConfigurationLoopState(service::isReplay, service::isStarted), inputs -> {
                captures.incrementAndGet();
                if (closeDuringCapture.get()) {
                    service.close();
                }
            });
            service.registerConfiguration("Other", new ConfigurationLoopState(service::isReplay, service::isStarted),
                    inputs -> otherCaptures.incrementAndGet());
            service.start();
            assertTrue(service.refreshDataFrame((key, inputs) -> {
            }));
            switch (shutdown) {
                case "stop" -> service.requestStop();
                case "close" -> service.close();
                case "worker-close" -> assertTrue(service.submit(BUS, this, "close", () -> {
                    service.close();
                    return true;
                }).await(TIMEOUT).isSuccess());
                default -> closeDuringCapture.set(true);
            }
            assertFalse(service.refreshDataFrame((key, inputs) -> fail("Shutdown must stop publication")));
            assertEquals("collector-close".equals(shutdown) ? 2 : 1, captures.get());
            assertEquals(1, otherCaptures.get());
        }
    }

    @Test
    void concurrentRegistrationAndShutdownCannotLeavePendingObservers() throws InterruptedException {
        for (int attempt = 0; attempt < 100; attempt++) {
            try (var service = new AsyncCANRequestService()) {
                var state = new ConfigurationLoopState(service::isReplay, service::isStarted);
                var pending = state.observe(
                        ConfigurationRevisionTracker.completed(ConfigurationApplyOutcome.INVALID_REQUEST, "Pending frame"), false, false);
                var start = new CountDownLatch(1);
                var stopped = new CountDownLatch(1);
                Thread.ofVirtual().start(() -> {
                    try {
                        start.await();
                        service.requestStop();
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                    } finally {
                        stopped.countDown();
                    }
                });
                start.countDown();
                service.registerConfiguration("Drive", state, inputs -> fail("Stopped service must not collect inputs"));
                assertTrue(stopped.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
                assertEquals(ConfigurationApplyOutcome.CANCELLED, pending.poll().orElseThrow().outcome());
            }
        }
    }

    @Test
    void unusedBusesCreateNoLanesAndMetricsDoNotActivateThem() {
        try (var service = new AsyncCANRequestService()) {
            assertEquals(0, service.getMetrics().buses().size());
            service.start();
            assertTrue(service.isStarted());
            assertEquals(0, service.getMetrics().workerThreadCount());
            assertEquals(0, service.getMetrics(BUS).queueCapacity());
            service.refreshDataFrame();
            service.cancelPending(BUS, this);
            assertEquals(0, service.getMetrics().buses().size());
            assertEquals(CANRequestOutcome.INVALID_REQUEST, service.submit(BUS, null, "bad", () -> 1).poll().orElseThrow().outcome());
            assertFalse(service.registerMaintenance(BUS, this, "bad", null).isAccepted());
            assertEquals(0, service.getMetrics().workerThreadCount());
            assertEquals(0, service.getMetrics().buses().size());
            assertEquals(42, service.submit(BUS, this, "first", () -> 42).await(TIMEOUT).value());
            assertEquals(1, service.getMetrics().workerThreadCount());
            assertEquals(1, service.getMetrics().buses().size());
            assertEquals(43, service.submit(new CANBusId("can_s0"), this, "second", () -> 43).await(TIMEOUT).value());
            assertEquals(1, service.getMetrics().workerThreadCount());
        }
    }

    @Test
    void maintenanceStartsOnlyItsBusWhenRegisteredAfterStartup() throws Exception {
        var attempted = new CountDownLatch(1);
        try (var service = new AsyncCANRequestService()) {
            service.start();
            var registration = service.registerMaintenance(new CANBusId("can_s2"), this, "maintenance", () -> {
                attempted.countDown();
                return -1;
            });
            assertTrue(registration.isAccepted());
            assertEquals(1, service.getMetrics().workerThreadCount());
            registration.wake();
            assertTrue(attempted.await(5, TimeUnit.SECONDS));
            assertEquals(1, service.getMetrics().buses().size());
            assertEquals(new CANBusId("can_s2"), service.getMetrics().buses().get(0).bus());
            registration.close();
            assertTrue(registration.awaitStopped(TIMEOUT));
        }
    }

    @Test
    void retryDelayMustBeBoundedAndConfiguredBeforeStartup() {
        RobotAssertionManager.configure(new SilentRobotAssertionHandler());
        try (var service = new AsyncCANRequestService()) {
            assertEquals(250_000_000L, service.unavailableRetryDelayNanos());
            assertTrue(service.setUnavailableRetryDelay(Duration.ofMillis(100)));
            assertFalse(service.setUnavailableRetryDelay(Duration.ofMillis(251)));
            assertFalse(service.setUnavailableRetryDelay(Duration.ZERO));
            assertEquals(100_000_000L, service.unavailableRetryDelayNanos());
            service.start();
            assertFalse(service.setUnavailableRetryDelay(Duration.ofMillis(200)));
            assertEquals(100_000_000L, service.unavailableRetryDelayNanos());
        }
    }

    @Test
    void allNativeBusesAndCanivoreRunIndependently() throws Exception {
        CountDownLatch entered = new CountDownLatch(6);
        CountDownLatch release = new CountDownLatch(1);
        try (AsyncCANRequestService service = new AsyncCANRequestService()) {
            service.start();
            List<CANRequestHandle<String>> handles = new ArrayList<>();
            for (int index = 0; index < 6; index++) {
                CANBusId bus = index == 5 ? new CANBusId("*") : new CANBusId("can_s" + index);
                handles.add(service.submit(bus, this, "blocked", () -> {
                    entered.countDown();
                    awaitLatch(release);
                    return Thread.currentThread().getName();
                }));
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(6, service.getMetrics().workerThreadCount());
                assertTrue(service.getMetrics().buses().stream().allMatch(CANWorkerMetrics::busy));
            } finally {
                release.countDown();
            }
            for (CANRequestHandle<String> handle : handles) {
                assertTrue(handle.await(TIMEOUT).isSuccess());
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    void readyOwnersGetRoundRobinTurnsAndDelayedWorkDoesNotBlock() {
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        Object first = new Object();
        Object second = new Object();
        Object third = new Object();
        try (AsyncCANRequestService service = new AsyncCANRequestService()) {
            CANRequestHandle<Void> delayed = service.submit(BUS, this, "later", Duration.ofDays(1), () -> null);
            service.submit(BUS, first, "first-1", () -> order.add("A1"));
            service.submit(BUS, first, "first-2", () -> order.add("A2"));
            CANRequestHandle<Boolean> last = service.submit(BUS, first, "first-3", () -> order.add("A3"));
            service.submit(BUS, second, "second-1", () -> order.add("B1"));
            service.submit(BUS, second, "second-2", () -> order.add("B2"));
            service.submit(BUS, third, "third-1", () -> order.add("C1"));
            service.start();
            assertTrue(last.await(TIMEOUT).isSuccess());
            assertEquals(List.of("A1", "B1", "C1", "A2", "B2", "A3"), order);
            assertTrue(delayed.poll().isEmpty());
            assertEquals(1, service.getMetrics(BUS).delayedQueueDepth());
            assertTrue(delayed.cancel());
        }
    }

    @Test
    void latestReplacesOnlyMatchingOwnerIdentityAndKeyWithinCapacity() {
        Object owner = new Object();
        try (AsyncCANRequestService service = new AsyncCANRequestService(2, TIMEOUT, new WorkerSchedulingPolicy())) {
            CANRequestHandle<Integer> original = service.submitLatest(BUS, owner, "key", () -> 1);
            CANRequestHandle<Integer> other = service.submit(BUS, new Object(), "key", () -> 2);
            CANRequestHandle<Integer> rejected = service.submitLatest(BUS, new Object(), "key", () -> 3);
            assertEquals(CANRequestOutcome.REJECTED, rejected.poll().orElseThrow().outcome());
            CANRequestHandle<Integer> replacement = service.submitLatest(new CANBusId("can_s0"), owner, "key", () -> 4);
            assertEquals(CANRequestOutcome.SUPERSEDED, original.poll().orElseThrow().outcome());
            assertEquals(2, service.getMetrics(BUS).queueDepth());
            service.start();
            assertEquals(2, other.await(TIMEOUT).value());
            assertEquals(4, replacement.await(TIMEOUT).value());
        }
    }

    @Test
    void equalOwnersAreNotCoalescedUnlessTheyAreIdentical() {
        String owner = new String("equal-owner");
        String equalOwner = new String("equal-owner");
        try (AsyncCANRequestService service = new AsyncCANRequestService()) {
            CANRequestHandle<Integer> first = service.submitLatest(BUS, owner, "key", () -> 1);
            CANRequestHandle<Integer> second = service.submitLatest(BUS, equalOwner, "key", () -> 2);
            assertTrue(first.poll().isEmpty());
            service.cancelPending(BUS, owner);
            assertEquals(CANRequestOutcome.CANCELLED, first.poll().orElseThrow().outcome());
            assertTrue(second.poll().isEmpty());
            service.start();
            assertEquals(2, second.await(TIMEOUT).value());
        }
    }

    @Test
    void runningRequestCannotBeCancelledOrReplaced() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Object owner = new Object();
        try (AsyncCANRequestService service = new AsyncCANRequestService()) {
            service.start();
            CANRequestHandle<Integer> running = service.submitLatest(BUS, owner, "key", () -> {
                entered.countDown();
                awaitLatch(release);
                return 1;
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                CANRequestHandle<Integer> pending = service.submitLatest(BUS, owner, "key", () -> 2);
                CANRequestHandle<Integer> newest = service.submitLatest(BUS, owner, "key", () -> 3);
                assertFalse(running.cancel());
                assertTrue(running.poll().isEmpty());
                assertEquals(CANRequestOutcome.SUPERSEDED, pending.poll().orElseThrow().outcome());
                release.countDown();
                assertEquals(1, running.await(TIMEOUT).value());
                assertEquals(3, newest.await(TIMEOUT).value());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void prestartWaitIsRejectedAndTimeoutDoesNotCancelWork() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (AsyncCANRequestService service = new AsyncCANRequestService()) {
            CANRequestHandle<Integer> request = service.submit(BUS, this, "wait", () -> {
                entered.countDown();
                awaitLatch(release);
                return 42;
            });
            assertEquals(CANRequestOutcome.NOT_STARTED, request.await(TIMEOUT).outcome());
            service.start();
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                CANRequestResult<Integer> timeout = request.await(Duration.ZERO);
                assertEquals(CANRequestOutcome.TIMED_OUT, timeout.outcome());
                assertTrue(request.poll().isEmpty());
                release.countDown();
                CANRequestResult<Integer> success = request.await(TIMEOUT);
                assertEquals(42, success.value());
                assertEquals(CANRequestOutcome.TIMED_OUT, timeout.outcome());
                assertSame(success, request.poll().orElseThrow());
                assertSame(request.poll(), request.poll());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void interruptedWaitPreservesInterruptAndOperation() throws Exception {
        try (AsyncCANRequestService service = new AsyncCANRequestService()) {
            CANRequestHandle<Integer> request = service.submit(BUS, this, "delayed", Duration.ofDays(1), () -> 1);
            service.start();
            AtomicReference<CANRequestOutcome> outcome = new AtomicReference<>();
            AtomicBoolean interrupted = new AtomicBoolean();
            Thread waiter = new Thread(() -> {
                Thread.currentThread().interrupt();
                outcome.set(request.await(TIMEOUT).outcome());
                interrupted.set(Thread.currentThread().isInterrupted());
            });
            waiter.start();
            waiter.join(5000);
            assertFalse(waiter.isAlive());
            assertEquals(CANRequestOutcome.INTERRUPTED, outcome.get());
            assertTrue(interrupted.get());
            assertTrue(request.poll().isEmpty());
            assertTrue(request.cancel());
        }
    }

    @Test
    void anyServiceWorkerCannotWaitEvenOnAnotherService() {
        try (AsyncCANRequestService first = new AsyncCANRequestService();
                AsyncCANRequestService second = new AsyncCANRequestService()) {
            first.start();
            second.start();
            CANRequestHandle<Integer> other = second.submit(BUS, this, "other", Duration.ofDays(1), () -> 1);
            CANRequestHandle<CANRequestOutcome> request = first.submit(BUS, this, "wait", () -> {
                assertTrue(AsyncCANRequestService.isWorkerThread());
                assertFalse(first.refreshDataFrame());
                return other.await(TIMEOUT).outcome();
            });
            assertEquals(CANRequestOutcome.WORKER_WAIT_REJECTED, request.await(TIMEOUT).value());
        }
    }

    @Test
    void thrownFailuresAreObservableAndDoNotKillLane() {
        IllegalStateException failure = new IllegalStateException("test failure");
        try (AsyncCANRequestService service = new AsyncCANRequestService()) {
            CANRequestHandle<Object> broken = service.submit(BUS, this, "broken", () -> {
                throw failure;
            });
            CANRequestHandle<String> vendorFailureValue = service.submit(BUS, this, "normal", () -> "vendor failure");
            service.start();
            assertSame(failure, broken.await(TIMEOUT).error());
            assertEquals(CANRequestOutcome.FAILED, broken.poll().orElseThrow().outcome());
            assertTrue(vendorFailureValue.await(TIMEOUT).isSuccess());
        }
    }

    @Test
    void reusableMaintenanceRetriesFairlyAndWakeDuringRunIsNotLost() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        try (AsyncCANRequestService service = new AsyncCANRequestService()) {
            AsyncCANRequestService.MaintenanceRegistration registration = service.registerMaintenance(BUS, this,
                    "maintenance", () -> {
                        int count = attempts.incrementAndGet();
                        order.add("maintenance-" + count);
                        if (count == 1) {
                            entered.countDown();
                            awaitLatch(release);
                            return -1;
                        }
                        if (count == 3) {
                            completed.countDown();
                            return -1;
                        }
                        return 0;
                    });
            assertTrue(registration.isAccepted());
            assertEquals(0, service.getMetrics(BUS).queueDepth());
            service.start();
            registration.wake();
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                CANRequestHandle<Boolean> other = service.submit(BUS, new Object(), "other", () -> order.add("other"));
                assertTrue(registration.wake());
                assertTrue(registration.wake());
                release.countDown();
                assertTrue(completed.await(5, TimeUnit.SECONDS));
                assertTrue(other.await(TIMEOUT).isSuccess());
                assertEquals(List.of("maintenance-1", "other", "maintenance-2", "maintenance-3"), order);
                registration.close();
                assertTrue(registration.awaitStopped(TIMEOUT));
                assertFalse(registration.wake());
                assertEquals(3, attempts.get());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void wakePromotesBackoffAndMaintenanceStorageIsBounded() throws Exception {
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch second = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        try (AsyncCANRequestService service = new AsyncCANRequestService(1, TIMEOUT, new WorkerSchedulingPolicy())) {
            AsyncCANRequestService.MaintenanceRegistration registration = service.registerMaintenance(BUS, this,
                    "maintenance", () -> {
                        if (attempts.incrementAndGet() == 1) {
                            first.countDown();
                            return Duration.ofDays(1).toNanos();
                        }
                        second.countDown();
                        return -1;
                    });
            assertFalse(service.registerMaintenance(BUS, this, "maintenance", () -> -1).isAccepted());
            assertFalse(service.registerMaintenance(BUS, new Object(), "different", () -> -1).isAccepted());
            assertEquals(CANRequestOutcome.REJECTED,
                    service.submit(BUS, this, "full", () -> null).poll().orElseThrow().outcome());
            service.start();
            registration.wake();
            assertTrue(first.await(5, TimeUnit.SECONDS));
            registration.wake();
            assertTrue(second.await(5, TimeUnit.SECONDS));
            registration.close();
            assertTrue(registration.awaitStopped(TIMEOUT));
            assertTrue(service.submit(BUS, this, "slot-reused", () -> true).await(TIMEOUT).isSuccess());
        }
    }

    @Test
    void maintenanceFailureParksUntilExplicitWake() throws Exception {
        IllegalStateException failure = new IllegalStateException("maintenance failure");
        AtomicInteger count = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        try (AsyncCANRequestService service = new AsyncCANRequestService()) {
            AsyncCANRequestService.MaintenanceRegistration registration = service.registerMaintenance(BUS, this, "job",
                    () -> {
                        entered.countDown();
                        if (count.incrementAndGet() == 1) {
                            throw failure;
                        }
                        return -1;
                    });
            registration.wake();
            service.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            service.submit(BUS, this, "barrier", () -> null).await(TIMEOUT);
            assertSame(failure, registration.pollFailure().orElseThrow());
            assertSame(registration.pollFailure(), registration.pollFailure());
            assertEquals(1, count.get());
            registration.wake();
            service.submit(BUS, this, "barrier-2", () -> null).await(TIMEOUT);
            assertEquals(2, count.get());
        }
    }

    @Test
    void shutdownClosesAllRegistrationsBeforeJoiningAndCancelsQueuedWork() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch closures = new CountDownLatch(2);
        AtomicInteger closedCount = new AtomicInteger();
        AsyncCANRequestService service = new AsyncCANRequestService();
        List<AsyncCANRequestService.MaintenanceRegistration> registrations = new ArrayList<>();
        for (int index = 0; index < 2; index++) {
            registrations.add(service.registerMaintenance(new CANBusId("can_s" + index), this, "running", () -> {
                entered.countDown();
                awaitLatch(release);
                return 0;
            }, () -> {
                closedCount.incrementAndGet();
                closures.countDown();
            }));
        }
        service.start();
        registrations.forEach(AsyncCANRequestService.MaintenanceRegistration::wake);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            CANRequestHandle<Integer> queued = service.submit(BUS, this, "queued", () -> 1);
            Thread closer = new Thread(service::close);
            closer.start();
            assertTrue(closures.await(5, TimeUnit.SECONDS));
            assertEquals(CANRequestOutcome.CANCELLED, queued.await(TIMEOUT).outcome());
            assertFalse(service.isStarted());
            assertFalse(registrations.get(0).wake());
            assertFalse(registrations.get(0).awaitStopped(Duration.ZERO));
            release.countDown();
            closer.join(5000);
            assertFalse(closer.isAlive());
            assertTrue(registrations.get(0).awaitStopped(TIMEOUT));
            service.close();
            registrations.forEach(AsyncCANRequestService.MaintenanceRegistration::close);
            assertEquals(2, closedCount.get());
            assertEquals(0, service.getMetrics().workerThreadCount());
            assertEquals(CANRequestOutcome.REJECTED, service.submit(BUS, this, "closed", () -> 2).await(TIMEOUT).outcome());
        } finally {
            release.countDown();
            service.close();
        }
    }

    @Test
    void workerInitiatedCloseSignalsWithoutJoiningAnotherWorker() throws Exception {
        CountDownLatch otherEntered = new CountDownLatch(1);
        CountDownLatch releaseOther = new CountDownLatch(1);
        try (AsyncCANRequestService service = new AsyncCANRequestService()) {
            service.start();
            service.submit(new CANBusId("can_s1"), this, "blocked", () -> {
                otherEntered.countDown();
                awaitLatch(releaseOther);
                return null;
            });
            try {
                assertTrue(otherEntered.await(5, TimeUnit.SECONDS));
                CANRequestHandle<Boolean> close = service.submit(BUS, this, "close", () -> {
                    service.close();
                    return true;
                });
                assertTrue(close.await(TIMEOUT).isSuccess());
                assertFalse(service.isStarted());
                assertEquals(1, releaseOther.getCount());
            } finally {
                releaseOther.countDown();
            }
        }
    }

    @Test
    void boundedShutdownCanReportStillRunningNativeOperation() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AsyncCANRequestService service = new AsyncCANRequestService(2, Duration.ZERO, new WorkerSchedulingPolicy());
        service.start();
        CANRequestHandle<Integer> request = service.submit(BUS, this, "native", () -> {
            entered.countDown();
            awaitLatch(release);
            return 7;
        });
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            service.close();
            assertTrue(service.getMetrics().workerThreadCount() > 0);
            assertTrue(service.getMetrics(BUS).busy());
            assertTrue(request.poll().isEmpty());
        } finally {
            release.countDown();
            assertEquals(7, request.await(TIMEOUT).value());
            service.close();
        }
    }

    @Test
    void schedulingPolicyFailureDoesNotStopWorkers() {
        AtomicInteger applied = new AtomicInteger();
        WorkerSchedulingPolicy policy = new WorkerSchedulingPolicy() {
            @Override
            public Status apply(CANBusId bus) {
                assertTrue(AsyncCANRequestService.isWorkerThread());
                applied.incrementAndGet();
                throw new IllegalStateException("unsupported native policy");
            }

        };
        try (AsyncCANRequestService service = new AsyncCANRequestService(2, TIMEOUT, policy)) {
            List<CANRequestHandle<Boolean>> barriers = new ArrayList<>();
            for (int index = 0; index < 6; index++) {
                barriers.add(service.submit(index == 5 ? CANBusId.Canivore : new CANBusId("can_s" + index), this,
                        "barrier", () -> true));
            }
            service.start();
            for (CANRequestHandle<Boolean> barrier : barriers) {
                assertTrue(barrier.await(TIMEOUT).isSuccess());
            }
            assertEquals(6, applied.get());
        }
    }

    @Test
    void framePublicationRejectsWorkersAndLogsOnTheRobotThread() {
        var records = new AtomicInteger();
        try (var service = new AsyncCANRequestService(2, TIMEOUT, new WorkerSchedulingPolicy(), false,
                prefix -> new RecordingLogger(prefix, records))) {
            var workerRefresh = service.submit(BUS, this, "worker-refresh", service::refreshDataFrame);
            service.start();
            var workerResult = workerRefresh.await(TIMEOUT);
            assertTrue(workerResult.isSuccess());
            assertFalse(workerResult.value(), "A worker must not publish inputs or record diagnostic outputs.");
            assertEquals(0, records.get());
            assertTrue(service.refreshDataFrame((key, inputs) -> fail("Unexpected replay input: " + key)));
            assertTrue(records.get() > 0);
        }
    }

    @Test
    void replayProcessesOnlyDeviceInputsAndDoesNotPublishWorkerOutputs() {
        var deviceTable = new LogTable(0);
        deviceTable.put("Supported", true);
        deviceTable.put("Healthy", true);
        deviceTable.put("ReadyForControl", true);
        deviceTable.put("Synchronized", true);
        deviceTable.put("ConfirmedRevision", 0L);
        var records = new AtomicInteger();
        try (var service = new AsyncCANRequestService(2, TIMEOUT, new WorkerSchedulingPolicy(), true,
                prefix -> new RecordingLogger(prefix, records))) {
            var state = new ConfigurationLoopState(service::isReplay, service::isStarted);
            var captures = new AtomicInteger();
            assertTrue(service.registerConfiguration("Drive", state, inputs -> captures.incrementAndGet()));
            service.start();
            var publications = new ArrayList<String>();
            assertTrue(service.refreshDataFrame((key, inputs) -> {
                inputs.fromLog(deviceTable);
                publications.add(key);
            }));
            assertTrue(state.ready());
            assertEquals(0, service.getMetrics().workerThreadCount());
            assertEquals(List.of("AsyncCANRequestWorker/Devices/Drive"), publications);
            assertEquals(0, captures.get());
            assertEquals(0, records.get(), "Replay must not emit telemetry for absent workers.");
        }
    }

    @Test
    void automaticMaintenanceTurnsAllocateNoLibraryObjectsAfterWarmup() throws Exception {
        ThreadMXBean bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        Assumptions.assumeTrue(bean != null && bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);
        AtomicInteger attempts = new AtomicInteger();
        AtomicLong initialBytes = new AtomicLong();
        long[] allocatedBytes = new long[3];
        CountDownLatch finished = new CountDownLatch(1);
        try (AsyncCANRequestService service = new AsyncCANRequestService()) {
            AsyncCANRequestService.MaintenanceRegistration registration = service.registerMaintenance(BUS, this, "retry",
                    () -> {
                        int count = attempts.incrementAndGet();
                        long currentBytes = bean.getCurrentThreadAllocatedBytes();
                        if (count == 50000) {
                            initialBytes.set(currentBytes);
                        } else if (count >= 60000 && count % 10000 == 0) {
                            allocatedBytes[(count - 60000) / 10000] = currentBytes - initialBytes.get();
                            initialBytes.set(currentBytes);
                            if (count == 80000) {
                                finished.countDown();
                                return -1;
                            }
                        }
                        return 0;
                    });
            registration.wake();
            service.start();
            assertTrue(finished.await(5, TimeUnit.SECONDS));
            registration.close();
            assertTrue(registration.awaitStopped(TIMEOUT));
            // A one-time JVM warm-up allocation need not recur; per-turn allocation fails every zero-budget window.
            assertEquals(0, Math.min(allocatedBytes[0], Math.min(allocatedBytes[1], allocatedBytes[2])),
                    "At least one warmed retry window must create no Java heap objects.");
        }
    }

    @Test
    void closureCallbackIsExactlyOnceAndFailuresAreObservable() {
        AtomicInteger closures = new AtomicInteger();
        IllegalStateException failure = new IllegalStateException("closure failure");
        try (AsyncCANRequestService service = new AsyncCANRequestService()) {
            AsyncCANRequestService.MaintenanceRegistration registration = service.registerMaintenance(BUS, this,
                    "registration", () -> -1, () -> {
                        closures.incrementAndGet();
                        throw failure;
                    });
            registration.close();
            registration.close();
            service.cancelPending(BUS, this);
            service.close();
            assertSame(failure, registration.pollFailure().orElseThrow());
            assertTrue(registration.awaitStopped(Duration.ZERO));
            assertEquals(1, closures.get());
        }
    }

    @Test
    void validationAndPrestartShutdownHaveExplicitResults() {
        try (AsyncCANRequestService service = new AsyncCANRequestService()) {
            assertEquals(CANRequestOutcome.INVALID_REQUEST,
                    service.submit(new CANBusId("unknown"), this, "invalid", () -> 1).await(TIMEOUT).outcome());
            assertEquals(CANRequestOutcome.INVALID_REQUEST,
                    service.submit(BUS, null, "invalid", () -> 1).poll().orElseThrow().outcome());
            assertEquals(CANRequestOutcome.INVALID_REQUEST,
                    service.submit(BUS, this, "invalid", Duration.ofSeconds(-1), () -> 1).poll().orElseThrow().outcome());
            CANRequestHandle<Integer> valid = service.submit(BUS, this, "valid", () -> 1);
            assertEquals(CANRequestOutcome.INVALID_REQUEST, valid.await(Duration.ofSeconds(-1)).outcome());
            service.close();
            service.start();
            assertFalse(service.isStarted());
            assertEquals(CANRequestOutcome.CANCELLED, valid.poll().orElseThrow().outcome());
            assertEquals(0, service.getMetrics().workerThreadCount());
            assertNull(service.getMetrics(new CANBusId("unknown")));
            assertNotNull(service.getMetrics(BUS));
        }
    }

    private static final class RecordingLogger extends AKitLogger {
        private final AtomicInteger records;
        private final Thread publicationThread = Thread.currentThread();

        RecordingLogger(String prefix, AtomicInteger records) {
            super(prefix);
            this.records = records;
        }

        @Override
        public void record(String key, boolean value) {
            recordCall();
        }

        @Override
        public void record(String key, int value) {
            recordCall();
        }

        @Override
        public void record(String key, long value) {
            recordCall();
        }

        @Override
        public void record(String key, double value) {
            recordCall();
        }

        @Override
        public void record(String key, String value) {
            recordCall();
        }

        private void recordCall() {
            assertSame(publicationThread, Thread.currentThread());
            records.incrementAndGet();
        }
    }

    private static void awaitLatch(CountDownLatch latch) throws InterruptedException {
        if (!latch.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Test latch timed out.");
        }
    }
}
