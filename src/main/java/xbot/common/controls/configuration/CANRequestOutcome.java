package xbot.common.controls.configuration;

/** Execution-layer outcomes, independent of any vendor's returned status. */
public enum CANRequestOutcome {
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
