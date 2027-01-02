package xbot.common.controls.configuration;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.littletonrobotics.junction.LogTable;

import xbot.common.logging.assertion.RobotAssertionManager;
import xbot.common.logging.assertion.SilentRobotAssertionHandler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CANConfigurationReplayTest {
    private static final String DEVICE_KEY = "AsyncCANRequestWorker/Devices/Drive";

    @Test
    void rejectedObservationCannotReplaceAPendingAcceptedRevision() {
        var tracker = new ConfigurationRevisionTracker(() -> false, () -> true);
        tracker.confirm(0);
        var state = new ConfigurationLoopState(() -> false, () -> true);
        state.inputs().ready = true;
        state.inputs().synchronizedConfiguration = true;
        state.inputs().confirmedRevision = 0;
        state.publish();
        tracker.changed();
        var accepted = state.observe(tracker.observe(), true, true);
        var rejected = state.observe(
                ConfigurationRevisionTracker.completed(ConfigurationApplyOutcome.INVALID_REQUEST, "Rejected"), false, false);
        state.captureOutcomes();
        state.publish();
        assertTrue(accepted.poll().isEmpty());
        assertEquals(ConfigurationApplyOutcome.INVALID_REQUEST, rejected.poll().orElseThrow().outcome());
        assertFalse(state.ready(), "A stale ready revision cannot satisfy the accepted disabling request");
    }

    @Test
    void closureRetainsCancellationAndHistoricalCompletions() {
        var tracker = new ConfigurationRevisionTracker(() -> false, () -> true);
        tracker.confirm(0);
        var state = new ConfigurationLoopState(() -> false, () -> true);
        state.inputs().confirmedRevision = 0;
        var completed = state.observe(tracker.observe(), false, true);
        state.captureOutcomes();
        state.publish();
        final var historical = completed.poll().orElseThrow();
        tracker.changed();
        var pending = state.observe(tracker.observe(), true, true);
        state.inputs().desiredRevision = 1;
        state.captureOutcomes();
        state.publish();
        state.inputs().confirmedRevision = 99;
        state.close();
        var cancelled = pending.poll().orElseThrow();
        assertEquals(ConfigurationApplyOutcome.CANCELLED, cancelled.outcome());
        assertEquals(1, cancelled.requestedRevision());
        assertEquals(0, cancelled.confirmedRevision(), "Shutdown cannot confirm a collector's unpublished partial input");
        assertEquals(0, state.status().confirmedRevision());
        assertSame(cancelled, pending.await(Duration.ZERO));
        state.close();
        assertSame(cancelled, pending.poll().orElseThrow());
        assertSame(historical, completed.poll().orElseThrow());
        var late = state.observe(unreadableHandle(), true, true);
        assertEquals(ConfigurationApplyOutcome.CANCELLED, late.poll().orElseThrow().outcome());
        state.publish();
        assertSame(cancelled, pending.poll().orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void rejectedDisablingObservationPreservesReadiness(boolean replay) {
        var state = new ConfigurationLoopState(() -> replay, () -> !replay);
        var inputs = state.inputs();
        inputs.supported = true;
        inputs.healthy = true;
        inputs.ready = true;
        inputs.synchronizedConfiguration = true;
        inputs.confirmedRevision = 0;
        state.publish();
        assertTrue(state.ready());

        var delegate = replay ? unreadableHandle()
                : ConfigurationRevisionTracker.completed(ConfigurationApplyOutcome.INVALID_REQUEST, "Rejected");
        var rejected = state.observe(delegate, true, false);
        assertTrue(state.ready(), "Rejected work must not close an existing control gate");
        if (replay) {
            inputs.requestIds = new long[] { 1 };
            inputs.requestedRevisions = new long[] { 0 };
            inputs.outcomeConfirmedRevisions = new long[] { -1 };
            inputs.outcomes = new String[] { "INVALID_REQUEST" };
            inputs.outcomeDetails = new String[] { "Rejected" };
        } else {
            state.captureOutcomes();
        }
        state.publish();
        assertEquals(ConfigurationApplyOutcome.INVALID_REQUEST, rejected.poll().orElseThrow().outcome());
        assertTrue(state.ready());
    }

    @ParameterizedTest(name = "initiallyReady={0}, disconnect={1}")
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void recoveryConfirmsSupersededDisablingRequestWithoutAnotherSubmission(boolean initiallyReady, boolean disconnect) {
        List<Map<String, LogTable>> recording;
        try (var live = service(false)) {
            live.start();
            var tracker = new ConfigurationRevisionTracker(() -> false, live::isStarted);
            var state = new ConfigurationLoopState(live::isReplay, live::isStarted);
            boolean[] healthy = { true };
            boolean[] ready = { initiallyReady };
            long[] generation = { 0 };
            live.registerConfiguration("Drive", state, inputs -> {
                inputs.supported = true;
                inputs.healthy = healthy[0];
                inputs.ready = ready[0];
                inputs.synchronizedConfiguration = tracker.confirmedRevision() == tracker.revision();
                inputs.desiredRevision = tracker.revision();
                inputs.confirmedRevision = tracker.confirmedRevision();
                inputs.connectionGeneration = generation[0];
            });
            if (initiallyReady) {
                tracker.confirm(tracker.revision());
            }
            final var initial = record(live);
            assertEquals(initiallyReady, state.ready());

            tracker.changed();
            ready[0] = false;
            var request = state.observe(tracker.observe(), true, true);
            final var pending = record(live);
            assertFalse(state.ready());
            tracker.invalidate();
            generation[0]++;
            healthy[0] = !disconnect;
            var recovery = record(live);
            var superseded = request.poll().orElseThrow();
            assertEquals(ConfigurationApplyOutcome.SUPERSEDED, superseded.outcome());
            assertFalse(state.ready());

            healthy[0] = true;
            tracker.confirm(tracker.revision());
            ready[0] = true;
            var recovered = record(live);
            assertTrue(state.ready(), "Recovery must not require another caller request");
            assertTrue(state.synchronizedConfiguration());
            assertSame(superseded, request.poll().orElseThrow());
            var steady = record(live);
            assertTrue(state.ready());
            assertSame(superseded, request.poll().orElseThrow());
            recording = List.of(initial, pending, recovery, recovered, steady);
        }
        try (var replay = service(true)) {
            replay.start();
            var state = new ConfigurationLoopState(replay::isReplay, replay::isStarted);
            replay.registerConfiguration("Drive", state, ignored -> {
                throw new AssertionError("Replay must not consult hardware or workers");
            });
            load(replay, recording.get(0));
            assertEquals(initiallyReady, state.ready());
            var request = state.observe(unreadableHandle(), true, true);
            load(replay, recording.get(1));
            assertFalse(state.ready());
            load(replay, recording.get(2));
            var superseded = request.poll().orElseThrow();
            assertEquals(ConfigurationApplyOutcome.SUPERSEDED, superseded.outcome());
            assertFalse(state.ready());
            load(replay, recording.get(3));
            assertTrue(state.ready());
            assertTrue(state.synchronizedConfiguration());
            assertSame(superseded, request.poll().orElseThrow());
            load(replay, recording.get(4));
            assertTrue(state.ready());
            assertSame(superseded, request.poll().orElseThrow());
            assertEquals(0, replay.getMetrics().workerThreadCount());
        }
    }

    @Test
    void replayReproducesLoopReadinessRecoveryAndSupersededHandlesWithoutConsultingWorkers() {
        List<Map<String, LogTable>> recording;
        try (var live = service(false)) {
            live.start();
            var tracker = new ConfigurationRevisionTracker(() -> false, live::isStarted);
            var state = new ConfigurationLoopState(live::isReplay, live::isStarted);
            boolean[] healthy = { true };
            boolean[] ready = { false };
            long[] generation = { 0 };
            live.registerConfiguration("Drive", state, inputs -> {
                inputs.supported = true;
                inputs.healthy = healthy[0];
                inputs.ready = ready[0];
                inputs.synchronizedConfiguration = tracker.confirmedRevision() == tracker.revision();
                inputs.desiredRevision = tracker.revision();
                inputs.confirmedRevision = tracker.confirmedRevision();
                inputs.connectionGeneration = generation[0];
                inputs.detail = healthy[0] ? "Connected" : "Unavailable";
            });
            final Map<String, LogTable> initial = record(live);
            assertFalse(state.ready());
            tracker.changed();
            var first = state.observe(tracker.observe(), true, true);
            final Map<String, LogTable> pending = record(live);
            assertTrue(first.poll().isEmpty());
            tracker.confirm(tracker.revision());
            ready[0] = true;
            assertTrue(first.poll().isEmpty(), "Worker confirmation must not change observations mid-loop");
            final Map<String, LogTable> applied = record(live);
            assertTrue(first.poll().orElseThrow().isApplied());
            assertTrue(state.ready());
            tracker.changed();
            var older = state.observe(tracker.observe(), false, true);
            assertTrue(state.ready(), "Live tuning can continue control");
            tracker.invalidate();
            healthy[0] = false;
            ready[0] = false;
            generation[0]++;
            assertTrue(state.ready(), "Background recovery is published at the next input boundary");
            tracker.changed();
            var newer = state.observe(tracker.observe(), true, true);
            assertFalse(state.ready(), "The caller's disabling update must gate immediately");
            Map<String, LogTable> recovery = record(live);
            assertEquals(ConfigurationApplyOutcome.SUPERSEDED, older.poll().orElseThrow().outcome());
            assertTrue(newer.poll().isEmpty());
            tracker.confirm(tracker.revision());
            healthy[0] = true;
            ready[0] = true;
            Map<String, LogTable> recovered = record(live);
            assertTrue(state.ready());
            assertTrue(newer.poll().orElseThrow().isApplied());
            recording = List.of(initial, pending, applied, recovery, recovered);
        }
        for (int run = 0; run < 2; run++) {
            AtomicInteger reads = new AtomicInteger();
            try (var replay = service(true)) {
                replay.start();
                assertFalse(replay.isStarted());
                assertEquals(0, replay.getMetrics().workerThreadCount());
                var state = new ConfigurationLoopState(replay::isReplay, replay::isStarted);
                replay.registerConfiguration("Drive", state, ignored -> {
                    reads.incrementAndGet();
                    throw new AssertionError("Replay must not consult hardware or workers");
                });
                load(replay, recording.get(0));
                assertFalse(state.ready());
                var first = state.observe(unreadableHandle(), true, true);
                assertEquals(-1, first.requestedRevision());
                load(replay, recording.get(1));
                assertTrue(first.poll().isEmpty());
                assertEquals(ConfigurationApplyOutcome.TIMED_OUT, first.await(Duration.ofMillis(5)).outcome());
                load(replay, recording.get(2));
                assertTrue(first.poll().orElseThrow().isApplied());
                assertEquals(1, first.requestedRevision());
                assertTrue(state.ready());
                var older = state.observe(unreadableHandle(), false, true);
                assertTrue(state.ready());
                var newer = state.observe(unreadableHandle(), true, true);
                assertFalse(state.ready());
                load(replay, recording.get(3));
                assertEquals(ConfigurationApplyOutcome.SUPERSEDED, older.poll().orElseThrow().outcome());
                assertTrue(newer.poll().isEmpty());
                assertEquals(1, state.status().connectionGeneration());
                load(replay, recording.get(4));
                assertTrue(state.ready());
                assertTrue(newer.poll().orElseThrow().isApplied());
                assertEquals(4, newer.requestedRevision());
                assertEquals(4, newer.poll().orElseThrow().confirmedRevision());
                load(replay, recordEmptyEvents(recording.get(4)));
                assertTrue(newer.poll().orElseThrow().isApplied(), "Completed handles retain their historical result");
                assertEquals(0, reads.get());
            }
        }
    }

    @Test
    void recordedRejectionsAndFailuresAreNotReplacedByLocalReplayResults() {
        try (var live = service(false); var replay = service(true)) {
            var original = new ConfigurationLoopState(live::isReplay, live::isStarted);
            var replayed = new ConfigurationLoopState(replay::isReplay, replay::isStarted);
            live.registerConfiguration("Drive", original, inputs -> inputs.supported = true);
            replay.registerConfiguration("Drive", replayed, ignored -> {
                throw new AssertionError("No replay capture");
            });
            ConfigurationApplyOutcome[] outcomes = { ConfigurationApplyOutcome.INVALID_REQUEST, ConfigurationApplyOutcome.FAILED,
                    ConfigurationApplyOutcome.REJECTED, ConfigurationApplyOutcome.CANCELLED };
            ConfigurationApplyHandle[] handles = new ConfigurationApplyHandle[outcomes.length];
            for (int i = 0; i < outcomes.length; i++) {
                original.observe(ConfigurationRevisionTracker.completed(outcomes[i], "Recorded " + outcomes[i]), false, false);
                handles[i] = replayed.observe(unreadableHandle(), false, false);
            }
            load(replay, record(live));
            for (int i = 0; i < outcomes.length; i++) {
                assertEquals(outcomes[i], handles[i].poll().orElseThrow().outcome());
                assertEquals("Recorded " + outcomes[i], handles[i].poll().orElseThrow().detail());
            }
        }
    }

    private static AsyncCANRequestService service(boolean replay) {
        return new AsyncCANRequestService(8, Duration.ofSeconds(2), new WorkerSchedulingPolicy(), replay);
    }

    @Test
    void malformedReplayFrameGatesControlWithoutPartiallyCompletingHandles() {
        RobotAssertionManager.configure(new SilentRobotAssertionHandler());
        var state = new ConfigurationLoopState(() -> true, () -> false);
        var handle = state.observe(unreadableHandle(), false, true);
        var inputs = state.inputs();
        inputs.ready = true;
        inputs.synchronizedConfiguration = true;
        inputs.requestIds = new long[] { 1, 99 };
        inputs.requestedRevisions = new long[] { 4, 4 };
        inputs.outcomeConfirmedRevisions = new long[] { 4, 4 };
        inputs.outcomes = new String[] { "APPLIED", "APPLIED" };
        inputs.outcomeDetails = new String[] { "", "" };
        state.publish();
        assertTrue(handle.poll().isEmpty());
        assertFalse(state.ready());
        assertEquals("Configuration replay request order differs from the recording", state.status().detail());
    }

    @Test
    void staleReadyFrameCannotOpenARequestAcceptedAfterItsStateWasCaptured() {
        var tracker = new ConfigurationRevisionTracker(() -> false, () -> true);
        var state = new ConfigurationLoopState(() -> false, () -> true);
        var inputs = state.inputs();
        inputs.ready = true;
        inputs.synchronizedConfiguration = true;
        inputs.confirmedRevision = 0;
        state.publish();
        assertTrue(state.ready());
        tracker.changed();
        var latest = state.observe(tracker.observe(), true, true);
        state.captureOutcomes();
        state.publish();
        assertFalse(state.ready());
        tracker.confirm(1);
        state.captureOutcomes();
        state.publish();
        assertTrue(latest.poll().orElseThrow().isApplied());
        assertFalse(state.ready(), "An older ready revision cannot confirm a newer barrier");
        inputs.desiredRevision = 1;
        inputs.confirmedRevision = 1;
        state.captureOutcomes();
        state.publish();
        assertTrue(state.ready());
    }

    @Test
    void impossibleSuccessRejectsTheEntireFrameWithoutCompletingOtherHandles() {
        final String[] diagnostic = captureDiagnostics();
        var state = new ConfigurationLoopState(() -> true, () -> false);
        var first = state.observe(unreadableHandle(), true, true);
        var second = state.observe(unreadableHandle(), true, true);
        var inputs = state.inputs();
        inputs.desiredRevision = 5;
        inputs.confirmedRevision = 5;
        inputs.ready = true;
        inputs.synchronizedConfiguration = true;
        inputs.requestIds = new long[] { 1, 2 };
        inputs.requestedRevisions = new long[] { 4, 5 };
        inputs.outcomeConfirmedRevisions = new long[] { 5, 4 };
        inputs.outcomes = new String[] { "APPLIED", "APPLIED" };
        inputs.outcomeDetails = new String[] { "", "" };
        state.publish();
        assertTrue(first.poll().isEmpty());
        assertTrue(second.poll().isEmpty());
        assertEquals(-1, first.requestedRevision());
        assertFalse(state.ready());
        assertTrue(diagnostic[0].contains("does not confirm"));
        inputs.ready = true;
        inputs.synchronizedConfiguration = true;
        inputs.outcomeConfirmedRevisions[1] = 5;
        state.publish();
        assertTrue(first.poll().orElseThrow().isApplied());
        assertTrue(second.poll().orElseThrow().isApplied());
        assertTrue(state.ready());
    }

    @Test
    void staleRecoveryAndDesiredRevisionFramesCannotReopenReadiness() {
        final String[] diagnostic = captureDiagnostics();
        var state = new ConfigurationLoopState(() -> true, () -> false);
        final var pending = state.observe(unreadableHandle(), false, false);
        var inputs = state.inputs();
        inputs.supported = true;
        inputs.connectionGeneration = 1;
        inputs.desiredRevision = 5;
        inputs.confirmedRevision = 3;
        inputs.detail = "Waiting for confirmation";
        state.publish();
        var published = state.status();
        inputs.supported = false;
        inputs.connectionGeneration = 0;
        inputs.confirmedRevision = 5;
        inputs.ready = true;
        inputs.synchronizedConfiguration = true;
        inputs.detail = "Staged";
        assertEquals(published, state.status());
        assertFalse(state.ready());
        assertEquals(3, pending.await(Duration.ZERO).confirmedRevision());
        state.publish();
        assertFalse(state.ready());
        assertTrue(diagnostic[0].contains("regressed"));
        inputs.connectionGeneration = 1;
        inputs.desiredRevision = 4;
        inputs.confirmedRevision = 4;
        inputs.ready = true;
        inputs.synchronizedConfiguration = true;
        state.publish();
        assertFalse(state.ready());
        var rejected = state.status();
        assertTrue(rejected.supported());
        assertEquals(5, rejected.desiredRevision());
        assertEquals(3, rejected.confirmedRevision());
        assertEquals(1, rejected.connectionGeneration());
        assertFalse(state.synchronizedConfiguration());
        assertEquals("Configuration replay state regressed", rejected.detail());
        assertEquals(3, pending.await(Duration.ZERO).confirmedRevision());
        assertTrue(pending.poll().isEmpty());
        inputs.desiredRevision = 5;
        inputs.confirmedRevision = 5;
        inputs.ready = true;
        inputs.synchronizedConfiguration = true;
        state.publish();
        assertTrue(state.ready());
        inputs.connectionGeneration = 2;
        inputs.desiredRevision = 6;
        inputs.confirmedRevision = -1;
        inputs.ready = false;
        inputs.synchronizedConfiguration = false;
        state.publish();
        assertFalse(state.ready());
        assertEquals(-1, state.status().confirmedRevision());
    }

    @Test
    void announcedRequestCannotChangeRevisionOnCompletion() {
        final String[] diagnostic = captureDiagnostics();
        var state = new ConfigurationLoopState(() -> true, () -> false);
        var handle = state.observe(unreadableHandle(), true, true);
        var inputs = state.inputs();
        inputs.desiredRevision = 5;
        inputs.requestIds = new long[] { 1 };
        inputs.requestedRevisions = new long[] { 5 };
        inputs.outcomeConfirmedRevisions = new long[] { -1 };
        inputs.outcomes = new String[] { "PENDING" };
        inputs.outcomeDetails = new String[] { "" };
        state.publish();
        assertEquals(5, handle.requestedRevision());
        inputs.requestedRevisions[0] = 4;
        inputs.outcomeConfirmedRevisions[0] = 5;
        inputs.outcomes[0] = "APPLIED";
        inputs.confirmedRevision = 5;
        inputs.ready = true;
        inputs.synchronizedConfiguration = true;
        state.publish();
        assertTrue(handle.poll().isEmpty());
        assertEquals(5, handle.requestedRevision());
        assertFalse(state.ready());
        assertTrue(diagnostic[0].contains("request revision changed"));
    }

    private static String[] captureDiagnostics() {
        String[] diagnostic = new String[1];
        RobotAssertionManager.configure(new SilentRobotAssertionHandler() {
            @Override
            protected void handlePlatformException(RuntimeException exception) {
                diagnostic[0] = exception.getMessage();
            }
        });
        return diagnostic;
    }

    private static Map<String, LogTable> record(AsyncCANRequestService service) {
        Map<String, LogTable> frame = new HashMap<>();
        assertTrue(service.refreshDataFrame((key, inputs) -> {
            var table = new LogTable(0);
            inputs.toLog(table);
            frame.put(key, table);
        }));
        return frame;
    }

    private static void load(AsyncCANRequestService service, Map<String, LogTable> frame) {
        assertTrue(service.refreshDataFrame((key, inputs) -> inputs.fromLog(frame.get(key))));
    }

    private static Map<String, LogTable> recordEmptyEvents(Map<String, LogTable> frame) {
        Map<String, LogTable> next = new HashMap<>(frame);
        var inputs = new CANConfigurationInputs();
        inputs.fromLog(frame.get(DEVICE_KEY));
        inputs.requestIds = new long[0];
        inputs.requestedRevisions = new long[0];
        inputs.outcomeConfirmedRevisions = new long[0];
        inputs.outcomes = new String[0];
        inputs.outcomeDetails = new String[0];
        var table = new LogTable(0);
        inputs.toLog(table);
        next.put(DEVICE_KEY, table);
        return next;
    }

    private static ConfigurationApplyHandle unreadableHandle() {
        return new ConfigurationApplyHandle() {
            @Override
            public long requestedRevision() {
                throw new AssertionError("Replay must use the recorded request revision");
            }

            @Override
            public java.util.Optional<ConfigurationApplyResult> poll() {
                throw new AssertionError("Replay must use recorded outcomes");
            }

            @Override
            public ConfigurationApplyResult await(Duration timeout) {
                throw new AssertionError("Replay must not wait on workers");
            }
        };
    }
}
