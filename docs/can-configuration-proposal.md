# Proposal: reliable CAN device configuration without delaying the robot loop

**Status: proposed, not implemented.** This document is for team discussion before
implementation. API names and code examples below describe the proposed design;
they are not available library features yet.

## The short version

The robot should remember how we want a motor configured, even if that motor is
temporarily unavailable. The library should apply those settings when the motor
can respond, without making the rest of the robot wait.

We propose moving slow CAN configuration work to background workers. The robot's
normal control code would stay in the robot loop. A motor would not accept motion
commands during initial configuration or recovery, and completing recovery would
not replay an old motion command.

TalonFX motors would be supported first. The shared parts would be designed so
other CAN devices can use them later.

## What problem are we solving?

CAN is the communication network connecting the robot computer to devices such
as motor controllers and encoders. Devices do not always become available at the
same time. A motor controller can start late, lose communication, or restart
while robot code is already running.

Configuring a device means setting things such as its direction, current limit,
feedback sensor, or PID gains. This is different from commanding it to move.

A configuration request can take time because the computer must communicate
with the device and wait for a reply. A missing reply creates uncertainty:
perhaps the setting changed and the reply was lost, or perhaps the request never
reached the device.

Two approaches cause problems:

- Retrying until the device responds can hold up robot startup or normal control.
- Giving up and forgetting the settings can leave a late-starting device with
  the wrong configuration.

Instead, we want to remember the settings, keep trying in the background, and
clearly report whether the motor is ready.

## A few terms

| Term | Plain-language meaning |
| --- | --- |
| Robot loop | The repeated work that reads inputs, runs commands and control logic, and sends outputs. |
| Thread | A separate sequence of instructions that the operating system can run alongside other work. It does not get its own dedicated CPU core. |
| Blocking | Making the calling thread wait before it can continue. |
| Asynchronous | Requesting work now and checking its result later, rather than waiting for it immediately. |
| Queue | A list of work waiting for a worker to perform it. |
| Desired configuration | The settings our code wants the device to have. |
| Confirmed configuration | The settings the library has successfully established on the device. |

## Why use a separate thread?

The robot loop has a timing budget, commonly about 20 milliseconds per cycle.
If it spends that time waiting for a CAN reply, other commands and subsystem
updates cannot run on that thread. Finishing late is called a **loop overrun**.

With the proposed design, the loop records a configuration request and continues.
A background worker handles the slower conversation with the device.

```text
Robot thread                         CAN worker
------------                         ----------
Request settings ------------------> Read the device's current settings
Continue running the robot loop      Compare them with desired settings
Run the next loop                    Write differences and confirm the result
Check readiness <------------------- Record that configuration is confirmed
Send a fresh command, if appropriate
```

The robot loop would not need to wait for each retry. It could continue running
unaffected subsystems while one motor is unavailable.

This is not a promise of perfectly timed loops. Threads still share CPU time,
memory, vendor libraries, and Java's memory cleanup. Those can still cause
delays. The goal is to remove configuration-reply waits from the normal loop,
not to make CAN communication instantaneous.

### Why one worker per CAN bus?

A CAN bus is one communication route. SystemCore has five native CAN ports.
We propose an independent worker and limited-size queue for each physical bus.

If a request on bus A is waiting for its reply, bus B's worker can still run.
Within one bus, each device gets turns: an unavailable device makes one bounded
attempt, then yields rather than retrying forever ahead of other devices.

Unavailable-device retries would normally wait 250 milliseconds before becoming
eligible again. Existing health information indicating that a device returned
would allow an earlier retry. Queue wait and communication time are additional;
this is not a guarantee of recovery within 250 milliseconds.

Five workers do not require five dedicated cores. Waiting workers can sleep.
However, SystemCore's CM5 has four cores, and the robot loop and other services
also need time. We would measure CPU use and loop timing before claiming that
the design performs well on hardware.

## What happens to a motor?

The library would keep the desired settings separately from the device itself.
Changing settings while a motor is offline would update that saved desired state.
The worker would apply the latest settings when communication returns, not every
old intermediate change.

Three questions have different answers:

| Question | Meaning |
| --- | --- |
| Was the request accepted? | The library accepted responsibility for trying to apply it. |
| Are the settings confirmed? | The relevant configuration has been successfully established on the device. |
| Is the motor ready for control? | The library currently allows fresh motor commands through. |

Accepting a request does **not** mean it has reached the device.

### Startup and recovery

During initial setup, or after a detected disconnect or device reset, the motor
would not accept motion commands until its configuration is confirmed. Other
parts of the robot could continue starting and running.

