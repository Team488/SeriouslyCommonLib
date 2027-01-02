package xbot.common.controls.configuration;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

import javax.inject.Inject;
import javax.inject.Singleton;

import org.littletonrobotics.junction.Logger;
import org.littletonrobotics.junction.inputs.LoggableInputs;

import xbot.common.advantage.AKitLogger;
import xbot.common.concurrent.BackgroundMaintenanceService;
import xbot.common.concurrent.BackgroundRequestHandle;
import xbot.common.concurrent.BackgroundRequestResult;
import xbot.common.concurrent.BackgroundService;
import xbot.common.concurrent.BackgroundServiceRegistry;
import xbot.common.injection.electrical_contract.CANBusId;
import xbot.common.logging.assertion.RobotAssertionManager;

/**
 * CAN routing, scheduling policy, and loop publication over a generic background maintenance service. Bus lanes are
 * created on their first submission or maintenance registration, including after startup. Callbacks perform one bounded
 * attempt; retry and confirmation policy belongs to each device. Replay consumes device inputs only; live worker
 * diagnostics are recorded as outputs on the robot thread.
 */
@Singleton
public final class AsyncCANRequestService implements BackgroundService {
    public static final int DEFAULT_QUEUE_CAPACITY = BackgroundMaintenanceService.DEFAULT_QUEUE_CAPACITY;
    private static final WorkerSchedulingPolicy.Status PENDING_POLICY = new WorkerSchedulingPolicy.Status(
            "INHERITED", "NOT_STARTED", -1, true, "Worker has not applied its startup policy.");
    private static final WorkerSchedulingPolicy.Status FAILED_POLICY = new WorkerSchedulingPolicy.Status(
            "CUSTOM", "UNVERIFIED_INHERITED", -1, true, "Startup scheduling policy failed; continuing without elevation.");
    private final BackgroundMaintenanceService background;
    private final Capture[] buses = new Capture[6];
    private final WorkerSchedulingPolicy schedulingPolicy;
    private final Thread publicationThread = Thread.currentThread();
    private final boolean replay;
    private final Object configurationLock = new Object();
    private volatile List<ConfigurationRegistration> configurations = List.of();
    private final AKitLogger log;
    private volatile long unavailableRetryNanos = 250_000_000L;

    public AsyncCANRequestService() {
        this(new WorkerSchedulingPolicy());
    }

    public AsyncCANRequestService(WorkerSchedulingPolicy schedulingPolicy) {
        this(DEFAULT_QUEUE_CAPACITY, Duration.ofSeconds(2), schedulingPolicy);
    }

    /** Dagger-created services join BaseRobot's shared lifecycle automatically. */
    @Inject
    public AsyncCANRequestService(WorkerSchedulingPolicy schedulingPolicy, BackgroundServiceRegistry registry) {
        this(schedulingPolicy);
        if (!registry.register("CANRequests", this)) {
            close();
        }
    }

    /**
     * Invalid options produce a closed, rejecting service. Capacity bounds retained nodes per used bus, including parked
     * maintenance registrations, excluding one in-flight one-shot request.
     */
    public AsyncCANRequestService(int capacity, Duration closeTimeout, WorkerSchedulingPolicy schedulingPolicy) {
        this(capacity, closeTimeout, schedulingPolicy, Logger.hasReplaySource());
    }

    /** Replay starts no workers and executes no one-shot callback. */
    public AsyncCANRequestService(int capacity, Duration closeTimeout, WorkerSchedulingPolicy schedulingPolicy, boolean replay) {
        this(capacity, closeTimeout, schedulingPolicy, replay, AKitLogger::new);
    }

    AsyncCANRequestService(int capacity, Duration closeTimeout, WorkerSchedulingPolicy schedulingPolicy, boolean replay,
            Function<String, AKitLogger> loggerFactory) {
        this.schedulingPolicy = schedulingPolicy;
        this.replay = replay;
        log = loggerFactory.apply("AsyncCANRequestWorker/");
        log.setLogLevel(AKitLogger.LogLevel.INFO);
        for (int index = 0; index < buses.length; index++) {
            CANBusId bus = index == 5 ? CANBusId.Canivore : new CANBusId("can_s" + index);
            String name = index == 5 ? "canivore" : bus.id();
            AKitLogger busLog = loggerFactory.apply("AsyncCANRequestWorker/Buses/" + name + "/");
            busLog.setLogLevel(AKitLogger.LogLevel.INFO);
            buses[index] = new Capture(bus, name, busLog);
        }
        background = new BackgroundMaintenanceService(List.of(), capacity, closeTimeout,
                schedulingPolicy == null ? null : this::applyScheduling, !replay);
    }

    public boolean isStarted() {
        return background.isStarted();
    }

