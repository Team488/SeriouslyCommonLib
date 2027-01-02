package xbot.common.concurrent;

/**
 * Immutable outcome of a background submission. SUCCESS means the callback returned normally, not that its value proves
 * application-level success. Only the service constructs results.
 *
 * @param <T>
 *            callback return type
 */
public final class BackgroundRequestResult<T> {
    private final BackgroundRequestOutcome outcome;
    private final T value;
    private final Throwable error;
    private final String detail;

    BackgroundRequestResult(BackgroundRequestOutcome outcome, T value, Throwable error, String detail) {
        this.outcome = outcome;
        this.value = value;
        this.error = error;
        this.detail = detail;
    }

    public BackgroundRequestOutcome outcome() {
        return outcome;
    }

    /** The callback's value, which may be null even on success. */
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
        return outcome == BackgroundRequestOutcome.SUCCESS;
    }
}
