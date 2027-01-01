package xbot.common.controls.configuration;

/** Explicitly requested status snapshot. Readiness is a separate motor-specific property. */
public record CANDeviceConfigurationStatus(boolean supported, long desiredRevision, long confirmedRevision,
        long connectionGeneration, boolean synchronizedConfiguration, String detail) {
}