    public boolean isReplay() {
        return replay;
    }

    /** Registers one device's loop inputs before workers are given its callback. */
    public boolean registerConfiguration(String key, ConfigurationLoopState state, Consumer<CANConfigurationInputs> capture) {
        synchronized (configurationLock) {
            if (key == null || state == null || capture == null || background.isClosed()) {
                if (state != null && !ownsConfigurationState(state)) {
                    state.close();
                }
                return false;
            }
            boolean owned = ownsConfigurationState(state);
            String logKey = "AsyncCANRequestWorker/Devices/" + key;
            if (!owned && configurations.stream().noneMatch(registration -> registration.key.equals(logKey))) {
                var updated = new ArrayList<>(configurations);
                updated.add(new ConfigurationRegistration(logKey, state, capture));
                configurations = List.copyOf(updated);
                return true;
            }
            if (!owned) {
                state.close();
            }
        }
        RobotAssertionManager.fail("Duplicate CAN configuration input key or state: " + key);
        return false;
    }

    private boolean ownsConfigurationState(ConfigurationLoopState state) {
        return configurations.stream().anyMatch(registration -> registration.state == state);
    }

    /** Captures and logs one frame before robot decisions. Replay loads it without consulting workers. */
    @Override
    public boolean refreshDataFrame() {
        return refreshDataFrame(Logger::processInputs);
    }

    boolean refreshDataFrame(BiConsumer<String, LoggableInputs> processInputs) {
        if (Thread.currentThread() != publicationThread || isWorkerThread() || background.isClosed()) {
            return false;
        }
        var registrations = configurations;
        if (!replay) {
            captureMetrics(System.nanoTime());
            log.record("Running", isStarted());
            log.withLogLevel(AKitLogger.LogLevel.DEBUG, this::recordDebugMetrics);
            for (int index = 0; index < buses.length; index++) {
                buses[index].recordMetrics();
            }
            for (int index = 0; index < registrations.size(); index++) {
                if (background.isClosed()) {
                    return false;
                }
                ConfigurationRegistration registration = registrations.get(index);
                try {
                    registration.capture.accept(registration.state.inputs());
                    registration.state.captureOutcomes();
                } catch (RuntimeException failure) {
                    String detail = "CAN configuration collector failed: " + registration.key;
                    registration.state.captureFailure(detail);
                    RobotAssertionManager.throwException(detail, failure);
                }
            }
        }
        for (int index = 0; index < registrations.size(); index++) {
            if (background.isClosed()) {
                return false;
            }
            ConfigurationRegistration registration = registrations.get(index);
            processInputs.accept(registration.key, registration.state.inputs());
            registration.state.publish();
        }
        return !background.isClosed();
    }

    /** Sets the unavailable-device retry delay before startup, capped at 250 ms. Rejection preserves its prior value. */
    public synchronized boolean setUnavailableRetryDelay(Duration delay) {
        long nanos = durationNanos(delay);
        if (isStarted() || background.isClosed() || nanos <= 0 || nanos > 250_000_000L) {
            RobotAssertionManager.fail("CAN retry delay must be positive, at most 250 ms, and configured before startup");
            return false;
        }
        unavailableRetryNanos = nanos;
        return true;
    }

    public long unavailableRetryDelayNanos() {
        return unavailableRetryNanos;
    }

    /** True on any background maintenance worker, including another bus or service. */
    public static boolean isWorkerThread() {
        return BackgroundMaintenanceService.isWorkerThread();
    }

    /** Starts existing lanes. A newly used bus starts its lane on demand. Requests may be queued before startup. */
    @Override
    public synchronized void start() {
        background.start();
    }

    public <T> CANRequestHandle<T> submit(CANBusId bus, Object owner, String requestKey, Callable<T> oneAttempt) {
        return submit(bus, owner, requestKey, Duration.ZERO, oneAttempt);
    }

    public <T> CANRequestHandle<T> submit(CANBusId bus, Object owner, String requestKey, Duration delay, Callable<T> oneAttempt) {
        String lane = ensureLane(bus, owner != null && requestKey != null && oneAttempt != null && durationNanos(delay) >= 0);
        return new RequestAdapter<>(background.submit(lane, owner, requestKey, delay, oneAttempt));
    }

    public <T> CANRequestHandle<T> submitLatest(CANBusId bus, Object owner, String requestKey, Callable<T> oneAttempt) {
        return submitLatest(bus, owner, requestKey, Duration.ZERO, oneAttempt);
    }

    public <T> CANRequestHandle<T> submitLatest(CANBusId bus, Object owner, String requestKey, Duration delay, Callable<T> oneAttempt) {
        String lane = ensureLane(bus, owner != null && requestKey != null && oneAttempt != null && durationNanos(delay) >= 0);
        return new RequestAdapter<>(background.submitLatest(lane, owner, requestKey, delay, oneAttempt));
    }

