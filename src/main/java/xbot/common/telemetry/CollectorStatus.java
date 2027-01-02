package xbot.common.telemetry;

import io.opentelemetry.sdk.common.CompletableResultCode;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Reports when the collector stops or starts accepting data, instead of on every failed export. Running without a
 * collector is normal, for example in a simulator where nobody started one.
 */
class CollectorStatus {

    private static final Logger log = LogManager.getLogger(CollectorStatus.class);

    private final String endpoint;
    private boolean reachable = true;

    CollectorStatus(String endpoint) {
        this.endpoint = endpoint;
    }

    CompletableResultCode track(CompletableResultCode result) {
        return result.whenComplete(() -> update(result.isSuccess()));
    }

    private synchronized void update(boolean success) {
        if (success == reachable) {
            return;
        }
        reachable = success;
        if (success) {
            log.info("Telemetry collector at {} is reachable again.", endpoint);
        } else {
            log.warn("Telemetry collector at {} is unreachable; telemetry is being dropped. Robot code is unaffected.",
                    endpoint);
        }
    }

    synchronized boolean isReachable() {
        return reachable;
    }
}
