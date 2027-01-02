# Reliable CAN configuration without delaying the robot loop

This document explains how managed CAN configuration keeps slow device
communication out of the robot loop. See [the usage guide](can-configuration.md)
for API examples and migration instructions.

## The short version

The library remembers how robot code wants a managed motor configured, even when the
motor is unavailable. Background workers read the device, apply differences,
and confirm them. Configuration setters retain desired settings instead of
retrying indefinitely on the robot thread when a motor is unavailable.

Normal control commands stay on the robot thread. During initial configuration,
recovery, or an explicitly disabling update, the wrapper rejects motion commands.
It does not save them for later. Once configuration is confirmed, a subsequent
command call can pass through.

Managed configuration supports TalonFX and SparkMax. The mock motor supports
controllable confirmation for tests. Other devices retain their existing behavior;
they do not acquire recovery support from the shared service.

## Terms to know

| Term | Plain-language meaning |
| --- | --- |
| Robot loop | Repeated work that reads inputs, runs commands, and sends outputs. |
| Thread | A sequence of instructions that can run alongside other work; not a dedicated CPU core. |
| Blocking | Making the calling thread wait before it can continue. |
| Asynchronous | Requesting work now and checking the result later. |
| Queue | Work waiting for a worker's turn. |
| Desired configuration | Settings our code wants the device to have. |
| Confirmed configuration | Settings the library has established on the device. |
| Revision | A number identifying a particular desired configuration. |

## Why does this happen on a separate thread?

A configuration call can wait for a CAN reply. If that wait happens inside the
robot loop, the rest of that loop cannot run. Exceeding its timing budget is a
**loop overrun**.

With this design, the loop records desired settings and continues. A worker
handles the slower configuration conversation:

```text
Robot thread                         CAN worker
------------                         ----------
Request settings ------------------> Read current hardware settings
Continue other robot work            Compare with desired settings
Run another loop                     Write differences
Check the handle: still pending       Read back to verify
Check the handle: confirmed <-------- Record confirmation
Send a fresh command if appropriate
```

One motor can remain gated while other subsystems continue running. Code using
an explicit blocking confirmation wait still pauses its own thread; moving the
configuration work does not make that wait free.

Threads share CPU time, memory, and vendor libraries. Background work removes
direct configuration-reply waits from normal setters. It does not guarantee
exact loop timing, eliminate garbage collection, or make CAN instantaneous.
Sensor sampling and motion commands remain in normal robot code.

## Why one worker per physical bus?

The shared service supports independent workers and bounded capacity for all five
SystemCore CAN ports and CANivore. It creates a lane and its worker only when that
bus receives its first submission or maintenance registration. A bus first used
after startup starts its worker immediately; an unused bus consumes no queue or
worker. Reading metrics does not activate a bus.

The CAN adapter delegates queueing, fair scheduling, reusable maintenance, and
shutdown to `xbot.common.concurrent.BackgroundMaintenanceService`. That component
uses arbitrary named lanes and has no CAN, hardware, or AdvantageKit dependencies.
The adapter supplies bus routing, replay policy, native scheduling diagnostics,
and the existing per-loop log keys. A blocked operation on one bus does not hold
a library-wide execution lock needed by another bus.

Each device gets turns within its bus. One maintenance turn performs at most
one bounded native configuration operation. Failed managed operations normally
wait 250 milliseconds before retrying; queue delay and communication time are
additional. This is not a promise of recovery within 250 milliseconds.

Workers do not get dedicated cores or automatic CPU affinity. Workers for used
buses share SystemCore's CM5 with the robot loop and other services.
An injectable scheduling policy reports its actual effective result rather than
claiming that a requested priority succeeded.

## Accepted, confirmed, and ready are different

| Question | Meaning |
| --- | --- |
| Is the request accepted? | Desired settings pass validation and are retained for reconciliation. |
| Is it confirmed? | The handle reports confirmation for its revision on the device. |
| Is it ready for control? | The wrapper currently permits fresh control calls. |

An ordinary live update can leave an already-ready motor running while its
newest settings are pending. `DISABLE_UNTIL_CONFIRMED` instead closes the gate
before its settings become eligible for worker I/O. Later live updates cannot
bypass that barrier.

During startup or detected recovery, the worker sends neutral before reconciling.
Lost communication can prevent neutral from arriving; hardware-side timeout
behavior still matters. The worker never replays an old target after recovery.

