package xbot.common.concurrent;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackgroundMaintenanceServiceTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void lanesCanBeAddedAfterStartupWithoutDuplicatingWorkers() throws Exception {
        try (var service = new BackgroundMaintenanceService(List.of())) {
            service.start();
            assertTrue(service.isStarted());
            assertEquals(0, service.workerCount());
            assertNull(service.getMetrics("settings"));
            assertEquals(0, service.laneCount());
            try (var executor = Executors.newFixedThreadPool(2)) {
                var first = executor.submit(() -> service.addLane("settings"));
                var second = executor.submit(() -> service.addLane(new String("settings")));
                assertTrue(first.get(5, TimeUnit.SECONDS));
                assertTrue(second.get(5, TimeUnit.SECONDS));
            }
            assertEquals(1, service.laneCount());
            assertEquals(1, service.workerCount());
            assertEquals("saved", service.submit("settings", this, "save", () -> "saved").await(TIMEOUT).value());
            service.close();
            assertFalse(service.addLane("vision"));
            assertEquals(1, service.laneCount());
        }
    }

    @Test
    void arbitraryNamedLanesProgressIndependently() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var service = new BackgroundMaintenanceService(List.of("settings", "vision"))) {
            service.start();
            var blocked = service.submit("settings", this, "save", () -> {
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return "saved";
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals("processed", service.submit("vision", this, "frame", () -> "processed").await(TIMEOUT).value());
                assertTrue(blocked.poll().isEmpty());
            } finally {
                release.countDown();
            }
            assertEquals("saved", blocked.await(TIMEOUT).value());
        } finally {
            release.countDown();
        }
    }

    @Test
    void ownersTakeFairTurnsAndCoalescingKeepsOnlyTheLatestQueuedJob() {
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        Object first = new Object();
        Object second = new Object();
        try (var service = new BackgroundMaintenanceService(List.of("settings"))) {
            var obsolete = service.submitLatest("settings", first, "save", () -> order.add("old"));
            service.submitLatest("settings", first, "save", () -> order.add("A1"));
            var last = service.submit("settings", first, "another", () -> order.add("A2"));
            service.submit("settings", second, "save", () -> order.add("B1"));
            assertEquals(BackgroundRequestOutcome.SUPERSEDED, obsolete.poll().orElseThrow().outcome());
            service.start();
            assertTrue(last.await(TIMEOUT).isSuccess());
            assertEquals(List.of("A1", "B1", "A2"), order);
        }
    }

    @Test
    void latestSubmissionSupersedesAllMatchingRequestsInAFullQueue() {
        Object owner = new Object();
        Object otherOwner = new Object();
        var savedVersion = new AtomicInteger();
        var maintenanceAttempts = new AtomicInteger();
        try (var service = new BackgroundMaintenanceService(List.of("settings"), 5, TIMEOUT, ignored -> {
        }, true)) {
            var maintenance = service.registerMaintenance("settings", owner, "save", () -> {
                maintenanceAttempts.incrementAndGet();
                return -1;
            });
            assertTrue(maintenance.isAccepted());
            var first = service.submit("settings", owner, "save", Duration.ofDays(1), () -> {
                savedVersion.set(1);
                return 1;
            });
            var other = service.submit("settings", otherOwner, "save", () -> "other owner");
            var second = service.submit("settings", owner, new String("save"), Duration.ofDays(1), () -> {
                savedVersion.set(2);
                return 2;
            });
            var differentKey = service.submit("settings", owner, "other", () -> "other key");
            assertEquals(4, service.getMetrics("settings").depth);
            assertEquals(BackgroundRequestOutcome.REJECTED,
                    service.submit("settings", otherOwner, "full", () -> "extra").poll().orElseThrow().outcome());

            var latest = service.submitLatest("settings", owner, "save", () -> {
                savedVersion.set(3);
                return "latest";
            });

            assertEquals(BackgroundRequestOutcome.SUPERSEDED, first.poll().orElseThrow().outcome());
            assertEquals(BackgroundRequestOutcome.SUPERSEDED, second.poll().orElseThrow().outcome());
            assertEquals(2, service.getMetrics("settings").superseded);
            assertEquals(3, service.getMetrics("settings").depth);
            var extra = service.submit("settings", new Object(), "extra", () -> "reclaimed capacity");
            service.start();
            assertEquals("latest", latest.await(TIMEOUT).value());
            assertEquals("other owner", other.await(TIMEOUT).value());
            assertEquals("other key", differentKey.await(TIMEOUT).value());
            assertEquals("reclaimed capacity", extra.await(TIMEOUT).value());
            assertEquals(3, savedVersion.get());
            assertEquals(0, maintenanceAttempts.get());
            assertFalse(maintenance.isClosed());
        }
    }

    @Test
    void reusableMaintenanceRetainsWakeDuringExecutionAndClosesExactlyOnce() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var completed = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        var closures = new AtomicInteger();
        try (var service = new BackgroundMaintenanceService(List.of("vision"))) {
            var registration = service.registerMaintenance("vision", this, "configuration", () -> {
                if (attempts.incrementAndGet() == 1) {
                    entered.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } else {
                    completed.countDown();
                }
                return -1;
            }, closures::incrementAndGet);
            service.start();
            registration.wake();
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(registration.wake());
                release.countDown();
                assertTrue(completed.await(5, TimeUnit.SECONDS));
                registration.close();
                assertTrue(registration.awaitStopped(TIMEOUT));
                service.close();
                assertEquals(2, attempts.get());
                assertEquals(1, closures.get());
                assertFalse(registration.wake());
            } finally {
                release.countDown();
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    void workerWaitsAreRejectedAcrossGenericInstancesAndCapturedMetricsAreDetached() {
        try (var first = new BackgroundMaintenanceService(List.of("settings"));
                var second = new BackgroundMaintenanceService(List.of("vision"))) {
            first.start();
            second.start();
            var pending = second.submit("vision", this, "delayed", Duration.ofDays(1), () -> 1);
            var waiting = first.submit("settings", this, "wait", () -> pending.await(TIMEOUT).outcome());
            assertEquals(BackgroundRequestOutcome.WORKER_WAIT_REJECTED, waiting.await(TIMEOUT).value());
            var metrics = new BackgroundMaintenanceService.Metrics();
            assertTrue(second.captureMetrics("vision", metrics, System.nanoTime()));
            assertEquals(1, metrics.depth);
            metrics.depth = 99;
            assertEquals(1, second.getMetrics("vision").depth);
            assertFalse(second.captureMetrics("missing", metrics, System.nanoTime()));
            assertTrue(pending.cancel());
        }
    }

    @Test
    void badStartupHookDoesNotKillWorkerAndInvalidOptionsRejectWork() {
        var failure = new IllegalStateException("startup hook failed");
        try (var service = new BackgroundMaintenanceService(List.of("settings"), 1, TIMEOUT, ignored -> {
            throw failure;
        }, true)) {
            var request = service.submit("settings", this, "save", () -> 1);
            assertEquals(BackgroundRequestOutcome.REJECTED,
                    service.submit("settings", this, "full", () -> 2).poll().orElseThrow().outcome());
            service.start();
            assertEquals(1, request.await(TIMEOUT).value());
            assertSame(failure, service.getMetrics("settings").startupFailure);
        }
        try (var service = new BackgroundMaintenanceService(List.of("same", "same"))) {
            service.start();
            assertTrue(service.isClosed());
            assertEquals(0, service.workerCount());
            assertFalse(service.addLane("settings"));
            assertEquals(BackgroundRequestOutcome.REJECTED,
                    service.submit("settings", this, "save", () -> 1).poll().orElseThrow().outcome());
        }
    }
}
