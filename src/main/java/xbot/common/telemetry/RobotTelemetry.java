package xbot.common.telemetry;

import java.time.Duration;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.instrumentation.log4j.appender.v2_17.OpenTelemetryAppender;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;

/**
 * Owns the OpenTelemetry SDK for a running robot. Everything is exported from background threads with bounded queues,
 * so a missing or slow collector loses telemetry rather than delaying the robot loop.
 */
public class RobotTelemetry implements AutoCloseable {

    private static final Duration EXPORT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration METRIC_INTERVAL = Duration.ofSeconds(1);

    // The SDK prints a warning or stack trace for every failed export; CollectorStatus reports instead. Held in
    // fields because java.util.logging only keeps weak references to loggers.
    private static final Logger exporterLog = Logger.getLogger("io.opentelemetry.exporter");
    private static final Logger metricReaderLog = Logger.getLogger("io.opentelemetry.sdk.metrics.export.PeriodicMetricReader");

    private final OpenTelemetrySdk sdk;

    RobotTelemetry(LogRecordExporter logExporter, MetricExporter metricExporter, int teamNumber, boolean isReal) {
        Resource resource = Resource.getDefault().merge(Resource.create(Attributes.of(
                AttributeKey.stringKey("service.name"), "robot",
                AttributeKey.stringKey("team.number"), Integer.toString(teamNumber),
                AttributeKey.stringKey("robot.mode"), isReal ? "real" : "simulation")));

        sdk = OpenTelemetrySdk.builder()
                .setLoggerProvider(SdkLoggerProvider.builder()
                        .setResource(resource)
                        .addLogRecordProcessor(BatchLogRecordProcessor.builder(logExporter).build())
                        .build())
                .setMeterProvider(SdkMeterProvider.builder()
                        .setResource(resource)
                        .registerMetricReader(PeriodicMetricReader.builder(metricExporter)
                                .setInterval(METRIC_INTERVAL)
                                .build())
                        .build())
                .build();
    }

    /**
     * Starts exporting to an OTLP/HTTP collector and connects the Log4j appender to it.
     *
     * @param endpoint
     *            base URL of the collector, such as http://localhost:4318
     */
    public static RobotTelemetry start(String endpoint, int teamNumber, boolean isReal) {
        exporterLog.setLevel(Level.OFF);
        metricReaderLog.setLevel(Level.SEVERE);
        var status = new CollectorStatus(endpoint);
        // No retries: with no collector they only pile up, and the WPILOG remains the full record.
        var logExporter = OtlpHttpLogRecordExporter.builder()
                .setEndpoint(endpoint + "/v1/logs")
                .setTimeout(EXPORT_TIMEOUT)
                .setRetryPolicy(null)
                .build();
        var metricExporter = OtlpHttpMetricExporter.builder()
                .setEndpoint(endpoint + "/v1/metrics")
                .setTimeout(EXPORT_TIMEOUT)
                .setRetryPolicy(null)
                .build();
        var telemetry = new RobotTelemetry(
                new StatusTrackingLogExporter(logExporter, status),
                new StatusTrackingMetricExporter(metricExporter, status),
                teamNumber, isReal);
        OpenTelemetryAppender.install(telemetry.sdk);
        return telemetry;
    }

    /**
     * @param prefixes
     *            AdvantageKit log key prefixes to export as metrics
     * @return a receiver to register with AdvantageKit's Logger
     */
    public OtelMetricsReceiver createMetricsReceiver(List<String> prefixes) {
        return new OtelMetricsReceiver(sdk.getMeter("xbot.common"), prefixes);
    }

    OpenTelemetrySdk getSdk() {
        return sdk;
    }

    @Override
    public void close() {
        sdk.close();
    }
}
