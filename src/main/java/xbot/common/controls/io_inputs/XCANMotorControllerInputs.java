package xbot.common.controls.io_inputs;

import org.littletonrobotics.junction.AutoLog;

import org.wpilib.units.measure.Angle;
import org.wpilib.units.measure.AngularVelocity;
import org.wpilib.units.measure.Current;
import org.wpilib.units.measure.Time;
import org.wpilib.units.measure.Voltage;

import static org.wpilib.units.Units.Amps;
import static org.wpilib.units.Units.RPM;
import static org.wpilib.units.Units.Rotations;
import static org.wpilib.units.Units.Seconds;
import static org.wpilib.units.Units.Volts;

@AutoLog
public class XCANMotorControllerInputs {
    public Angle angle = Rotations.zero();
    /**
     * {@link #angle} extrapolated by the velocity over the signal's latency, so it estimates the position at the time the
     * inputs were refreshed. Equal to {@link #angle} on controllers that can't measure latency.
     */
    public Angle latencyCompensatedAngle = Rotations.zero();
    /**
     * How old the position was when the inputs were refreshed. Infinite if the device couldn't be read, and zero on
     * controllers that can't measure latency.
     */
    public Time positionLatency = Seconds.zero();
    public AngularVelocity angularVelocity = RPM.zero();
    public Voltage voltage = Volts.zero();
    public Current current = Amps.zero();
}
