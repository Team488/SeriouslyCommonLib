package xbot.common.telemetry;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.opentelemetry.api.metrics.Meter;
import org.littletonrobotics.junction.LogDataReceiver;
import org.littletonrobotics.junction.LogTable;
import org.littletonrobotics.junction.LogTable.LogValue;

/**
 * Publishes numeric and boolean AdvantageKit values as OpenTelemetry gauges. This only remembers the latest value of
 * each key; the metric reader samples them on its own thread, so nothing here waits on the network.
 */
public class OtelMetricsReceiver implements LogDataReceiver {

    private static final String OUTPUT_PREFIX = "/RealOutputs/";

    private final Meter meter;
    private final List<String> prefixes;
    private final Map<String, Double> latestByName = new ConcurrentHashMap<>();

    OtelMetricsReceiver(Meter meter, List<String> prefixes) {
        this.meter = meter;
        this.prefixes = List.copyOf(prefixes);
    }

    @Override
    public void putTable(LogTable table) {
        for (Map.Entry<String, LogValue> entry : table.getAll(false).entrySet()) {
            if (isAllowed(entry.getKey())) {
                record(entry.getKey(), entry.getValue());
            }
        }
    }

    private boolean isAllowed(String key) {
        for (String prefix : prefixes) {
            if (key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private void record(String key, LogValue value) {
        double number;
        switch (value.type) {
            case Double -> number = value.getDouble();
            case Float -> number = value.getFloat();
            case Integer -> number = value.getInteger();
            case Boolean -> number = value.getBoolean() ? 1 : 0;
            default -> {
                return;
            }
        }

        String name = toMetricName(key);
        if (latestByName.put(name, number) == null) {
            meter.gaugeBuilder(name).buildWithCallback(gauge -> gauge.record(latestByName.get(name)));
        }
    }

    /**
     * Converts an AdvantageKit key such as "/RealOutputs/Drive/Speed" into "robot.Drive.Speed".
     */
    static String toMetricName(String key) {
        String trimmed = key.startsWith(OUTPUT_PREFIX) ? key.substring(OUTPUT_PREFIX.length()) : key.substring(1);
        String name = "robot." + trimmed.replace('/', '.').replaceAll("[^A-Za-z0-9_.-]", "_");
        // OpenTelemetry rejects instrument names longer than 255 characters.
        return name.length() > 255 ? name.substring(0, 255) : name;
    }
}
