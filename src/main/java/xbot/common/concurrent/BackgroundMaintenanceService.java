package xbot.common.concurrent;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * Runs bounded background work in independent, named lanes. Each lane has one worker thread and a fixed number of queue
 * slots. Work in one lane does not wait for a blocked callback in another lane.
 *
 * <p>
 * Use this for device maintenance, settings synchronization, or other background work where each callback performs one
 * finite attempt. The service does not make slow work instantaneous: callbacks still share CPU and native resources.
 * Keep normal robot control and logging on their owning thread.
 *
 * <p>
 * Call {@link #submit(String, Object, String, Callable)} for one operation, or register reusable maintenance for
 * repeated reconciliation. A maintenance callback returns -1 to park until explicitly woken, or a nonnegative delay in
 * nanoseconds before its next turn. Ready owners take turns fairly within each lane. A retained maintenance
 * registration occupies a queue slot even while parked, but wakes and automatic retries create no new queue nodes.
 *
 * <pre>{@code
 * try (var service = new BackgroundMaintenanceService(List.of("settings", "vision"))) {
 *     Object owner = new Object();
 *     var request = service.submit("settings", owner, "save", () -> "saved");
 *     service.start();
 *     request.poll().ifPresent(result -> {
 *         // Inspect the outcome and value on the calling thread.
 *     });
 * }
 * }</pre>
 *
 * <p>
 * Owners are compared by object identity, not equals(). Keys distinguish jobs belonging to one owner. submitLatest
 * replaces only queued one-shot work with the same owner and key; it does not cancel work already running or replace
 * maintenance registrations. Invalid submissions and full queues return explicit rejection results.
 *
 * <p>
 * Polling never waits. Explicit waits have a finite budget and are prohibited from every maintenance worker, including
 * workers belonging to a different instance. Timeouts do not cancel work. Closing signals all lanes first, then waits
 * within one shared shutdown budget; it never interrupts a running callback. Close maintenance registrations and check
 * awaitStopped before disposing resources used by those callbacks.
 *
 * <p>
 * Methods are safe for concurrent submission. No service state lock is held while user callbacks run. This component
 * has no hardware, replay, or telemetry dependencies; adapters provide those policies.
 *
 * <p>
 * The constructor's names create the initial lanes without starting them. Pass an empty list to start with none, then
 * call {@link #addLane(String)} before submitting to a new name. New lanes can also be added after startup; querying
 * metrics never creates one.
 */
public final class BackgroundMaintenanceService implements BackgroundService {
    public static final int DEFAULT_QUEUE_CAPACITY = 128;
    private static final long DEFAULT_CLOSE_NANOS = Duration.ofSeconds(2).toNanos();
    private volatile Lane[] lanes;
    private final int capacity;
    private final Consumer<String> workerStartup;
    private final long closeNanos;
    private volatile boolean started;
    private volatile boolean closed;
    private final boolean executionEnabled;

    public BackgroundMaintenanceService(List<String> laneNames) {
        this(laneNames, DEFAULT_QUEUE_CAPACITY, Duration.ofNanos(DEFAULT_CLOSE_NANOS), ignored -> {
        }, true);
    }

    /**
     * Explicit construction seam for tests and deployment policy. Invalid options produce a closed, rejecting service.
     * Capacity bounds retained nodes per lane, including parked maintenance registrations, excluding one in-flight generic
     * request. Maintenance registration is an initialization operation, not a retry operation.
     *
     * @param laneNames
     *            unique, nonblank initial lane names; an empty list creates no lanes
     * @param capacity
     *            maximum retained queue nodes in each lane
     * @param closeTimeout
     *            total finite shutdown waiting budget across all workers
     * @param workerStartup
     *            hook called once on each worker before work begins; exceptions are captured in metrics
     * @param executionEnabled
     *            false disables worker startup and rejects one-shot submissions, for offline adapters
     */
    public BackgroundMaintenanceService(List<String> laneNames, int capacity, Duration closeTimeout,
            Consumer<String> workerStartup, boolean executionEnabled) {
        long requestedClose = durationNanos(closeTimeout);
        List<String> names = laneNames == null ? new ArrayList<>() : new ArrayList<>(laneNames);
        boolean valid = capacity > 0 && requestedClose >= 0 && workerStartup != null && laneNames != null;
        for (int index = 0; index < names.size(); index++) {
            String name = names.get(index);
            if (name == null || name.isBlank() || names.indexOf(name) != index) {
                valid = false;
            }
        }
        this.workerStartup = workerStartup;
        this.capacity = Math.max(1, capacity);
        closeNanos = Math.max(0, requestedClose);
        closed = !valid;
        this.executionEnabled = executionEnabled;
        lanes = new Lane[valid ? names.size() : 0];
        for (int index = 0; index < lanes.length; index++) {
            lanes[index] = new Lane(names.get(index), capacity);
        }
    }

    public boolean isStarted() {
        return started && !closed;
    }

    public boolean isClosed() {
        return closed;
    }

    /**
     * Adds a named lane if it does not exist, starting its worker immediately if the service is already running. Invalid
     * names and a closed service return false. Adding an existing lane is harmless.
     */
    public synchronized boolean addLane(String name) {
        if (closed || name == null || name.isBlank()) {
            return false;
        }
        if (findLane(name) != null) {
            return true;
        }
        Lane lane = new Lane(name, capacity);
        Lane[] expanded = Arrays.copyOf(lanes, lanes.length + 1);
        expanded[lanes.length] = lane;
        lanes = expanded;
        if (started) {
            lane.thread.start();
        }
        return true;
    }

    /** True on every instance's worker, including a different lane or service. */
    public static boolean isWorkerThread() {
        return Thread.currentThread() instanceof WorkerThread;
    }

    /** Starts every lane before returning; requests may also be queued before startup. */
    @Override
    public synchronized void start() {
        if (started || closed || !executionEnabled) {
            return;
        }
        started = true;
        for (int index = 0; index < lanes.length; index++) {
            lanes[index].thread.start();
        }
    }

    public <T> BackgroundRequestHandle<T> submit(String laneName, Object owner, String requestKey, Callable<T> oneAttempt) {
        return submit(laneName, owner, requestKey, Duration.ZERO, oneAttempt);
    }

    public <T> BackgroundRequestHandle<T> submit(String laneName, Object owner, String requestKey, Duration delay,
            Callable<T> oneAttempt) {
        return enqueue(laneName, owner, requestKey, delay, oneAttempt, false);
    }

    public <T> BackgroundRequestHandle<T> submitLatest(String laneName, Object owner, String requestKey, Callable<T> oneAttempt) {
        return submitLatest(laneName, owner, requestKey, Duration.ZERO, oneAttempt);
    }

    public <T> BackgroundRequestHandle<T> submitLatest(String laneName, Object owner, String requestKey, Duration delay,
            Callable<T> oneAttempt) {
        return enqueue(laneName, owner, requestKey, delay, oneAttempt, true);
    }

    private <T> BackgroundRequestHandle<T> enqueue(String laneName, Object owner, String key, Duration delay, Callable<T> attempt,
            boolean latest) {
        Lane lane = findLane(laneName);
        Request<T> request = new Request<>(lane, owner, key, attempt);
        long delayNanos = durationNanos(delay);
        boolean validIdentity = laneName != null && !laneName.isBlank() && owner != null && key != null;
        boolean validOperation = attempt != null && delayNanos >= 0;
        if (lane == null && closed && validIdentity && validOperation) {
            request.finish(BackgroundRequestOutcome.REJECTED, null, null, "Service is closed.");
            return request;
        }
        boolean invalidIdentity = lane == null || owner == null || key == null;
        if (invalidIdentity || attempt == null || delayNanos < 0) {
            request.finish(BackgroundRequestOutcome.INVALID_REQUEST, null, null, "Invalid lane, identity, operation or delay.");
            return request;
        }
        synchronized (lane) {
            lane.submitted++;
            if (closed || !executionEnabled) {
                lane.rejected++;
                request.finish(BackgroundRequestOutcome.REJECTED, null, null,
                        executionEnabled ? "Service is closed." : "Execution is disabled.");
                return request;
            }
            int slot = -1;
            for (int index = 0; index < lane.nodes.length; index++) {
                Node pending = lane.nodes[index];
                if (pending == null) {
                    if (slot < 0) {
                        slot = index;
                    }
                } else if (latest && pending instanceof Request<?> previous && previous.owner == owner
                        && previous.key.equals(key)) {
                    slot = index;
                    previous.finish(BackgroundRequestOutcome.SUPERSEDED, null, null, "Replaced while pending.");
                    lane.releaseOwner(previous.ownerSlot);
                    lane.nodes[index] = null;
                    lane.superseded++;
                    break;
                }
            }
            if (slot < 0) {
                lane.rejected++;
                request.finish(BackgroundRequestOutcome.REJECTED, null, null, "Lane queue is full.");
                return request;
            }
            request.ownerSlot = lane.acquireOwner(owner);
            request.due = System.nanoTime() + delayNanos;
            request.sequence = ++lane.sequence;
            lane.nodes[slot] = request;
            lane.updateHighWater();
        }
        LockSupport.unpark(lane.thread);
        return request;
    }

    /** Cancels pending generic requests and unregisters maintenance owned by this exact object identity. */
    public void cancelPending(String laneName, Object owner) {
        Lane lane = findLane(laneName);
        if (lane == null || owner == null) {
            return;
        }
        synchronized (lane) {
            for (int index = 0; index < lane.nodes.length; index++) {
                Node node = lane.nodes[index];
                if (node != null && node.owner == owner) {
                    lane.cancelNode(index, node);
                }
            }
        }
        lane.fireClosedRegistrations();
        LockSupport.unpark(lane.thread);
    }

    @FunctionalInterface
    public interface MaintenanceAttempt {
        /** Return -1 to park until wake(), or a nonnegative nanosecond delay for another single attempt. */
        long run() throws Exception;
    }

    /**
     * Creates one retained node, initially parked. Repeated wakes/retries allocate no request, handle or queue node.
     * Duplicate owner/key registrations are rejected; generic requests have a separate coalescing namespace.
     */
    public MaintenanceRegistration registerMaintenance(String laneName, Object owner, String requestKey,
            MaintenanceAttempt attempt) {
        return registerMaintenance(laneName, owner, requestKey, attempt, null);
    }

    /**
     * The optional closure callback runs exactly once outside service state monitors when an accepted registration is
     * closed or cancelled, including service shutdown. It must be short and nonblocking. An already running native attempt
     * may still complete; the callback should close the consumer's lifecycle/generation before resources are disposed.
     */
    public MaintenanceRegistration registerMaintenance(String laneName, Object owner, String requestKey,
            MaintenanceAttempt attempt, Runnable onClosed) {
        Lane lane = findLane(laneName);
        MaintenanceRegistration registration = new MaintenanceRegistration(lane, owner, requestKey, attempt, onClosed);
        if (lane == null || owner == null || requestKey == null || attempt == null) {
            return registration;
        }
        synchronized (lane) {
            lane.submitted++;
            if (closed) {
                lane.rejected++;
                return registration;
            }
            int empty = -1;
            for (int index = 0; index < lane.nodes.length; index++) {
                Node node = lane.nodes[index];
                if (node == null) {
                    empty = index;
                } else if (node instanceof MaintenanceRegistration && node.owner == owner && node.key.equals(requestKey)) {
                    lane.rejected++;
                    return registration;
                }
            }
            if (empty < 0) {
                lane.rejected++;
                return registration;
            }
            registration.ownerSlot = lane.acquireOwner(owner);
            registration.accepted = true;
            registration.registrationClosed = false;
            lane.nodes[empty] = registration;
        }
        return registration;
    }

    /** A reusable, bounded-lifetime scheduling resource. close() never interrupts an in-flight native operation. */
    public final class MaintenanceRegistration extends Node implements AutoCloseable {
        private final MaintenanceAttempt attempt;
        private final Runnable onClosed;
        private boolean accepted;
        private boolean registrationClosed = true;
        private boolean scheduled;
        private boolean executing;
        private boolean wakeDuringRun;
        private boolean closureDelivered;
        private boolean closureRunning;
        private Optional<Throwable> failure = Optional.empty();

        private MaintenanceRegistration(Lane lane, Object owner, String key, MaintenanceAttempt attempt, Runnable onClosed) {
            super(lane, owner, key);
            this.attempt = attempt;
            this.onClosed = onClosed;
        }

        public boolean isAccepted() {
            return accepted;
        }

        public boolean isClosed() {
            if (lane == null) {
                return true;
            }
            synchronized (lane) {
                return registrationClosed;
            }
        }

        /** Promotes delayed work immediately; a wake racing with a running attempt is retained. */
        public boolean wake() {
            if (lane == null) {
                return false;
            }
            synchronized (lane) {
                if (registrationClosed || closed) {
                    return false;
                }
                if (executing) {
                    wakeDuringRun = true;
                } else if (!scheduled || due - System.nanoTime() > 0) {
                    due = System.nanoTime();
                    sequence = ++lane.sequence;
                    scheduled = true;
                    lane.updateHighWater();
                }
            }
            LockSupport.unpark(lane.thread);
            return true;
        }

        /** Cached failure observation; an exception parks this registration until an explicit wake. */
        public Optional<Throwable> pollFailure() {
            if (lane == null) {
                return Optional.empty();
            }
            synchronized (lane) {
                return failure;
            }
        }

        public boolean isRunning() {
            if (lane == null) {
                return false;
            }
            synchronized (lane) {
                return executing;
            }
        }

        @Override
        public void close() {
            if (lane == null) {
                return;
            }
            synchronized (lane) {
                for (int index = 0; index < lane.nodes.length; index++) {
                    if (lane.nodes[index] == this) {
                        lane.cancelNode(index, this);
                        break;
                    }
                }
            }
            fireClosed();
            LockSupport.unpark(lane.thread);
        }

        private void fireClosed() {
            synchronized (lane) {
                if (!accepted || !registrationClosed || closureDelivered) {
                    return;
                }
                closureDelivered = true;
                closureRunning = true;
            }
            try {
                if (onClosed != null) {
                    onClosed.run();
                }
            } catch (Throwable exception) {
                synchronized (lane) {
                    failure = Optional.of(exception);
                }
            } finally {
                synchronized (lane) {
                    closureRunning = false;
                    if (!executing) {
                        lane.removeRegistration(this);
                    }
                    lane.notifyAll();
                }
            }
        }

        /**
         * Explicit bounded teardown wait after close(). False means callback resources must not yet be disposed. No maintenance
         * worker may wait on this or another registration.
         */
        public boolean awaitStopped(Duration timeout) {
            long nanos = durationNanos(timeout);
            if (isWorkerThread() || nanos < 0) {
                return false;
            }
            if (lane == null) {
                return true;
            }
            long start = System.nanoTime();
            synchronized (lane) {
                while (executing || closureRunning) {
                    long remaining = nanos - (System.nanoTime() - start);
                    if (remaining <= 0) {
                        return false;
                    }
                    try {
                        lane.wait(remaining / 1_000_000, (int) (remaining % 1_000_000));
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                return true;
            }
        }

        @Override
        boolean ready() {
            return scheduled;
        }

        @Override
        void invoke() throws Exception {
            retryDelay = attempt.run();
        }
    }

    /**
     * Stops accepting work, signals every lane, cancels queued work, and delivers closure callbacks without joining
     * workers. Adapters can close their observers afterward, then call close() for the bounded worker wait.
     */
    @Override
    public void requestStop() {
        synchronized (this) {
            closed = true;
            for (int index = 0; index < lanes.length; index++) {
                Lane lane = lanes[index];
                synchronized (lane) {
                    lane.stopping = true;
                    for (int slot = 0; slot < lane.nodes.length; slot++) {
                        if (lane.nodes[slot] != null) {
                            lane.cancelNode(slot, lane.nodes[slot]);
                        }
                    }
                }
                LockSupport.unpark(lane.thread);
            }
        }
        for (int index = 0; index < lanes.length; index++) {
            lanes[index].fireClosedRegistrations();
        }
    }

    /** Signals shutdown, then waits within the configured total budget. Worker callers only signal. */
    @Override
    public void close() {
        requestStop();
        if (isWorkerThread()) {
            return;
        }
        long start = System.nanoTime();
        for (int index = 0; index < lanes.length; index++) {
            long remaining = closeNanos - (System.nanoTime() - start);
            if (remaining <= 0) {
                break;
            }
            try {
                lanes[index].thread.join(remaining / 1_000_000, (int) (remaining % 1_000_000));
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    public Metrics getMetrics(String laneName) {
        Lane lane = findLane(laneName);
        if (lane == null) {
            return null;
        }
        synchronized (lane) {
            Metrics capture = new Metrics();
            lane.capture(capture, System.nanoTime());
            return capture;
        }
    }

    public int workerCount() {
        int live = 0;
        for (int index = 0; index < lanes.length; index++) {
            live += lanes[index].thread.isAlive() ? 1 : 0;
        }
        return live;
    }

    public int laneCount() {
        return lanes.length;
    }

    /** Captures a lane under its state lock into reusable storage. Unknown lanes and null storage return false. */
    public boolean captureMetrics(String name, Metrics target, long now) {
        Lane lane = findLane(name);
        if (lane == null || target == null) {
            return false;
        }
        synchronized (lane) {
            lane.capture(target, now);
        }
        return true;
    }

    private Lane findLane(String laneName) {
        if (laneName != null) {
            for (int index = 0; index < lanes.length; index++) {
                if (lanes[index].name.equals(laneName)) {
                    return lanes[index];
                }
            }
        }
        return null;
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

    private abstract static class Node {
        final Lane lane;
        final Object owner;
        final String key;
        Owner ownerSlot;
        long due;
        long sequence;
        long retryDelay = -1;

        Node(Lane lane, Object owner, String key) {
            this.lane = lane;
            this.owner = owner;
            this.key = key;
        }

        boolean ready() {
            return true;
        }

        abstract void invoke() throws Exception;
    }

    private final class Request<T> extends Node implements BackgroundRequestHandle<T> {
        private final Callable<T> callable;
        private volatile Optional<BackgroundRequestResult<T>> result = Optional.empty();
        private T returned;

        Request(Lane lane, Object owner, String key, Callable<T> callable) {
            super(lane, owner, key);
            this.callable = callable;
        }

        @Override
        public Optional<BackgroundRequestResult<T>> poll() {
            return result;
        }

        synchronized void finish(BackgroundRequestOutcome outcome, T value, Throwable error, String detail) {
            if (result.isEmpty()) {
                result = Optional.of(new BackgroundRequestResult<>(outcome, value, error, detail));
                notifyAll();
            }
        }

        @Override
        public BackgroundRequestResult<T> await(Duration timeout) {
            long budget = durationNanos(timeout);
            if (budget < 0) {
                return new BackgroundRequestResult<>(BackgroundRequestOutcome.INVALID_REQUEST, null, null, "Invalid finite timeout.");
            }
            if (isWorkerThread()) {
                return new BackgroundRequestResult<>(BackgroundRequestOutcome.WORKER_WAIT_REJECTED, null, null,
                        "A maintenance worker cannot wait for any background request.");
            }
            if (!started && result.isEmpty()) {
                return new BackgroundRequestResult<>(BackgroundRequestOutcome.NOT_STARTED, null, null, "Service has not started.");
            }
            long start = System.nanoTime();
            synchronized (this) {
                while (result.isEmpty()) {
                    long remaining = budget - (System.nanoTime() - start);
                    if (remaining <= 0) {
                        return new BackgroundRequestResult<>(BackgroundRequestOutcome.TIMED_OUT, null, null,
                                "Wait expired; the operation remains pending.");
                    }
                    try {
                        wait(remaining / 1_000_000, (int) (remaining % 1_000_000));
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        return new BackgroundRequestResult<>(BackgroundRequestOutcome.INTERRUPTED, null, exception,
                                "Wait interrupted; the operation remains pending.");
                    }
                }
                return result.get();
            }
        }

        @Override
        public boolean cancel() {
            if (lane == null) {
                return false;
            }
            synchronized (lane) {
                for (int index = 0; index < lane.nodes.length; index++) {
                    if (lane.nodes[index] == this) {
                        lane.cancelNode(index, this);
                        LockSupport.unpark(lane.thread);
                        return true;
                    }
                }
                return false;
            }
        }

        @Override
        void invoke() throws Exception {
            returned = callable.call();
        }

        void complete(Throwable error) {
            finish(error == null ? BackgroundRequestOutcome.SUCCESS : BackgroundRequestOutcome.FAILED, returned, error,
                    error == null ? "" : "Callable threw; inspect error().");
        }
    }

    private static final class Owner {
        Object identity;
        String label = "";
        int references;
        long lastTurn;
    }

    private static final class WorkerThread extends Thread {
        WorkerThread(Runnable runnable, String name) {
            super(runnable, name);
            setDaemon(true);
        }
    }

    private final class Lane implements Runnable {
        final String name;
        final Node[] nodes;
        final Owner[] owners;
        final WorkerThread thread;
        boolean stopping;
        long sequence;
        long turn;
        Node current;
        long currentStart;
        long lastCompletion;
        long submitted;
        long began;
        long completed;
        long failed;
        long rejected;
        long cancelled;
        long superseded;
        int highWater;
        long lastWait;
        long totalWait;
        long maxWait;
        long lastExecution;
        long busyNanos;
        long maxExecution;
        Throwable startupFailure;

        Lane(String name, int capacity) {
            this.name = name;
            nodes = new Node[capacity];
            owners = new Owner[capacity + 1];
            for (int index = 0; index < owners.length; index++) {
                owners[index] = new Owner();
            }
            thread = new WorkerThread(this, "BackgroundMaintenance-" + name);
        }

        Owner acquireOwner(Object identity) {
            Owner free = null;
            for (int index = 0; index < owners.length; index++) {
                Owner owner = owners[index];
                if (owner.identity == identity) {
                    owner.references++;
                    return owner;
                }
                if (owner.references == 0) {
                    free = owner;
                }
            }
            free.identity = identity;
            free.label = identity.getClass().getSimpleName();
            free.references = 1;
            free.lastTurn = turn;
            return free;
        }

        void releaseOwner(Owner owner) {
            if (--owner.references == 0) {
                owner.identity = null;
                owner.label = "";
            }
        }

        void updateHighWater() {
            int depth = 0;
            for (int index = 0; index < nodes.length; index++) {
                depth += nodes[index] != null && nodes[index].ready() ? 1 : 0;
            }
            highWater = Math.max(highWater, depth);
        }

        void cancelNode(int slot, Node node) {
            if (node instanceof MaintenanceRegistration maintenance) {
                if (!maintenance.registrationClosed) {
                    maintenance.registrationClosed = true;
                    maintenance.scheduled = false;
                    cancelled++;
                }
                return;
            } else if (node instanceof Request<?> request) {
                request.finish(BackgroundRequestOutcome.CANCELLED, null, null, "Cancelled before execution.");
                cancelled++;
            }
            nodes[slot] = null;
            releaseOwner(node.ownerSlot);
        }

        void fireClosedRegistrations() {
            for (int index = 0; index < nodes.length; index++) {
                MaintenanceRegistration registration;
                synchronized (this) {
                    registration = nodes[index] instanceof MaintenanceRegistration maintenance ? maintenance : null;
                }
                if (registration != null) {
                    registration.fireClosed();
                }
            }
        }

        void removeRegistration(MaintenanceRegistration registration) {
            for (int index = 0; index < nodes.length; index++) {
                if (nodes[index] == registration) {
                    nodes[index] = null;
                    releaseOwner(registration.ownerSlot);
                    return;
                }
            }
        }

        @Override
        public void run() {
            try {
                workerStartup.accept(name);
            } catch (Throwable failure) {
                synchronized (this) {
                    startupFailure = failure;
                }
            }
            while (true) {
                Node selected = null;
                long waitNanos = Long.MAX_VALUE;
                synchronized (this) {
                    if (stopping) {
                        return;
                    }
                    long now = System.nanoTime();
                    int selectedSlot = -1;
                    for (int index = 0; index < nodes.length; index++) {
                        Node candidate = nodes[index];
                        if (candidate == null || !candidate.ready()) {
                            continue;
                        }
                        long remaining = candidate.due - now;
                        if (remaining > 0) {
                            waitNanos = Math.min(waitNanos, remaining);
                        } else if (selected == null || candidate.ownerSlot.lastTurn < selected.ownerSlot.lastTurn
                                || (candidate.ownerSlot.lastTurn == selected.ownerSlot.lastTurn
                                        && candidate.sequence < selected.sequence)) {
                            selected = candidate;
                            selectedSlot = index;
                        }
                    }
                    if (selected != null) {
                        selected.ownerSlot.lastTurn = ++turn;
                        if (selected instanceof MaintenanceRegistration maintenance) {
                            maintenance.scheduled = false;
                            maintenance.executing = true;
                            maintenance.wakeDuringRun = false;
                        } else {
                            nodes[selectedSlot] = null;
                        }
                        current = selected;
                        currentStart = now;
                        lastWait = Math.max(0, now - selected.due);
                        totalWait += lastWait;
                        maxWait = Math.max(maxWait, lastWait);
                        began++;
                    }
                }
                if (selected == null) {
                    if (waitNanos == Long.MAX_VALUE) {
                        LockSupport.park(this);
                    } else {
                        LockSupport.parkNanos(this, waitNanos);
                    }
                    // Interrupts are not cancellation; clear them to avoid an accidental busy-spin.
                    Thread.interrupted();
                    continue;
                }
                Throwable error = null;
                selected.retryDelay = -1;
                try {
                    selected.invoke();
                } catch (Throwable failure) {
                    error = failure;
                }
                synchronized (this) {
                    long now = System.nanoTime();
                    lastExecution = Math.max(0, now - currentStart);
                    busyNanos += lastExecution;
                    maxExecution = Math.max(maxExecution, lastExecution);
                    lastCompletion = now;
                    if (error == null) {
                        completed++;
                    } else {
                        failed++;
                    }
                    current = null;
                    if (selected instanceof MaintenanceRegistration maintenance) {
                        maintenance.executing = false;
                        if (error != null) {
                            maintenance.failure = Optional.of(error);
                        }
                        if (maintenance.registrationClosed) {
                            if (maintenance.closureDelivered && !maintenance.closureRunning) {
                                removeRegistration(maintenance);
                            }
                        } else if (maintenance.wakeDuringRun || (error == null && maintenance.retryDelay >= 0)) {
                            maintenance.due = now + (maintenance.wakeDuringRun ? 0 : maintenance.retryDelay);
                            maintenance.sequence = ++sequence;
                            maintenance.scheduled = true;
                            updateHighWater();
                        }
                        notifyAll();
                    } else if (selected instanceof Request<?> request) {
                        request.complete(error);
                        releaseOwner(request.ownerSlot);
                    }
                }
            }
        }

        void capture(Metrics target, long now) {
            target.running = thread.isAlive() && !stopping;
            target.busy = current != null;
            target.depth = 0;
            target.ready = 0;
            target.delayed = 0;
            target.oldest = 0;
            for (int index = 0; index < nodes.length; index++) {
                Node node = nodes[index];
                if (node != null && node.ready()) {
                    target.depth++;
                    if (node.due - now > 0) {
                        target.delayed++;
                    } else {
                        target.ready++;
                        target.oldest = Math.max(target.oldest, now - node.due);
                    }
                }
            }
            target.highWater = highWater;
            target.capacity = nodes.length;
            target.submitted = submitted;
            target.began = began;
            target.completed = completed;
            target.failed = failed;
            target.rejected = rejected;
            target.cancelled = cancelled;
            target.superseded = superseded;
            target.owner = current == null ? "" : current.ownerSlot.label;
            target.key = current == null ? "" : current.key;
            target.currentAge = current == null ? 0 : Math.max(0, now - currentStart);
            target.completionAge = lastCompletion == 0 ? 0 : Math.max(0, now - lastCompletion);
            target.lastWait = lastWait;
            target.meanWait = began == 0 ? 0 : (double) totalWait / began;
            target.maxWait = maxWait;
            target.lastExecution = lastExecution;
            target.meanExecution = completed + failed == 0 ? 0 : (double) busyNanos / (completed + failed);
            target.maxExecution = maxExecution;
            target.busyNanos = busyNanos + target.currentAge;
            target.startupFailure = startupFailure;
        }
    }

    /**
     * Reusable capture storage, detached from service state. Fields may be changed by its owner for logging or replay;
     * changing them never changes the worker. Times are in nanoseconds, including mean durations. Busy time includes
     * waiting inside callbacks and is not a CPU measurement. Use one capture buffer per publication thread.
     */
    public static class Metrics {
        public boolean running;
        public boolean busy;
        public int depth;
        public int ready;
        public int delayed;
        public int highWater;
        public int capacity;
        public long submitted;
        public long began;
        public long completed;
        public long failed;
        public long rejected;
        public long cancelled;
        public long superseded;
        public long oldest;
        public String owner = "";
        public String key = "";
        public long currentAge;
        public long completionAge;
        public long lastWait;
        public double meanWait;
        public long maxWait;
        public long lastExecution;
        public double meanExecution;
        public long maxExecution;
        public long busyNanos;
        public Throwable startupFailure;
    }
}
