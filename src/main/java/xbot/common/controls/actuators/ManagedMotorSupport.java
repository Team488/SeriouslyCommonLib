package xbot.common.controls.actuators;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.wpilib.util.Alert;

import xbot.common.controls.configuration.AsyncCANRequestService;
import xbot.common.controls.configuration.CANConfigurationInputs;
import xbot.common.controls.configuration.CANDeviceConfigurationStatus;
import xbot.common.controls.configuration.ConfigurationApplyHandle;
import xbot.common.controls.configuration.ConfigurationApplyOutcome;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;
import xbot.common.controls.configuration.ConfigurationLoopState;
import xbot.common.controls.configuration.ConfigurationRevisionTracker;
import xbot.common.injection.electrical_contract.CANBusId;
import xbot.common.logging.AlertGroups;
import xbot.common.logging.assertion.RobotAssertionManager;

/**
 * Helps a motor adapter request settings, report when those settings are ready, and close the motor safely. The adapter
 * is the wrapper that robot code calls instead of using the manufacturer's motor API directly. This helper does not
 * choose the settings or send normal power/position commands.
 *
 * <h2>Does robot code need to use this class?</h2> No: this class is for motor-adapter authors. Library users keep
 * using {@link XCANMotorController} and its factories. With {@link xbot.common.command.BaseRobot}, the shared
 * background service is started, refreshed, and closed automatically; users do not add extra background-service hooks.
 *
 * <p>
 * The behavior still matters: setting values requests them, but does not mean the motor has confirmed them. Code that
 * depends on completion can use {@link XCANMotorController#requestApply()} or
 * {@link XCANMotorController#updateConfiguration(MotorConfigurationUpdate, ConfigurationApplyPolicy)} and check the
 * returned handle. {@link XCANMotorController#isReadyForControl()} tells code whether it may send a control command.
 * Commands blocked during startup or recovery are not queued to run later; code must send a fresh command after
 * readiness. Code that manages an adapter's lifetime directly still owns its close call. BaseRobot manages the shared
 * service, not this helper's separate function for releasing the manufacturer's motor object.
 * </p>
 *
 * <h2>Who does what?</h2>
 * <ul>
 * <li>The adapter checks the requested settings and converts them to the manufacturer's format.</li>
 * <li>The <em>backend</em>, an object implementing {@link ManagedMotorConfiguration}, remembers the requested settings
 * and talks to the motor to apply and check them.</li>
 * <li>{@link AsyncCANRequestService} gives the backend time on a <em>background worker</em>: a separate thread that can
 * wait for motor replies while the robot loop continues running.</li>
 * <li>This helper uses {@link ConfigurationLoopState} to give robot code a consistent view of readiness and results. It
 * also manages this motor's background work and its alerts.</li>
 * </ul>
 * The <em>robot loop</em> repeatedly reads inputs, runs commands, and sends outputs. An <em>input frame</em> is the
 * saved set of values used for one pass through that loop. This helper reads the latest frame, rather than asking the
 * worker for values that might change halfway through a loop. It does not create its own worker or start/close the
 * shared service.
 *
 * <h2>What happens after a settings request?</h2>
 * <ol>
 * <li>The adapter calls {@link #effectivePolicy(ConfigurationApplyPolicy)} to decide whether the motor must wait for
 * confirmation before accepting more control commands. Before its first ready input frame, it must wait.</li>
 * <li>The backend saves the requested settings and returns a <em>handle</em>: an object robot code can check for the
 * result. The adapter passes that handle to {@link #observe(ConfigurationApplyHandle, boolean)}. A request that
 * disables control immediately closes the <em>gate</em>, the permission flag adapters check before sending commands.
 * The backend separately makes old motor output neutral and applies the settings.</li>
 * <li>The worker sends and checks settings in the background. Even if it finishes now, this helper's readiness and
 * result do not change until robot code receives another input frame.</li>
 * <li>On the robot thread, the service copies backend values and results into the next frame, logs them, and makes the
 * checked frame available to robot code. That is when a confirmed request can reopen the gate.</li>
 * </ol>
 *
 * <pre>
 * Robot code: request settings, then keep running
 * Background worker: send settings and check the motor's reply
 * Next robot loop: make that result available to robot code
 * </pre>
 *
 * {@link ConfigurationApplyPolicy#CONTINUE_CONTROL} lets an already-ready motor keep receiving commands while new
 * settings are pending. {@link ConfigurationApplyPolicy#DISABLE_UNTIL_CONFIRMED} makes it wait. Reopening the gate does
 * not resend an old command; robot code must send a fresh one. If a newer request replaces an older one, the older
 * result still says {@link ConfigurationApplyOutcome#SUPERSEDED}, even when the newer settings later allow control.
 *
 * <p>
 * During <em>replay</em>, robot code uses input frames from an existing log. The service reads those recorded frames
 * instead of asking the backend for current values or running configuration workers.
 * </p>
 *
 * <h2>When to create and register it</h2> Create this helper while constructing the adapter. Register background work
 * only after the adapter's motor objects and initial requested settings are ready: a running service may start that
 * work before registration returns. Register once during setup, not from several threads or to swap backends later.
 *
 * <p>
 * The adapter uses its command lock to keep requests from running over each other; this helper does not take that lock.
 * Normal motor commands stay on the thread that called the adapter. Reading and recording input frames belongs to the
 * robot thread. The service's function for closing the backend may run on a worker or on the thread shutting it down.
 * Therefore backend {@link ManagedMotorConfiguration#close()} must return quickly, must not wait for motor calls, and
 * must be safe to call more than once.
 * </p>
 *
 * <h2>Why close does not always release the motor immediately</h2> Stopping new work is different from releasing the
 * manufacturer's motor object. {@link #close()} first stops accepting work and wakes code waiting for results. It then
 * stops background work and waits a limited time for the current worker operation to finish. A normal control or
 * position call that started earlier might still be using the motor on another thread, so the backend must also report
 * {@link ManagedMotorConfiguration#closedAndCallersStopped()}.
 *
 * <p>
 * If either kind of work is still running, this helper reports the problem and leaves the motor object open. After the
 * work finishes, the owner must call close again; finishing a worker/control call does not automatically release
 * hardware. Once both checks pass, the cleanup function releases the motor object, once on success. The time limit
 * applies to waiting for the worker, not to the cleanup function itself.
 * </p>
 *
 * <p>
 * A real adapter or replay uses <em>loop-managed mode</em>, meaning readiness and results come from input frames. A
 * standalone mock can turn that mode off and manage its state directly. In that case this helper does not register
 * inputs and returns the original handles. The mock must provide its own readiness/status; this helper's frame-based
 * getters do not automatically read the mock's state.
 * </p>
 */
