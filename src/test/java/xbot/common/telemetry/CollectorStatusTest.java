package xbot.common.telemetry;

import io.opentelemetry.sdk.common.CompletableResultCode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class CollectorStatusTest {

    @Test
    public void followsTheResultOfTheLatestExport() {
        var status = new CollectorStatus("http://localhost:4318");

        status.track(CompletableResultCode.ofFailure());
        assertFalse(status.isReachable());

        var pending = new CompletableResultCode();
        status.track(pending);
        assertFalse(status.isReachable());

        pending.succeed();
        assertTrue(status.isReachable());
    }
}
