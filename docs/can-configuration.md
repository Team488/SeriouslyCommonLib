# Using asynchronous CAN configuration

The library supports managed configuration for **TalonFX**, **SparkMax**, and the test mock.
Other adapters explicitly report managed confirmation as unsupported and keep
their existing convenience-setter behavior.

Start with [the plain-language design explanation](can-configuration-design.md).
For the shared lifecycle and worker concepts, see
[Background services](background-services.md).
In short: the robot loop records settings without waiting for CAN replies.
A separate worker confirms them while the loop continues. Motion commands still
belong in normal robot code, not in the configuration worker.

## Everyday use

Existing setters remain available:

```java
motor.setPidDirectly(desiredPid, 0);
motor.setPowerRange(-0.5, 0.5);
```

For managed adapters, returning means the settings were requested, **not confirmed**.
Do not rebuild the same update every periodic call. Set it when it changes.
The library's normal tunable checks avoid creating updates for unchanged values,
including while a motor is offline.

Initial PID/feedforward gains for **every supported slot** and the output range
are captured during managed motor construction. Without supplied values or
tunables, gains are zero and the power range is -1 to 1. They are confirmed before
first readiness. Setters called before that point replace the same desired
settings and are treated as disabling requests, even with `CONTINUE_CONTROL`.

## Submit one tracked update

Imports for these examples:

```java
import java.time.Duration;
import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.configuration.ConfigurationApplyHandle;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;
```

Keep a `ConfigurationApplyHandle pendingConfiguration` field in your subsystem.
Submit all related settings as one immutable update:

```java
pendingConfiguration = motor.updateConfiguration(
        MotorConfigurationUpdate.builder()
                .withPid(0, desiredPid)
                .withPowerRange(-0.5, 0.5)
                .build(),
        ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
```

The builder copies mutable output configuration when `build()` is called.
Unspecified fields keep their previous desired values; they do not become
firmware defaults. The controller validates the whole update before accepting
any changes. Invalid settings report through `RobotAssertionManager` and leave
previous valid desired state and the control gate unchanged if reporting returns.
Controlled tests can intentionally use the throwing assertion policy.

Choose `CONTINUE_CONTROL` for ordinary live changes that can safely happen while
an already-ready motor continues running. Choose `DISABLE_UNTIL_CONFIRMED` for
changes that require it held neutral. A live change cannot bypass an earlier
disabling barrier. TalonFX supports PID slots 0 through 2; SparkMax supports 0 through 3.

Atomic acceptance is not an atomic hardware transaction: affected groups reach
the controller in separate turns. Use the disabling policy if intermediate
hardware settings must not be used for motion.

## Poll during normal periodic code

```java
if (pendingConfiguration != null) {
    var result = pendingConfiguration.poll();
    if (result.isPresent()) {
        if (result.get().isApplied()) {
            // Configuration confirmed; a later fresh motor call may pass.
        } else {
            // Report the outcome and do not assume these settings are active.
        }
        pendingConfiguration = null; // Handle the completed outcome once.
    }
}
```

An empty result means pending. A confirmed handle is a historical result for its
revision, not a permanent promise that the device has never reset since.
Check `isReadyForControl()` when deciding whether to start a new action.
Managed results become visible only at input-frame boundaries. `requestedRevision()`
is -1 until the first frame associates the handle with its recorded revision.
Stable caller-order request IDs keep that association correct across recovery.

| Outcome | What application code should do |
| --- | --- |
| `APPLIED` | Requested revision confirmed. Use current readiness for motion decisions. |
| `SUPERSEDED` | A newer change replaced this pending revision; follow its handle. |
| `TIMED_OUT` | This wait ended; reconciliation continues. Do not assume cancellation or readiness. |
| `INTERRUPTED` | Stop the waiting activity; interrupt status is preserved and reconciliation continues. |
| `INVALID_REQUEST` | Fix the update or timeout; do not treat it as accepted configuration. |
| `REJECTED` | Service/caller conditions prevent the operation, such as a worker attempting to wait. |
| `CANCELLED` | Device/service closed; do not retry against the closed instance. |
| `UNSUPPORTED` | This adapter has no managed confirmation support. Use its existing supported behavior. |
| `FAILED` | Treat as non-success and inspect diagnostics; do not assume hardware state. |

