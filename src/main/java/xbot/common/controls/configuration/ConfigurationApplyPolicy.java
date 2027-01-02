package xbot.common.controls.configuration;

/** Whether an already-ready motor may continue receiving commands during an update. */
public enum ConfigurationApplyPolicy {
    CONTINUE_CONTROL,
    DISABLE_UNTIL_CONFIRMED
}
