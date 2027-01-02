package xbot.common.controls.configuration;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.inject.Inject;
import javax.inject.Singleton;

import org.junit.jupiter.api.Test;

import xbot.common.injection.electrical_contract.CANBusId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises the guide's request and reusable-maintenance examples without a native device. */
class CANRequestServiceUsageTest {
    @Test
    void documentedRequestsAndMaintenanceUseTheSharedBusWorker() throws InterruptedException {
        var timeout = Duration.ofSeconds(5);
        try (var requests = new AsyncCANRequestService(128, timeout, new WorkerSchedulingPolicy(), false)) {
            var reader = new DeviceReadService(requests);
            var version = reader.requestVersion(() -> "test-version");
            var attempts = new AtomicInteger();
            var finished = new CountDownLatch(1);
            try (var registration = reader.registerSettingsAttempt(() -> {
                if (attempts.incrementAndGet() < 2) {
                    return 0;
                }
                finished.countDown();
                return -1;
            })) {
                assertTrue(registration.isAccepted());
                requests.start();
                assertTrue(version.await(timeout).isSuccess());
                assertEquals("test-version", version.poll().orElseThrow().value());
                assertTrue(finished.await(5, TimeUnit.SECONDS));
                assertEquals(2, attempts.get());
                registration.close();
                assertTrue(registration.awaitStopped(timeout));
            }
        }
    }

    @Singleton
    static final class DeviceReadService {
        private final AsyncCANRequestService requests;

        @Inject
        public DeviceReadService(AsyncCANRequestService requests) {
            this.requests = requests;
        }

        public CANRequestHandle<String> requestVersion(Callable<String> readOnce) {
            return requests.submit(CANBusId.Canivore, this, "version", readOnce);
        }

        public AsyncCANRequestService.MaintenanceRegistration registerSettingsAttempt(
                AsyncCANRequestService.MaintenanceAttempt attempt) {
            var registration = requests.registerMaintenance(
                    CANBusId.Canivore, this, "settings", attempt);
            if (registration.isAccepted()) {
                registration.wake();
            }
            return registration;
        }
    }
}