    /** Cancels pending one-shot requests and unregisters maintenance owned by this exact object identity. */
    public void cancelPending(CANBusId bus, Object owner) {
        Capture capture = findBus(bus);
        if (capture != null) {
            background.cancelPending(capture.name, owner);
        }
    }

    @FunctionalInterface
    public interface MaintenanceAttempt {
        /** Return -1 to park until wake(), or a nonnegative nanosecond delay for another single attempt. */
        long run() throws Exception;
    }

    /** Retains one initially parked node. Wakes and automatic retries allocate no queue nodes. */
    public MaintenanceRegistration registerMaintenance(CANBusId bus, Object owner, String requestKey, MaintenanceAttempt attempt) {
        return registerMaintenance(bus, owner, requestKey, attempt, null);
    }

    /**
     * The optional closure callback runs once outside service state locks after accepted maintenance is closed. It must be
     * short and nonblocking; invalidate the consumer's lifecycle before disposing callback resources.
     */
    public MaintenanceRegistration registerMaintenance(CANBusId bus, Object owner, String requestKey,
            MaintenanceAttempt attempt, Runnable onClosed) {
        String lane = ensureLane(bus, owner != null && requestKey != null && attempt != null);
        return new MaintenanceRegistration(background.registerMaintenance(lane, owner, requestKey,
                attempt == null ? null : attempt::run, onClosed));
    }

    /** A reusable lifetime adapter. close() never interrupts a running callback. */
    public static final class MaintenanceRegistration implements AutoCloseable {
        private final BackgroundMaintenanceService.MaintenanceRegistration delegate;

        private MaintenanceRegistration(BackgroundMaintenanceService.MaintenanceRegistration delegate) {
            this.delegate = delegate;
        }

        public boolean isAccepted() {
            return delegate.isAccepted();
        }

        public boolean isClosed() {
            return delegate.isClosed();
        }

        /** Promotes delayed work; a wake during execution is retained for another turn. */
        public boolean wake() {
            return delegate.wake();
        }

        public Optional<Throwable> pollFailure() {
            return delegate.pollFailure();
        }

        public boolean isRunning() {
            return delegate.isRunning();
        }

        @Override
        public void close() {
            delegate.close();
        }

        /** Bounded teardown wait. False means callback resources cannot yet be disposed. Worker waits are rejected. */
        public boolean awaitStopped(Duration timeout) {
            return delegate.awaitStopped(timeout);
        }
    }

    /** Signals all lanes and closes loop observers without waiting for workers. */
    @Override
    public void requestStop() {
        background.requestStop();
        List<ConfigurationRegistration> registrations;
        // Include registrations that passed the open check before background shutdown.
        synchronized (configurationLock) {
            registrations = configurations;
        }
        for (var registration : registrations) {
            registration.state.close();
        }
    }

    /** Signals shutdown, then waits within the background service's shared budget. */
    @Override
    public void close() {
        requestStop();
        background.close();
    }

    /** Returns an empty snapshot for a known unused bus without creating its lane. */
    public CANWorkerMetrics getMetrics(CANBusId bus) {
        Capture known = findBus(bus);
        if (known == null) {
            return null;
        }
        Capture snapshot = new Capture(known.bus, known.name, known.log);
        background.captureMetrics(known.name, snapshot, System.nanoTime());
        snapshot.scheduling = known.scheduling;
        return snapshot.snapshot();
    }

    public CANRequestServiceMetrics getMetrics() {
        ArrayList<CANWorkerMetrics> metrics = new ArrayList<>();
        for (int index = 0; index < buses.length; index++) {
            if (buses[index].registered) {
                metrics.add(getMetrics(buses[index].bus));
            }
        }
        return new CANRequestServiceMetrics(isStarted(), background.workerCount(), metrics);
    }

    private void captureMetrics(long now) {
        for (int index = 0; index < buses.length; index++) {
            Capture bus = buses[index];
            background.captureMetrics(bus.name, bus, now);
        }
    }

    private void recordDebugMetrics() {
        log.record("WorkerThreadCount", background.workerCount());
    }

    private synchronized String ensureLane(CANBusId bus, boolean validOperation) {
        Capture capture = findBus(bus);
        if (capture == null) {
            return null;
        }
        if (validOperation && !capture.registered && background.addLane(capture.name)) {
            capture.registered = true;
        }
        return capture.name;
    }

    private Capture findBus(CANBusId bus) {
        for (int index = 0; index < buses.length; index++) {
            if (buses[index].bus.equals(bus)) {
                return buses[index];
            }
        }
        return null;
    }

