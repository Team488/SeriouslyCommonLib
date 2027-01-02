package xbot.common.concurrent;

/** Immutable historical result produced by a tracker, not a view of its current state. */
public interface RevisionResult {
    RevisionOutcome outcome();

    long requestedRevision();

    long confirmedRevision();
}
