package xbot.common.telemetry;

import java.util.Optional;

/**
 * Works out where the robot should send its OpenTelemetry data.
 */
public final class TelemetryEndpoint {

    /** Robot Preference which, when set, replaces the default endpoint. "off" disables export. */
    public static final String PREFERENCE_KEY = "OtelEndpoint";

    public static final String SIMULATION_DEFAULT = "http://localhost:4318";
    public static final String ROBOT_DEFAULT = "http://otel.local:4318";

    private TelemetryEndpoint() {
    }

    /**
     * @param preference
     *            value of the {@link #PREFERENCE_KEY} preference, or an empty string if unset
     * @param isReal
     *            whether this is running on robot hardware
     * @return the OTLP/HTTP base URL, or empty if export is turned off
     */
    public static Optional<String> resolve(String preference, boolean isReal) {
        String value = preference == null ? "" : preference.strip();
        if (value.equalsIgnoreCase("off")) {
            return Optional.empty();
        }
        if (value.isEmpty()) {
            return Optional.of(isReal ? ROBOT_DEFAULT : SIMULATION_DEFAULT);
        }
        if (!value.contains("://")) {
            value = "http://" + value;
        }
        return Optional.of(value.replaceAll("/+$", ""));
    }
}
