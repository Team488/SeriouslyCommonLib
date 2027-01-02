# CAN requests without waiting in the robot loop

A robot program repeatedly reads sensors, runs commands, and sends outputs.
That repeated sequence is the **robot loop**. Waiting there for a device to reply
can delay everything else the robot needs to do.

`AsyncCANRequestService` lets you request a small piece of CAN work now and check
its result later. This is **asynchronous** work: requesting it does not wait for
the device. A **blocking** call, by contrast, pauses its calling thread.

The service builds on the [background-service framework](background-services.md).
It adds CAN bus routing, device configuration input frames, replay support, and
CAN-facing result types. It does not choose hardware settings, interpret vendor
status codes, or send ordinary motor commands for you.

## One worker for each used bus

A **thread** is a sequence of instructions that can make progress independently
of another thread. The service creates a worker thread when a bus first receives
valid work. A **queue** holds work waiting for that worker.
A **callback** is a function you give the service for its worker to call later.

Each of the five native SystemCore CAN ports and the CANivore has a separate
worker. Work on one bus runs one attempt at a time. An unavailable device on one
bus therefore does not hold up this service's queue on another bus.

Workers still share CPU time and other resources. This design does not guarantee
an exact response time or eliminate waiting inside a manufacturer's library.
A callback that blocks still occupies its own bus worker until it returns.

Use the device's actual `CANBusId`, such as `CANBusId.Canivore` or
`CANBusId.fromPort(CANPort.CAN_S0)`. Unknown bus identities are rejected.
Looking at metrics or cancelling work on an unused bus does not create a worker.

## A small example

Inject the shared service into an object that the robot already constructs.
`BaseRobot` starts, refreshes, and closes the service through its background
service registry. Do not add another robot lifecycle hook for this object.

```java
import java.util.concurrent.Callable;

import javax.inject.Inject;
import javax.inject.Singleton;

import xbot.common.controls.configuration.AsyncCANRequestService;
import xbot.common.controls.configuration.CANRequestHandle;
import xbot.common.injection.electrical_contract.CANBusId;

@Singleton
public final class DeviceReadService {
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
```

Pass a function that performs one bounded operation using the device's driver,
not an infinite retry loop. For example, `reader.requestVersion(device::readVersionOnce)`
represents a driver-specific version read; `readVersionOnce` is not a library API.
The example's Java body is exercised by `CANRequestServiceUsageTest` with
hardware-free callbacks.

Keep the returned **handle**, which represents that particular request, and poll
it from normal robot code:

```java
var observed = pendingVersion.poll();
if (observed.isPresent()) {
    var result = observed.get();
    if (result.isSuccess()) {
        String version = result.value();
        // Use the returned version on the robot thread.
    } else {
        // Report or handle result.outcome(), result.detail(), and result.error().
    }
}
```

An empty result means the request is still pending. `SUCCESS` means the callback
returned normally. A returned vendor error code is still an execution success:
the device-specific caller must inspect that value. Do not treat a successful
callback as proof that settings were applied.

## Queues, owners, and replacement

The `this` argument identifies the request's **owner**. Owners are compared by
object identity, not by their `equals()` values. The `"version"` argument is a
key identifying one kind of work belonging to that owner.

Each bus has a bounded capacity, normally 128 retained entries. A full queue
returns `REJECTED` rather than growing without limit. A running one-shot request
is outside that retained-entry limit; parked maintenance jobs use capacity too.
Ready owners take turns; delayed work does
not block other ready work.

`submit()` keeps each accepted one-shot request. `submitLatest()` replaces queued
work with the same owner and key, completing the old handle as `SUPERSEDED`.
It does not replace an operation already running or a maintenance registration.
Do not submit the same desired work again every loop just to check its progress.

Cancellation removes pending work; it does not interrupt a native operation
already running. `cancelPending(bus, owner)` also closes that owner's maintenance
registrations on that bus.

## Repeated settings attempts

A **maintenance registration** retains one job that can run repeatedly without
creating another queue entry for each attempt. It starts **parked**, meaning
stored but not scheduled. `wake()` makes it eligible to run.

The example's `registerSettingsAttempt()` wakes accepted work and returns the
registration. Check `isAccepted()` and report rejection before depending on it.
Initialize everything the callback uses before registering: a running service
can execute a woken callback before the caller's setup method returns.

After one attempt, the callback returns:

