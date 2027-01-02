package xbot.common.controls.configuration;

import java.time.Duration;
import java.util.Optional;

/** A single submission's stable observer; a timed-out wait does not cancel its operation. */
public interface CANRequestHandle<T> {
    Optional<CANRequestResult<T>> poll();

    CANRequestResult<T> await(Duration timeout);

    /** Cancels only a pending operation, never an in-flight native call. */
    boolean cancel();
}