A **fresh call** means robot code calls a motor method again. An existing command
that calls it every loop can resume on its next call; it does not necessarily
require another button press. A mechanism needing operator rearming or homing
must implement that policy separately.

Encoder-position resets are one-shot calls, not retained configuration. A reset
rejected while gated is not replayed.

### Initial gains and output limits are part of readiness

The wrapper captures initial PID gains for every supported slot and the minimum
and maximum power **when the motor is constructed**, not on the first healthy
periodic call. Without supplied values or tunables, it owns zero PID and
feedforward gains and a power range of -1 to 1. A device's settings from an older
deploy must not silently become the initial gains or power limits.

Calls such as `setPidDirectly()` and `setPowerRange()` before first readiness
replace those desired values. All pre-readiness changes use a disabling barrier,
even if the caller selected continue control. The motor becomes ready only after
the latest desired values, including every initial slot and output range, have
been confirmed.

## How confirmation works

Both adapters trust successful synchronous SDK apply calls for confirmation,
including startup, recovery, live changes, and explicit disabling updates. Failed
calls retry the retained configuration; a lost reply may therefore repeat a write.
No independent configuration readback or periodic drift audit is performed.
TalonFX directly applies its complete desired SDK configuration, including defaults
for unspecified settings. SparkMax merges retained SDK patches. Neither adapter
guarantees preservation of settings configured outside the wrapper.

New desired settings supersede an older pending handle. Connection/reset
generations invalidate work from before recovery. Old results cannot confirm a
new revision or reopen a newer disabling barrier.

Desired rotor position/velocity status frequency is retained and restored during
recovery. Frequency confirmation uses the vendor's acknowledged operation, not
independent readback of every frame. TalonFX SDK apply calls use a 20-millisecond
vendor timeout; the SDK's grouped frequency call uses a 100-millisecond timeout.
These are vendor operation budgets, not guarantees of elapsed scheduling time.

SparkMax uses one synchronous `configure(...)` call per pending batch, without
persisting to flash. SDK success is trusted even if the device does not retain
the configuration. Cached reset/connectivity observations trigger recovery, but
silent configuration loss is not detected. Each apply yields to other ready
devices on the same bus. SDK calls can include multiple CAN transactions and are
not strict elapsed-time bounds. See the usage guide for supported settings.

## Ownership and logging

The injected CAN service registers with `xbot.common.concurrent.BackgroundServiceRegistry`.
`BaseRobot` starts this registry before `initializeSystems()` resolves subsystems
and scheduler objects. Other services register through constructor injection and
share the same lifecycle without additional robot overrides. A service created
after startup starts immediately in live execution.
CAN is not eagerly resolved by `BaseRobot`; its first Dagger injection constructs,
registers, and starts it if the registry is already running. An unused CAN service
is neither constructed nor registered.

The registry refreshes services in registration order before device and command
processing. Replay skips service startup but retains device input publication. Shutdown
signals all services first, then closes them in reverse registration order.
Explicitly closing the robot closes the registry; initialization failure and
competition exit do not perform teardown.
A full process exit reclaims process resources. Tests and other in-process
owners must close the robot, including after initialization failure.
Custom startup code must follow that same ordering. Constructors can record
settings but must not eagerly resolve subsystems while assembling the graph
before worker startup.

During each `BaseRobot` shared loop, after tunable refresh and its timing
telemetry, the robot thread captures device state and request outcomes and logs
them as AdvantageKit **inputs** under
`AsyncCANRequestWorker/Devices/`. Motor inputs report desired/confirmed
revisions, connection generation, readiness, synchronization, and a diagnostic.
They also carry request outcomes that finished since the previous frame.

Robot code reads this fixed loop view, not worker state that can change halfway
through the loop. A disabling request made by robot code still closes its local
gate immediately: that decision follows the same code in live operation and
replay. Background completion can open it only through a later input frame.
Only the device data needed to reproduce robot decisions follows the replay input
path. Live service and bus diagnostics use `AKitLogger.record()` outputs under
`AsyncCANRequestWorker/` and `AsyncCANRequestWorker/Buses/`. They distinguish work
waiting for a turn from work deliberately delayed for retry, but do not affect
motor readiness or request confirmation. Replay does not emit those diagnostics
for workers that are not running. All input publication and `AKitLogger.record()`
calls stay on the robot thread; workers only update the state that it captures.
Queue, activity, timing, and startup details are DEBUG-only. Service availability,
failure/rejection counters, and scheduling degradation remain at INFO.

