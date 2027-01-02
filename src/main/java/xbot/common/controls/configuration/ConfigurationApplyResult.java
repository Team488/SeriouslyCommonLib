package xbot.common.controls.configuration;

/** Immutable observation of a configuration request. Only library handles create results. */
public final class ConfigurationApplyResult {
    private final ConfigurationApplyOutcome outcome;
    private final long requestedRevision;
    private final long confirmedRevision;
    private final String detail;

    ConfigurationApplyResult(ConfigurationApplyOutcome outcome, long requestedRevision, long confirmedRevision, String detail) {
        this.outcome = outcome;
        this.requestedRevision = requestedRevision;
        this.confirmedRevision = confirmedRevision;
        this.detail = detail;
    }

    public ConfigurationApplyOutcome outcome() {
        return outcome;
    }

    public boolean isApplied() {
        return outcome == ConfigurationApplyOutcome.APPLIED;
    }

    public long requestedRevision() {
        return requestedRevision;
    }

    public long confirmedRevision() {
        return confirmedRevision;
    }

    public String detail() {
        return detail;
    }
}