| Value | Next action |
| --- | --- |
| Negative | Park until another `wake()`. |
| Zero | Become eligible for another fair worker turn immediately. |
| Positive | Wait that many nanoseconds before another turn. |

A callback exception is available through `pollFailure()` and parks the job,
unless a wake already arrived during the attempt. A wake during execution is
retained; a wake can also bring delayed work forward.

The device reconciler decides whether to retry and what counts as confirmation.
It can use `unavailableRetryDelayNanos()`, normally 250 ms. Configure that delay
before startup; it must be positive and cannot exceed 250 ms.
That maximum is one quarter of a second.

## Device state, input frames, and replay

**Desired state** is the settings the program wants. **Confirmed state** is the
settings that the device reconciler has checked through acknowledgement or
readback. A **revision** numbers a version of those settings; a connection
**generation** distinguishes recovery periods after resets or lost connections.

`ConfigurationRevisionTracker` tracks these results without performing hardware
I/O. `ConfigurationLoopState` makes device observations visible at input-frame
boundaries. An **input frame** is the saved set of values used for one robot loop.

For a device registered with `registerConfiguration()`, the flow is:

1. Robot code requests work and continues running.
2. A worker performs the device-specific attempt and updates safely shared state.
3. On the robot thread, the service copies the device state and request outcomes
   into `CANConfigurationInputs`, records them, then publishes the checked frame.
4. Robot code uses that frame's readiness and results for the rest of the loop.

Workers do not call AdvantageKit logging. Collectors must return quickly and
take a consistent snapshot; the service does not make a consumer's mutable
backend thread-safe automatically. Device input keys must be unique.

If a collector fails, the service reports the failure and publishes a not-ready
frame for that device using its last validated revisions, without partial
outcome events. Other devices still receive their frames. The controlled-test
assertion policy can intentionally throw instead of continuing.

During replay, the service starts no workers, calls no device collectors, and
executes no one-shot callbacks or maintenance attempts. It loads the recorded device
frames instead. Generic one-shot submissions are rejected, not rerun.
Malformed, stale, or missing confirmation frames do not manufacture readiness.
Accepted registrations still run their short, replay-safe logical closure
callbacks during shutdown; those callbacks must not perform native work.

## Waiting and shutdown

Poll handles in normal periodic code. `await(timeout)` deliberately blocks its
caller; a timeout does not cancel work or confirm settings. Waiting before live
service startup is rejected. No background maintenance worker may wait for a
request or registration, including one belonging to another service.

Frame-based configuration results need another input frame to become visible.
Waiting on the robot thread can prevent that frame from being processed, even
when the worker has already finished.

Shutdown first rejects new work, cancels queued requests, and closes observers.
Pending configuration observers retain `CANCELLED` results that both `poll()`
and `await(timeout)` can read. Already completed results remain unchanged.
It then waits within a shared finite budget for workers to finish. A running
native operation is not interrupted and can outlive that budget.

Close a maintenance registration and check `awaitStopped(timeout)` before
disposing resources its callback uses. Its optional closure callback must be
short and nonblocking; receiving that callback does not prove native work has
finished. Standalone tests or tools own the service's `start()` and `close()`;
`BaseRobot` owns them for injected robot use.

## Diagnostics are not replay inputs

Live outputs use the `AsyncCANRequestWorker/` prefix, with per-bus values under
`Buses/<bus>/`. INFO reports service running state, failure/rejection totals,
and scheduling degradation. DEBUG adds queue, active-request, timing, and startup
details. Timing ages are in milliseconds; maintenance retry delays are nanoseconds.

Enable DEBUG with `AKitLogger.setGlobalLogLevel(AKitLogger.LogLevel.DEBUG)`.
At INFO, DEBUG outputs are omitted from both output logs and NetworkTables.
Startup details appear once when DEBUG publication first runs for a used worker.
The portable scheduling policy does not claim a verified operating-system
worker priority.

These metrics describe the live workers, not device confirmation. They are
recorded only on the robot thread and are not emitted during replay.
Motor desired-state policies and permission to send motion commands belong to
motor adapters, not this service. See [managed motors](managed-motors.md) for the
shared API and test mock. Vendor-specific reconciliation remains a separate layer.

## Motor configuration guides

See [the CAN configuration guide](can-configuration.md) for device-specific usage
and [the design explanation](can-configuration-design.md) for confirmation and
recovery behavior.
