# Managed motor configuration

TalonFX, SparkMax, and the controllable test mock implement the shared managed-motor
API. See [the native configuration guide](can-configuration.md) for the supported
vendor settings, SDK confirmation guarantees, and bus routing.

## Requested is not confirmed

The **robot loop** repeatedly reads inputs, runs commands, and sends outputs.
Waiting there for a device reply delays everything else in that loop.
**Asynchronous** configuration means requesting settings now and checking their
result later, rather than waiting inside a setter.

**Desired settings** are what code wants. **Confirmed settings** are what a
managed implementation has established. A **revision** identifies a version of
those settings. These are different from **readiness**, the permission to send a
fresh motor command.

Vendor backends use the shared [CAN request service](can-request-service.md) for
configuration work. Motion and neutral requests remain on their caller's thread.
The mock instead lets a test decide when confirmation happens.

## Make one update when settings change

Existing convenience setters remain available:

```java
motor.setPidDirectly(desiredPid, 0);
motor.setPowerRange(-0.5, 0.5);
```

For a managed adapter, these request settings; returning is not confirmation.
Related settings can be accepted together:

```java
import xbot.common.controls.actuators.MotorConfigurationUpdate;
import xbot.common.controls.configuration.ConfigurationApplyHandle;
import xbot.common.controls.configuration.ConfigurationApplyPolicy;

ConfigurationApplyHandle pendingConfiguration = motor.updateConfiguration(
        MotorConfigurationUpdate.builder()
                .withPid(0, desiredPid)
                .withPowerRange(-0.5, 0.5)
                .build(),
        ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
```

The immutable update snapshots mutable output settings at `build()`. Unspecified
fields retain previous desired values. Invalid updates are rejected as a whole:
they do not partly change settings or close a previously open control gate.
Validation reports through `RobotAssertionManager`; controlled tests may
intentionally select its throwing policy.

Do not rebuild the same update every loop. Normal tunable checks create updates
only when values change. Managed motors retain those changes even while offline;
unmigrated adapters still update tunables only when healthy.

`CONTINUE_CONTROL` permits ordinary live changes on an already-ready motor.
`DISABLE_UNTIL_CONFIRMED` closes its control gate and immediately replaces active
output with a neutral request. Before the first ready input
frame, every loop-managed update is disabling. Initial gains for every supported
slot and the output range are captured after adapter initialization; absent
values default to zero gains and a power range of -1 to 1.

Atomic acceptance is not an atomic hardware transaction. A backend may need several
maintenance turns to apply settings and status frequencies. Choose the disabling policy when
intermediate settings must not be used for motion.

## Poll instead of waiting in the robot loop

Keep the pending handle in your subsystem and inspect it during periodic work:

```java
var result = pendingConfiguration.poll();
if (result.isPresent()) {
    if (result.get().isApplied()) {
        // Confirmed; check current readiness before starting an action.
    } else {
        // Report the outcome; do not assume the settings were applied.
    }
}
```

Handle a completed result once. Empty means pending, not failure. Results are
historical: a completed request does not prove the device has never reset since.
`isReadyForControl()` answers whether fresh control calls are currently allowed;
`isConfigurationSynchronized()` compares desired and confirmed state. A live
update can leave control ready while synchronization is pending.

A **blocking wait** pauses its calling thread:

```java
import java.time.Duration;

var result = pendingConfiguration.await(Duration.ofMillis(250));
if (!result.isApplied()) {
    return;
}
```

This deliberately spends the caller's time. Loop-managed handles need another
published input frame, which a blocked robot thread cannot provide. Prefer
polling there. Timeout and interruption do not cancel reconciliation or reopen
the gate. CAN workers cannot wait for configuration handles.

| Outcome | Meaning |
| --- | --- |
| `APPLIED` | That requested revision was confirmed. |
| `SUPERSEDED` | A newer request replaced this pending revision. |
| `TIMED_OUT`, `INTERRUPTED` | The wait ended; the request can still progress. |
| `INVALID_REQUEST`, `REJECTED`, `UNSUPPORTED`, `FAILED` | Non-success; inspect the diagnostic and do not assume confirmation. |
| `CANCELLED` | The tracked device/service closed; use a new instance rather than retrying this one. |

Gated motion requests send neutral instead of the requested motion; they are
rejected, not queued. Zero power and zero voltage are explicit stops and bypass
readiness and output-range clamping. A zero position or velocity target is still
closed-loop control, not a stop. Neutral does not confirm settings or reopen the
gate. Failed neutral requests are reported, and recovery retries continue on the
bus worker. Confirmation does not resend an old target: code must make a fresh
command call. A command that calls the motor every loop can resume on its next
call unless the mechanism has its own rearming rule.

## Test with the mock

`MockCANMotorController` normally confirms automatically. Use
`setAutomaticConfigurationApply(false)` to make a request remain pending, then
`completeConfigurationApply()` to confirm it. `setOnline(false)` simulates loss
of availability; reconnecting retains desired settings and requires confirmation.

When constructed after the injected service starts, the mock uses input-frame
readiness and results. With `BaseRobot`, service refresh happens before device
refresh and commands. Standalone tests constructed before service startup use
direct mock state instead. Replay uses recorded frames and starts no worker.
The usage and replay tests compile and exercise these examples without hardware.

## For adapter authors

`ManagedCANMotorController` provides common setters, validation, and readiness
access. It never calls virtual configuration methods from its constructor.
Initialize the backend first, capture initial settings, then register maintenance:
a running service can begin maintenance before registration returns.

`ManagedMotorConfiguration` is the backend contract: retain desired state,
capture a quick input snapshot, perform one maintenance step, replace active
output through `stop()` even while gated, and close logically without waiting.
Native I/O belongs outside short state locks, and stop calls must be tracked
until completion before native disposal. Desktop replay constructs ordinary SDK
objects but sends no native control or configuration requests and starts no workers.

`ManagedMotorSupport` handles startup policy, accepted/rejected observations,
input-frame readiness, immediate neutral output when a gate closes, and maintenance
ownership. Rejection must not replace the
accepted revision protecting control. AdvantageKit publication stays on the
robot thread, not the worker.

Logical closure stops accepting work and retains cancellation for pending
handles. Native disposal additionally waits within a finite worker budget and
requires previously admitted caller operations to finish. If either is still
running, disposal is deferred and the owner must explicitly retry close later.
The helper does not close the shared service.

See [background services](background-services.md) for generic lifecycle ownership
and [the CAN service guide](can-request-service.md) for bus routing, scheduling,
replay, and shutdown. Desktop mock and native simulation tests do not establish
physical hardware behavior.
