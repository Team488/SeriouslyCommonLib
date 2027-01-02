package xbot.common.telemetry;

import java.util.Collection;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;

class StatusTrackingLogExporter implements LogRecordExporter {

    private final LogRecordExporter delegate;
    private final CollectorStatus status;

    StatusTrackingLogExporter(LogRecordExporter delegate, CollectorStatus status) {
        this.delegate = delegate;
        this.status = status;
    }

    @Override
    public CompletableResultCode export(Collection<LogRecordData> logs) {
        return status.track(delegate.export(logs));
    }

    @Override
    public CompletableResultCode flush() {
        return delegate.flush();
    }

    @Override
    public CompletableResultCode shutdown() {
        return delegate.shutdown();
    }
}
