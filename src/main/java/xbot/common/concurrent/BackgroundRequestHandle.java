package xbot.common.concurrent;

import java.time.Duration;
import java.util.Optional;

/** Stable observer of one submission. Polling is nonblocking; a timeout never cancels work. */
public interface BackgroundRequestHandle<T> {
    Optional<BackgroundRequestResult<T>> poll();

    /** Waits within a finite budget. Calls from any background maintenance worker are rejected to prevent deadlock. */
    BackgroundRequestResult<T> await(Duration timeout);

    /** Cancels only queued work, not a callback that has already started. */
    boolean cancel();
}
