package xbot.common.concurrent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RevisionTrackerTest {
    @Test
    void obsoleteCompletionCannotConfirmNewerDesiredState() {
        var tracker = new RevisionTracker();
        var original = tracker.observe();
        tracker.advance();
        var replacement = tracker.observe();
        assertEquals(RevisionOutcome.SUPERSEDED, original.poll().orElseThrow().outcome());
        assertEquals(-1, original.poll().orElseThrow().confirmedRevision());
        assertFalse(tracker.confirm(original.requestedRevision()));
        assertTrue(replacement.poll().isEmpty());
        assertEquals(-1, tracker.confirmedRevision());
        assertTrue(tracker.confirm(replacement.requestedRevision()));
        var result = replacement.poll().orElseThrow();
        assertEquals(RevisionOutcome.CONFIRMED, result.outcome());
        assertEquals(1, result.requestedRevision());
        assertEquals(1, result.confirmedRevision());
        tracker.advance();
        assertSame(result, replacement.poll().orElseThrow());
        assertEquals(1, tracker.confirmedRevision());
    }

    @Test
    void invalidationRequiresFreshConfirmationWithoutRewritingHistoricalResults() {
        var tracker = new RevisionTracker();
        var original = tracker.observe();
        tracker.confirm(0);
        var confirmation = original.poll().orElseThrow();
        assertEquals(1, tracker.invalidate());
        assertEquals(-1, tracker.confirmedRevision());
        assertFalse(tracker.confirm(0));
        assertTrue(tracker.observe().poll().isEmpty());
        assertSame(confirmation, original.poll().orElseThrow());
        assertEquals(0, confirmation.confirmedRevision());
        assertTrue(tracker.confirm(1));
        assertEquals(RevisionOutcome.CONFIRMED, tracker.observe().poll().orElseThrow().outcome());
    }

    @Test
    void closingCancelsPendingWorkAndFreezesState() {
        var tracker = new RevisionTracker();
        tracker.confirm(0);
        tracker.advance();
        var pending = tracker.observe();
        tracker.close();
        var cancellation = pending.poll().orElseThrow();
        assertEquals(RevisionOutcome.CANCELLED, cancellation.outcome());
        assertEquals(1, cancellation.requestedRevision());
        assertEquals(0, cancellation.confirmedRevision());
        assertFalse(tracker.confirm(1));
        assertEquals(1, tracker.advance());
        assertEquals(1, tracker.invalidate());
        assertEquals(0, tracker.confirmedRevision());
        tracker.close();
        assertSame(pending, tracker.observe());
        assertSame(cancellation, pending.poll().orElseThrow());
    }

    @Test
    void invalidatingPendingStateSupersedesItsObservation() {
        var tracker = new RevisionTracker();
        var pending = tracker.observe();
        tracker.invalidate();
        assertEquals(RevisionOutcome.SUPERSEDED, pending.poll().orElseThrow().outcome());
        assertTrue(tracker.observe().poll().isEmpty());
        tracker.close();
        assertEquals(RevisionOutcome.CANCELLED, tracker.observe().poll().orElseThrow().outcome());
    }
}