    private void applyScheduling(String name) {
        for (int index = 0; index < buses.length; index++) {
            Capture bus = buses[index];
            if (bus.name.equals(name)) {
                WorkerSchedulingPolicy.Status applied;
                try {
                    applied = schedulingPolicy.apply(bus.bus);
                } catch (Throwable failure) {
                    applied = FAILED_POLICY;
                }
                bus.scheduling = applied == null ? FAILED_POLICY : applied;
                return;
            }
        }
    }

    private final class RequestAdapter<T> implements CANRequestHandle<T> {
        private final BackgroundRequestHandle<T> delegate;
        private Optional<CANRequestResult<T>> result = Optional.empty();

        RequestAdapter(BackgroundRequestHandle<T> delegate) {
            this.delegate = delegate;
        }

        @Override
        public synchronized Optional<CANRequestResult<T>> poll() {
            if (result.isEmpty()) {
                result = delegate.poll().map(this::convert);
            }
            return result;
        }

        @Override
        public CANRequestResult<T> await(Duration timeout) {
            BackgroundRequestResult<T> waited = delegate.await(timeout);
            synchronized (this) {
                Optional<BackgroundRequestResult<T>> terminal = delegate.poll();
                if (terminal.isPresent() && terminal.get() == waited) {
                    return poll().get();
                }
                return convert(waited);
            }
        }

        private CANRequestResult<T> convert(BackgroundRequestResult<T> value) {
            String detail = switch (value.detail()) {
                case "Invalid lane, identity, operation or delay." -> "Invalid bus, identity, operation or delay.";
                case "Lane queue is full." -> "Bus queue is full.";
                case "Execution is disabled." -> replay ? "Generic callbacks are not executed during replay." : value.detail();
                case "A maintenance worker cannot wait for any background request." -> "A CAN worker cannot wait for any CAN request.";
                default -> value.detail();
            };
            return new CANRequestResult<>(CANRequestOutcome.valueOf(value.outcome().name()), value.value(), value.error(), detail);
        }

        @Override
        public boolean cancel() {
            return delegate.cancel();
        }
    }

    private static long durationNanos(Duration duration) {
        if (duration == null || duration.isNegative()) {
            return -1;
        }
        try {
            return duration.toNanos();
        } catch (ArithmeticException exception) {
            return -1;
        }
    }

    private static double millis(long nanos) {
        return nanos / 1_000_000.0;
    }

    private record ConfigurationRegistration(String key, ConfigurationLoopState state, Consumer<CANConfigurationInputs> capture) {
    }

    private static final class Capture extends BackgroundMaintenanceService.Metrics {
        final CANBusId bus;
        final String name;
        final AKitLogger log;
        volatile boolean registered;
        volatile WorkerSchedulingPolicy.Status scheduling = PENDING_POLICY;
        boolean startupPublished;

        Capture(CANBusId bus, String name, AKitLogger log) {
            this.bus = bus;
            this.name = name;
            this.log = log;
        }

        void recordMetrics() {
            log.record("FailedTotal", failed);
            log.record("RejectedTotal", rejected);
            WorkerSchedulingPolicy.Status status = scheduling;
            log.record("SchedulingDegraded", status.degraded());
            log.record("SchedulingDetail", status.detail());
            log.withLogLevel(AKitLogger.LogLevel.DEBUG, this::recordDebugMetrics);
        }

        private void recordDebugMetrics() {
            log.record("Running", running);
            log.record("Busy", busy);
            log.record("QueueDepth", depth);
            log.record("DelayedQueueDepth", delayed);
            log.record("QueueHighWaterMark", highWater);
            log.record("QueueCapacity", capacity);
            log.record("CurrentRequestOwner", owner);
            log.record("CurrentRequestKey", key);
            log.record("OldestReadyRequestAgeMs", millis(oldest));
            log.record("CurrentRequestAgeMs", millis(currentAge));
            log.record("LastCompletionAgeMs", millis(completionAge));
            WorkerSchedulingPolicy.Status status = scheduling;
            if (!startupPublished && status != PENDING_POLICY) {
                log.record("Startup/AvailableProcessors", Runtime.getRuntime().availableProcessors());
                log.record("Startup/RequestedSchedulingPolicy", status.requestedPolicy());
                log.record("Startup/AppliedSchedulingPolicy", status.appliedPolicy());
                log.record("Startup/EffectiveSchedulingPriority", status.effectivePriority());
                startupPublished = true;
            }
        }

        CANWorkerMetrics snapshot() {
            WorkerSchedulingPolicy.Status status = scheduling;
            return new CANWorkerMetrics(bus, running, busy, depth, delayed, capacity, highWater, failed, rejected,
                    millis(oldest), owner, key, millis(currentAge), millis(completionAge), status.degraded(), status.detail());
        }
    }
}
