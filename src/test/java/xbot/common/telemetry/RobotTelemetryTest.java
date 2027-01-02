package xbot.common.telemetry;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import io.opentelemetry.instrumentation.log4j.appender.v2_17.OpenTelemetryAppender;
import io.opentelemetry.sdk.testing.exporter.InMemoryLogRecordExporter;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricExporter;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;
import org.littletonrobotics.junction.LogTable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class RobotTelemetryTest {

    @Test
    public void exportsLog4jMessages() {
        var logs = InMemoryLogRecordExporter.create();
        try (var telemetry = new RobotTelemetry(logs, InMemoryMetricExporter.create(), 488, false)) {
            OpenTelemetryAppender.install(telemetry.getSdk());
            LogManager.getLogger(RobotTelemetryTest.class).info("hello collector");
            telemetry.getSdk().getSdkLoggerProvider().forceFlush().join(5, java.util.concurrent.TimeUnit.SECONDS);

            assertTrue(logs.getFinishedLogRecordItems().stream()
                    .anyMatch(record -> "hello collector".equals(record.getBodyValue().asString())));
        }
    }

    @Test
    public void exportsAllowedNumericValuesAsGauges() {
        var metrics = InMemoryMetricExporter.create();
        try (var telemetry = new RobotTelemetry(InMemoryLogRecordExporter.create(), metrics, 488, false)) {
            var receiver = telemetry.createMetricsReceiver(List.of("/RealOutputs/Drive/", "/SystemStats/"));
            var table = new LogTable(0);
            table.put("RealOutputs/Drive/Speed", 2.5);
            table.put("RealOutputs/Drive/Enabled", true);
            table.put("RealOutputs/Drive/Name", "text is skipped");
            table.put("RealOutputs/Arm/Angle", 90.0);
            table.put("SystemStats/BatteryVoltage", 12.0);
            receiver.putTable(table);
            table.put("RealOutputs/Drive/Speed", 3.5);
            receiver.putTable(table);
            telemetry.getSdk().getSdkMeterProvider().forceFlush().join(5, java.util.concurrent.TimeUnit.SECONDS);

            Map<String, Double> values = metrics.getFinishedMetricItems().stream().collect(Collectors.toMap(
                    metric -> metric.getName(),
                    metric -> metric.getDoubleGaugeData().getPoints().iterator().next().getValue(),
                    (first, second) -> second));
            assertEquals(
                    Map.of("robot.Drive.Speed", 3.5, "robot.Drive.Enabled", 1.0, "robot.SystemStats.BatteryVoltage", 12.0),
                    values);
        }
    }
}
