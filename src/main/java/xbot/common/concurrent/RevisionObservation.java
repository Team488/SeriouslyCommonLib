package xbot.common.concurrent;

import java.util.Optional;

/** Nonblocking observation of one revision. A completed result never changes. */
public interface RevisionObservation {
    long requestedRevision();

    Optional<RevisionResult> poll();
}
