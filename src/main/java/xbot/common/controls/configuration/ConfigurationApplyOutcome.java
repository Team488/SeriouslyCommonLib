package xbot.common.controls.configuration;

/** Confirmation outcomes, distinct from accepting a request into a worker queue. */
public enum ConfigurationApplyOutcome {
    APPLIED, TIMED_OUT, SUPERSEDED, INTERRUPTED, REJECTED, CANCELLED, UNSUPPORTED, INVALID_REQUEST, FAILED
}
