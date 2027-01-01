# Background services: keeping slow work out of the robot loop

A robot program repeatedly reads sensors, runs commands, and sends outputs.
That repeated sequence is the **robot loop**. If the loop waits for a device to
reply or for a long calculation to finish, everything else in that loop waits too.

A **background service** is a component that manages work outside the normal
robot loop. For example, it might prepare a report, calculate a route, or keep
trying to apply settings to an unavailable device.

Background work is **asynchronous**: you request it now, continue doing other
work, and check its result later. This is different from a **blocking** call,
which stops the calling thread until the call returns.

A **thread** is a sequence of instructions that can make progress independently
of another thread. Threads still share CPU time and other resources. Moving work
to another thread avoids directly waiting for it in the robot loop; it does not
guarantee exact timing or make the work instantaneous.

## Three pieces with different jobs

These components live in `xbot.common.concurrent`:

| Component | What it does | What it does not do |
| --- | --- | --- |
| `BackgroundService` | Defines when a component starts, publishes inputs, receives a stop signal, and closes. | It does not create threads or provide a work queue. |
| `BackgroundServiceRegistry` | Connects registered services to `BaseRobot`'s lifecycle. | It does not run their slow tasks itself. |
| `BackgroundMaintenanceService` | Provides worker threads, bounded queues, fair scheduling, delayed attempts, and reusable maintenance jobs. | It does not understand hardware settings, confirm device state, or log robot inputs. |

Think of the interface as a checklist, the registry as the lifecycle coordinator,
and the maintenance service as one implementation that supplies the workers.
A component can implement `BackgroundService` without using
`BackgroundMaintenanceService` at all.

## How a service joins the robot lifecycle

**Registration** tells the registry, "please own the startup and shutdown of this
component." The registry is an injected singleton: Dagger supplies the same
registry to services belonging to the same robot dependency graph.

`BaseRobot` starts the registry before constructing its subsystems. A service
registered beforehand starts at that point. A service constructed afterward
starts immediately when registered. Initialize all fields used by lifecycle
callbacks before registering, because those callbacks may run before the
constructor returns.

You do not add another `robotInit()`, periodic, or `close()` override for each
service. Instead, inject the registry into the service's constructor and register
there. Names and service instances must be unique.

Dagger only creates objects that something requests. Inject your service into
a subsystem or another object the robot already constructs; simply declaring
an injectable class does not create or register it.

### The lifecycle methods

| Method on `BackgroundService` | Purpose |
| --- | --- |
| `start()` | Start workers or activate background processing. Return without waiting for queued work or device availability. |
| `refreshDataFrame()` | Publish a stable view of results or load recorded inputs on the robot thread. It is optional for services without loop inputs. |
| `requestStop()` | Signal work to stop without waiting for a running callback. |
| `close()` | Release resources, using a finite waiting budget if workers are still finishing. |

The registry calls these methods on its construction thread, normally the robot
thread. The service's **worker callbacks** run on its background threads.
Do not confuse the two: putting slow work directly inside `start()` or
`refreshDataFrame()` still blocks the robot thread.

In normal loops, registered input publication happens after tunable refresh and
before device refresh and command execution. Utility mode publishes registered
inputs without running the normal command scheduler.

At shutdown, every service receives `requestStop()` before any service is closed.
The registry then closes services in reverse registration order. Explicitly closing
the robot triggers this cleanup; initialization failure or competition exit does
not automatically close the registry. Tests and other code that keep the process
alive must close their robot or standalone registry.

## What makes `BackgroundMaintenanceService` different?

An ordinary background service decides how to perform its work. The maintenance
service supplies a particular scheduling model useful for repeated, bounded work.

### Named lanes

A **lane** is a named group of jobs processed by one worker thread. Jobs in the
same lane run one at a time. Different lanes have different workers, so one
blocked callback does not hold up the other lane's queue.

For example, `"reports"` and `"vision"` can be separate lanes. Lanes are not
inherently CAN buses or hardware devices: the names belong to your application.

Constructor-supplied names create lanes without starting their workers. You can
also start with an empty list and call `addLane()` before submitting to a new
name. Adding a lane after startup starts its worker immediately. Reading metrics
never creates a lane.

### Bounded capacity and fair turns

Each lane has a fixed capacity: by default, 128 retained queue entries.
**Bounded** means there is a limit, rather than allowing pending work to consume
unlimited memory. A full queue rejects new submissions explicitly.
A running one-shot request is separate from those retained queue slots.

An **owner** identifies the object requesting work. The service compares owners
by object identity, not by their `equals()` values. A **key** distinguishes jobs
belonging to the same owner, such as `"preview"` versus `"save"`.

Ready owners take turns fairly within a lane. An owner with many pending jobs
does not get all of its turns before other ready owners. A delayed job does not
hold up ready jobs, but a callback that is already running still occupies its
worker until it returns.