The initial configuration includes the motor's PID gains for every slot and its
output range (minimum and maximum power). Today `XCANMotorController.periodic()`
sends tunable PID values only on its first healthy call, and sends the output
range only when the tunables change. Under this proposal, the library would read
those starting values when the motor is created and add them to the desired
configuration before the motor can become ready. This prevents a motor from
accepting commands while the device still holds gains or limits left over from
earlier, such as from a previous deploy, before the robot's own values are
confirmed.

If no value is defined, the library would use PID gains of 0 and an output range
of -1 to 1. These match the existing `XCANMotorControllerPIDProperties` defaults
and are safe: zero gains produce no closed-loop output, and the range adds no
limit beyond the normal power range.

Values may also be supplied before first readiness through other paths, such as
`setPidDirectly()` or `setPowerRange()`. These calls update the same desired
configuration and are confirmed together with the defaults and tunables. They
are always treated as **disable until confirmed** (described below), even if the
caller asked to continue control. Once the latest values from every path are
confirmed, the motor becomes ready normally.

The library would also neutralize the previous native control request rather than
deliberately keep an old target active. If communication is lost, it cannot
guarantee delivery of a stop request; device-side timeout behavior still matters.

When configuration is confirmed, only a **fresh command call** can request motion.
The worker would not save a rejected motion command and send it later.
An existing command that keeps calling the motor every loop can therefore resume
on its next call; this does not require the operator to press a button again.
Mechanisms needing that extra confirmation must enforce it in their own logic.

Configuration recovery is not homing. The library would not replay an old
encoder-position reset or assume that a mechanism's physical position is known.

### Changing settings while running

We propose two choices:

- **Continue control:** ordinary live tuning can leave an already-ready motor
  running while the worker applies the change.
- **Disable until confirmed:** hold that motor neutral before the change becomes
  eligible for application, and allow fresh commands only after confirmation.

Readiness and synchronization must therefore be separate. During a live update,
a motor may remain ready while its newest settings are not yet confirmed.
A live request must never bypass an existing disable-until-confirmed requirement.

## What would robot code look like?

These are **proposed API examples**, not code to paste into a current robot.
Variables such as `motor` and `desiredPid` stand for the application's own objects.

### Everyday configuration

Existing convenience setters would remain available:

```java
motor.setPidDirectly(desiredPid, 0);
motor.setPowerRange(-0.5, 0.5);
```

For managed TalonFX motors, those methods would record desired settings and
arrange background application. Returning from a setter would no longer mean
that a hardware configuration call had completed.

### One tracked change while the motor is held neutral

A builder collects settings into one update. Building it would not contact the
device. Submitting it would validate the whole update before accepting changes.

```java
pendingConfiguration = motor.updateConfiguration(
        MotorConfigurationUpdate.builder()
                .withPid(0, desiredPid)
                .withPowerRange(-0.5, 0.5)
                .build(),
        ConfigurationApplyPolicy.DISABLE_UNTIL_CONFIRMED);
```

`pendingConfiguration` is a handle: an object used to check the outcome later.
Normal periodic code would check it without waiting:

```java
var result = pendingConfiguration.poll();
if (result.isPresent()) {
    if (result.get().isApplied()) {
        // The requested settings were confirmed.
    } else {
        // Report or handle the non-success outcome.
    }
}
```

An empty result means the request is still pending. Code should handle a completed
result once, rather than print the same message every loop. A newer configuration
can replace an older pending one; the old handle must report that replacement,
not success for different settings.

### What if code really must wait?

Some initialization steps may need confirmation before proceeding. We propose
an explicit wait with a time limit:

```java
var result = pendingConfiguration.await(Duration.ofMillis(250));
if (!result.isApplied()) {
    // Do not continue with an action that requires confirmed settings.
    return;
}
```

**This blocks the calling thread.** If called from the robot loop, that loop
pauses for the wait and can overrun its timing budget. The worker keeps running,
but that does not make the caller's wait free.

Polling is the normal choice for periodic code. A bounded wait is an intentional
trade-off, not something the library would insert into every startup or loop.
A timeout means "not confirmed before this wait ended," not "canceled" or
"nothing changed." Reconciliation can continue, and a disabling request remains
disabled until confirmed. Worker code must not wait on other worker requests.

## How would the library do this reliably?

The worker would read the device's configuration, compare it with desired values,
and write only the differences. Settings the library does not own would be
preserved.

If a write has an uncertain outcome, the worker would read back before retrying.
It must not claim success simply because a request was queued or sent.

Each accepted configuration change would have a revision number, like an edit
number. Work finishing for an older revision or an earlier device connection
must not mark newer settings complete or reopen a newer disabling barrier.