## Explicit bounded waiting

```java
var result = pendingConfiguration.await(Duration.ofMillis(250));
if (!result.isApplied()) {
    return; // Do not take an action requiring confirmed settings.
}
```

**This pauses the calling thread.** Calling it from the robot loop deliberately
spends loop time and can cause an overrun. Polling is the normal choice there.
Managed handles wait for **published input frames**, not raw worker replies.
A blocked robot thread cannot publish another frame, so a pending wait from that
thread can time out even after the worker has confirmed hardware. Before the
first loop, use polling in subsequent loops rather than a startup wait.
An explicitly waiting non-robot thread can observe frames while the loop runs.
CAN workers cannot wait, including for requests on another bus.
A finite nonnegative timeout is required. Timing out or interruption does not
cancel reconciliation or open a disabling gate.

`motor.requestApply()` observes current desired settings. Its policy overload can
request a new disabling confirmation barrier without changing numeric settings.
`motor.applyAndWait(timeout, policy)` is the explicit request-and-wait shorthand;
it is not used implicitly by setters.

## Startup, recovery, and ownership

`BaseComponent.asyncCANRequestService()` exposes the injected singleton.
Its injected constructor registers with the singleton `BackgroundServiceRegistry`.
`BaseRobot` starts that registry before `initializeSystems()` and closes it only
when the robot is explicitly closed. Initialization failure and competition exit do not
perform CAN teardown. A full process exit reclaims process resources; callers
keeping the JVM alive, such as tests and simulation harnesses, must close the
robot themselves, for example with try-with-resources.
CAN is constructed lazily when a subsystem or another object first requests it
from Dagger. If the registry is already running, that constructor registration
starts the service immediately. Robots that do not request CAN do not construct
or register it.
Custom robot startup must start the service before resolving subsystem objects
and must own shutdown. Do not resolve those objects eagerly while constructing
the Dagger graph. Normal subsystem constructors only record desired settings.
In replay, the service detects `Logger.hasReplaySource()` and does not start
workers. At each loop boundary, custom integrations must call
`service.refreshDataFrame()` **before** code makes configuration/readiness
decisions. `BaseRobot.sharedPeriodic()` does this after tunable refresh and its
timing telemetry, before device refresh and scheduler execution, through the
shared registry. Utility mode refreshes registered service inputs without running
the normal command scheduler.
Startup does not create workers for unused buses. The first submission or
maintenance registration on a bus creates its lane; first use after startup
starts that worker immediately. Metrics reads do not create lanes.

### Registering another background service

Inject `xbot.common.concurrent.BackgroundServiceRegistry` into your service and
register it after initializing all fields needed by its lifecycle callbacks.
No new `BaseRobot` overrides are needed: the registry owns startup, input-frame
refresh, stop signals, and closure. Services created during subsystem initialization
or later start immediately when registered in live execution.

If you only need a background worker, register the `BackgroundMaintenanceService`
instance directly:

```java
import java.util.List;

import javax.inject.Inject;

import xbot.common.concurrent.BackgroundMaintenanceService;
import xbot.common.concurrent.BackgroundServiceRegistry;

public final class SettingsService {
    private final BackgroundMaintenanceService worker =
            new BackgroundMaintenanceService(List.of("settings"));

    @Inject
    public SettingsService(BackgroundServiceRegistry registry) {
        if (!registry.register("Settings", worker)) {
            worker.close();
        }
    }
}
```