### One-shot requests

Use `submit()` for one finite operation. The returned **handle** lets you inspect
its eventual result without waiting.

`submitLatest()` replaces an older queued request with the same owner and key.
That older handle reports `SUPERSEDED`, meaning "replaced by a newer request."
An operation that has already started is not replaced or interrupted.

Here is a small, hardware-free example that builds report previews:

```java
import java.util.List;

import javax.inject.Inject;

import xbot.common.concurrent.BackgroundMaintenanceService;
import xbot.common.concurrent.BackgroundRequestHandle;
import xbot.common.concurrent.BackgroundServiceRegistry;

public final class ReportPreviewService {
    private final BackgroundMaintenanceService worker =
            new BackgroundMaintenanceService(List.of("reports"));

    @Inject
    public ReportPreviewService(BackgroundServiceRegistry registry) {
        if (!registry.register("ReportPreview", worker)) {
            worker.close();
        }
    }

    public BackgroundRequestHandle<String> requestPreview(List<String> lines) {
        List<String> snapshot = List.copyOf(lines);
        return worker.submitLatest("reports", this, "preview",
                () -> String.join(System.lineSeparator(), snapshot));
    }
}
```

The copied list captures the input for this request, so later edits to the
caller's list do not change what the worker sees. This example expects a valid,
non-null list of non-null strings. The calculation is intentionally simple to
illustrate the API, not a claim that small string operations need a worker.

Retain the returned handle and poll it from normal robot code:

```java
var result = handle.poll();
if (result.isPresent()) {
    var completed = result.get();
    if (completed.isSuccess()) {
        String preview = completed.value();
        // Use the completed preview on the robot thread.
    } else {
        // Inspect completed.outcome(), detail(), and error(); report or handle failure.
    }
}
```

An empty result means "still pending." `SUCCESS` means the callback returned
normally. If a callback returns a vendor error value, that is still an execution
success: your application must inspect that value to decide whether the requested
device operation succeeded.

Do not create a replacement request every loop unless the desired input changes.

### Reusable maintenance

Use `registerMaintenance()` when the same job needs repeated attempts. It creates
one retained registration, initially **parked**: stored but not scheduled to run.
Calling `wake()` makes it eligible for a worker turn.
Duplicate maintenance registrations with the same owner and key are rejected.

After each attempt, its callback returns:

| Return value | What happens next |
| --- | --- |
| `-1` | Park until another explicit `wake()`. |
| `0` | Become eligible for another turn immediately, still subject to fairness. |
| Positive nanoseconds | Wait that long before becoming eligible for another turn. |

For example, a settings update can try once, return a delay if the device did
not respond, and park once the settings are confirmed. The device-specific code
decides what counts as confirmation; the maintenance service only schedules
the next attempt.

Every callback must perform one finite attempt. Do not write an infinite retry
loop inside it. Returning a delay gives other owners a chance to run.

A wake during an attempt is retained for another turn. A wake can also promote
delayed work immediately. An exception is observable through `pollFailure()` and
parks the registration until explicitly woken, unless a wake already arrived
during that attempt.

Parked registrations occupy capacity, but wakes and automatic retries allocate
no new library queue nodes or handles. This is not a promise that user callbacks
or vendor APIs allocate nothing.

## Waiting, stopping, and sharing results

`handle.await(timeout)` deliberately blocks its calling thread within a finite
budget. A timeout does not cancel work; the handle can later report its completed
result. Polling is the normal choice for the robot loop.

Maintenance workers cannot wait on background request handles or maintenance
shutdown, including work belonging to another service. Such waits could create
a deadlock: workers waiting for one another so neither can make progress.

Closing a registration does not interrupt a running callback. Before disposing
resources used by that callback, close the registration and check
`awaitStopped(timeout)`. A false result means those resources may still be in use.
The maintenance service's own closure uses one finite waiting budget across its
workers; an unresponsive callback can outlive that budget.

Keep AdvantageKit input publication and normal motor commands on the robot
thread. A custom service that shares mutable state between threads must arrange
safe access, for example with immutable snapshots or short synchronized sections.
The registry does not make arbitrary shared data safe automatically.

`RevisionTracker` is another tool in this namespace: it can reject an outdated
completion when desired inputs change. It does not schedule work, undo old side
effects, or act as an output gate.

## Replay

During log replay, the registry skips `start()` but still calls
`refreshDataFrame()`. Custom services must load recorded inputs there instead of
performing live work. Constructors must not start workers or access live devices.
The maintenance service itself has no AdvantageKit or replay integration;
its adapters supply that policy. A service that wraps it can implement
`BackgroundService` to publish or load its own input frames while keeping
its worker inactive during replay.

`AsyncCANRequestService` supplies this integration for CAN work, with a separate
worker for each used bus. See [CAN requests without waiting in the robot
loop](can-request-service.md) for a beginner-friendly explanation and examples.