Queues would have fixed limits. Full queues and failed requests would be visible,
not silently discarded. Retained desired configuration would have a bounded
retry path so queue pressure does not require a user to call the setter again.

The common service would start before subsystem constructors need it and would
own worker shutdown. Subsystems would use the service, not create or close their
own threads. Normal robot code should not need to manage locks.

## Logging, troubleshooting, and replay

Readiness and request outcomes change what the robot does: they decide whether a
motor accepts motion commands and what a handle's `poll()` returns. AdvantageKit
replay must therefore reproduce them loop by loop. `BaseRobot` supports untimed
replay, which runs as fast as possible, so replay cannot depend on how fast the
background workers ran during the original match.

### Per-loop logged inputs

At the start of each robot loop, the robot thread would take a snapshot of the
workers' state. It would record that snapshot as AdvantageKit inputs under
`AsyncCANRequestWorker/`. All of the robot's readiness checks and handle results
for that loop would come from this snapshot, not from the workers directly.

Each motor's inputs would include:

- Whether the motor is ready for control or waiting for configuration, and why.
- The latest accepted and confirmed configuration revisions.
- Request outcomes that finished since the previous loop: applied, failed,
  rejected, or replaced. Each handle would get its outcome from these inputs.

Each bus's inputs would include:

- How much work is queued, and which work is deliberately waiting to retry.
- The current operation and how long it has been running.
- Time spent ready but waiting for a worker turn.
- Counts of successful, failed, rejected, and replaced requests.

These inputs replace a separate 10 Hz metrics stream. They are updated every
loop, are logged by AdvantageKit on the robot thread, and are the only source of
readiness information for robot code. Moving configuration work off-thread is not
permission to call all logging or robot APIs from any thread.

A worker being "busy" includes time waiting for CAN replies. It does not mean
that it is using an entire CPU core.

### During replay

In replay mode, the library would not start configuration workers or send
anything to hardware. Readiness, revisions, and handle outcomes would be read
from the logged inputs. The same robot code would then make the same decisions in
the same loops as in the original run, including during recovery and when a newer
request replaces an older one.

## What is included, and what is not?

The first implementation would include the shared service, confirmation model,
TalonFX configuration/recovery, tests, and usage documentation.

The shared design must fit future SparkMax, CANcoder, CANdle, and IMU work without
assuming every device is a motor. A sensor cannot be "held neutral" like a motor.
Different vendors also have different readback and persistence rules.

Those devices would **not** gain recovery support merely because the shared
service exists. Unsupported behavior must be reported honestly.

This proposal does not move normal motion commands or sensor sampling onto the
configuration workers. It does not automatically home mechanisms, calibrate
sensors, change control modes or nominal command rates, or solve wiring faults.
External native writes to library-owned settings would require explicit
invalidation so the library knows its confirmed state may be out of date.

## How would we test it?

Before hardware testing, controllable fake devices would check that:

- A missing motor does not block startup and can recover when it appears.
- Other buses keep progressing while one bus is blocked.
- Devices on the same bus receive fair turns.
- Lost replies, failed reads, and old results never produce false confirmation.
- Disabled updates stay gated through failures, timeouts, and replacement.
- Recovery does not send an old motion target.
- A motor does not become ready until its initial PID gains and output range
  are submitted and confirmed, even if a setter asked to continue control.
  Undefined values use PID gains of 0 and an output range of -1 to 1.
- Replaying a recorded run makes the same readiness and motion-gating decisions,
  and returns the same handle outcomes, as the original run. This includes
  recovery and request replacement. Replay does not start workers or write to
  hardware.
- Shutdown releases workers and waiting callers.
- Ordinary unchanged loops, retries, and metric capture avoid recurring
  library-created allocations after warm-up.

Representative usage examples would be checked against the implemented APIs.
The normal tests, formatting checks, and full library build must pass.

Separately authorized hardware tests would check real vendor behavior, CAN
traffic, CPU use, worker scheduling, and robot-loop timing. Desktop tests alone
cannot establish those results.

## Team review points

Before implementation, please review:

1. Is the difference between requesting, confirming, and being ready clear?
2. Which mechanism changes should continue control, and which must hold neutral?
3. Do any callers currently assume a configuration setter finishes hardware work
   before returning? Those callers need explicit confirmation handling.
4. Which mechanisms require a new operator action or homing after recovery,
   beyond the library's fresh-command rule?
5. Are the proposed diagnostics enough to explain why a motor is not ready?

After review, implementation would proceed through the shared contracts and
worker service, startup integration, TalonFX migration, tests, and a maintained
usage guide. The final guide would include complete examples and API Javadoc.