Inject `SettingsService` into a subsystem or another object the robot already
constructs. Dagger does not create an unused injectable class just because it exists.
For custom loop inputs or additional resources, implement `BackgroundService`
and register your service object instead of its worker. Do not register both.
Names and service instances must be unique; rejected registrations report a
diagnostic and return false.

Lifecycle callbacks run on the registry's construction thread, normally the robot
thread. Keep `start()` and `refreshDataFrame()` nonblocking. During replay the
registry skips `start()` but still calls input publication, so custom services must
load recorded inputs there instead of accessing live hardware. Constructors must
not start workers or perform live work.

Shutdown calls `requestStop()` on every service before calling `close()` in reverse
registration order. Stop signals must not wait; closure must have a finite budget.
A service whose startup fails remains registered for cleanup but does not publish
frames. The registry reports lifecycle failures through the normal assertion policy.
Standalone services constructed without registration retain explicit caller-owned
lifecycle, as do integrations that do not use `BaseRobot`.

At startup, disconnect, or detected device reset, managed adapters gate motion until
neutral and configuration confirmation complete. Closing the gate immediately
replaces active output with a neutral request. Power, voltage, position, velocity,
and Motion Magic commands received while gated also send neutral instead of the
requested motion; the motion request remains rejected. `setPower(0)` and
`setVoltage(Volts.zero())` are explicit stops and bypass readiness and output-range
clamping. Zero position or velocity targets are still closed-loop commands, not
stops. Neutral does not confirm configuration or reopen the gate; failed neutral
requests are reported, and gate recovery continues retrying on the bus worker.
Replay sends no native requests. Nothing is replayed after recovery.
An existing command issuing a fresh call every loop can resume on its next call;
extra operator rearming is a mechanism-level decision.

`isConfigurationSynchronized()` compares the latest desired and confirmed state.
`isReadyForControl()` answers whether fresh control calls are allowed.
`getHealth()` reports physical connectivity. They are deliberately different:
a live update can be ready but not synchronized.

Rotor-position resets remain immediate one-shot operations and are rejected
while gated. Do not use recovery as automatic homing.
Desired rotor position/velocity update frequency is restored after reset.
Other frame policies configured directly through Phoenix are not automatically
retained by this API.

Native access remains available through `getInternalTalonFx()`. If external code
writes library-owned settings, call `invalidateConfiguration()` afterward.
The next reconciliation restores the library's desired settings; a raw write is
not a way to change those desired settings. The worker directly applies a complete
desired `TalonFXConfiguration`; unspecified settings use SDK defaults. Existing
native tuning outside the wrapper is not preserved. There is no refresh/overlay
phase or post-write configuration readback. Successful synchronous SDK `apply(...)`
confirms startup, recovery, live, and disabling updates. Failed calls retry the
desired configuration, even if a previous write applied but its reply was lost.

No configuration read/write retry is performed by managed adapter constructors or
periodic. Existing input sampling and command submission still use vendor APIs
on their calling thread. Hardware construction, native contention, scheduling,
and garbage collection can still take time.

### SparkMax-specific behavior

SparkMax retains inversion, idle mode, smart current limits, all four PID/feedforward
slots, power limits for all four slots, duty-cycle ramp rates, slot-zero MAXMotion
acceleration/velocity, and primary encoder signal periods. Use
`SparkMaxMotorControllerOutputConfig` to include smart current limits in an immutable update.

The worker merges requests with SDK `SparkMaxConfig.apply(...)` and applies the
retained patch with synchronous `configure(...)`. Successful SDK return confirms
all update policies, including startup and recovery, without independent readback.
Spark configuration may be lost despite SDK success; readiness does not prove
that the device retained every setting. There is no drift audit. Observed
connectivity changes and reset-warning edges trigger recovery; silent loss or
resets hidden by a latched warning can go undetected.

Failed calls retry the retained patch. A caller's timeout does not stop retries
or open a closed gate. New revisions and recovery generations reject stale
successes. Pending edits coalesce; prior motion commands are never replayed.
There is no rollback or guarantee of atomic firmware application.