public final class ManagedMotorSupport implements AutoCloseable {
    private static final AtomicLong NEXT_ALERT_ID = new AtomicLong();
    private final AsyncCANRequestService requests;
    private final ConfigurationLoopState loopState;
    private final boolean loopManaged;
    private final Duration shutdownBudget;
    private ManagedMotorConfiguration configuration;
    private AsyncCANRequestService.MaintenanceRegistration maintenance;
    private Alert configurationAlert;
    private Alert commandAlert;
    private Runnable dispose;
    private String deviceName;
    private boolean disposed;

    /**
     * Creates this motor's result/readiness tracking. It does not register background work or start the service.
     *
     * @param requests
     *            shared service that the robot starts and stops
     * @param loopManaged
     *            true to use recorded input frames; false for a standalone mock that manages its own state
     */
    public ManagedMotorSupport(AsyncCANRequestService requests, boolean loopManaged) {
        this(requests, loopManaged, Duration.ofSeconds(2));
    }

    /** Lets tests shorten the wait for a worker to stop; normal robot code uses the public constructor's time limit. */
    ManagedMotorSupport(AsyncCANRequestService requests, boolean loopManaged, Duration shutdownBudget) {
        this.requests = requests;
        this.loopManaged = loopManaged;
        this.shutdownBudget = shutdownBudget;
        loopState = new ConfigurationLoopState(requests::isReplay, requests::isStarted);
        loopState.inputs().supported = true;
    }

