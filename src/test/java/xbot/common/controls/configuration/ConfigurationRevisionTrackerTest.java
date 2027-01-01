package xbot.common.controls.configuration;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigurationRevisionTrackerTest {
    @Test
    void timeoutDoesNotCancelAndOldResultsNeverChange() {
        var tracker = new ConfigurationRevisionTracker(() -> false, () -> true);
        var handle = tracker.observe();
        var timeout = handle.await(Duration.ZERO);
        assertEquals(ConfigurationApplyOutcome.TIMED_OUT, timeout.outcome());
        assertTrue(handle.poll().isEmpty());
        tracker.confirm(0);
        assertTrue(handle.poll().orElseThrow().isApplied());
        assertEquals(ConfigurationApplyOutcome.TIMED_OUT, timeout.outcome());
    }

    @Test
    void supersededAndInvalidatedRequestsCannotClaimNewerConfirmation() {
        var tracker = new ConfigurationRevisionTracker(() -> false, () -> true);
        var first = tracker.observe();
        tracker.changed();
        var second = tracker.observe();
        tracker.confirm(0);
        assertEquals(ConfigurationApplyOutcome.SUPERSEDED, first.poll().orElseThrow().outcome());
        assertTrue(second.poll().isEmpty());
        tracker.confirm(1);
        assertTrue(second.poll().orElseThrow().isApplied());
        tracker.invalidate();
        assertEquals(-1, tracker.confirmedRevision());
        assertFalse(tracker.observe().poll().isPresent());
        tracker.close();
        assertEquals(ConfigurationApplyOutcome.CANCELLED, tracker.observe().poll().orElseThrow().outcome());
    }

    @Test
    void waitsRejectWorkerThreadsPrestartAndInvalidBudgets() {
        var worker = new AtomicBoolean(true);
        var running = new AtomicBoolean(false);
        var tracker = new ConfigurationRevisionTracker(worker::get, running::get);
        assertEquals(ConfigurationApplyOutcome.REJECTED, tracker.observe().await(Duration.ZERO).outcome());
        worker.set(false);
        assertEquals(ConfigurationApplyOutcome.REJECTED, tracker.observe().await(Duration.ZERO).outcome());
        running.set(true);
        assertEquals(ConfigurationApplyOutcome.INVALID_REQUEST, tracker.observe().await(Duration.ofSeconds(-1)).outcome());
        assertEquals(ConfigurationApplyOutcome.INVALID_REQUEST,
                tracker.observe().await(Duration.ofSeconds(Long.MAX_VALUE)).outcome());
        Thread.currentThread().interrupt();
        try {
            assertEquals(ConfigurationApplyOutcome.INTERRUPTED, tracker.observe().await(Duration.ofSeconds(1)).outcome());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @ParameterizedTest
    @EnumSource(value = ConfigurationApplyOutcome.class, names = { "APPLIED", "SUPERSEDED", "CANCELLED" })
    void blockingObserversReceiveGenericTrackerTransitions(ConfigurationApplyOutcome expected) throws Exception {
        var tracker = new ConfigurationRevisionTracker(() -> false, () -> true);
        var handle = tracker.observe();
        var started = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var waiting = executor.submit(() -> {
                started.countDown();
                return handle.await(Duration.ofSeconds(2));
            });
            assertTrue(started.await(1, TimeUnit.SECONDS));
            switch (expected) {
                case APPLIED -> tracker.confirm(0);
                case SUPERSEDED -> tracker.changed();
                case CANCELLED -> tracker.close();
                default -> throw new AssertionError("Unexpected test outcome");
            }
            var result = waiting.get(3, TimeUnit.SECONDS);
            assertEquals(expected, result.outcome());
            assertEquals(0, result.requestedRevision());
            assertEquals(expected == ConfigurationApplyOutcome.APPLIED ? 0 : -1, result.confirmedRevision());
        }
    }
}