There are no vendor field enums, raw parameter encodings, or direct JNI calls.
The SDK handles native representation, including reciprocal ramp rates. Profile
units convert to RPM and RPM/second; signal periods round to milliseconds.
Internal retries are zero with a 25 ms reply timeout, not an elapsed-time bound.
Calls may involve multiple CAN transactions. No flash persistence is requested.
SDK patches may naturally leave unspecified settings unchanged, but preservation
of external native configuration is not a wrapper guarantee.

SparkMax rejects voltage ranges, nonzero profile jerk, independent nonzero
voltage ramp rates, and TalonFX-specific output settings as `UNSUPPORTED`.
The entire batch is rejected before changing desired state or gating output;
diagnostics use `RobotAssertionManager`. A zero jerk request is a supported no-op.
Primary encoder signal periods must be from 1 through 65535 ms.

Native access is available through `getInternalSparkMax()`; invalidate after
external writes to owned settings. Position/velocity frequency updates change
only the encoder's Status2 period; the Status1 fault/warning period is left
unchanged. Managed motor teardown waits for maintenance to stop and also checks
for control or position calls that began before closing. If a caller is still
running, disposal is deferred and a failure is reported instead of waiting
indefinitely. Retry `close()` after that call finishes. The generic mock still
accepts a broader set of settings than the physical SparkMax.

## Diagnostics

Configuration is logged as inputs **every loop**, under
`AsyncCANRequestWorker/Devices/<motor name>/CANMotorController/`:

| Key | Meaning |
| --- | --- |
| `DesiredRevision`, `ConfirmedRevision` | Edit numbers, not timestamps; -1 means no current confirmation. |
| `ConnectionGeneration` | Changes when prior hardware configuration becomes uncertain. |
| `ReadyForControl` | Fresh control calls are allowed. |
| `Synchronized` | Latest desired settings are confirmed. |
| `Detail` | Current confirmation/retry explanation. |
| `Supported`, `Healthy` | Adapter support and captured physical connectivity. |
| `RequestIds`, `RequestedRevisions`, `Outcomes`, `OutcomeConfirmedRevisions`, `OutcomeDetails` | New/pending associations and outcomes completed since the previous frame; parallel arrays keyed by caller-order ID. |

Pending configuration is not a reason to repeatedly submit identical settings.
Check connectivity, worker startup, bus routing, neutral failure, read/write
failures, and scheduling diagnostics instead. Never infer physical CAN load
or CPU use from time spent waiting for a worker/native reply.

## Replay

Readiness, synchronization, configuration status, and managed `poll()` results
come from the loop's recorded inputs, not live worker timing. They stay stable
through the loop. A new disabling request or explicit invalidation still closes
the local gate immediately in both live execution and replay; only a later
confirmed frame opens it.

Replay runs on a Windows development machine. Adapters construct the normal
TalonFX and SparkMax SDK objects, including native SDK initialization, just as
the old drivers did. `getInternalTalonFx()` and `getInternalSparkMax()` remain
available. SparkMax substitutes CAN_S0 for unsupported bus identities, including
CANivore, and logs the fallback. Its SDK device, address registration, and worker
all use that effective bus.
TalonFX preserves CANivore routing and similarly normalizes unknown bus names
to CAN_S0, with a diagnostic, before device and worker registration.
Configuration workers do not start, and managed control/configuration calls
do not send to those SDK objects. Normal feedback getters use recorded motor
inputs, not the desktop devices' readings. The `*_internal()` helpers read the SDK
directly and are called only during live input capture.
`getPower()` replays the recorded duty cycle, rather than estimating it from
motor voltage and an assumed 12 V supply. Older logs without this field read zero.
The same request calls must occur in the same
order as in the recording. Bad IDs or malformed inputs report a diagnostic and
keep the motor gated. Logs recorded before this input contract leave readiness
unknown rather than assuming success.

