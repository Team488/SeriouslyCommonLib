package xbot.common.command;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.wpilib.simulation.NotifierSim;

import xbot.common.concurrent.BackgroundMaintenanceService;
import xbot.common.concurrent.BackgroundService;
import xbot.common.concurrent.BackgroundServiceRegistry;
import xbot.common.injection.BaseCommonLibTest;
import xbot.common.injection.components.BaseComponent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BaseRobotBackgroundServiceLifecycleTest extends BaseCommonLibTest {
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void robotResourcesAreReleasedWhenBackgroundShutdownFails(boolean failDuringStop) {
        var component = getInjectorComponent();
        var failure = new IllegalStateException("Test background shutdown failure");
        assertTrue(component.backgroundServiceRegistry().register("failing", new BackgroundService() {
            @Override
            public void start() {
            }

            @Override
            public void requestStop() {
                if (failDuringStop) {
                    throw failure;
                }
            }

            @Override
            public void close() {
                if (!failDuringStop) {
                    throw failure;
                }
            }
        }));
        try (var robot = new TestRobot(component, false)) {
            robot.robotInit();
            int notifiersWithRobot = NotifierSim.getNumNotifiers();
            var reported = assertThrows(RuntimeException.class, robot::close);
            assertSame(failure, reported.getCause());
            assertEquals(notifiersWithRobot - 1, NotifierSim.getNumNotifiers());
        }
    }

    @Test
    void servicesStartBeforeSubsystemInitializationAndCloseWithRobot() {
        var component = getInjectorComponent();
        var service = new ConsumerService(component.backgroundServiceRegistry(), "early");
        try (var robot = new TestRobot(component, false) {
            @Override
            protected void initializeSystems() {
                assertTrue(service.worker.isStarted());
                assertEquals(1, service.starts);
            }
        }) {
            assertFalse(service.worker.isStarted());
            robot.robotInit();
            assertTrue(service.worker.isStarted());
        }
        assertFalse(service.worker.isStarted());
        assertEquals(1, service.stops);
        assertEquals(1, service.closes);
    }

    @Test
    void initializationFailureLeavesServicesRunningUntilRobotIsClosed() {
        var component = getInjectorComponent();
        var service = new ConsumerService(component.backgroundServiceRegistry(), "early");
        try (var robot = new TestRobot(component, true)) {
            assertThrows(IllegalStateException.class, robot::startCompetition);
            assertTrue(service.worker.isStarted());
        }
        assertFalse(service.worker.isStarted());
        assertEquals(1, service.closes);
    }

    @Test
    void utilityModePublishesInputsWithoutRunningTheScheduler() {
        var component = getInjectorComponent();
        var service = new ConsumerService(component.backgroundServiceRegistry(), "utility");
        try (var robot = new TestRobot(component, false);
                var scheduler = new XScheduler() {
                    @Override
                    public void run() {
                        throw new AssertionError("Utility mode must not run commands");
                    }
                }) {
            robot.robotInit();
            robot.xScheduler = scheduler;
            robot.utilityPeriodic();
            assertEquals(1, service.frames);
        }
    }

    @Test
    void consumerServicesShareRobotLifecycleWithoutAdditionalHooks() {
        var component = getInjectorComponent();
        var registry = component.backgroundServiceRegistry();
        var early = new ConsumerService(registry, "early");
        ConsumerService[] late = new ConsumerService[1];
        try (var robot = new TestRobot(component, false) {
            @Override
            protected void initializeSystems() {
                assertEquals(1, early.starts);
                super.initializeSystems();
                late[0] = new ConsumerService(registry, "late");
                assertEquals(1, late[0].starts);
            }
        }) {
            assertEquals(0, early.starts);
            robot.robotInit();
            assertEquals("completed", late[0].worker.submit("consumer", this, "job", () -> "completed")
                    .await(Duration.ofSeconds(5)).value());
            robot.utilityPeriodic();
            assertEquals(1, early.frames);
            assertEquals(1, late[0].frames);
        }
        assertEquals(1, early.stops);
        assertEquals(1, late[0].stops);
        assertEquals(1, early.closes);
        assertEquals(1, late[0].closes);
        assertFalse(early.worker.isStarted());
        assertFalse(late[0].worker.isStarted());
    }

    @Test
    void sharedLoopsPublishRegisteredInputsBeforeDevicesAndCommands() {
        var component = getInjectorComponent();
        List<String> order = new ArrayList<>();
        new ConsumerService(component.backgroundServiceRegistry(), "consumer") {
            @Override
            public boolean refreshDataFrame() {
                order.add("background");
                return true;
            }
        };
        try (var scheduler = new XScheduler() {
            @Override
            public void run() {
                order.add("commands");
            }
        }; var robot = new TestRobot(component, false) {
            @Override
            protected void initializeSystems() {
                super.initializeSystems();
                tunableManager = component.tunableManager();
                xScheduler = scheduler;
            }

            @Override
            public void refreshAllDataFrames() {
                order.add("devices");
            }
        }) {
            robot.robotInit();
            robot.disabledPeriodic();
            robot.autonomousPeriodic();
            robot.teleopPeriodic();
            assertEquals(List.of("background", "devices", "commands",
                    "background", "devices", "commands", "background", "devices", "commands"), order);
        }
    }

    private static class ConsumerService implements BackgroundService {
        final BackgroundMaintenanceService worker = new BackgroundMaintenanceService(List.of("consumer"));
        int starts;
        int frames;
        int stops;
        int closes;

        ConsumerService(BackgroundServiceRegistry registry, String name) {
            assertTrue(registry.register(name, this));
        }

        @Override
        public void start() {
            starts++;
            worker.start();
        }

        @Override
        public boolean refreshDataFrame() {
            frames++;
            return true;
        }

        @Override
        public void requestStop() {
            stops++;
            worker.requestStop();
        }

        @Override
        public void close() {
            closes++;
            worker.close();
        }
    }

    private static class TestRobot extends BaseRobot {
        private final BaseComponent component;
        private final boolean failInitialization;

        TestRobot(BaseComponent component, boolean failInitialization) {
            this.component = component;
            this.failInitialization = failInitialization;
        }

        @Override
        public void robotInit() {
            setupInjectionModule();
            initializeBackgroundServices();
            initializeSystems();
        }

        @Override
        protected BaseComponent createDaggerComponent() {
            return component;
        }

        @Override
        protected void initializeSystems() {
            if (failInitialization) {
                throw new IllegalStateException("Test initialization failure");
            }
        }
    }
}
