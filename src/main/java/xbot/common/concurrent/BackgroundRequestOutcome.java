package xbot.common.concurrent;

/** Execution outcomes, separate from whether the returned value satisfies the application's requirements. */
public enum BackgroundRequestOutcome {
    SUCCESS,
    FAILED,
    REJECTED,
    CANCELLED,
    SUPERSEDED,
    TIMED_OUT,
    INTERRUPTED,
    WORKER_WAIT_REJECTED,
    NOT_STARTED,
    INVALID_REQUEST
}