    /**
     * Chooses whether this request must block motor control. Until an input frame first says the motor is ready, every
     * loop-managed request must wait for confirmation. Once the motor has been ready, the caller's policy is kept, even if
     * the motor is now recovering from a reset. The backend and the gate handle that recovery separately.
     *
     * @param policy
     *            policy the caller requested and already checked
     * @return disable-until-confirmed before the first ready frame in loop-managed mode, otherwise the requested policy
     */
    public ConfigurationApplyPolicy effectivePolicy(ConfigurationApplyPolicy policy) {
        return loopManaged && !loopState.hasBeenReady() ? ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED : policy;
    }

    /**
     * Tracks an accepted backend handle so robot code sees its result through an input frame. Each call gets its own
     * request number for replay, even if several calls refer to the same settings version. If this request disables
     * control, the gate closes immediately and stays closed until a later checked frame confirms the settings.
     *
     * <p>
     * Normally use {@link ConfigurationApplyHandle#poll()} to check the result without waiting. A wait with a time limit
     * still needs an input frame to report the result. Waiting on the robot thread can prevent that next frame from being
     * processed, so the wait can time out even after the worker finishes. Timing out does not cancel the settings request
     * or reopen the gate.
     * </p>
     *
     * @param handle
     *            result handle returned by the backend for a settings or confirmation request
     * @param disablesControl
     *            whether tracking this request must immediately block new control commands
     * @return handle whose results come from input frames, or the original handle for a standalone mock
     */
    public ConfigurationApplyHandle observe(ConfigurationApplyHandle handle, boolean disablesControl) {
        ConfigurationApplyHandle observed = loopManaged ? loopState.observe(handle, disablesControl, true) : handle;
        if (disablesControl) {
            stopOutput();
        }
        return observed;
    }

    /**
     * Reports a settings request that was rejected. It does not send the request to the backend, replace the last accepted
     * request, or close the control gate. If the assertion handler logs the problem and returns, this method records the
     * rejected result so replay can show it too. A loud handler throws an exception instead; this method does not catch it.
     *
     * @param detail
     *            explanation of why the request was rejected
     * @param outcome
     *            result type, such as invalid request or unsupported settings
     * @return rejected result through an input frame, or an immediately completed handle for a standalone mock
     */
    public ConfigurationApplyHandle reject(String detail, ConfigurationApplyOutcome outcome) {
        RobotAssertionManager.fail(detail);
        var rejection = ConfigurationRevisionTracker.completed(outcome, detail);
        return loopManaged ? loopState.observe(rejection, false, false) : rejection;
    }

    /**
     * Turns on the command-failure alert, if it exists, and reports why a command is invalid. It sends nothing to the motor
     * and does not change requested settings or readiness. A loud assertion handler may throw; a handler that only logs the
     * problem lets the adapter return without sending the bad command.
     *
     * @param detail
     *            explanation of what is wrong with the command
     */
    public void rejectCommand(String detail) {
        recordCommandStatus(false);
        RobotAssertionManager.fail(detail);
    }

    /**
     * Adds this motor's values to the service's input frames without adding background work. A mock can use this when test
     * code updates its state directly. On the live robot thread, the service calls the collector to copy current values,
     * gathers results, logs the frame, then makes it available to robot code. Replay reads the log instead of calling the
     * collector. This method does nothing in standalone mode.
     *
     * @param name
     *            name used to identify this motor's logged inputs
     * @param collector
     *            function that copies current values quickly, without waiting for or applying motor settings
     */
    public void registerInputs(String name, Consumer<CANConfigurationInputs> collector) {
        if (loopManaged) {
            requests.registerConfiguration(name, loopState, inputs -> {
                boolean wasReady = ready();
                collector.accept(inputs);
                if (wasReady && !inputs.ready) {
                    stopOutput();
                }
            });
        }
    }

