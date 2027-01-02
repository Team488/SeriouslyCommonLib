package xbot.common.command;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import xbot.common.controls.configuration.ConfigurationLoopState;
import xbot.common.injection.BaseCommonLibTest;
import xbot.common.injection.components.BaseComponent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BaseRobotCANLifecycleTest extends BaseCommonLibTest {
    @ParameterizedTest
    @CsvSource({ "true, false", "false, false", "true, true" })
    void earlyAndLazyServicesShareStartupAndExplicitTeardown(boolean earlyInjection, boolean initializationFailure) {
        var component = getInjectorComponent();
        if (earlyInjection) {
            assertFalse(component.asyncCANRequestService().isStarted());
        }
        try (var robot = new TestRobot(component, initializationFailure)) {
            if (initializationFailure) {
                assertThrows(IllegalStateException.class, robot::startCompetition);
            } else {
                robot.robotInit();
            }
            assertTrue(robot.sawStartedService);
            assertTrue(component.asyncCANRequestService().isStarted());
        }
        assertFalse(component.asyncCANRequestService().isStarted());
    }

    @Test
    void utilityModePublishesCANInputsWithoutRunningTheScheduler() {
        var service = getInjectorComponent().asyncCANRequestService();
        var state = new ConfigurationLoopState(service::isReplay, service::isStarted);
        int[] captures = { 0 };
        service.registerConfiguration("Utility", state, inputs -> captures[0]++);
        try (var robot = new TestRobot(getInjectorComponent(), false);
                var scheduler = new XScheduler() {
                    @Override
                    public void run() {
                        throw new AssertionError("Utility mode must not run commands");
                    }
                }) {
            robot.robotInit();
            robot.xScheduler = scheduler;
            robot.utilityPeriodic();
            assertEquals(1, captures[0]);
        }
    }

    private static class TestRobot extends BaseRobot {
        private final BaseComponent component;
        private final boolean failInitialization;
        boolean sawStartedService;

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
            sawStartedService = component.asyncCANRequestService().isStarted();
            if (failInitialization) {
                throw new IllegalStateException("Test initialization failure");
            }
        }
    }
}
