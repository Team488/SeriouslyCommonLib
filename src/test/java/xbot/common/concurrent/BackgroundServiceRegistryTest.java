package xbot.common.concurrent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import xbot.common.logging.assertion.LoudRobotAssertionHandler;
import xbot.common.logging.assertion.RobotAssertionManager;
import xbot.common.logging.assertion.SilentRobotAssertionHandler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackgroundServiceRegistryTest {
    private final List<String> diagnostics = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void captureDiagnosticsWithoutThrowing() {
        RobotAssertionManager.configure(new SilentRobotAssertionHandler() {
            @Override
            protected void handlePlatformException(RuntimeException exception) {
                diagnostics.add(exception.getMessage());
            }
        });
    }

    @Test
    void startsLateRegistrationsAndSignalsEveryoneBeforeReverseOrderClosure() {
        List<String> events = new ArrayList<>();
        try (var registry = new BackgroundServiceRegistry()) {
            assertTrue(registry.register("first", new Service("first", events)));
            assertTrue(registry.register("second", new Service("second", events)));
            assertTrue(events.isEmpty());
            assertTrue(registry.start());
            assertTrue(registry.register("late", new Service("late", events)));
            assertTrue(registry.start());
            assertTrue(registry.refreshDataFrame());
            registry.close();
            registry.close();
            assertEquals(List.of("first:start", "second:start", "late:start",
                    "first:frame", "second:frame", "late:frame",
                    "first:stop", "second:stop", "late:stop",
                    "late:close", "second:close", "first:close"), events);
        }
    }

    @Test
    void replaySuppressesStartupButStillPublishesFramesAndClosesServices() {
        List<String> events = new ArrayList<>();
        try (var registry = new BackgroundServiceRegistry()) {
            registry.register("first", new Service("first", events));
            assertTrue(registry.start(false));
            registry.register("late", new Service("late", events));
            assertTrue(registry.start(true), "Repeated startup must not change replay mode");
            assertTrue(registry.refreshDataFrame());
            registry.close();
            assertEquals(List.of("first:frame", "late:frame", "first:stop", "late:stop",
                    "late:close", "first:close"), events);
        }
    }

    @Test
    void invalidRegistrationsPreserveExistingServicesAndReportRejection() {
        List<String> events = new ArrayList<>();
        try (var registry = new BackgroundServiceRegistry()) {
            var original = new Service("original", events);
            assertTrue(registry.register("original", original));
            assertFalse(registry.register("original", new Service("duplicate", events)));
            assertFalse(registry.register("alias", original));
            assertFalse(registry.register("", new Service("invalid", events)));
            assertFalse(registry.register("null", null));
            assertFalse(registry.refreshDataFrame());
            assertTrue(registry.start());
            registry.close();
            assertFalse(registry.register("late", new Service("late", events)));
            assertEquals(5, diagnostics.size());
            assertEquals(List.of("original:start", "original:stop", "original:close"), events);
        }
    }

    @Test
    void foreignThreadCannotRegisterOrRefreshServices() throws Exception {
        List<String> events = new ArrayList<>();
        try (var registry = new BackgroundServiceRegistry(); var executor = Executors.newSingleThreadExecutor()) {
            assertTrue(registry.start());
            var rejected = executor.submit(() -> registry.register("foreign", new Service("foreign", events)));
            assertFalse(rejected.get(5, TimeUnit.SECONDS));
            var refresh = executor.submit(registry::refreshDataFrame);
            assertFalse(refresh.get(5, TimeUnit.SECONDS));
            assertEquals(2, diagnostics.size());
            assertTrue(events.isEmpty());
        }
    }

    @Test
    void startupAndShutdownFailuresDoNotPreventOtherServicesWithSilentPolicy() {
        List<String> events = new ArrayList<>();
        try (var registry = new BackgroundServiceRegistry()) {
            registry.register("failed", new Service("failed", events) {
                @Override
                public void start() {
                    throw new IllegalStateException("startup failed");
                }

                @Override
                public void requestStop() {
                    throw new IllegalStateException("stop failed");
                }
            });
            registry.register("healthy", new Service("healthy", events));
            assertFalse(registry.start());
            assertFalse(registry.start(), "Repeated startup must not conceal a failed service");
            assertTrue(registry.refreshDataFrame());
            registry.close();
            assertEquals(List.of("healthy:start", "healthy:frame", "healthy:stop",
                    "healthy:close", "failed:close"), events);
            assertEquals(2, diagnostics.size());
            assertTrue(diagnostics.get(0).contains("failed during startup"));
            assertTrue(diagnostics.get(1).contains("failed during stop signal"));
        }
    }

    @Test
    void registrationsCreatedDuringStartupStartOnceAndJoinTheNextFrame() {
        List<String> events = new ArrayList<>();
        try (var registry = new BackgroundServiceRegistry()) {
            registry.register("parent", new Service("parent", events) {
                @Override
                public void start() {
                    super.start();
                    assertTrue(registry.register("child", new Service("child", events)));
                }
            });
            assertTrue(registry.start());
            assertTrue(registry.refreshDataFrame());
            assertEquals(List.of("parent:start", "child:start", "parent:frame", "child:frame"), events);
        }
    }

    @Test
    void controlledTestPolicyStillThrowsForInvalidRegistration() {
        List<String> events = new ArrayList<>();
        try (var registry = new BackgroundServiceRegistry()) {
            registry.register("original", new Service("original", events));
            RobotAssertionManager.configure(new LoudRobotAssertionHandler());
            try {
                assertThrows(RuntimeException.class, () -> registry.register("original", new Service("duplicate", events)));
            } finally {
                captureDiagnosticsWithoutThrowing();
            }
            assertTrue(registry.start());
            assertEquals(List.of("original:start"), events);
        }
    }

    private static class Service implements BackgroundService {
        private final String name;
        private final List<String> events;

        Service(String name, List<String> events) {
            this.name = name;
            this.events = events;
        }

        @Override
        public void start() {
            events.add(name + ":start");
        }

        @Override
        public boolean refreshDataFrame() {
            events.add(name + ":frame");
            return true;
        }

        @Override
        public void requestStop() {
            events.add(name + ":stop");
        }

        @Override
        public void close() {
            events.add(name + ":close");
        }
    }
}