    /**
     * Connects a fully built backend to logging and background work, and creates the motor's alerts. Save the initial
     * requested settings first: a running service may call {@link ManagedMotorConfiguration#step()} before this method
     * returns. The backend gets a reusable wake function that asks the service to try its work sooner. Accepted work is
     * woken for its first attempt.
     *
     * <p>
     * When the service closes this work, its closing function only stops accepting new work and releases waiters. It does
     * not release the motor object or wait for a running call. Registering twice reports a problem and keeps the first
     * backend. If the service rejects registration, stored state is closed and the problem is reported, but hardware
     * cleanup is not run automatically. A loud assertion handler can throw in these error cases.
     * </p>
     *
     * @param name
     *            name used to identify this motor's logged inputs
     * @param bus
     *            physical CAN bus used for this motor's background settings work
     * @param owner
     *            object used to identify and cancel this motor's background work, normally the adapter
     * @param deviceName
     *            readable motor name shown in alerts and shutdown messages
     * @param configuration
     *            backend with its motor objects and initial settings ready; its close must return quickly and be safe to
     *            repeat
     * @param dispose
     *            cleanup function that releases the motor object on the thread calling close, after tracked calls finish;
     *            code using the manufacturer's API directly must separately ensure its calls have stopped
     */
    public void registerMaintenance(String name, CANBusId bus, Object owner, String deviceName,
            ManagedMotorConfiguration configuration, Runnable dispose) {
        if (this.configuration != null) {
            RobotAssertionManager.fail("Motor maintenance is already registered");
            return;
        }
        this.configuration = configuration;
        this.dispose = dispose;
        this.deviceName = deviceName;
        String alertId = "ManagedMotor-" + NEXT_ALERT_ID.getAndIncrement();
        configurationAlert = new Alert(AlertGroups.DEVICE_HEALTH, alertId + "-configuration",
                deviceName + " configuration is not confirmed", Alert.Level.HIGH);
        commandAlert = new Alert(AlertGroups.DEVICE_HEALTH, alertId + "-command",
                deviceName + " command failed or was rejected", Alert.Level.HIGH);
        stopOutput();
        registerInputs(name, configuration::captureInputs);
        maintenance = requests.registerMaintenance(bus, owner, "configuration", configuration::step, this::closeLogicalState);
        configuration.setWake(maintenance::wake);
        if (maintenance.isAccepted()) {
            maintenance.wake();
        } else {
            closeLogicalState();
            reportDisposalFailure("maintenance registration rejected: check bus identity, capacity, and service lifecycle");
        }
    }

