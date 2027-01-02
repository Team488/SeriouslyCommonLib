package xbot.common.controls.configuration;

/**
 * An immutable result created by the request service. A successful invocation does not imply a successful vendor
 * status.
 *
 * @param <T>
 *            callable return type
 */
public final class CANRequestResult<T> {
    private final CANRequestOutcome outcome;
    private final T value;
    private final Throwable error;
    private final String detail;

    CANRequestResult(CANRequestOutcome outcome, T value, Throwable error, String detail) {
        this.outcome = outcome;
        this.value = value;
        this.error = error;
        this.detail = detail;
    }

    public CANRequestOutcome outcome() {
        return outcome;
    }

    /** Returns the callable's value, which may be null even on success. */
    public T value() {
        return value;
    }

    public Throwable error() {
        return error;
    }

    public String detail() {
        return detail;
    }

    public boolean isSuccess() {
        return outcome == CANRequestOutcome.SUCCESS;
    }
}