Untimed replay does not sleep for a pending managed wait; it returns `TIMED_OUT`.
Polling is the reproducible normal-loop choice. An already published result is
returned unchanged by polling or waiting.

The live adapter may additionally reject native sends when hardware disappears
between frames; replay reproduces the software decisions, not physical delivery
of commands. Unsupported legacy adapters do not use this contract.
Standalone mock tests retain synchronous behavior; a mock constructed after
service startup or in replay uses the same per-loop input contract.

## Advanced maintenance service

The shared service is independent of motor output policy. A maintenance callback
is for bounded configuration work, not arbitrary command logic. Each invocation
must do at most one bounded native operation, then return a retry delay in
nanoseconds (`-1` parks it, `0` makes it eligible again). Do not write your own
retry loop inside a callback or call blocking handle waits there.

```java
var registration = service.registerMaintenance(
        busId, owner, "configuration", attempt, onClosed);
if (!registration.isAccepted()) {
    // Report the rejection and keep this device unavailable.
    return;
}
registration.wake(); // Desired state changed or availability hint arrived.
// Close the device's registration when disposing the device:
registration.close();
```

`owner` identifies the device object; `attempt` and `onClosed` are created once,
not each periodic cycle. The close callback must gate the device and release
its confirmation waiters. The robot owns the service; a subsystem must not
close the shared service to dispose one device.

Use an explicit supported `CANBusId`: native `can_s0` through `can_s4`, or `*`
for CANivore. Unsupported identities must not silently become new independent
lanes. Each lane has bounded capacity and fair scheduling. Inspect registration
acceptance and service request results instead of assuming queue admission.

The default capacity is 128 retained nodes per bus. Parked maintenance
registrations consume capacity; an in-flight generic request is separate.
Duplicate maintenance registrations for the same owner object and key are
rejected. Desired motor edits coalesce inside one retained registration, so
retries do not need fresh admission. Registration rejection closes the motor's
configuration lifecycle and leaves control gated.

Before `start()`, custom startup can use
`service.setUnavailableRetryDelay(Duration.ofMillis(100))`. The delay must be
positive and no more than 250 ms; invalid or post-start changes report an
assertion and preserve the previous value if reporting returns. The default is
250 ms. Native operation and queue wait time are additional, so this is not a
maximum recovery-time guarantee.

For a one-off operation, `submit(bus, owner, key, oneAttempt)` returns a
`CANRequestHandle<T>`; a successful callable can still return a vendor failure
status, so inspect its value too. `submitLatest` replaces only a matching
**pending** owner-object/key request on that bus. It does not replace or cancel
an in-flight operation. Full queues reject rather than silently discard.
Optional delays use `Duration`; generic service calls do not automatically retry.
`cancelPending(bus, owner)` affects only that exact owner object. Worker waits
are rejected even across different service instances.
Arbitrary generic callable return values are not part of the managed motor
replay contract: generic submissions are explicitly rejected during replay,
without invoking the callable. Replay-sensitive device decisions must use their
logged input contract rather than a generic callback's live result.

An exception in a generic callback produces `FAILED`. An exception escaping
a maintenance callback is visible in `pollFailure()` and parks it until wake.
The managed reconcilers catch native runtime failures, gate if necessary,
and retains its retry path. Close callbacks must remain short and nonblocking.
`registration.awaitStopped(timeout)` is an explicit teardown wait, forbidden
on workers; false means native resources must not yet be disposed.

### Worker telemetry and scheduling

`BaseRobot` refreshes its background-service registry each loop on the robot thread;
the registry calls `service.refreshDataFrame()`.
Other integrations must call it from the service's construction thread.
`getMetrics()` creates live inspection snapshots; do not use them to drive
replay-sensitive robot decisions. Replay-required device state uses the input
path; diagnostic metrics are outputs reported with `AKitLogger.record()`.
Both input publication and output recording happen only in that robot-thread
refresh. Workers update scheduling status and counters but never call
`AKitLogger.record()`. Refresh calls from a worker or another thread are rejected
before logging anything.