    /**
     * Asks the backend to confirm the settings it already remembers; it does not introduce new settings or wait for the
     * motor. The startup rule is applied, and the returned handle is tracked through input frames. Receiving a handle does
     * not mean the motor has confirmed the settings.
     *
     * @param policy
     *            whether a motor that has already been ready may keep receiving commands while settings are checked
     * @return tracked result handle, or a reported rejection if the policy is null or no backend is registered
     */
    public ConfigurationApplyHandle requestApply(ConfigurationApplyPolicy policy) {
        if (policy == null) {
            return reject("Configuration policy cannot be null", ConfigurationApplyOutcome.INVALID_REQUEST);
        }
        if (configuration == null) {
            return reject("Motor maintenance is not registered", ConfigurationApplyOutcome.REJECTED);
        }
        ConfigurationApplyPolicy effective = effectivePolicy(policy);
        return observe(configuration.request(effective), effective == ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
    }

    /**
     * Marks the motor's current settings as no longer trusted, while keeping the requested settings for recovery. It closes
     * the gate, asks the backend to recover, and tracks that request. The follow-up request uses continue-control policy
     * because backend recovery already handles stopping old output; tracking it still keeps the gate closed until a checked
     * input frame confirms recovery. Returning from this method does not reopen control. If no backend is registered, the
     * problem is reported without changing state.
     */
    public void invalidateConfiguration() {
        if (configuration == null) {
            RobotAssertionManager.fail("Motor maintenance is not registered");
            return;
        }
        configuration.invalidate();
        observe(configuration.request(ConfigurationApplyPolicy.CONTINUE_CONTROL), true);
    }

    /**
     * Closes the control gate and immediately replaces active output with neutral. It does not mark settings unknown,
     * schedule work, or track a result. A later checked frame can reopen the gate. Replay sends no native requests.
     */
    public void disableControl() {
        if (loopManaged) {
            loopState.disableControl();
        }
        stopOutput();
    }

    private void stopOutput() {
        if (configuration != null && !requests.isReplay()) {
            recordCommandStatus(configuration.stop());
        }
    }

    /**
     * Tells the adapter whether it may send control commands, using the last input frame and this helper's gate/closed
     * state. It does not ask the motor for a fresh value. It can return true while a new continue-control settings request
     * is still pending.
     *
     * @return whether control is allowed; false before the first ready frame or after close
     */
    public boolean ready() {
        return loopState.ready();
    }

    /**
     * Checks whether the last input frame reports the requested settings as confirmed, with no local disabling barrier and
     * no closed state. A new request or worker completion may not appear here until the next frame.
     *
     * @return whether the frame reports confirmed settings and no local disabling barrier
     */
    public boolean synchronizedConfiguration() {
        return loopState.synchronizedConfiguration();
    }

    /**
     * Returns the current frame's configuration details and its message. Revision numbers identify versions of the
     * requested/confirmed settings; the connection generation identifies a recovery period, such as after a reset. These
     * values come from the saved frame, not a fresh conversation with the motor.
     *
     * @return saved configuration details, with synchronization adjusted for the local gate and closed state
     */
    public CANDeviceConfigurationStatus status() {
        return loopState.status();
    }

    /**
     * Reads the health flag saved in the last input frame. A motor can be connected but still waiting for settings, so
     * healthy does not mean ready for control. Closing this helper clears the saved healthy flag.
     *
     * @return saved health flag, without asking the motor for a fresh value
     */
    public boolean healthy() {
        return loopState.inputs().healthy;
    }

    /**
     * Updates the alert for the adapter's last command. An accepted command does not prove the motor moved or its settings
     * were confirmed; replay can accept a command without sending anything to hardware. This method does nothing before
     * background-work registration creates the alert.
     *
     * @param accepted
     *            whether the adapter accepted the command or successfully sent it
     */
    public void recordCommandStatus(boolean accepted) {
        if (commandAlert != null) {
            commandAlert.set(!accepted);
        }
    }

    /**
     * Updates the settings alert from {@link #synchronizedConfiguration()}, normally while the adapter refreshes inputs.
     * The alert means settings are pending or control is blocked, not necessarily that the motor is physically faulty. This
     * method does nothing before background-work registration creates the alert.
     */
    public void updateConfigurationAlert() {
        if (configurationAlert != null) {
            configurationAlert.set(!synchronizedConfiguration());
        }
    }

    /** Stops accepting work and wakes result waiters, without waiting for calls to finish or releasing motor hardware. */
    private void closeLogicalState() {
        if (configuration != null) {
            configuration.close();
        }
        loopState.close();
    }

    /** Shows why cleanup could not proceed, then reports it through the configured assertion handler. */
    private void reportDisposalFailure(String detail) {
        configurationAlert.setText(deviceName + " " + detail);
        configurationAlert.set(true);
        RobotAssertionManager.fail(configurationAlert.getText());
    }

    /**
     * Stops this motor's work, then releases its hardware when nothing tracked is still using it. Call from the thread
     * shutting down the adapter, not from its maintenance worker. First it stops accepting work and wakes result waiters.
     * Then it closes background work and waits up to two seconds in normal robot code for the current worker operation to
     * finish. This helper does not hold its Java lock while waiting.
     *
     * <p>
     * If that worker is still running, or an earlier control/position call is still using the motor, cleanup is postponed.
     * The motor object and alerts stay open. The problem is reported, then this method returns if the assertion handler
     * only logs errors; a loud handler throws instead. It does not add another wait for control/position calls. After the
     * calls finish, the owner must explicitly call close again. Finishing a call does not trigger cleanup.
     * </p>
     *
     * <p>
     * Once both checks pass, the cleanup function runs on the thread calling close, under this helper's Java lock.
     * Successful cleanup is remembered and the alerts are closed, so later closes do not release the motor again. If the
     * cleanup function throws, that exception is passed to the caller and a later close may try the function again. The
     * worker's time limit does not limit how long this cleanup function can take. Without a maintenance registration, only
     * stored state is closed; no cleanup function runs. This method never closes the shared request service.
     * </p>
     */
    @Override
    public void close() {
        closeLogicalState();
        if (maintenance == null) {
            return;
        }
        maintenance.close();
        if (!maintenance.awaitStopped(shutdownBudget)) {
            reportDisposalFailure("worker has not stopped; native hardware disposal deferred");
            return;
        }
        if (!configuration.closedAndCallersStopped()) {
            reportDisposalFailure("caller operation is still running; native hardware disposal deferred");
            return;
        }
        synchronized (this) {
            if (!disposed) {
                dispose.run();
                disposed = true;
                configurationAlert.close();
                commandAlert.close();
            }
        }
    }
}
