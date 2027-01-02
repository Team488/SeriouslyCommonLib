package xbot.common.concurrent;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import javax.inject.Inject;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackgroundServicesDocumentationTest {
    @Test
    void reportPreviewExampleUsesSnapshotsLatestRequestsAndRegistryLifecycle() {
        try (var registry = new BackgroundServiceRegistry()) {
            var service = new ReportPreviewService(registry);
            var older = service.requestPreview(List.of("old"));
            List<String> lines = new ArrayList<>(List.of("Drive ready", "Vision ready"));
            var latest = service.requestPreview(lines);
            lines.add("Later edit");
            assertEquals(BackgroundRequestOutcome.SUPERSEDED, older.poll().orElseThrow().outcome());
            assertTrue(registry.start());
            var result = latest.await(Duration.ofSeconds(5));
            assertTrue(result.isSuccess());
            assertEquals("Drive ready" + System.lineSeparator() + "Vision ready", result.value());
            assertTrue(registry.refreshDataFrame());
            registry.close();
            assertFalse(service.worker.isStarted());
            assertEquals(BackgroundRequestOutcome.REJECTED,
                    service.requestPreview(List.of("closed")).poll().orElseThrow().outcome());
        }
    }

    static final class ReportPreviewService {
        private final BackgroundMaintenanceService worker = new BackgroundMaintenanceService(List.of("reports"));

        @Inject
        public ReportPreviewService(BackgroundServiceRegistry registry) {
            if (!registry.register("ReportPreview", worker)) {
                worker.close();
            }
        }

        public BackgroundRequestHandle<String> requestPreview(List<String> lines) {
            List<String> snapshot = List.copyOf(lines);
            return worker.submitLatest("reports", this, "preview",
                    () -> String.join(System.lineSeparator(), snapshot));
        }
    }
}
