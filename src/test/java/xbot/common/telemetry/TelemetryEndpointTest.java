package xbot.common.telemetry;

import java.util.Optional;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class TelemetryEndpointTest {

    @Test
    public void defaultsDependOnWhereTheCodeRuns() {
        assertEquals(Optional.of(TelemetryEndpoint.SIMULATION_DEFAULT), TelemetryEndpoint.resolve("", false));
        assertEquals(Optional.of(TelemetryEndpoint.ROBOT_DEFAULT), TelemetryEndpoint.resolve("", true));
    }

    @Test
    public void preferenceOverridesTheDefault() {
        assertEquals(Optional.of("http://10.4.88.20:4318"), TelemetryEndpoint.resolve(" 10.4.88.20:4318/ ", true));
        assertEquals(Optional.of("https://example.local"), TelemetryEndpoint.resolve("https://example.local", false));
    }

    @Test
    public void offDisablesExport() {
        assertEquals(Optional.empty(), TelemetryEndpoint.resolve("OFF", true));
    }
}