A worker's active time includes waiting for CAN replies. It is not CPU
consumption.

### Replay does not race a background worker

Untimed replay can run much faster than the original match. It therefore loads
readiness, revisions, and handle outcomes from the recorded input frame, rather
than waiting for real workers or comparing elapsed wall-clock time.
Replay runs on a Windows development machine. Adapters construct their ordinary
vendor SDK objects, including native SDK initialization, but configuration workers
do not start. Managed motion/configuration calls are not sent to those objects;
motor feedback and configuration outcomes still come from recorded input frames.

Handles are associated with caller-order request IDs, separately from revision
numbers, so a worker-detected reset cannot shift which handle receives an
outcome. The same robot code must submit the same requests in the same order.
Unexpected IDs or malformed outcome arrays report a diagnostic and keep control
gated instead of inventing confirmation. Old logs without these inputs cannot
establish readiness.
Validation covers the complete frame before any handle is completed. Applied
outcomes confirm at least their requested revision, announced requests retain
their revision association, and connection generations and desired revisions
do not regress. Recovery can mark the confirmed revision unknown again.
The domain-neutral `xbot.common.concurrent.RevisionTracker` tracks supersession and
confirmation. The CAN adapter supplies configuration outcomes and bounded-wait
policy; loop publication and motor readiness remain separate.

Normal code should poll. A managed handle's bounded wait observes published
input frames, not raw worker completion. If the robot thread itself is waiting,
it cannot publish another frame; pending waits there can time out even after
hardware work finishes. Replay returns pending timeout results without sleeping.

## Shared motor implementation boundaries

`ManagedCANMotorController` supplies the common configuration setters and command
validation for TalonFX, SparkMax, and the mock. Each vendor still checks which
settings it supports and translates a validated update into its own native
parameters. Legacy adapters can continue using `XCANMotorController` directly.

`ManagedMotorSupport` handles startup policy, request observation, loop-published
readiness, and maintenance registration/shutdown. Registration happens only after
the adapter's fields and initial desired settings exist. Closing first rejects
new work, then waits within a fixed worker-shutdown budget. Native disposal is
deferred with a diagnostic if maintenance or a previously admitted control call
is still running; a later explicit close can retry it. Successful disposal runs
only once. The standalone mock still works without starting a worker service.

Both native caches use `MotorReconciliationState` for revision, connection,
neutralization, readiness, and caller-lifetime bookkeeping under their existing
short state locks. This component performs no native I/O and does not replace
the separate loop/replay gate. Both adapters apply SDK configuration snapshots
and use synchronous SDK success to confirm them.

## Verification and limits

Desktop fake-device and worker tests cover missing/late devices, failed applies,
uncertain writes, stale work, disabling barriers, fresh-call-only recovery,
bounded waits, bus isolation, fairness, queue limits, and shutdown.
A shared cache contract runs the same closure, exception-cleanup, supersession,
and stale-generation cases against both vendors. Support tests verify deferred
disposal retries and loop-published startup policy, while replay adapter tests
construct vendor devices and check command validation and recorded feedback.
Additional tests cover initial zero/default and tunable values before first
readiness, continue-control requests before readiness, and replay of a recorded
sequence containing recovery and replaced handles. Replay tests also verify no
worker starts and no live configuration-state capture is called.
Representative usage examples compile in the existing test suite. Allocation
checks isolate reusable library scheduling/reconciliation paths from vendor SDK
allocations and explicit request/result construction.

Physical CAN traffic, vendor firmware behavior, target scheduling, CPU use,
and robot-loop timing require hardware validation.
Desktop results do not establish those properties.

## Migration checklist

1. Find callers that assume returning from a configuration setter means hardware
   is configured. Use confirmation before actions that require those settings.
2. Choose which changes can continue control and which must hold neutral.
3. Decide which mechanisms require operator rearming or homing after recovery.
4. Use the diagnostics to distinguish pending configuration from physical health.
5. Follow raw native writes with invalidation when they affect library-owned
   settings. Do not silently mix two owners of the same configuration.
