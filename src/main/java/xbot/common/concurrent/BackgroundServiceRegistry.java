package xbot.common.concurrent;

import java.util.ArrayList;

import javax.inject.Inject;
import javax.inject.Singleton;

import xbot.common.logging.assertion.RobotAssertionManager;

/**
 * Owns startup, robot-loop publication, and shutdown for registered background services.
 *
 * <p>
 * Inject this singleton into a service and register it at the end of its constructor. BaseRobot starts the registry
 * before constructing subsystems, refreshes it before device and command processing, and closes it when the robot
 * closes. A service constructed later starts immediately when registered. Consumers do not add lifecycle hooks to their
 * robots.
 *
 * <pre>{@code
 * public final class SettingsService {
 *     private final BackgroundMaintenanceService worker = new BackgroundMaintenanceService(List.of("settings"));
 *
 *     @Inject
 *     public SettingsService(BackgroundServiceRegistry registry) {
 *         if (!registry.register("Settings", worker)) {
 *             worker.close();
 *         }
 *     }
 * }
 * }</pre>
 *
 * <p>
 * Register the service object itself instead of its worker if it also implements BackgroundService to publish inputs or
 * manage other resources. Do not register both: each service instance and name can have only one owner here. Registry
 * methods and service constructors run on the thread that constructs the registry, normally the robot thread.
 * Background callbacks must not register services or invoke registry lifecycle methods. Dagger only constructs classes
 * that something requests; inject your service into an existing subsystem or other object created by the robot so its
 * constructor runs. Merely declaring an injectable class does not register it.
 *
 * <p>
 * Startup can disable background execution for replay while still publishing recorded input frames. A service must keep
 * constructors free of live work and use recorded inputs in its publication method when replaying. Registration order
 * determines startup and publication order. Shutdown first signals every service, then closes them in reverse
 * registration order. Closing is explicit, not automatic when initialization fails or competition exits.
 *
 * <p>
 * Invalid registration reports through RobotAssertionManager and leaves existing registrations unchanged. A failed
 * startup reports failure and retains that service only for shutdown; other services continue when the assertion policy
 * permits it. The controlled-test assertion policy can intentionally throw instead.
 */
@Singleton
public final class BackgroundServiceRegistry implements AutoCloseable {
    private final Thread ownerThread = Thread.currentThread();
    private final ArrayList<Entry> entries = new ArrayList<>();
    private boolean started;
    private boolean executionEnabled;
    private boolean closed;
    private boolean startupSucceeded = true;

    @Inject
    public BackgroundServiceRegistry() {
    }

    /**
     * Transfers lifecycle ownership to the registry. If already started, starts this service immediately in live mode. A
     * failed startup remains owned for shutdown but returns false; structural rejection does not transfer ownership.
     */
    public boolean register(String name, BackgroundService service) {
        if (!checkOwnerThread()) {
            return false;
        }
        if (closed || name == null || name.isBlank() || service == null) {
            RobotAssertionManager.fail("Background service registration requires an open registry, a name, and a service");
            return false;
        }
        for (int index = 0; index < entries.size(); index++) {
            Entry entry = entries.get(index);
            if (entry.name.equals(name) || entry.service == service) {
                RobotAssertionManager.fail("Duplicate background service registration: " + name);
                return false;
            }
        }
        Entry entry = new Entry(name, service);
        entries.add(entry);
        return !started || startEntry(entry);
    }

    /** Starts registered services for live execution. */
    public boolean start() {
        return start(true);
    }

    /**
     * Starts the registry once. False disables worker startup, including later registrations, but allows input refresh.
     * Calling this again does not change the chosen mode or restart services.
     *
     * @return false on a rejected lifecycle call or a service startup failure
     */
    public boolean start(boolean enableExecution) {
        if (!checkOwnerThread()) {
            return false;
        }
        if (closed) {
            RobotAssertionManager.fail("Cannot start a closed background service registry");
            return false;
        }
        if (started) {
            return startupSucceeded;
        }
        executionEnabled = enableExecution;
        started = true;
        int count = entries.size();
        boolean success = true;
        for (int index = 0; index < count; index++) {
            if (closed) {
                return false;
            }
            success &= startEntry(entries.get(index));
        }
        return success && startupSucceeded;
    }

    /** Publishes inputs without running commands. A service registered during publication joins the next frame. */
    public boolean refreshDataFrame() {
        if (!checkOwnerThread() || !started || closed) {
            return false;
        }
        int count = entries.size();
        boolean success = true;
        for (int index = 0; index < count; index++) {
            if (closed) {
                return false;
            }
            Entry entry = entries.get(index);
            if (entry.failedStartup) {
                continue;
            }
            try {
                success &= entry.service.refreshDataFrame();
            } catch (RuntimeException failure) {
                reportFailure(entry, "input publication", failure);
                success = false;
            }
        }
        return success;
    }

    /** Signals all services first, then closes them in reverse order. Repeated closure is harmless. */
    @Override
    public void close() {
        if (!checkOwnerThread() || closed) {
            return;
        }
        closed = true;
        for (int index = 0; index < entries.size(); index++) {
            Entry entry = entries.get(index);
            try {
                entry.service.requestStop();
            } catch (RuntimeException failure) {
                reportFailure(entry, "stop signal", failure);
            }
        }
        for (int index = entries.size() - 1; index >= 0; index--) {
            Entry entry = entries.get(index);
            try {
                entry.service.close();
            } catch (RuntimeException failure) {
                reportFailure(entry, "shutdown", failure);
            }
        }
    }

    private boolean startEntry(Entry entry) {
        if (!executionEnabled) {
            return true;
        }
        try {
            entry.service.start();
            return true;
        } catch (RuntimeException failure) {
            entry.failedStartup = true;
            startupSucceeded = false;
            reportFailure(entry, "startup", failure);
            return false;
        }
    }

    private boolean checkOwnerThread() {
        if (Thread.currentThread() != ownerThread || BackgroundMaintenanceService.isWorkerThread()) {
            RobotAssertionManager.fail("Background service registry lifecycle belongs to its construction thread");
            return false;
        }
        return true;
    }

    private static void reportFailure(Entry entry, String operation, RuntimeException failure) {
        RobotAssertionManager.throwException("Background service " + entry.name + " failed during " + operation, failure);
    }

    private static final class Entry {
        final String name;
        final BackgroundService service;
        boolean failedStartup;

        Entry(String name, BackgroundService service) {
            this.name = name;
            this.service = service;
        }
    }
}
