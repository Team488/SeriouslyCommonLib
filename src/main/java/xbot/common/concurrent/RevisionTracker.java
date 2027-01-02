package xbot.common.concurrent;

import java.util.Optional;

/**
 * Keeps track of which version of a request has actually been completed.
 *
 * <p>
 * A <b>revision</b> is a version number. The desired revision describes what you want now; the confirmed revision
 * describes the most recent version that your code has verified. This is useful when work happens asynchronously: you
 * request work now, but it finishes later, possibly after you have changed your mind.
 *
 * <p>
 * For example, use a tracker when:
 * <ul>
 * <li>A camera takes time to apply a new vision pipeline or exposure setting.</li>
 * <li>A background path planner is still calculating a route when the destination changes.</li>
 * <li>A settings file is being saved while the user makes another edit.</li>
 * <li>A device reconnects and previously confirmed settings must be applied again.</li>
 * </ul>
 * Use a separate tracker for each independently changing set of state. This is not a queue for unrelated jobs that must
 * all finish: a newer revision replaces an older pending request.
 *
 * <h2>How to use it</h2>
 * <ol>
 * <li>Call {@link #advance()} when the desired settings or inputs change. Keep the returned revision together with an
 * immutable copy of those settings or inputs, and start your work using that copy.</li>
 * <li>Call {@link #observe()} to get a handle for the current request. Its {@link RevisionObservation#poll()} method
 * returns an empty Optional while the request is pending. Polling does not wait for the work to finish.</li>
 * <li>After your work succeeds, call {@link #confirm(long)} with the revision captured when it started. A false return
 * means the request is outdated or the tracker has been closed; do not treat it as current success.</li>
 * <li>If a reset or lost connection makes previous confirmation unreliable, call {@link #invalidate()} and start fresh
 * work for the returned revision, even if the desired values have not changed.</li>
 * <li>Call {@link #close()} when the owner is finished using the tracker.</li>
 * </ol>
 *
 * <p>
 * This example shows two requests replacing one another. The calls to confirm represent the point where your
 * application has actually verified that the corresponding work succeeded:
 *
 * <pre>{@code
 * try (var tracker = new RevisionTracker()) {
 *     long firstRevision = tracker.advance();
 *     RevisionObservation firstRequest = tracker.observe();
 *
 *     long latestRevision = tracker.advance();
 *     RevisionObservation latestRequest = tracker.observe();
 *
 *     boolean firstStillCurrent = tracker.confirm(firstRevision); // false
 *     RevisionOutcome firstOutcome = firstRequest.poll().orElseThrow().outcome(); // SUPERSEDED
 *
 *     boolean latestStillCurrent = tracker.confirm(latestRevision); // true
 *     RevisionOutcome latestOutcome = latestRequest.poll().orElseThrow().outcome(); // CONFIRMED
 * }
 * }</pre>
 *
 * <p>
 * The tracker starts at desired revision 0 with confirmed revision -1, meaning "not confirmed yet." Changing desired
 * state can leave an older revision confirmed; invalidation clears confirmation to -1. Completed handles keep their
 * original result even after newer requests, resets, or closure.
 *
 * <p>
 * The tracker does not perform work, check hardware, store your settings, or stop old work.
 * {@link RevisionOutcome#SUPERSEDED} means an older pending request has been replaced, not that its work was cancelled.
 * {@link RevisionOutcome#CANCELLED} means the tracker was closed while a request was pending. Neither outcome undoes
 * side effects. A path planner's outdated result can be discarded, but an outdated device write or file save may
 * require corrective work to restore the latest desired state.
 *
 * <p>
 * Methods are safe to call from different threads, but a sequence of calls is not one indivisible operation. If
 * multiple threads change desired state, your code must coordinate capturing the payload, advancing its revision, and
 * obtaining its observation so they refer to the same request. Any decision to publish a result or enable output also
 * needs coordination with newer requests; confirmation alone is not an output gate.
 */
public final class RevisionTracker implements AutoCloseable {
    private long desiredRevision;
    private long confirmedRevision = -1;
    private Observation current = new Observation(0);
    private boolean closed;

    /**
     * Starts a new version of the desired state and marks the previous pending request as superseded. Already completed
     * requests keep their results.
     *
     * @return the new revision, or the unchanged revision if the tracker is closed
     */
    public synchronized long advance() {
        if (!closed) {
            finish(RevisionOutcome.SUPERSEDED);
            current = new Observation(++desiredRevision);
        }
        return desiredRevision;
    }

    /**
     * Marks previous confirmation as unreliable and starts a new revision, even if the desired values are unchanged.
     * Existing completed observations keep their historical results.
     *
     * @return the new revision, or the unchanged revision if the tracker is closed
     */
    public synchronized long invalidate() {
        if (!closed) {
            confirmedRevision = -1;
            advance();
        }
        return desiredRevision;
    }

    /** Returns the version of the state currently requested. */
    public synchronized long desiredRevision() {
        return desiredRevision;
    }

    /** Returns the most recently confirmed version, or -1 if there is no reliable confirmation. */
    public synchronized long confirmedRevision() {
        return confirmedRevision;
    }

    /**
     * Returns a nonblocking handle for the current revision. Repeated calls return the same handle until the revision
     * changes. Keep the handle if you need its result later; the tracker itself keeps only the current handle.
     */
    public synchronized RevisionObservation observe() {
        return current;
    }

    /**
     * Records that your application has verified successful completion of work for a revision. The tracker does not perform
     * that verification itself.
     *
     * @param expectedRevision
     *            the revision captured when the work started, not a freshly read desired revision
     * @return true if this revision is still current and the tracker is open; false otherwise
     */
    public synchronized boolean confirm(long expectedRevision) {
        if (closed || desiredRevision != expectedRevision) {
            return false;
        }
        confirmedRevision = desiredRevision;
        finish(RevisionOutcome.CONFIRMED);
        return true;
    }

    /**
     * Marks a pending request as cancelled and prevents further revision changes or confirmations. Completed results remain
     * unchanged. This does not stop any external work.
     */
    @Override
    public synchronized void close() {
        closed = true;
        finish(RevisionOutcome.CANCELLED);
    }

    private void finish(RevisionOutcome outcome) {
        if (current.result.isEmpty()) {
            current.result = Optional.of(new CompletedResult(outcome, current.requestedRevision, confirmedRevision));
        }
    }

    private record CompletedResult(RevisionOutcome outcome, long requestedRevision, long confirmedRevision)
            implements
                RevisionResult {
    }

    private final class Observation implements RevisionObservation {
        private final long requestedRevision;
        private Optional<RevisionResult> result = Optional.empty();

        Observation(long requestedRevision) {
            this.requestedRevision = requestedRevision;
        }

        @Override
        public long requestedRevision() {
            return requestedRevision;
        }

        @Override
        public Optional<RevisionResult> poll() {
            synchronized (RevisionTracker.this) {
                return result;
            }
        }
    }
}