Service outputs live under `AsyncCANRequestWorker/`; lane outputs live under
`AsyncCANRequestWorker/Buses/can_s0/` through `can_s4/`, and `canivore/`.

| Keys | Level | Interpretation |
| --- | --- | --- |
| Service `Running` | INFO | Service availability. |
| `WorkerThreadCount`, bus `Running` and `Busy` | DEBUG | Worker count and activity. |
| `QueueDepth`, `QueueCapacity`, `QueueHighWaterMark` | DEBUG | Scheduled pending work, retained capacity, and peak scheduled depth; parked registrations are not queue depth. |
| `DelayedQueueDepth` | DEBUG | Work waiting for a retry delay; subtract from `QueueDepth` to find eligible work. |
| `OldestReadyRequestAgeMs` | DEBUG | Age of the oldest eligible request, excluding deliberate delay. |
| `CurrentRequestOwner`, `CurrentRequestKey`, `CurrentRequestAgeMs` | DEBUG | Active device class/key and elapsed operation time. |
| `LastCompletionAgeMs` | DEBUG | Time since a callback finished, in milliseconds; finishing a maintenance turn is not whole-device confirmation. |
| `FailedTotal`, `RejectedTotal` | INFO | Callback failures and rejected submissions; these are not counts of failed native configuration attempts. |
| `SchedulingDegraded`, `SchedulingDetail` | INFO | Whether the worker's scheduling policy is degraded, and why. |

Each used bus publishes `AvailableProcessors`, `RequestedSchedulingPolicy`,
`AppliedSchedulingPolicy`, and `EffectiveSchedulingPriority` once under its
`Startup/` path at DEBUG level, on the first DEBUG-enabled robot-thread refresh
after the worker reports its startup policy. Enabling DEBUG later still publishes
that report once. A priority of -1 means it is unverified. Unused buses do not
publish startup outputs. Replay neither starts workers nor emits service, bus,
or startup diagnostics; inspect the original recording for those metrics.

The CAN layer omits duplicate service-wide totals and detailed performance
statistics. `Busy` means a callback is in progress, including native reply waits,
not that the worker is consuming CPU. Per-device inputs still carry confirmation,
readiness, and request outcomes.
Only replay-required data belongs in `@AutoLog` input classes. Service, worker,
and startup metrics have no input classes or replay loaders: they are live-only
`AKitLogger.record()` outputs. Per-device configuration inputs and their keys are
unchanged.

At the normal global INFO level, detailed metrics are omitted from both
NetworkTables and the output log. Enable `AKitLogger.LogLevel.DEBUG` with
`AKitLogger.setGlobalLogLevel(...)` for a diagnostic run. The callbacks used to
group DEBUG metrics are skipped when the global level is INFO.

The portable default changes no native scheduling or affinity, reports
`UNVERIFIED_INHERITED`, and deliberately reports degradation rather than claiming
real-time scheduling. A deployment can inject a `WorkerSchedulingPolicy` that
applies and verifies an appropriate native policy. It runs on each worker before
requests. Java thread priority alone is not proof of native real-time priority.

High ready age suggests queue pressure or a long active call; delayed depth can
simply be normal offline retry. Rejected totals suggest bad routing, closed
service, duplicate registration, or capacity exhaustion. Compare motor `Detail`
and revisions to distinguish read/write failure from generic callback failure.
Service shutdown signals all lanes first and uses a single bounded join budget;
it cannot forcibly cancel an already-running native call.

## Verification boundaries

Examples compile in the unit-test suite. Fake-device tests establish state
transitions and confirmation rules, not firmware timing or physical movement.
Allocation tests isolate library recurring paths from vendor SDK allocations
and intentional new request/result construction. Hardware CPU, CAN traffic,
loop timing, and scheduling behavior require hardware validation.
